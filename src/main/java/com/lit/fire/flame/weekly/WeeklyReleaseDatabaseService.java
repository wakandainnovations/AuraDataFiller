package com.lit.fire.flame.weekly;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Database side of the weekly new-release job (see WeeklyReleaseService).
 *
 * Reads the movies added to the platform (AuraService's managed_entities, type MOVIE, enriched with
 * its tracked_releases row when there is one) and writes them into movies_data_collection, plus their
 * Whistle rating and buzz columns. Mirrors the other *DatabaseService classes: dedicated connection,
 * ADD COLUMN IF NOT EXISTS, explicit commits.
 */
public class WeeklyReleaseDatabaseService implements AutoCloseable {

    /** The buzz columns, in order: 2 days before release ... 2 days after. Index i is day offset i - 2. */
    public static final String[] BUZZ_COLUMNS = {
        "buzz_2_day_before", "buzz_1_day_before", "buzz_release_day", "buzz_1_day_after", "buzz_2_day_after"
    };
    public static final int[] BUZZ_OFFSETS = {-2, -1, 0, 1, 2};

    private final Connection connection;
    private final String tableName;

    public WeeklyReleaseDatabaseService(String url, String user, String password, String tableName) throws SQLException {
        this.tableName = tableName;
        this.connection = DriverManager.getConnection(url, user, password);
        this.connection.setAutoCommit(false);
    }

    public boolean tableExists(String name) throws SQLException {
        String sql = "SELECT 1 FROM information_schema.tables WHERE table_schema = 'public' AND table_name = ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Adds the five buzz columns and "whistle_saved_on", a bookkeeping column holding the date the
     * Whistle rating was written into rating_10. rating_10 is written once per movie (the first run that
     * finds a score on the site), so later runs don't keep moving it. Safe on every run.
     */
    public void ensureColumnsExist() throws SQLException {
        try (Statement stmt = connection.createStatement()) {
            for (String col : BUZZ_COLUMNS) {
                stmt.execute("ALTER TABLE " + q(tableName) + " ADD COLUMN IF NOT EXISTS " + q(col) + " NUMERIC DEFAULT NULL");
            }
            stmt.execute("ALTER TABLE " + q(tableName) + " ADD COLUMN IF NOT EXISTS \"whistle_saved_on\" TEXT DEFAULT NULL");
        }
        connection.commit();
    }

    /** A movie on the platform, with whatever AuraService knows about it. */
    public record NewRelease(long entityId, String name, LocalDate releaseDate, String language,
                             String genre, String director, String productionCompany, Integer runtime,
                             Integer tmdbId) {}

    /**
     * Movies on the platform released between {@code from} and {@code to} (inclusive). A name added
     * by several owners appears once (lowest entity id). Fields missing on the entity fall back to its
     * tracked release (same name), which is where TMDB data lands first.
     */
    public List<NewRelease> findNewReleases(LocalDate from, LocalDate to) throws SQLException {
        boolean hasTracked = tableExists("tracked_releases");
        String sql =
            "SELECT DISTINCT ON (LOWER(TRIM(me.name)), me.release_date) " +
            "       me.id, TRIM(me.name) AS name, me.release_date, " +
            "       LOWER(COALESCE(NULLIF(TRIM(me.language), ''), " + (hasTracked ? "tr.language" : "NULL") + ")) AS language, " +
            "       COALESCE(NULLIF(TRIM(me.genre), ''), " + (hasTracked ? "NULLIF(TRIM(tr.genres), '')" : "NULL") + ") AS genre, " +
            "       COALESCE(NULLIF(TRIM(me.director), ''), " + (hasTracked ? "NULLIF(TRIM(tr.director), '')" : "NULL") + ") AS director, " +
            "       COALESCE(NULLIF(TRIM(me.production_company), ''), " + (hasTracked ? "NULLIF(TRIM(tr.production_company), '')" : "NULL") + ") AS production_company, " +
            "       COALESCE(me.runtime, " + (hasTracked ? "tr.runtime" : "NULL") + ") AS runtime, " +
            "       " + (hasTracked ? "tr.tmdb_id" : "NULL::int") + " AS tmdb_id " +
            "FROM managed_entities me " +
            (hasTracked ? "LEFT JOIN tracked_releases tr ON LOWER(TRIM(tr.entity_name)) = LOWER(TRIM(me.name)) " : "") +
            "WHERE me.type = 'MOVIE' AND me.release_date BETWEEN ? AND ? " +
            "ORDER BY LOWER(TRIM(me.name)), me.release_date, me.id";
        List<NewRelease> out = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setObject(1, from);
            ps.setObject(2, to);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String language = rs.getString("language");
                    if (language == null || language.isBlank()) language = "unknown";
                    out.add(new NewRelease(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getObject("release_date", LocalDate.class),
                        language,
                        rs.getString("genre"),
                        rs.getString("director"),
                        rs.getString("production_company"),
                        (Integer) rs.getObject("runtime"),
                        (Integer) rs.getObject("tmdb_id")));
                }
            }
        }
        out.sort((a, b) -> a.releaseDate().equals(b.releaseDate())
            ? a.name().compareToIgnoreCase(b.name()) : a.releaseDate().compareTo(b.releaseDate()));
        return out;
    }

    /** Entity ids of every platform movie with this name (one name can be added by several owners). */
    public List<Long> entityIdsForName(String name) throws SQLException {
        String sql = "SELECT id FROM managed_entities WHERE type = 'MOVIE' AND LOWER(TRIM(name)) = LOWER(TRIM(?))";
        List<Long> ids = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) ids.add(rs.getLong(1));
            }
        }
        return ids;
    }

    /** The primary key of a movies_data_collection row, plus the state of its Whistle columns. */
    public record RowState(String movieName, String releaseDate, String language,
                           String whistleSavedOn, BigDecimal[] buzz) {
        public boolean whistleComplete() {
            if (whistleSavedOn == null) return false;
            for (BigDecimal b : buzz) if (b == null) return false;
            return true;
        }
    }

    /**
     * The existing row for this release, if any: same name (case/space-insensitive), same language
     * (or a row whose language was never known), and either the exact release date or only the year.
     * A same-name row with a different full date is treated as a different film (e.g. a remake, or an
     * earlier announced date) and left alone.
     */
    public RowState findRow(NewRelease r) throws SQLException {
        String sql =
            "SELECT movie_name, release_date, language, whistle_saved_on, " + String.join(", ", quoted(BUZZ_COLUMNS)) +
            " FROM " + q(tableName) +
            " WHERE LOWER(TRIM(movie_name)) = LOWER(TRIM(?))" +
            "   AND (release_date = ? OR release_date = ?)" +
            "   AND (LOWER(language) = ? OR LOWER(COALESCE(language, '')) IN ('', 'unknown'))" +
            " ORDER BY (release_date = ?) DESC, (LOWER(language) = ?) DESC LIMIT 1";
        String date = r.releaseDate().toString();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, r.name());
            ps.setString(2, date);
            ps.setString(3, String.valueOf(r.releaseDate().getYear()));
            ps.setString(4, r.language());
            ps.setString(5, date);
            ps.setString(6, r.language());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                BigDecimal[] buzz = new BigDecimal[BUZZ_COLUMNS.length];
                for (int i = 0; i < buzz.length; i++) buzz[i] = rs.getBigDecimal(BUZZ_COLUMNS[i]);
                return new RowState(rs.getString("movie_name"), rs.getString("release_date"),
                    rs.getString("language"), rs.getString("whistle_saved_on"), buzz);
            }
        }
    }

    /** Inserts a new row from what the platform knows. rating_10 starts NULL (no Whistle yet), not 0. */
    public void insert(NewRelease r, String releaseDay, String country) throws SQLException {
        String sql = "INSERT INTO " + q(tableName) +
            " (movie_name, release_date, language, id, genre, release_day, country, directors," +
            "  production_companies, runtime, status, rating_10)" +
            " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'Released', NULL)" +
            " ON CONFLICT DO NOTHING";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, r.name());
            ps.setString(2, r.releaseDate().toString());
            ps.setString(3, r.language());
            ps.setString(4, r.tmdbId() != null ? String.valueOf(r.tmdbId()) : null);
            ps.setString(5, formatGenre(r.genre()));
            ps.setString(6, releaseDay);
            ps.setString(7, country);
            ps.setString(8, r.director());
            ps.setString(9, r.productionCompany());
            if (r.runtime() != null && r.runtime() > 0) ps.setInt(10, r.runtime()); else ps.setNull(10, Types.NUMERIC);
            ps.executeUpdate();
        }
        connection.commit();
    }

    /**
     * Fills the fields of an existing row that are still empty, never overwriting a value already
     * there. The key columns (name, date, language) are left as they are.
     */
    public void fillMissing(RowState row, NewRelease r, String releaseDay, String country) throws SQLException {
        String sql = "UPDATE " + q(tableName) + " SET" +
            "  id = COALESCE(NULLIF(id, ''), ?)," +
            "  genre = COALESCE(NULLIF(genre, ''), ?)," +
            "  release_day = COALESCE(NULLIF(release_day, ''), ?)," +
            "  country = COALESCE(NULLIF(country, ''), ?)," +
            "  directors = COALESCE(NULLIF(directors, ''), ?)," +
            "  production_companies = COALESCE(NULLIF(production_companies, ''), ?)," +
            "  runtime = CASE WHEN COALESCE(runtime, 0) = 0 THEN COALESCE(?::numeric, runtime) ELSE runtime END," +
            "  status = COALESCE(NULLIF(status, ''), 'Released')" +
            whereKey();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, r.tmdbId() != null ? String.valueOf(r.tmdbId()) : null);
            ps.setString(2, formatGenre(r.genre()));
            ps.setString(3, releaseDay);
            ps.setString(4, country);
            ps.setString(5, r.director());
            ps.setString(6, r.productionCompany());
            if (r.runtime() != null && r.runtime() > 0) ps.setInt(7, r.runtime()); else ps.setNull(7, Types.NUMERIC);
            setKey(ps, 8, row);
            ps.executeUpdate();
        }
        connection.commit();
    }

    /**
     * Writes the Whistle data for one row. rating_10 is only set the first time a score is found
     * (whistle_saved_on is then stamped with {@code today}); each buzz column is only set while it
     * is still empty. Any argument may be null (not on the site, or that day not tracked).
     *
     * @return true when anything changed
     */
    public boolean saveWhistle(RowState row, BigDecimal rating10, BigDecimal[] buzz, String today) throws SQLException {
        StringBuilder sql = new StringBuilder("UPDATE ").append(q(tableName)).append(" SET")
            .append(" rating_10 = CASE WHEN whistle_saved_on IS NULL AND ?::numeric IS NOT NULL THEN ?::numeric ELSE rating_10 END,")
            .append(" whistle_saved_on = CASE WHEN whistle_saved_on IS NULL AND ?::numeric IS NOT NULL THEN ? ELSE whistle_saved_on END");
        for (String col : BUZZ_COLUMNS) {
            sql.append(", ").append(q(col)).append(" = COALESCE(").append(q(col)).append(", ?::numeric)");
        }
        sql.append(whereKey());
        try (PreparedStatement ps = connection.prepareStatement(sql.toString())) {
            int i = 1;
            setDecimal(ps, i++, rating10);
            setDecimal(ps, i++, rating10);
            setDecimal(ps, i++, rating10);
            ps.setString(i++, today);
            for (BigDecimal b : buzz) setDecimal(ps, i++, b);
            setKey(ps, i, row);
            int updated = ps.executeUpdate();
            connection.commit();
            return updated > 0;
        }
    }

    // ---- helpers ----

    /** "Action,Drama" (AuraService/TMDB) -> "Action, Drama" (the table's convention). */
    static String formatGenre(String genre) {
        if (genre == null || genre.isBlank()) return null;
        List<String> parts = new ArrayList<>();
        for (String p : genre.split(",")) if (!p.isBlank()) parts.add(p.trim());
        return parts.isEmpty() ? null : String.join(", ", parts);
    }

    private static String whereKey() {
        return " WHERE movie_name = ? AND release_date = ? AND language IS NOT DISTINCT FROM ?";
    }

    private static void setKey(PreparedStatement ps, int start, RowState row) throws SQLException {
        ps.setString(start, row.movieName());
        ps.setString(start + 1, row.releaseDate());
        ps.setString(start + 2, row.language());
    }

    private static void setDecimal(PreparedStatement ps, int idx, BigDecimal v) throws SQLException {
        if (v == null) ps.setNull(idx, Types.NUMERIC); else ps.setBigDecimal(idx, v);
    }

    private static String[] quoted(String[] cols) {
        String[] out = new String[cols.length];
        for (int i = 0; i < cols.length; i++) out[i] = q(cols[i]);
        return out;
    }

    private static String q(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    public void rollback() {
        try {
            connection.rollback();
        } catch (SQLException ignored) {}
    }

    @Override
    public void close() throws SQLException {
        if (connection != null && !connection.isClosed()) connection.close();
    }
}
