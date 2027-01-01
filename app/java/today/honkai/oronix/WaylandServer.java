package today.honkai.oronix;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.display.WaylandActivity;
import today.honkai.oronix.display.WaylandTaskController;
import today.honkai.oronix.display.WaylandWindowRegistry;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.gpu.TurnipLogic;
import today.honkai.oronix.gpu.TurnipStore;
import today.honkai.oronix.input.GraphicsTabletLogic;
import today.honkai.oronix.input.ImeEditor;
import today.honkai.oronix.input.InputPrefs;
import today.honkai.oronix.platform.SessionManager;
import today.honkai.oronix.x11.DndLogic;
import today.honkai.oronix.x11.WaylandClipboardBridge;

/**
 * Rootless Wayland bridge coordinating libwlbridge.so with one WaylandActivity per xdg_toplevel.
 * Shared across concurrently running Linux instances via per-instance leases.
 */
public final class WaylandServer {
    public static final String TAG = "OronixWL";
    public static final Handler MAIN = new Handler(Looper.getMainLooper());
    public static final int MODAL_LEGACY_UNKNOWN = 0;
    public static final int MODAL_EXPLICIT_FALSE = 1;
    public static final int MODAL_EXPLICIT_TRUE = 2;
    public static final int WIN_FLAG_UNMAXIMIZED = 1;
    public static final int WIN_FLAG_EXTERNAL_VSYNC = 2;
    public static final int PTR_GESTURE_SWIPE = 1;
    public static final int PTR_GESTURE_PINCH = 2;
    static final int PTR_GESTURE_HOLD = 3;
    public static final int WLGPU_TARGET_CUSTOM_ICD = 1;
    public static final int WLGPU_TARGET_SYSVK = 2;
    public static final int GPU_FLAG_NEEDS_GUEST_SYNC = 1 << 9;
    public static final int GPU_FLAG_DMAHEAP_IMPORT = 1 << 10;
    public static final int SINK_MODE_DESKTOP = 1;

    public interface WindowListener {
        void onWindowOpened(int winId, String title, String appId, String instanceId);
        void onWindowClosed(int winId);
        default void onWindowActivated(int winId, String appKey, String appId, String instanceId) {}
        default void onWindowChanged(int winId) {}
    }

    public static final class WindowSnapshot {
        public final int winId;
        public final String title;
        public final String appId;
        public final String appKey;
        public final String instanceId;
        public final int parentWinId;
        public final int modalMode;
        public final int clientPid;
        public final int clientPgid;
        public final int clientSid;
        public final boolean isX11;
        public final boolean hasActivity;
        public final boolean projected;
        final boolean pendingBal;
        public final boolean closeRequested;
        public final long lastActiveSeq;
        public final Bitmap icon;
        public final String windowSize;
        public final int clientW;
        public final int clientH;

        public WindowSnapshot(int winId, String title, String appId, String appKey, String instanceId,
                       int parentWinId, int modalMode, int clientPid, int clientPgid, int clientSid,
                       boolean isX11, boolean hasActivity, boolean projected, boolean pendingBal,
                       boolean closeRequested, long lastActiveSeq, Bitmap icon, String windowSize,
                       int clientW, int clientH) {
            this.winId = winId;
            this.title = title != null ? title : "";
            this.appId = appId != null ? appId : "";
            this.appKey = appKey != null ? appKey : "";
            this.instanceId = instanceId != null ? instanceId : "";
            this.parentWinId = parentWinId;
            this.modalMode = modalMode;
            this.clientPid = clientPid;
            this.clientPgid = clientPgid;
            this.clientSid = clientSid;
            this.isX11 = isX11;
            this.hasActivity = hasActivity;
            this.projected = projected;
            this.pendingBal = pendingBal;
            this.closeRequested = closeRequested;
            this.lastActiveSeq = lastActiveSeq;
            this.icon = icon;
            this.windowSize = windowSize != null ? windowSize : "";
            this.clientW = clientW;
            this.clientH = clientH;
        }
    }

    private static volatile Context appCtx;
    private static volatile int dispScale120 = 120;
    private static volatile float targetRefreshHz = 60f;
    private static volatile int lastGpuFlags = -1;
    private static final WaylandLifecycle RUNS = new WaylandLifecycle(task -> {
        if (!MAIN.post(task)) throw new IllegalStateException("Wayland main queue closed");
    }, SessionManager::acceptsWayland);
    public static final Executor WINDOW_EVENTS = RUNS::post;
    private static volatile String lastSocketPath;

    private static volatile boolean nativeLoaded = false;

    private static final class Native {
        static {
            System.loadLibrary("wlbridge");
            nativeLoaded = true;
        }
        static void ensureLoaded() {}
    }

    public static Context appContext() { return appCtx; }
    public static int dispScale120() { return dispScale120; }

    public static void addWindowListener(WindowListener l) {
        WaylandWindowRegistry.addWindowListener(l);
    }

    public static void removeWindowListener(WindowListener l) {
        WaylandWindowRegistry.removeWindowListener(l);
    }

    /** Must be called on the main thread. Returns windows sorted by lastActiveSeq descending. */
    public static List<WindowSnapshot> listWindows(String instIdFilter) {
        return WaylandWindowRegistry.listWindows(instIdFilter);
    }

    public static int scale120FromDensity(float density) {
        return Math.max(120, Math.round(density * 120f));
    }

    static float targetRefreshHz() { return targetRefreshHz; }
    /** Service readiness is independent of MAIN queue progress. */
    public static boolean isRunning() { return RUNS.current() != 0; }

    /** Window and input work must wait for the previous UI to be retired. */
    public static boolean visibleOnMain() { return RUNS.visibleOnMain(); }
    public static long currentGeneration() { return RUNS.current(); }
    public static boolean hasHolders() { return RUNS.hasHolders(); }
    public static String socketPath() { return lastSocketPath; }

    private static void ensureSocketParentDir(String socketPath) {
        if (socketPath == null || socketPath.isEmpty()) return;
        File parent = new File(socketPath).getParentFile();
        if (parent == null) return;
        if (PosixFs.ensurePrivateDirNoFollow(parent, 0700)) return;
        if (PosixFs.existsLstat(parent)) {
            PosixFs.deleteRecursive(parent);
            if (PosixFs.ensurePrivateDirNoFollow(parent, 0700)) return;
        }
        parent.mkdirs();
        try { Os.chmod(parent.getPath(), 0700); } catch (Throwable ignored) {}
    }

    public static ViewportLayoutLogic.DisplayRefreshChoice queryDisplayRefresh(Display d) {
        if (d == null) {
            return ViewportLayoutLogic.selectPreferredDisplayMode(null, null, targetRefreshHz);
        }
        Display.Mode cur = d.getMode();
        ViewportLayoutLogic.DisplayModeSpec curSpec = cur != null
            ? new ViewportLayoutLogic.DisplayModeSpec(
                cur.getModeId(), cur.getPhysicalWidth(), cur.getPhysicalHeight(), cur.getRefreshRate())
            : null;
        Display.Mode[] rawModes = d.getSupportedModes();
        ViewportLayoutLogic.DisplayModeSpec[] supported = null;
        if (rawModes != null && rawModes.length > 0) {
            supported = new ViewportLayoutLogic.DisplayModeSpec[rawModes.length];
            for (int i = 0; i < rawModes.length; i++) {
                Display.Mode m = rawModes[i];
                if (m != null) {
                    supported[i] = new ViewportLayoutLogic.DisplayModeSpec(
                        m.getModeId(), m.getPhysicalWidth(), m.getPhysicalHeight(), m.getRefreshRate());
                }
            }
        }
        return ViewportLayoutLogic.selectPreferredDisplayMode(curSpec, supported, d.getRefreshRate());
    }
    public static int windowCount() { return WaylandWindowRegistry.windowCount(); }

    static boolean hasHostDriver(Context ctx) {
        return TurnipStore.hostTurnipFile(ctx) != null;
    }

    public static synchronized void clearCachedGpuFlags() {
        if (!isRunning()) lastGpuFlags = -1;
    }

    public static boolean isGpuAvailable() {
        return isRunning() && (nativeGpuStatus() & 1) != 0;
    }

    public static boolean needsGuestPresentSync() {
        return isRunning() && (nativeGpuStatus() & GPU_FLAG_NEEDS_GUEST_SYNC) != 0;
    }

    public static boolean hasDmaheapImport() {
        return isRunning() && (nativeGpuStatus() & GPU_FLAG_DMAHEAP_IMPORT) != 0;
    }

    /** Read-only OEM probe, exclusively on a Binder thread in the probe process. */
    public static String probeSystemVulkan() {
        Native.ensureLoaded();
        return nativeProbeSystemVulkan();
    }

    /** Empty on success, otherwise the native initialization error. Never starts a compositor. */
    public static String preflightHostGpuForProbe(String driverPath, int targetMode) {
        Native.ensureLoaded();
        // Only the isolated probe process loads this HAL. Process exit releases it.
        if (nativeInitGpu(driverPath, targetMode)) return "";
        String error = nativeGpuError();
        return error == null || error.isEmpty() ? "__LOAD__" : error;
    }

    /**
     * Returns up to {@code maxLines} recent in-process {@code libwlbridge.so} log lines
     * in chronological order. Never triggers {@code System.loadLibrary("wlbridge")} if the
     * library has not already been loaded.
     */
    public static List<String> recentNativeLogs(int maxLines) {
        if (!nativeLoaded || maxLines <= 0) return Collections.emptyList();
        try {
            String raw = nativeRecentLogs(maxLines);
            if (raw == null || raw.isEmpty()) return Collections.emptyList();
            String[] parts = raw.split("\n");
            List<String> out = new ArrayList<>(parts.length);
            for (String line : parts) {
                if (line != null && !line.isEmpty()) out.add(line);
            }
            return out;
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    static String gpuShortLabel(Context ctx) {
        int f = isRunning() ? nativeGpuStatus() : lastGpuFlags;
        if (f >= 0) {
            if ((f & 1) == 0) return "wl_shm";
            String backend = TurnipLogic.hostGpuBackendName(f);
            if ("Turnip".equals(backend)) {
                return (f & 2) != 0 ? "Turnip UBWC" : I18n.t(S.wl_gpu_turnip_linear);
            }
            return backend;
        }
        String mode = PrefsStore.getHostGpuMode(ctx);
        if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(mode)) return "wl_shm";
        boolean customAllowed = GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(mode)
            || GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(mode);
        boolean sysAllowed = GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(mode)
            || GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(mode);
        boolean customReady = customAllowed && hasHostDriver(ctx)
            && TurnipStore.hostTurnipBlockedError(ctx).isEmpty();
        boolean sysReady = sysAllowed && TurnipStore.hasSystemVulkanFeature(ctx)
            && TurnipStore.hostSysVkBlockedError(ctx).isEmpty();
        if (customReady) {
            String kind = TurnipStore.activeHostDriverKind(ctx);
            return TurnipLogic.KIND_PANVK.equals(kind)
                ? I18n.t(S.wl_gpu_ready, "PanVK")
                : I18n.t(S.wl_gpu_turnip_ready);
        }
        if (sysReady) {
            return I18n.t(S.wl_gpu_ready, "Vulkan");
        }
        return "wl_shm";
    }

    public static String gpuStatusLabel(Context ctx) {
        String mode = PrefsStore.getHostGpuMode(ctx);
        if (!isRunning()) {
            if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(mode)) return I18n.t(S.wl_gpu_idle_off);
            boolean customAllowed = GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(mode)
                || GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(mode);
            boolean sysAllowed = GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(mode)
                || GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(mode);
            String customErr = customAllowed ? TurnipStore.hostTurnipBlockedError(ctx) : "";
            String sysErr = sysAllowed ? TurnipStore.hostSysVkBlockedError(ctx) : "";
            boolean customReady = customAllowed && hasHostDriver(ctx) && customErr.isEmpty();
            boolean sysReady = sysAllowed && TurnipStore.hasSystemVulkanFeature(ctx) && sysErr.isEmpty();
            if (customReady) {
                return I18n.t(S.wl_gpu_idle_installed);
            }
            if (sysReady) {
                return I18n.t(S.wl_gpu_idle_sysvk);
            }
            if (!customErr.isEmpty()) return I18n.t(S.wl_gpu_idle_blocked, customErr);
            if (!sysErr.isEmpty()) return I18n.t(S.wl_gpu_idle_blocked, sysErr);
            return I18n.t(S.wl_gpu_idle_shm);
        }
        int f = nativeGpuStatus();
        lastGpuFlags = f;
        if ((f & 1) == 0) {
            if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(mode)) return I18n.t(S.wl_gpu_shm_only);
            String err = "";
            if (GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(mode)) {
                err = TurnipStore.hostTurnipBlockedError(ctx);
            } else if (GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(mode)) {
                err = TurnipStore.hostSysVkBlockedError(ctx);
            } else {
                err = TurnipStore.hostTurnipBlockedError(ctx);
                if (err.isEmpty()) err = TurnipStore.hostSysVkBlockedError(ctx);
            }
            return err.isEmpty() ? I18n.t(S.wl_gpu_shm_only) : I18n.t(S.wl_gpu_shm_failed, err);
        }
        String backend = TurnipLogic.hostGpuBackendName(f);
        String tiling = (f & 2) != 0 ? "UBWC" : ((f & 128) != 0 ? "linear/drm_mod" : "linear");
        String sync = (f & 4) != 0 ? "async sync_fd" : "sync fence";
        if ((f & GPU_FLAG_NEEDS_GUEST_SYNC) != 0) sync += ", guest present sync";
        return backend + " dmabuf (" + tiling + ", " + sync + ")";
    }

    public static boolean acquire(String holderId, Context ctx, String socketPath) {
        lastSocketPath = socketPath;
        return demand(ctx, holderId, true) != 0;
    }

    public static void release(String holderId) {
        RUNS.release(holderId);
    }

    public static boolean restart(Context ctx, long observedGeneration) {
        String path = lastSocketPath;
        return path != null && RUNS.demand(null, false, observedGeneration,
            new Compositor(ctx.getApplicationContext(), path)) != 0;
    }

    public static long ensureRunning(Context ctx, String holderId) {
        return demand(ctx, holderId, false);
    }

    private static long demand(Context ctx, String holder, boolean acquire) {
        String path = lastSocketPath;
        if (path == null || path.isEmpty()) return 0;
        long observed = RUNS.current();
        long replace = observed != 0 && !PosixFs.isSocketNoFollow(new File(path)) ? observed : 0;
        return RUNS.demand(holder, acquire, replace, new Compositor(ctx.getApplicationContext(), path));
    }

    private static final class Compositor implements WaylandLifecycle.Driver {
        final Context context;
        final String path;
        private int loopError;

        Compositor(Context context, String path) {
            this.context = context;
            this.path = path;
        }

        @Override public boolean prepare(long generation) {
            return prepareServer(context, path, generation);
        }

        @Override public void failed(String phase, Throwable error) {
            Log.e(TAG, "Wayland " + phase + " failed", error);
        }

        @Override public void recovered(long generation) {
            try {
                SessionManager.onWaylandRestarted(generation);
                AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland",
                    "Wayland started #" + generation + " (" + gpuStatusLabel(context) + ")");
            } catch (Throwable failure) {
                // A post-commit refresh failure cannot undo an acquired lease.
                Log.w(TAG, "Wayland session refresh failed", failure);
            }
        }

        @Override public void startedOnMain() {
            WaylandClipboardBridge.registerListener();
            WaylandWindowRegistry.onServerStarted();
        }

        @Override public void loop() { loopError = nativeLoop(); }

        @Override public void requestStop() { nativeRequestStop(); }

        @Override public void finish(long generation) {
            int error;
            try {
                if (generation != 0) {
                    WaylandClipboardBridge.cancelTransfers();
                    SessionManager.onBeforeWaylandRestart();
                    synchronized (HUD_LOCK) { hudActiveCount = 0; }
                }
            } finally {
                error = nativeLoaded ? nativeFinish() : 0;
            }
            String reason = generation == 0 ? "Wayland preparation failed or cancelled"
                : "Wayland stopped #" + generation + (loopError == 0 ? "" : " errno=" + loopError);
            if (error != 0) reason += " (cleanup errno=" + error + ")";
            AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland", reason);
        }

        @Override public void stoppedOnMain(long generation) {
            WaylandClipboardBridge.resetOnStop();
            WaylandWindowRegistry.clearAllOnStop(generation);
            WaylandTaskController.resetOnStop();
            WaylandWindowRegistry.notifyWindowChanged(0);
        }
    }

    public static Activity foregroundActivity() {
        return WaylandTaskController.foregroundActivity();
    }

    public static void setForeground(Activity a, boolean resumed) {
        WaylandTaskController.setForeground(a, resumed);
    }

    @SuppressWarnings("deprecation")
    private static boolean prepareServer(Context ctx, String socketPath, long generation) {
        appCtx = ctx.getApplicationContext();
        WindowManager wm = (WindowManager) appCtx.getSystemService(Context.WINDOW_SERVICE);
        DisplayMetrics dm = new DisplayMetrics();
        int w = 1920, h = 1080;
        ViewportLayoutLogic.DisplayRefreshChoice refreshChoice =
            ViewportLayoutLogic.selectPreferredDisplayMode(null, null, ViewportLayoutLogic.DEFAULT_REFRESH_HZ);
        if (wm != null) {
            Display d = wm.getDefaultDisplay();
            if (d != null) {
                d.getRealMetrics(dm);
                w = dm.widthPixels;
                h = dm.heightPixels;
                refreshChoice = queryDisplayRefresh(d);
            }
        }
        if (dm.density <= 0f) dm = appCtx.getResources().getDisplayMetrics();
        int s120 = scale120FromDensity(dm.density);
        int refreshMhz = refreshChoice.refreshMhz();
        int mmW = dm.xdpi > 0f ? Math.round(w * 25.4f / dm.xdpi) : Math.round(w * 25.4f / (dm.density * 160f));
        int mmH = dm.ydpi > 0f ? Math.round(h * 25.4f / dm.ydpi) : Math.round(h * 25.4f / (dm.density * 160f));
        dispScale120 = s120;
        targetRefreshHz = refreshChoice.refreshHz;
        String hostMode = PrefsStore.getHostGpuMode(appCtx);
        Native.ensureLoaded();
        nativeSetAllowDataControl(PrefsStore.isAllowDataControl(appCtx));
        if (GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(hostMode)) {
            initCustomHostGpu(appCtx);
        } else if (GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(hostMode)) {
            initSystemVulkanHostGpu(appCtx);
        } else if (GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(hostMode) && !initCustomHostGpu(appCtx)) {
            initSystemVulkanHostGpu(appCtx);
        }
        ensureSocketParentDir(socketPath);
        if (!nativePrepare(socketPath, w, h, mmW, mmH, s120, refreshMhz, generation)) return false;
        lastGpuFlags = nativeGpuStatus();
        nativeSetTabletCursorMode(
            GraphicsTabletLogic.cursorStyleToNativeInt(InputPrefs.getExtTabletCursorStyle(appCtx)));
        if (hudActiveCount > 0) nativeSetHudEnabled(true);
        nativeSetClipboardDir(WaylandClipboardBridge.prepareDirectory(appCtx));
        return true;
    }

    /** Loads the installed host driver unless it crashed the app while loading before. */
    private static boolean initCustomHostGpu(Context ctx) {
        TurnipStore.HostGpuAttempt attempt = TurnipStore.prepareHostTurnipLoad(ctx);
        if (attempt.event != null) AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland", attempt.event);
        if (attempt.key == null) return false;
        boolean loaded = false;
        String err = "";
        try {
            loaded = nativeInitGpu(attempt.path, WLGPU_TARGET_CUSTOM_ICD);
            if (!loaded) err = nativeGpuError();
        } finally {
            TurnipStore.finishHostTurnipLoad(ctx, attempt.key, loaded, err);
        }
        if (!loaded) AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland",
            "Host GPU driver failed to load; it is not loaded again until retried");
        return loaded;
    }

    /** Loads Android System Vulkan unless this build's driver crashed while loading before. */
    private static boolean initSystemVulkanHostGpu(Context ctx) {
        boolean loaded = false;
        String event;
        synchronized (TurnipStore.HOST_SYSVK_LOCK) {
            TurnipStore.HostGpuAttempt attempt = TurnipStore.prepareHostSysVkLoad(ctx);
            event = attempt.event;
            if (attempt.key != null) {
                String err = "";
                try {
                    loaded = nativeInitGpu(null, WLGPU_TARGET_SYSVK);
                    if (!loaded) err = nativeGpuError();
                } finally {
                    TurnipStore.finishHostSysVkLoad(ctx, attempt.key, loaded, err);
                }
                if (!loaded) event = "System Vulkan failed to initialize; it is not loaded again until retried";
            }
        }
        if (event != null) AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland", event);
        return loaded;
    }

    public static Bitmap getWindowIcon(int winId) {
        return WaylandWindowRegistry.getWindowIcon(winId);
    }

    public static String registerActivity(int winId, WaylandActivity act) {
        return WaylandWindowRegistry.registerActivity(winId, act);
    }

    public static void unregisterActivity(int winId, WaylandActivity act) {
        WaylandWindowRegistry.unregisterActivity(winId, act);
    }

    public static String effectiveWindowSize(int winId) {
        return WaylandWindowRegistry.effectiveWindowSize(winId);
    }

    public static int windowClientWidth(int winId) {
        return WaylandWindowRegistry.windowClientWidth(winId);
    }

    public static int windowClientHeight(int winId) {
        return WaylandWindowRegistry.windowClientHeight(winId);
    }

    public static void setLiveWindowSize(int winId, String spec) {
        WaylandWindowRegistry.setLiveWindowSize(winId, spec);
    }

    public static void attachSurfaceNative(int winId, Surface surface, int dispW, int dispH,
                                    int virtW, int virtH, int scale120, int flags) {
        if (visibleOnMain()) nativeAttachSurface(winId, surface, dispW, dispH, virtW, virtH, scale120, flags);
    }

    public static void applyOrientation(Activity act, String orient, boolean allowReset) {
        WaylandWindowRegistry.applyOrientation(act, orient, allowReset);
    }

    public static void refreshAppOverrides(Instance inst) {
        WaylandWindowRegistry.refreshAppOverrides(inst);
    }

    public static boolean isWindowAutoImeDisabled(int winId) {
        return WaylandWindowRegistry.isWindowAutoImeDisabled(winId);
    }

    public static String windowBackMode(Context ctx, int winId) {
        return WaylandWindowRegistry.windowBackMode(ctx, winId);
    }

    public static boolean hasParentWindow(int winId) {
        return WaylandWindowRegistry.hasParentWindow(winId);
    }

    public static void moveWindowChainToBack(int winId, WaylandActivity act) {
        WaylandTaskController.moveWindowChainToBack(winId, act);
    }

    public static void refreshDisplaySettings() {
        WaylandWindowRegistry.refreshDisplaySettings();
    }

    public static void detachSurface(int winId) {
        if (visibleOnMain()) nativeDetachSurface(winId);
    }

    public static boolean detachSurfaceIfMatch(int winId, Surface expectedSurface) {
        return visibleOnMain() && winId > 0 && expectedSurface != null && nativeDetachSurfaceIfMatch(winId, expectedSurface);
    }

    public static boolean isWindowPointerLocked(int winId) {
        return WaylandWindowRegistry.isWindowPointerLocked(winId);
    }

    public static long openStreamSinkEx(Surface encSurface, Surface cursorParentSurface,
                                        int width, int height, int fps, int mode, long replaceToken) {
        long generation = RUNS.current();
        if (generation == 0 || !visibleOnMain() || encSurface == null || !encSurface.isValid()
                || width <= 0 || height <= 0 || fps <= 0) {
            return 0L;
        }
        return nativeStreamSinkOpenEx(
            encSurface, cursorParentSurface, width, height, fps, mode, replaceToken, generation);
    }

    public static boolean closeStreamSinkTokenBounded(
            long ownerToken, boolean notifyRestore, int maxWaitMs) {
        // Only a synchronous close certifies that the Surface may be released.
        // An invalidated run or stale token can still have a sink on the GPU reaper.
        return visibleOnMain() && ownerToken > 0L
            && nativeStreamSinkCloseToken(ownerToken, notifyRestore, Math.max(0, maxWaitMs));
    }

    public static boolean desktopResizeSink(long ownerToken, int width, int height) {
        return visibleOnMain() && ownerToken > 0L && width > 0 && height > 0
            && nativeDesktopResizeSink(ownerToken, width, height);
    }

    public static void desktopSetPaused(long ownerToken, boolean paused) {
        if (visibleOnMain() && ownerToken > 0L) nativeDesktopSetPaused(ownerToken, paused);
    }

    public static void desktopSetWindows(long ownerToken, int[] winIds, int[] logicalSizes,
                                         int[] scales120, int[] wmStateFlags, int[] culled,
                                         int count, float refreshHz) {
        if (!visibleOnMain() || ownerToken <= 0L || count < 0) return;
        if (count > 0 && (winIds == null || logicalSizes == null || scales120 == null
                || wmStateFlags == null || culled == null)) {
            return;
        }
        nativeDesktopSetWindows(
            ownerToken, winIds, logicalSizes, scales120, wmStateFlags, culled, count, refreshHz);
    }

    public static boolean desktopSubmitScene(long ownerToken, int[] intData, float[] floatData,
                                             int layerCount, int clearColorArgb, int layoutEpoch) {
        if (!visibleOnMain() || ownerToken <= 0L || layerCount < 0) return false;
        if (layerCount > 0 && (intData == null || floatData == null)) return false;
        return nativeDesktopSubmitScene(
            ownerToken, intData, floatData, layerCount, clearColorArgb, layoutEpoch);
    }

    public static boolean desktopUploadOverlay(long ownerToken, int texId, int width, int height,
                                               int dirtyX, int dirtyY, int dirtyW, int dirtyH,
                                               ByteBuffer rgbaDirectBuf, int byteOffset,
                                               int strideBytes) {
        if (!visibleOnMain() || ownerToken <= 0L || texId <= 0 || width <= 0 || height <= 0
                || rgbaDirectBuf == null || !rgbaDirectBuf.isDirect()
                || byteOffset < 0 || strideBytes <= 0) {
            return false;
        }
        return nativeDesktopUploadOverlay(
            ownerToken, texId, width, height, dirtyX, dirtyY, dirtyW, dirtyH,
            rgbaDirectBuf, byteOffset, strideBytes);
    }

    public static void desktopFreeOverlay(long ownerToken, int texId) {
        if (visibleOnMain() && ownerToken > 0L && texId >= 0) nativeDesktopFreeOverlay(ownerToken, texId);
    }

    public static void desktopVsync(long ownerToken, long frameTimeNanos) {
        if (visibleOnMain() && ownerToken > 0L) nativeDesktopVsync(ownerToken, frameTimeNanos);
    }

    /** A live desktop sink owns both the occlusion and the scene coordinate space. */
    public static native void desktopImeViewport(long ownerToken, int targetWinId, int bottom, int margin,
                                                  int tapSession, long tapTimeMs);
    public static native boolean desktopDropPoint(long ownerToken, int winId, float x, float y, float[] out);

    public static void desktopUpdateCursor(long ownerToken, int targetWinId,
                                           float canvasXPx, float canvasYPx,
                                           int cursorShape, boolean visible) {
        if (visibleOnMain() && ownerToken > 0L) {
            nativeDesktopUpdateCursor(
                ownerToken, targetWinId, canvasXPx, canvasYPx, cursorShape, visible);
        }
    }

    public static boolean wmIpcStart(long ownerToken, String sockPath,
                                     int canvasW, int canvasH, int densityDpi, int refreshMhz,
                                     int safeL, int safeT, int safeR, int safeB,
                                     int imeBottom, int flags) {
        return isRunning() && ownerToken > 0L && sockPath != null && !sockPath.isEmpty()
            && nativeWmIpcStart(ownerToken, sockPath, canvasW, canvasH, densityDpi, refreshMhz,
                                safeL, safeT, safeR, safeB, imeBottom, flags);
    }

    public static void wmIpcStop(long ownerToken) {
        if (nativeLoaded && ownerToken > 0) nativeWmIpcStop(ownerToken);
    }

    public static boolean wmIpcIsConnected() {
        return visibleOnMain() && nativeWmIpcIsConnected();
    }

    public static boolean wmIpcWantsVsync() {
        return visibleOnMain() && nativeWmIpcWantsVsync();
    }

    public static void wmIpcSendOutput(int canvasW, int canvasH, int densityDpi, int refreshMhz,
                                       int safeL, int safeT, int safeR, int safeB,
                                       int imeBottom, int flags) {
        if (visibleOnMain()) {
            nativeWmIpcSendOutput(canvasW, canvasH, densityDpi, refreshMhz,
                                  safeL, safeT, safeR, safeB, imeBottom, flags);
        }
    }

    public static void wmIpcSendWinMeta(boolean isUpdate, int winId, int parentId,
                                        int clientW, int clientH, int flags,
                                        String title, String appId) {
        if (visibleOnMain() && winId > 0) {
            nativeWmIpcSendWinMeta(isUpdate, winId, parentId, clientW, clientH, flags,
                                   title != null ? title : "", appId != null ? appId : "");
        }
    }

    public static void wmIpcSendWinClose(int winId) {
        if (visibleOnMain() && winId > 0) nativeWmIpcSendWinClose(winId);
    }

    public static void wmIpcSendWinReq(int winId, int reqKind, int arg0, int arg1) {
        if (visibleOnMain() && winId > 0) nativeWmIpcSendWinReq(winId, reqKind, arg0, arg1);
    }

    public static void wmIpcSendVsync(long nowNs) {
        if (visibleOnMain()) nativeWmIpcSendVsync(nowNs);
    }

    public static void wmIpcSendKey(int timeMs, int evdevKey, int state,
                                    int modsDepressed, int modsLocked) {
        if (visibleOnMain()) nativeWmIpcSendKey(timeMs, evdevKey, state, modsDepressed, modsLocked);
    }

    public static void wmIpcSendBack() {
        if (visibleOnMain()) nativeWmIpcSendBack();
    }

    public static boolean wmIpcDispatchTouch(int action, int timeMs, int activeId, int count,
                                             int[] pointerIds, float[] xs, float[] ys) {
        return visibleOnMain() && nativeWmIpcDispatchTouch(action, timeMs, activeId, count, pointerIds, xs, ys);
    }

    public static boolean wmIpcDispatchPointer(int kind, int timeMs, float x, float y, int arg) {
        return visibleOnMain() && nativeWmIpcDispatchPointer(kind, timeMs, x, y, arg);
    }

    public static void updateDisplayInfo(int w, int h, int mmW, int mmH, int scale120, int refreshMhz) {
        if (visibleOnMain() && w > 0 && h > 0) {
            nativeUpdateDisplayInfo(w, h, mmW, mmH, scale120, refreshMhz);
        }
    }

    @SuppressWarnings("deprecation")
    public static void restoreDefaultDisplayInfo() {
        Context ctx = appCtx;
        if (!visibleOnMain() || ctx == null) return;
        Display d = null;
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        if (dm != null) d = dm.getDisplay(Display.DEFAULT_DISPLAY);
        if (d == null) {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) d = wm.getDefaultDisplay();
        }
        DisplayMetrics metrics = new DisplayMetrics();
        int w = 1920, h = 1080;
        ViewportLayoutLogic.DisplayRefreshChoice refreshChoice =
            ViewportLayoutLogic.selectPreferredDisplayMode(null, null, ViewportLayoutLogic.DEFAULT_REFRESH_HZ);
        if (d != null) {
            d.getRealMetrics(metrics);
            w = metrics.widthPixels;
            h = metrics.heightPixels;
            refreshChoice = queryDisplayRefresh(d);
        }
        if (metrics.density <= 0f) metrics = ctx.getResources().getDisplayMetrics();
        int s120 = scale120FromDensity(metrics.density);
        int refreshMhz = refreshChoice.refreshMhz();
        int mmW = metrics.xdpi > 0f ? Math.round(w * 25.4f / metrics.xdpi) : Math.round(w * 25.4f / (metrics.density * 160f));
        int mmH = metrics.ydpi > 0f ? Math.round(h * 25.4f / metrics.ydpi) : Math.round(h * 25.4f / (metrics.density * 160f));
        dispScale120 = s120;
        targetRefreshHz = refreshChoice.refreshHz;
        nativeUpdateDisplayInfo(w, h, mmW, mmH, s120, refreshMhz);
    }

    public static void setFocus(int winId, boolean focused) {
        if (visibleOnMain()) nativeSetFocus(winId, focused);
    }
    public static void setWindowRefreshRate(int winId, float refreshHz) {
        if (visibleOnMain() && winId > 0) nativeSetWindowRefreshRate(winId, refreshHz);
    }

    public static void requestClose(int winId) {
        if (!visibleOnMain()) return;
        nativeRequestClose(winId);
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (WaylandWindowRegistry.markCloseRequested(winId)) {
                WaylandWindowRegistry.notifyWindowChanged(winId);
            }
        } else {
            RUNS.post(() -> {
                if (WaylandWindowRegistry.markCloseRequested(winId)) {
                    WaylandWindowRegistry.notifyWindowChanged(winId);
                }
            });
        }
    }

    public static void onVsync(int winId, long frameTimeNanos) {
        if (visibleOnMain()) nativeVsync(winId, frameTimeNanos);
    }

    public static void pointer(int winId, int popupId, int kind, int timeMs, float x, float y, int arg) {
        if (!visibleOnMain()) return;
        if (kind == 1 || kind == 5) WaylandWindowRegistry.markInteracted(winId);
        nativePointer(winId, popupId, kind, timeMs, x, y, arg);
    }

    public static void pointerRelative(int winId, float dx, float dy, long timeUs) {
        if (visibleOnMain() && winId > 0) nativePointerRelative(winId, dx, dy, timeUs);
    }

    public static void unlockPointer(int winId) {
        if (visibleOnMain() && winId > 0) nativePointerUnlock(winId);
    }

    public static boolean hasActivePointerConstraint(int winId) {
        return visibleOnMain() && winId > 0 && nativeHasActivePointerConstraint(winId);
    }

    public static boolean hasPointerPinch(int winId) {
        return visibleOnMain() && winId > 0 && nativeHasPointerPinch(winId);
    }

    public static void pointerGesture(int winId, int popupId, int kind, int phase, int timeMs, int fingers,
                               float x, float y, float dx, float dy, float scale, float rotation) {
        if (!visibleOnMain() || winId <= 0) return;
        if (phase == 0) WaylandWindowRegistry.markInteracted(winId);
        nativePointerGesture(winId, popupId, kind, phase, timeMs, fingers, x, y, dx, dy, scale, rotation);
    }

    public static void setSoftCursor(int winId, boolean enabled) {
        if (visibleOnMain() && winId > 0) nativeSetSoftCursor(winId, enabled);
    }

    public static void setTabletCursorMode(int mode) {
        if (isRunning()) nativeSetTabletCursorMode(mode);
    }

    public static void pointerMoveDelta(int winId, int timeMs, float dxLog, float dyLog) {
        if (visibleOnMain() && winId > 0) nativePointerMoveDelta(winId, timeMs, dxLog, dyLog);
    }

    public static void pointerButtonAtCursor(int winId, int timeMs, int button, boolean down) {
        if (!visibleOnMain() || winId <= 0) return;
        if (down) WaylandWindowRegistry.markInteracted(winId);
        nativePointerButtonAtCursor(winId, timeMs, button, down);
    }

    public static void pointerAxisAtCursor(int winId, int timeMs, float vAxisLog, float hAxisLog, int axisFlags) {
        if (visibleOnMain() && winId > 0) nativePointerAxisAtCursor(winId, timeMs, vAxisLog, hAxisLog, axisFlags);
    }

    public static void pointerCtrlWheelAtCursor(int winId, int timeMs, int discreteSteps) {
        if (!visibleOnMain() || winId <= 0 || discreteSteps == 0) return;
        WaylandWindowRegistry.markInteracted(winId);
        nativePointerCtrlWheelAtCursor(winId, timeMs, discreteSteps);
    }

    public static void pointerGestureAtCursor(int winId, int kind, int phase, int timeMs, int fingers,
                                       float dxLog, float dyLog, float scale, float rotation) {
        if (!visibleOnMain() || winId <= 0) return;
        if (phase == 0) WaylandWindowRegistry.markInteracted(winId);
        nativePointerGestureAtCursor(winId, kind, phase, timeMs, fingers, dxLog, dyLog, scale, rotation);
    }

    public static boolean getSoftCursorPos(int winId, float[] outXY) {
        if (!visibleOnMain() || winId <= 0) {
            if (outXY != null && outXY.length >= 2) { outXY[0] = -1f; outXY[1] = -1f; }
            return false;
        }
        return nativeGetSoftCursorPos(winId, outXY);
    }

    public static boolean hasTouch(int winId) { return visibleOnMain() && winId > 0 && nativeHasTouch(winId); }
    public static boolean hasTextInput(int winId) { return visibleOnMain() && winId > 0 && nativeHasTextInput(winId); }
    public static boolean hasActiveTextInput(int winId) { return visibleOnMain() && winId > 0 && nativeHasActiveTextInput(winId); }
    public static boolean hasTablet(int winId) { return visibleOnMain() && winId > 0 && nativeHasTablet(winId); }

    public static int clientPid(int winId) {
        return visibleOnMain() && winId > 0 ? nativeClientPid(winId) : 0;
    }

    public static boolean isWindowOpen(int winId) {
        return visibleOnMain() && WaylandWindowRegistry.isWindowOpen(winId);
    }

    public static boolean isX11Window(int winId) {
        return WaylandWindowRegistry.isX11Window(winId);
    }

    public static String resolveInstanceIdForWindow(int winId) {
        return WaylandWindowRegistry.resolveInstanceIdForWindow(winId);
    }

    public static String windowTitle(int winId) {
        return WaylandWindowRegistry.windowTitle(winId);
    }

    public static String windowAppId(int winId) {
        return WaylandWindowRegistry.windowAppId(winId);
    }

    public static boolean dndEnter(int winId, float x, float y, String[] mimes) {
        return visibleOnMain() && winId > 0 && nativeDndEnter(winId, x, y, mimes);
    }

    public static boolean dndMotion(int winId, int timeMs, float x, float y) {
        return visibleOnMain() && winId > 0 && nativeDndMotion(winId, timeMs, x, y);
    }

    public static void dndLeave(int winId) {
        if (visibleOnMain() && winId > 0) nativeDndLeave(winId);
    }

    public static boolean dndDrop(int winId, float x, float y, List<DndLogic.PayloadEntry> entries) {
        if (!visibleOnMain() || winId <= 0 || entries == null || entries.isEmpty()) return false;
        int n = Math.min(entries.size(), DndLogic.MAX_OFFER_MIMES);
        String[] mimes = new String[n];
        byte[][] payloads = new byte[n][];
        String[] filePaths = new String[n];
        for (int i = 0; i < n; i++) {
            DndLogic.PayloadEntry e = entries.get(i);
            if (e == null) continue;
            mimes[i] = e.mime;
            payloads[i] = e.bytes;
            filePaths[i] = e.file != null ? e.file.getAbsolutePath() : null;
        }
        return nativeDndDrop(winId, x, y, mimes, payloads, filePaths);
    }

    public static void touch(int winId, int popupId, int kind, int timeMs, int pid, float x, float y) {
        if (!visibleOnMain()) return;
        if (kind == 0) WaylandWindowRegistry.markInteracted(winId);
        nativeTouch(winId, popupId, kind, timeMs, pid, x, y);
    }

    public static void tablet(int winId, int popupId, int kind, int toolKind, int timeMs,
                       float x, float y, float pressure, float distance,
                       float tiltXDeg, float tiltYDeg, int buttons) {
        if (!visibleOnMain()) return;
        if (kind == 1 || buttons != 0) WaylandWindowRegistry.markInteracted(winId);
        nativeTablet(winId, popupId, kind, toolKind, timeMs, x, y, pressure, distance, tiltXDeg, tiltYDeg, buttons);
    }

    public static void key(int winId, int timeMs, int evdevKey, int state, int modsDepressed, int modsLocked) {
        if (!visibleOnMain()) return;
        if (state == 1) WaylandWindowRegistry.markInteracted(winId);
        nativeKey(winId, timeMs, evdevKey, state, modsDepressed, modsLocked);
    }

    public static void setVirtualModifiers(int winId, int virtMask) {
        if (!visibleOnMain() || winId <= 0) return;
        if (virtMask != 0) WaylandWindowRegistry.markInteracted(winId);
        nativeSetVirtualModifiers(winId, virtMask);
    }

    public static boolean dismissPopups(int winId) { return visibleOnMain() && nativeDismissPopups(winId); }

    private static boolean currentEditor(ImeEditor editor) {
        if (!visibleOnMain()) return false;
        ImeEditor current = WaylandWindowRegistry.getWindowEditor(editor.winId);
        return current != null && current.session == editor.session;
    }

    public static void imeUpdate(ImeEditor editor, int delBefore, int delAfter,
                                 byte[] commitUtf8, byte[] preeditUtf8, int preeditCursor) {
        if (!currentEditor(editor)) return;
        WaylandWindowRegistry.markInteracted(editor.winId);
        nativeImeUpdate(editor.winId, editor.session, delBefore, delAfter, commitUtf8, preeditUtf8, preeditCursor);
    }

    public static void imeKey(ImeEditor editor, int evdev, int modifiers, int count) {
        if (evdev <= 0 || count <= 0 || !currentEditor(editor)) return;
        WaylandWindowRegistry.markInteracted(editor.winId);
        nativeImeKey(editor.winId, editor.session, evdev, modifiers, count);
    }

    public static void setHostClipboardNative(byte[] utf8) {
        if (visibleOnMain()) nativeSetHostClipboard(utf8);
    }

    public static int selectionGen() {
        return isRunning() ? nativeSelectionGen() : 0;
    }

    public static boolean setHostClipboardRichNative(int expectedGen, byte[] utf8,
                                              String[] mimes, String[] filePaths) {
        return isRunning() && nativeSetHostClipboardRich(expectedGen, utf8, mimes, filePaths);
    }

    public static void syncClipboardFromAndroid(Context ctx) {
        WaylandClipboardBridge.syncClipboardFromAndroid(ctx);
    }

    public static void setAllowDataControl(boolean allow) {
        if (isRunning()) nativeSetAllowDataControl(allow);
    }

    /** Must be called on the main thread while fg is in the foreground. */
    static boolean bringToFront(Activity fg, int winId) {
        return WaylandTaskController.bringToFront(fg, winId, false);
    }

    /** Must be called on the main thread while fg is in the foreground. */
    public static boolean bringToFront(Activity fg, int winId, boolean explicitUserChoice) {
        return WaylandTaskController.bringToFront(fg, winId, explicitUserChoice);
    }

    /** Must be called on the main thread while fg is in the foreground (e.g. ShortcutLaunchActivity). */
    public static boolean launchPendingBalWindow(Activity fg, String instId, String appKey,
                                          String wmClass, String execBase) {
        return WaylandTaskController.launchPendingBalWindow(fg, instId, appKey, wmClass, execBase);
    }

    /** Must be called on the main thread while fg is in the foreground (e.g. ShortcutLaunchActivity). */
    public static boolean activateExistingWindow(Activity fg, String instId, String appKey,
                                          String wmClass, String execBase) {
        return WaylandTaskController.activateExistingWindow(fg, instId, appKey, wmClass, execBase);
    }

    static void refreshNotificationChannel(Context ctx) {
        WaylandTaskController.refreshNotificationChannel(ctx);
    }

    public static void cancelHandoff(WaylandActivity act) {
        WaylandTaskController.cancelHandoff(act);
    }

    /* --- Called from native libwlbridge.so --- */

    static void onWindowOpen(int winId, String title, String appId, int pid) {
        WaylandTaskController.onWindowOpen(winId, title, appId, pid);
    }

    static void onWindowClose(int winId) {
        WaylandTaskController.onWindowClose(winId);
    }

    static void onWindowTitle(int winId, String title) {
        WaylandWindowRegistry.onWindowTitle(winId, title);
    }

    static void onWindowAppId(int winId, String appId) {
        WaylandWindowRegistry.onWindowAppId(winId, appId);
    }

    static void onWindowActivate(int winId) {
        WaylandTaskController.onWindowActivate(winId);
    }

    static void onWindowParent(int winId, int parentWinId) {
        WaylandTaskController.onWindowParent(winId, parentWinId);
    }

    static void onWindowClientSize(int winId, int w, int h) {
        WaylandWindowRegistry.onWindowClientSize(winId, w, h);
    }

    static void onRequestVsync(int winId) {
        WaylandWindowRegistry.onRequestVsync(winId);
    }

    static void onPopupOpen(int popupId, int winId, int x, int y, int w, int h) {
        WaylandWindowRegistry.onPopupOpen(popupId, winId, x, y, w, h);
    }

    static void onPopupClose(int popupId) {
        WaylandWindowRegistry.onPopupClose(popupId);
    }

    static void onGuestClipboard(byte[] utf8) {
        WaylandClipboardBridge.onGuestClipboard(utf8);
    }

    static void onGuestClipboardFile(int gen, String path, String mime) {
        WaylandClipboardBridge.onGuestClipboardFile(gen, path, mime);
    }

    static void onImeSnapshot(int winId, int session, int serial, int hint, int purpose,
                              byte[] surrounding, int cursorByte, int anchorByte, int cause,
                              int x, int y, int width, int height, int logicalWidth, int logicalHeight) {
        ImeEditor editor = session == 0 ? null : new ImeEditor(winId, session, serial, hint, purpose,
            surrounding, cursorByte, anchorByte, cause, x, y, width, height, logicalWidth, logicalHeight);
        WaylandWindowRegistry.onEditorChanged(winId, editor);
    }

    static void onPointerLock(int winId, boolean locked) {
        WaylandWindowRegistry.onPointerLock(winId, locked);
    }

    static void onWindowModal(int winId, int modalMode) {
        WaylandWindowRegistry.onWindowModal(winId, modalMode);
    }

    static void onWindowDecoration(int winId, boolean bound, int clientReqMode, int activeMode) {
        WaylandWindowRegistry.postDesktop(0, host -> host.onWindowDecoration(winId, bound, clientReqMode, activeMode));
    }

    static void onWindowToplevelRequest(int winId, int reqKind, int arg0, int arg1) {
        WaylandWindowRegistry.postDesktop(0, host -> host.onWindowToplevelRequest(winId, reqKind, arg0, arg1));
    }

    static void onWindowLimits(int winId, int minWLog, int minHLog, int maxWLog, int maxHLog) {
        WaylandWindowRegistry.postDesktop(0, host -> host.onWindowLimits(winId, minWLog, minHLog, maxWLog, maxHLog));
    }

    static void onDesktopVsyncRequest() {
        WaylandWindowRegistry.postDesktop(0, host -> host.onDesktopVsyncRequest());
    }

    static void onWmClientState(long ownerToken, boolean connected, String name) {
        WaylandWindowRegistry.postDesktop(ownerToken, host -> host.onWmClientState(connected, name != null ? name : ""));
    }

    static void onWmFocusedWinChanged(long ownerToken, int winId) {
        WaylandWindowRegistry.postDesktop(ownerToken, host -> host.onWmFocusedWinChanged(winId));
    }

    static void onWmWinAction(long ownerToken, int winId, int action) {
        WaylandWindowRegistry.postDesktop(ownerToken, host -> host.onWmWinAction(winId, action));
    }

    static void onWmHostAction(long ownerToken, int action, int arg) {
        WaylandWindowRegistry.postDesktop(ownerToken, host -> host.onWmHostAction(action, arg));
    }

    private static native boolean nativeInitGpu(String driverPath, int targetMode);
    private static native String nativeProbeSystemVulkan();
    private static native int nativeGpuStatus();
    private static native String nativeGpuError();
    private static native String nativeRecentLogs(int maxLines);
    private static native boolean nativePrepare(String path, int w, int h, int mmW, int mmH,
                                              int scale120, int refreshMhz, long generation);
    private static native int nativeLoop();
    private static native void nativeRequestStop();
    private static native int nativeFinish();
    private static native boolean nativeAttachSurface(
        int winId, Surface surface, int dispW, int dispH,
        int virtW, int virtH, int scale120, int flags);
    private static native void nativeDetachSurface(int winId);
    private static native boolean nativeDetachSurfaceIfMatch(int winId, Surface expectedSurface);
    private static native long nativeStreamSinkOpenEx(
        Surface encSurface, Surface cursorParentSurface,
        int width, int height, int fps, int mode, long replaceToken, long generation);
    private static native boolean nativeStreamSinkCloseToken(
        long ownerToken, boolean notifyRestore, int maxWaitMs);
    private static native boolean nativeDesktopResizeSink(long ownerToken, int width, int height);
    private static native void nativeDesktopSetPaused(long ownerToken, boolean paused);
    private static native void nativeDesktopSetWindows(
        long ownerToken, int[] winIds, int[] logicalSizes, int[] scales120,
        int[] wmStateFlags, int[] culled, int count, float refreshHz);
    private static native boolean nativeDesktopSubmitScene(
        long ownerToken, int[] intData, float[] floatData,
        int layerCount, int clearColorArgb, int layoutEpoch);
    private static native boolean nativeDesktopUploadOverlay(
        long ownerToken, int texId, int width, int height,
        int dirtyX, int dirtyY, int dirtyW, int dirtyH,
        ByteBuffer rgbaDirectBuf, int byteOffset, int strideBytes);
    private static native void nativeDesktopFreeOverlay(long ownerToken, int texId);
    private static native void nativeDesktopVsync(long ownerToken, long frameTimeNanos);
    private static native void nativeDesktopUpdateCursor(
        long ownerToken, int targetWinId, float canvasXPx, float canvasYPx, int cursorShape, boolean visible);
    private static native boolean nativeWmIpcStart(
        long ownerToken, String sockPath, int canvasW, int canvasH, int densityDpi, int refreshMhz,
        int safeL, int safeT, int safeR, int safeB, int imeBottom, int flags);
    private static native void nativeWmIpcStop(long ownerToken);
    private static native boolean nativeWmIpcIsConnected();
    private static native boolean nativeWmIpcWantsVsync();
    private static native void nativeWmIpcSendOutput(
        int canvasW, int canvasH, int densityDpi, int refreshMhz,
        int safeL, int safeT, int safeR, int safeB, int imeBottom, int flags);
    private static native void nativeWmIpcSendWinMeta(
        boolean isUpdate, int winId, int parentId, int clientW, int clientH, int flags,
        String title, String appId);
    private static native void nativeWmIpcSendWinClose(int winId);
    private static native void nativeWmIpcSendWinReq(int winId, int reqKind, int arg0, int arg1);
    private static native void nativeWmIpcSendVsync(long nowNs);
    private static native void nativeWmIpcSendKey(
        int timeMs, int evdevKey, int state, int modsDepressed, int modsLocked);
    private static native void nativeWmIpcSendBack();
    private static native boolean nativeWmIpcDispatchTouch(
        int action, int timeMs, int activeId, int count,
        int[] pointerIds, float[] xs, float[] ys);
    private static native boolean nativeWmIpcDispatchPointer(
        int kind, int timeMs, float x, float y, int arg);
    private static native void nativeUpdateDisplayInfo(int w, int h, int mmW, int mmH, int scale120, int refreshMhz);
    private static native boolean nativeDismissPopups(int winId);
    private static native void nativeSetFocus(int winId, boolean focused);
    private static native void nativeSetWindowRefreshRate(int winId, float refreshHz);
    private static native void nativeRequestClose(int winId);
    private static native void nativeVsync(int winId, long frameTimeNanos);
    private static native void nativePointer(int winId, int popupId, int kind, int timeMs, float x, float y, int arg);
    private static native void nativePointerRelative(int winId, float dx, float dy, long timeUs);
    private static native void nativePointerUnlock(int winId);
    private static native boolean nativeHasActivePointerConstraint(int winId);
    private static native boolean nativeHasPointerGestures(int winId);
    private static native boolean nativeHasPointerPinch(int winId);
    private static native void nativePointerGesture(
        int winId, int popupId, int kind, int phase, int timeMs, int fingers,
        float x, float y, float dx, float dy, float scale, float rotation);
    private static native void nativeSetSoftCursor(int winId, boolean enabled);
    private static native void nativeSetTabletCursorMode(int mode);
    private static native void nativePointerMoveDelta(int winId, int timeMs, float dxLog, float dyLog);
    private static native void nativePointerButtonAtCursor(int winId, int timeMs, int button, boolean down);
    private static native void nativePointerAxisAtCursor(int winId, int timeMs, float vAxisLog, float hAxisLog, int axisFlags);
    private static native void nativePointerCtrlWheelAtCursor(int winId, int timeMs, int discreteSteps);
    private static native void nativePointerGestureAtCursor(
        int winId, int kind, int phase, int timeMs, int fingers,
        float dxLog, float dyLog, float scale, float rotation);
    private static native boolean nativeGetSoftCursorPos(int winId, float[] outXY);
    private static native boolean nativeHasTouch(int winId);
    private static native boolean nativeHasTextInput(int winId);
    private static native boolean nativeHasActiveTextInput(int winId);
    private static native boolean nativeHasTablet(int winId);
    private static native void nativeTouch(int winId, int popupId, int kind, int timeMs, int pid, float x, float y);
    private static native void nativeTablet(int winId, int popupId, int kind, int toolKind, int timeMs,
                                            float x, float y, float pressure, float distance,
                                            float tiltXDeg, float tiltYDeg, int buttons);
    private static native void nativeKey(int winId, int timeMs, int evdevKey, int state, int modsDepressed, int modsLocked);
    private static native void nativeSetVirtualModifiers(int winId, int virtMask);
    private static native void nativeSetHostClipboard(byte[] utf8);
    private static native void nativeSetClipboardDir(String dir);
    private static native int nativeSelectionGen();
    private static native boolean nativeSetHostClipboardRich(int expectedGen, byte[] utf8,
                                                             String[] mimes, String[] filePaths);
    private static native void nativeImeKey(int winId, int session, int evdev, int modifiers, int count);
    private static native void nativeImeUpdate(int winId, int session, int delBefore, int delAfter,
                                               byte[] commitUtf8, byte[] preeditUtf8, int preeditCursor);
    private static native int nativeClientPid(int winId);
    private static native boolean nativeDndEnter(int winId, float x, float y, String[] mimes);
    private static native boolean nativeDndMotion(int winId, int timeMs, float x, float y);
    private static native void nativeDndLeave(int winId);
    private static native boolean nativeDndDrop(int winId, float x, float y,
                                                String[] mimes, byte[][] payloads, String[] filePaths);

    private static final Object HUD_LOCK = new Object();
    private static volatile int hudActiveCount = 0;

    public static void acquireHud() {
        int c;
        synchronized (HUD_LOCK) {
            c = ++hudActiveCount;
        }
        if (c == 1 && isRunning()) nativeSetHudEnabled(true);
    }

    public static void releaseHud() {
        int c;
        synchronized (HUD_LOCK) {
            if (hudActiveCount <= 0) return;
            c = --hudActiveCount;
        }
        if (c == 0 && isRunning()) nativeSetHudEnabled(false);
    }

    public static long windowHudStats(int winId) {
        return visibleOnMain() && winId > 0 ? nativeWindowHudStats(winId) : 0L;
    }

    private static native void nativeSetAllowDataControl(boolean allow);
    private static native void nativeSetHudEnabled(boolean enabled);
    private static native long nativeWindowHudStats(int winId);
}
