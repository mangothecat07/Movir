package com.example.movir;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A loopback HTTP proxy on 127.0.0.1, existing solely so VLC can play what the web player
 * plays. Nothing here is speculative: each rule below was measured against the live servers.
 *
 * What makes the sniffed URL useless to VLC on its own:
 *
 *  1. It needs a Referer. Measured on server "bang": the master returns 200 with
 *     "Referer: https://bingeapi.st/" and 404 without it; the variant playlist is 404
 *     without it; the segments are 403 without it. An ACTION_VIEW intent carries a URL
 *     but no headers, so VLC cannot supply this no matter what it is told.
 *  2. The master playlist is XOR'd and served as .txt. The same 32-byte key on every
 *     request (it is baked into the player's bundle), so it is decrypted here.
 *  3. Segments live on a different host and are disguised as .html with a text/html
 *     content type, though the bytes are fMP4 (00 00 00 18 + ftyp). VLC is fine with a
 *     corrected content type, but not with a 403.
 *
 * So this fetches with the right headers, decrypts when needed, and rewrites every URI in
 * the playlist back to itself. VLC then only ever talks to 127.0.0.1.
 *
 * Deliberately limited to HLS. DASH (.mpd) is passed through untouched, because rewriting
 * SegmentTemplate/SegmentList URIs is a different job and no provider here needed it.
 */
final class StreamProxy {

    /**
     * Fixed 32-byte XOR key recovered from the player bundle of bingeapi.st. It is a
     * constant there, not derived per session; the .txt response only decodes to #EXTM3U
     * with exactly these bytes, in this order.
     */
    private static final byte[] KEY = {
            93, 98, (byte) 209, (byte) 200, 117, (byte) 153, 117, (byte) 214,
            (byte) 237, 28, 19, (byte) 135, (byte) 180, (byte) 216, 114, 36,
            (byte) 196, (byte) 150, (byte) 148, (byte) 185, (byte) 162, 79, (byte) 130, 23,
            (byte) 201, (byte) 239, (byte) 194, (byte) 191, 39, (byte) 240, 91, (byte) 195
    };

    private static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/124.0.0.0 Mobile Safari/537.36";

    private static volatile StreamProxy active;

    private final ServerSocket server;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final String sourceUrl;
    private final String referer;
    private volatile boolean closed;

    /**
     * A WebVTT subtitle served from this loopback server. The phone build no longer uses
     * this for VLC: VLC turns "subtitles_location" into a local file path, so the app
     * writes the SRT to shared storage instead. Kept because the desktop harness exercises
     * the loopback HTTP layer through it.
     */
    private volatile byte[] subtitle;

    private StreamProxy(String sourceUrl, String referer) throws IOException {
        this.sourceUrl = sourceUrl;
        this.referer = referer;
        this.server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        Thread accept = new Thread(this::acceptLoop, "stream-proxy");
        accept.setDaemon(true);
        accept.start();
    }

    /** Starts a proxy for one captured stream and makes it the active one. */
    static StreamProxy start(String sourceUrl, String referer) throws IOException {
        stopActive();
        StreamProxy proxy = new StreamProxy(sourceUrl, referer);
        active = proxy;
        return proxy;
    }

    static void stopActive() {
        StreamProxy old = active;
        active = null;
        if (old != null) old.stop();
    }

    /** What VLC is handed. The name matters only to VLC's own format sniffing. */
    String localUrl() {
        return "http://127.0.0.1:" + server.getLocalPort() + "/master.m3u8";
    }

    /** Publishes a subtitle at /subtitles/en.vtt. Used by the desktop harness. */
    void setSubtitle(String vtt) {
        this.subtitle = vtt == null ? null : vtt.getBytes(StandardCharsets.UTF_8);
    }

    /** Loopback URL of the published subtitle, or null. Harness-only. */
    String subtitleUrl() {
        return subtitle == null ? null
                : "http://127.0.0.1:" + server.getLocalPort() + "/subtitles/en.vtt";
    }

    private void stop() {
        closed = true;
        try {
            server.close();
        } catch (IOException ignored) {
        }
        pool.shutdownNow();
    }

    // ---------------------------------------------------------------- server

    private void acceptLoop() {
        while (!closed) {
            try {
                Socket socket = server.accept();
                pool.execute(() -> handle(socket));
            } catch (IOException e) {
                if (closed) return;
            }
        }
    }

    private void handle(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(30000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String target = parts[1];

            String range = null;
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("Range")) {
                    range = line.substring(colon + 1).trim();
                }
            }

            String path = target;
            int q = path.indexOf('?');
            if (q >= 0) {
                path = path.substring(0, q);
            }

            // Served locally: the text was already fetched and converted, so this never
            // touches the network. VLC asks for it because the intent names it.
            if (path.equals("/subtitles/en.vtt")) {
                byte[] body = subtitle;
                if (body == null) {
                    writeEmpty(out, 404, "text/plain", "no subtitle");
                } else {
                    String head = "HTTP/1.0 200 OK\r\n"
                            + "Content-Type: text/vtt; charset=utf-8\r\n"
                            + "Content-Length: " + body.length + "\r\n"
                            + "Access-Control-Allow-Origin: *\r\n"
                            + "Connection: close\r\n\r\n";
                    out.write(head.getBytes(StandardCharsets.ISO_8859_1));
                    out.write(body);
                    out.flush();
                }
                return;
            }

            String remote = null;
            if (path.equals("/master.m3u8")) {
                remote = sourceUrl;
            } else if (path.startsWith("/s/")) {
                // /s/<base64url>.<ext> — the extension exists only to satisfy the player.
                String encoded = path.substring(3);
                int dot = encoded.lastIndexOf('.');
                if (dot > 0) encoded = encoded.substring(0, dot);
                remote = base64Decode(encoded);
            }

            if (remote == null) {
                writeEmpty(out, 404, "text/plain", "not found");
                return;
            }

            try {
                relay(remote, method, range, out);
            } catch (IOException e) {
                writeEmpty(out, 502, "text/plain", "upstream failed: " + e.getMessage());
            }
        } catch (IOException ignored) {
            // Client went away mid-request; nothing to do.
        }
    }

    // ---------------------------------------------------------------- upstream

    /**
     * Fetches one upstream URL and writes the proxy's answer. Playlists are buffered (they
     * are text, and their URIs need rewriting); media is streamed straight through so a
     * 348 KB segment is never held twice in memory.
     */
    private void relay(String url, String method, String range, OutputStream out) throws IOException {
        HttpURLConnection c = open(url, range);
        int code = c.getResponseCode();
        String type = c.getContentType();
        boolean playlistish = looksLikePlaylist(url, type);

        if (code >= 400) {
            // The obfuscated form is a rename of the plain one: master.txt is master.m3u8
            // XOR'd. If one is missing, the other usually is not.
            String retry = swapExtension(url);
            if (retry != null) {
                c.disconnect();
                c = open(retry, range);
                code = c.getResponseCode();
                type = c.getContentType();
                playlistish = looksLikePlaylist(retry, type);
            }
        }
        if (code < 200 || code >= 300) {
            writeEmpty(out, 502, "text/plain", "upstream HTTP " + code);
            return;
        }

        String finalUrl = c.getURL().toString();

        if (!playlistish) {
            streamThrough(c, code, method, out);
            return;
        }

        byte[] body = readAll(c.getInputStream());
        String playlist = asPlaylist(body);
        if (playlist == null) {
            streamThrough(c, code, method, out, body);
            return;
        }

        byte[] rewritten = rewrite(selectRenditions(playlist), finalUrl)
                .getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.0 200 OK\r\n"
                + "Content-Type: application/vnd.apple.mpegurl\r\n"
                + "Content-Length: " + rewritten.length + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        if (!"HEAD".equals(method)) out.write(rewritten);
        out.flush();
    }

    private HttpURLConnection open(String url, String range) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", USER_AGENT);
        // Must stay identity: the XOR was applied to the stored bytes, so a gzip stream
        // would decode to nothing useful.
        c.setRequestProperty("Accept-Encoding", "identity");
        if (referer != null && !referer.isEmpty()) {
            c.setRequestProperty("Referer", referer);
            String origin = referer;
            int slash = origin.indexOf('/', origin.indexOf("//") + 2);
            if (slash > 0) origin = origin.substring(0, slash);
            c.setRequestProperty("Origin", origin);
        }
        if (range != null) {
            // Measured: the segment hosts honour Range (206 + Content-Range). Passing it on
            // keeps seeking working instead of forcing a full re-download per seek.
            c.setRequestProperty("Range", range);
        }
        return c;
    }

    private static boolean looksLikePlaylist(String url, String type) {
        if (type != null) {
            String lower = type.toLowerCase(Locale.ROOT);
            if (lower.contains("mpegurl") || lower.contains("m3u")) return true;
        }
        String lower = url.toLowerCase(Locale.ROOT);
        int cut = lower.indexOf('?');
        if (cut >= 0) lower = lower.substring(0, cut);
        return lower.endsWith(".m3u8") || lower.endsWith(".m3u") || lower.endsWith(".txt");
    }

    /** Plain if it already starts with #EXTM3U, XOR'd copy if that decodes, else null. */
    private static String asPlaylist(byte[] data) {
        if (data.length < 7) return null;
        String plain = new String(data, StandardCharsets.UTF_8);
        if (plain.startsWith("#EXTM3U")) return plain;

        byte[] decoded = new byte[data.length];
        for (int i = 0; i < data.length; i++) {
            decoded[i] = (byte) (data[i] ^ KEY[i % KEY.length]);
        }
        String xored = new String(decoded, StandardCharsets.UTF_8);
        return xored.startsWith("#EXTM3U") ? xored : null;
    }

    private static String swapExtension(String url) {
        if (url.contains(".txt")) return url.replace(".txt", ".m3u8");
        if (url.contains(".m3u8")) return url.replace(".m3u8", ".txt");
        return null;
    }

    private void streamThrough(HttpURLConnection c, int code, String method, OutputStream out)
            throws IOException {
        streamThrough(c, code, method, out, null);
    }

    /**
     * Copies the upstream body verbatim. The content type is corrected only when upstream
     * mislabels media as text/html, which the segment hosts do.
     */
    private void streamThrough(HttpURLConnection c, int code, String method, OutputStream out,
                               byte[] alreadyRead) throws IOException {
        String type = c.getContentType();
        if (type == null || type.toLowerCase(Locale.ROOT).startsWith("text/")) {
            type = "application/octet-stream";
        }
        long length = alreadyRead != null ? alreadyRead.length : c.getContentLengthLong();
        String contentRange = c.getHeaderField("Content-Range");

        StringBuilder head = new StringBuilder(160);
        head.append("HTTP/1.0 ").append(code).append(code == 206 ? " Partial Content" : " OK")
                .append("\r\n")
                .append("Content-Type: ").append(type).append("\r\n");
        if (length >= 0) head.append("Content-Length: ").append(length).append("\r\n");
        if (contentRange != null) head.append("Content-Range: ").append(contentRange).append("\r\n");
        head.append("Accept-Ranges: bytes\r\n")
                .append("Access-Control-Allow-Origin: *\r\n")
                .append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));

        if ("HEAD".equals(method)) {
            out.flush();
            return;
        }

        if (alreadyRead != null) {
            out.write(alreadyRead);
        } else {
            try (InputStream body = c.getInputStream()) {
                byte[] chunk = new byte[32 * 1024];
                int n;
                while ((n = body.read(chunk)) != -1) {
                    out.write(chunk, 0, n);
                }
            }
        }
        out.flush();
    }

    // ---------------------------------------------------------------- rendition choice

    /**
     * Height of the rung handed to VLC. The providers offer 360p/720p/1080p/2160p, and the
     * 2160p rung is HEVC HDR at 23 Mbps — the one most likely to stutter on a phone and
     * the one almost never wanted. Capping here is also the only place it can be done: an
     * ACTION_VIEW intent carries no quality preference, so VLC would otherwise take the
     * top rung or decide by tuning heuristics mid-stream.
     */
    private static final int PREFERRED_HEIGHT = 1080;

    /**
     * Reduces a master playlist to one video rung plus the renditions it references, and
     * makes English the default where the provider ships audio or subtitle tracks.
     *
     * Variants and media renditions are guarded by the same rule: a rendition that is not
     * referenced by the kept variant is dropped, because leaving stray #EXT-X-MEDIA lines
     * behind makes players advertise tracks whose group no longer exists.
     */
    private static String selectRenditions(String playlist) {
        String[] lines = playlist.split("\n", -1);

        int chosen = -1;
        int chosenHeight = -1;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (!line.startsWith("#EXT-X-STREAM-INF")) continue;
            int height = heightOf(line);
            if (height <= 0) continue;
            if (chosen < 0 || closerToPreferred(height, chosenHeight)) {
                chosen = i;
                chosenHeight = height;
            }
        }
        // Not a master playlist: a media playlist, or something unexpected. Leave it alone.
        if (chosen < 0) return playlist;

        String kept = lines[chosen];
        java.util.Set<String> groups = new java.util.HashSet<>();
        for (String attribute : new String[]{"AUDIO", "SUBTITLES", "CLOSED-CAPTIONS"}) {
            String value = attributeValue(kept, attribute);
            if (value != null) groups.add(value);
        }

        StringBuilder out = new StringBuilder(playlist.length());
        // The URI of a variant is the next non-empty line after its tag, so the decision
        // has to cover both lines: dropping only the tag leaves an orphan URI, which is
        // invalid HLS and was observed in the first version of this filter.
        int pending = 0; // 0 = nothing, 1 = keep next URI, 2 = drop next URI
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();

            if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                if (i == chosen) {
                    out.append(line).append('\n');
                    pending = 1;
                } else {
                    pending = 2;
                }
                continue;
            }

            if (pending != 0) {
                if (trimmed.isEmpty()) {
                    if (pending == 1) out.append(line).append('\n');
                    continue;
                }
                if (!trimmed.startsWith("#")) {
                    if (pending == 1) out.append(line).append('\n');
                    pending = 0;
                    continue;
                }
                pending = 0; // the variant had no URI; fall through and treat this as a tag
            }

            if (trimmed.startsWith("#EXT-X-MEDIA")) {
                String group = attributeValue(trimmed, "GROUP-ID");
                if (group != null && groups.contains(group)) {
                    out.append(preferEnglish(trimmed)).append('\n');
                }
                continue;
            }
            out.append(line).append('\n');
        }
        return out.toString();
    }

    /** True if {@code height} is a better match for PREFERRED_HEIGHT than {@code current}. */
    private static boolean closerToPreferred(int height, int current) {
        if (height == PREFERRED_HEIGHT) return true;
        boolean under = height < PREFERRED_HEIGHT;
        boolean currentUnder = current < PREFERRED_HEIGHT;
        // Prefer the largest rung that does not exceed the target...
        if (under && currentUnder) return height > current;
        if (under) return true;
        if (currentUnder) return false;
        // ...and if every rung is above it, the smallest one.
        return height < current;
    }

    private static int heightOf(String streamInf) {
        String resolution = attributeValue(streamInf, "RESOLUTION");
        if (resolution == null) return -1;
        int x = resolution.indexOf('x');
        if (x < 0) return -1;
        try {
            return Integer.parseInt(resolution.substring(x + 1).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Reads an attribute from a tag line. HLS quotes some attributes (NAME="ENGLISH 2.0")
     * and leaves others bare (RESOLUTION=1920x1080, DEFAULT=YES), so both forms are
     * accepted — requiring quotes silently returned null for RESOLUTION, which is exactly
     * how the first version of this filter failed to drop the 4K rung.
     */
    private static String attributeValue(String line, String attribute) {
        int at = line.indexOf(attribute + "=");
        if (at < 0) return null;
        // Guard against matching a longer attribute name that ends with this one.
        if (at > 0) {
            char before = line.charAt(at - 1);
            if (before != ',' && before != ':') return null;
        }
        int start = at + attribute.length() + 1;
        if (start >= line.length()) return null;
        if (line.charAt(start) == '"') {
            int end = line.indexOf('"', start + 1);
            return end > start ? line.substring(start + 1, end) : null;
        }
        int end = line.indexOf(',', start);
        if (end < 0) end = line.length();
        String value = line.substring(start, end).trim();
        return value.isEmpty() ? null : value;
    }

    /**
     * Makes the English audio or subtitle rendition the default, and demotes the others.
     * Only meaningful when the provider ships more than one; with a single track this is a
     * no-op.
     */
    private static String preferEnglish(String mediaLine) {
        String language = attributeValue(mediaLine, "LANGUAGE");
        String name = attributeValue(mediaLine, "NAME");
        boolean english = (language != null && language.toLowerCase(Locale.ROOT).startsWith("en"))
                || (language == null && name != null
                && name.toLowerCase(Locale.ROOT).contains("english"));
        String result = withAttribute(mediaLine, "DEFAULT", english ? "YES" : "NO");
        return withAttribute(result, "AUTOSELECT", "YES");
    }

    private static String withAttribute(String line, String attribute, String value) {
        int at = line.indexOf(attribute + "=");
        if (at < 0) return line;
        int end = line.indexOf(',', at);
        if (end < 0) end = line.length();
        return line.substring(0, at) + attribute + "=" + value + line.substring(end);
    }

    // ---------------------------------------------------------------- rewriting

    /**
     * Every URI in the playlist is replaced with a proxy URL, including the ones inside
     * tags (#EXT-X-MEDIA, #EXT-X-MAP, #EXT-X-KEY), because they need the Referer too.
     * Measured: the master's audio track and an fMP4 init segment both live on the
     * segment host, so missing them would break playback just as surely as missing a
     * segment.
     */
    private String rewrite(String playlist, String base) {
        StringBuilder out = new StringBuilder(playlist.length() + 512);
        for (String raw : playlist.split("\n", -1)) {
            String line = raw.trim();
            if (line.isEmpty()) {
                out.append('\n');
            } else if (line.startsWith("#")) {
                out.append(rewriteTagUris(line, base)).append('\n');
            } else {
                out.append(localise(line, base)).append('\n');
            }
        }
        return out.toString();
    }

    private String rewriteTagUris(String line, String base) {
        StringBuilder sb = new StringBuilder(line.length() + 160);
        int from = 0;
        while (true) {
            int at = line.indexOf("URI=\"", from);
            if (at < 0) {
                sb.append(line, from, line.length());
                return sb.toString();
            }
            int end = line.indexOf('"', at + 5);
            if (end < 0) {
                sb.append(line, from, line.length());
                return sb.toString();
            }
            sb.append(line, from, at + 5);
            sb.append(localise(line.substring(at + 5, end), base));
            from = end;
        }
    }

    private String localise(String uri, String base) {
        String absolute;
        try {
            absolute = new URL(new URL(base), uri).toString();
        } catch (IOException e) {
            return uri;
        }
        // The extension is not decoration. HLS players decide "playlist or segment" from
        // it: ffmpeg refuses a segment whose extension is not in its allow-list, and
        // measured exactly that against /s?u=... with no extension. So every proxied URI
        // carries a suffix that describes what it actually is.
        return "http://127.0.0.1:" + server.getLocalPort() + "/s/"
                + base64Encode(absolute) + "." + extensionHint(absolute);
    }

    /**
     * Playlists are labelled .m3u8 even when they arrive as .txt, because the players treat
     * any non-.m3u8 URI as a segment. Segments that the provider disguised as .html get
     * .ts: it is the generic extension every HLS player accepts, and the fMP4 bytes inside
     * are probed by content, not by name.
     */
    private static String extensionHint(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        int cut = lower.indexOf('?');
        if (cut >= 0) lower = lower.substring(0, cut);
        if (lower.endsWith(".m3u8") || lower.endsWith(".m3u") || lower.endsWith(".txt")) {
            return "m3u8";
        }
        if (lower.endsWith(".mp4")) return "mp4";
        if (lower.endsWith(".m4s")) return "m4s";
        if (lower.endsWith(".m4a")) return "m4a";
        if (lower.endsWith(".aac")) return "aac";
        if (lower.endsWith(".mp3")) return "mp3";
        if (lower.endsWith(".vtt")) return "vtt";
        if (lower.endsWith(".mpd")) return "mpd";
        return "ts";
    }

    // ---------------------------------------------------------------- plumbing

    private static String base64Encode(String s) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String base64Decode(String s) {
        if (s == null) return null;
        try {
            return new String(Base64.getUrlDecoder().decode(s), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(80);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
            if (buf.size() > 8192) break;
        }
        if (b == -1 && buf.size() == 0) return null;
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        byte[] chunk = new byte[16 * 1024];
        int n;
        while ((n = in.read(chunk)) != -1) {
            out.write(chunk, 0, n);
        }
        return out.toByteArray();
    }

    private static void writeEmpty(OutputStream out, int code, String type, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String reason = code == 404 ? " Not Found" : code == 206 ? " Partial Content" : " Error";
        String head = "HTTP/1.0 " + code + reason + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(bytes);
        out.flush();
    }
}
