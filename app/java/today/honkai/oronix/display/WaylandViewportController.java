package today.honkai.oronix.display;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.Choreographer;
import android.view.Display;
import android.view.DisplayCutout;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import java.util.ArrayList;
import java.util.List;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.input.ImeEditor;
import today.honkai.oronix.input.WaylandInputController;

/**
 * Manages WaylandActivity viewport sizing, surface attachment, window chrome,
 * display refresh rate, and WindowInsets distribution.
 */
final class WaylandViewportController implements WaylandInputController.GuestTouchListener {
    private final WaylandActivity act;
    private ViewportLayoutLogic.ViewportLayout attachedLayout;
    private boolean pendingViewportReattach = false;
    private int lastAvailW = 0, lastAvailH = 0;
    private int gestureInsetLeft = 0;
    private int gestureInsetRight = 0;
    private final ImePan pan;
    private int rawCutoutLeft = 0;
    private int rawCutoutTop = 0;
    private int rawCutoutRight = 0;
    private Rect kbdExclusionRect;
    private Rect railExclusionRect;
    private float targetRefreshHz = 0f;
    private float appliedSurfaceHz = 0f;
    private float appliedViewFrameRate = 0f;
    private DisplayManager displayManager;
    private boolean displayListenerRegistered = false;

    /**
     * Isolated API 35+ (Android 15+) ARR / Toolkit Frame Rate helpers.
     * Kept in a separate nested class because Oronix compiles with d8 --min-api 29 without R8 API outlining.
     */
    private static final class Api35 {
        private Api35() {}

        static boolean disablePowerSavingsBalanced(WindowManager.LayoutParams lp) {
            if (lp != null && lp.isFrameRatePowerSavingsBalanced()) {
                lp.setFrameRatePowerSavingsBalanced(false);
                return true;
            }
            return false;
        }

        static void setRequestedFrameRate(View view, float frameRate) {
            if (view != null) {
                view.setRequestedFrameRate(frameRate);
            }
        }
    }

    static boolean disableWindowFrameRatePowerSavings(WindowManager.LayoutParams lp) {
        if (lp == null || !ViewportLayoutLogic.shouldDisableFrameRatePowerSavings(Build.VERSION.SDK_INT)) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 35) {
            try {
                return Api35.disablePowerSavingsBalanced(lp);
            } catch (Throwable ignored) {}
        }
        return false;
    }

    static float applyViewRequestedFrameRate(View view, float targetHz, float prevApplied, boolean force) {
        if (view == null || !ViewportLayoutLogic.shouldVoteViewFrameRate(Build.VERSION.SDK_INT)) {
            return prevApplied;
        }
        float desired = ViewportLayoutLogic.selectViewRequestedFrameRate(targetHz);
        if (!ViewportLayoutLogic.shouldUpdateFrameRate(prevApplied, desired, force)) {
            return prevApplied;
        }
        if (Build.VERSION.SDK_INT >= 35) {
            try {
                Api35.setRequestedFrameRate(view, desired);
                return desired;
            } catch (Throwable ignored) {}
        }
        return prevApplied;
    }

    private final Runnable viewportReattachTask = this::runViewportReattach;
    private final Choreographer.FrameCallback viewportReattachFrameCb = this::onViewportReattachFrame;
    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int displayId) {}
        @Override public void onDisplayRemoved(int displayId) {}
        @Override public void onDisplayChanged(int displayId) {
            if (act.isFinishing() || act.isDestroyed()) return;
            Display d = resolveActivityDisplay();
            if (d == null || d.getDisplayId() == displayId) {
                requestHighRefreshRate();
            }
        }
    };

    WaylandViewportController(WaylandActivity act, int slopSq, long longPressMs) {
        this.act = act;
        pan = new ImePan(slopSq, longPressMs);
    }

    private void onViewportReattachFrame(long frameTimeNanos) {
        if (pendingViewportReattach && act.sv != null && !act.isFinishing() && !act.isDestroyed()) {
            act.sv.removeCallbacks(viewportReattachTask);
            act.sv.post(viewportReattachTask);
        }
    }

    int getGestureInsetLeft() { return gestureInsetLeft; }
    int getGestureInsetRight() { return gestureInsetRight; }
    int getImeInsetBottom() { return pan.imeBottom(); }
    int getRawCutoutLeft() { return rawCutoutLeft; }
    int getRawCutoutTop() { return rawCutoutTop; }
    int getRawCutoutRight() { return rawCutoutRight; }

    @Override public void onGuestTouch(MotionEvent event) {
        if (act.input.trackImeTouch(pan, event)) updateImePan();
    }

    @Override public void cancelPendingTouch() {
        pan.cancelPendingTouch();
    }

    void clearTouch() {
        pan.clearTouch();
        updateImePan();
    }

    void onEditorChanged(ImeEditor editor) {
        pan.onEditorChanged(editor);
        applyImePan(editor);
    }

    // Native cursor coordinates are local to the unshifted SurfaceView. Translating the
    // view moves the whole surface tree and Android maps touches and drops back to it.
    private boolean updateImePan() {
        if (!applyImePan(act.ime.getEditor())) return false;
        act.ime.onTargetMoved();
        return true;
    }

    private boolean applyImePan(ImeEditor editor) {
        if (act.sv == null || act.root == null) return false;
        int lift = pan.lift(act.winId, editor, act.root.getHeight(),
            Math.max(act.root.getPaddingTop(), rawCutoutTop), act.sv.getTop(),
            act.sv.getWidth(), act.sv.getHeight(), act.dp(ImePan.MARGIN_DP));
        if (act.sv.getTranslationY() == -lift) return false;
        act.sv.setTranslationY(-lift);
        if (act.dropOverlay != null) act.dropOverlay.setTranslationY(-lift);
        return true;
    }

    void setKbdGestureExclusionRect(Rect rect) {
        kbdExclusionRect = (rect != null && !rect.isEmpty()) ? new Rect(rect) : null;
        applyGestureExclusionRects();
    }

    void setRailGestureExclusionRect(Rect rect) {
        if (rect == null || rect.isEmpty()) {
            railExclusionRect = null;
        } else {
            Rect clamped = new Rect(rect);
            int maxH = act.dp(140);
            if (clamped.height() > maxH) clamped.bottom = clamped.top + maxH;
            railExclusionRect = clamped;
        }
        applyGestureExclusionRects();
    }

    private void applyGestureExclusionRects() {
        if (act.root == null) return;
        List<Rect> rects = new ArrayList<>(2);
        if (kbdExclusionRect != null && !kbdExclusionRect.isEmpty()) rects.add(kbdExclusionRect);
        if (railExclusionRect != null && !railExclusionRect.isEmpty()) rects.add(railExclusionRect);
        act.root.setSystemGestureExclusionRects(rects);
    }

    void installWindowInsets(FrameLayout root) {
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                // Transient bars revealed by the keyboard do not change window policy.
                int bars = WindowInsets.Type.systemBars();
                if (hideStatusBar(act.getResources().getConfiguration())) bars &= ~WindowInsets.Type.statusBars();
                Insets sys = insets.getInsetsIgnoringVisibility(bars);
                Insets imeIns = insets.getInsets(WindowInsets.Type.ime());
                Insets gest = insets.getInsets(WindowInsets.Type.systemGestures());
                Insets cut = insets.getInsets(WindowInsets.Type.displayCutout());
                boolean cutoutChanged = rawCutoutLeft != cut.left || rawCutoutTop != cut.top
                    || rawCutoutRight != cut.right;
                rawCutoutLeft = cut.left;
                rawCutoutTop = cut.top;
                rawCutoutRight = cut.right;
                int maxCutDp = DisplayPrefs.getCutoutMaxDp(act);
                float density = act.getResources().getDisplayMetrics().density;
                int left = Math.max(sys.left, ViewportLayoutLogic.effectiveCutoutInset(cut.left, maxCutDp, density));
                int top = Math.max(sys.top, ViewportLayoutLogic.effectiveCutoutInset(cut.top, maxCutDp, density));
                int right = Math.max(sys.right, ViewportLayoutLogic.effectiveCutoutInset(cut.right, maxCutDp, density));
                int bottom = Math.max(sys.bottom, ViewportLayoutLogic.effectiveCutoutInset(cut.bottom, maxCutDp, density));
                gestureInsetLeft = gest.left;
                gestureInsetRight = gest.right;
                boolean imeVis = insets.isVisible(WindowInsets.Type.ime());
                pan.onInsets(imeVis, imeIns.bottom);
                act.ime.onImeInsetsChanged(imeVis);
                boolean paddingChanged = left != v.getPaddingLeft() || top != v.getPaddingTop()
                    || right != v.getPaddingRight() || bottom != v.getPaddingBottom();
                if (paddingChanged) {
                    v.setPadding(left, top, right, bottom);
                    syncViewportLayout(false);
                } else {
                    updateImePan();
                }
                act.ime.updateKbdButtonImeMargin(pan.imeBottom());
                if (paddingChanged || cutoutChanged) act.hud.updateInsets();
                act.input.onViewportInsetsChanged(pan.imeBottom());
                return WindowInsets.CONSUMED;
            });
        } else {
            root.setFitsSystemWindows(true);
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                DisplayCutout dc = insets.getDisplayCutout();
                rawCutoutLeft = dc != null ? dc.getSafeInsetLeft() : 0;
                rawCutoutTop = dc != null ? dc.getSafeInsetTop() : 0;
                rawCutoutRight = dc != null ? dc.getSafeInsetRight() : 0;
                WindowInsets out = v.onApplyWindowInsets(insets);
                act.hud.updateInsets();
                return out;
            });
        }
    }

    void onRootLayoutChanged(View v, int l, int t, int r, int b) {
        int aw = (r - l) - v.getPaddingLeft() - v.getPaddingRight();
        int ah = (b - t) - v.getPaddingTop() - v.getPaddingBottom();
        if (aw > 0 && ah > 0 && (aw != lastAvailW || ah != lastAvailH)) {
            lastAvailW = aw;
            lastAvailH = ah;
            syncViewportLayout(false);
        }
    }

    void onSurfaceLayoutChanged(int l, int t, int r, int b, int ol, int ot, int or2, int ob) {
        boolean sizeChanged = (r - l) != (or2 - ol) || (b - t) != (ob - ot);
        if (sizeChanged) pan.clearTouch();
        if (!updateImePan() && (sizeChanged || l != ol || t != ot)) act.ime.onTargetMoved();
        if (pendingViewportReattach && (r - l) > 0 && (b - t) > 0 && !sizeChanged) {
            pendingViewportReattach = false;
            Choreographer.getInstance().removeFrameCallback(viewportReattachFrameCb);
            act.sv.removeCallbacks(viewportReattachTask);
            act.sv.post(this::reattachSurface);
        }
    }

    void applyDisplaySettings(boolean reattachIfUnchanged) {
        if (act.isFinishing() || act.isDestroyed()) return;
        applyWindowChrome(act.getResources().getConfiguration(), true);
        if (act.root != null) act.root.requestApplyInsets();
        syncViewportLayout(reattachIfUnchanged);
        act.input.syncInputSettings();
    }

    void onClientSizeChanged(int w, int h) {
        if (act.isFinishing() || act.isDestroyed() || act.winId <= 0) return;
        if (ViewportLayoutLogic.parseWindowSize(WaylandServer.effectiveWindowSize(act.winId)).isClientSize()) {
            syncViewportLayout(true);
        }
    }

    private void runViewportReattach() {
        if (!pendingViewportReattach || act.isFinishing() || act.isDestroyed() || act.sv == null) return;
        if (act.sv.isLayoutRequested()) {
            if (act.sv.isAttachedToWindow()) {
                Choreographer.getInstance().postFrameCallback(viewportReattachFrameCb);
            }
            return;
        }
        pendingViewportReattach = false;
        reattachSurface();
    }

    void cancelPendingReattach() {
        pendingViewportReattach = false;
        Choreographer.getInstance().removeFrameCallback(viewportReattachFrameCb);
        if (act.sv != null) act.sv.removeCallbacks(viewportReattachTask);
    }

    void onResume() {
        registerDisplayListener();
        requestHighRefreshRate();
    }

    void onPause() {
        clearTouch();
        unregisterDisplayListener();
    }

    void onConfigurationChanged(Configuration newConfig) {
        applyWindowChrome(newConfig, true);
        requestHighRefreshRate();
    }

    void onDestroy() {
        pan.clearTouch();
        unregisterDisplayListener();
        cancelPendingReattach();
    }

    private void registerDisplayListener() {
        if (displayListenerRegistered || act.isFinishing() || act.isDestroyed()) return;
        DisplayManager dm = (DisplayManager) act.getSystemService(Context.DISPLAY_SERVICE);
        if (dm != null) {
            displayManager = dm;
            dm.registerDisplayListener(displayListener, WaylandServer.MAIN);
            displayListenerRegistered = true;
        }
    }

    private void unregisterDisplayListener() {
        if (!displayListenerRegistered) return;
        displayListenerRegistered = false;
        if (displayManager != null) {
            try {
                displayManager.unregisterDisplayListener(displayListener);
            } catch (Throwable ignored) {}
        }
    }

    private int[] computeAvailableSize() {
        if (act.root != null) {
            int w = act.root.getWidth() - act.root.getPaddingLeft() - act.root.getPaddingRight();
            int h = act.root.getHeight() - act.root.getPaddingTop() - act.root.getPaddingBottom();
            if (w > 0 && h > 0) return new int[]{ w, h };
        }
        DisplayMetrics dm = act.getResources().getDisplayMetrics();
        return new int[]{ dm.widthPixels, dm.heightPixels };
    }

    private ViewportLayoutLogic.ViewportLayout viewportLayout(ViewportLayoutLogic.ViewportSpec spec, int[] avail) {
        WaylandWindowRegistry.WindowEntry e = WaylandWindowRegistry.getWindowEntry(act.winId);
        float density = act.getResources().getDisplayMetrics().density;
        return ViewportLayoutLogic.computeViewportLayout(spec, avail[0], avail[1],
            e != null ? e.clientW : 0, e != null ? e.clientH : 0,
            e != null ? e.display.effectiveSurfaceScale120(density) : 120);
    }

    void syncViewportLayout(boolean reattachIfUnchanged) {
        if (act.sv == null || act.isFinishing() || act.isDestroyed()) return;
        ViewportLayoutLogic.ViewportSpec spec = ViewportLayoutLogic.parseWindowSize(WaylandServer.effectiveWindowSize(act.winId));
        int[] avail = computeAvailableSize();
        if (act.root != null && act.root.getWidth() > 0 && act.root.getHeight() > 0) {
            lastAvailW = avail[0];
            lastAvailH = avail[1];
        }
        ViewportLayoutLogic.ViewportLayout vl = viewportLayout(spec, avail);

        int wantW = vl.fillParent ? ViewGroup.LayoutParams.MATCH_PARENT : Math.max(1, vl.viewW);
        int wantH = vl.fillParent ? ViewGroup.LayoutParams.MATCH_PARENT : Math.max(1, vl.viewH);
        boolean sizeChanged = applyViewportLayoutParams(act.sv, wantW, wantH);
        if (act.dropOverlay != null) applyViewportLayoutParams(act.dropOverlay, wantW, wantH);

        updateImePan();
        Surface s = act.sv.getHolder().getSurface();
        boolean hasValidSurface = act.winId > 0 && s != null && s.isValid() && act.sv.getWidth() > 0 && act.sv.getHeight() > 0;
        if ((sizeChanged || pendingViewportReattach) && hasValidSurface) {
            pendingViewportReattach = true;
            Choreographer.getInstance().removeFrameCallback(viewportReattachFrameCb);
            Choreographer.getInstance().postFrameCallback(viewportReattachFrameCb);
        } else if (hasValidSurface && (reattachIfUnchanged || !vl.sameCanvas(attachedLayout))) {
            reattachSurface();
        }
    }

    private static boolean applyViewportLayoutParams(View v, int w, int h) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp.width == w && lp.height == h) return false;
        lp.width = w;
        lp.height = h;
        v.setLayoutParams(lp);
        return true;
    }

    private boolean hideStatusBar(Configuration cfg) {
        boolean landscape = cfg != null && cfg.orientation == Configuration.ORIENTATION_LANDSCAPE;
        return ViewportLayoutLogic.shouldHideStatusBar(
            DisplayPrefs.getStatusBarMode(act), landscape, act.isInMultiWindowMode());
    }

    @SuppressWarnings("deprecation")
    void applyWindowChrome(Configuration cfg, boolean canTouchController) {
        Window win = act.getWindow();
        if (win == null) return;
        boolean hideStatus = hideStatusBar(cfg);
        if (Build.VERSION.SDK_INT >= 30) {
            win.setDecorFitsSystemWindows(false);
            WindowManager.LayoutParams lp = win.getAttributes();
            if (lp.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS) {
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
                win.setAttributes(lp);
            }
            if (canTouchController) {
                WindowInsetsController c = win.getInsetsController();
                if (c != null) {
                    c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    if (hideStatus) c.hide(WindowInsets.Type.statusBars());
                    else c.show(WindowInsets.Type.statusBars());
                }
            }
        } else {
            // On API 29 the manifest's adjustNothing leaves the keyboard over the canvas.
            /* shortcut: API 29 lacks separate WindowInsets.Type.displayCutout; dp threshold toggles SHORT_EDGES vs DEFAULT. */
            WindowManager.LayoutParams lp = win.getAttributes();
            int want = DisplayPrefs.getCutoutMaxDp(act) != 0
                ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT;
            if (lp.layoutInDisplayCutoutMode != want) {
                lp.layoutInDisplayCutoutMode = want;
                win.setAttributes(lp);
            }
            if (canTouchController) {
                int vis = hideStatus
                    ? (View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
                    : View.SYSTEM_UI_FLAG_VISIBLE;
                win.getDecorView().setSystemUiVisibility(vis);
            }
        }
    }

    @SuppressWarnings("deprecation")
    private Display resolveActivityDisplay() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                Display d = act.getDisplay();
                if (d != null) return d;
            } catch (Throwable ignored) {}
        }
        WindowManager wm = act.getWindowManager();
        return wm != null ? wm.getDefaultDisplay() : null;
    }

    private ViewportLayoutLogic.DisplayRefreshChoice resolveDisplayRefresh() {
        return WaylandServer.queryDisplayRefresh(resolveActivityDisplay());
    }

    void onSurfaceViewCreated(View sv) {
        appliedViewFrameRate = applyViewRequestedFrameRate(sv, targetRefreshHz, appliedViewFrameRate, true);
    }

    private void applySurfaceFrameRate(Surface s, float hz, boolean force) {
        if (s == null || !s.isValid() || hz <= 0f) return;
        if (!ViewportLayoutLogic.shouldUpdateFrameRate(appliedSurfaceHz, hz, force)) return;
        /*
         * Intentionally pass FRAME_RATE_COMPATIBILITY_DEFAULT + CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS:
         * - DEFAULT (ExplicitDefault) is SurfaceFlinger's interactive graphics/game mode; FIXED_SOURCE
         *   is for fixed-cadence video and can pick integer divisors (e.g. 72 Hz for 144 Hz on a
         *   120 Hz-capped panel), while AT_LEAST is API 36+ UI-only.
         * - ONLY_IF_SEAMLESS prevents black-screen flicker on non-seamless / HDMI panels while still
         *   switching seamlessly across 60/90/120/144 Hz VRR/LTPO modes.
         */
        if (Build.VERSION.SDK_INT >= 31) {
            s.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                           Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS);
            appliedSurfaceHz = hz;
        } else if (Build.VERSION.SDK_INT >= 30) {
            s.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
            appliedSurfaceHz = hz;
        }
    }

    void requestHighRefreshRate() {
        ViewportLayoutLogic.DisplayRefreshChoice choice = resolveDisplayRefresh();
        targetRefreshHz = choice.refreshHz;
        Window win = act.getWindow();
        if (win != null) {
            WindowManager.LayoutParams lp = win.getAttributes();
            boolean changed = false;
            if (lp.preferredDisplayModeId != choice.modeId) {
                lp.preferredDisplayModeId = choice.modeId;
                changed = true;
            }
            if (choice.refreshHz > 0f && Math.abs(lp.preferredRefreshRate - choice.refreshHz) > 0.5f) {
                lp.preferredRefreshRate = choice.refreshHz;
                changed = true;
            }
            if (disableWindowFrameRatePowerSavings(lp)) {
                changed = true;
            }
            if (changed) win.setAttributes(lp);
        }
        if (act.winId > 0) {
            WaylandServer.setWindowRefreshRate(act.winId, targetRefreshHz);
        }
        if (act.sv != null) {
            appliedViewFrameRate = applyViewRequestedFrameRate(
                act.sv, targetRefreshHz, appliedViewFrameRate, false);
            applySurfaceFrameRate(act.sv.getHolder().getSurface(), targetRefreshHz, false);
        }
    }

    void onSurfaceChanged(SurfaceHolder holder, int width, int height) {
        cancelPendingReattach();
        if (act.winId > 0 && width > 0 && height > 0) {
            requestHighRefreshRate();
            Surface s = holder.getSurface();
            appliedViewFrameRate = applyViewRequestedFrameRate(
                act.sv, targetRefreshHz, appliedViewFrameRate, true);
            applySurfaceFrameRate(s, targetRefreshHz, true);
            if (act.hasWindowFocus()) WaylandServer.syncClipboardFromAndroid(act);
            attachSurfaceForSize(s, width, height);
        }
    }

    void reattachSurface() {
        Surface s = act.sv != null ? act.sv.getHolder().getSurface() : null;
        if (act.sv != null) attachSurfaceForSize(s, act.sv.getWidth(), act.sv.getHeight());
    }

    private void attachSurfaceForSize(Surface s, int width, int height) {
        if (act.winId <= 0 || s == null || !s.isValid() || width <= 0 || height <= 0) return;
        ViewportLayoutLogic.ViewportSpec spec = ViewportLayoutLogic.parseWindowSize(WaylandServer.effectiveWindowSize(act.winId));
        ViewportLayoutLogic.ViewportLayout layout = viewportLayout(spec, computeAvailableSize());
        int virtW, virtH;
        if (spec.isFullscreen()) {
            virtW = 0;
            virtH = 0;
        } else if (spec.mode == ViewportLayoutLogic.ViewportSpec.MODE_FIXED && !spec.aspectFit) {
            virtW = width;
            virtH = height;
        } else {
            virtW = layout.virtW;
            virtH = layout.virtH;
        }
        WaylandWindowRegistry.attachSurface(act.winId, s, width, height, virtW, virtH, layout.unmaximized, layout.scale120);
        attachedLayout = layout;
        act.input.onSurfaceChanged();
    }
}
