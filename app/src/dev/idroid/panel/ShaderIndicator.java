// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.io.File;

/**
 * Optional note in a corner of the screen while gpu-host compiles shaders: "Compiling N shaders"
 * while the guest waits on new ones (the host's `compiling`), and, if chosen, "Compiling X of Y
 * shaders" while it compiles the kept ones again ahead of their use (its `progress`,
 * {@link ShaderPrecompile}). Hidden while neither runs.
 */
final class ShaderIndicator extends TextView {
    private static final long POLL_MS = 500;
    private static final String KEY_ON = "shaders";
    private static final String KEY_CORNER = "shaders.corner";
    private static final String KEY_PRECOMPILE = "shaders.precompile";

    /** Where the note sits, in the order Settings offers them. */
    enum Corner {
        TOP_LEFT(Gravity.TOP | Gravity.START, R.string.shader_corner_top_left),
        TOP_RIGHT(Gravity.TOP | Gravity.END, R.string.shader_corner_top_right),
        BOTTOM_LEFT(Gravity.BOTTOM | Gravity.START, R.string.shader_corner_bottom_left),
        BOTTOM_RIGHT(Gravity.BOTTOM | Gravity.END, R.string.shader_corner_bottom_right);

        final int gravity;
        final int label;

        Corner(int gravity, int label) {
            this.gravity = gravity;
            this.label = label;
        }

        static Corner current(Context c) {
            int i = prefs(c).getInt(KEY_CORNER, TOP_RIGHT.ordinal());
            Corner[] all = values();
            return i >= 0 && i < all.length ? all[i] : TOP_RIGHT;
        }

        void save(Context c) {
            prefs(c).edit().putInt(KEY_CORNER, ordinal()).apply();
        }
    }

    private final File dir;
    private boolean running;
    /** The performance overlay, top centre: a note in a top corner goes below it while shown. */
    private View above;
    /** The safe insets, last applied. */
    private int safeTop, safeBottom, safeLeft, safeRight;

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            ShaderPrecompile.watch(dir, true);
            update();
            postDelayed(this, POLL_MS);
        }
    };

    ShaderIndicator(Context context) {
        super(context);
        dir = ShaderPrecompile.dir(new File(Kernel.home(context), "gpu"));
        setTextColor(0xF2FFFFFF);
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        setTypeface(Typeface.MONOSPACE);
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

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PerformanceOverlay.PREFS, Context.MODE_PRIVATE);
    }

    /** `overlay`, shown at the top centre, which a note in a top corner keeps clear of. */
    void keepBelow(View overlay) {
        above = overlay;
        // Its first layout after it shows, and every change of its height, move the note too.
        overlay.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (b != ob || t != ot) place();
        });
    }

    static boolean enabled(Context c) {
        return prefs(c).getBoolean(KEY_ON, false);
    }

    static void setEnabled(Context c, boolean on) {
        prefs(c).edit().putBoolean(KEY_ON, on).apply();
    }

    static boolean showsPrecompile(Context c) {
        return prefs(c).getBoolean(KEY_PRECOMPILE, true);
    }

    static void setShowsPrecompile(Context c, boolean on) {
        prefs(c).edit().putBoolean(KEY_PRECOMPILE, on).apply();
    }

    /** Hidden by `hidden`, or polling and placed in the chosen corner when on. */
    void sync(boolean hidden) {
        // Under CPU rendering Settings offers no switch for it: off, its choice kept for later.
        if (hidden || !enabled(getContext()) || Gpu.cpuChosen(getContext())) {
            stop();
            setVisibility(View.GONE);
            return;
        }
        requestApplyInsets();
        place();
        if (running) return;
        running = true;
        ShaderPrecompile.watch(dir, true);
        removeCallbacks(poll);
        update();
        postDelayed(poll, POLL_MS);
    }

    void stop() {
        // Also a `watch` an app process that ended left, which this one never started.
        ShaderPrecompile.watch(dir, false);
        running = false;
        removeCallbacks(poll);
    }

    private void update() {
        CharSequence text = text(getContext(), dir, System.currentTimeMillis(),
                showsPrecompile(getContext()));
        if (text == null) {
            setVisibility(View.GONE);
            return;
        }
        // Most polls find the same text, and setting it again would lay the note out again.
        if (!TextUtils.equals(text, getText())) setText(text);
        setVisibility(View.VISIBLE);
        place();
    }

    /** In the chosen corner, inside the safe insets, below the overlay where it shares the top. */
    private void place() {
        if (!(getLayoutParams() instanceof FrameLayout.LayoutParams)) return;
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) getLayoutParams();
        int gravity = Corner.current(getContext()).gravity;
        int gap = dp(8);
        int top = safeTop + dp(4), bottom = safeBottom + dp(4);
        if ((gravity & Gravity.TOP) == Gravity.TOP && above != null
                && above.getVisibility() == View.VISIBLE && above.getHeight() > 0) {
            top = Math.max(top, above.getBottom() + dp(4));
        }
        int left = safeLeft + gap, right = safeRight + gap;
        if (params.gravity != gravity || params.topMargin != top || params.bottomMargin != bottom
                || params.leftMargin != left || params.rightMargin != right) {
            params.gravity = gravity;
            params.setMargins(left, top, right, bottom);
            setLayoutParams(params);
        }
    }

    /** What the note says at `now`, or null when no shader compiles. The replay goes first. */
    static String text(Context c, File dir, long now, boolean precompile) {
        int[] progress = precompile ? ShaderPrecompile.progress(dir, now) : null;
        if (progress != null) {
            return c.getString(R.string.shader_precompiling, progress[0], progress[1]);
        }
        int n = ShaderPrecompile.compiling(dir, now);
        return n > 0 ? c.getResources().getQuantityString(R.plurals.shader_compiling, n, n) : null;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        return false;  // touches pass straight through to the panel underneath
    }

    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        int top, bottom, left, right;
        if (Build.VERSION.SDK_INT >= 30) {
            android.graphics.Insets safe = safeApi30(insets);
            top = safe.top;
            bottom = safe.bottom;
            left = safe.left;
            right = safe.right;
        } else {
            top = insets.getSystemWindowInsetTop();
            bottom = insets.getSystemWindowInsetBottom();
            left = insets.getSystemWindowInsetLeft();
            right = insets.getSystemWindowInsetRight();
            if (Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null) {
                android.view.DisplayCutout cut = insets.getDisplayCutout();
                top = Math.max(top, cut.getSafeInsetTop());
                bottom = Math.max(bottom, cut.getSafeInsetBottom());
                left = Math.max(left, cut.getSafeInsetLeft());
                right = Math.max(right, cut.getSafeInsetRight());
            }
        }
        safeTop = top;
        safeBottom = bottom;
        safeLeft = left;
        safeRight = right;
        place();
        return super.onApplyWindowInsets(insets);
    }

    @android.annotation.TargetApi(30)
    private static android.graphics.Insets safeApi30(WindowInsets insets) {
        return insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars()
                | WindowInsets.Type.displayCutout());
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
