package com.example.movir;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.support.v4.media.MediaBrowserCompat;
import android.support.v4.media.session.MediaControllerCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;

/**
 * Keeps the process alive while VLC plays, and drives the intro skip.
 *
 * The proxy lives in this app's process, and launching VLC puts that process in the cached
 * state — where Android is free to kill it for memory. If it does, the loopback server dies
 * and VLC's stream stops mid-episode, which would look like a bug in the proxy rather than
 * a lifecycle fact. A foreground service is the supported way to say "this must stay up".
 *
 * The second job is the skip. VLC gives other apps no intent for "seek to 3:37", and the
 * HLS stream carries no chapters VLC could show (its adaptive demuxer never reports titles),
 * so chapter injection is not available. What VLC does expose is the control surface it uses
 * for Android Auto: PlaybackService is an exported MediaBrowserService and
 * MediaSessionCallback.onSeekTo is implemented. That is how the seek is delivered. The
 * position to seek at cannot come from the same session — measured on the phone, VLC
 * publishes position 0 every time — so it comes from the proxy, which knows exactly which
 * segment VLC has requested and therefore how far ahead of the picture its 30 s cache is.
 */
public final class ProxyService extends Service {

    private static final String CHANNEL_ID = "stream";
    private static final int NOTIFICATION_ID = 0x5354; // "ST"
    private static final String VLC_PACKAGE = "org.videolan.vlc";
    private static final String VLC_SERVICE = "org.videolan.vlc.PlaybackService";

    /** Watch interval: fine enough to catch a 89-second intro at its first second. */
    private static final long POLL_MS = 700;
    /** Near the window the clock is polled five times a second instead of once. */
    private static final long POLL_NEAR_MS = 200;
    /** Give up on the session after this many failed binds (~20 s at the slow interval). */
    private static final int MAX_BIND_ATTEMPTS = 30;
    /** Give up watching after this long, so an abandoned episode cannot poll forever. */
    private static final long WATCH_LIFETIME_MS = 3 * 60 * 60 * 1000L;

    private static volatile ProxyService instance;

    /**
     * Intro window in milliseconds. end &lt;= start means "nothing to skip". Static because
     * MainActivity learns the window after the stream is already launching, and the service
     * may still be starting at that moment; the setter covers both orders.
     */
    private static volatile long introStartMs;
    private static volatile long introEndMs;

    /**
     * How far ahead of the picture VLC's adaptive demuxer may have cached. VLC's
     * DefaultBufferingLogic (modules/demux/adaptive/logic/BufferingLogic.cpp) sets
     * DEFAULT_MAX_BUFFERING to 30 s for VOD, and a request for a segment happens when the
     * cache no longer covers it. That makes the requested segment's start a hard upper
     * bound on the cache, hence "(requested start - 30 s) <= picture".
     */
    private static final long READ_AHEAD_MS = 30000;
    private static final String TAG = "movir";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private MediaBrowserCompat browser;
    private MediaControllerCompat controller;
    private int bindAttempts;
    private long watchStart;

    /** Starts (or reuses) the foreground service. Safe to call on every VLC launch. */
    static void keepAlive(Context context) {
        Intent intent = new Intent(context, ProxyService.class);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (Exception ignored) {
            // Background-start restrictions on some OEM builds. The stream still works
            // while the process happens to be alive; there is no better fallback.
        }
    }

    /**
     * The episode's intro, or null to cancel. Called once the lookup returns, which is after
     * VLC has been launched — hence the static handover rather than an intent.
     */
    static void setIntro(long startMs, long endMs) {
        introStartMs = startMs;
        introEndMs = endMs;
        ProxyService s = instance;
        if (s != null) s.onIntroChanged();
    }

    static void clearIntro() {
        setIntro(0, 0);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "stop".equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        startForeground(NOTIFICATION_ID, buildNotification());
        // The window may have arrived while the service was still starting.
        if (introEndMs > introStartMs) onIntroChanged();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        stopWatching();
        instance = null;
        StreamProxy.stopActive();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ intro skip

    private void onIntroChanged() {
        stopWatching();
        if (introEndMs <= introStartMs) return;
        watchStart = SystemClock.elapsedRealtime();
        handler.post(tick);
    }

    /**
     * The skip clock is the media timeline the player has asked the proxy for, not the
     * session's reported position.
     *
     * That distinction is the whole fix. Measured on the phone: PlaybackService published
     * position 0 at 21:53:15, again at 21:53:52 and again at 21:56:01, so the old
     * "position + elapsed × speed" was a stopwatch — it fired 129 s after the last publish
     * while the picture, judged by the subtitle on screen ("Go on.", cue 00:39.268), was
     * still at ~49 s. VLC had been in PLAYING for two minutes without showing a frame.
     *
     * The proxy sees which segment VLC asks for, and VLC's adaptive demuxer never caches
     * more than 30 s ahead (DefaultBufferingLogic, DEFAULT_MAX_BUFFERING). So the start of
     * the last requested segment, minus 30 s, is a lower bound on the picture: flat while
     * VLC is stalled (it requests nothing), and equal to the picture when the cache is
     * full. Firing on that bound can be late; it cannot be early, and it always lands
     * inside the intro.
     *
     * It fires once. With no usable position there is no way to tell a fresh pass from a
     * rewind, so a rewind into the intro is left alone instead of being yanked forward.
     */
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            long start = introStartMs;
            long end = introEndMs;
            if (end <= start) {
                stopWatching();
                return;
            }
            if (SystemClock.elapsedRealtime() - watchStart > WATCH_LIFETIME_MS) {
                stopWatching();
                return;
            }
            if (controller == null) {
                bindVlc();
                handler.postDelayed(this, POLL_MS);
                return;
            }
            if (StreamProxy.activeUserSeeked()) {
                // The user picked a position; dragging them to the intro's end would fight
                // the one instruction they just gave the player.
                stopWatching();
                return;
            }
            long servedStart = StreamProxy.activeMediaStartMs();
            long position;
            if (servedStart >= 0) {
                position = Segments.bufferBound(servedStart, READ_AHEAD_MS);
            } else {
                // Direct handoff (no proxy): nothing observes the media, so the session
                // clock is all there is. Best effort only; it cannot see stalls.
                position = positionMs();
            }
            if (position < 0) {
                handler.postDelayed(this, POLL_MS);
                return;
            }

            long windowStart = start + Segments.SKIP_DELAY_MS;
            if (Segments.inSkipWindow(position, start, end)) {
                Log.i(TAG, "skip: served " + servedStart + " ms, bound " + position
                        + ", window " + start + ".." + end + ", seek " + end);
                try {
                    controller.getTransportControls().seekTo(end);
                } catch (Throwable ignored) {
                    // Session died between the check and the seek.
                }
                stopWatching();
                return;
            }

            // The bound only moves when a segment arrives, so a slow poll is enough until
            // the window is close.
            handler.postDelayed(this, position >= windowStart - 5000 ? POLL_NEAR_MS : POLL_MS);
        }
    };

    /**
     * Fallback clock for a direct handoff, when no proxy is watching the media: the
     * session's last published position advanced by the time since it was published.
     *
     * It is demonstrably not a playback position — measured on the phone, every publish
     * carried position 0 — so it cannot see a stall. It exists only so a stream that never
     * reaches the proxy still gets an approximate skip instead of none.
     */
    private long positionMs() {
        try {
            PlaybackStateCompat state = controller.getPlaybackState();
            if (state == null) return -1;
            long position = state.getPosition();
            if (state.getState() == PlaybackStateCompat.STATE_PLAYING) {
                long since = SystemClock.elapsedRealtime() - state.getLastPositionUpdateTime();
                if (since > 0) position += (long) (since * state.getPlaybackSpeed());
            }
            return position;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private void bindVlc() {
        if (browser != null) return;
        if (++bindAttempts > MAX_BIND_ATTEMPTS) {
            stopWatching();
            return;
        }
        try {
            browser = new MediaBrowserCompat(this,
                    new ComponentName(VLC_PACKAGE, VLC_SERVICE),
                    new MediaBrowserCompat.ConnectionCallback() {
                        @Override
                        public void onConnected() {
                            try {
                                MediaSessionCompat.Token token = browser.getSessionToken();
                                controller = new MediaControllerCompat(ProxyService.this, token);
                            } catch (Throwable ignored) {
                                // Token vanished; the next tick binds again.
                                tearDownBrowser();
                            }
                        }

                        @Override
                        public void onConnectionFailed() {
                            tearDownBrowser();
                        }

                        @Override
                        public void onConnectionSuspended() {
                            tearDownBrowser();
                        }
                    }, null);
            browser.connect();
        } catch (Throwable ignored) {
            tearDownBrowser();
        }
    }

    private void stopWatching() {
        handler.removeCallbacks(tick);
        tearDownBrowser();
    }

    private void tearDownBrowser() {
        controller = null;
        MediaBrowserCompat b = browser;
        browser = null;
        if (b != null) {
            try {
                b.disconnect();
            } catch (Throwable ignored) {
                // Already disconnected.
            }
        }
    }

    // ------------------------------------------------------------------ notification

    private Notification buildNotification() {
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "VLC stream", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Serves the stream to VLC");
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
        }

        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent content = PendingIntent.getActivity(this, 0, open, flags);

        Intent stopIntent = new Intent(this, ProxyService.class).setAction("stop");
        PendingIntent stop = PendingIntent.getService(this, 1, stopIntent, flags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return builder
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Stream running")
                .setContentText("VLC is playing through this app. Tap to return.")
                .setOngoing(true)
                .setContentIntent(content)
                .addAction(new Notification.Action.Builder(
                        android.graphics.drawable.Icon.createWithResource(
                                this, android.R.drawable.ic_media_play),
                        "Stop", stop).build())
                .build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
