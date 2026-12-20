// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Locale;

/**
 * Optional on-screen overlay showing guest-delivered frame rate, active display mode
 * refresh rate, guest-requested refresh rate, and link/panel state.
 *
 * Counts frames delivered to this app via DisplayLink (hardware rendering) and PanelLink
 * (software rendering) separately: in steady state only one path delivers frames, while
 * connect or foreground transitions can move both counters within one sampling window and
 * are displayed as a mixed window instead of being summed. Delivered FPS is distinct from
 * SurfaceFlinger's presented frame rate.
 */
final class PerformanceOverlay extends TextView {
    private static final long SAMPLE_MS = 1000;
    private static final String FILE = "perf-overlay";
    static final String PREFS = "perf-overlay";

    /** What the overlay can show, each turned on or off in Settings; all on by default. */
    enum Item {
        FPS("fps", R.string.perf_item_fps),
        MODE("mode", R.string.perf_item_mode),
        PATH("path", R.string.perf_item_path),
        TARGET("target", R.string.perf_item_target),
        LINK("link", R.string.perf_item_link),
        PANEL("panel", R.string.perf_item_panel);

        final String key;
        final int label;

        Item(String key, int label) {
            this.key = key;
            this.label = label;
        }

        boolean shown(Context c) {
            return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("item." + key, true);
        }

        void show(Context c, boolean on) {
            c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("item." + key, on).apply();
        }
    }

    static final class Sample {
        final boolean valid;
        final boolean mixed;
        final float primaryFps;
        final float secondaryFps;
        final String path;

        private Sample(boolean valid, boolean mixed, float primaryFps, float secondaryFps, String path) {
            this.valid = valid;
            this.mixed = mixed;
            this.primaryFps = primaryFps;
            this.secondaryFps = secondaryFps;
            this.path = path;
        }

        static Sample compute(long prevDisplay, long nowDisplay, long prevLink, long nowLink,
                long elapsedNanos, boolean connected, String prevPath, String driver) {
            if (elapsedNanos <= 0 || nowDisplay < prevDisplay || nowLink < prevLink) {
                return new Sample(false, false, 0, 0, connected ? null : "offline");
            }
            long displayDelta = nowDisplay - prevDisplay;
            long linkDelta = nowLink - prevLink;
            float seconds = elapsedNanos / 1_000_000_000f;
            if (displayDelta > 0 && linkDelta > 0) {
                return new Sample(true, true, displayDelta / seconds, linkDelta / seconds, "mixed");
            }
            if (displayDelta > 0) {
                String p = driver != null && !driver.isEmpty() ? "GPU/" + driver : "GPU";
                return new Sample(true, false, displayDelta / seconds, 0, p);
            }
            if (linkDelta > 0) {
                return new Sample(true, false, linkDelta / seconds, 0, "CPU/link");
            }
            if (!connected) {
                return new Sample(true, false, 0, 0, "offline");
            }
            String kept = prevPath != null && !prevPath.equals("offline") && !prevPath.equals("mixed")
                    ? prevPath : null;
            return new Sample(true, false, 0, 0, kept);
        }
    }

    private final PanelView panel;
    private boolean running;
    private boolean wasConnected;
    private long sampledAt, displayFrames, linkFrames;
    private String path, driver;

    private final Runnable sample = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            update();
            postDelayed(this, SAMPLE_MS);
        }
    };

    PerformanceOverlay(Context context, PanelView panel) {
        super(context);
        this.panel = panel;
        setTextColor(0xF2FFFFFF);
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        setTypeface(Typeface.MONOSPACE);
        setGravity(Gravity.CENTER);
        setClickable(false);
        setLongClickable(false);
        setFocusable(false);
        setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        int horizontal = dp(10), vertical = dp(6);
        setPadding(horizontal, vertical, horizontal, vertical);
        GradientDrawable background = new GradientDrawable();
        background.setColor(0xB3000000);
        background.setCornerRadius(dp(8));
        setBackground(background);
        setVisibility(View.GONE);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        return false;  // touches pass straight through to the panel underneath
    }

    static boolean enabled(Context context) {
        return new File(context.getFilesDir(), FILE).exists();
    }

    static void setEnabled(Context context, boolean enabled) {
        File file = new File(context.getFilesDir(), FILE);
        try {
            if (enabled) file.createNewFile(); else file.delete();
        } catch (IOException e) {
            android.util.Log.w("iDroid", "cannot keep the performance overlay setting", e);
        }
    }

    void sync(boolean hidden) {
        if (hidden || !enabled(getContext())) {
            stop();
            setVisibility(View.GONE);
            return;
        }
        requestApplyInsets();
        if (running) return;
        removeCallbacks(sample);
        running = true;
        driver = readDriver();
        PanelView.PerformanceSnapshot state = panel.performanceSnapshot();
        resetWindow(DisplayLink.frames(), state);
        path = state.connected ? null : "offline";
        renderWaiting(state);
        postDelayed(sample, SAMPLE_MS);
    }

    void stop() {
        running = false;
        removeCallbacks(sample);
    }

    private String readDriver() {
        List<String> record = Kernel.lines(new File(Kernel.home(getContext()), Gpu.DRIVER));
        return !record.isEmpty() ? record.get(0).trim() : null;
    }

    private void resetWindow(long displays, PanelView.PerformanceSnapshot state) {
        sampledAt = SystemClock.elapsedRealtimeNanos();
        displayFrames = displays;
        linkFrames = state.linkFrames;
        wasConnected = state.connected;
    }

    private void update() {
        long now = SystemClock.elapsedRealtimeNanos();
        long displays = DisplayLink.frames();
        PanelView.PerformanceSnapshot state = panel.performanceSnapshot();
        boolean reconnected = !wasConnected && state.connected;
        if (reconnected) {
            driver = readDriver();
            resetWindow(displays, state);
            path = null;
            renderWaiting(state);
            return;
        }
        if (driver == null && displays > displayFrames) driver = readDriver();
        Sample s = Sample.compute(displayFrames, displays, linkFrames, state.linkFrames,
                now - sampledAt, state.connected, path, driver);
        sampledAt = now;
        displayFrames = displays;
        linkFrames = state.linkFrames;
        wasConnected = state.connected;
        path = s.path;
        if (!s.valid) {
            renderWaiting(state);
            return;
        }
        renderSample(s, state);
    }

    private int modeHz() {
        Display display = getDisplay();
        if (display == null) return 0;
        Display.Mode mode = display.getMode();
        float hz = mode != null ? mode.getRefreshRate() : display.getRefreshRate();
        return hz > 0 ? Math.round(hz) : 0;
    }

    static String formatMode(int hz) {
        return hz > 0 ? "Mode " + hz + " Hz" : "Mode --";
    }

    /** The overlay's first line, of the items `shown` (indexed by {@link Item#ordinal}). */
    static String formatFirstLine(Sample s, int modeHz, boolean[] shown) {
        String fps;
        String path = null;
        if (s.mixed) {
            fps = String.format(Locale.US, "Mixed G:%.0f L:%.0f", s.primaryFps, s.secondaryFps);
            // The frame rates say "mixed" already; without them the path says it alone.
            if (!shown[Item.FPS.ordinal()]) path = "mixed";
        } else if ("offline".equals(s.path)) {
            fps = "Deliv --";
            path = "offline";
        } else {
            fps = String.format(Locale.US, "Deliv %.0f fps", s.primaryFps);
            path = s.path != null ? s.path : "--";
        }
        return join(shown, fps, formatMode(modeHz), path);
    }

    /** The parts `shown` of FPS, MODE and PATH, a null part left out, joined by " | ". */
    private static String join(boolean[] shown, String fps, String mode, String path) {
        StringBuilder line = new StringBuilder();
        String[] parts = {fps, mode, path};
        Item[] items = {Item.FPS, Item.MODE, Item.PATH};
        for (int i = 0; i < parts.length; i++) {
            if (parts[i] == null || !shown[items[i].ordinal()]) continue;
            if (line.length() > 0) line.append(" | ");
            line.append(parts[i]);
        }
        return line.toString();
    }

    private boolean[] shown() {
        Item[] items = Item.values();
        boolean[] shown = new boolean[items.length];
        for (Item item : items) shown[item.ordinal()] = item.shown(getContext());
        return shown;
    }

    private void renderWaiting(PanelView.PerformanceSnapshot state) {
        boolean[] shown = shown();
        String first = join(shown, "Deliv --", formatMode(modeHz()),
                state.connected ? "sampling" : "offline");
        show(first, secondLine(state, shown));
    }

    private void renderSample(Sample s, PanelView.PerformanceSnapshot state) {
        boolean[] shown = shown();
        show(formatFirstLine(s, modeHz(), shown), secondLine(state, shown));
    }

    /** The lines that have something in them; none, and the overlay is hidden. */
    private void show(String first, String second) {
        String text = first.isEmpty() ? second : second.isEmpty() ? first : first + "\n" + second;
        setText(text);
        setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    static String secondLine(PanelView.PerformanceSnapshot state, boolean[] shown) {
        StringBuilder line = new StringBuilder();
        if (shown[Item.TARGET.ordinal()]) {
            line.append("Req ").append(state.requestedHz > 0 ? state.requestedHz + " Hz" : "--");
        }
        if (shown[Item.LINK.ordinal()]) {
            if (line.length() > 0) line.append(" | ");
            line.append("Link ").append(state.connected ? "up" : "down");
        }
        if (shown[Item.PANEL.ordinal()]) {
            if (line.length() > 0) line.append(" | ");
            line.append("Panel ").append(state.panelOn ? "on" : "off");
        }
        return line.toString();
    }

    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        int top;
        if (Build.VERSION.SDK_INT >= 30) top = safeTopApi30(insets);
        else {
            top = insets.getSystemWindowInsetTop();
            if (Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null)
                top = Math.max(top, insets.getDisplayCutout().getSafeInsetTop());
        }
        if (getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) getLayoutParams();
            top += dp(4);
            int side = dp(8);
            if (params.topMargin != top || params.leftMargin != side || params.rightMargin != side) {
                params.topMargin = top;
                params.leftMargin = side;
                params.rightMargin = side;
                setLayoutParams(params);
            }
        }
        return super.onApplyWindowInsets(insets);
    }

    @android.annotation.TargetApi(30)
    private static int safeTopApi30(WindowInsets insets) {
        return insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()
                | WindowInsets.Type.displayCutout()).top;
    }

    @Override
    protected void onDetachedFromWindow() {
        stop();
        super.onDetachedFromWindow();
    }

    private int dp(float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics()));
    }
}
