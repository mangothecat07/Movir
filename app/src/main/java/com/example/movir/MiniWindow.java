package com.example.movir;

import android.content.Context;
import android.graphics.Color;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * The small player that back leaves on screen: the stream keeps playing over the site while the
 * page underneath is free to navigate, the way YouTube's mini player works.
 *
 * It does not load anything. The WebView that was already playing the video is put inside this
 * window, kept at its original size, and scaled and shifted so that only the player frame's
 * rectangle is visible — the window is a viewport onto a WebView that never stopped. That is the
 * whole reason for the crop: an iframe cannot be moved or copied to a second WebView without
 * being destroyed and loaded again, which would restart the stream, lose the buffer and drop the
 * position. Cropping touches nothing, so playback is continuous by construction.
 *
 * Drag anywhere to move it, drag the bottom-left corner to resize (the video's own aspect ratio
 * is kept, so it never letterboxes; the left corner is the free one, since the window starts
 * against the right margin). Expand is the top-left button, close the top-right; a tap that is
 * not a drag still reaches the video.
 */
class MiniWindow extends FrameLayout {

    private static final String TAG = "movir";

    interface Host {
        void onMiniClose(MiniWindow window);

        void onMiniExpand(MiniWindow window);
    }

    private final WebView player;
    private final int slop;
    private final int gripSize;
    private Host host;

    /** The player's box inside its WebView, in CSS pixels, with the viewport it was measured in. */
    private float rectX;
    private float rectY;
    private float rectW;
    private float rectH;
    private float innerW;
    private float innerH;

    private int boxWidth;
    private int boxHeight;

    private float downRawX;
    private float downRawY;
    private float startX;
    private float startY;
    private float startWidth;
    private float startHeight;
    private boolean dragging;
    private boolean resizing;
    private boolean moved;

    private RectF savedBounds;

    MiniWindow(Context context, WebView player, RectF cssRect, float innerWidth, float innerHeight) {
        super(context);
        this.player = player;
        this.rectX = cssRect.left;
        this.rectY = cssRect.top;
        this.rectW = Math.max(1f, cssRect.width());
        this.rectH = Math.max(1f, cssRect.height());
        this.innerW = innerWidth;
        this.innerH = innerHeight;

        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        gripSize = dp(32);

        GradientDrawable background = new GradientDrawable();
        background.setColor(Color.BLACK);
        background.setCornerRadius(dp(10));
        setBackground(background);
        setClipToOutline(true);
        setElevation(dp(18));

        // The WebView keeps the size it was laid out at. Shrinking it here would re-layout the
        // page and change what the player frame measures, which is exactly what the crop is
        // computed from.
        addView(player, new LayoutParams(Math.max(1, player.getWidth()),
                Math.max(1, player.getHeight())));

        // Expand sits at the opposite corner from close: the two are a thumb-width apart at
        // this size, and one of them is destructive.
        TextView expand = chip("\u26F6");
        LayoutParams expandParams = new LayoutParams(dp(26), dp(26), Gravity.TOP | Gravity.START);
        expandParams.topMargin = dp(4);
        expandParams.leftMargin = dp(4);
        expand.setOnClickListener(v -> {
            if (host != null) host.onMiniExpand(this);
        });
        addView(expand, expandParams);

        TextView close = chip("\u2715");
        LayoutParams closeParams = new LayoutParams(dp(26), dp(26), Gravity.TOP | Gravity.END);
        closeParams.topMargin = dp(4);
        closeParams.rightMargin = dp(4);
        close.setOnClickListener(v -> {
            if (host != null) host.onMiniClose(this);
        });
        addView(close, closeParams);

        TextView grip = new TextView(context);
        grip.setText("\u25E3");
        grip.setTextColor(0xCCFFFFFF);
        grip.setTextSize(13);
        grip.setGravity(Gravity.BOTTOM | Gravity.START);
        grip.setPadding(dp(3), 0, 0, 0);
        addView(grip, new LayoutParams(gripSize, gripSize, Gravity.BOTTOM | Gravity.START));
    }

    private TextView chip(String label) {
        TextView text = new TextView(getContext());
        text.setText(label);
        text.setTextColor(Color.WHITE);
        text.setTextSize(12);
        text.setGravity(Gravity.CENTER);
        GradientDrawable background = new GradientDrawable();
        background.setColor(0x99000000);
        background.setShape(GradientDrawable.OVAL);
        text.setBackground(background);
        return text;
    }

    void setHost(Host host) {
        this.host = host;
    }

    WebView player() {
        return player;
    }

    /** The window's natural size for a given screen width: a little under half, as YouTube does. */
    static int initialWidth(Context context) {
        return Math.round(context.getResources().getDisplayMetrics().widthPixels * 0.46f);
    }

    int naturalHeight(int width) {
        return Math.max(dp(72), Math.round(width * rectH / rectW));
    }

    /**
     * The page re-measured its player (a resize, or the system window changing the viewport).
     * The crop is only valid for the viewport it was measured in, so it is recomputed.
     */
    void update(RectF cssRect, float innerWidth, float innerHeight) {
        // The page re-reports its box every 400 ms; most of those are the same measurement.
        if (near(cssRect.left, rectX) && near(cssRect.top, rectY)
                && near(cssRect.width(), rectW) && near(cssRect.height(), rectH)
                && near(innerWidth, innerW) && near(innerHeight, innerH)) {
            return;
        }
        rectX = cssRect.left;
        rectY = cssRect.top;
        rectW = Math.max(1f, cssRect.width());
        rectH = Math.max(1f, cssRect.height());
        innerW = Math.max(1f, innerWidth);
        innerH = innerHeight;
        crop();
    }

    void place(int width, int height) {
        boxWidth = width;
        boxHeight = height;
        ViewGroup.LayoutParams params = getLayoutParams();
        if (params != null) {
            params.width = width;
            params.height = height;
            setLayoutParams(params);
        }
        crop();
        android.util.Log.i(TAG, "mini box " + width + "x" + height
                + " aspect=" + (height / (float) Math.max(1, width))
                + " rect=" + rectW + "x" + rectH + " viewport=" + innerW + "x" + innerH);
    }

    /** Points the window at the player's rectangle again after a resize. */
    private void crop() {
        // The WebView's real width, not the layout width: the view can be laid out again (the
        // system window does exactly that) and the page then measures itself against the new
        // width, which arrives here as the reported viewport.
        int fullW = player.getWidth() > 0
                ? player.getWidth()
                : (player.getLayoutParams() != null ? player.getLayoutParams().width : 0);
        if (fullW <= 0 || innerW <= 0 || boxWidth <= 0) return;
        float factor = fullW / innerW;             // device pixels per CSS pixel
        float rectPx = rectX * factor;
        float rectPy = rectY * factor;
        float rectPw = Math.max(1f, rectW * factor);
        float scale = boxWidth / rectPw;
        player.setPivotX(0);
        player.setPivotY(0);
        player.setScaleX(scale);
        player.setScaleY(scale);
        player.setTranslationX(-rectPx * scale);
        player.setTranslationY(-rectPy * scale);
        android.util.Log.i(TAG, "mini crop full=" + player.getWidth() + "x" + player.getHeight()
                + " factor=" + factor + " scale=" + scale + " rect=" + rectW + "x" + rectH
                + " box=" + boxWidth + "x" + boxHeight);
    }

    /** Puts the WebView back the way the rest of the app expects it: full size, no transform. */
    WebView detachPlayer() {
        removeView(player);
        player.setScaleX(1f);
        player.setScaleY(1f);
        player.setTranslationX(0f);
        player.setTranslationY(0f);
        player.setPivotX(player.getWidth() / 2f);
        player.setPivotY(player.getHeight() / 2f);
        return player;
    }

    void release() {
        host = null;
        removeAllViews();
    }

    /** In the system's small window the whole screen is the player: hide the chrome. */
    void setImmersive(boolean immersive) {
        if (immersive) {
            if (savedBounds == null) savedBounds = new RectF(getX(), getY(), getWidth(), getHeight());
            View parent = (View) getParent();
            if (parent == null) return;
            setX(0);
            setY(0);
            place(parent.getWidth(), parent.getHeight());
            for (int i = 1; i < getChildCount(); i++) getChildAt(i).setVisibility(View.GONE);
            setCornerRadius(0);
        } else {
            if (savedBounds == null) return;
            setX(savedBounds.left);
            setY(savedBounds.top);
            place(Math.round(savedBounds.width()), Math.round(savedBounds.height()));
            for (int i = 1; i < getChildCount(); i++) getChildAt(i).setVisibility(View.VISIBLE);
            setCornerRadius(dp(10));
            savedBounds = null;
        }
    }

    private void setCornerRadius(float radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(Color.BLACK);
        background.setCornerRadius(radius);
        setBackground(background);
        setClipToOutline(true);
    }

    /* ------------------------------------------------------------------ movement */

    private boolean inGrip(float x, float y) {
        return x <= gripSize && y >= getHeight() - gripSize;
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downRawX = event.getRawX();
                downRawY = event.getRawY();
                startX = getX();
                startY = getY();
                startWidth = getWidth();
                startHeight = getHeight();
                dragging = false;
                moved = false;
                resizing = inGrip(event.getX(), event.getY()) && savedBounds == null;
                bringToFront();
                return false;
            case MotionEvent.ACTION_MOVE:
                if (resizing) return true;
                if (!dragging
                        && (Math.abs(event.getRawX() - downRawX) > slop
                        || Math.abs(event.getRawY() - downRawY) > slop)) {
                    // Past the slop this is a drag, not a tap on the player's own controls.
                    dragging = true;
                    moved = true;
                    return true;
                }
                return false;
            default:
                return false;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                float dx = event.getRawX() - downRawX;
                float dy = event.getRawY() - downRawY;
                if (resizing) resize(dx);
                else if (dragging) move(dx, dy);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                boolean consumed = dragging || resizing;
                dragging = false;
                resizing = false;
                return consumed;
            default:
                return true;
        }
    }

    private void move(float dx, float dy) {
        View parent = (View) getParent();
        if (parent == null) return;
        setX(clamp(startX + dx, 0, parent.getWidth() - getWidth()));
        setY(clamp(startY + dy, 0, parent.getHeight() - getHeight()));
    }

    /**
     * The window hangs on the right edge, so the grip is its left one: dragging the corner
     * inside widens the window leftwards, dragging it back towards the right edge narrows it.
     * The edge under the finger is the one that moves; the right edge stays where it is.
     */
    private void resize(float dx) {
        View parent = (View) getParent();
        if (parent == null) return;
        int minWidth = dp(120);
        int maxWidth = Math.max(minWidth, parent.getWidth() - dp(12));
        int width = (int) clamp(startWidth - dx, minWidth, maxWidth);
        int height = naturalHeight(width);
        place(width, height);
        // Anchored bottom-right: the corner the finger holds is the bottom-left one, so it
        // travels with the grip while the opposite edges stay put.
        float left = startX + (startWidth - width);
        float bottom = startY + startHeight;
        setX(clamp(left, 0, Math.max(0, parent.getWidth() - width)));
        setY(clamp(bottom - height, 0, Math.max(0, parent.getHeight() - height)));
    }

    private static boolean near(float a, float b) {
        return Math.abs(a - b) < 0.01f;
    }

    private static float clamp(float value, float min, float max) {
        if (max < min) return min;
        return value < min ? min : (value > max ? max : value);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
