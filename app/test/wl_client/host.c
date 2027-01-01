/* Production listener and server loop, with only Android and the GPU stubbed.
 * Keep the compositor's private protocol types out of the client translation unit. */
#include "wl_test_harness.h"
#include "host.h"
#include "upstream/host.h"
#include "oronix_wm_proto.h"
#include <assert.h>
#include <semaphore.h>
#include <sys/eventfd.h>

static struct {
    char dir[64], path[96];
    ANativeWindow target;
    sem_t opened, closed, editor, popup, damage;
    int popups[4], npopups;
    struct ime_snapshot ime;
    char text[16];
    int text_len;
    jlong token;
    int id, truncate_fd, dma_fence, decorations;
} host;

static void event(JNIEnv *env, jclass cls, jmethodID mid, va_list ap) {
    (void)cls;
    if (mid == g_mid_open) {
        assert(!host.id);
        host.id = va_arg(ap, jint);
        (void)va_arg(ap, jstring);
        (void)va_arg(ap, jstring);
        assert(host.id > 0 && va_arg(ap, jint) == getpid());
        assert(sem_post(&host.opened) == 0);
    } else if (mid == g_mid_deco_mode) {
        assert(va_arg(ap, jint) == host.id);
        int bound = va_arg(ap, jint);
        assert(bound == (host.decorations == 0));
        host.decorations++;
        (void)va_arg(ap, jint);
        assert((unsigned)va_arg(ap, jint) == (bound ? WL_DECO_MODE_SERVER : WL_DECO_MODE_UNSET));
    } else if (mid == g_mid_ime_snapshot) {
        assert(va_arg(ap, jint) == host.id);
        host.ime.session = va_arg(ap, jint);
        host.ime.serial = va_arg(ap, jint);
        host.ime.hint = va_arg(ap, jint);
        host.ime.purpose = va_arg(ap, jint);
        jbyteArray bytes = va_arg(ap, jbyteArray);
        host.text_len = bytes ? (*env)->GetArrayLength(env, bytes) : -1;
        assert(host.text_len <= (int)sizeof(host.text));
        if (host.text_len > 0)
            (*env)->GetByteArrayRegion(env, bytes, 0, host.text_len, (jbyte *)host.text);
        host.ime.cursor = va_arg(ap, jint);
        host.ime.anchor = va_arg(ap, jint);
        host.ime.cause = va_arg(ap, jint);
        host.ime.x = va_arg(ap, jint);
        host.ime.y = va_arg(ap, jint);
        host.ime.width = va_arg(ap, jint);
        host.ime.height = va_arg(ap, jint);
        host.ime.logical_width = va_arg(ap, jint);
        host.ime.logical_height = va_arg(ap, jint);
        assert(!sem_post(&host.editor));
    } else if (mid == g_mid_popup_open) {
        int pid = va_arg(ap, jint);
        assert(pid > 0 && va_arg(ap, jint) == host.id && host.npopups < 4);
        for (int i = 0; i < host.npopups; i++) assert(host.popups[i] != pid);
        host.popups[host.npopups++] = pid;
        assert(!sem_post(&host.popup));
    } else if (mid == g_mid_popup_close) {
        int pid = va_arg(ap, jint);
        int idx = -1;
        for (int i = 0; i < host.npopups; i++) if (host.popups[i] == pid) idx = i;
        assert(idx >= 0);
        host.popups[idx] = host.popups[--host.npopups];
        assert(!sem_post(&host.popup));
    } else if (mid == g_mid_desktop_vsync) {
        assert(!sem_post(&host.damage));
    } else if (mid == g_mid_close) {
        assert(host.id && va_arg(ap, jint) == host.id);
        assert(sem_post(&host.closed) == 0);
    }
}

/* A blocked first popup submission must not cause repeated OPEN events. */
static int present(struct wlgpu_win *gw, uint32_t gen, const uint8_t *src, uint32_t stride,
                   uint32_t w, uint32_t h, int opaque) {
    (void)gw; (void)gen;
    int fd = __atomic_exchange_n(&host.truncate_fd, -1, __ATOMIC_ACQUIRE);
    if (fd >= 0) {
        // Race the read after wlroots has validated the file length.
        assert(!ftruncate(fd, 0));
        uint32_t pixel;
        assert(!wl_shm_copy_bgra(&pixel, 1, src, stride, 1, 1, opaque));
        return -1;
    }
    if (w == 128 && h == 76) { // 120x60 dialog with a 4x8 shadow at 1.5x
        host_expect_view(144, 93, 192, 114);
    } else if (w == 480 && h == 180) { // too wide at the requested scale
        host_expect_view(0, 60, 480, 180);
    }
    return w != 40 || h != 40;
}

void host_truncate_during_upload(int fd) {
    __atomic_store_n(&host.truncate_fd, fd, __ATOMIC_RELEASE);
}

static int submit_dma(struct wlgpu_win *gw, uint32_t gen, int *fence_fd) {
    (void)gw; (void)gen;
    if (__atomic_load_n(&g_wl_gpu.cnt_present_try, __ATOMIC_RELAXED) == 1) return WLGPU_PRESENT_BUSY;
    *fence_fd = dup(host.dma_fence);
    assert(*fence_fd >= 0);
    return 1;
}

void host_signal_dma(void) {
    assert(!eventfd_write(host.dma_fence, 1));
}

void host_check_dma(int attempts, int freed) {
    assert(__atomic_load_n(&g_wl_gpu.cnt_import, __ATOMIC_RELAXED) == 1);
    assert(__atomic_load_n(&g_wl_gpu.cnt_present_try, __ATOMIC_RELAXED) == attempts);
    assert(__atomic_load_n(&g_wl_gpu.cnt_free_dmabuf, __ATOMIC_RELAXED) == freed);
}

const char *host_start(void) {
    memset(&host, 0, sizeof(host));
    host.truncate_fd = -1;
    host.dma_fence = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    assert(host.dma_fence >= 0);
    strcpy(host.dir, "/tmp/oronix-client-XXXXXX");
    assert(mkdtemp(host.dir));
    snprintf(host.path, sizeof(host.path), "%s/w", host.dir);
    assert(!sem_init(&host.opened, 0, 0) && !sem_init(&host.closed, 0, 0));
    assert(!sem_init(&host.editor, 0, 0) && !sem_init(&host.popup, 0, 0) && !sem_init(&host.damage, 0, 0));
    wl_test_gpu_enable_mock(1);
    g_wl_gpu.ops.on_present_shm = present;
    g_wl_gpu.ops.on_present_rect_try = submit_dma;
    wl_test_jni_set_hooks(&(struct wl_test_jni_hooks){ .call_static_void = event });
    assert(wl_test_server_start(&g_wl_jni_env, (jclass)1, (jstring)host.path,
                                320, 200, 240, 150, 120, 60000));
    return host.path;
}

void host_bind(int width, int height, int scale) {
    if (width) {
        assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
            &g_wl_jni_env, g_cls, host.id, (jobject)&host.target, width, height, 0, 0, scale, 0));
    } else {
        Java_today_honkai_oronix_WaylandServer_nativeDetachSurface(&g_wl_jni_env, g_cls, host.id);
    }
}

void host_client_view(int width, int height) {
    assert(Java_today_honkai_oronix_WaylandServer_nativeAttachSurface(
        &g_wl_jni_env, g_cls, host.id, (jobject)&host.target, width, height,
        480, 300, 180, WIN_FLAG_UNMAXIMIZED));
}

void host_expect_view(int x, int y, int w, int h) {
    const struct wl_test_gpu_call *r = &g_wl_gpu.last_shm;
    assert(r->dx == x && r->dy == y && r->dw == w && r->dh == h);
}

void host_open(void) {
    assert(!sem_wait(&host.opened));
    printf("OPEN window=%d\n", host.id);
    host_bind(320, 200, 120);
}

int host_shm_count(void) {
    assert(g_wl_gpu.present_shm_rc == 1);
    return __atomic_load_n(&g_wl_gpu.cnt_present_shm, __ATOMIC_RELAXED);
}

void host_vsync(uint64_t ns) {
    Java_today_honkai_oronix_WaylandServer_nativeVsync(&g_wl_jni_env, g_cls, host.id, (jlong)ns);
}

void host_expect_requests(int maximized, int fullscreen) {
    unsigned expected = (maximized ? WL_DESK_STATE_MAXIMIZED : 0) | (fullscreen ? WL_DESK_STATE_FULLSCREEN : 0);
    assert((unsigned)up_query(host.id, UP_REQUESTED) == expected);
}

void host_stop(int decorations) {
    assert(!sem_wait(&host.closed));
    assert(!wl_test_server_stop());
    assert(host.decorations == decorations);
    close(host.dma_fence);
    assert(sem_trywait(&host.closed) == -1 && errno == EAGAIN);
    assert(sem_trywait(&host.editor) == -1 && errno == EAGAIN);
    assert(!sem_destroy(&host.opened) && !sem_destroy(&host.closed));
    assert(!g_wl_gpu.live_gws && !g_wl_gpu.live_gbufs);
    sem_destroy(&host.editor);
    sem_destroy(&host.popup);
    sem_destroy(&host.damage);
    assert(!rmdir(host.dir));
    printf("CLOSE window=%d\n", host.id);
}

#define JNI(name) Java_today_honkai_oronix_WaylandServer_native##name
#define ENV &g_wl_jni_env, g_cls

void host_focus(void) { JNI(SetFocus)(ENV, host.id, 1); }
void host_delete_before(int session, int bytes) {
    JNI(ImeUpdate)(ENV, host.id, session, bytes, 0, NULL, NULL, 0);
}

struct ime_snapshot host_wait_editor(uint32_t session, uint32_t serial, const char *surrounding) {
    assert(!sem_wait(&host.editor));
    assert(host.ime.session == session && host.ime.serial == serial);
    assert(host.text_len == (surrounding ? (int)strlen(surrounding) : -1));
    if (surrounding) assert(!memcmp(host.text, surrounding, host.text_len));
    assert(JNI(HasActiveTextInput)(ENV, host.id) == (session != 0));
    return host.ime;
}

void host_touch(int kind, int x, int y) {
    JNI(Touch)(ENV, host.id, 0, kind, 25, 1, x, y);
    JNI(Touch)(ENV, host.id, 0, 3, 25, 1, x, y);
}

void host_wait_popup(int open) {
    assert(!sem_wait(&host.popup) && host.npopups == open);
    if (open) assert(!JNI(DismissPopups)(ENV, host.id)); // ungrabbed
}

void host_desktop_state(int both) {
    int sz[] = {320, 200}, scale = 120, culled = 0;
    unsigned states = both ? WL_DESK_STATE_MAXIMIZED | WL_DESK_STATE_FULLSCREEN : 0;
    assert(host.token && wl_desktop_set_windows_c(host.token, &host.id, sz, &scale, &states, &culled, 1, 60));
}

void host_desktop(void) {
    static ANativeWindow sink;
    host.token = JNI(StreamSinkOpenEx)(ENV, &sink, NULL, 640, 400, 60, WLGPU_SINK_MODE_DESKTOP,
                                      0, wl_test_server_generation());
    host_desktop_state(0);
    assert(!sem_wait(&host.damage));
    JNI(DesktopVsync)(ENV, host.token, 123456789);
}

void host_desktop_place(int x, int y, int width, int height) {
    int32_t ints[WLGPU_SCENE_INT_STRIDE] = {0};
    float floats[WLGPU_SCENE_FLOAT_STRIDE] = {0};
    ints[WLGPU_SCENE_I_TYPE] = WLGPU_SCENE_TYPE_WAYLAND_WINDOW;
    ints[WLGPU_SCENE_I_TARGET_ID] = host.id;
    ints[WLGPU_SCENE_I_FLAGS] = WLGPU_SCENE_FLAG_INCLUDE_POPUPS | WLGPU_SCENE_FLAG_CLIP_RECT;
    floats[WLGPU_SCENE_F_DST_X] = floats[WLGPU_SCENE_F_CLIP_X] = x;
    floats[WLGPU_SCENE_F_DST_Y] = floats[WLGPU_SCENE_F_CLIP_Y] = y;
    floats[WLGPU_SCENE_F_DST_W] = floats[WLGPU_SCENE_F_CLIP_W] = width;
    floats[WLGPU_SCENE_F_DST_H] = floats[WLGPU_SCENE_F_CLIP_H] = height;
    floats[WLGPU_SCENE_F_ALPHA] = 1.0f;
    int before = __atomic_load_n(&g_wl_gpu.desk_comp_frame_count, __ATOMIC_ACQUIRE);
    assert(wl_desktop_submit_scene_c(host.token, ints, floats, 1, 0xff000000u, (uint32_t)(before + 1)));
    assert(wl_test_wait_desk_frames(before + 1, 1000));
}

void host_desktop_panel(int inset) {
    Java_today_honkai_oronix_WaylandServer_desktopImeViewport(ENV, host.token, host.id, inset, 12, 0, -1);
    // A late callback for a retired surface cannot move the new one.
    Java_today_honkai_oronix_WaylandServer_desktopImeViewport(ENV, host.token + 1, host.id, 120, 12, 0, -1);
}

void host_desktop_fallback(int session, int64_t tap_ms) {
    Java_today_honkai_oronix_WaylandServer_desktopImeViewport(ENV, host.token, host.id, 180, 12, session, tap_ms);
}

void host_desktop_expect_pan(float lift, int height) {
    // An idle WM submits no new scene in response to the keyboard.
    int before = __atomic_load_n(&g_wl_gpu.desk_comp_frame_count, __ATOMIC_ACQUIRE);
    JNI(DesktopVsync)(ENV, host.token, 222222222);
    assert(wl_test_wait_desk_frames(before + 1, 1000));
    const struct wlgpu_comp_layer *a = g_wl_gpu.desk_last_layers;
    assert(a->dst_y == 100 - lift && a->dst_h == height);
    assert((a->flags & WLGPU_LAYER_FLAG_CLIP_RECT) && a->clip_y == 100 && a->clip_h == height);
    struct wl_test_float_array out = { .len = 4 };
    float x = a->dst_x + 140 * a->dst_w / 320, y = a->dst_y + 155 * a->dst_h / 200;
    assert(Java_today_honkai_oronix_WaylandServer_desktopDropPoint(
        ENV, host.token, host.id, x, y, (jfloatArray)&out));
    assert(out.data[0] == 140 * out.data[2] / 320 && out.data[1] == 155 * out.data[3] / 200);
    assert(out.data[2] > 0 && out.data[3] > 0);
    assert(!Java_today_honkai_oronix_WaylandServer_desktopDropPoint(
        ENV, host.token, host.id, x, 99, (jfloatArray)&out));
}

void host_desktop_point(float x, float y, int action, uint32_t ms) {
    if (action == ORWM_TOUCH_DOWN)
        wl_input_route_pointer_logical_c(host.id, 0, ORWM_PTR_MOTION, 10, x, y, 0);
    wl_input_route_touch_logical_c(host.id, 0, action, ms, 1, x, y);
}

void host_wait_damage(void) {
    assert(!sem_wait(&host.damage));
}

void host_desktop_close(void) {
    assert(JNI(StreamSinkCloseToken)(ENV, host.token, 1, 150));
    host.token = 0;
}
