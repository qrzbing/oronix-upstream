/*
 * Shared host-side Wayland test harness for wlroots-backed libwlbridge.so suites.
 *
 * Provides:
 *   - Configurable, hookable wlgpu_* mock backend (lock-ordering assertions,
 *     leak counters, call logs, Desktop compositor/reaper mocks, and hooks).
 *   - Shared mock JNIEnv, callback recording hooks, and host server thread lifecycle.
 *   - Host window geometry and memfd helpers.
 */
#ifndef ORONIX_WL_TEST_HARNESS_H
#define ORONIX_WL_TEST_HARNESS_H

#include "wlbridge_priv.h"
#include "wl_jni_exports.h"
#include <stdarg.h>
#include <stdbool.h>

static inline uint64_t wl_test_now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static inline uint64_t wl_test_now_us(void) {
    return wl_test_now_ns() / 1000ULL;
}

static inline uint32_t wl_test_now_ms(void) {
    return (uint32_t)(wl_test_now_ns() / 1000000ULL);
}

/* ============================================================================
 * 1. Mock wlgpu backend (struct wlgpu_buf / struct wlgpu_win + hooks)
 * ============================================================================ */

struct wlgpu_buf {
    int magic;
    int fd;
    uint32_t w, h;
    int opaque;
};

struct wlgpu_win {
    int refs;
    pthread_mutex_t op_lock;
    pthread_mutex_t lock;
    uint32_t detach_gen;
    int destroyed;
    int stream_culled;
};

struct wl_test_gpu_call {
    ANativeWindow *nw;
    int32_t dx, dy, dw, dh;
    int visible;
    uint32_t w_px, first_px;
};

struct wl_test_gpu_ops {
    /* Invoked inside wlgpu_present_rect_try() while holding gw->op_lock
     * (after detach_gen/destroyed check). Return value becomes the present rc. */
    int (*on_present_rect_try)(struct wlgpu_win *gw, uint32_t expected_gen, int *out_done_fd);

    /* Invoked inside wlgpu_present_shm() while holding gw->op_lock
     * (after detach_gen/destroyed check). Return value becomes the present rc. */
    int (*on_present_shm)(struct wlgpu_win *gw, uint32_t expected_gen,
                          const uint8_t *src_base, uint32_t src_stride,
                          uint32_t bw, uint32_t bh, int opaque);

    /* Hook invoked inside mock Desktop wl-comp while rendering a frame (used for bounded-close ANR test). */
    void (*on_desk_comp_frame)(uint64_t frame_seq);
};

struct wl_test_gpu_state {
    /* Capabilities & default return codes */
    int available;
    int has_ubwc, sync_fd_flags;
    int driver_mode;          /* returned by wlgpu_driver_mode() when available != 0 */
    int has_drm_mod;          /* returned by wlgpu_has_drm_mod() when available != 0 */
    int present_shm_rc;
    int present_rgba_rc;

    /* Strict lock-ordering assertions */
    int check_glock_unlocked;

    /* Live object leak counters (atomic; preserved across wl_test_gpu_reset) */
    int live_gws;
    int live_gbufs;
    int live_grefs;

    /* Call counters (atomic) */
    int cnt_shutdown;
    int cnt_import;
    int cnt_free_dmabuf;
    int cnt_present_try;
    int cnt_present_shm;
    int cnt_present_rgba;
    int cnt_cursor_move;
    int cnt_destroy;
    int sink_open_fail;
    char last_jni_str[512];

    /* Shared mock stream sink state */
    int sink_open;
    ANativeWindow *sink_nw;
    int32_t sink_w, sink_h, sink_fps;

    /* Mock Desktop compositor & anti-ANR reaper observability */
    int sink_mode;
    void (*wake_cb)(void);
    int desk_comp_wake_count;
    int desk_comp_frame_count;
    int cnt_sink_reaper_handoff;
    int cnt_sink_reaper_done;
    int cnt_reaper_attach;
    int cnt_reaper_detach;
    int desk_resize_count;
    int32_t desk_last_resize_w, desk_last_resize_h;
    int desk_last_nlayers;
    struct wlgpu_comp_layer desk_last_layers[WLGPU_STREAM_MAX_LAYERS];
    int desk_submit_count;
    int desk_last_submit_ncmds;
    uint32_t desk_last_submit_clear_argb;
    uint32_t desk_last_submit_epoch;
    int32_t desk_last_submit_ints[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_INT_STRIDE];
    float   desk_last_submit_floats[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_FLOAT_STRIDE];
    size_t desk_overlay_total_bytes;
    int desk_overlay_active_slots;
    int desk_overlay_upload_count;
    int32_t desk_last_ov_dx, desk_last_ov_dy, desk_last_ov_dw, desk_last_ov_dh;
    uint32_t desk_last_ov_first_px;
    int desk_soft_cursor_vis;

    /* Last recorded call parameters */
    struct wl_test_gpu_call last_shm;
    struct wl_test_gpu_call last_rgba;
    struct wl_test_gpu_call last_move;

    /* Per-test hook table */
    struct wl_test_gpu_ops ops;
};

extern struct wl_test_gpu_state g_wl_gpu;

/* Assert g_lock is NOT currently held by any thread (aborts on violation). */
void wl_test_assert_glock_unlocked(const char *where);

/* Reset GPU mock config, counters, last calls and hooks to minimal defaults
 * (available=0, present_*_rc=0). Preserves live_gws/live_gbufs/live_grefs leak counters. */
void wl_test_gpu_reset(void);

void wl_test_gpu_enable_mock(int check_glock_unlocked);

/* Wait until mock Desktop wl-comp finishes at least target_frames (returns 1 if reached within timeout_ms). */
int wl_test_wait_desk_frames(int target_frames, int timeout_ms);

/* Wait until mock wl-sink-reaper finishes all handed-off contexts (returns 1 if drained within timeout_ms). */
int wl_test_wait_reaper_done(int target_done, int timeout_ms);

/* ============================================================================
 * 2. Shared Mock JNIEnv, Desktop/WM JNI exports, and server lifecycle
 * ============================================================================ */

struct wl_test_float_array {
    jsize len;
    jfloat data[4];
};

struct wl_test_int_array {
    jsize len;
    jint data[MAX_WINS * 4];
};

struct wl_test_scene_int_array {
    jsize len;
    jint data[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_INT_STRIDE];
};

struct wl_test_scene_float_array {
    jsize len;
    jfloat data[WLGPU_SCENE_MAX_INPUT_LAYERS * WLGPU_SCENE_FLOAT_STRIDE];
};

struct wl_test_direct_buf {
    void *addr;
    jlong cap;
};

struct wl_test_long_array {
    jsize len;
    jlong data[4];
};

struct wl_test_byte_array {
    jsize len;
    const uint8_t *data;
};

/* Desktop & WM JNI exports (supplementing app/test/wl_jni_exports.h) */
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
    JNIEnv *, jclass, jlong, jboolean, jint);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeDesktopResizeSink(
    JNIEnv *, jclass, jlong, jint, jint);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeDesktopSetPaused(
    JNIEnv *, jclass, jlong, jboolean);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeDesktopSetWindows(
    JNIEnv *, jclass, jlong, jintArray, jintArray, jintArray, jintArray, jintArray, jint, jfloat);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeDesktopSubmitScene(
    JNIEnv *, jclass, jlong, jintArray, jfloatArray, jint, jint, jint);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
    JNIEnv *, jclass, jlong, jint, jint, jint, jint, jint, jint, jint, jobject, jint, jint);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeDesktopFreeOverlay(
    JNIEnv *, jclass, jlong, jint);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeDesktopVsync(
    JNIEnv *, jclass, jlong, jlong);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_desktopImeViewport(
    JNIEnv *, jclass, jlong, jint, jint, jint, jint, jlong);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_desktopDropPoint(
    JNIEnv *, jclass, jlong, jint, jfloat, jfloat, jfloatArray);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeDesktopUpdateCursor(
    JNIEnv *, jclass, jlong, jint, jfloat, jfloat, jint, jboolean);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeSetAllowDataControl(
    JNIEnv *, jclass, jboolean);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcIsConnected(
    JNIEnv *, jclass);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcWantsVsync(
    JNIEnv *, jclass);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendOutput(
    JNIEnv *, jclass, jint, jint, jint, jint, jint, jint, jint, jint, jint, jint);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendWinMeta(
    JNIEnv *, jclass, jboolean, jint, jint, jint, jint, jint, jstring, jstring);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendWinClose(
    JNIEnv *, jclass, jint);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendWinReq(
    JNIEnv *, jclass, jint, jint, jint, jint);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendVsync(
    JNIEnv *, jclass, jlong);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendKey(
    JNIEnv *, jclass, jint, jint, jint, jint, jint);
JNIEXPORT void JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendBack(
    JNIEnv *, jclass);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcDispatchTouch(
    JNIEnv *, jclass, jint, jint, jint, jint, jintArray, jfloatArray, jfloatArray);
JNIEXPORT jboolean JNICALL Java_today_honkai_oronix_WaylandServer_nativeWmIpcDispatchPointer(
    JNIEnv *, jclass, jint, jint, jfloat, jfloat, jint);

struct wlr_xdg_surface;
struct wl_test_jni_hooks {
    jmethodID (*get_static_mid)(JNIEnv *env, jclass cls, const char *name, const char *sig);
    void (*call_static_void)(JNIEnv *env, jclass cls, jmethodID mid, va_list ap);
    /* Borrowed on the service thread after dispatch. NULL retires the window. */
    void (*window)(int id, struct wlr_xdg_surface *base);
};

extern JNIEnv g_wl_jni_env;

void wl_test_jni_reset(void);
void wl_test_jni_set_hooks(const struct wl_test_jni_hooks *hooks);

/* The host thread owns prepare/loop/finish. Join after a fatal error or stop explicitly. */
jboolean wl_test_server_start(JNIEnv *env, jclass cls, jstring path, jint w, jint h,
                              jint mm_w, jint mm_h, jint scale, jint refresh_mhz);
jlong wl_test_server_generation(void);
int wl_test_server_stop(void);

void wl_test_set_window_stage(int id, int x, int y, int canvas_w, int canvas_h);

int wl_test_make_memfd(const char *name, size_t sz, uint32_t fill_px);

#endif /* ORONIX_WL_TEST_HARNESS_H */
