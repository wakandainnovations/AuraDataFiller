package com.lit.fire.flame.weekly;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Reads the Whistle site's /data/whistle-scores.json: for every film on the site, the Whistle %
 * and the daily buzz (0-100) exactly as its film page shows them. The site computes both
 * (whistle-site src/lib/score.ts and src/lib/buzz.ts); this only reads them, so nothing here
 * re-implements either formula.
 */
public class WhistleSiteClient {

    /** One film as the site shows it. {@code whistle} is 0-100 or null; {@code buzz} maps day -> 0-100. */
    public record WhistleFilm(String slug, Long auraId, String auraName, String title, List<String> aka,
                              String language, String releaseDate, Integer whistle, Map<LocalDate, Integer> buzz) {}

    private final String url;
    private final Duration timeout;
    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();

    public WhistleSiteClient(String url, Duration timeout) {
        this.url = url;
        this.timeout = timeout;
        // HTTP/1.1: the default HTTP/2 upgrade attempt gets no answer from the Astro/Vite dev server
        // (which serves the site), so the request would just hang until the timeout.
        this.http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(timeout)
            .build();
    }

    public List<WhistleFilm> fetchFilms() throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
            .timeout(timeout)
            .header("Accept", "application/json")
            .header("User-Agent", "AuraDataFiller")
            .GET()
            .build();
        HttpResponse<String> response;
        try {
            // sendAsync().get(timeout) rather than send(): send() has been seen to hang past its
            // request timeout (see BoxOfficeMojoParser).
            response = http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .get(timeout.toMillis() + 5_000, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            throw new IOException("Whistle site request failed (" + url + "): " + e.getMessage(), e);
        }
        if (response.statusCode() != 200) {
            throw new IOException("Whistle site returned HTTP " + response.statusCode() + " for " + url);
        }
        return parse(response.body());
    }

    List<WhistleFilm> parse(String body) throws IOException {
        JsonNode root = mapper.readTree(body);
        JsonNode films = root.path("films");
        if (!films.isArray()) throw new IOException("Unexpected Whistle response: no \"films\" array");
        List<WhistleFilm> out = new ArrayList<>();
        for (JsonNode f : films) {
            List<String> aka = new ArrayList<>();
            for (JsonNode a : f.path("aka")) aka.add(a.asText());
            Map<LocalDate, Integer> buzz = new HashMap<>();
            for (Iterator<Map.Entry<String, JsonNode>> it = f.path("buzz").fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                if (e.getValue().isNumber()) buzz.put(LocalDate.parse(e.getKey()), e.getValue().asInt());
            }
            out.add(new WhistleFilm(
                text(f, "slug"),
                f.path("auraId").isNumber() ? f.path("auraId").asLong() : null,
                text(f, "auraName"),
                text(f, "title"),
                aka,
                text(f, "language"),
                text(f, "releaseDate"),
                f.path("whistle").isNumber() ? f.path("whistle").asInt() : null,
                buzz));
        }
        return out;
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.path(field);
        return v.isNull() || v.isMissingNode() ? null : v.asText();
    }

    /** Lower-case, accents and punctuation dropped: "O.M: Operation Mole" -> "o m operation mole". */
    static String normalize(String s) {
        if (s == null) return "";
        return java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKD)
            .replaceAll("\\p{M}", "")
            .toLowerCase(Locale.ROOT)
            .replaceAll("[^\\p{L}\\p{N}]+", " ")
            .trim();
    }
}
