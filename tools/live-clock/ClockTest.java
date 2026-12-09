package com.example.movir;

import java.io.IOException;

/**
 * Starts the real StreamProxy against a captured master URL and prints the loopback URL,
 * then idles. Used by tools/live-clock to play the exact proxy output in VLC on Windows and
 * compare VLC's own reported clock with wall-clock playback.
 *
 * The proxy is the shipped class, not a reimplementation, so the playlist VLC receives is
 * byte-for-byte what the phone serves.
 */
public final class ClockTest {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: ClockTest <master-url> [referer]");
            System.exit(2);
        }
        String master = args[0];
        String referer = args.length > 1 ? args[1] : "https://bingeapi.st/";

        StreamProxy proxy = StreamProxy.start(master, referer);
        proxy.setOnFirstRequest(() -> {
            System.out.println("FIRST_REQUEST " + System.currentTimeMillis());
            System.out.flush();
        });
        System.out.println("LOCAL " + proxy.localUrl());
        System.out.flush();

        // Keep the process (and the proxy) alive until the test kills it.
        try {
            Thread.sleep(30L * 60L * 1000L);
        } catch (InterruptedException ignored) {
            // Normal exit path when the test ends.
        }
    }

    private ClockTest() throws IOException {
    }
}
