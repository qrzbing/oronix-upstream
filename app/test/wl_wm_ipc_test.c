/*
 * Host unit tests for Oronix External Desktop WM v1 C binary IPC bridge (wl_wm_ipc.c).
 */
#include "wl_test_harness.h"
#include "wl_wm_ipc.h"
#include "upstream/host.h"
#include <assert.h>
#include <math.h>
#include <semaphore.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>

/* --- Recorded IPC callback state (thread-safe) --- */

static pthread_mutex_t g_cb_mu = PTHREAD_MUTEX_INITIALIZER;
static int g_cb_conn_count;
static int g_cb_disconn_count;
static int g_cb_last_conn;
static char g_cb_last_name[ORWM_MAX_NAME];
static int g_cb_focus_count;
static int g_cb_last_focus_win;
static int g_cb_win_act_count;
static int g_cb_last_win_act_id;
static int g_cb_last_win_act_kind;
static int g_cb_host_act_count;
static int g_cb_last_host_act_kind;
static uint32_t g_cb_last_host_act_arg;

static void reset_cbs(void) {
    pthread_mutex_lock(&g_cb_mu);
    g_cb_conn_count = 0;
    g_cb_disconn_count = 0;
    g_cb_last_conn = 0;
    g_cb_last_name[0] = '\0';
    g_cb_focus_count = 0;
    g_cb_last_focus_win = -1;
    g_cb_win_act_count = 0;
    g_cb_last_win_act_id = 0;
    g_cb_last_win_act_kind = 0;
    g_cb_host_act_count = 0;
    g_cb_last_host_act_kind = 0;
    g_cb_last_host_act_arg = 0;
    pthread_mutex_unlock(&g_cb_mu);
}

static void cb_client_state(int64_t owner, int connected, const char *name) {
    assert(owner > 0);
    pthread_mutex_lock(&g_cb_mu);
    g_cb_last_conn = connected;
    if (connected) g_cb_conn_count++;
    else g_cb_disconn_count++;
    snprintf(g_cb_last_name, sizeof(g_cb_last_name), "%s", name ? name : "");
    pthread_mutex_unlock(&g_cb_mu);
}

static void cb_focused_win(int64_t owner, int win_id) {
    assert(owner > 0);
    pthread_mutex_lock(&g_cb_mu);
    g_cb_focus_count++;
    g_cb_last_focus_win = win_id;
    pthread_mutex_unlock(&g_cb_mu);
}

static void cb_win_action(int64_t owner, int win_id, int action) {
    assert(owner > 0);
    pthread_mutex_lock(&g_cb_mu);
    g_cb_win_act_count++;
    g_cb_last_win_act_id = win_id;
    g_cb_last_win_act_kind = action;
    pthread_mutex_unlock(&g_cb_mu);
}

static void cb_host_action(int64_t owner, int action, uint32_t arg) {
    assert(owner > 0);
    pthread_mutex_lock(&g_cb_mu);
    g_cb_host_act_count++;
    g_cb_last_host_act_kind = action;
    g_cb_last_host_act_arg = arg;
    pthread_mutex_unlock(&g_cb_mu);
}

static const struct wl_wm_ipc_cbs k_test_cbs = {
    .on_client_state        = cb_client_state,
    .on_focused_win_changed = cb_focused_win,
    .on_win_action          = cb_win_action,
    .on_host_action         = cb_host_action,
};

/* --- Socket & protocol test helpers --- */

static char g_test_sock[96];

static void make_sock_path(const char *tag) {
    snprintf(g_test_sock, sizeof(g_test_sock), "/tmp/oronix-wm-test-%d-%s.sock",
             (int)getpid(), tag);
}

static int connect_wm_client(const char *path) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    assert(fd >= 0);
    struct sockaddr_un un;
    memset(&un, 0, sizeof(un));
    un.sun_family = AF_UNIX;
    snprintf(un.sun_path, sizeof(un.sun_path), "%s", path);
    socklen_t ulen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + strlen(un.sun_path) + 1);
    assert(connect(fd, (struct sockaddr *)&un, ulen) == 0);
    return fd;
}

static int read_exact_timeout(int fd, void *buf, size_t len, int timeout_ms) {
    uint8_t *p = (uint8_t *)buf;
    size_t off = 0;
    while (off < len) {
        struct pollfd pfd = { .fd = fd, .events = POLLIN };
        int pr = poll(&pfd, 1, timeout_ms);
        if (pr <= 0) return 0;
        ssize_t n = read(fd, p + off, len - off);
        if (n <= 0) return 0;
        off += (size_t)n;
    }
    return 1;
}

static int read_frame_timeout(int fd, struct orwm_hdr *hdr, void *body, size_t cap, int timeout_ms) {
    if (!read_exact_timeout(fd, hdr, sizeof(*hdr), timeout_ms)) return 0;
    assert(hdr->len <= cap);
    if (hdr->len > 0 && !read_exact_timeout(fd, body, hdr->len, timeout_ms)) return 0;
    return 1;
}

static int wait_eof(int fd, int timeout_ms) {
    uint8_t b[64];
    for (int i = 0; i < timeout_ms / 5 + 1; i++) {
        struct pollfd pfd = { .fd = fd, .events = POLLIN };
        int pr = poll(&pfd, 1, 5);
        if (pr > 0) {
            ssize_t n = recv(fd, b, sizeof(b), MSG_DONTWAIT);
            if (n == 0) return 1;
            if (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK) return 1;
        }
    }
    return 0;
}

static void assert_no_data(int fd, int wait_ms) {
    struct pollfd pfd = { .fd = fd, .events = POLLIN };
    int pr = poll(&pfd, 1, wait_ms);
    assert(pr == 0);
}

static void write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t off = 0;
    while (off < len) {
        ssize_t n = send(fd, p + off, len - off, MSG_NOSIGNAL);
        assert(n > 0);
        off += (size_t)n;
    }
}

static void send_frame(int fd, uint16_t type, const void *body, uint32_t len) {
    struct orwm_hdr hdr = { .type = type, .flags = 0, .len = len };
    write_all(fd, &hdr, sizeof(hdr));
    if (len > 0) write_all(fd, body, len);
}

static void send_frame_fd(int fd, uint16_t type, const void *body, uint32_t len, int send_fd) {
    struct orwm_hdr hdr = { .type = type, .flags = 0, .len = len };
    struct iovec iov[2] = {
        { .iov_base = &hdr, .iov_len = sizeof(hdr) },
        { .iov_base = (void *)body, .iov_len = len },
    };
    char cbuf[CMSG_SPACE(sizeof(int))];
    memset(cbuf, 0, sizeof(cbuf));
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = iov;
    msg.msg_iovlen = len > 0 ? 2 : 1;
    msg.msg_control = cbuf;
    msg.msg_controllen = sizeof(cbuf);
    struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
    cm->cmsg_level = SOL_SOCKET;
    cm->cmsg_type = SCM_RIGHTS;
    cm->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(cm), &send_fd, sizeof(int));
    ssize_t n = sendmsg(fd, &msg, MSG_NOSIGNAL);
    assert(n == (ssize_t)(sizeof(hdr) + len));
}

static int wait_cb_cond(int *counter, int target, int timeout_ms) {
    for (int i = 0; i < timeout_ms * 2; i++) {
        pthread_mutex_lock(&g_cb_mu);
        int v = *counter;
        pthread_mutex_unlock(&g_cb_mu);
        if (v >= target) return 1;
        usleep(500);
    }
    return 0;
}

static int wait_atomic_int(int *ptr, int target, int timeout_ms) {
    for (int i = 0; i < timeout_ms * 2; i++) {
        if (__atomic_load_n(ptr, __ATOMIC_ACQUIRE) >= target) return 1;
        usleep(500);
    }
    return 0;
}

static int wait_connected(int expected, int timeout_ms) {
    for (int i = 0; i < timeout_ms * 2; i++) {
        if (wl_wm_ipc_is_connected() == expected) return 1;
        usleep(500);
    }
    return 0;
}

static int do_handshake(int fd, const char *name, struct orwm_h2c_hello *out_hello) {
    struct orwm_hdr hdr;
    struct orwm_h2c_hello hh;
    if (!read_frame_timeout(fd, &hdr, &hh, sizeof(hh), 500)) return 0;
    assert(hdr.type == ORWM_H2C_HELLO && hdr.len == sizeof(hh));
    assert(hh.magic == ORWM_MAGIC && hh.proto_ver == ORWM_PROTO_VER);
    if (out_hello) *out_hello = hh;

    struct orwm_c2h_hello ch;
    memset(&ch, 0, sizeof(ch));
    ch.magic = ORWM_MAGIC;
    ch.proto_ver = ORWM_PROTO_VER;
    ch.caps = ORWM_CAP_OVERLAY_SHM | ORWM_CAP_HIT_FASTPATH;
    snprintf(ch.name, sizeof(ch.name), "%s", name);
    send_frame(fd, ORWM_C2H_HELLO, &ch, sizeof(ch));
    return 1;
}

static void init_env(void) {
    wl_wm_ipc_stop();
    pthread_mutex_lock(&g_lock);
    cb_reset_on_stop();
    g_running = 1;
    g_cls = (jclass)1;
    pthread_mutex_unlock(&g_lock);
    wl_test_gpu_enable_mock(1);
    wl_test_jni_reset();
    reset_cbs();
}

static void cleanup_env(void) {
    wl_wm_ipc_stop();
    pthread_mutex_lock(&g_lock);
    g_running = 0;
    g_cls = NULL;
    cb_reset_on_stop();
    pthread_mutex_unlock(&g_lock);
}

static jlong open_sink(ANativeWindow *nw, jlong replace) {
    return Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, nw, NULL, 1920, 1080, 60, WLGPU_SINK_MODE_DESKTOP, replace, 1);
}

/* ============================================================================
 * Suite 1: Handshake, 0600 mode, cached output update, single-client takeover
 * ============================================================================ */
static void test_suite1_handshake_and_reconnect(void) {
    init_env();
    make_sock_path("s1");

    struct orwm_h2c_hello init_h = {
        .canvas_w = 2400, .canvas_h = 1080, .density_dpi = 420, .refresh_mhz = 120000,
        .safe_l = 16, .safe_t = 48, .safe_r = 16, .safe_b = 32,
        .ime_bottom = 0, .flags = 0,
    };
    ANativeWindow nw = {1};
    jlong tok = open_sink(&nw, 0);
    assert(tok > 0 && wl_wm_ipc_start(tok, g_test_sock, &init_h, &k_test_cbs));
    assert(wl_wm_ipc_is_connected() == 0);

    struct stat st;
    assert(stat(g_test_sock, &st) == 0 && (st.st_mode & 0777) == 0600);

    /* Client 1 connects and completes handshake */
    int c1 = connect_wm_client(g_test_sock);
    struct orwm_h2c_hello got1;
    assert(do_handshake(c1, "oronix-niri", &got1));
    assert(got1.canvas_w == 2400 && got1.canvas_h == 1080 && got1.density_dpi == 420);
    assert(got1.refresh_mhz == 120000 && got1.safe_t == 48);
    assert(wait_cb_cond(&g_cb_conn_count, 1, 500));
    assert(wl_wm_ipc_is_connected() == 1);
    pthread_mutex_lock(&g_cb_mu);
    assert(g_cb_last_conn == 1 && strcmp(g_cb_last_name, "oronix-niri") == 0);
    pthread_mutex_unlock(&g_cb_mu);

    /* Host sends updated output -> client 1 receives ORWM_H2C_OUTPUT */
    Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendOutput(
        &g_wl_jni_env, g_cls, 1920, 1200, 320, 90000, 0, 24, 0, 40);
    struct orwm_hdr hdr;
    struct orwm_h2c_output got_out;
    assert(read_frame_timeout(c1, &hdr, &got_out, sizeof(got_out), 500));
    assert(hdr.type == ORWM_H2C_OUTPUT && hdr.len == sizeof(got_out));
    assert(got_out.canvas_w == 1920 && got_out.safe_b == 40 && !got_out.ime_bottom &&
           !(got_out.flags & ORWM_OUT_FLAG_IME_VISIBLE));

    /* Client 2 connects -> client 1 disconnected cleanly; client 2 gets UPDATED hello! */
    int c2 = connect_wm_client(g_test_sock);
    assert(wait_eof(c1, 500));
    assert(wait_cb_cond(&g_cb_disconn_count, 1, 500));
    close(c1);

    struct orwm_h2c_hello got2;
    assert(do_handshake(c2, "oronix-wm-v2", &got2));
    assert(got2.canvas_w == 1920 && got2.canvas_h == 1200 && got2.refresh_mhz == 90000);
    assert(got2.safe_b == 40 && !got2.ime_bottom && !(got2.flags & ORWM_OUT_FLAG_IME_VISIBLE));
    assert(wait_cb_cond(&g_cb_conn_count, 2, 500));
    pthread_mutex_lock(&g_cb_mu);
    assert(strcmp(g_cb_last_name, "oronix-wm-v2") == 0);
    pthread_mutex_unlock(&g_cb_mu);

    /* Client 2 closes -> clean disconnect callback & is_connected == 0 */
    close(c2);
    assert(wait_cb_cond(&g_cb_disconn_count, 2, 500));
    assert(wait_connected(0, 500));

    wl_wm_ipc_stop();
    assert(stat(g_test_sock, &st) != 0);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok, JNI_FALSE, 150));
    cleanup_env();
    printf("  [PASS] Suite 1: handshake, 0600 socket, cached output & single-client reconnect\n");
}

/* ============================================================================
 * Suite 2: C2H_SUBMIT_SCENE direct C dispatch, exact ints/floats, vsync gating
 * ============================================================================ */
static void test_suite2_submit_scene_and_vsync_gating(void) {
    init_env();
    make_sock_path("s2");

    ANativeWindow enc_nw = { .dummy = 1 };
    jlong tok = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0, 1);
    assert(tok > 0);

    struct orwm_h2c_hello init_h = { .canvas_w = 1920, .canvas_h = 1080, .density_dpi = 320, .refresh_mhz = 120000 };
    assert(wl_wm_ipc_start((uint64_t)tok, g_test_sock, &init_h, &k_test_cbs) == 1);

    int c = connect_wm_client(g_test_sock);
    assert(do_handshake(c, "scene-wm", NULL));
    assert(wait_connected(1, 500));
    assert(wl_wm_ipc_wants_vsync() == 0);

    /* VSync suppressed before wants_vsync=1 */
    wl_wm_ipc_send_vsync(0x1122334455667788ULL);
    assert_no_data(c, 25);

    /* Build 2-layer scene with ORWM_SCENE_WANTS_VSYNC and focused_win_id=42 */
    struct {
        struct orwm_c2h_scene_hdr hdr;
        struct orwm_layer layers[2];
    } msg;
    memset(&msg, 0, sizeof(msg));
    msg.hdr.flags = ORWM_SCENE_WANTS_VSYNC;
    msg.hdr.clear_argb = 0xFF102030U;
    msg.hdr.layout_epoch = 77U;
    msg.hdr.focused_win_id = 42U;
    msg.hdr.layer_count = 2U;

    msg.layers[0].i[ORWM_LI_TYPE]        = ORWM_LAYER_SOLID_RECT;
    msg.layers[0].i[ORWM_LI_Z_ORDER]     = 10;
    msg.layers[0].i[ORWM_LI_FLAGS]       = (int32_t)(ORWM_LFLAG_OPAQUE | ORWM_LFLAG_GRAD_HORIZ);
    msg.layers[0].i[ORWM_LI_COLOR0_ARGB] = (int32_t)0xFF112233U;
    msg.layers[0].i[ORWM_LI_COLOR1_ARGB] = (int32_t)0xFF445566U;
    msg.layers[0].f[ORWM_LF_DST_X]       = 0.0f;
    msg.layers[0].f[ORWM_LF_DST_Y]       = 0.0f;
    msg.layers[0].f[ORWM_LF_DST_W]       = 1920.0f;
    msg.layers[0].f[ORWM_LF_DST_H]       = 1080.0f;
    msg.layers[0].f[ORWM_LF_ALPHA]       = 1.0f;

    msg.layers[1].i[ORWM_LI_TYPE]        = ORWM_LAYER_OVERLAY_TEXTURE;
    msg.layers[1].i[ORWM_LI_TARGET_ID]   = 3;
    msg.layers[1].i[ORWM_LI_Z_ORDER]     = 500;
    msg.layers[1].i[ORWM_LI_FLAGS]       = (int32_t)ORWM_LFLAG_PREMULTIPLIED;
    msg.layers[1].i[ORWM_LI_COLOR0_ARGB] = (int32_t)0xFFFFFFFFU;
    msg.layers[1].f[ORWM_LF_DST_X]       = 12.5f;
    msg.layers[1].f[ORWM_LF_DST_Y]       = 1032.0f;
    msg.layers[1].f[ORWM_LF_DST_W]       = 1895.0f;
    msg.layers[1].f[ORWM_LF_DST_H]       = 48.0f;
    msg.layers[1].f[ORWM_LF_UV_R]        = 1.0f;
    msg.layers[1].f[ORWM_LF_UV_B]        = 1.0f;
    msg.layers[1].f[ORWM_LF_CORNER_RADIUS] = 8.0f;
    msg.layers[1].f[ORWM_LF_ALPHA]       = 0.85f;

    send_frame(c, ORWM_C2H_SUBMIT_SCENE, &msg, sizeof(msg));
    assert(wait_atomic_int(&g_wl_gpu.desk_submit_count, 1, 500));
    assert(wl_test_wait_desk_frames(1, 500) == 1);

    /* Verify exact ints/floats passed directly to wlgpu_desktop_submit_scene */
    assert(g_wl_gpu.desk_last_submit_ncmds == 2);
    assert(g_wl_gpu.desk_last_submit_clear_argb == 0xFF102030U);
    assert(g_wl_gpu.desk_last_submit_epoch == 77U);
    assert(memcmp(g_wl_gpu.desk_last_submit_ints + 0, msg.layers[0].i, 8 * sizeof(int32_t)) == 0);
    assert(memcmp(g_wl_gpu.desk_last_submit_ints + 8, msg.layers[1].i, 8 * sizeof(int32_t)) == 0);
    assert(memcmp(g_wl_gpu.desk_last_submit_floats + 0, msg.layers[0].f, 16 * sizeof(float)) == 0);
    assert(memcmp(g_wl_gpu.desk_last_submit_floats + 16, msg.layers[1].f, 16 * sizeof(float)) == 0);
    assert(g_wl_gpu.desk_last_nlayers == 2);
    assert(g_wl_gpu.desk_last_layers[0].kind == WLGPU_LAYER_SOLID_RECT);
    assert(g_wl_gpu.desk_last_layers[1].kind == WLGPU_LAYER_OVERLAY_TEX &&
           g_wl_gpu.desk_last_layers[1].tex_id == 3);

    /* Verify focused_win_id notification & wants_vsync == 1 */
    assert(wait_cb_cond(&g_cb_focus_count, 1, 500));
    pthread_mutex_lock(&g_cb_mu);
    assert(g_cb_last_focus_win == 42);
    pthread_mutex_unlock(&g_cb_mu);
    assert(wl_wm_ipc_wants_vsync() == 1);

    /* VSync now delivered with exact 64-bit timestamp */
    uint64_t ts = 0x123456789ABCDEF0ULL;
    wl_wm_ipc_send_vsync(ts);
    struct orwm_hdr vhdr;
    struct orwm_h2c_vsync vmsg;
    assert(read_frame_timeout(c, &vhdr, &vmsg, sizeof(vmsg), 500));
    assert(vhdr.type == ORWM_H2C_VSYNC && vhdr.len == sizeof(vmsg));
    assert((((uint64_t)vmsg.now_hi << 32) | vmsg.now_lo) == ts);

    /* Submit scene clearing ORWM_SCENE_WANTS_VSYNC with same focused_win_id -> no duplicate focus cb & no vsync */
    msg.hdr.flags = 0;
    msg.hdr.layout_epoch = 78U;
    send_frame(c, ORWM_C2H_SUBMIT_SCENE, &msg, sizeof(msg));
    assert(wait_atomic_int(&g_wl_gpu.desk_submit_count, 2, 500));
    assert(wl_wm_ipc_wants_vsync() == 0);
    pthread_mutex_lock(&g_cb_mu);
    assert(g_cb_focus_count == 1); /* unchanged focused_win_id must not re-fire */
    pthread_mutex_unlock(&g_cb_mu);
    wl_wm_ipc_send_vsync(ts + 8333333ULL);
    assert_no_data(c, 25);

    close(c);
    wl_wm_ipc_stop();
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok, JNI_TRUE, 150) == JNI_TRUE);
    assert(g_wl_gpu.live_grefs == 0);
    cleanup_env();
    printf("  [PASS] Suite 2: C2H_SUBMIT_SCENE exact ints/floats, focus cb & wants_vsync gating\n");
}

/* ============================================================================
 * Suite 3: C2H_CONFIGURE_WINS, C2H_ROUTE_{TOUCH,POINTER,KEY}, WIN/HOST actions, H2C emitters
 * ============================================================================ */
static void test_suite3_configure_wins_routing_and_actions(void) {
    init_env();
    make_sock_path("s3");

    const uint32_t wid = up_open(getpid(), "Term", "foot", WL_DESK_STATE_MAXIMIZED | WL_DESK_STATE_FULLSCREEN);
    assert(wid);
    ANativeWindow enc_nw = { .dummy = 2 };
    jlong tok = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0, 1);
    assert(tok > 0);

    struct orwm_h2c_hello init_h = { .canvas_w = 1920, .canvas_h = 1080, .density_dpi = 320, .refresh_mhz = 120000 };
    assert(wl_wm_ipc_start((uint64_t)tok, g_test_sock, &init_h, &k_test_cbs) == 1);

    int c = connect_wm_client(g_test_sock);
    assert(do_handshake(c, "cfg-wm", NULL));
    assert(wait_connected(1, 500));

    /* C2H_CONFIGURE_WINS & C2H_ROUTE_{TOUCH,POINTER,KEY} framing & dispatch */
    struct {
        struct orwm_c2h_cfg_hdr hdr;
        struct orwm_win_cfg win;
    } cfg;
    cfg.hdr.count = 1;
    cfg.win = (struct orwm_win_cfg){
        .win_id   = wid,
        .log_w    = 800,
        .log_h    = 600,
        .scale120 = 240,
        .wm_flags = ORWM_STATE_ACTIVATED | ORWM_STATE_TILED_LEFT,
        .culled   = 0,
    };
    send_frame(c, ORWM_C2H_CONFIGURE_WINS, &cfg, sizeof(cfg));

    struct orwm_c2h_route_touch rt = {
        .win_id = wid, .popup_id = 0, .kind = ORWM_TOUCH_DOWN,
        .time_ms = 100, .pointer_id = 7, .local_x = 150.0f, .local_y = 225.0f,
    };
    send_frame(c, ORWM_C2H_ROUTE_TOUCH, &rt, sizeof(rt));

    struct orwm_c2h_route_pointer rp1 = {
        .win_id = wid, .popup_id = 0, .kind = ORWM_PTR_MOTION,
        .time_ms = 105, .local_x = 300.0f, .local_y = 120.0f, .arg = 0,
    };
    struct orwm_c2h_route_pointer rp2 = {
        .win_id = wid, .popup_id = 0, .kind = ORWM_PTR_SCROLL_V,
        .time_ms = 106, .local_x = 300.0f, .local_y = 120.0f, .arg = 15,
    };
    send_frame(c, ORWM_C2H_ROUTE_POINTER, &rp1, sizeof(rp1));
    send_frame(c, ORWM_C2H_ROUTE_POINTER, &rp2, sizeof(rp2));

    struct orwm_c2h_route_key rk = {
        .win_id = wid, .time_ms = 110, .evdev_key = 30, /* KEY_A */
        .state = 1, .mods_depressed = 1, .mods_locked = 0,
    };
    send_frame(c, ORWM_C2H_ROUTE_KEY, &rk, sizeof(rk));

    /* C2H_WIN_ACTION & C2H_HOST_ACTION */
    struct orwm_c2h_win_action wa = { .win_id = wid, .action = ORWM_WIN_ACT_SHOW_IME };
    struct orwm_c2h_host_action ha = { .action = ORWM_HOST_ACT_HAPTIC_TAP, .arg = 99 };
    send_frame(c, ORWM_C2H_WIN_ACTION, &wa, sizeof(wa));
    send_frame(c, ORWM_C2H_HOST_ACTION, &ha, sizeof(ha));

    assert(wait_cb_cond(&g_cb_win_act_count, 1, 500));
    assert(wait_cb_cond(&g_cb_host_act_count, 1, 500));
    pthread_mutex_lock(&g_cb_mu);
    assert(g_cb_last_win_act_id == (int)wid && g_cb_last_win_act_kind == ORWM_WIN_ACT_SHOW_IME);
    assert(g_cb_last_host_act_kind == ORWM_HOST_ACT_HAPTIC_TAP && g_cb_last_host_act_arg == 99U);
    pthread_mutex_unlock(&g_cb_mu);

    /* Test H2C win_meta, win_req, win_close, key, back */
    Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendWinMeta(
        &g_wl_jni_env, g_cls, JNI_FALSE, wid, 0, 800, 600, ORWM_WIN_FLAG_DECO_BOUND, (jstring)"Term", (jstring)"foot");
    Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendWinMeta(
        &g_wl_jni_env, g_cls, JNI_TRUE, wid, 0, 800, 600, 0, NULL, NULL);
    up_requests(wid, 0, 0);
    Java_today_honkai_oronix_WaylandServer_nativeWmIpcSendWinMeta(
        &g_wl_jni_env, g_cls, JNI_FALSE, wid, 0, 800, 600, 0, NULL, NULL);
    up_notify(wid, CB_CLOSE, NULL, 0, 0);
    wl_wm_ipc_send_win_close(wid);
    wl_wm_ipc_send_key(200, 28, 1, 4, 0);
    wl_wm_ipc_send_back();

    uint8_t rbuf[512];
    struct orwm_hdr rh;
    assert(read_frame_timeout(c, &rh, rbuf, sizeof(rbuf), 500));
    assert(rh.type == ORWM_H2C_WIN_OPEN);
    struct orwm_h2c_win_meta rm;
    memcpy(&rm, rbuf, sizeof(rm));
    assert(rm.win_id == wid && rm.title_len == 4 && rm.app_id_len == 4);
    assert(memcmp(rbuf + sizeof(rm), "Termfoot", 8) == 0);

    const uint32_t expected[] = { WL_TOPLEVEL_REQ_SET_MAXIMIZED, WL_TOPLEVEL_REQ_SET_FULLSCREEN };
    for (size_t i = 0; i < sizeof(expected) / sizeof(expected[0]); i++) {
        assert(read_frame_timeout(c, &rh, rbuf, sizeof(rbuf), 500));
        struct orwm_h2c_win_req req;
        assert(rh.type == ORWM_H2C_WIN_REQ && rh.len == sizeof(req));
        memcpy(&req, rbuf, sizeof(req));
        assert(req.win_id == wid && req.req_kind == expected[i]);
    }
    assert(read_frame_timeout(c, &rh, rbuf, sizeof(rbuf), 500) && rh.type == ORWM_H2C_WIN_UPDATE);
    assert(read_frame_timeout(c, &rh, rbuf, sizeof(rbuf), 500) && rh.type == ORWM_H2C_WIN_OPEN);
    assert(read_frame_timeout(c, &rh, rbuf, sizeof(rbuf), 500));
    assert(rh.type == ORWM_H2C_WIN_CLOSE && rh.len == sizeof(struct orwm_h2c_win_close));
    assert(read_frame_timeout(c, &rh, rbuf, sizeof(rbuf), 500));
    assert(rh.type == ORWM_H2C_KEY && rh.len == sizeof(struct orwm_h2c_key));
    assert(read_frame_timeout(c, &rh, rbuf, sizeof(rbuf), 500));
    assert(rh.type == ORWM_H2C_BACK && rh.len == 0);

    close(c);
    wl_wm_ipc_stop();
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok, JNI_TRUE, 150) == JNI_TRUE);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_grefs == 0);
    cleanup_env();
    printf("  [PASS] Suite 3: C2H_CONFIGURE_WINS, C2H_ROUTE_{TOUCH,POINTER,KEY}, actions & H2C\n");
}

/* ============================================================================
 * Suite 4: C-side hit-rect fast-path (1-finger bypass, 2nd-finger escalate, pointer grab)
 * ============================================================================ */
static void test_suite4_hit_rect_fast_path(void) {
    init_env();
    make_sock_path("s4");

    const uint32_t wid1 = 10U, wid2 = 20U;
    ANativeWindow enc_nw = { .dummy = 3 };
    jlong tok = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0, 1);
    assert(tok > 0);

    struct orwm_h2c_hello init_h = { .canvas_w = 1920, .canvas_h = 1080, .density_dpi = 320, .refresh_mhz = 120000 };
    assert(wl_wm_ipc_start((uint64_t)tok, g_test_sock, &init_h, &k_test_cbs) == 1);

    int c = connect_wm_client(g_test_sock);
    assert(do_handshake(c, "hit-wm", NULL));
    assert(wait_connected(1, 500));

    /* Set hit rects: [0]=unfocused wid1 at (0,0,400,300), [1]=focused wid2 at (500,100,800,600) */
    struct {
        struct orwm_c2h_hit_hdr hdr;
        struct orwm_hit_rect rects[2];
    } hits;
    hits.hdr.count = 2;
    hits.rects[0] = (struct orwm_hit_rect){
        .win_id = wid1, .dst_x = 0, .dst_y = 0, .dst_w = 400, .dst_h = 300,
        .log_w = 400, .log_h = 300,
        .flags = ORWM_HIT_PASSTHROUGH_TOUCH | ORWM_HIT_PASSTHROUGH_POINTER, /* NOT focused */
    };
    hits.rects[1] = (struct orwm_hit_rect){
        .win_id = wid2, .dst_x = 500, .dst_y = 100, .dst_w = 800, .dst_h = 600,
        .log_w = 400, .log_h = 300,
        .flags = ORWM_HIT_PASSTHROUGH_TOUCH | ORWM_HIT_PASSTHROUGH_POINTER | ORWM_HIT_FOCUSED,
    };
    send_frame(c, ORWM_C2H_SET_HIT_RECTS, &hits, sizeof(hits));

    /* Sync fence via host_action so we know IPC thread applied hit_rects */
    struct orwm_c2h_host_action sync_ha = { .action = ORWM_HOST_ACT_HAPTIC_TAP, .arg = 1 };
    send_frame(c, ORWM_C2H_HOST_ACTION, &sync_ha, sizeof(sync_ha));
    assert(wait_cb_cond(&g_cb_host_act_count, 1, 500));

    /* 1. 1-finger TOUCH_DOWN inside focused wid2 -> fast-path bypasses WM socket! */
    struct orwm_touch_pt pt1 = { .id = 0, .x = 700.0f, .y = 250.0f };
    assert(wl_wm_ipc_dispatch_touch(ORWM_TOUCH_DOWN, 1000, 0, 1, &pt1) == 1);
    assert_no_data(c, 20);

    /* 2. 1-finger TOUCH_MOVE -> still fast-path, bypasses WM socket! */
    struct orwm_touch_pt pt1m = { .id = 0, .x = 900.0f, .y = 400.0f };
    assert(wl_wm_ipc_dispatch_touch(ORWM_TOUCH_MOVE, 1008, 0, 1, &pt1m) == 1);
    assert_no_data(c, 20);

    /* 3. 2nd finger down -> escalates full multi-touch to WM! */
    struct orwm_touch_pt pts2[2] = {
        { .id = 0, .x = 900.0f, .y = 400.0f },
        { .id = 1, .x = 950.0f, .y = 410.0f },
    };
    assert(wl_wm_ipc_dispatch_touch(ORWM_TOUCH_PTR_DOWN, 1016, 1, 2, pts2) == 0);

    uint8_t tbuf[256];
    struct orwm_hdr thdr;
    assert(read_frame_timeout(c, &thdr, tbuf, sizeof(tbuf), 500));
    assert(thdr.type == ORWM_H2C_TOUCH);
    assert(thdr.len == sizeof(struct orwm_h2c_touch) + 2 * sizeof(struct orwm_touch_pt));
    struct orwm_h2c_touch h2c_t;
    memcpy(&h2c_t, tbuf, sizeof(h2c_t));
    assert(h2c_t.action == ORWM_TOUCH_PTR_DOWN && h2c_t.active_id == 1 && h2c_t.count == 2);
    struct orwm_touch_pt got_pts[2];
    memcpy(got_pts, tbuf + sizeof(h2c_t), sizeof(got_pts));
    assert(got_pts[0].id == 0 && got_pts[1].id == 1 && got_pts[1].x == 950.0f);

    /* 4. 1-finger TOUCH_DOWN inside UNFOCUSED wid1 -> forwarded to WM socket! */
    struct orwm_touch_pt pt_unfoc = { .id = 0, .x = 50.0f, .y = 60.0f };
    assert(wl_wm_ipc_dispatch_touch(ORWM_TOUCH_DOWN, 1050, 0, 1, &pt_unfoc) == 0);
    assert(read_frame_timeout(c, &thdr, tbuf, sizeof(tbuf), 500));
    assert(thdr.type == ORWM_H2C_TOUCH);

    /* 5. Pointer fast-path: MOTION, BTN_DOWN, drag MOTION, BTN_UP, SCROLL inside focused wid2 */
    assert(wl_wm_ipc_dispatch_pointer(ORWM_PTR_MOTION, 1100, 700.0f, 250.0f, 0) == 1);
    assert(wl_wm_ipc_dispatch_pointer(ORWM_PTR_BTN_DOWN, 1105, 700.0f, 250.0f, 0x110) == 1);
    assert(wl_wm_ipc_dispatch_pointer(ORWM_PTR_MOTION, 1110, 900.0f, 400.0f, 0) == 1);
    assert(wl_wm_ipc_dispatch_pointer(ORWM_PTR_BTN_UP, 1115, 900.0f, 400.0f, 0x110) == 1);
    assert(wl_wm_ipc_dispatch_pointer(ORWM_PTR_SCROLL_V, 1120, 900.0f, 400.0f, -15) == 1);
    assert_no_data(c, 20);

    /* 6. Pointer BTN_DOWN on UNFOCUSED wid1 -> forwarded to WM (WM grabs drag until BTN_UP!) */
    assert(wl_wm_ipc_dispatch_pointer(ORWM_PTR_BTN_DOWN, 1200, 100.0f, 100.0f, 0x110) == 0);
    assert(wl_wm_ipc_dispatch_pointer(ORWM_PTR_MOTION, 1205, 700.0f, 250.0f, 0) == 0); /* grabbed by WM! */
    assert(wl_wm_ipc_dispatch_pointer(ORWM_PTR_BTN_UP, 1210, 700.0f, 250.0f, 0x110) == 0);
    struct orwm_h2c_pointer hp;
    assert(read_frame_timeout(c, &thdr, &hp, sizeof(hp), 500) && thdr.type == ORWM_H2C_POINTER && hp.kind == ORWM_PTR_BTN_DOWN);
    assert(read_frame_timeout(c, &thdr, &hp, sizeof(hp), 500) && thdr.type == ORWM_H2C_POINTER && hp.kind == ORWM_PTR_MOTION);
    assert(read_frame_timeout(c, &thdr, &hp, sizeof(hp), 500) && thdr.type == ORWM_H2C_POINTER && hp.kind == ORWM_PTR_BTN_UP);
    /* After WM grab released, fast-path resumes */
    assert(wl_wm_ipc_dispatch_pointer(ORWM_PTR_MOTION, 1215, 700.0f, 250.0f, 0) == 1);

    close(c);
    wl_wm_ipc_stop();
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok, JNI_TRUE, 150) == JNI_TRUE);
    assert(g_wl_gpu.live_gws == 0 && g_wl_gpu.live_grefs == 0);
    cleanup_env();
    printf("  [PASS] Suite 4: hit-rect fast-path (1-finger bypass, 2nd-finger escalate, pointer grab)\n");
}

/* ============================================================================
 * Suite 5: Overlay memfd SCM_RIGHTS attach + full/dirty commit + free + disconnect cleanup
 * ============================================================================ */
static void test_suite5_overlay_scm_rights(void) {
    init_env();
    make_sock_path("s5");

    ANativeWindow enc_nw = { .dummy = 4 };
    jlong tok = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0, 1);
    assert(tok > 0);

    struct orwm_h2c_hello init_h = { .canvas_w = 1920, .canvas_h = 1080, .density_dpi = 320, .refresh_mhz = 120000 };
    assert(wl_wm_ipc_start((uint64_t)tok, g_test_sock, &init_h, &k_test_cbs) == 1);

    int c = connect_wm_client(g_test_sock);
    assert(do_handshake(c, "ov-wm", NULL));
    assert(wait_connected(1, 500));

    /* Create 64x32 RGBA8888 memfd with distinctive pixels at (0,0) and (16,8) */
    const uint32_t w = 64, h = 32, stride = w * 4, bsz = stride * h;
    int mfd = wl_test_make_memfd("wm-ov", bsz, 0xAABBCCDDU);
    uint32_t *mp = mmap(NULL, bsz, PROT_READ | PROT_WRITE, MAP_SHARED, mfd, 0);
    assert(mp != MAP_FAILED);
    mp[8 * w + 16] = 0x11223344U;
    munmap(mp, bsz);

    struct orwm_c2h_overlay_attach oa = {
        .tex_id = 3, .width = w, .height = h, .stride_bytes = stride, .byte_size = bsz,
    };
    send_frame_fd(c, ORWM_C2H_OVERLAY_ATTACH, &oa, sizeof(oa), mfd);
    close(mfd); /* Close client fd immediately; host mmap must keep backing pages alive! */

    /* Full commit */
    struct orwm_c2h_overlay_commit oc_full = { .tex_id = 3, .dirty_x = 0, .dirty_y = 0, .dirty_w = 0, .dirty_h = 0 };
    send_frame(c, ORWM_C2H_OVERLAY_COMMIT, &oc_full, sizeof(oc_full));
    assert(wait_atomic_int(&g_wl_gpu.desk_overlay_upload_count, 1, 500));
    assert(g_wl_gpu.desk_overlay_active_slots == 1);
    assert(g_wl_gpu.desk_overlay_total_bytes == bsz);
    assert(g_wl_gpu.desk_last_ov_first_px == 0xAABBCCDDU);

    /* Partial dirty-rect commit at (16, 8, 32, 16) -> reads pixel (16,8) == 0x11223344 */
    struct orwm_c2h_overlay_commit oc_sub = { .tex_id = 3, .dirty_x = 16, .dirty_y = 8, .dirty_w = 32, .dirty_h = 16 };
    send_frame(c, ORWM_C2H_OVERLAY_COMMIT, &oc_sub, sizeof(oc_sub));
    assert(wait_atomic_int(&g_wl_gpu.desk_overlay_upload_count, 2, 500));
    assert(g_wl_gpu.desk_last_ov_dx == 16 && g_wl_gpu.desk_last_ov_dy == 8 &&
           g_wl_gpu.desk_last_ov_dw == 32 && g_wl_gpu.desk_last_ov_dh == 16);
    assert(g_wl_gpu.desk_last_ov_first_px == 0x11223344U);

    /* Explicit FREE slot 3 */
    struct orwm_c2h_overlay_free of = { .tex_id = 3 };
    send_frame(c, ORWM_C2H_OVERLAY_FREE, &of, sizeof(of));
    struct orwm_c2h_host_action sync_ha = { .action = ORWM_HOST_ACT_HAPTIC_TAP, .arg = 2 };
    send_frame(c, ORWM_C2H_HOST_ACTION, &sync_ha, sizeof(sync_ha));
    assert(wait_cb_cond(&g_cb_host_act_count, 1, 500));
    assert(g_wl_gpu.desk_overlay_active_slots == 0 && g_wl_gpu.desk_overlay_total_bytes == 0);

    /* Attach + commit slot 5, then abruptly disconnect client -> host frees overlays! */
    int mfd2 = wl_test_make_memfd("wm-ov2", bsz, 0x55667788U);
    oa.tex_id = 5;
    send_frame_fd(c, ORWM_C2H_OVERLAY_ATTACH, &oa, sizeof(oa), mfd2);
    close(mfd2);
    oc_full.tex_id = 5;
    send_frame(c, ORWM_C2H_OVERLAY_COMMIT, &oc_full, sizeof(oc_full));
    assert(wait_atomic_int(&g_wl_gpu.desk_overlay_upload_count, 3, 500));
    assert(g_wl_gpu.desk_overlay_active_slots == 1);

    close(c);
    assert(wait_cb_cond(&g_cb_disconn_count, 1, 500));
    assert(g_wl_gpu.desk_overlay_active_slots == 0 && g_wl_gpu.desk_overlay_total_bytes == 0);

    wl_wm_ipc_stop();
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok, JNI_TRUE, 150) == JNI_TRUE);
    assert(g_wl_gpu.live_grefs == 0);
    cleanup_env();
    printf("  [PASS] Suite 5: Overlay SCM_RIGHTS memfd attach, full/dirty commit, free & disconnect cleanup\n");
}

/* ============================================================================
 * Suite 6: Malformed/oversized packet rejection & wedged client overflow disconnect
 * ============================================================================ */
static void test_suite6_validation_and_wedged_overflow(void) {
    init_env();
    make_sock_path("s6");

    ANativeWindow enc_nw = { .dummy = 5 };
    jlong tok = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0, 1);
    assert(tok > 0);

    struct orwm_h2c_hello init_h = { .canvas_w = 1920, .canvas_h = 1080, .density_dpi = 320, .refresh_mhz = 120000 };
    assert(wl_wm_ipc_start((uint64_t)tok, g_test_sock, &init_h, &k_test_cbs) == 1);

    /* Case A: Wrong magic in C2H_HELLO -> immediate disconnect */
    {
        int c = connect_wm_client(g_test_sock);
        struct orwm_hdr hh;
        struct orwm_h2c_hello hbody;
        assert(read_frame_timeout(c, &hh, &hbody, sizeof(hbody), 500));
        struct orwm_c2h_hello bad = { .magic = 0xDEADBEEFU, .proto_ver = ORWM_PROTO_VER };
        send_frame(c, ORWM_C2H_HELLO, &bad, sizeof(bad));
        assert(wait_eof(c, 500));
        assert(wl_wm_ipc_is_connected() == 0);
        close(c);
    }

    /* Case B: Scene sent BEFORE C2H_HELLO -> immediate disconnect */
    {
        int c = connect_wm_client(g_test_sock);
        struct orwm_hdr hh;
        struct orwm_h2c_hello hbody;
        assert(read_frame_timeout(c, &hh, &hbody, sizeof(hbody), 500));
        struct orwm_c2h_scene_hdr sh = { 0 };
        send_frame(c, ORWM_C2H_SUBMIT_SCENE, &sh, sizeof(sh));
        assert(wait_eof(c, 500));
        close(c);
    }

    /* Case C: Oversized payload len > ORWM_MAX_PAYLOAD -> disconnects & resets wants_vsync */
    {
        int c = connect_wm_client(g_test_sock);
        assert(do_handshake(c, "bad-len", NULL));
        assert(wait_connected(1, 500));
        pthread_mutex_lock(&g_cb_mu);
        int prev_disc = g_cb_disconn_count;
        pthread_mutex_unlock(&g_cb_mu);

        /* Arm wants_vsync = 1 first so we verify disconnect resets it */
        struct orwm_c2h_scene_hdr sh = { .flags = ORWM_SCENE_WANTS_VSYNC, .layer_count = 0 };
        send_frame(c, ORWM_C2H_SUBMIT_SCENE, &sh, sizeof(sh));
        assert(wait_atomic_int(&g_wl_gpu.desk_submit_count, 1, 500));
        assert(wl_wm_ipc_wants_vsync() == 1);

        struct orwm_hdr bad_hdr = { .type = ORWM_C2H_SUBMIT_SCENE, .flags = 0, .len = ORWM_MAX_PAYLOAD + 4U };
        write_all(c, &bad_hdr, sizeof(bad_hdr));
        assert(wait_eof(c, 500));
        assert(wait_cb_cond(&g_cb_disconn_count, prev_disc + 1, 500));
        assert(wl_wm_ipc_is_connected() == 0 && wl_wm_ipc_wants_vsync() == 0);
        close(c);
    }

    /* Case D: layer_count > ORWM_MAX_LAYERS -> immediate disconnect */
    {
        int c = connect_wm_client(g_test_sock);
        assert(do_handshake(c, "bad-layers", NULL));
        assert(wait_connected(1, 500));
        struct orwm_c2h_scene_hdr sh = { .layer_count = ORWM_MAX_LAYERS + 1U };
        send_frame(c, ORWM_C2H_SUBMIT_SCENE, &sh, sizeof(sh));
        assert(wait_eof(c, 500));
        close(c);
    }

    /* Case E: hit_rects count > ORWM_MAX_HIT_RECTS -> immediate disconnect */
    {
        int c = connect_wm_client(g_test_sock);
        assert(do_handshake(c, "bad-hits", NULL));
        assert(wait_connected(1, 500));
        struct orwm_c2h_hit_hdr hh = { .count = ORWM_MAX_HIT_RECTS + 1U };
        send_frame(c, ORWM_C2H_SET_HIT_RECTS, &hh, sizeof(hh));
        assert(wait_eof(c, 500));
        close(c);
    }

    /* Case F: OVERLAY_ATTACH without SCM_RIGHTS fd -> immediate disconnect */
    {
        int c = connect_wm_client(g_test_sock);
        assert(do_handshake(c, "bad-ov-nofd", NULL));
        assert(wait_connected(1, 500));
        struct orwm_c2h_overlay_attach oa = { .tex_id = 1, .width = 16, .height = 16, .stride_bytes = 64, .byte_size = 1024 };
        send_frame(c, ORWM_C2H_OVERLAY_ATTACH, &oa, sizeof(oa));
        assert(wait_eof(c, 500));
        close(c);
    }

    /* Case G: OVERLAY_ATTACH with truncated memfd (st_size < byte_size) -> immediate disconnect */
    {
        int c = connect_wm_client(g_test_sock);
        assert(do_handshake(c, "bad-ov-small", NULL));
        assert(wait_connected(1, 500));
        int small_fd = wl_test_make_memfd("small", 128, 0);
        struct orwm_c2h_overlay_attach oa = { .tex_id = 1, .width = 16, .height = 16, .stride_bytes = 64, .byte_size = 1024 };
        send_frame_fd(c, ORWM_C2H_OVERLAY_ATTACH, &oa, sizeof(oa), small_fd);
        close(small_fd);
        assert(wait_eof(c, 500));
        close(c);
    }

    /* Case H: Unknown message type -> immediate disconnect */
    {
        int c = connect_wm_client(g_test_sock);
        assert(do_handshake(c, "bad-type", NULL));
        assert(wait_connected(1, 500));
        send_frame(c, 0x9999, NULL, 0);
        assert(wait_eof(c, 500));
        close(c);
    }

    /* Case I: Wedged WM client (stops reading) -> H2C ring overflows & disconnects without blocking host */
    {
        int c = connect_wm_client(g_test_sock);
        assert(do_handshake(c, "wedged-wm", NULL));
        assert(wait_connected(1, 500));
        pthread_mutex_lock(&g_cb_mu);
        int prev_disc = g_cb_disconn_count;
        pthread_mutex_unlock(&g_cb_mu);

        /* Shrink receive buffer so kernel socket fills rapidly, then blast non-blocking H2C frames */
        int rcv = 4096;
        (void)setsockopt(c, SOL_SOCKET, SO_RCVBUF, &rcv, sizeof(rcv));
        char big_title[512];
        memset(big_title, 'A', sizeof(big_title) - 1);
        big_title[sizeof(big_title) - 1] = '\0';

        uint64_t t0_us = wl_test_now_us();
        for (int i = 0; i < 4000 && wl_wm_ipc_is_connected(); i++) {
            wl_wm_ipc_send_win_meta(1, 1, 0, 800, 600, 0, big_title, "wedged");
        }
        uint64_t elapsed_ms = (wl_test_now_us() - t0_us) / 1000ULL;
        assert(elapsed_ms < 500ULL); /* Host thread NEVER blocked! */
        assert(wait_cb_cond(&g_cb_disconn_count, prev_disc + 1, 1000));
        assert(wl_wm_ipc_is_connected() == 0);
        close(c);
    }

    wl_wm_ipc_stop();
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok, JNI_TRUE, 150) == JNI_TRUE);
    assert(g_wl_gpu.live_grefs == 0);
    cleanup_env();
    printf("  [PASS] Suite 6: Malformed/oversized rejection & wedged client ring overflow disconnect\n");
}

/* JNI delivery must retain the producer's token even during replacement. */
static sem_t wm_delivered;
static jlong old_owner, new_owner;
static int wm_step;

static void check_wm_event(JNIEnv *env, jclass cls, jmethodID mid, va_list ap) {
    (void)env; (void)cls;
    int i = wm_step++;
    assert(va_arg(ap, jlong) == (i < 5 ? old_owner : new_owner));
    int arg = va_arg(ap, jint);
    switch (i) {
    case 0: case 4: case 5: case 7: case 8:
        assert(mid == g_mid_wm_client_state && arg == (i == 0 || i == 5 || i == 8));
        assert(!strcmp((const char *)va_arg(ap, jstring), arg ? "desktop" : ""));
        break;
    case 1: case 6:
        assert(mid == g_mid_wm_focused_win && arg == 41);
        break;
    case 2:
        assert(mid == g_mid_wm_win_action && arg == 41 && va_arg(ap, jint) == ORWM_WIN_ACT_FOCUS);
        break;
    case 3:
        assert(mid == g_mid_wm_host_action && arg == ORWM_HOST_ACT_HAPTIC_TAP && va_arg(ap, jint) == 73);
        break;
    default: assert(0);
    }
    sem_post(&wm_delivered);
}

static jboolean start_ipc(jlong owner) {
    return Java_today_honkai_oronix_WaylandServer_nativeWmIpcStart(
        &g_wl_jni_env, g_cls, owner, (jstring)g_test_sock, 1920, 1080, 160, 60000, 0, 0, 0, 0);
}

static int start_desktop(jlong owner) {
    assert(start_ipc(owner));
    int fd = connect_wm_client(g_test_sock);
    struct orwm_h2c_hello hello;
    assert(do_handshake(fd, "desktop", &hello));
    assert(!hello.ime_bottom && !(hello.flags & ORWM_OUT_FLAG_IME_VISIBLE));
    return fd;
}

static void test_wm_owner(void) {
    alarm(10);
    cleanup_env();
    wl_test_gpu_enable_mock(0);
    wl_test_jni_set_hooks(&(struct wl_test_jni_hooks){ .call_static_void = check_wm_event });
    assert(!sem_init(&wm_delivered, 0, 0));
    make_sock_path("server");
    assert(wl_test_server_start(&g_wl_jni_env, (jclass)1, (jstring)g_test_sock,
                                1920, 1080, 240, 150, 120, 60000));
    make_sock_path("owner");
    jlong generation = wl_test_server_generation();
    ANativeWindow first = {1}, second = {2};
    old_owner = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&first, NULL, 1920, 1080, 60, WLGPU_SINK_MODE_DESKTOP, 0, generation);
    assert(old_owner > 0);
    int a = start_desktop(old_owner);
    struct orwm_c2h_scene_hdr scene = { .focused_win_id = 41 };
    struct orwm_c2h_win_action win = { .win_id = 41, .action = ORWM_WIN_ACT_FOCUS };
    struct orwm_c2h_host_action host = { .action = ORWM_HOST_ACT_HAPTIC_TAP, .arg = 73 };
    send_frame(a, ORWM_C2H_SUBMIT_SCENE, &scene, sizeof(scene));
    send_frame(a, ORWM_C2H_WIN_ACTION, &win, sizeof(win));
    send_frame(a, ORWM_C2H_HOST_ACTION, &host, sizeof(host));
    for (int i = 0; i < 4; i++) assert(!sem_wait(&wm_delivered));

    new_owner = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&second, NULL, 1920, 1080, 60, WLGPU_SINK_MODE_DESKTOP, old_owner, generation);
    assert(new_owner > old_owner);
    assert(!wl_wm_ipc_is_connected() && wait_eof(a, 500));
    assert(!sem_wait(&wm_delivered)); /* A offline before any B start or A stop. */
    assert(access(g_test_sock, F_OK) < 0 && errno == ENOENT);
    int b = start_desktop(new_owner);
    assert(!sem_wait(&wm_delivered)); /* B online */
    assert(!start_ipc(old_owner) && wl_wm_ipc_is_connected());
    assert(!wl_wm_ipc_start(old_owner, g_test_sock, NULL, NULL) && wl_wm_ipc_is_connected());
    assert(!Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, old_owner, JNI_FALSE, 150));
    Java_today_honkai_oronix_WaylandServer_nativeWmIpcStop(&g_wl_jni_env, g_cls, old_owner);
    assert(wl_wm_ipc_is_connected());
    send_frame(b, ORWM_C2H_SUBMIT_SCENE, &scene, sizeof(scene));
    assert(!sem_wait(&wm_delivered));
    Java_today_honkai_oronix_WaylandServer_nativeWmIpcStop(&g_wl_jni_env, g_cls, new_owner);
    assert(!sem_wait(&wm_delivered) && !wl_wm_ipc_is_connected());
    close(a);
    close(b);
    int c = start_desktop(new_owner);
    assert(!sem_wait(&wm_delivered));
    assert(!wl_test_server_stop() && wm_step == 9); /* finish cancels disconnect */
    assert(wait_eof(c, 500) && !wl_wm_ipc_is_connected());
    assert(!g_wl_gpu.live_grefs && !g_wl_gpu.sink_open);
    close(c);
    sem_destroy(&wm_delivered);
    alarm(0);
    puts("  [PASS] Suite 7: WM JNI owner token and conditional stop");
}

static sem_t disconnecting, resume_disconnect;

static void pause_disconnect(int64_t owner, int connected, const char *name) {
    (void)owner; (void)name;
    if (connected) return;
    assert(!sem_post(&disconnecting));
    assert(!sem_wait(&resume_disconnect));
}

static void *restart_ipc(void *result) {
    *(jboolean *)result = start_ipc(old_owner);
    return NULL;
}

static void test_revoke_during_join(int stop_run) {
    alarm(10);
    init_env();
    make_sock_path("restart");
    assert(!sem_init(&disconnecting, 0, 0) && !sem_init(&resume_disconnect, 0, 0));
    ANativeWindow nw = {1};
    old_owner = open_sink(&nw, 0);
    struct wl_wm_ipc_cbs cbs = { .on_client_state = pause_disconnect };
    assert(old_owner > 0 && wl_wm_ipc_start(old_owner, g_test_sock, NULL, &cbs));
    int fd = connect_wm_client(g_test_sock);
    assert(do_handshake(fd, "restart", NULL) && wait_connected(1, 500));

    pthread_t thread;
    jboolean started = JNI_TRUE;
    assert(!pthread_create(&thread, NULL, restart_ipc, &started));
    assert(!sem_wait(&disconnecting)); /* Restart holds ctl_lock while joining. */
    assert(!Java_today_honkai_oronix_WaylandServer_nativeInitGpu(&g_wl_jni_env, g_cls, NULL, 0));
    if (stop_run) Java_today_honkai_oronix_WaylandServer_nativeRequestStop(&g_wl_jni_env, g_cls);
    else assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, old_owner, JNI_FALSE, 150));
    assert(!sem_post(&resume_disconnect));
    assert(!pthread_join(thread, NULL) && !started);
    assert(access(g_test_sock, F_OK) < 0 && errno == ENOENT);
    if (stop_run) assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, old_owner, JNI_FALSE, 150));
    close(fd);
    sem_destroy(&disconnecting);
    sem_destroy(&resume_disconnect);
    cleanup_env();
    alarm(0);
}

static void test_sink_retirement(int replace) {
    init_env();
    make_sock_path("retire");
    ANativeWindow a = {1}, b = {2};
    jlong owner = open_sink(&a, 0);
    assert(owner > 0 && wl_wm_ipc_start(owner, g_test_sock, NULL, &k_test_cbs));
    int fd = connect_wm_client(g_test_sock);
    assert(do_handshake(fd, "retire", NULL) && wait_connected(1, 500));
    if (replace) {
        g_wl_gpu.sink_open_fail = 1; /* Replacement failed after retiring A. */
        assert(!open_sink(&b, owner));
        g_wl_gpu.sink_open_fail = 0;
    } else {
        assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
            &g_wl_jni_env, g_cls, owner, JNI_FALSE, 150));
    }
    assert(!g_wl_gpu.sink_open && !wl_wm_ipc_is_connected());
    assert(wait_eof(fd, 500) && wait_cb_cond(&g_cb_disconn_count, 1, 500));
    assert(access(g_test_sock, F_OK) < 0 && errno == ENOENT);
    assert(!start_ipc(owner));
    wl_wm_ipc_stop_owner(owner);
    close(fd);
    cleanup_env();
}

int main(void) {
    printf("Running wl_wm_ipc_test (9 suites)...\n");
    test_suite1_handshake_and_reconnect();
    test_suite2_submit_scene_and_vsync_gating();
    test_suite3_configure_wins_routing_and_actions();
    test_suite4_hit_rect_fast_path();
    test_suite5_overlay_scm_rights();
    test_suite6_validation_and_wedged_overflow();
    test_wm_owner();
    test_revoke_during_join(0);
    test_revoke_during_join(1);
    puts("  [PASS] Suite 8: sink close and run stop during WM restart");
    test_sink_retirement(0);
    test_sink_retirement(1);
    puts("  [PASS] Suite 9: sink close and failed replacement revoke active WM");
    printf("ALL wl_wm_ipc_test checks passed! (9/9 suites)\n");
    return 0;
}
