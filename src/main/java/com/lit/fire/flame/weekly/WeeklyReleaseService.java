package com.lit.fire.flame.weekly;

import com.lit.fire.flame.enrichment.CountryResolver;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

/**
 * The weekly new-release job (--weekly-releases-once), run every Tuesday by AuraService
 * (AuraDataFillerWeeklyRunner). For every movie added to the platform and released in the previous
 * week, it:
 * <ol>
 *   <li>adds the movie to movies_data_collection with whatever the platform knows (name, release date
 *       and weekday, language, country, genre, director, production company, runtime, TMDB id), or
 *       fills the empty fields of the row already there;</li>
 *   <li>saves its Whistle % from the Whistle site as rating_10, out of 10 (79% -> 7.9);</li>
 *   <li>saves its buzz from the Whistle site for 2 and 1 days before release, release day, and 1 and
 *       2 days after, into buzz_2_day_before ... buzz_2_day_after.</li>
 * </ol>
 *
 * <p><b>Which week.</b> "Previous week" is the Sunday-Saturday ending {@code weekly.releases.window.end.offset.days}
 * (3) days before the run: on a Tuesday, the Saturday just gone. That's the latest release date whose
 * "2 days after" buzz day (Monday) is complete when the job runs. A movie released on the Sunday or
 * Monday just before the run is picked up the following week. The window reaches back
 * {@code weekly.releases.lookback.days} (14) days, so a movie whose data wasn't on the site yet, or a
 * missed week, is retried once more.
 *
 * <p><b>Written once.</b> rating_10 is written the first time the site has a score for the movie
 * (whistle_saved_on records the date) and isn't moved afterwards; each buzz column is only filled
 * while empty. Re-running for the same week changes nothing that's already saved.
 */
public class WeeklyReleaseService {

    private static final String PREFIX = "[WEEKLY-RELEASES] ";

    private final CountryResolver countryResolver = new CountryResolver();

    /** Runs for the week before today. */
    public void runOnce() throws Exception {
        runOnce(null);
    }

    /**
     * Runs for the week before {@code runDate} (YYYY-MM-DD), or before today when null. Passing a
     * date re-runs or back-fills a past week.
     */
    public void runOnce(String runDateArg) throws Exception {
        Properties secrets = loadProperties("secrets.properties", true);
        Properties config = loadProperties("application.properties", false);

        if (!Boolean.parseBoolean(config.getProperty("weekly.releases.enabled", "true"))) {
            log("Disabled via weekly.releases.enabled=false — exiting.");
            return;
        }

        String dbUrl = secrets.getProperty("db.url");
        String dbUser = secrets.getProperty("db.user");
        String dbPassword = secrets.getProperty("db.password", "");
        String tableName = config.getProperty("table.name", "movies_data_collection");
        String whistleUrl = config.getProperty("weekly.releases.whistle.url", "http://localhost:4321/data/whistle-scores.json");
        int endOffset = Integer.parseInt(config.getProperty("weekly.releases.window.end.offset.days", "3"));
        int lookback = Integer.parseInt(config.getProperty("weekly.releases.lookback.days", "14"));
        Duration timeout = Duration.ofSeconds(Long.parseLong(config.getProperty("weekly.releases.http.timeout.seconds", "120")));
        String zone = config.getProperty("weekly.releases.zone", "").trim();

        LocalDate realToday = LocalDate.now(zone.isEmpty() ? ZoneId.systemDefault() : ZoneId.of(zone));
        LocalDate runDate = runDateArg != null && !runDateArg.isBlank() ? LocalDate.parse(runDateArg.trim()) : realToday;
        if (runDate.isAfter(realToday)) {
            // the site has no final buzz for days that haven't ended, and a rating taken now would be
            // earlier after release than the real run would take it
            throw new IllegalArgumentException("Run date " + runDate + " is in the future (today is " + realToday + ").");
        }
        LocalDate to = runDate.minusDays(endOffset);
        LocalDate from = to.minusDays(lookback - 1L);
        String today = realToday.toString();

        log(String.format("=== Weekly new-release run for %s: movies released %s to %s ===", runDate, from, to));

        try (WeeklyReleaseDatabaseService db = new WeeklyReleaseDatabaseService(dbUrl, dbUser, dbPassword, tableName)) {
            if (!db.tableExists(tableName) || !db.tableExists("managed_entities")) {
                log("Table '" + tableName + "' or managed_entities does not exist — nothing to do.");
                return;
            }
            db.ensureColumnsExist();

            List<WeeklyReleaseDatabaseService.NewRelease> releases = db.findNewReleases(from, to);
            log(String.format("Found %d movie(s) on the platform released in that window.", releases.size()));
            if (releases.isEmpty()) return;

            // 1. movies_data_collection rows
            int inserted = 0, filled = 0;
            List<Pending> pending = new ArrayList<>();
            for (WeeklyReleaseDatabaseService.NewRelease r : releases) {
                String releaseDay = r.releaseDate().getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.ENGLISH);
                String[] country = countryResolver.resolve(r.language());
                String countryName = country != null ? country[1] : null;
                try {
                    WeeklyReleaseDatabaseService.RowState row = db.findRow(r);
                    if (row == null) {
                        db.insert(r, releaseDay, countryName);
                        row = db.findRow(r);
                        inserted++;
                        log(String.format("Added   '%s' (%s, %s)", r.name(), r.language(), r.releaseDate()));
                    } else {
                        db.fillMissing(row, r, releaseDay, countryName);
                        filled++;
                    }
                    if (row != null && !row.whistleComplete()) pending.add(new Pending(r, row));
                } catch (Exception e) {
                    db.rollback();
                    logErr(String.format("Row for '%s' (%s) failed: %s", r.name(), r.releaseDate(), e.getMessage()));
                }
            }
            log(String.format("movies_data_collection: %d added, %d already there (empty fields filled). %d still need Whistle data.",
                inserted, filled, pending.size()));
            if (pending.isEmpty()) {
                log("=== Done — every movie in the window already has its Whistle rating and buzz. ===");
                return;
            }

            // 2. Whistle rating + buzz
            List<WhistleSiteClient.WhistleFilm> films = new WhistleSiteClient(whistleUrl, timeout).fetchFilms();
            log(String.format("Whistle site lists %d film(s) (%s).", films.size(), whistleUrl));

            int rated = 0, buzzed = 0, notOnSite = 0;
            for (Pending p : pending) {
                WeeklyReleaseDatabaseService.NewRelease r = p.release();
                WhistleSiteClient.WhistleFilm film = match(r, new HashSet<>(db.entityIdsForName(r.name())), films);
                if (film == null) {
                    notOnSite++;
                    log(String.format("Not on the Whistle site: '%s' (%s) — will retry next week while it's in the window.",
                        r.name(), r.releaseDate()));
                    continue;
                }
                BigDecimal rating = film.whistle() != null ? BigDecimal.valueOf(film.whistle()).movePointLeft(1) : null;
                BigDecimal[] buzz = new BigDecimal[WeeklyReleaseDatabaseService.BUZZ_OFFSETS.length];
                List<String> shown = new ArrayList<>();
                for (int i = 0; i < buzz.length; i++) {
                    LocalDate day = r.releaseDate().plusDays(WeeklyReleaseDatabaseService.BUZZ_OFFSETS[i]);
                    // a day after the run date can't be final yet; leave it for the next run
                    Integer v = day.isBefore(runDate) ? film.buzz().get(day) : null;
                    buzz[i] = v != null ? BigDecimal.valueOf(v) : null;
                    shown.add(v != null ? String.valueOf(v) : "-");
                }
                try {
                    db.saveWhistle(p.row(), rating, buzz, today);
                    if (rating != null && p.row().whistleSavedOn() == null) rated++;
                    if (buzz[2] != null || buzz[0] != null || buzz[4] != null) buzzed++;
                    log(String.format("Whistle '%s' (%s): %s | buzz -2..+2: %s%s",
                        r.name(), r.releaseDate(),
                        film.whistle() != null ? film.whistle() + "% -> " + rating + "/10" : "no score yet",
                        String.join(" / ", shown),
                        p.row().whistleSavedOn() != null ? " (rating already saved on " + p.row().whistleSavedOn() + ", kept)" : ""));
                } catch (Exception e) {
                    db.rollback();
                    logErr(String.format("Saving Whistle data for '%s' failed: %s", r.name(), e.getMessage()));
                }
            }
            log(String.format("=== Done — ratings saved: %d | movies with buzz saved: %d | not on the Whistle site: %d ===",
                rated, buzzed, notOnSite));
        }
    }

    private record Pending(WeeklyReleaseDatabaseService.NewRelease release, WeeklyReleaseDatabaseService.RowState row) {}

    /**
     * The site's film for this platform movie: by AuraService entity id first (the site's auraId),
     * then by name (auraName, title or aka) in the same language. Same-name films with a different
     * release date on the site are not taken.
     */
    static WhistleSiteClient.WhistleFilm match(WeeklyReleaseDatabaseService.NewRelease r, Set<Long> entityIds,
                                               List<WhistleSiteClient.WhistleFilm> films) {
        for (WhistleSiteClient.WhistleFilm f : films) {
            if (f.auraId() != null && (f.auraId() == r.entityId() || entityIds.contains(f.auraId()))) return f;
        }
        String name = WhistleSiteClient.normalize(r.name());
        for (WhistleSiteClient.WhistleFilm f : films) {
            if (f.language() != null && !f.language().equalsIgnoreCase(r.language())) continue;
            if (f.releaseDate() != null && !f.releaseDate().equals(r.releaseDate().toString())) continue;
            List<String> names = new ArrayList<>(f.aka());
            names.add(f.auraName());
            names.add(f.title());
            for (String n : names) {
                if (n != null && WhistleSiteClient.normalize(n).equals(name)) return f;
            }
        }
        return null;
    }

    private void log(String msg) {
        System.out.println(PREFIX + msg);
        System.out.flush();
    }

    private void logErr(String msg) {
        System.err.println(PREFIX + msg);
        System.err.flush();
    }

    private Properties loadProperties(String resourceName, boolean required) {
        Properties props = new Properties();
        try (InputStream is = getClass().getClassLoader().getResourceAsStream(resourceName)) {
            if (is == null) {
                if (required) throw new RuntimeException(resourceName + " not found on classpath");
                return props;
            }
            props.load(is);
        } catch (IOException e) {
            if (required) throw new RuntimeException("Cannot load " + resourceName, e);
        }
        return props;
    }
}
