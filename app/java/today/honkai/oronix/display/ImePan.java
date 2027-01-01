package today.honkai.oronix.display;

import today.honkai.oronix.input.ImeEditor;

/** A direct tap can stand in for a missing caret for one keyboard opening. */
public final class ImePan {
    public static final int MARGIN_DP = 32;
    private final int slopSq;
    private final long longPressMs;
    // A floating panel is visible with zero overlap. Only a hidden panel accepts a new tap.
    private int panelBottom = -1;
    private Touch down;
    private Touch tap;

    private static final class Touch {
        final int winId;
        int session;
        final float x, y;
        final long downTimeMs;

        Touch(int winId, ImeEditor editor, float x, float y, long downTimeMs) {
            this.winId = winId;
            session = editor == null ? 0 : editor.session;
            this.x = x;
            this.y = y;
            this.downTimeMs = downTimeMs;
        }
    }

    public ImePan(int slopSq, long longPressMs) {
        this.slopSq = slopSq;
        this.longPressMs = longPressMs;
    }

    public void onDown(int winId, ImeEditor editor, float x, float y, long downTimeMs) {
        cancelPendingTouch();
        if (panelBottom >= 0 || winId <= 0 || !Float.isFinite(x) || !Float.isFinite(y)
                || (editor != null && (editor.winId != winId || editor.hasCursor()))) return;
        down = new Touch(winId, editor, x, y, downTimeMs);
    }

    public void onMotion(float x, float y) {
        if (down == null) return;
        float dx = x - down.x, dy = y - down.y;
        if (!Float.isFinite(dx) || !Float.isFinite(dy) || dx * dx + dy * dy > slopSq) down = null;
    }

    public boolean onUp(long downTimeMs, long eventTimeMs) {
        if (down == null || down.downTimeMs != downTimeMs) return false;
        long duration = eventTimeMs - downTimeMs;
        if (duration >= 0 && duration < longPressMs) tap = down;
        down = null;
        return tap != null;
    }

    public void cancelPendingTouch() {
        down = null;
        if (panelBottom < 0) tap = null;
    }

    public void clearTouch() {
        down = tap = null;
    }

    /** True when a visible panel must stop using a previously sent fallback. */
    public boolean onEditorChanged(ImeEditor editor) {
        Touch touch = down != null ? down : tap;
        if (touch == null) return false;
        if (editor == null || editor.winId != touch.winId || editor.hasCursor()) {
            clearTouch();
        } else if (touch.session == 0 && panelBottom < 0) {
            // The first enable can arrive on either side of UP. Bind it only once.
            touch.session = editor.session;
        } else if (touch.session != editor.session) {
            clearTouch();
        }
        return tap == null && down == null && panelBottom > 0;
    }

    public void onInsets(boolean visible, int bottom) {
        if (!visible && panelBottom >= 0) clearTouch();
        panelBottom = visible ? bottom : -1;
    }

    public int imeBottom() {
        return Math.max(0, panelBottom);
    }

    public boolean visible() { return panelBottom >= 0; }

    /** WM v1 echoes the original Android input timestamp as unsigned milliseconds. */
    public long tapTime(int winId, ImeEditor editor, int viewWidth, int viewHeight) {
        return tapY(winId, editor, viewWidth, viewHeight) < 0 ? -1 : (tap.downTimeMs & 0xffff_ffffL);
    }

    private float tapY(int winId, ImeEditor editor, int viewWidth, int viewHeight) {
        if (panelBottom <= 0 || tap == null || tap.winId != winId ||
                (editor != null && (editor.winId != winId || editor.hasCursor())) ||
                tap.session != (editor == null ? 0 : editor.session) ||
                tap.x < 0 || tap.x >= viewWidth || tap.y < 0 || tap.y >= viewHeight) return -1;
        return tap.y;
    }

    int lift(int winId, ImeEditor editor, int rootHeight, int safeTop, int viewTop,
             int viewWidth, int viewHeight, int margin) {
        if (panelBottom <= 0 || winId <= 0 || (editor != null && editor.winId != winId)) return 0;
        if (editor != null && editor.hasCursor()) {
            if (editor.x < 0 || editor.x >= viewWidth) return 0;
            return ViewportLayoutLogic.imePan(rootHeight, panelBottom, safeTop, viewTop, viewHeight,
                editor.y, editor.height, margin);
        }
        return ViewportLayoutLogic.imePan(rootHeight, panelBottom, safeTop, viewTop, viewHeight,
            (int) tapY(winId, editor, viewWidth, viewHeight), 0, margin);
    }
}
