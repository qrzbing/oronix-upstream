package today.honkai.oronix.display;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.Looper;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.Surface;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.input.ImeEditor;
import today.honkai.oronix.input.ImePolicyLogic;
import today.honkai.oronix.input.InputPrefs;
import today.honkai.oronix.platform.AppProcessRunner;
import today.honkai.oronix.platform.ProcInstanceMapper;
import today.honkai.oronix.platform.SessionManager;

/**
 * Owns Wayland window and popup registries, pending launch metadata, PID/instance resolution,
 * surface ownership/generation tracking, and window listeners. Delegates icon resolution to
 * WindowIconResolver and per-window display override inheritance to WindowDisplayOverrides.
 */
public final class WaylandWindowRegistry {
    static final SparseArray<WindowEntry> WINDOWS = new SparseArray<>();
    static final SparseArray<Integer> POPUP_WIN = new SparseArray<>();
    static final WindowTaskMatcher.PendingQueue<PendingLaunch> PENDING_LAUNCHES =
        new WindowTaskMatcher.PendingQueue<>(WaylandServer::currentGeneration, PendingLaunch::isCurrentSession);
    static final CopyOnWriteArrayList<WaylandServer.WindowListener> WIN_LISTENERS = new CopyOnWriteArrayList<>();

    private static final ExecutorService INST_RESOLVE_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "WlInstResolve");
        t.setDaemon(true);
        return t;
    });

    public interface DesktopHostBridge extends DesktopHostSlot.Host {
        void onWmClientState(boolean connected, String name);
        void onWmFocusedWinChanged(int winId);
        void onWmWinAction(int winId, int action);
        void onWmHostAction(int action, int arg);
        void onWindowDecoration(int winId, boolean bound, int clientReqMode, int activeMode);
        void onWindowToplevelRequest(int winId, int reqKind, int arg0, int arg1);
        default void onWindowLimits(int winId, int minWLog, int minHLog, int maxWLog, int maxHLog) {}
        void onDesktopVsyncRequest();
        default boolean isDesktopResumed() { return false; }
        Activity getDesktopHostActivity();
        default String getDesktopInstanceId() { return ""; }
        default boolean acceptsWindowForInstance(String winInstId) { return true; }
        void onDesktopWindowOpened(int winId);
        void onDesktopWindowMetaChanged(int winId);
        void onDesktopWindowClientSizeChanged(int winId, int clientW, int clientH);
        void onDesktopWindowClosed(int winId);
        void onDesktopWindowActivateRequested(int winId);
        void onDesktopPopupOpened(int winId, int popupId, int x, int y, int w, int h);
        void onDesktopPopupClosed(int winId, int popupId);
        void onDesktopEditorChanged(int winId, ImeEditor editor);
        void onDesktopPointerLockChanged(int winId, boolean locked);
        void onDesktopWindowSettingsChanged(int winId);
        void onDesktopDisplaySettingsChanged();
        void onDesktopServerStopped();
    }

    private static final WindowIconResolver ICON_RESOLVER = new WindowIconResolver(new WindowIconResolver.Host() {
        @Override public WindowEntry getWindow(int winId) { return getWindowEntry(winId); }
        @Override public int windowCount() { return WINDOWS.size(); }
        @Override public WindowEntry windowAt(int index) {
            // Do not propagate a sibling's icon or app key to an unattributed window.
            WindowEntry e = WINDOWS.valueAt(index);
            return e.instanceId.isEmpty() ? null : e;
        }
        @Override public String resolveInstanceFast(WindowEntry entry) { return resolveWindowInstanceFast(entry); }
        @Override public void onWindowIconUpdated(WindowEntry entry, boolean notifyListeners) {
            if (entry != null && entry.icon != null) entry.iconGen++;
            syncLocalActivityIcon(entry);
            if (entry != null) {
                DesktopHostBridge dh = activeDesktopHost();
                if (dh != null && entry.externalHost == null) {
                    dh.onDesktopWindowMetaChanged(entry.winId);
                }
            }
            if (notifyListeners && entry != null) notifyWindowChanged(entry.winId);
        }
    });

    private static final class WinX11Meta {
        final boolean isX11;
        final String instId;
        final String title;
        final String appId;
        final int clientW;
        final int clientH;

        WinX11Meta(boolean isX11, String instId, String title, String appId, int clientW, int clientH) {
            this.isX11 = isX11;
            this.instId = instId != null ? instId : "";
            this.title = title != null ? title : "";
            this.appId = appId != null ? appId : "";
            this.clientW = Math.max(0, clientW);
            this.clientH = Math.max(0, clientH);
        }
    }

    private static volatile int openWindowCount = 0;
    private static final DesktopHostSlot<DesktopHostBridge> DESKTOP =
        new DesktopHostSlot<>(WaylandServer.WINDOW_EVENTS);
    private static final ConcurrentHashMap<Integer, WinX11Meta> WIN_X11_CACHE = new ConcurrentHashMap<>();
    private static long nextSurfaceGen = 0L;

    static final class PendingLaunch extends WindowTaskMatcher.PendingCandidate {
        final String appKey, title;
        final Bitmap icon;

        // A successful launcher can finish before its first window. Keep the identity
        // for splash handoff without keeping a stopped session's infrastructure alive.
        private final WeakReference<SessionManager.InstanceSession> session;

        PendingLaunch(long generation, SessionManager.InstanceSession session,
                      String appKey, String wmClass, String execBase, String title, Bitmap icon) {
            super(generation, session.id, wmClass, execBase, SystemClock.elapsedRealtime());
            this.session = new WeakReference<>(session);
            this.appKey = appKey != null ? appKey : "";
            this.title = title != null ? title : "";
            this.icon = icon;
        }

        boolean isCurrentSession() {
            SessionManager.InstanceSession owner = session.get();
            return owner != null && owner == SessionManager.getRunningSession(instanceId);
        }
    }

    static final class WindowEntry {
        final int winId;
        final long generation = WaylandServer.currentGeneration();
        String instanceId = "", appKey = "";
        final long openTimeMs = SystemClock.uptimeMillis();
        final WindowDisplayOverrides display = new WindowDisplayOverrides();
        Bitmap icon;
        boolean iconReal;
        int iconGen;
        String resolvedAppKey = "", iconLookupKey = "";
        String resolvedInstanceId = ""; // Process lookup result before attribution.
        PendingLaunch launchMeta;
        String appId, title;
        int clientW, clientH, parentWinId;
        int modalMode = WaylandServer.MODAL_LEGACY_UNKNOWN;
        boolean legacyLiftDismissed, vsyncPending, pendingBal, userInteracted, closeRequested;
        boolean isX11, instLookupStarted;
        long lastLegacyLiftMs, lastActiveSeq, surfaceGen;
        ImeEditor editor;
        final int clientPid;
        private final int[] processGroup;
        volatile boolean pointerLocked;
        WaylandActivity activity;
        WaylandWindowHost externalHost, surfaceOwner;
        Runnable launchWatchdog;
        Runnable balNotifTask;

        /** Constructed by the service thread, before OPEN enters the main queue. */
        WindowEntry(int winId, String title, String appId, int pid) {
            this.winId = winId;
            clientPid = pid;
            resolvedInstanceId = ProcInstanceMapper.xwaylandInstanceForPid(pid);
            isX11 = !resolvedInstanceId.isEmpty();
            processGroup = !isX11 && pid > 0 ? ProcInstanceMapper.readProcPgidSid(pid) : null;
            this.appId = appId != null ? appId : "";
            this.title = title != null && !title.isEmpty() ? title
                : (!this.appId.isEmpty() ? this.appId : "Linux #" + winId);
        }

        boolean current() { return generation != 0 && generation == WaylandServer.currentGeneration(); }

        int clientPgid() { return processGroup != null ? processGroup[0] : 0; }
        int clientSid() { return processGroup != null ? processGroup[1] : 0; }
    }

    public static void addWindowListener(WaylandServer.WindowListener l) { if (l != null) WIN_LISTENERS.addIfAbsent(l); }
    public static void removeWindowListener(WaylandServer.WindowListener l) { if (l != null) WIN_LISTENERS.remove(l); }
    public static void notifyWindowChanged(int winId) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            WaylandServer.WINDOW_EVENTS.execute(() -> notifyWindowChanged(winId));
            return;
        }
        for (WaylandServer.WindowListener l : WIN_LISTENERS) {
            try { l.onWindowChanged(winId); } catch (Throwable ignored) {}
        }
    }
    static void notifyWindowOpened(int winId, String label, String appId, String logInst) { for (WaylandServer.WindowListener l : WIN_LISTENERS) { try { l.onWindowOpened(winId, label, appId, logInst); } catch (Throwable ignored) {} } }
    static void notifyWindowClosed(int winId) { for (WaylandServer.WindowListener l : WIN_LISTENERS) { try { l.onWindowClosed(winId); } catch (Throwable ignored) {} } }
    static void notifyWindowActivated(int winId, String appKey, String appId, String instanceId) { for (WaylandServer.WindowListener l : WIN_LISTENERS) { try { l.onWindowActivated(winId, appKey, appId, instanceId); } catch (Throwable ignored) {} } }

    public static int windowCount() { return openWindowCount; }
    static void syncWindowCount() { openWindowCount = WINDOWS.size(); }
    static WindowEntry getWindowEntry(int winId) { return winId > 0 ? WINDOWS.get(winId) : null; }
    static boolean hasWindow(int winId) { return winId > 0 && WINDOWS.get(winId) != null; }
    public static boolean isWindowOpen(int winId) {
        if (winId <= 0) return false;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            return WIN_X11_CACHE.containsKey(winId);
        }
        return WINDOWS.get(winId) != null;
    }
    public static Bitmap getWindowIcon(int winId) { WindowEntry e = WINDOWS.get(winId); return e != null ? e.icon : null; }
    public static int getWindowIconGen(int winId) { WindowEntry e = WINDOWS.get(winId); return e != null ? e.iconGen : 0; }
    public static ImeEditor getWindowEditor(int winId) {
        WindowEntry e = getWindowEntry(winId);
        return e != null ? e.editor : null;
    }

    public static void registerDesktopHost(DesktopHostBridge host) {
        DESKTOP.register(host);
    }

    public static void unregisterDesktopHost(DesktopHostBridge host) {
        DESKTOP.unregister(host);
    }

    public static void postDesktop(long token, Consumer<DesktopHostBridge> event) {
        DESKTOP.post(token, event);
    }

    public static DesktopHostBridge activeDesktopHost() { return DESKTOP.active(); }

    public static boolean isDesktopHostActive() {
        return activeDesktopHost() != null;
    }

    public static boolean isDesktopHosted(int winId) {
        DesktopHostBridge dh = activeDesktopHost();
        if (dh == null) return false;
        WindowEntry e = getWindowEntry(winId);
        return e != null && e.externalHost == null
            && dh.acceptsWindowForInstance(resolveWindowInstanceFast(e));
    }
    public static String windowTitle(int winId) {
        if (winId <= 0) return "";
        if (Looper.myLooper() != Looper.getMainLooper()) {
            WinX11Meta meta = WIN_X11_CACHE.get(winId);
            return meta != null ? meta.title : "";
        }
        WindowEntry e = getWindowEntry(winId);
        return e != null && e.title != null ? e.title : "";
    }
    public static String windowAppId(int winId) {
        if (winId <= 0) return "";
        if (Looper.myLooper() != Looper.getMainLooper()) {
            WinX11Meta meta = WIN_X11_CACHE.get(winId);
            return meta != null ? meta.appId : "";
        }
        WindowEntry e = getWindowEntry(winId);
        return e != null && e.appId != null ? e.appId : "";
    }
    public static int windowClientWidth(int winId) {
        if (winId <= 0) return 0;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            WinX11Meta meta = WIN_X11_CACHE.get(winId);
            return meta != null ? meta.clientW : 0;
        }
        WindowEntry e = getWindowEntry(winId);
        return e != null ? e.clientW : 0;
    }
    public static int windowClientHeight(int winId) {
        if (winId <= 0) return 0;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            WinX11Meta meta = WIN_X11_CACHE.get(winId);
            return meta != null ? meta.clientH : 0;
        }
        WindowEntry e = getWindowEntry(winId);
        return e != null ? e.clientH : 0;
    }
    public static boolean hasParentWindow(int winId) { WindowEntry e = getWindowEntry(winId); return e != null && e.parentWinId > 0 && WINDOWS.get(e.parentWinId) != null; }
    static String effectiveInstanceId(WindowEntry e) { return e == null ? "" : (!e.instanceId.isEmpty() ? e.instanceId : e.resolvedInstanceId); }
    static String effectiveAppKey(WindowEntry e) { return e == null ? "" : (!e.appKey.isEmpty() ? e.appKey : (e.resolvedAppKey != null ? e.resolvedAppKey : "")); }
    public static String effectiveWindowSize(WindowEntry e) { return e != null ? e.display.effectiveWindowSize() : ""; }
    public static String effectiveWindowSize(int winId) { return effectiveWindowSize(getWindowEntry(winId)); }
    static void resolveWindowIcon(WindowEntry e) { ICON_RESOLVER.resolve(e); }
    public static void applyOrientation(Activity act, String orient, boolean allowReset) { WindowDisplayOverrides.applyOrientation(act, orient, allowReset); }
    static void applyWindowDisplay(WindowEntry e) {
        if (e.activity != null) {
            WindowDisplayOverrides.applyWindowDisplay(e);
        } else if (e.externalHost == null) {
            DesktopHostBridge desktop = activeDesktopHost();
            if (desktop != null) desktop.onDesktopWindowSettingsChanged(e.winId);
        }
    }

    public static int imePanInset(Context ctx, int winId, int bottom) {
        if (winId <= 0 || bottom <= 0) return 0;
        WindowEntry e = getWindowEntry(winId);
        if (e == null) return 0;
        return ImePolicyLogic.imePanInset(bottom, InputPrefs.getImeMode(ctx), e.display.imeMode);
    }

    public static boolean isWindowPointerLocked(int winId) { WindowEntry e = getWindowEntry(winId); return e != null && e.pointerLocked; }
    public static boolean isWindowAutoImeDisabled(int winId) { WindowEntry e = getWindowEntry(winId); return e != null && e.display.disableAutoIme; }
    public static String windowBackMode(Context ctx, int winId) { return WindowDisplayOverrides.resolveWindowBackMode(ctx, getWindowEntry(winId)); }
    public static void markInteracted(int winId) {
        if (Looper.myLooper() != Looper.getMainLooper()) return;
        WindowEntry e = WINDOWS.get(winId);
        if (e != null) e.userInteracted = true;
    }

    public static boolean markCloseRequested(int winId) {
        if (Looper.myLooper() != Looper.getMainLooper()) return false;
        WindowEntry e = WINDOWS.get(winId);
        boolean notify = e != null && !e.closeRequested;
        if (e != null) e.closeRequested = true;
        return notify;
    }

    static WaylandWindowHost resolveHost(WindowEntry e) {
        if (e == null) return null;
        if (e.externalHost != null && e.externalHost.isHostAlive()) return e.externalHost;
        if (e.activity != null && e.activity.isHostAlive()) return e.activity;
        return null;
    }

    static List<ExternalDisplayLogic.WindowNode> snapshotWindowNodes() {
        List<ExternalDisplayLogic.WindowNode> out = new ArrayList<>(WINDOWS.size());
        for (int i = 0; i < WINDOWS.size(); i++) {
            WindowEntry e = WINDOWS.valueAt(i);
            if (e != null && e.winId > 0) {
                out.add(new ExternalDisplayLogic.WindowNode(
                    e.winId, e.parentWinId, e.modalMode, e.clientPid, e.isX11, e.lastActiveSeq));
            }
        }
        return out;
    }

    public static boolean isExternallyHosted(int winId) {
        WindowEntry e = getWindowEntry(winId);
        return e != null && e.externalHost != null;
    }

    static boolean bindExternalHost(int winId, WaylandWindowHost host) {
        WindowEntry e = getWindowEntry(winId);
        if (e == null || host == null) return false;
        e.externalHost = host;
        WaylandTaskController.cancelLaunchWatchdog(e);
        e.pendingBal = false;
        WaylandTaskController.cancelBalNotif(winId);
        notifyWindowChanged(winId);
        return true;
    }

    static void unbindExternalHost(int winId, WaylandWindowHost host) {
        WindowEntry e = getWindowEntry(winId);
        if (e != null && e.externalHost != null && (host == null || e.externalHost == host)) {
            e.externalHost = null;
            notifyWindowChanged(winId);
        }
    }

    static void unbindAllExternalHosts(WaylandWindowHost host) {
        for (int i = 0; i < WINDOWS.size(); i++) {
            WindowEntry e = WINDOWS.valueAt(i);
            if (e != null && e.externalHost != null && (host == null || e.externalHost == host)) {
                e.externalHost = null;
                notifyWindowChanged(e.winId);
            }
        }
    }

    static void detachAllLocalActivitiesForProjection() {
        detachLocalActivitiesForHost(null);
    }

    private static void detachLocalActivitiesForHost(String instanceIdFilter) {
        List<WaylandActivity> toDetach = new ArrayList<>();
        for (int i = 0; i < WINDOWS.size(); i++) {
            WindowEntry e = WINDOWS.valueAt(i);
            if (e == null) continue;
            if (instanceIdFilter != null && !instanceIdFilter.isEmpty()) {
                String widInst = resolveWindowInstanceFast(e);
                if (!widInst.isEmpty() && !instanceIdFilter.equals(widInst)) continue;
            }
            WaylandTaskController.cancelLaunchWatchdog(e);
            if (e.pendingBal) { e.pendingBal = false; notifyWindowChanged(e.winId); }
            WaylandTaskController.cancelBalNotif(e.winId);
            WaylandActivity act = e.activity;
            if (act != null) {
                if (e.surfaceOwner == act) {
                    Surface localSurf = (act.sv != null && act.sv.getHolder() != null)
                        ? act.sv.getHolder().getSurface() : null;
                    WaylandServer.setSoftCursor(e.winId, false);
                    WaylandServer.setVirtualModifiers(e.winId, 0);
                    WaylandServer.setFocus(e.winId, false);
                    detachSurface(e.winId, act, e.surfaceGen, localSurf);
                }
                toDetach.add(act);
            }
        }
        for (WaylandActivity act : toDetach) act.detachForExternalProjection();
    }

    public static void detachAllLocalActivitiesForDesktop() {
        detachAllLocalActivitiesForDesktop(null);
    }

    public static void detachAllLocalActivitiesForDesktop(String instanceIdFilter) {
        WaylandTaskController.finishHandoffForProjection();
        detachLocalActivitiesForHost(instanceIdFilter);
    }

    static void clearPopupsForWindow(int winId) {
        if (winId <= 0) return;
        for (int i = POPUP_WIN.size() - 1; i >= 0; i--) {
            Integer wid = POPUP_WIN.valueAt(i);
            if (wid != null && wid == winId) POPUP_WIN.removeAt(i);
        }
    }

    private static void syncLocalActivityIcon(WindowEntry e) {
        WaylandActivity act = e != null ? e.activity : null;
        if (act != null && !act.isFinishing() && !act.isDestroyed()) act.updateTitle(e.title);
    }

    /** Resolve ownership once, before using any launch metadata. Only the worker scans /proc. */
    static String resolveWindowInstanceFast(WindowEntry e) {
        if (e == null) return "";
        if (!e.instanceId.isEmpty()) return e.instanceId;
        String xwl = e.isX11 ? e.resolvedInstanceId : ProcInstanceMapper.xwaylandInstanceForPid(e.clientPid);
        String sidXwl = xwl.isEmpty() ? ProcInstanceMapper.xwaylandInstanceForPid(e.clientSid()) : "";
        e.isX11 = !xwl.isEmpty() || !sidXwl.isEmpty();
        AppProcessRunner.RunningAppMatch app = e.isX11 ? null
            : AppProcessRunner.findRunningAppForProcess(e.clientPid, e.clientPgid(), e.clientSid());
        String owner = WindowTaskMatcher.resolveAuthoritativeInstance(xwl, sidXwl,
            app != null ? app.instanceId : e.resolvedInstanceId,
            instanceIdForWindow(e.parentWinId), SessionManager.soleRunningInstanceId());
        if (owner.isEmpty()) {
            if (e.clientPid > 0) resolveProcessAsync(e);
            return "";
        }
        e.instanceId = owner;
        applyLaunchMetadata(e, app);
        return owner;
    }

    private static void resolveProcessAsync(WindowEntry e) {
        if (e.instLookupStarted) return;
        e.instLookupStarted = true;
        INST_RESOLVE_EXEC.execute(() -> {
            String found = ProcInstanceMapper.instanceIdForPid(e.clientPid);
            if (found.isEmpty()) return;
            WaylandServer.MAIN.post(() -> {
                if (!e.current() || WINDOWS.get(e.winId) != e || !e.instanceId.isEmpty()) return;
                e.resolvedInstanceId = found;
                resolveWindowInstanceFast(e);
            });
        });
    }

    private static void applyLaunchMetadata(WindowEntry e, AppProcessRunner.RunningAppMatch app) {
        PendingLaunch pl = PENDING_LAUNCHES.take(e.generation, e.instanceId, e.appId, SystemClock.elapsedRealtime());
        e.launchMeta = pl;
        // Display overrides and task snapshots read the canonical keys, including after late resolution.
        if (pl != null) e.resolvedAppKey = pl.appKey;
        e.appKey = app != null && !app.appKey.isEmpty() ? app.appKey : e.resolvedAppKey;
        if (pl != null && pl.icon != null && !e.iconReal) {
            e.icon = pl.icon;
            e.iconGen++;
        }
        String name = app != null && !app.name.isEmpty() ? app.name : (pl != null ? pl.title : "");
        // The native open callback uses "Linux" for a missing title.
        if (!name.isEmpty() && ("Linux".equals(e.title) || e.title.equals("Linux #" + e.winId))) e.title = name;
        boolean live = WINDOWS.get(e.winId) == e;
        if (WindowDisplayOverrides.resolveFresh(e, WINDOWS) && live) applyWindowDisplay(e);
        resolveWindowIcon(e);
        if (live) publishWindowMetadata(e);
    }

    private static void publishWindowMetadata(WindowEntry e) {
        syncX11WindowCache(e);
        WaylandWindowHost host = resolveHost(e);
        if (host != null) {
            host.onHostTitleChanged(e.winId, e.title);
        } else {
            DesktopHostBridge dh = activeDesktopHost();
            if (dh != null && e.externalHost == null) dh.onDesktopWindowMetaChanged(e.winId);
        }
        notifyWindowChanged(e.winId);
    }

    private static String instanceIdForWindow(int winId) {
        int cur = winId;
        for (int depth = 0; depth < 8 && cur > 0; depth++) {
            WindowEntry e = WINDOWS.get(cur);
            if (e == null) break;
            String eff = effectiveInstanceId(e);
            if (!eff.isEmpty()) return eff;
            cur = e.parentWinId;
        }
        return "";
    }

    static void syncX11WindowCache(WindowEntry e) {
        if (e == null || e.winId <= 0) return;
        WIN_X11_CACHE.put(e.winId, new WinX11Meta(
            e.isX11, effectiveInstanceId(e), e.title, e.appId, e.clientW, e.clientH));
    }

    static void removeX11WindowCache(int winId) {
        if (winId > 0) WIN_X11_CACHE.remove(winId);
    }

    private static String probeX11InstanceByClientPid(int winId) {
        if (winId <= 0) return "";
        int pid = WaylandServer.clientPid(winId);
        if (pid <= 0) return "";
        String inst = ProcInstanceMapper.xwaylandInstanceForPid(pid);
        if (!inst.isEmpty()) return inst;
        int[] ps = ProcInstanceMapper.readProcPgidSid(pid);
        if (ps != null && ps.length >= 2 && ps[1] > 0) {
            inst = ProcInstanceMapper.xwaylandInstanceForPid(ps[1]);
            if (!inst.isEmpty()) return inst;
        }
        return "";
    }

    public static boolean isX11Window(int winId) {
        if (winId <= 0) return false;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            WinX11Meta meta = WIN_X11_CACHE.get(winId);
            if (meta != null) return meta.isX11;
            return !probeX11InstanceByClientPid(winId).isEmpty();
        }
        WindowEntry e = getWindowEntry(winId);
        if (e != null && e.isX11) {
            syncX11WindowCache(e);
            return true;
        }
        int pid = e != null ? e.clientPid : WaylandServer.clientPid(winId);
        String xwlInst = pid > 0 ? ProcInstanceMapper.xwaylandInstanceForPid(pid) : "";
        boolean x11 = !xwlInst.isEmpty();
        if (!x11 && e != null && e.clientSid() > 0) {
            xwlInst = ProcInstanceMapper.xwaylandInstanceForPid(e.clientSid());
            x11 = !xwlInst.isEmpty();
        }
        if (e != null && x11) {
            e.isX11 = true;
            e.resolvedInstanceId = xwlInst;
            resolveWindowInstanceFast(e);
            syncX11WindowCache(e);
        }
        return x11;
    }

    public static String resolveInstanceIdForWindow(int winId) {
        if (winId <= 0) return SessionManager.soleRunningInstanceId();
        if (Looper.myLooper() != Looper.getMainLooper()) {
            WinX11Meta meta = WIN_X11_CACHE.get(winId);
            if (meta != null && !meta.instId.isEmpty()) return meta.instId;
            String probed = probeX11InstanceByClientPid(winId);
            if (!probed.isEmpty()) return probed;
            return SessionManager.soleRunningInstanceId();
        }
        WindowEntry e = getWindowEntry(winId);
        if (e != null) return resolveWindowInstanceFast(e);
        String xwl = ProcInstanceMapper.xwaylandInstanceForPid(WaylandServer.clientPid(winId));
        return !xwl.isEmpty() ? xwl : SessionManager.soleRunningInstanceId();
    }

    /** Must be called on the main thread. Returns a single window snapshot or null if not open. */
    public static WaylandServer.WindowSnapshot getWindowSnapshot(int winId) {
        WindowEntry e = getWindowEntry(winId);
        if (e == null) return null;
        String instId = resolveWindowInstanceFast(e);
        boolean hasAct = e.activity != null && !e.activity.isFinishing() && !e.activity.isDestroyed();
        boolean projected = e.externalHost != null && e.externalHost.isHostAlive()
            && ExternalDisplayController.getInstance().getProjectedWinId() == e.winId;
        return new WaylandServer.WindowSnapshot(e.winId, e.title, e.appId, e.appKey, instId,
            e.parentWinId, e.modalMode, e.clientPid, e.clientPgid(), e.clientSid(), e.isX11,
            hasAct, projected, e.pendingBal, e.closeRequested, e.lastActiveSeq, e.icon,
            effectiveWindowSize(e), e.clientW, e.clientH);
    }

    /** Must be called on the main thread. Returns windows sorted by lastActiveSeq descending. */
    public static List<WaylandServer.WindowSnapshot> listWindows(String instIdFilter) {
        List<WaylandServer.WindowSnapshot> out = new ArrayList<>(WINDOWS.size());
        for (int i = 0; i < WINDOWS.size(); i++) {
            WindowEntry e = WINDOWS.valueAt(i);
            String instId = resolveWindowInstanceFast(e);
            if (instIdFilter != null && !instIdFilter.isEmpty() && !instIdFilter.equals(instId)) continue;
            boolean hasAct = e.activity != null && !e.activity.isFinishing() && !e.activity.isDestroyed();
            boolean projected = e.externalHost != null && e.externalHost.isHostAlive()
                && ExternalDisplayController.getInstance().getProjectedWinId() == e.winId;
            out.add(new WaylandServer.WindowSnapshot(e.winId, e.title, e.appId, e.appKey, instId,
                e.parentWinId, e.modalMode, e.clientPid, e.clientPgid(), e.clientSid(), e.isX11,
                hasAct, projected, e.pendingBal, e.closeRequested, e.lastActiveSeq, e.icon,
                effectiveWindowSize(e), e.clientW, e.clientH));
        }
        out.sort((a, b) -> {
            int cmp = Long.compare(b.lastActiveSeq, a.lastActiveSeq);
            return cmp != 0 ? cmp : Integer.compare(b.winId, a.winId);
        });
        return out;
    }

    public static WindowTaskMatcher.PendingRegistration registerPendingLaunch(
            long generation, SessionManager.InstanceSession session, String appKey,
            String wmClass, String execBase, String title, Bitmap icon) {
        return PENDING_LAUNCHES.add(new PendingLaunch(
            generation, session, appKey, wmClass, execBase, title, icon));
    }

    public static void onServerStarted() {
        ExternalDisplayController.getInstance().onWaylandServerStarted();
    }

    public static void clearAllOnStop(long generation) {
        PENDING_LAUNCHES.clear(generation);
        DesktopHostBridge dh = activeDesktopHost();
        WIN_X11_CACHE.clear();
        ExternalDisplayController.getInstance().onWaylandServerStopped();
        ICON_RESOLVER.clearCache();
        POPUP_WIN.clear();
        for (int i = 0; i < WINDOWS.size(); i++) {
            WindowEntry e = WINDOWS.valueAt(i);
            WaylandTaskController.cancelLaunchWatchdog(e);
            WaylandTaskController.cancelBalNotif(e.winId);
            e.externalHost = null;
            e.surfaceOwner = null;
            e.surfaceGen = 0L;
            if (e.activity != null) e.activity.closeFromServer();
        }
        WINDOWS.clear();
        syncWindowCount();
        if (dh != null) {
            try { dh.onDesktopServerStopped(); } catch (Throwable ignored) {}
        }
    }

    public static String registerActivity(int winId, WaylandActivity act) {
        if (ExternalDisplayController.isProjecting() || isDesktopHosted(winId)) return null;
        WindowEntry e = WINDOWS.get(winId);
        if (!WaylandServer.visibleOnMain()) return null;
        if (e == null) return WaylandTaskController.tryRegisterHandoffActivity(winId, act);
        if (e.externalHost != null) return null;
        WaylandTaskController.cancelLaunchWatchdog(e);
        e.activity = act;
        e.pendingBal = false;
        applyOrientation(act, e.display.orientation, false);
        WaylandTaskController.cancelBalNotif(winId);
        if (e.vsyncPending) { e.vsyncPending = false; act.scheduleVsync(); }
        if (e.pointerLocked) act.onPointerLockChanged(true);
        notifyWindowChanged(winId);
        return e.title;
    }

    public static void unregisterActivity(int winId, WaylandActivity act) {
        WindowEntry e = WINDOWS.get(winId);
        if (e != null && e.activity == act) { e.activity = null; notifyWindowChanged(winId); }
    }

    public static void setLiveWindowSize(int winId, String spec) {
        WindowEntry e = getWindowEntry(winId);
        if (e == null) return;
        e.display.setLiveWindowSize(spec);
        applyWindowDisplay(e);
        notifyWindowChanged(winId);
    }

    static void attachSurface(int winId, Surface surface, int dispW, int dispH,
                              int virtW, int virtH, boolean unmaximized, int scale120) {
        WindowEntry e = WINDOWS.get(winId);
        if (e == null || e.externalHost != null || isDesktopHosted(winId)) return;
        e.surfaceOwner = e.activity;
        e.surfaceGen = ++nextSurfaceGen;
        WaylandServer.attachSurfaceNative(winId, surface, dispW, dispH, virtW, virtH,
            scale120,
            unmaximized ? WaylandServer.WIN_FLAG_UNMAXIMIZED : 0);
    }

    static long attachExternalSurface(int winId, WaylandWindowHost host, Surface surface,
                                      int dispW, int dispH, int virtW, int virtH, int scale120) {
        WindowEntry e = getWindowEntry(winId);
        if (e == null || host == null || surface == null || !surface.isValid() || dispW <= 0 || dispH <= 0) return 0L;
        if (e.externalHost != host) e.externalHost = host;
        long gen = ++nextSurfaceGen;
        e.surfaceOwner = host;
        e.surfaceGen = gen;
        WaylandServer.attachSurfaceNative(winId, surface, dispW, dispH, virtW, virtH,
            scale120 >= 120 ? scale120 : 120, WaylandServer.WIN_FLAG_EXTERNAL_VSYNC);
        return gen;
    }

    static boolean detachSurface(int winId, WaylandWindowHost caller, long expectedGen, Surface expectedSurface) {
        if (winId <= 0) return false;
        WindowEntry e = WINDOWS.get(winId);
        if (e == null) return expectedSurface != null && WaylandServer.detachSurfaceIfMatch(winId, expectedSurface);
        if (caller != null && e.surfaceOwner != null && e.surfaceOwner != caller) return false;
        if (expectedGen > 0L && e.surfaceGen != 0L && e.surfaceGen != expectedGen) return false;
        boolean detached = expectedSurface != null
            ? WaylandServer.detachSurfaceIfMatch(winId, expectedSurface)
            : detachSurfaceDirect(winId);
        if (caller == null || e.surfaceOwner == caller) {
            boolean matchesGen = expectedGen > 0L && e.surfaceGen == expectedGen;
            if ((detached || matchesGen) && (expectedGen <= 0L || e.surfaceGen == expectedGen)) {
                e.surfaceOwner = null;
                e.surfaceGen = 0L;
            }
        }
        return detached;
    }

    private static boolean detachSurfaceDirect(int winId) {
        WaylandServer.detachSurface(winId);
        return true;
    }

    public static void refreshAppOverrides(Instance inst) {
        if (inst == null) return;
        WaylandServer.MAIN.post(() -> WindowDisplayOverrides.refreshInstanceOverrides(
            inst, WINDOWS, WaylandWindowRegistry::applyWindowDisplay, WaylandWindowRegistry::notifyWindowChanged));
    }

    public static void refreshDisplaySettings() {
        WaylandServer.MAIN.post(() -> {
            for (int i = 0; i < WINDOWS.size(); i++) {
                WaylandActivity act = WINDOWS.valueAt(i).activity;
                if (act != null && !act.isFinishing() && !act.isDestroyed()) act.applyDisplaySettings();
            }
            ExternalDisplayController.getInstance().onDisplaySettingsChanged();
            DesktopHostBridge dh = activeDesktopHost();
            if (dh != null) dh.onDesktopDisplaySettingsChanged();
        });
    }

    public static void onWindowTitle(int winId, String title) {
        WaylandServer.WINDOW_EVENTS.execute(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            e.title = (title != null && !title.isEmpty()) ? title : ("Linux #" + winId);
            publishWindowMetadata(e);
        });
    }

    public static void onWindowAppId(int winId, String appId) {
        WaylandServer.WINDOW_EVENTS.execute(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            e.appId = appId != null ? appId : "";
            syncX11WindowCache(e);
            if (!e.instanceId.isEmpty()) {
                WindowDisplayOverrides.resolveOnAppIdChanged(e, WINDOWS, WaylandWindowRegistry::applyWindowDisplay);
                if (!e.iconReal) resolveWindowIcon(e);
            }
            DesktopHostBridge dh = activeDesktopHost();
            if (dh != null && e.externalHost == null) {
                dh.onDesktopWindowMetaChanged(winId);
            }
            notifyWindowChanged(winId);
        });
    }

    public static void onWindowClientSize(int winId, int w, int h) {
        WaylandServer.WINDOW_EVENTS.execute(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            int cw = Math.max(0, w), ch = Math.max(0, h);
            if (e.clientW == cw && e.clientH == ch) return;
            e.clientW = cw;
            e.clientH = ch;
            syncX11WindowCache(e);
            WaylandWindowHost host = resolveHost(e);
            if (host != null) {
                host.onHostClientSizeChanged(winId, cw, ch);
            } else {
                DesktopHostBridge dh = activeDesktopHost();
                if (dh != null && e.externalHost == null) {
                    dh.onDesktopWindowClientSizeChanged(winId, cw, ch);
                }
            }
            notifyWindowChanged(winId);
        });
    }

    public static void onRequestVsync(int winId) {
        WaylandServer.WINDOW_EVENTS.execute(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            WaylandWindowHost host = resolveHost(e);
            if (host != null) { e.vsyncPending = false; host.onHostRequestVsync(winId); }
            else e.vsyncPending = true;
        });
    }

    public static void onPopupOpen(int popupId, int winId, int x, int y, int w, int h) {
        WaylandServer.WINDOW_EVENTS.execute(() -> {
            WindowEntry e = WINDOWS.get(winId);
            WaylandWindowHost host = resolveHost(e);
            if (host != null) {
                POPUP_WIN.put(popupId, winId);
                host.onHostPopupOpen(winId, popupId, x, y, w, h);
                return;
            }
            DesktopHostBridge dh = activeDesktopHost();
            if (dh != null && e != null && e.externalHost == null) {
                POPUP_WIN.put(popupId, winId);
                dh.onDesktopPopupOpened(winId, popupId, x, y, w, h);
            }
        });
    }

    public static void onPopupClose(int popupId) {
        WaylandServer.WINDOW_EVENTS.execute(() -> {
            Integer wid = POPUP_WIN.get(popupId);
            POPUP_WIN.remove(popupId);
            if (wid == null) return;
            WindowEntry e = WINDOWS.get(wid);
            WaylandWindowHost host = resolveHost(e);
            if (host != null) {
                host.onHostPopupClose(wid, popupId);
                return;
            }
            DesktopHostBridge dh = activeDesktopHost();
            if (dh != null) dh.onDesktopPopupClosed(wid, popupId);
        });
    }

    public static void onEditorChanged(int winId, ImeEditor editor) {
        WaylandServer.WINDOW_EVENTS.execute(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            e.editor = editor;
            WaylandWindowHost host = resolveHost(e);
            if (host != null) {
                host.onHostEditorChanged(winId, editor);
            } else if (e.externalHost == null) {
                DesktopHostBridge dh = activeDesktopHost();
                if (dh != null) dh.onDesktopEditorChanged(winId, editor);
            }
        });
    }

    public static void onPointerLock(int winId, boolean locked) {
        WaylandServer.WINDOW_EVENTS.execute(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            e.pointerLocked = locked;
            WaylandWindowHost host = resolveHost(e);
            if (host != null) {
                host.onHostPointerLockChanged(winId, locked);
            } else {
                DesktopHostBridge dh = activeDesktopHost();
                if (dh != null && e.externalHost == null) {
                    dh.onDesktopPointerLockChanged(winId, locked);
                }
            }
        });
    }

    public static void onWindowModal(int winId, int modalMode) {
        WaylandServer.WINDOW_EVENTS.execute(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            int mode = modalMode == WaylandServer.MODAL_EXPLICIT_TRUE ? WaylandServer.MODAL_EXPLICIT_TRUE
                : (modalMode == WaylandServer.MODAL_EXPLICIT_FALSE ? WaylandServer.MODAL_EXPLICIT_FALSE
                    : WaylandServer.MODAL_LEGACY_UNKNOWN);
            if (e.modalMode == mode) return;
            e.modalMode = mode;
            if (mode != WaylandServer.MODAL_LEGACY_UNKNOWN) {
                e.legacyLiftDismissed = false;
                e.lastLegacyLiftMs = 0L;
            }
            WaylandTaskController.onModalChanged(winId, mode);
            DesktopHostBridge dh = activeDesktopHost();
            if (dh != null && e.externalHost == null) {
                dh.onDesktopWindowMetaChanged(winId);
            }
            notifyWindowChanged(winId);
        });
    }
}
