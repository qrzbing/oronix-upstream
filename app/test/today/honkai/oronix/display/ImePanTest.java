package today.honkai.oronix.display;

import today.honkai.oronix.input.ImeEditor;

public final class ImePanTest {
    private static ImeEditor editor(int win, int session, int y) {
        return new ImeEditor(win, session, 1, 0, 0, null, 0, 0, 0,
            30, y, 0, y < 0 ? 0 : 20, 0, 0);
    }

    private static void expect(ImePan pan, ImeEditor editor, int expected, String reason) {
        int actual = pan.lift(1, editor, 1000, 40, 100, 500, 800, 32);
        if (actual != expected) {
            throw new AssertionError(reason + " expected " + expected + ", got " + actual);
        }
    }

    private static void tap(ImePan pan, ImeEditor editor) {
        pan.onDown(1, editor, 30, 700, 100);
        pan.onMotion(33, 704);
        pan.onUp(100, 180);
    }

    private static void caretWins() {
        ImePan pan = new ImePan(25, 500);
        ImeEditor caret = editor(1, 7, 500);
        pan.onDown(1, null, 30, 700, 100);
        pan.onEditorChanged(caret);
        pan.onUp(100, 180);
        pan.onInsets(true, 400);
        expect(pan, caret, 52, "caret before UP wins");
        ImeEditor moved = editor(1, 7, 200);
        pan.onEditorChanged(moved);
        expect(pan, moved, 0, "cursor movement with unchanged commit serial restores the view");
        ImeEditor missing = editor(1, 7, -1);
        pan.onEditorChanged(missing);
        expect(pan, missing, 0, "losing a caret cannot uncover the old touch");

        pan.onInsets(false, 0);
        tap(pan, caret);
        pan.onInsets(true, 400);
        expect(pan, caret, 52, "a tap cannot supersede an existing caret");
        pan.onEditorChanged(missing);
        expect(pan, missing, 0, "a touch made with a known caret was never a fallback");
        expect(pan, editor(2, 7, 700), 0, "foreign window");
        expect(pan, editor(1, 7, 800), 0, "offscreen caret");
    }

    private static void firstEnable() {
        for (boolean early : new boolean[]{true, false}) {
            ImePan pan = new ImePan(25, 500);
            ImeEditor field = editor(1, 7, -1);
            pan.onDown(1, null, 30, 700, 100);
            if (early) pan.onEditorChanged(field);
            pan.onUp(100, 180);
            if (!early) pan.onEditorChanged(field);
            pan.onInsets(false, 0);
            pan.onInsets(true, 400);
            expect(pan, field, 232, "first enable before or after UP");
            pan.onEditorChanged(editor(1, 7, -1));
            pan.onInsets(true, 350);
            expect(pan, field, 182, "same session and changed keyboard height");
            ImeEditor caret = editor(1, 7, 500);
            pan.onEditorChanged(caret);
            expect(pan, caret, 2, "a later caret replaces the temporary tap");
            pan.onEditorChanged(field);
            expect(pan, field, 0, "only one fallback per interaction");
        }

        ImePan pan = new ImePan(25, 500);
        ImeEditor field = editor(1, 7, -1);
        pan.onDown(1, null, 30, 700, 100);
        pan.onEditorChanged(field);
        pan.onInsets(true, 400);
        expect(pan, field, 0, "keyboard before UP waits for a confirmed tap");
        pan.onUp(100, 180);
        expect(pan, field, 232, "UP can confirm the touch that opened the keyboard");
    }

    private static void manualKeyboard() {
        ImePan pan = new ImePan(25, 500);
        pan.onInsets(true, 400);
        expect(pan, null, 0, "manual keyboard without a target");
        pan.onInsets(false, 0);
        tap(pan, null);
        pan.onInsets(true, 400);
        expect(pan, null, 232, "manual keyboard can use a terminal tap");
        pan.onDown(1, null, 30, 200, 1000);
        pan.onUp(1000, 1100);
        expect(pan, null, 232, "a visible-panel touch cannot move the existing target");
        pan.onInsets(false, 0);
        pan.onInsets(true, 400);
        expect(pan, null, 0, "reopening cannot reuse the last interaction");
        pan.onInsets(false, 0);
        pan.onDown(1, null, 30, 700, 100);
        pan.onInsets(true, 0);
        pan.onInsets(false, 0);
        pan.onUp(100, 180);
        pan.onInsets(true, 400);
        expect(pan, null, 0, "a floating keyboard also ends the interaction on close");
    }

    private static void sessionBoundaries() {
        ImeEditor first = editor(1, 7, -1);
        for (ImeEditor replacement : new ImeEditor[]{null, editor(1, 8, -1), editor(2, 7, -1)}) {
            ImePan pan = new ImePan(25, 500);
            pan.onDown(1, first, 30, 700, 100);
            pan.onEditorChanged(replacement);
            pan.onUp(100, 180);
            pan.onInsets(true, 400);
            expect(pan, replacement, 0, "an in-flight press cannot cross an editor boundary");
            pan.onEditorChanged(first);
            expect(pan, first, 0, "returning to the same session cannot revive a press");
            pan.onInsets(false, 0);
            tap(pan, first);
            pan.onInsets(true, 400);
            expect(pan, first, 232, "tap in an existing cursorless editor");
            pan.onEditorChanged(replacement);
            pan.onEditorChanged(first);
            expect(pan, first, 0, "editor changes retire a visible fallback");
        }
        ImePan pan = new ImePan(25, 500);
        tap(pan, null);
        pan.onInsets(true, 400);
        pan.clearTouch();
        expect(pan, null, 0, "detaching the window clears the active target");
    }

    private static void gestures() {
        ImePan pan = new ImePan(25, 500);
        tap(pan, null);
        pan.cancelPendingTouch();
        pan.onUp(100, 220);
        pan.onInsets(true, 400);
        expect(pan, null, 0, "a wheel, navigation key or trackpad gesture cancels the prior tap");
        pan.onInsets(false, 0);
        tap(pan, null);
        pan.onDown(1, null, 30, 700, 300);
        pan.onMotion(30, 706);
        pan.onMotion(30, 700);
        pan.onUp(300, 390);
        pan.onInsets(true, 400);
        expect(pan, null, 0, "scroll out and back cancels both the old tap and the press");
        pan.onInsets(false, 0);
        pan.onDown(1, null, 30, 700, 100);
        pan.cancelPendingTouch();
        pan.onUp(100, 180);
        pan.onInsets(true, 400);
        expect(pan, null, 0, "additional fingers or CANCEL invalidate the press");
        pan.onInsets(false, 0);
        pan.onDown(1, null, 30, 700, 100);
        if (pan.onUp(101, 180)) throw new AssertionError("foreign UP accepted");
        pan.onUp(100, 600);
        pan.onInsets(true, 400);
        expect(pan, null, 0, "long press is not a tap");
    }

    private static void desktopTap() {
        ImePan pan = new ImePan(25, 500);
        long down = (1L << 32) + 123;
        pan.onDown(1, null, 30, 700, down);
        pan.onInsets(true, 400);
        if (pan.tapTime(1, null, 500, 800) != -1) throw new AssertionError("unconfirmed press");
        pan.onUp(down, down + 80);
        if (pan.tapTime(1, null, 500, 800) != 123) throw new AssertionError("WM timestamp");
        if (pan.tapTime(2, null, 500, 800) != -1) throw new AssertionError("wrong target");
        pan.onInsets(true, 0);
        pan.onInsets(false, 0);
        pan.onInsets(true, 400);
        if (pan.tapTime(1, null, 500, 800) != -1) throw new AssertionError("stale floating-panel tap");
    }

    public static void main(String[] args) {
        caretWins();
        firstEnable();
        manualKeyboard();
        sessionBoundaries();
        gestures();
        desktopTap();
        System.out.println("ImePanTest passed");
    }
}
