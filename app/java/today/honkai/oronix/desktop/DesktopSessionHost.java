package today.honkai.oronix.desktop;

import android.app.Activity;
import android.content.Context;
import android.graphics.Insets;
import android.os.Looper;
import android.util.SparseArray;
import android.util.SparseBooleanArray;
import android.util.SparseIntArray;
import android.view.Choreographer;
import android.view.Surface;
import java.util.List;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.display.WaylandWindowRegistry;
import today.honkai.oronix.input.ImeEditor;
import today.honkai.oronix.input.WaylandKeyHost;
import today.honkai.oronix.platform.SessionManager;

/**
 * Per-instance external Linux WM session host coordinating Stage 1A's native C IPC bridge
 * ({@code WaylandServer.wmIpc*}), {@link DesktopWmSupervisor}, instance-scoped window replay,
 * on-demand 120Hz Choreographer VSync, and Wayland/IME/focus/host-action routing.
 */
public final class DesktopSessionHost implements
        WaylandWindowRegistry.DesktopHostBridge,
        DesktopWmSupervisor.Listener,
        Choreographer.FrameCallback {

    private static final class WinDecoState {
        boolean bound;
        int activeMode;
    }

    final String instanceId;
    final SessionManager.InstanceSession session;
    private final Runnable release;
    final String desktopWm;
    private final DesktopHostActivity act;
    private final DesktopWmSupervisor supervisor;
    private final SparseArray<WinDecoState> decoCache = new SparseArray<>();
    private final SparseBooleanArray hostedWinIds = new SparseBooleanArray();
    private final SparseIntArray popupToWin = new SparseIntArray();

    final long generation;
    private final DesktopSink sink = new DesktopSink(DesktopHostActivity.DESKTOP_EXEC,
        WaylandServer.MAIN::post, WaylandServer::wmIpcStop, this::resetWm);

    private int canvasW, canvasH;
    private int densityDpi = 160;
    private int refreshMhz = 60000;

    int focusedWinId = 0;
    private int imeTargetWinId = 0;
    private boolean paused = true;
    private boolean destroyed = false;
    private boolean bridgeRegistered = false;
    private DesktopWmSupervisor.State lastSupState = DesktopWmSupervisor.State.IDLE;
    private String lastSupDetail = "";

    private boolean frameScheduled = false;
    private volatile boolean clientVsyncRequested = false;
    private int wmKickFrames = 0;

    DesktopSessionHost(DesktopHostActivity activity, SessionManager.InstanceSession session,
                       long generation, String desktopWm) {
        this.generation = generation;
        this.act = activity;
        this.session = session;
        this.instanceId = session.id;
        this.desktopWm = DesktopWmLogic.normalizeDesktopWm(desktopWm);
        Context appCtx = activity.getApplicationContext();
        this.supervisor = new DesktopWmSupervisor(appCtx, session, generation, this.desktopWm, this);
        release = session.attachDesktop(generation, this::onSessionStopped);
        if (release == null) {
            WaylandServer.MAIN.post(this::onSessionStopped);
            return;
        }
        WaylandWindowRegistry.registerDesktopHost(this);
        this.bridgeRegistered = true;
    }

    int getEffectiveImeWinId() { return imeTargetWinId > 0 ? imeTargetWinId : focusedWinId; }
    boolean isWmConnected() { return sink.connected() && isCurrentHost(); }
    boolean hasOpenPopups() { return popupToWin.size() > 0; }
    @Override public long ownerToken() { return sink.token(); }

    boolean belongsToThisInstance(String winInstId) {
        if (instanceId.isEmpty()) return false;
        if (winInstId != null && !winInstId.isEmpty()) return instanceId.equals(winInstId);
        String sole = SessionManager.soleRunningInstanceId();
        return instanceId.equals(sole) || SessionManager.runningCount() <= 1;
    }

    /* ======================== SINK & IPC LIFECYCLE ======================== */

    boolean openSink(Surface desktopSurface, Surface cursorParentSurface,
                     int width, int height, int dpi, float refreshHz) {
        if (!isCurrentHost() || !WaylandServer.visibleOnMain() || desktopSurface == null
                || !desktopSurface.isValid() || width <= 0 || height <= 0) {
            return false;
        }
        WaylandWindowRegistry.detachAllLocalActivitiesForDesktop(instanceId);
        int fps = Math.max(30, Math.min(240, Math.round(refreshHz > 0f ? refreshHz : 60f)));
        long tok = WaylandServer.openStreamSinkEx(
            desktopSurface, cursorParentSurface, width, height, fps,
            WaylandServer.SINK_MODE_DESKTOP, sink.token());
        if (!sink.opened(tok)) return false;
        canvasW = width;
        canvasH = height;
        densityDpi = dpi > 0 ? dpi : 160;
        refreshMhz = Math.max(30000, Math.round((refreshHz > 0f ? refreshHz : 60f) * 1000f));
        if (paused) WaylandServer.desktopSetPaused(tok, true);
        startIpcAndSupervisor();
        return true;
    }

    private void onSessionStopped() {
        if (!destroyed) act.exitDesktop(false, "instance_stopped");
    }

    private boolean isCurrentHost() {
        return session.acceptsDesktop(generation)
            && WaylandWindowRegistry.activeDesktopHost() == this;
    }

    private void startIpcAndSupervisor() {
        int w = canvasW, h = canvasH, dpi = densityDpi, refresh = refreshMhz;
        Insets safe = act.safeInsets;
        sink.startIpc(this::isCurrentHost, owner -> {
            String path = supervisor.getHostSocketPath();
            if (path == null || path.isEmpty()) return "instance_not_running";
            return sink.token() == owner && WaylandServer.wmIpcStart(
                owner, path, w, h, dpi, refresh, safe.left, safe.top, safe.right, safe.bottom) ? null : "ipc_bind_failed";
        }, error -> {
            if (error != null) {
                onStatusChanged(DesktopWmSupervisor.State.FAILED, error);
                return;
            }
            // Output changes may have overtaken the initial HELLO snapshot.
            if (!sink.connected()) sendOutputToWm();
            supervisor.start();
        });
    }

    void resizeSink(int width, int height, int dpi, float refreshHz) {
        if (destroyed || width <= 0 || height <= 0) return;
        canvasW = width;
        canvasH = height;
        if (dpi > 0) densityDpi = dpi;
        if (refreshHz > 0f) refreshMhz = Math.max(30000, Math.round(refreshHz * 1000f));
        long tok = sink.token();
        if (tok > 0L) WaylandServer.desktopResizeSink(tok, width, height);
        syncImeViewport();
        sendOutputToWm();
        kickVsync();
    }

    void onSafeInsetsChanged() {
        sendOutputToWm();
        kickVsync();
    }

    private void sendOutputToWm() {
        if ((!sink.listening() && !sink.connected()) || !isCurrentHost()) return;
        Insets safe = act.safeInsets;
        WaylandServer.wmIpcSendOutput(
            canvasW, canvasH, densityDpi, refreshMhz, safe.left, safe.top, safe.right, safe.bottom);
    }

    // Only the compositor sees keyboard occlusion. The WM always lays out the full desktop.
    void syncImeViewport() {
        long owner = sink.token();
        if (owner <= 0L || !isCurrentHost() || !WaylandServer.visibleOnMain()) return;
        int target = !paused && sink.connected() && !act.isStartMenuOpen() ? getEffectiveImeWinId() : 0;
        int bottom = WaylandWindowRegistry.imePanInset(act, target, act.imeBottomPx);
        WaylandServer.desktopImeViewport(owner, target, bottom, act.dp(ViewportLayoutLogic.IME_PAN_MARGIN_DP));
    }

    void setPaused(boolean isPaused) {
        paused = isPaused;
        syncImeViewport();
        long tok = sink.token();
        if (isPaused) {
            cancelScheduledFrame();
            if (tok > 0L) WaylandServer.desktopSetPaused(tok, true);
        } else {
            if (tok > 0L) WaylandServer.desktopSetPaused(tok, false);
            if (isWmConnected() || clientVsyncRequested) kickVsync();
        }
    }

    void retryWm() {
        if (!isCurrentHost()) return;
        if (sink.listening()) supervisor.retry();
        else startIpcAndSupervisor();
    }

    boolean closeSinkBounded(boolean notifyRestore, int maxWaitMs) {
        long tok = sink.close();
        return tok <= 0L || WaylandServer.closeStreamSinkTokenBounded(tok, notifyRestore, maxWaitMs);
    }

    private void resetWm() {
        cancelScheduledFrame();
        supervisor.stop();
        hostedWinIds.clear();
        clearFocusState();
    }

    void unregisterBridgeForExit() {
        if (bridgeRegistered) {
            bridgeRegistered = false;
            WaylandWindowRegistry.unregisterDesktopHost(this);
        }
    }

    void destroy() {
        if (destroyed) return;
        destroyed = true;
        unregisterBridgeForExit();
        closeSinkBounded(false, 150);
        // Both wmIpcStop and supervisor.stop enqueue on this worker first.
        if (release != null) DesktopHostActivity.DESKTOP_EXEC.execute(release);
        decoCache.clear();
        popupToWin.clear();
    }

    private void clearFocusState() {
        int prev = focusedWinId;
        focusedWinId = 0;
        imeTargetWinId = 0;
        syncImeViewport();
        if (prev > 0 && act.isHostAlive()) act.onFocusedWinChanged(prev, 0);
        if (act.isHostAlive()) act.ime.onActiveWindowChanged(0, null);
    }

    /* ======================== ON-DEMAND 120HZ VSYNC ======================== */

    private void cancelScheduledFrame() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            WaylandServer.MAIN.post(this::cancelScheduledFrame);
            return;
        }
        if (frameScheduled) {
            frameScheduled = false;
            try { Choreographer.getInstance().removeFrameCallback(this); } catch (Throwable ignored) {}
        }
    }

    private void scheduleFrame() {
        if (destroyed || paused || frameScheduled || sink.token() <= 0L) return;
        frameScheduled = true;
        Choreographer.getInstance().postFrameCallback(this);
    }

    void kickVsync() {
        if (destroyed || paused || sink.token() <= 0L) return;
        if (wmKickFrames < 2) wmKickFrames = 2;
        scheduleFrame();
    }

    @Override
    public void doFrame(long nowNs) {
        frameScheduled = false;
        if (destroyed || paused) return;
        long tok = sink.token();
        if (tok <= 0L) return;

        boolean clientNeeds = clientVsyncRequested;
        clientVsyncRequested = false;
        boolean wmWants = isWmConnected() && WaylandServer.wmIpcWantsVsync();
        if (wmWants) {
            WaylandServer.wmIpcSendVsync(nowNs);
            WaylandServer.desktopVsync(tok, nowNs);
        } else if (clientNeeds || wmKickFrames > 0) {
            WaylandServer.desktopVsync(tok, nowNs);
        }

        if (wmKickFrames > 0) wmKickFrames--;
        if (!destroyed && !paused && sink.token() == tok
                && (wmWants || clientVsyncRequested || wmKickFrames > 0)) {
            scheduleFrame();
        }
    }

    /* ======================== INPUT FORWARDING ======================== */

    boolean dispatchTouch(int androidActionMasked, int activePointerId, int count,
                          int[] pointerIds, float[] xs, float[] ys, int timeMs) {
        if (!isWmConnected()) return false;
        int action = DesktopWmLogic.mapAndroidTouchAction(androidActionMasked);
        if (action < 0) return false;
        boolean fastPath = WaylandServer.wmIpcDispatchTouch(
            action, timeMs, activePointerId, count, pointerIds, xs, ys);
        if (!fastPath || action == DesktopWmLogic.TOUCH_DOWN) kickVsync();
        return true;
    }

    boolean dispatchPointer(int kind, int timeMs, float x, float y, int arg) {
        if (!isWmConnected()) return false;
        boolean fastPath = WaylandServer.wmIpcDispatchPointer(kind, timeMs, x, y, arg);
        if (!fastPath) kickVsync();
        return true;
    }

    boolean dispatchKey(int action, int evdevKey, int effMods, int lockedMods, int timeMs) {
        if (!isWmConnected()) return false;
        int state = action == WaylandKeyHost.KEY_DOWN ? 1 : 0;
        WaylandServer.wmIpcSendKey(timeMs, evdevKey, state, effMods, lockedMods);
        kickVsync();
        return true;
    }

    boolean sendBack() {
        if (!isWmConnected()) return false;
        WaylandServer.wmIpcSendBack();
        kickVsync();
        return true;
    }

    /* ======================== WINDOW META & REPLAY ======================== */

    private void sendWindowMeta(boolean isUpdate, WaylandServer.WindowSnapshot s) {
        if (!isWmConnected() || s == null || s.winId <= 0) return;
        hostedWinIds.put(s.winId, true);
        WinDecoState ds = decoCache.get(s.winId);
        boolean decoBound = ds != null && ds.bound;
        boolean clientSsd = ds != null && ds.activeMode == DesktopWmLogic.DECO_MODE_SERVER;
        int flags = DesktopWmLogic.buildWinFlags(
            s.isX11, s.modalMode == WaylandServer.MODAL_EXPLICIT_TRUE, decoBound, clientSsd);
        WaylandServer.wmIpcSendWinMeta(
            isUpdate, s.winId, s.parentWinId, s.clientW, s.clientH, flags, s.title, s.appId);
    }

    private void replayOpenWindowsToWm() {
        List<WaylandServer.WindowSnapshot> snaps = WaylandServer.listWindows(null);
        for (int i = snaps.size() - 1; i >= 0; i--) {
            WaylandServer.WindowSnapshot s = snaps.get(i);
            if (s == null || s.winId <= 0
                    || WaylandWindowRegistry.isExternallyHosted(s.winId)
                    || !belongsToThisInstance(s.instanceId)) {
                continue;
            }
            sendWindowMeta(false, s);
        }
    }

    private void syncImeActiveWindow() {
        int next = getEffectiveImeWinId();
        if (!act.isHostAlive()) return;
        syncImeViewport();
        act.ime.onActiveWindowChanged(next, WaylandWindowRegistry.getWindowEditor(next));
    }

    private void setImeTargetWindow(int winId) {
        int next = Math.max(0, winId);
        if (imeTargetWinId == next) return;
        imeTargetWinId = next;
        syncImeActiveWindow();
    }

    /* Desktop callbacks arrive in order on the main thread. */

    @Override
    public void onWmClientState(boolean connected, String name) {
        if (!isCurrentHost() || !sink.clientState(connected)) return;
        if (connected) {
            String wmClientName = name != null ? name : "";
            AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "wm",
                "External WM connected: " + (wmClientName.isEmpty() ? desktopWm : wmClientName));
            sendOutputToWm();
            replayOpenWindowsToWm();
            act.onWmOverlayState(true, wmClientName, lastSupState, lastSupDetail);
            kickVsync();
        } else {
            AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "wm", "External WM disconnected");
            hostedWinIds.clear();
            clearFocusState();
            act.onWmOverlayState(false, "", lastSupState, lastSupDetail);
        }
    }

    @Override
    public void onWmFocusedWinChanged(int winId) {
        if (!isWmConnected()) return;
        int next = Math.max(0, winId);
        if (next != focusedWinId) {
            int prev = focusedWinId;
            focusedWinId = next;
            if (imeTargetWinId == 0 || imeTargetWinId == prev) {
                imeTargetWinId = 0;
                syncImeActiveWindow();
            }
            act.onFocusedWinChanged(prev, next);
        }
    }

    @Override
    public void onWmWinAction(int winId, int action) {
        if (!isWmConnected()) return;
        switch (action) {
            case DesktopWmLogic.WIN_ACT_CLOSE:
                if (winId > 0) WaylandServer.requestClose(winId);
                break;
            case DesktopWmLogic.WIN_ACT_FOCUS:
                if (winId > 0) {
                    WaylandServer.setFocus(winId, true);
                    if (focusedWinId != winId) {
                        int prev = focusedWinId;
                        focusedWinId = winId;
                        if (imeTargetWinId == 0 || imeTargetWinId == prev) {
                            imeTargetWinId = 0;
                            syncImeActiveWindow();
                        }
                        act.onFocusedWinChanged(prev, winId);
                    }
                }
                break;
            case DesktopWmLogic.WIN_ACT_DISMISS_POPUPS:
                if (winId > 0) WaylandServer.dismissPopups(winId);
                break;
            case DesktopWmLogic.WIN_ACT_SET_IME_TARGET:
                setImeTargetWindow(winId);
                break;
            case DesktopWmLogic.WIN_ACT_SHOW_IME:
                if (winId > 0) {
                    setImeTargetWindow(winId);
                    act.ime.setManualImeVisible(true);
                }
                break;
            case DesktopWmLogic.WIN_ACT_HIDE_IME:
                act.ime.setManualImeVisible(false);
                break;
            default:
                break;
        }
    }

    @Override
    public void onWmHostAction(int action, int arg) {
        if (!isWmConnected()) return;
        switch (action) {
            case DesktopWmLogic.HOST_ACT_OPEN_LAUNCHER:
                act.toggleStartMenu();
                break;
            case DesktopWmLogic.HOST_ACT_EXIT_DESKTOP:
                act.exitDesktop(false, "wm_exit");
                break;
            case DesktopWmLogic.HOST_ACT_HAPTIC_TAP:
                act.onHapticFeedback(false);
                break;
            case DesktopWmLogic.HOST_ACT_HAPTIC_LONG_PRESS:
                act.onHapticFeedback(true);
                break;
            default:
                break;
        }
    }

    /* ======================== DesktopWmSupervisor.Listener ======================== */

    @Override
    public void onStatusChanged(DesktopWmSupervisor.State state, String detail) {
        if (!isCurrentHost()) return;
        lastSupState = state;
        lastSupDetail = detail != null ? detail : "";
        if (!sink.connected()) {
            act.onWmOverlayState(false, "", lastSupState, lastSupDetail);
        }
    }

    @Override
    public void onWindowDecoration(int winId, boolean bound, int clientReqMode, int activeMode) {
        if (destroyed || winId <= 0) return;
        WinDecoState ds = decoCache.get(winId);
        if (ds == null) { ds = new WinDecoState(); decoCache.put(winId, ds); }
        ds.bound = bound;
        ds.activeMode = activeMode;
        onDesktopWindowMetaChanged(winId);
    }

    @Override
    public void onWindowToplevelRequest(int winId, int reqKind, int arg0, int arg1) {
        if (winId <= 0 || !isWmConnected()) return;
        WaylandServer.WindowSnapshot s = WaylandWindowRegistry.getWindowSnapshot(winId);
        if (s != null && belongsToThisInstance(s.instanceId)) {
            WaylandServer.wmIpcSendWinReq(winId, reqKind, arg0, arg1);
            kickVsync();
        }
    }

    @Override
    public void onDesktopVsyncRequest() {
        if (destroyed) return;
        clientVsyncRequested = true;
        if (paused || sink.token() <= 0L) return;
        scheduleFrame();
    }

    /* ======================== WaylandWindowRegistry.DesktopHostBridge ======================== */

    @Override public boolean isDesktopHostAlive() { return !destroyed && bridgeRegistered && act.isHostAlive(); }
    @Override public boolean isDesktopResumed() { return !destroyed && bridgeRegistered && act.isResumedForHost(); }
    @Override public Activity getDesktopHostActivity() { return act; }
    @Override public String getDesktopInstanceId() { return instanceId; }
    @Override public boolean acceptsWindowForInstance(String winInstId) { return belongsToThisInstance(winInstId); }

    @Override
    public void onDesktopWindowOpened(int winId) {
        if (winId <= 0 || !isWmConnected()) return;
        WaylandServer.WindowSnapshot s = WaylandWindowRegistry.getWindowSnapshot(winId);
        if (s != null && belongsToThisInstance(s.instanceId)) {
            sendWindowMeta(false, s);
            kickVsync();
        }
    }

    @Override
    public void onDesktopWindowMetaChanged(int winId) {
        if (winId <= 0 || !isWmConnected()) return;
        WaylandServer.WindowSnapshot s = WaylandWindowRegistry.getWindowSnapshot(winId);
        if (s != null && belongsToThisInstance(s.instanceId)) {
            sendWindowMeta(true, s);
            kickVsync();
        }
    }

    @Override
    public void onDesktopWindowClientSizeChanged(int winId, int clientW, int clientH) {
        onDesktopWindowMetaChanged(winId);
    }

    @Override
    public void onDesktopWindowClosed(int winId) {
        if (destroyed || winId <= 0) return;
        boolean wasHosted = hostedWinIds.get(winId);
        hostedWinIds.delete(winId);
        decoCache.remove(winId);
        for (int i = popupToWin.size() - 1; i >= 0; i--) {
            if (popupToWin.valueAt(i) == winId) popupToWin.removeAt(i);
        }
        boolean wasImeTarget = getEffectiveImeWinId() == winId;
        if (focusedWinId == winId) {
            focusedWinId = 0;
            act.onFocusedWinChanged(winId, 0);
        }
        if (wasImeTarget) {
            imeTargetWinId = 0;
            syncImeActiveWindow();
        }
        if (isWmConnected() && wasHosted) {
            WaylandServer.wmIpcSendWinClose(winId);
            kickVsync();
        }
    }

    @Override
    public void onDesktopWindowActivateRequested(int winId) {
        onDesktopWindowMetaChanged(winId);
    }

    @Override
    public void onDesktopPopupOpened(int winId, int popupId, int x, int y, int w, int h) {
        if (!destroyed && winId > 0 && popupId > 0) popupToWin.put(popupId, winId);
    }

    @Override
    public void onDesktopPopupClosed(int winId, int popupId) {
        if (!destroyed && popupId > 0) popupToWin.delete(popupId);
    }

    @Override
    public void onDesktopEditorChanged(int winId, ImeEditor editor) {
        if (!destroyed && winId > 0 && winId == getEffectiveImeWinId() && act.isHostAlive()) {
            act.ime.onEditorChanged(editor);
        }
    }

    @Override
    public void onDesktopPointerLockChanged(int winId, boolean locked) {
        if (!destroyed && winId > 0 && winId == focusedWinId && act.isHostAlive()) {
            act.input.onPointerLockChanged(locked);
        }
    }

    @Override public void onDesktopWindowSettingsChanged(int winId) {
        if (destroyed || winId != getEffectiveImeWinId()) return;
        syncImeViewport();
        act.ime.syncHardwareKeyboardPolicy();
    }

    @Override public void onDesktopDisplaySettingsChanged() {
        if (destroyed) return;
        syncImeViewport();
        act.onDisplaySettingsChanged();
    }
    @Override public void onDesktopServerStopped() { if (!destroyed) act.exitDesktop(false, "wayland_stopped"); }
}
