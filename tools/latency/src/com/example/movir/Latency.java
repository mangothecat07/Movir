package com.example.movir;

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
import java.util.Arrays;
import java.util.Base64;

/**
 * Measures what the loopback proxy adds to HLS startup compared with talking to the origin
 * directly. The origin is a local server with a configurable first-byte delay, so the delay
 * stands in for the provider's network time; it affects both paths equally and cancels out
 * in the difference, which leaves the proxy's own cost.
 */
public final class Latency {

    static volatile int delayMs;
    static final byte[] SEGMENT = new byte[350_000];
    static final byte[] INIT = new byte[900];
    static final byte[] BIG = new byte[8_000_000];

    public static void main(String[] args) throws Exception {
        ServerSocket ss = new ServerSocket(0, 128, InetAddress.getByName("127.0.0.1"));
        Thread accept = new Thread(() -> {
            while (true) {
                try {
                    Socket s = ss.accept();
                    Thread worker = new Thread(() -> handle(s));
                    worker.setDaemon(true);
                    worker.start();
                } catch (IOException e) {
                    return;
                }
            }
        });
        accept.setDaemon(true);
        accept.start();

        String master = "http://127.0.0.1:" + ss.getLocalPort() + "/master.m3u8";
        StreamProxy proxy = StreamProxy.start(master, "https://bingeapi.st/");
        String proxied = proxy.localUrl();

        throughput(ss.getLocalPort(), proxied);

        int[] delays = {0, 100, 300};
        for (int delay : delays) {
            delayMs = delay;
            // Warm both paths so class loading and connection setup are not measured.
            for (int i = 0; i < 3; i++) {
                chain(master);
                chain(proxied);
            }
            long[][] direct = new long[15][];
            long[][] viaProxy = new long[15][];
            for (int i = 0; i < 15; i++) {
                direct[i] = chain(master);
                viaProxy[i] = chain(proxied);
            }
            System.out.println("upstream first-byte delay: " + delay + " ms");
            System.out.println("stage                 direct(ms)   proxy(ms)   added(ms)");
            String[] names = {"master playlist", "variant playlist", "init segment",
                    "segment (first byte)", "segment (complete)"};
            for (int stage = 0; stage < names.length; stage++) {
                double d = median(direct, stage);
                double p = median(viaProxy, stage);
                System.out.printf("%-20s %10.1f %11.1f %11.1f%n", names[stage], d, p, p - d);
            }
            double dAll = median(direct, 0) + median(direct, 1) + median(direct, 2)
                    + median(direct, 3);
            double pAll = median(viaProxy, 0) + median(viaProxy, 1) + median(viaProxy, 2)
                    + median(viaProxy, 3);
            System.out.printf("%-20s %10.1f %11.1f %11.1f%n", "TOTAL to first byte",
                    dAll, pAll, pAll - dAll);
            System.out.println();
        }
        StreamProxy.stopActive();
        System.exit(0);
    }

    /**
     * Throughput: does the proxy hold a whole segment before sending it, or pass it through?
     * A buffering proxy shows up as a slow first byte; a pass-through one matches direct.
     */
    private static void throughput(int originPort, String proxied) throws Exception {
        String direct = "http://127.0.0.1:" + originPort + "/big.m4s";
        int proxyPort = new URL(proxied).getPort();
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(direct.getBytes(StandardCharsets.UTF_8));
        String viaProxy = "http://127.0.0.1:" + proxyPort + "/s/" + encoded + ".ts";

        for (int i = 0; i < 3; i++) {
            fetch(direct);
            fetch(viaProxy);
        }
        long[] dTtfb = new long[9];
        long[] dAll = new long[9];
        long[] pTtfb = new long[9];
        long[] pAll = new long[9];
        for (int i = 0; i < 9; i++) {
            Resp d = fetch(direct);
            dTtfb[i] = d.ttfb;
            dAll[i] = d.total;
            Resp p = fetch(viaProxy);
            pTtfb[i] = p.ttfb;
            pAll[i] = p.total;
        }
        double mb = BIG.length / 1_000_000.0;
        System.out.println("8 MB segment, no upstream delay");
        System.out.println("stage                 direct(ms)   proxy(ms)   added(ms)");
        System.out.printf("%-20s %10.1f %11.1f %11.1f%n", "segment (first byte)",
                med(dTtfb), med(pTtfb), med(pTtfb) - med(dTtfb));
        System.out.printf("%-20s %10.1f %11.1f %11.1f%n", "segment (complete)",
                med(dAll), med(pAll), med(pAll) - med(dAll));
        System.out.printf("throughput direct %.0f MB/s, via proxy %.0f MB/s%n",
                mb / (med(dAll) / 1000.0), mb / (med(pAll) / 1000.0));
        System.out.println();
    }

    private static double med(long[] v) {
        long[] c = Arrays.copyOf(v, v.length);
        Arrays.sort(c);
        return nsToMs(c[c.length / 2]);
    }

    /** Returns {master, variant, init, segmentTTFB, segmentTotal} in milliseconds. */
    private static long[] chain(String base) throws IOException {
        Resp master = fetch(base);
        String variant = firstUri(master.body);
        Resp v = fetch(new URL(new URL(base), variant).toString());
        String init = tagUri(v.body, "#EXT-X-MAP");
        String seg = firstUri(v.body);
        Resp i = fetch(new URL(new URL(v.url), init).toString());
        Resp s = fetch(new URL(new URL(v.url), seg).toString());
        return new long[]{
                master.ttfb, v.ttfb, i.ttfb, s.ttfb, s.total
        };
    }

    private static double nsToMs(long ns) {
        return ns / 1_000_000.0;
    }

    private static double median(long[][] rows, int stage) {
        long[] v = new long[rows.length];
        for (int i = 0; i < rows.length; i++) v[i] = rows[i][stage];
        Arrays.sort(v);
        return nsToMs(v[v.length / 2]);
    }

    private static String firstUri(String playlist) {
        for (String raw : playlist.split("\n")) {
            String line = raw.trim();
            if (!line.isEmpty() && !line.startsWith("#")) return line;
        }
        throw new IllegalStateException("no URI");
    }

    private static String tagUri(String playlist, String tag) {
        for (String raw : playlist.split("\n")) {
            String line = raw.trim();
            if (!line.startsWith(tag)) continue;
            int at = line.indexOf("URI=\"");
            if (at < 0) continue;
            int end = line.indexOf('"', at + 5);
            if (end > at) return line.substring(at + 5, end);
        }
        throw new IllegalStateException("no " + tag);
    }

    private static final class Resp {
        final long ttfb;
        final long total;
        final String url;
        final String body;

        Resp(long ttfb, long total, String url, String body) {
            this.ttfb = ttfb;
            this.total = total;
            this.url = url;
            this.body = body;
        }
    }

    private static Resp fetch(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(3000);
        c.setReadTimeout(15000);
        c.setUseCaches(false);
        long t0 = System.nanoTime();
        int code = c.getResponseCode();
        if (code != 200) throw new IOException("HTTP " + code + " for " + url);
        InputStream in = c.getInputStream();
        byte[] one = new byte[1];
        if (in.read(one) < 0) throw new IOException("empty body");
        long t1 = System.nanoTime();
        ByteArrayOutputStream rest = new ByteArrayOutputStream(4096);
        rest.write(one);
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) rest.write(buf, 0, n);
        long t2 = System.nanoTime();
        in.close();
        String finalUrl = c.getURL().toString();
        c.disconnect();
        return new Resp(t1 - t0, t2 - t0, finalUrl,
                new String(rest.toByteArray(), StandardCharsets.ISO_8859_1));
    }

    // ------------------------------------------------------------------ origin

    private static void handle(Socket s) {
        try (Socket socket = s) {
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream head = new ByteArrayOutputStream(256);
            int c;
            int state = 0;
            while ((c = in.read()) >= 0) {
                head.write(c);
                // Terminate on the blank line.
                if (c == '\n') {
                    state++;
                    if (state == 2) break;
                } else if (c != '\r') {
                    state = 0;
                }
            }
            String request = head.toString(StandardCharsets.ISO_8859_1);
            String path = request.split(" ")[1];
            sleep(delayMs);

            byte[] body;
            String type;
            if (path.equals("/master.m3u8")) {
                body = masterPlaylist().getBytes(StandardCharsets.UTF_8);
                type = "application/vnd.apple.mpegurl";
            } else if (path.endsWith("/index.m3u8")) {
                body = mediaPlaylist().getBytes(StandardCharsets.UTF_8);
                type = "application/vnd.apple.mpegurl";
            } else if (path.equals("/big.m4s")) {
                body = BIG;
                type = "video/iso.segment";
            } else if (path.endsWith(".mp4")) {
                body = INIT;
                type = "video/mp4";
            } else {
                body = SEGMENT;
                type = "video/iso.segment";
            }

            OutputStream out = socket.getOutputStream();
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: " + type
                    + "\r\nContent-Length: " + body.length
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.write(body);
            out.flush();
        } catch (Exception ignored) {
        }
    }

    private static String masterPlaylist() {
        return "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=850000,RESOLUTION=640x360\nv360/index.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720\nv720/index.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=7200000,RESOLUTION=1920x1080\nv1080/index.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=23300000,RESOLUTION=3840x2160,"
                + "CODECS=\"hvc1.2.4.L153.B0\"\nv2160/index.m3u8\n";
    }

    private static String mediaPlaylist() {
        return "#EXTM3U\n"
                + "#EXT-X-VERSION:7\n"
                + "#EXT-X-TARGETDURATION:4\n"
                + "#EXT-X-MAP:URI=\"init.mp4\"\n"
                + "#EXTINF:4.0,\nseg1.m4s\n";
    }

    private static void sleep(int ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
