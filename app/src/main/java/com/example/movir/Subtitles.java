package com.example.movir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Fetches the English subtitle the web player would have used, without the web player.
 *
 * This is the part that looked impossible from the HLS side. The stream carries no subtitle
 * rendition at all, yet the player does show subtitles, so they must come from somewhere
 * else. They do: the bundle queries OpenSubtitles directly.
 *
 *   GET  https://rest.opensubtitles.org/search/episode-<e>/imdbid-<tt>/season-<s>
 *          /sublanguageid-eng
 *   POST /api/player/subtitle?id=<IDSubtitleFile>&enc=...   <- needs the page's ticket
 *
 * The POST is ticket-gated per page load, which is why it is not used here. The search
 * result also carries SubDownloadLink, a plain .gz of the .srt that needs no key and no
 * session. So the app downloads that and writes it to shared storage, where VLC can open it
 * as a local file. No player, no ticket, no dependency on the site staying open.
 *
 * Measured on His Dark Materials S01E02 (tt5607976): 18 English tracks, best one 113,248
 * downloads, 19,298 bytes gzipped.
 *
 * Everything here is plain Java on purpose, so it can be compiled and run on a desktop JVM
 * exactly as it runs on the phone. There is no Android dependency.
 */
final class Subtitles {

    private static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/124.0.0.0 Mobile Safari/537.36";

    private Subtitles() {
    }

    /**
     * Highest-downloaded English SRT for one episode, as WebVTT. Returns null when the
     * service has nothing, is unreachable, or the deadline passes first — the caller then
     * opens VLC without subtitles rather than blocking playback on a third party.
     *
     * @param deadline absolute System.currentTimeMillis() after which to give up
     */
    static String fetchEnglish(String imdb, int season, int episode, long deadline) {
        String srt = fetchEnglishSrt(imdb, season, episode, deadline);
        return srt == null ? null : srtToVtt(srt);
    }

    /**
     * Same search, but the original SRT text. This is the form the phone needs: VLC reads
     * "subtitles_location" as a local file path, so the caller writes these bytes to disk
     * and hands VLC that path. VTT would work too, but SRT is what the service returns and
     * every VLC build parses it, so there is no reason to convert on the way to a file.
     */
    static String fetchEnglishSrt(String imdb, int season, int episode, long deadline) {
        if (imdb == null || imdb.isEmpty()) return null;
        try {
            String path = season > 0
                    ? "episode-" + episode + "/imdbid-" + imdb + "/season-" + season
                    : "imdbid-" + imdb;
            String json = getText(
                    "https://rest.opensubtitles.org/search/" + path + "/sublanguageid-eng",
                    deadline);
            if (json == null) return null;

            List<Map<String, String>> results = new Reader(json).arrayOfObjects();
            Map<String, String> best = null;
            int bestDownloads = -1;
            for (Map<String, String> entry : results) {
                // This API returns SRT only; anything else would need a different parser.
                String format = entry.get("SubFormat");
                if (format != null && !"srt".equalsIgnoreCase(format)) continue;
                int downloads = parseInt(entry.get("SubDownloadsCnt"));
                if (downloads > bestDownloads) {
                    bestDownloads = downloads;
                    best = entry;
                }
            }
            if (best == null) return null;

            String link = best.get("SubDownloadLink");
            if (link == null || link.isEmpty()) return null;

            byte[] raw = getBytes(link, deadline);
            if (raw == null) return null;
            return decode(raw);
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ network

    private static HttpURLConnection open(String url, long deadline) throws IOException {
        int budget = (int) Math.max(600, Math.min(8000, deadline - System.currentTimeMillis()));
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(Math.min(budget, 3500));
        c.setReadTimeout(budget);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", USER_AGENT);
        // The service's documented placeholder; it rejects requests without one.
        c.setRequestProperty("X-User-Agent", "TemporaryUserAgent");
        c.setRequestProperty("Accept", "*/*");
        return c;
    }

    private static String getText(String url, long deadline) {
        byte[] bytes = getBytes(url, deadline);
        return bytes == null ? null : decode(bytes);
    }

    private static byte[] getBytes(String url, long deadline) {
        HttpURLConnection c = null;
        try {
            c = open(url, deadline);
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) return null;
            return readAll(c.getInputStream());
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try (InputStream s = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
            byte[] buf = new byte[16384];
            int n;
            while ((n = s.read(buf)) > 0) {
                out.write(buf, 0, n);
                // A subtitle is never huge; refuse anything pathological.
                if (out.size() > 4 * 1024 * 1024) break;
            }
            return out.toByteArray();
        }
    }

    /**
     * SubDownloadLink serves gzip with a .gz name but no Content-Encoding header, so the
     * bytes arrive still compressed and HttpURLConnection does not unwrap them.
     */
    private static String decode(byte[] raw) {
        if (raw == null || raw.length == 0) return null;
        if ((raw[0] & 0xFF) == 0x1F && (raw[1] & 0xFF) == 0x8B) {
            try (GZIPInputStream gz = new GZIPInputStream(
                    new java.io.ByteArrayInputStream(raw))) {
                return new String(readAll(gz), StandardCharsets.UTF_8);
            } catch (IOException e) {
                return null;
            }
        }
        // Some links hand back a zip instead; not worth carrying a zip parser for.
        if (raw[0] == 'P' && raw[1] == 'K') return null;
        return new String(raw, StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ format

    /**
     * SRT to WebVTT. The two formats are close but not identical: VTT needs a signature
     * line, a dot instead of a comma in the millisecond separator, and no cue numbers.
     * SRT files in the wild also carry ASS positioning tags and <font> markup, neither of
     * which VTT understands.
     */
    static String srtToVtt(String srt) {
        if (srt == null) return null;
        String text = srt.replace("\uFEFF", "")
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .replace("\u00a0", " ");

        StringBuilder out = new StringBuilder("WEBVTT\n\n");
        int cues = 0;
        for (String block : text.split("\n\\s*\n")) {
            String[] lines = block.split("\n");
            int timeLine = -1;
            for (int i = 0; i < lines.length; i++) {
                if (lines[i].contains("-->")) {
                    timeLine = i;
                    break;
                }
            }
            if (timeLine < 0) continue;

            String row = lines[timeLine];
            int arrow = row.indexOf("-->");
            String start = stamp(row.substring(0, arrow));
            String end = stamp(row.substring(arrow + 3));
            if (start == null || end == null) continue;

            out.append(start).append(" --> ").append(end).append('\n');
            for (int i = timeLine + 1; i < lines.length; i++) {
                String line = lines[i]
                        .replaceAll("\\{\\\\[^}]*\\}", "")
                        .replaceAll("</?font[^>]*>", "")
                        .replaceAll("<\\s*/?\\s*(?i)(font|span|div)[^>]*>", "");
                out.append(line).append('\n');
            }
            out.append('\n');
            cues++;
        }
        return cues == 0 ? null : out.toString();
    }

    /** "00:01:23,456" or "01:23,456" (or with trailing coordinates) to "00:01:23.456". */
    private static String stamp(String raw) {
        String token = raw.trim().split("\\s+")[0].replace(',', '.');
        String[] p = token.split(":");
        if (p.length == 2) {
            p = new String[]{"00", p[0], p[1]};
        } else if (p.length != 3) {
            return null;
        }
        if (p[0].length() == 1) p[0] = "0" + p[0];
        if (p[1].length() == 1) p[1] = "0" + p[1];
        int dot = p[2].indexOf('.');
        if (dot < 0) {
            p[2] = pad(p[2], 2) + ".000";
        } else {
            String sec = p[2].substring(0, dot);
            String ms = p[2].substring(dot + 1).replaceAll("[^0-9]", "");
            while (ms.length() < 3) ms = ms + "0";
            if (ms.length() > 3) ms = ms.substring(0, 3);
            p[2] = pad(sec, 2) + "." + ms;
        }
        return p[0] + ":" + p[1] + ":" + p[2];
    }

    private static String pad(String s, int width) {
        String v = s;
        while (v.length() < width) v = "0" + v;
        return v;
    }

    private static int parseInt(String s) {
        if (s == null) return 0;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ------------------------------------------------------------------ json

    /**
     * The response is a flat array of flat objects, so a full JSON library is not worth a
     * dependency — and org.json is a stub on a desktop JVM, which would make this class
     * untestable outside Android. This reads exactly what the search endpoint emits.
     */
    private static final class Reader {
        private final String s;
        private int i;

        Reader(String s) {
            this.s = s == null ? "" : s;
        }

        private void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        private char peek() {
            ws();
            return i < s.length() ? s.charAt(i) : '\0';
        }

        private void expect(char c) throws IOException {
            ws();
            if (i >= s.length() || s.charAt(i) != c) {
                throw new IOException("json: expected " + c + " at " + i);
            }
            i++;
        }

        private String string() throws IOException {
            expect('"');
            StringBuilder b = new StringBuilder();
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c != '\\') {
                    b.append(c);
                    continue;
                }
                char e = s.charAt(i++);
                switch (e) {
                    case 'n': b.append('\n'); break;
                    case 't': b.append('\t'); break;
                    case 'r': b.append('\r'); break;
                    case 'b': b.append('\b'); break;
                    case 'f': b.append('\f'); break;
                    case 'u':
                        if (i + 4 <= s.length()) {
                            b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            i += 4;
                        }
                        break;
                    default: b.append(e);
                }
            }
            throw new IOException("json: unterminated string");
        }

        private String value() throws IOException {
            char c = peek();
            if (c == '"') return string();
            if (c == '{' || c == '[') {
                skipValue();
                return "";
            }
            StringBuilder b = new StringBuilder();
            while (i < s.length() && ",}]".indexOf(s.charAt(i)) < 0) {
                b.append(s.charAt(i++));
            }
            return b.toString().trim();
        }

        private void skipValue() throws IOException {
            char open = peek();
            char close = open == '{' ? '}' : ']';
            int depth = 0;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == '"') {
                    string();
                    continue;
                }
                if (c == open) {
                    depth++;
                    i++;
                } else if (c == close) {
                    depth--;
                    i++;
                    if (depth == 0) return;
                } else {
                    i++;
                }
            }
            throw new IOException("json: unterminated value");
        }

        private Map<String, String> object() throws IOException {
            Map<String, String> m = new LinkedHashMap<>();
            expect('{');
            while (peek() != '}') {
                String key = string();
                expect(':');
                m.put(key, value());
                if (peek() == ',') i++;
            }
            expect('}');
            return m;
        }

        List<Map<String, String>> arrayOfObjects() throws IOException {
            List<Map<String, String>> list = new ArrayList<>();
            expect('[');
            while (peek() != ']') {
                list.add(object());
                if (peek() == ',') i++;
            }
            expect(']');
            return list;
        }
    }
}
