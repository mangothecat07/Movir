package com.example.movir;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Runs the shipped classes on a desktop JVM, because none of them import Android. This is
 * the "simulate the app" step: the same Subtitles and StreamProxy bytecode the APK contains,
 * exercised against the live services and read back over HTTP like VLC would.
 */
public final class Harness {

    private static int passed;
    private static int failed;

    public static void main(String[] args) throws Exception {
        formatTests();
        segmentTests();
        liveSubtitle();
        proxyServesSubtitle();
        System.out.println("\n" + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            passed++;
            System.out.println("  PASS  " + name + (detail.isEmpty() ? "" : "  (" + detail + ")"));
        } else {
            failed++;
            System.out.println("  FAIL  " + name + (detail.isEmpty() ? "" : "  (" + detail + ")"));
        }
    }

    // ---------------------------------------------------------------- unit level

    private static void formatTests() {
        System.out.println("== SRT to WebVTT ==");
        String srt = "\uFEFF1\r\n"
                + "00:00:01,000 --> 00:00:03,500\r\n"
                + "<i>Hello</i> there\r\n"
                + "\r\n"
                + "2\r\n"
                + "00:00:04,250 --> 00:00:06,000 X1:100 X2:200\r\n"
                + "{\\an8}Second line\r\n"
                + "\r\n"
                + "3\r\n"
                + "01:23,456 --> 01:25,000\r\n"
                + "<font color=\"#ffffff\">Short stamp</font>\r\n";

        String vtt = Subtitles.srtToVtt(srt);
        check("has WEBVTT signature", vtt != null && vtt.startsWith("WEBVTT\n\n"), "");
        check("comma became dot", vtt.contains("00:00:01.000 --> 00:00:03.500"), "");
        check("cue numbers removed", !vtt.contains("\n2\n") && !vtt.contains("\n3\n"), "");
        check("ASS positioning stripped", vtt.contains("Second line") && !vtt.contains("\\an8"), "");
        check("font markup stripped", vtt.contains("Short stamp") && !vtt.contains("<font"), "");
        check("mm:ss expanded to hh:mm:ss", vtt.contains("00:01:23.456 --> 00:01:25.000"), "");
        check("trailing coordinates ignored", vtt.contains("00:00:04.250 --> 00:00:06.000"), "");
        check("italic markup kept", vtt.contains("<i>Hello</i> there"), "");

        check("empty input rejected", Subtitles.srtToVtt("nothing here") == null, "");
    }

    // ---------------------------------------------------------------- live level

    /**
     * The intro window is what drives the skip, and it comes from a third party, so the
     * parser is exercised against both a malformed payload and the real service. The live
     * case is the same call the app makes on launch.
     */
    private static void segmentTests() {
        System.out.println("\n== intro segments (TheIntroDB) ==");

        String real = "{\"tmdb_id\":68507,\"type\":\"tv\",\"season\":1,\"episode\":2,"
                + "\"intro\":[{\"start_ms\":128226,\"end_ms\":217548}],"
                + "\"credits\":[{\"start_ms\":3283000,\"end_ms\":null}]}";
        long[] w = Segments.parse(real);
        check("real payload parses", w != null && w.length == 2, w == null ? "null" : "");
        check("intro start is milliseconds", w != null && w[0] == 128226,
                w == null ? "" : String.valueOf(w[0]));
        check("intro end is milliseconds", w != null && w[1] == 217548,
                w == null ? "" : String.valueOf(w[1]));

        check("null end rejected",
                Segments.parse("{\"intro\":[{\"start_ms\":1,\"end_ms\":null}],"
                        + "\"credits\":[{\"start_ms\":5,\"end_ms\":9}]}") == null, "");
        check("empty intro rejected", Segments.parse("{\"intro\":[]}") == null, "");
        check("credits are not mistaken for an intro",
                Segments.parse("{\"credits\":[{\"start_ms\":5,\"end_ms\":9}]}") == null, "");
        check("first usable entry wins",
                Segments.parse("{\"intro\":[{\"start_ms\":1,\"end_ms\":null},"
                        + "{\"start_ms\":1000,\"end_ms\":2000}]}") != null, "");

        // The window mirrors the provider's button (first 75% of the segment) with a second
        // of margin at each end. For the real 128200->217548 segment that is [129226, 194217).
        long[] window = Segments.skipWindow(128226, 217548);
        check("skip window opens 1 s after the button",
                window != null && window[0] == 129226,
                window == null ? "null" : String.valueOf(window[0]));
        check("skip window closes 1 s before the button",
                window != null && window[1] == 194217,
                window == null ? "null" : String.valueOf(window[1]));
        check("one ms before the window is not skipped",
                !Segments.inSkipWindow(129225, 128226, 217548), "");
        check("first ms of the window is skipped",
                Segments.inSkipWindow(129226, 128226, 217548), "");
        check("last ms of the window is skipped",
                Segments.inSkipWindow(194216, 128226, 217548), "");
        check("first ms after the window is not skipped",
                !Segments.inSkipWindow(194217, 128226, 217548), "");
        check("a segment shorter than the margins has no window",
                Segments.skipWindow(0, 2000) == null, "");

        // The skip clock is the media the proxy has delivered, not the session's clock. VLC's
        // adaptive demuxer keeps at most 30 s cached, so a request for the segment starting
        // at S means the picture is at least S - 30 s in. Replay the decision loop against a
        // player that keeps its cache full, and against one that can barely buffer.
        check("bound is the requested start minus the read-ahead",
                Segments.bufferBound(100000, 30000) == 70000, "");
        check("bound never goes negative",
                Segments.bufferBound(10000, 30000) == 0, "");
        check("no request means no bound",
                Segments.bufferBound(-1, 30000) == -1, "");

        long healthyFire = -1;
        long starvedFire = -1;
        for (long picture = 0; picture <= 240000; picture += 200) {
            if (healthyFire < 0) {
                long served = (picture + 30000) / 4000 * 4000; // cache kept full
                if (Segments.inSkipWindow(
                        Segments.bufferBound(served, 30000), 128226, 217548)) {
                    healthyFire = picture;
                }
            }
            if (starvedFire < 0) {
                long served = (picture + 6000) / 4000 * 4000;  // barely buffered
                if (Segments.inSkipWindow(
                        Segments.bufferBound(served, 30000), 128226, 217548)) {
                    starvedFire = picture;
                }
            }
        }
        check("a full cache skips just after the intro starts",
                healthyFire >= 129226 && healthyFire <= 134000, healthyFire + " ms");
        check("a starved cache skips later, still inside the intro",
                starvedFire >= 129226 && starvedFire < 217548, starvedFire + " ms");

        // Measured on the phone: VLC published PLAYING at 21:53:15 and 21:53:52, but the
        // picture only reached 0 around 21:55:11 — it showed cue 00:39.268 while the session
        // stopwatch read 119 s. During that stall the proxy had requested up to 30 s of
        // media, so the bound stays at 0 and nothing fires.
        check("the bound is flat while the picture is stalled",
                Segments.bufferBound(30000, 30000) == 0, "");

        long started = System.currentTimeMillis();
        long[] live = Segments.intro("68507", 1, 2, started + 8000);
        long ms = System.currentTimeMillis() - started;
        check("live lookup returned a window", live != null, ms + " ms");
        if (live != null) {
            check("live window is ordered", live[1] > live[0], live[0] + " -> " + live[1]);
        }
    }

    private static void liveSubtitle() {
        System.out.println("\n== live OpenSubtitles fetch (His Dark Materials S01E02) ==");
        long started = System.currentTimeMillis();
        String vtt = Subtitles.fetchEnglish("tt5607976", 1, 2, started + 20000);
        long ms = System.currentTimeMillis() - started;

        check("subtitle returned", vtt != null, ms + " ms");
        if (vtt == null) return;

        int cues = vtt.split("\n\n").length - 1;
        check("is WebVTT", vtt.startsWith("WEBVTT"), String.valueOf(vtt.length()) + " chars");
        check("has cues", cues > 100, cues + " cues");
        check("timestamps use dots", vtt.contains(" --> ") && !vtt.matches("(?s).*\\d,\\d.*"), "");

        String[] lines = vtt.split("\n");
        int shown = 0;
        System.out.println("  --- first cues ---");
        for (String line : lines) {
            if (line.isEmpty()) continue;
            System.out.println("  " + line);
            if (++shown >= 9) break;
        }

        try {
            java.nio.file.Files.write(java.nio.file.Paths.get("en.vtt"),
                    vtt.getBytes(StandardCharsets.UTF_8));
            check("written to en.vtt", true, "for ffprobe");
        } catch (Exception e) {
            check("written to en.vtt", false, e.getMessage());
        }
    }

    private static void proxyServesSubtitle() throws Exception {
        System.out.println("\n== proxy serves the subtitle ==");
        String vtt = "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nProxy cue\n";
        StreamProxy proxy = StreamProxy.start("http://127.0.0.1:1/unused.m3u8", "https://bingeapi.st/");
        try {
            // The skip clock depends on the proxy knowing where each requested segment sits
            // in the media timeline, so index a real-shaped media playlist and a master.
            String media = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n"
                    + "#EXTINF:4.000,\nseg0.ts\n#EXTINF:3.500,\nseg1.ts\n";
            String[] rewritten = proxy.indexPlaylist(media, "http://example.invalid/x.m3u8")
                    .split("\n");
            long[] starts = {-2, -2};
            int seen = 0;
            for (String line : rewritten) {
                int at = line.indexOf("/s/");
                if (at >= 0 && seen < 2) starts[seen++] = proxy.startOfSegment(line.substring(at));
            }
            check("media playlist rows are indexed", seen == 2, seen + " rows");
            check("first segment starts at 0", starts[0] == 0, String.valueOf(starts[0]));
            check("second segment starts where the first ends",
                    starts[1] == 4000, String.valueOf(starts[1]));

            String master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nvariant.m3u8\n";
            String variant = proxy.indexPlaylist(master, "http://example.invalid/master.m3u8")
                    .substring(("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\n").length()).trim();
            check("a variant URI is not a media segment",
                    proxy.startOfSegment(variant.substring(variant.indexOf("/s/"))) == -1,
                    "");

            // A jump only counts within one rendition. Audio and video can sit a few
            // segments apart, and that is not the user seeking.
            StringBuilder many = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:4\n");
            for (int i = 0; i < 10; i++) many.append("#EXTINF:4.000,\ns").append(i).append(".ts\n");
            java.util.List<String> paths = new java.util.ArrayList<>();
            for (String line : proxy.indexPlaylist(many.toString(),
                    "http://example.invalid/v.m3u8").split("\n")) {
                int at = line.indexOf("/s/");
                if (at >= 0) paths.add(line.substring(at));
            }
            for (int i = 0; i < 4 && i < paths.size(); i++) proxy.noteSegmentForTest(paths.get(i));
            check("sequential requests are not a seek", !proxy.userSeeked(), "");
            if (paths.size() >= 10) proxy.noteSegmentForTest(paths.get(9));
            check("a jump within one rendition is a seek", proxy.userSeeked(), "");

            check("no subtitle before set", proxy.subtitleUrl() == null, "");

            proxy.setSubtitle(vtt);
            String url = proxy.subtitleUrl();
            check("subtitle url published", url != null && url.endsWith("/subtitles/en.vtt"), url);

            // The app treats the first request as proof VLC opened the stream.
            boolean[] first = {false};
            proxy.setOnFirstRequest(() -> first[0] = true);

            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(2000);
            c.setReadTimeout(2000);
            int code = c.getResponseCode();
            String type = c.getContentType();
            String body = read(new String(c.getInputStream().readAllBytes(), StandardCharsets.UTF_8));

            check("200 OK", code == 200, String.valueOf(code));
            check("first-request callback fires once", first[0], "");
            check("content-type text/vtt", type != null && type.startsWith("text/vtt"), type);
            check("body is exact", body.equals(vtt), body.length() + " chars");

            // A second fetch must work too: VLC retries the slave on MediaPlayer.Event.Opening.
            HttpURLConnection again = (HttpURLConnection) new URL(url).openConnection();
            check("served twice", again.getResponseCode() == 200, "");
            again.disconnect();

            // The page calls reset() on every route change, and the back navigation the app
            // performs right after a handoff is one. That must not close the proxy VLC is
            // playing from — on the phone it made VLC reach STOPPED at position 0 in 3 ms.
            StreamProxy.releaseIfIdle();
            HttpURLConnection survivor = (HttpURLConnection) new URL(url).openConnection();
            survivor.setConnectTimeout(2000);
            check("a handed-off proxy survives a route change",
                    survivor.getResponseCode() == 200, "");
            survivor.disconnect();
        } finally {
            StreamProxy.stopActive();
        }

        // The same call on a proxy nobody has fetched from must close it: that is how a
        // route change before any handoff releases the loopback port.
        StreamProxy idle = StreamProxy.start("http://127.0.0.1:1/unused.m3u8", "https://bingeapi.st/");
        int idlePort = portOf(idle);
        StreamProxy.releaseIfIdle();
        boolean refused;
        try {
            java.net.Socket probe = new java.net.Socket();
            probe.connect(new java.net.InetSocketAddress("127.0.0.1", idlePort), 1000);
            probe.close();
            refused = false;
        } catch (java.io.IOException expected) {
            refused = true;
        }
        check("an unclaimed proxy is closed by a route change", refused,
                "port " + idlePort);

        StreamProxy empty = StreamProxy.start("http://127.0.0.1:1/unused.m3u8", "https://bingeapi.st/");
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(
                    "http://127.0.0.1:" + portOf(empty) + "/subtitles/en.vtt").openConnection();
            check("404 when no subtitle", c.getResponseCode() == 404, "");
            c.disconnect();
        } finally {
            StreamProxy.stopActive();
        }
    }

    private static int portOf(StreamProxy proxy) throws Exception {
        String url = proxy.localUrl();
        String rest = url.substring("http://127.0.0.1:".length());
        return Integer.parseInt(rest.substring(0, rest.indexOf('/')));
    }

    private static String read(String s) {
        return s;
    }
}
