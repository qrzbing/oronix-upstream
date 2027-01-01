#include "wlbridge_priv.h"
#include "upstream/host.h"

#include "wl_wm_ipc.h"

#ifdef WL_TEST_FAKE_SURFACE_CAST
#define wl_from_surface(env, s) ((void)(env), (ANativeWindow *)(s))
#else
#define wl_from_surface(env, s) ((s) ? ANativeWindow_fromSurface((env), (s)) : NULL)
#endif

/* Serializes GPU init, prepare and finish on either side of the loop.
 * Never acquired under g_lock, g_stream_ctl_lock, or from up_loop. */
static pthread_mutex_t g_lifecycle_lock = PTHREAD_MUTEX_INITIALIZER;
static struct stat g_bound_socket;
/* Serializes stream sink open/close/layout control calls (never acquired under g_lock or by up_loop). */
static pthread_mutex_t g_stream_ctl_lock = PTHREAD_MUTEX_INITIALIZER;
static int64_t g_sink_owner_seq = 0;
static int64_t g_sink_active_token = 0;
static int g_sink_active_mode = -1;
static ANativeWindow *g_desk_cursor_parent_nw = NULL;
static jobject g_desk_cursor_parent_gref = NULL;

/* Only the independent GPU reaper uses this callback after a bounded close.
 * Hand off under g_lock so finish cannot miss a retirement. A late reaper
 * releases its own reference without waiting for another compositor run. */
static void retire_sink_ref(void *opaque) {
    struct sink_ref *ref = opaque;
    pthread_mutex_lock(&g_lock);
    if (g_running == ref->generation) {
        wl_retire_jobject(ref);
        pthread_mutex_unlock(&g_lock);
        return;
    }
    pthread_mutex_unlock(&g_lock);

    JavaVM *vm = ref->vm;
    JNIEnv *env = NULL;
    if ((*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) {
        LOGE("Sink reaper could not attach, deferring surface release");
        wl_retire_jobject(ref);
        return;
    }
    (*env)->DeleteGlobalRef(env, ref->surface);
    (*vm)->DetachCurrentThread(vm);
    free(ref);
}

static int stream_sink_close_ctl_locked(JNIEnv *env, int notify_restore, int max_wait_ms);

/* --- JNI exports: server lifecycle, GPU queries, window/popup surfaces & focus --- */

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_WaylandServer_nativeGpuStatus(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return (wlgpu_available() ? 1 : 0)
         | (wlgpu_has_ubwc() ? 2 : 0)
         | (wlgpu_has_sync_fd() ? 4 : 0)
         | 8
         | ((wlgpu_driver_mode() & 7) << 4)
         | (wlgpu_has_drm_mod() ? (1 << 7) : 0)
         | (wlgpu_has_afbc() ? (1 << 8) : 0)
         | (wlgpu_needs_guest_present_sync() ? (1 << 9) : 0)
         | (wlgpu_has_dmaheap_import() ? (1 << 10) : 0);
}

JNIEXPORT jstring JNICALL
Java_today_honkai_oronix_WaylandServer_nativeGpuError(JNIEnv *env, jclass cls) {
    (void)cls;
    char buf[256];
    wlgpu_copy_last_error(buf, sizeof(buf));
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jstring JNICALL
Java_today_honkai_oronix_WaylandServer_nativeRecentLogs(JNIEnv *env, jclass cls, jint maxLines) {
    (void)cls;
    if (maxLines <= 0) return (*env)->NewStringUTF(env, "");
    int n = (int)maxLines;
    if (n > WL_LOG_RING_CAP) n = WL_LOG_RING_CAP;
    size_t cap = (size_t)n * WL_LOG_LINE_MAX + 1U;
    char *buf = (char *)malloc(cap);
    if (!buf) return (*env)->NewStringUTF(env, "");
    (void)wl_log_format_recent(buf, cap, n);
    jstring ret = (*env)->NewStringUTF(env, buf);
    free(buf);
    return ret;
}

static int copy_jni_path(JNIEnv *env, jstring path, char *out, size_t cap) {
    const char *utf = (*env)->GetStringUTFChars(env, path, NULL);
    if (!utf) return 0;
    size_t len = strlen(utf);
    if (len < cap) memcpy(out, utf, len + 1);
    (*env)->ReleaseStringUTFChars(env, path, utf);
    return len < cap && !(*env)->ExceptionCheck(env);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeInitGpu(JNIEnv *env, jclass cls,
                                                     jstring jDriverPath, jint targetMode) {
    (void)cls;
    char path[1024];
    if (jDriverPath && !copy_jni_path(env, jDriverPath, path, sizeof(path))) return JNI_FALSE;

    pthread_mutex_lock(&g_lifecycle_lock);
    if (g_cls) { /* Still owned until finish, even after a fatal loop exit. */
        pthread_mutex_unlock(&g_lifecycle_lock);
        return JNI_FALSE;
    }

    if (wlgpu_available()) {
        wlgpu_shutdown();
    }
    int ok = wlgpu_init_target(jDriverPath ? path : NULL, (int)targetMode);
    pthread_mutex_unlock(&g_lifecycle_lock);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_today_honkai_oronix_WaylandServer_nativeProbeSystemVulkan(JNIEnv *env, jclass cls) {
    (void)cls;
    char buf[512];
    buf[0] = '\0';
    (void)wlgpu_probe_system_vulkan(buf, sizeof(buf));
    return (*env)->NewStringUTF(env, buf);
}

static int unlink_bound_socket(void) {
    if (!g_sock_path[0]) return 0;
    struct stat current;
    if (lstat(g_sock_path, &current) == 0) {
        if (!S_ISSOCK(g_bound_socket.st_mode) || !S_ISSOCK(current.st_mode) ||
            current.st_dev != g_bound_socket.st_dev || current.st_ino != g_bound_socket.st_ino) return ESTALE;
        if (unlink(g_sock_path) != 0 && errno != ENOENT) return errno;
    } else if (errno != ENOENT) {
        return errno;
    }
    g_sock_path[0] = '\0';
    g_bound_socket = (struct stat){0};
    return 0;
}

/* Java serializes runs and calls finish in finally, including partial preparation. */
JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativePrepare(JNIEnv *env, jclass cls, jstring jPath,
                                                     jint w, jint h, jint mmW, jint mmH,
                                                     jint scale, jint refreshMhz, jlong generation) {
    struct sockaddr_un un = { .sun_family = AF_UNIX };
    if (generation <= 0 || !jPath || !copy_jni_path(env, jPath, un.sun_path, sizeof(un.sun_path)) ||
        !un.sun_path[0]) {
        LOGE("Wayland prepare: invalid generation or path");
        return JNI_FALSE;
    }

    pthread_mutex_lock(&g_lifecycle_lock);
    if (g_cls) goto fail;
    g_cls = (*env)->NewGlobalRef(env, cls);
    if (!g_cls || (*env)->ExceptionCheck(env) || !cb_init_mids(env, g_cls)) goto fail;

    /* Reuse the selected host backend. wl_shm also works without Vulkan. */
    if (!wlgpu_available()) (void)wlgpu_init(NULL);

    g_listen_fd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (g_listen_fd < 0) goto io_error;
    /* A failed finish retains the bound identity. Recheck it on demand before
     * binding again. Do not unlink a replacement at the same path. */
    if (g_sock_path[0]) {
        int error = unlink_bound_socket();
        if (error) { errno = error; goto io_error; }
    } else if (unlink(un.sun_path) != 0 && errno != ENOENT) goto io_error;
    socklen_t len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + strlen(un.sun_path) + 1);
    if (bind(g_listen_fd, (struct sockaddr *)&un, len) != 0) goto io_error;
    /* From bind onwards finish must either verify ownership or report an error. */
    strcpy(g_sock_path, un.sun_path);
    struct stat bound;
    if (lstat(g_sock_path, &bound) != 0) goto io_error;
    g_bound_socket = bound;
    if (!S_ISSOCK(bound.st_mode)) goto fail;
    if (listen(g_listen_fd, 16) != 0) goto io_error;
    int efd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (efd < 0) goto io_error;
    set_wake_fd(efd);

    /* The immutable keymap is a process cache shared across restarts. */
    if (g_keymap_fd < 0) g_keymap_fd = wl_create_keymap_fd_ex(g_sock_path, 1);
    if (g_keymap_fd < 0) goto io_error;
    wlgpu_set_wake_cb(wake_server);
    if (!up_prepare(g_listen_fd, g_wake_fd, g_keymap_fd, g_sock_path,
                    w > 0 ? w : 1920, h > 0 ? h : 1080, mmW > 0 ? mmW : 240, mmH > 0 ? mmH : 150,
                    scale >= 120 ? scale : 120, refreshMhz > 0 ? refreshMhz : 60000)) goto fail;
    pthread_mutex_lock(&g_lock);
    g_running = generation;
    pthread_mutex_unlock(&g_lock);
    pthread_mutex_unlock(&g_lifecycle_lock);
    return JNI_TRUE;

io_error:
    LOGE("Wayland prepare failed: %s", strerror(errno));
fail:
    pthread_mutex_unlock(&g_lifecycle_lock);
    return JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_WaylandServer_nativeLoop(JNIEnv *env, jclass cls) {
    (void)cls;
    return up_loop(env);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeRequestStop(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    g_running = 0;
    pthread_mutex_unlock(&g_lock);
    wake_server();
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_WaylandServer_nativeFinish(JNIEnv *env, jclass cls) {
    (void)cls;
    pthread_mutex_lock(&g_lifecycle_lock);
    pthread_mutex_lock(&g_lock);
    g_running = 0;
    __atomic_store_n(&g_hud_enabled, 0, __ATOMIC_RELEASE);
    pthread_mutex_unlock(&g_lock);

    int error = 0;
    if (g_wake_fd >= 0) {
        wl_wm_ipc_stop();
        up_finish();
        pthread_mutex_lock(&g_stream_ctl_lock);
        /* A stalled compositor frame belongs to the reaper after the usual deadline. */
        (void)stream_sink_close_ctl_locked(env, 0, 150);
        pthread_mutex_unlock(&g_stream_ctl_lock);
        if (wlgpu_available()) wlgpu_wait_idle();
        wlgpu_set_wake_cb(NULL);
        error = set_wake_fd(-1);
    }
    /* The service may have loaded the GPU before prepare. The isolated GPU
     * probe never enters this lifecycle and leaves its HAL loaded until exit. */
    if (wlgpu_available()) wlgpu_shutdown();

    int path_error = unlink_bound_socket();
    if (path_error) error = path_error;
    if (g_listen_fd >= 0) {
        if (close(g_listen_fd) != 0 && !error) error = errno;
        g_listen_fd = -1;
    }
    pthread_mutex_lock(&g_lock);
    cb_reset_on_stop();
    pthread_mutex_unlock(&g_lock);
    wl_drain_retired_jobjects(env);
    if (g_cls) {
        (*env)->DeleteGlobalRef(env, g_cls);
        g_cls = NULL;
    }
    pthread_mutex_unlock(&g_lifecycle_lock);
    if (error) LOGE("Wayland cleanup failed: %s", strerror(error));
    return error;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
    JNIEnv *env, jclass cls, jint winId, jobject jSurface,
    jint dispW, jint dispH, jint virtW, jint virtH, jint scale, jint flags) {
    (void)cls;
    ANativeWindow *nw = wl_from_surface(env, jSurface);
    return up_target(winId, nw, NULL, dispW, dispH, virtW, virtH, scale, flags);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    up_target(winId, NULL, NULL, 0, 0, 0, 0, 0, 0);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDetachSurfaceIfMatch(
    JNIEnv *env, jclass cls, jint winId, jobject expectedSurface) {
    (void)cls;
    ANativeWindow *expected_nw = wl_from_surface(env, expectedSurface);
    if (!expected_nw) return JNI_FALSE;
    return up_target(winId, NULL, expected_nw, 0, 0, 0, 0, 0, 0);
}

/* Layout and close commands are serialized by the sink owner. The service
 * thread releases each target reference after removing its published layers. */
static int stream_sink_close_ctl_locked(JNIEnv *env, int notify_restore, int max_wait_ms) {
    (void)notify_restore;
    if (g_sink_active_token) {
        wl_wm_ipc_request_stop();
        up_post((struct up_cmd){ .type = UP_LAYOUT, .owner = g_sink_active_token });
    }
    g_sink_active_token = 0;
    g_sink_active_mode = -1;
    ANativeWindow *old_cur_nw = g_desk_cursor_parent_nw;
    g_desk_cursor_parent_nw = NULL;
    jobject old_cur_gref = g_desk_cursor_parent_gref;
    g_desk_cursor_parent_gref = NULL;

    pthread_mutex_lock(&g_lock);
    cb_desktop_vsync_ack_locked();
    pthread_mutex_unlock(&g_lock);
    if (old_cur_nw) ANativeWindow_release(old_cur_nw);
    if (old_cur_gref) (*env)->DeleteGlobalRef(env, old_cur_gref);

    void *sync_href = NULL;
    int joined = wlgpu_stream_sink_close_bounded(max_wait_ms, &sync_href);
    if (joined && sync_href) {
        struct sink_ref *ref = sync_href;
        (*env)->DeleteGlobalRef(env, ref->surface);
        free(ref);
    }
    return joined;
}

/* --- Tokenized sink arbitration & Desktop SPI v1 JNI exports --- */

JNIEXPORT jlong JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
    JNIEnv *env, jclass cls, jobject encSurface, jobject cursorParentSurface,
    jint width, jint height, jint fps, jint mode, jlong replaceToken, jlong generation) {
    (void)cls;
    if (!encSurface || width <= 0 || height <= 0 || replaceToken < 0) return (jlong)0;
    if (generation <= 0 || mode != WLGPU_SINK_MODE_DESKTOP) return (jlong)0;
    int32_t target_fps = (fps >= 15 && fps <= 240) ? (int32_t)fps : 60;

    ANativeWindow *enc_nw = wl_from_surface(env, encSurface);
    if (!enc_nw) return (jlong)0;
    ANativeWindow *cur_nw = cursorParentSurface ? wl_from_surface(env, cursorParentSurface) : NULL;

    struct sink_ref *ref = NULL;
    jobject cur_gref = NULL;
    pthread_mutex_lock(&g_stream_ctl_lock);
    pthread_mutex_lock(&g_lock);
    int current = g_running == generation && !cb_fatal_locked();
    pthread_mutex_unlock(&g_lock);
    if (!current || g_sink_active_token != replaceToken) goto fail;

    ref = calloc(1, sizeof(*ref));
    if (!ref || (*env)->GetJavaVM(env, &ref->vm) != JNI_OK || !ref->vm) goto fail;
    ref->generation = generation;
    ref->surface = (*env)->NewGlobalRef(env, encSurface);
    if (!ref->surface || (*env)->ExceptionCheck(env)) goto fail;
    if (cur_nw) {
        cur_gref = (*env)->NewGlobalRef(env, cursorParentSurface);
        if (!cur_gref || (*env)->ExceptionCheck(env)) goto fail;
    }
    if (replaceToken) (void)stream_sink_close_ctl_locked(env, 0, 150);
    if (!wlgpu_stream_sink_open_ex(enc_nw, width, height, target_fps, mode,
                                   ref, retire_sink_ref, wl_desktop_expand_scene_cb, NULL)) goto fail;
    ANativeWindow_release(enc_nw);

    int64_t tok = ++g_sink_owner_seq;
    g_sink_active_token = tok;
    g_sink_active_mode = (int)mode;
    g_desk_cursor_parent_nw = cur_nw;
    g_desk_cursor_parent_gref = cur_gref;
    pthread_mutex_unlock(&g_stream_ctl_lock);
    return (jlong)tok;

fail:
    pthread_mutex_unlock(&g_stream_ctl_lock);
    if (ref && ref->surface) (*env)->DeleteGlobalRef(env, ref->surface);
    free(ref);
    if (cur_gref) (*env)->DeleteGlobalRef(env, cur_gref);
    if (cur_nw) ANativeWindow_release(cur_nw);
    ANativeWindow_release(enc_nw);
    return 0;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
    JNIEnv *env, jclass cls, jlong ownerToken, jboolean notifyRestore, jint maxWaitMs) {
    (void)cls;
    if (ownerToken <= 0) return JNI_FALSE;
    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token == 0 || g_sink_active_token != (int64_t)ownerToken) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return JNI_FALSE;
    }
    int joined = stream_sink_close_ctl_locked(env, notifyRestore ? 1 : 0, (int)maxWaitMs);
    pthread_mutex_unlock(&g_stream_ctl_lock);
    return joined ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDesktopResizeSink(
    JNIEnv *env, jclass cls, jlong ownerToken, jint width, jint height) {
    (void)env; (void)cls;
    if (ownerToken <= 0 || width <= 0 || height <= 0) return JNI_FALSE;
    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token == 0 || g_sink_active_token != (int64_t)ownerToken ||
        g_sink_active_mode != WLGPU_SINK_MODE_DESKTOP) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return JNI_FALSE;
    }
    int ok = wlgpu_desktop_resize_sink((int32_t)width, (int32_t)height);
    pthread_mutex_unlock(&g_stream_ctl_lock);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDesktopSetPaused(
    JNIEnv *env, jclass cls, jlong ownerToken, jboolean paused) {
    (void)env; (void)cls;
    if (ownerToken <= 0) return;
    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token != 0 && g_sink_active_token == (int64_t)ownerToken &&
        g_sink_active_mode == WLGPU_SINK_MODE_DESKTOP) {
        wlgpu_desktop_set_paused(paused ? 1 : 0);
    }
    pthread_mutex_unlock(&g_stream_ctl_lock);
}

int wl_desktop_set_windows_c(int64_t owner_token,
                             const int32_t *win_ids, const int32_t *log_sizes,
                             const int32_t *scales120, const uint32_t *wm_flags,
                             const int32_t *culled_arr, int count, float refresh_hz) {
    if (owner_token <= 0 || count < 0 || count > WLGPU_DESKTOP_MAX_WINS) return 0;
    if (count > 0 && (!win_ids || !log_sizes || !scales120 || !wm_flags || !culled_arr)) return 0;

    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token == 0 || g_sink_active_token != owner_token ||
        g_sink_active_mode != WLGPU_SINK_MODE_DESKTOP) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return 0;
    }
    ANativeWindow *enc_nw = NULL;
    int32_t sink_w = 0, sink_h = 0, sink_fps = 60;
    if (!wlgpu_stream_sink_info(&enc_nw, &sink_w, &sink_h, &sink_fps) || !enc_nw) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return 0;
    }
    float eff_hz = (refresh_hz >= 24.0f && refresh_hz <= 480.0f) ? refresh_hz : (float)sink_fps;

    struct up_layout *layout = calloc(1, sizeof(*layout) + count * sizeof(*layout->items));
    if (!layout) { pthread_mutex_unlock(&g_stream_ctl_lock); return 0; }
    layout->count = count;
    layout->hz = eff_hz;
    ANativeWindow_acquire(enc_nw);
    layout->target = enc_nw;
    for (int k = 0; k < count; ++k) {
        int scale = scales120[k] > 0 ? scales120[k] : 120;
        int w = log_sizes[2*k], h = log_sizes[2*k+1];
        layout->items[k] = (struct up_layout_item){
            .id = win_ids[k], .scale = scale,
            .w = w > 0 ? w : phys_to_log(sink_w, scale),
            .h = h > 0 ? h : phys_to_log(sink_h, scale),
            .states = wm_flags[k] | (culled_arr[k] ? WL_DESK_STATE_CULLED : 0),
        };
    }
    bool queued = up_post((struct up_cmd){ .type = UP_LAYOUT, .owner = owner_token, .layout = layout });
    pthread_mutex_unlock(&g_stream_ctl_lock);
    return queued;
}

int wl_desktop_submit_scene_c(int64_t owner_token,
                              const int32_t *ints, const float *floats,
                              int layer_count, uint32_t clear_argb, uint32_t layout_epoch) {
    if (owner_token <= 0 || layer_count < 0 || layer_count > WLGPU_SCENE_MAX_INPUT_LAYERS) {
        return 0;
    }
    if (layer_count > 0 && (!ints || !floats)) return 0;

    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token == 0 || g_sink_active_token != owner_token ||
        g_sink_active_mode != WLGPU_SINK_MODE_DESKTOP) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return 0;
    }
    int ok = wlgpu_desktop_submit_scene(ints, floats, layer_count, clear_argb, layout_epoch);
    pthread_mutex_unlock(&g_stream_ctl_lock);
    return ok;
}

int wl_desktop_upload_overlay_c(int64_t owner_token, int32_t tex_id,
                                int32_t width, int32_t height,
                                int32_t dirty_x, int32_t dirty_y,
                                int32_t dirty_w, int32_t dirty_h,
                                const uint8_t *rgba_base, size_t buf_cap,
                                size_t byte_offset, int32_t stride_bytes) {
    if (owner_token <= 0 || !rgba_base || buf_cap == 0 || stride_bytes <= 0) return 0;
    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token == 0 || g_sink_active_token != owner_token ||
        g_sink_active_mode != WLGPU_SINK_MODE_DESKTOP) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return 0;
    }
    int ok = wlgpu_desktop_upload_overlay(tex_id, width, height,
                                          dirty_x, dirty_y, dirty_w, dirty_h,
                                          rgba_base, buf_cap, byte_offset, stride_bytes);
    pthread_mutex_unlock(&g_stream_ctl_lock);
    return ok;
}

void wl_desktop_free_overlay_c(int64_t owner_token, int32_t tex_id) {
    if (owner_token <= 0) return;
    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token != 0 && g_sink_active_token == owner_token &&
        g_sink_active_mode == WLGPU_SINK_MODE_DESKTOP) {
        wlgpu_desktop_free_overlay(tex_id);
    }
    pthread_mutex_unlock(&g_stream_ctl_lock);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDesktopSetWindows(
    JNIEnv *env, jclass cls, jlong ownerToken,
    jintArray jWinIds, jintArray jLogicalSizes, jintArray jScales120,
    jintArray jWmStateFlags, jintArray jCulled, jint count, jfloat refreshHz) {
    (void)cls;
    if (ownerToken <= 0 || count < 0 || count > WLGPU_DESKTOP_MAX_WINS) return;

    jint win_ids[WLGPU_DESKTOP_MAX_WINS];
    jint log_sizes[WLGPU_DESKTOP_MAX_WINS * 2];
    jint scales120[WLGPU_DESKTOP_MAX_WINS];
    jint wm_flags[WLGPU_DESKTOP_MAX_WINS];
    jint culled_arr[WLGPU_DESKTOP_MAX_WINS];
    if (count > 0) {
        if (!jWinIds || !jLogicalSizes || !jScales120 || !jWmStateFlags || !jCulled) return;
        if ((*env)->GetArrayLength(env, jWinIds) < count ||
            (*env)->GetArrayLength(env, jLogicalSizes) < 2 * count ||
            (*env)->GetArrayLength(env, jScales120) < count ||
            (*env)->GetArrayLength(env, jWmStateFlags) < count ||
            (*env)->GetArrayLength(env, jCulled) < count) {
            return;
        }
        (*env)->GetIntArrayRegion(env, jWinIds, 0, count, win_ids);
        (*env)->GetIntArrayRegion(env, jLogicalSizes, 0, 2 * count, log_sizes);
        (*env)->GetIntArrayRegion(env, jScales120, 0, count, scales120);
        (*env)->GetIntArrayRegion(env, jWmStateFlags, 0, count, wm_flags);
        (*env)->GetIntArrayRegion(env, jCulled, 0, count, culled_arr);
    }

    (void)wl_desktop_set_windows_c((int64_t)ownerToken,
                                   (const int32_t *)win_ids, (const int32_t *)log_sizes,
                                   (const int32_t *)scales120, (const uint32_t *)wm_flags,
                                   (const int32_t *)culled_arr, (int)count, (float)refreshHz);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDesktopSubmitScene(
    JNIEnv *env, jclass cls, jlong ownerToken,
    jintArray jIntData, jfloatArray jFloatData,
    jint layerCount, jint clearColorArgb, jint layoutEpoch) {
    (void)cls;
    if (ownerToken <= 0 || layerCount < 0 || layerCount > WLGPU_SCENE_MAX_INPUT_LAYERS) {
        return JNI_FALSE;
    }

    int32_t ints[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_INT_STRIDE];
    float   floats[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_FLOAT_STRIDE];
    if (layerCount > 0) {
        jsize need_i = (jsize)layerCount * WLGPU_SCENE_INT_STRIDE;
        jsize need_f = (jsize)layerCount * WLGPU_SCENE_FLOAT_STRIDE;
        if (!jIntData || !jFloatData ||
            (*env)->GetArrayLength(env, jIntData) < need_i ||
            (*env)->GetArrayLength(env, jFloatData) < need_f) {
            return JNI_FALSE;
        }
        (*env)->GetIntArrayRegion(env, jIntData, 0, need_i, (jint *)ints);
        (*env)->GetFloatArrayRegion(env, jFloatData, 0, need_f, (jfloat *)floats);
    }

    return wl_desktop_submit_scene_c((int64_t)ownerToken, ints, floats, (int)layerCount,
                                     (uint32_t)clearColorArgb, (uint32_t)layoutEpoch)
           ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
    JNIEnv *env, jclass cls, jlong ownerToken, jint texId, jint width, jint height,
    jint dirtyX, jint dirtyY, jint dirtyW, jint dirtyH,
    jobject rgbaDirectBuf, jint byteOffset, jint strideBytes) {
    (void)cls;
    if (ownerToken <= 0 || !rgbaDirectBuf || byteOffset < 0 || strideBytes <= 0) {
        return JNI_FALSE;
    }
    void *ptr = (*env)->GetDirectBufferAddress(env, rgbaDirectBuf);
    jlong cap = (*env)->GetDirectBufferCapacity(env, rgbaDirectBuf);
    if (!ptr || cap <= 0) return JNI_FALSE;

    return wl_desktop_upload_overlay_c((int64_t)ownerToken, (int32_t)texId,
                                       (int32_t)width, (int32_t)height,
                                       (int32_t)dirtyX, (int32_t)dirtyY,
                                       (int32_t)dirtyW, (int32_t)dirtyH,
                                       (const uint8_t *)ptr, (size_t)cap,
                                       (size_t)byteOffset, (int32_t)strideBytes)
           ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDesktopFreeOverlay(
    JNIEnv *env, jclass cls, jlong ownerToken, jint texId) {
    (void)env; (void)cls;
    wl_desktop_free_overlay_c((int64_t)ownerToken, (int32_t)texId);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_desktopImeViewport(
    JNIEnv *env, jclass cls, jlong owner, jint target, jint bottom, jint margin, jint session, jlong tapTimeMs) {
    (void)env; (void)cls;
    if (owner <= 0 || bottom < 0 || margin < 0) return;
    up_post((struct up_cmd){ .type = UP_DESKTOP_IME,
        .ime = { .owner = owner, .target = target, .bottom = bottom, .margin = margin,
                 .tap_session = (uint32_t)session, .tap_time_ms = tapTimeMs } });
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDesktopVsync(
    JNIEnv *env, jclass cls, jlong ownerToken, jlong frameTimeNanos) {
    (void)env; (void)cls;
    if (ownerToken <= 0) return;
    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token == 0 || g_sink_active_token != (int64_t)ownerToken ||
        g_sink_active_mode != WLGPU_SINK_MODE_DESKTOP) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return;
    }
    /* When an external WM is idle (not animating), re-composite its cached scene on VSync
     * whenever any Wayland window/subsurface/popup updated its staged AHB or layer tree. */
    if (!wl_wm_ipc_wants_vsync()) {
        (void)wlgpu_desktop_recomposite_if_dirty();
    }
    pthread_mutex_lock(&g_lock);
    cb_desktop_vsync_ack_locked();
    pthread_mutex_unlock(&g_lock);
    up_post((struct up_cmd){ .type = UP_DESKTOP_FRAME, .owner = ownerToken, .ns = frameTimeNanos });
    pthread_mutex_unlock(&g_stream_ctl_lock);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDesktopUpdateCursor(
    JNIEnv *env, jclass cls, jlong ownerToken, jint targetWinId,
    jfloat canvasXPx, jfloat canvasYPx, jint cursorShape, jboolean visible) {
    (void)env; (void)cls;
    if (ownerToken <= 0) return;

    ANativeWindow *cur_nw = NULL;
    pthread_mutex_lock(&g_stream_ctl_lock);
    if (g_sink_active_token == 0 || g_sink_active_token != (int64_t)ownerToken ||
        g_sink_active_mode != WLGPU_SINK_MODE_DESKTOP) {
        pthread_mutex_unlock(&g_stream_ctl_lock);
        return;
    }
    if (g_desk_cursor_parent_nw) {
        cur_nw = g_desk_cursor_parent_nw;
        ANativeWindow_acquire(cur_nw);
    }
    up_post((struct up_cmd){ .type = UP_DESKTOP_CURSOR, .owner = ownerToken,
        .cursor = { cur_nw, targetWinId, cursorShape, visible, canvasXPx, canvasYPx } });
    pthread_mutex_unlock(&g_stream_ctl_lock);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeUpdateDisplayInfo(
    JNIEnv *env, jclass cls, jint w, jint h, jint mmW, jint mmH,
    jint scale120, jint refreshMhz) {
    (void)env; (void)cls;
    if (w <= 0 || h <= 0) return;
    up_post((struct up_cmd){ .type = UP_OUTPUT, .width = w, .height = h,
        .logical_w = mmW > 0 ? mmW : 240, .logical_h = mmH > 0 ? mmH : 150,
        .scale = scale120 >= 120 ? scale120 : 120, .refresh = refreshMhz > 0 ? refreshMhz : 60000 });
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDismissPopups(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    return up_dismiss(winId);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetFocus(JNIEnv *env, jclass cls, jint winId, jboolean focused) {
    (void)env; (void)cls;
    up_post((struct up_cmd){ .id = winId, .type = UP_FOCUS, .a = focused });
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetWindowRefreshRate(JNIEnv *env, jclass cls,
                                                                  jint winId, jfloat refreshHz) {
    (void)env; (void)cls;
    up_post((struct up_cmd){ .id = winId, .type = UP_HZ, .x = refreshHz });
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeRequestClose(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    up_post((struct up_cmd){ .id = winId, .type = UP_CLOSE });
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeVsync(JNIEnv *env, jclass cls, jint winId, jlong frameTimeNanos) {
    (void)env; (void)cls;
    up_post((struct up_cmd){ .id = winId, .type = UP_VSYNC, .ns = frameTimeNanos });
}

JNIEXPORT jint JNICALL
Java_today_honkai_oronix_WaylandServer_nativeClientPid(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    return up_query(winId, UP_PID);
}

/* --- External Desktop WM v1 (oronix-wm-v1) thin JNI bindings --- */

int wl_desktop_sink_current(int64_t owner_token) {
    pthread_mutex_lock(&g_stream_ctl_lock);
    pthread_mutex_lock(&g_lock);
    int current = g_running && !cb_fatal_locked() && owner_token > 0 &&
                  g_sink_active_token == owner_token;
    pthread_mutex_unlock(&g_lock);
    pthread_mutex_unlock(&g_stream_ctl_lock);
    return current;
}

static void jni_wm_on_client_state(int64_t owner, int connected, const char *name) {
    queue_cb_wm(CB_WM_CLIENT_STATE, owner, connected, 0, name);
}

static void jni_wm_on_focused_win(int64_t owner, int win_id) {
    queue_cb_wm(CB_WM_FOCUSED_WIN, owner, win_id, 0, NULL);
}

static void jni_wm_on_win_action(int64_t owner, int win_id, int action) {
    queue_cb_wm(CB_WM_WIN_ACTION, owner, win_id, action, NULL);
}

static void jni_wm_on_host_action(int64_t owner, int action, uint32_t arg) {
    queue_cb_wm(CB_WM_HOST_ACTION, owner, action, (int32_t)arg, NULL);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcStart(
    JNIEnv *env, jclass cls, jlong ownerToken, jstring jSockPath,
    jint canvasW, jint canvasH, jint densityDpi, jint refreshMhz,
    jint safeL, jint safeT, jint safeR, jint safeB, jint imeBottom, jint flags) {
    (void)cls;
    if (ownerToken <= 0 || !jSockPath) return JNI_FALSE;
    char sock_buf[sizeof(((struct sockaddr_un *)0)->sun_path)];
    if (!copy_jni_path(env, jSockPath, sock_buf, sizeof(sock_buf)) || !sock_buf[0]) return JNI_FALSE;

    struct orwm_h2c_hello hello = {
        .magic       = ORWM_MAGIC,
        .proto_ver   = ORWM_PROTO_VER,
        .canvas_w    = canvasW > 0 ? (uint32_t)canvasW : 0U,
        .canvas_h    = canvasH > 0 ? (uint32_t)canvasH : 0U,
        .density_dpi = densityDpi > 0 ? (uint32_t)densityDpi : 160U,
        .refresh_mhz = refreshMhz > 0 ? (uint32_t)refreshMhz : 60000U,
        .safe_l      = safeL > 0 ? (uint32_t)safeL : 0U,
        .safe_t      = safeT > 0 ? (uint32_t)safeT : 0U,
        .safe_r      = safeR > 0 ? (uint32_t)safeR : 0U,
        .safe_b      = safeB > 0 ? (uint32_t)safeB : 0U,
        .ime_bottom  = imeBottom > 0 ? (uint32_t)imeBottom : 0U,
        .flags       = (uint32_t)flags,
    };
    struct wl_wm_ipc_cbs cbs = {
        .on_client_state        = jni_wm_on_client_state,
        .on_focused_win_changed = jni_wm_on_focused_win,
        .on_win_action          = jni_wm_on_win_action,
        .on_host_action         = jni_wm_on_host_action,
    };
    return wl_wm_ipc_start((uint64_t)ownerToken, sock_buf, &hello, &cbs) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcStop(JNIEnv *env, jclass cls, jlong ownerToken) {
    (void)env; (void)cls;
    wl_wm_ipc_stop_owner(ownerToken);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcIsConnected(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return wl_wm_ipc_is_connected() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcWantsVsync(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return wl_wm_ipc_wants_vsync() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendOutput(
    JNIEnv *env, jclass cls,
    jint canvasW, jint canvasH, jint densityDpi, jint refreshMhz,
    jint safeL, jint safeT, jint safeR, jint safeB, jint imeBottom, jint flags) {
    (void)env; (void)cls;
    struct orwm_h2c_output out = {
        .canvas_w    = canvasW > 0 ? (uint32_t)canvasW : 0U,
        .canvas_h    = canvasH > 0 ? (uint32_t)canvasH : 0U,
        .density_dpi = densityDpi > 0 ? (uint32_t)densityDpi : 160U,
        .refresh_mhz = refreshMhz > 0 ? (uint32_t)refreshMhz : 60000U,
        .safe_l      = safeL > 0 ? (uint32_t)safeL : 0U,
        .safe_t      = safeT > 0 ? (uint32_t)safeT : 0U,
        .safe_r      = safeR > 0 ? (uint32_t)safeR : 0U,
        .safe_b      = safeB > 0 ? (uint32_t)safeB : 0U,
        .ime_bottom  = imeBottom > 0 ? (uint32_t)imeBottom : 0U,
        .flags       = (uint32_t)flags,
    };
    wl_wm_ipc_send_output(&out);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendWinMeta(
    JNIEnv *env, jclass cls, jboolean isUpdate, jint winId, jint parentId,
    jint clientW, jint clientH, jint flags, jstring jTitle, jstring jAppId) {
    (void)cls;
    const char *title = jTitle ? (*env)->GetStringUTFChars(env, jTitle, NULL) : NULL;
    const char *app_id = jAppId ? (*env)->GetStringUTFChars(env, jAppId, NULL) : NULL;
    wl_wm_ipc_send_win_meta(isUpdate ? 1 : 0, (uint32_t)winId, (uint32_t)parentId,
                            (int32_t)clientW, (int32_t)clientH, (uint32_t)flags,
                            title ? title : "", app_id ? app_id : "");
    // MAIN opens each window after instance filtering, including on reconnect.
    // Follow WIN_OPEN with current client requests, never WM-granted states.
    if (!isUpdate) {
        int requested = up_query(winId, UP_REQUESTED);
        if (requested & WL_DESK_STATE_MAXIMIZED)
            wl_wm_ipc_send_win_req(winId, WL_TOPLEVEL_REQ_SET_MAXIMIZED, 0, 0);
        if (requested & WL_DESK_STATE_FULLSCREEN)
            wl_wm_ipc_send_win_req(winId, WL_TOPLEVEL_REQ_SET_FULLSCREEN, 0, 0);
    }
    if (title) (*env)->ReleaseStringUTFChars(env, jTitle, title);
    if (app_id) (*env)->ReleaseStringUTFChars(env, jAppId, app_id);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendWinClose(
    JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    wl_wm_ipc_send_win_close((uint32_t)winId);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendWinReq(
    JNIEnv *env, jclass cls, jint winId, jint reqKind, jint arg0, jint arg1) {
    (void)env; (void)cls;
    wl_wm_ipc_send_win_req((uint32_t)winId, (uint32_t)reqKind, (uint32_t)arg0, (uint32_t)arg1);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendVsync(
    JNIEnv *env, jclass cls, jlong nowNs) {
    (void)env; (void)cls;
    wl_wm_ipc_send_vsync((uint64_t)nowNs);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendKey(
    JNIEnv *env, jclass cls, jint timeMs, jint evdevKey, jint state,
    jint modsDepressed, jint modsLocked) {
    (void)env; (void)cls;
    wl_wm_ipc_send_key((uint32_t)timeMs, (uint32_t)evdevKey, (uint32_t)state,
                       (uint32_t)modsDepressed, (uint32_t)modsLocked);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendBack(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    wl_wm_ipc_send_back();
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcDispatchTouch(
    JNIEnv *env, jclass cls, jint action, jint timeMs, jint activeId, jint count,
    jintArray jPointerIds, jfloatArray jXs, jfloatArray jYs) {
    (void)cls;
    if (count < 0) return JNI_FALSE;
    if (count > (jint)ORWM_MAX_TOUCH) count = (jint)ORWM_MAX_TOUCH;
    struct orwm_touch_pt pts[ORWM_MAX_TOUCH];
    if (count > 0) {
        if (!jPointerIds || !jXs || !jYs ||
            (*env)->GetArrayLength(env, jPointerIds) < count ||
            (*env)->GetArrayLength(env, jXs) < count ||
            (*env)->GetArrayLength(env, jYs) < count) {
            return JNI_FALSE;
        }
        jint ids[ORWM_MAX_TOUCH];
        jfloat xs[ORWM_MAX_TOUCH], ys[ORWM_MAX_TOUCH];
        (*env)->GetIntArrayRegion(env, jPointerIds, 0, count, ids);
        (*env)->GetFloatArrayRegion(env, jXs, 0, count, xs);
        (*env)->GetFloatArrayRegion(env, jYs, 0, count, ys);
        for (jint i = 0; i < count; i++) {
            pts[i].id = (uint32_t)ids[i];
            pts[i].x = xs[i];
            pts[i].y = ys[i];
        }
    }
    return wl_wm_ipc_dispatch_touch((uint32_t)action, (uint32_t)timeMs,
                                    (uint32_t)activeId, (uint32_t)count, pts)
           ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWmIpcDispatchPointer(
    JNIEnv *env, jclass cls, jint kind, jint timeMs, jfloat x, jfloat y, jint arg) {
    (void)env; (void)cls;
    return wl_wm_ipc_dispatch_pointer((uint32_t)kind, (uint32_t)timeMs,
                                      (float)x, (float)y, (int32_t)arg)
           ? JNI_TRUE : JNI_FALSE;
}
