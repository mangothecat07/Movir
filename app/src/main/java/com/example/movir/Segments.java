package com.example.movir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Finds where an episode's intro ends, so VLC can be pushed past it.
 *
 * The provider's own player draws a "Skip Intro" button, and the data behind it is not
 * secret: the player bundle calls TheIntroDB directly, keyed by TMDB id plus season and
 * episode. That is a public endpoint with no key and no ticket.
 *
 *   GET https://api.theintrodb.org/v3/media?tmdb_id=68507&season=1&episode=2
 *   200 {"tmdb_id":68507,"type":"tv","season":1,"episode":2,
 *        "intro":[{"start_ms":128226,"end_ms":217548}],
 *        "credits":[{"start_ms":3283000,"end_ms":null}]}
 *
 * The ms suffix matters: the provider's bundle maps these onto `start`/`end`, but the wire
 * format is milliseconds. Both are handled as milliseconds here, because that is what VLC's
 * seek takes.
 *
 * Plain Java, no Android imports, so the desktop harness compiles and runs exactly this code.
 */
final class Segments {

    private static final String ENDPOINT = "https://api.theintrodb.org/v3/media";
    private static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/124.0 Mobile Safari/537.36";

    /**
     * The provider's own window. Its bundle returns the button while
     * start <= t < start + 0.75 * (end - start), and the button seeks to `end`.
     */
    static final double BUTTON_SPAN = 0.75;
    /** Fire one second after the button appears. */
    static final long SKIP_DELAY_MS = 1000;
    /** Stop one second before the button disappears. */
    static final long SKIP_MARGIN_MS = 1000;

    /**
     * The interval in which this app will seek: {openMs, closeMs}, half-open on both ends as
     * milliseconds. Null when the segment is too short to have one — a 2 s intro leaves no
     * room between the margins, and skipping it would be indistinguishable from a glitch.
     */
    static long[] skipWindow(long startMs, long endMs) {
        if (endMs <= startMs) return null;
        long open = startMs + SKIP_DELAY_MS;
        long close = startMs + (long) ((endMs - startMs) * BUTTON_SPAN) - SKIP_MARGIN_MS;
        return close > open ? new long[]{open, close} : null;
    }

    /** True while the button would be showing, minus the requested margins. */
    static boolean inSkipWindow(long positionMs, long startMs, long endMs) {
        long[] window = skipWindow(startMs, endMs);
        return window != null && positionMs >= window[0] && positionMs < window[1];
    }

    /**
     * The earliest content position the picture can be at, given the media timeline the
     * player has asked the proxy for.
     *
     * VLC's adaptive demuxer keeps a bounded cache: DefaultBufferingLogic in the adaptive
     * module caps it at DEFAULT_MAX_BUFFERING = 30 s for VOD. It asks the proxy for a
     * segment when its cache no longer covers it, so a request for the segment that starts
     * at {@code servedStartMs} means the picture is at {@code servedStartMs - 30 s} at the
     * earliest. On a link that keeps the cache full that is also the latest, which is what
     * makes this the skip clock: on a slow link the picture is further on, so the skip only
     * ever lands later, never before the intro.
     *
     * The segment's *start* is the right point, not its end: the request means the cache
     * ends there. A negative value means no segment has been requested yet.
     */
    static long bufferBound(long servedStartMs, long readAheadMs) {
        if (servedStartMs < 0) return -1;
        long bound = servedStartMs - Math.max(readAheadMs, 0);
        return bound < 0 ? 0 : bound;
    }

    /** No segments, or the lookup failed. Callers treat both the same: nothing to skip. */
    static long[] intro(String tmdbId, int season, int episode, long deadline) {
        if (tmdbId == null || tmdbId.isEmpty()) return null;
        try {
            StringBuilder url = new StringBuilder(ENDPOINT)
                    .append("?tmdb_id=").append(URLEncoder.encode(tmdbId, "UTF-8"));
            if (season > 0 && episode > 0) {
                url.append("&season=").append(season).append("&episode=").append(episode);
            }
            return parse(fetch(url.toString(), deadline));
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Returns {startMs, endMs} for the first intro entry that has a usable end, or null.
     * Entries without an end cannot be skipped to, so they are ignored rather than guessed.
     */
    static long[] parse(String json) {
        if (json == null) return null;
        int key = json.indexOf("\"intro\"");
        if (key < 0) return null;
        int open = json.indexOf('[', key);
        if (open < 0) return null;
        int close = json.indexOf(']', open);
        if (close < 0) return null;
        String array = json.substring(open, close);

        int from = 0;
        while (true) {
            int startKey = array.indexOf("\"start_ms\"", from);
            if (startKey < 0) return null;
            int endKey = array.indexOf("\"end_ms\"", startKey);
            if (endKey < 0) return null;
            long start = value(array, startKey);
            long end = value(array, endKey);
            if (start >= 0 && end > start) return new long[]{start, end};
            from = endKey + 8;
        }
    }

    /** The integer after the key's colon, or -1 for null/missing/garbage. */
    private static long value(String body, int keyAt) {
        int colon = body.indexOf(':', keyAt);
        if (colon < 0) return -1;
        int i = colon + 1;
        while (i < body.length() && (body.charAt(i) == ' ' || body.charAt(i) == '\t')) i++;
        if (i >= body.length() || !Character.isDigit(body.charAt(i))) return -1;
        long n = 0;
        while (i < body.length() && Character.isDigit(body.charAt(i)) && n < 100_000_000_000L) {
            n = n * 10 + (body.charAt(i) - '0');
            i++;
        }
        return n;
    }

    private static String fetch(String url, long deadline) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            int budget = (int) Math.max(500, deadline - System.currentTimeMillis());
            c.setConnectTimeout(budget);
            c.setReadTimeout(budget);
            c.setUseCaches(false);
            c.setRequestProperty("User-Agent", USER_AGENT);
            c.setRequestProperty("Accept", "application/json");
            if (c.getResponseCode() != 200) return null;
            return new String(readAll(c.getInputStream()), StandardCharsets.UTF_8);
        } finally {
            c.disconnect();
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try (InputStream s = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(512);
            byte[] buf = new byte[4096];
            int n;
            while ((n = s.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }
}
