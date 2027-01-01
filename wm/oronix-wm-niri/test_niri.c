/*
 * End-to-end Unix-socket integration test for oronix-wm-niri (oronix-wm-v1).
 */
#define _POSIX_C_SOURCE 200809L

#include "oronix_wm_proto.h"

#include <errno.h>
#include <math.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

#define KEY_ESC   1U
#define KEY_Q     16U
#define KEY_E     18U
#define KEY_R     19U
#define KEY_A     30U
#define KEY_H     35U
#define KEY_L     38U
#define MOD_SHIFT 0x01U
#define MOD_SUPER 0x40U

#define CHECK(cond) do { \
    if (!(cond)) { \
        fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
        exit(1); \
    } \
} while (0)

struct test_host {
    int fd;

    /* Latest snapshots observed from WM */
    int has_scene;
    struct orwm_c2h_scene_hdr scene_hdr;
    struct orwm_layer         scene_layers[ORWM_MAX_LAYERS];

    int has_cfg;
    uint32_t            cfg_count;
    struct orwm_win_cfg cfgs[ORWM_MAX_WINS];

    int has_hit;
    uint32_t             hit_count;
    struct orwm_hit_rect hits[ORWM_MAX_HIT_RECTS];

    /* Event counters & last values */
    int n_host_act, n_win_act, n_route_key, n_route_touch, n_route_ptr;
    struct orwm_c2h_host_action   host_acts[32];
    struct orwm_c2h_win_action    win_acts[32];
    struct orwm_c2h_route_key     route_keys[32];
    struct orwm_c2h_route_touch   last_touch;
    struct orwm_c2h_route_pointer last_ptr;
};

static uint8_t g_buf[ORWM_MAX_PAYLOAD];

static void write_all(int fd, const void *data, size_t len) {
    const uint8_t *p = (const uint8_t *)data;
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, p + off, len - off);
        CHECK(n > 0 || (n < 0 && errno == EINTR));
        if (n > 0) off += (size_t)n;
    }
}

static void send_h2c(int fd, uint16_t type, const void *payload, uint32_t len) {
    struct orwm_hdr h = { .type = type, .flags = 0, .len = len };
    write_all(fd, &h, sizeof(h));
    if (len > 0 && payload) write_all(fd, payload, len);
}

static int read_exact_to(int fd, uint8_t *dst, size_t len, int timeout_ms) {
    size_t off = 0;
    while (off < len) {
        struct pollfd pfd = { .fd = fd, .events = POLLIN, .revents = 0 };
        int r = poll(&pfd, 1, timeout_ms);
        if (r == 0) return 0; /* timeout */
        if (r < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        ssize_t n = read(fd, dst + off, len - off);
        if (n > 0) off += (size_t)n;
        else if (n == 0) return -1;
        else if (errno != EINTR) return -1;
    }
    return 1;
}

static void check_column_clips(const struct test_host *h) {
    uint32_t flags = ORWM_LFLAG_CLIP_RECT | ORWM_LFLAG_CLIP_ROUNDED | ORWM_LFLAG_INCLUDE_POPUPS;
    for (uint32_t i = 0; i < h->scene_hdr.layer_count; i++) {
        const struct orwm_layer *l = &h->scene_layers[i];
        if (l->i[ORWM_LI_TYPE] != ORWM_LAYER_WAYLAND_WINDOW) continue;
        CHECK(((uint32_t)l->i[ORWM_LI_FLAGS] & flags) == flags);
        CHECK(l->f[ORWM_LF_CLIP_X] == l->f[ORWM_LF_DST_X]);
        CHECK(l->f[ORWM_LF_CLIP_Y] == l->f[ORWM_LF_DST_Y]);
        CHECK(l->f[ORWM_LF_CLIP_W] == l->f[ORWM_LF_DST_W] && l->f[ORWM_LF_CLIP_W] > 0);
        CHECK(l->f[ORWM_LF_CLIP_H] == l->f[ORWM_LF_DST_H] && l->f[ORWM_LF_CLIP_H] > 0);
    }
}

static int read_one_msg(struct test_host *h, uint16_t *out_type, int timeout_ms) {
    struct orwm_hdr hdr;
    int r = read_exact_to(h->fd, (uint8_t *)&hdr, sizeof(hdr), timeout_ms);
    if (r <= 0) return r;
    CHECK(hdr.len <= ORWM_MAX_PAYLOAD);
    if (hdr.len > 0) CHECK(read_exact_to(h->fd, g_buf, hdr.len, 1000) == 1);
    if (out_type) *out_type = hdr.type;

    switch (hdr.type) {
    case ORWM_C2H_SUBMIT_SCENE: {
        CHECK(hdr.len >= sizeof(struct orwm_c2h_scene_hdr));
        memcpy(&h->scene_hdr, g_buf, sizeof(h->scene_hdr));
        CHECK(h->scene_hdr.layer_count <= ORWM_MAX_LAYERS);
        CHECK(hdr.len == sizeof(h->scene_hdr) + h->scene_hdr.layer_count * sizeof(struct orwm_layer));
        if (h->scene_hdr.layer_count > 0) {
            memcpy(h->scene_layers, g_buf + sizeof(h->scene_hdr),
                   h->scene_hdr.layer_count * sizeof(struct orwm_layer));
        }
        check_column_clips(h);
        h->has_scene = 1;
        break;
    }
    case ORWM_C2H_CONFIGURE_WINS: {
        struct orwm_c2h_cfg_hdr ch;
        CHECK(hdr.len >= sizeof(ch));
        memcpy(&ch, g_buf, sizeof(ch));
        CHECK(ch.count <= ORWM_MAX_WINS);
        CHECK(hdr.len == sizeof(ch) + ch.count * sizeof(struct orwm_win_cfg));
        h->cfg_count = ch.count;
        if (ch.count > 0) memcpy(h->cfgs, g_buf + sizeof(ch), ch.count * sizeof(struct orwm_win_cfg));
        h->has_cfg = 1;
        break;
    }
    case ORWM_C2H_SET_HIT_RECTS: {
        struct orwm_c2h_hit_hdr hh;
        CHECK(hdr.len >= sizeof(hh));
        memcpy(&hh, g_buf, sizeof(hh));
        CHECK(hh.count <= ORWM_MAX_HIT_RECTS);
        CHECK(hdr.len == sizeof(hh) + hh.count * sizeof(struct orwm_hit_rect));
        h->hit_count = hh.count;
        if (hh.count > 0) memcpy(h->hits, g_buf + sizeof(hh), hh.count * sizeof(struct orwm_hit_rect));
        h->has_hit = 1;
        break;
    }
    case ORWM_C2H_HOST_ACTION: {
        struct orwm_c2h_host_action a;
        CHECK(hdr.len == sizeof(a));
        memcpy(&a, g_buf, sizeof(a));
        if (h->n_host_act < 32) h->host_acts[h->n_host_act++] = a;
        break;
    }
    case ORWM_C2H_WIN_ACTION: {
        struct orwm_c2h_win_action a;
        CHECK(hdr.len == sizeof(a));
        memcpy(&a, g_buf, sizeof(a));
        if (h->n_win_act < 32) h->win_acts[h->n_win_act++] = a;
        break;
    }
    case ORWM_C2H_ROUTE_KEY: {
        struct orwm_c2h_route_key k;
        CHECK(hdr.len == sizeof(k));
        memcpy(&k, g_buf, sizeof(k));
        if (h->n_route_key < 32) h->route_keys[h->n_route_key++] = k;
        break;
    }
    case ORWM_C2H_ROUTE_TOUCH: {
        CHECK(hdr.len == sizeof(h->last_touch));
        memcpy(&h->last_touch, g_buf, sizeof(h->last_touch));
        h->n_route_touch++;
        break;
    }
    case ORWM_C2H_ROUTE_POINTER: {
        CHECK(hdr.len == sizeof(h->last_ptr));
        memcpy(&h->last_ptr, g_buf, sizeof(h->last_ptr));
        h->n_route_ptr++;
        break;
    }
    default:
        break;
    }
    return 1;
}

static void drain_msgs(struct test_host *h, int first_ms, int quiet_ms) {
    uint16_t t;
    int r = read_one_msg(h, &t, first_ms);
    CHECK(r >= 0);
    if (r == 0) return;
    while (read_one_msg(h, &t, quiet_ms) == 1) {}
}

static void clear_events(struct test_host *h) {
    h->n_host_act = h->n_win_act = h->n_route_key = h->n_route_touch = h->n_route_ptr = 0;
}

static int has_host_action(const struct test_host *h, uint32_t act) {
    for (int i = 0; i < h->n_host_act; i++) {
        if (h->host_acts[i].action == act) return 1;
    }
    return 0;
}

static int has_win_action(const struct test_host *h, uint32_t wid, uint32_t act) {
    for (int i = 0; i < h->n_win_act; i++) {
        if (h->win_acts[i].win_id == wid && h->win_acts[i].action == act) return 1;
    }
    return 0;
}

static const struct orwm_win_cfg *find_cfg(const struct test_host *h, uint32_t wid) {
    for (uint32_t i = 0; i < h->cfg_count; i++) {
        if (h->cfgs[i].win_id == wid) return &h->cfgs[i];
    }
    return NULL;
}

static const struct orwm_layer *find_win_layer(const struct test_host *h, uint32_t wid) {
    for (uint32_t i = 0; i < h->scene_hdr.layer_count; i++) {
        if (h->scene_layers[i].i[ORWM_LI_TYPE] == ORWM_LAYER_WAYLAND_WINDOW &&
            (uint32_t)h->scene_layers[i].i[ORWM_LI_TARGET_ID] == wid) {
            return &h->scene_layers[i];
        }
    }
    return NULL;
}

static void send_win_open(int fd, uint32_t wid) {
    struct orwm_h2c_win_meta m;
    memset(&m, 0, sizeof(m));
    m.win_id = wid;
    m.client_w = 800;
    m.client_h = 600;
    send_h2c(fd, ORWM_H2C_WIN_OPEN, &m, sizeof(m));
}

static void send_touch(int fd, uint32_t action, uint32_t time_ms, uint32_t active_id,
                       uint32_t count, const struct orwm_touch_pt *pts) {
    struct {
        struct orwm_h2c_touch hdr;
        struct orwm_touch_pt  pts[ORWM_MAX_TOUCH];
    } pkt;
    pkt.hdr = (struct orwm_h2c_touch){
        .action = action, .time_ms = time_ms, .active_id = active_id, .count = count,
    };
    if (count > 0) memcpy(pkt.pts, pts, count * sizeof(pts[0]));
    send_h2c(fd, ORWM_H2C_TOUCH, &pkt, (uint32_t)(sizeof(pkt.hdr) + count * sizeof(pts[0])));
}

static void test_ime_output(struct test_host *h) {
    struct orwm_h2c_output out = {
        .canvas_w = 1920, .canvas_h = 1080, .density_dpi = 320, .refresh_mhz = 120000,
        .safe_t = 40, .safe_b = 24,
    };
    CHECK(h->hit_count == 1 && h->hits[0].win_id == 202);
    struct orwm_hit_rect hit = h->hits[0];
    uint32_t epoch = h->scene_hdr.layout_epoch;
    CHECK(hit.dst_y == 140 && hit.dst_h == 896 && hit.log_h == 448);

    /* Close, reopen, change height and toggle visibility independently of the inset. */
    const struct { uint32_t bottom, flags; } steps[] = {
        { 0, 0 }, { 420, ORWM_OUT_FLAG_IME_VISIBLE }, { 540, ORWM_OUT_FLAG_IME_VISIBLE },
        { 540, 0 }, { 0, 0 }, { 420, ORWM_OUT_FLAG_IME_VISIBLE },
    };
    clear_events(h);
    for (size_t i = 0; i < sizeof(steps) / sizeof(steps[0]); i++) {
        out.ime_bottom = steps[i].bottom;
        out.flags = steps[i].flags;
        send_h2c(h->fd, ORWM_H2C_OUTPUT, &out, sizeof(out));

        /* The next reply must be this pointer motion, with no intervening scene,
         * configure, focus/IME action or hit update. Probe inside the covered area. */
        struct orwm_h2c_pointer p = {
            .kind = ORWM_PTR_MOTION, .time_ms = 550 + (uint32_t)i,
            .x = hit.dst_x + hit.dst_w * 0.5f, .y = hit.dst_y + hit.dst_h - 2,
        };
        send_h2c(h->fd, ORWM_H2C_POINTER, &p, sizeof(p));
        uint16_t type;
        CHECK(read_one_msg(h, &type, 1000) == 1 && type == ORWM_C2H_ROUTE_POINTER);
        CHECK(h->last_ptr.win_id == hit.win_id && h->last_ptr.kind == ORWM_PTR_MOTION);
        CHECK(h->last_ptr.time_ms == p.time_ms && h->last_ptr.local_y == hit.log_h - 1);
    }

    /* Real geometry changes still reconfigure both windows while the IME is up. */
    out.canvas_h -= 100;
    out.ime_bottom = 500;
    send_h2c(h->fd, ORWM_H2C_OUTPUT, &out, sizeof(out));
    drain_msgs(h, 500, 20);
    CHECK(h->scene_hdr.layout_epoch == epoch + 1);
    CHECK(h->scene_hdr.focused_win_id == hit.win_id && h->n_win_act == 0);
    CHECK(h->cfg_count == 2 && h->cfgs[0].log_h == 398 && h->cfgs[1].log_h == 398);
    CHECK(h->hit_count == 1 && h->hits[0].win_id == hit.win_id);
    CHECK(h->hits[0].dst_h == 796 && h->hits[0].log_h == 398);
    const struct orwm_layer *layer = find_win_layer(h, hit.win_id);
    CHECK(layer && layer->f[ORWM_LF_DST_Y] == hit.dst_y && layer->f[ORWM_LF_DST_H] == 796);

    out.safe_b += 20;
    send_h2c(h->fd, ORWM_H2C_OUTPUT, &out, sizeof(out));
    drain_msgs(h, 500, 20);
    CHECK(h->scene_hdr.layout_epoch == epoch + 2);
    CHECK(h->hit_count == 1 && h->hits[0].dst_h == 776 && h->hits[0].log_h == 388);
    CHECK(h->cfg_count == 2 && h->cfgs[1].log_h == 388);
}

static void send_key_tap(int fd, uint32_t key, uint32_t mods, uint32_t time_ms) {
    struct orwm_h2c_key k = {
        .time_ms = time_ms, .evdev_key = key, .state = 1, .mods_depressed = mods, .mods_locked = 0,
    };
    send_h2c(fd, ORWM_H2C_KEY, &k, sizeof(k));
    k.state = 0;
    k.time_ms = time_ms + 10;
    send_h2c(fd, ORWM_H2C_KEY, &k, sizeof(k));
}

static int drive_vsync_until_settled(struct test_host *h, uint64_t *now_ns) {
    int ticks = 0;
    while ((h->scene_hdr.flags & ORWM_SCENE_WANTS_VSYNC) && ticks < 240) {
        *now_ns += 8333333ULL; /* 120 Hz */
        struct orwm_h2c_vsync v = {
            .now_lo = (uint32_t)(*now_ns & 0xFFFFFFFFULL),
            .now_hi = (uint32_t)(*now_ns >> 32),
        };
        send_h2c(h->fd, ORWM_H2C_VSYNC, &v, sizeof(v));
        drain_msgs(h, 500, 10);
        ticks++;
    }
    return ticks;
}

struct wm_proc_result {
    int  exited;
    int  exit_code;
    char stdout_buf[256];
    char stderr_buf[2048];
};

static void drain_two_pipes(int out_fd, char *out_buf, size_t out_cap,
                            int err_fd, char *err_buf, size_t err_cap) {
    size_t out_len = 0, err_len = 0;
    out_buf[0] = '\0';
    err_buf[0] = '\0';
    struct pollfd pfds[2] = {
        { .fd = out_fd, .events = POLLIN, .revents = 0 },
        { .fd = err_fd, .events = POLLIN, .revents = 0 },
    };
    int open_cnt = 2;
    while (open_cnt > 0) {
        int pr = poll(pfds, 2, 5000);
        CHECK(pr > 0 || (pr < 0 && errno == EINTR));
        if (pr < 0) continue;
        for (int i = 0; i < 2; i++) {
            if (pfds[i].fd < 0 || !pfds[i].revents) continue;
            char tmp[512];
            ssize_t n = read(pfds[i].fd, tmp, sizeof(tmp));
            if (n > 0) {
                char *dst = (i == 0) ? out_buf : err_buf;
                size_t cap = (i == 0) ? out_cap : err_cap;
                size_t *len = (i == 0) ? &out_len : &err_len;
                size_t avail = (cap > 1 && *len < cap - 1) ? (cap - 1 - *len) : 0;
                size_t copy = (size_t)n < avail ? (size_t)n : avail;
                if (copy > 0) {
                    memcpy(dst + *len, tmp, copy);
                    *len += copy;
                    dst[*len] = '\0';
                }
            } else if (n == 0 || (n < 0 && errno != EINTR)) {
                close(pfds[i].fd);
                pfds[i].fd = -1;
                open_cnt--;
            }
        }
    }
}

static struct wm_proc_result run_wm_capture(const char *cli_sock,
                                            const char *env_sock,
                                            const char *env_retries,
                                            const char *env_delay_ms) {
    int out_pipe[2], err_pipe[2];
    CHECK(pipe(out_pipe) == 0);
    CHECK(pipe(err_pipe) == 0);

    pid_t pid = fork();
    CHECK(pid >= 0);
    if (pid == 0) {
        close(out_pipe[0]);
        close(err_pipe[0]);
        if (dup2(out_pipe[1], STDOUT_FILENO) < 0 || dup2(err_pipe[1], STDERR_FILENO) < 0) _exit(126);
        close(out_pipe[1]);
        close(err_pipe[1]);

        if (env_sock) setenv(ORWM_ENV_SOCKET, env_sock, 1);
        else unsetenv(ORWM_ENV_SOCKET);

        if (env_retries) setenv("ORONIX_WM_CONNECT_RETRIES", env_retries, 1);
        else unsetenv("ORONIX_WM_CONNECT_RETRIES");

        if (env_delay_ms) setenv("ORONIX_WM_CONNECT_DELAY_MS", env_delay_ms, 1);
        else unsetenv("ORONIX_WM_CONNECT_DELAY_MS");

        if (cli_sock) {
            execl("./oronix-wm-niri", "oronix-wm-niri", "--socket", cli_sock, (char *)NULL);
        } else {
            execl("./oronix-wm-niri", "oronix-wm-niri", (char *)NULL);
        }
        perror("execl");
        _exit(127);
    }

    close(out_pipe[1]);
    close(err_pipe[1]);

    struct wm_proc_result res;
    memset(&res, 0, sizeof(res));
    drain_two_pipes(out_pipe[0], res.stdout_buf, sizeof(res.stdout_buf),
                    err_pipe[0], res.stderr_buf, sizeof(res.stderr_buf));

    int status = 0;
    CHECK(waitpid(pid, &status, 0) == pid);
    res.exited = WIFEXITED(status) ? 1 : 0;
    res.exit_code = res.exited ? WEXITSTATUS(status) : -1;
    return res;
}

static void test_connect_diagnostics(const char *dir_tmpl) {
    char errno_tok[32];

    /* 1. Nonexistent socket via ORONIX_WM_SOCKET -> ENOENT + path + retry count + >= v0.5.9 hint */
    char missing_sock[256];
    snprintf(missing_sock, sizeof(missing_sock), "%s/nonexistent.sock", dir_tmpl);
    struct wm_proc_result r1 = run_wm_capture(NULL, missing_sock, "3", "1");
    CHECK(r1.exited && r1.exit_code == 1);
    CHECK(r1.stdout_buf[0] == '\0');
    CHECK(strstr(r1.stderr_buf, missing_sock) != NULL);
    CHECK(strstr(r1.stderr_buf, "ORONIX_WM_SOCKET") != NULL);
    CHECK(strstr(r1.stderr_buf, "3 attempts") != NULL);
    CHECK(strstr(r1.stderr_buf, "ENOENT") != NULL);
    CHECK(strstr(r1.stderr_buf, strerror(ENOENT)) != NULL);
    snprintf(errno_tok, sizeof(errno_tok), "errno=%d", ENOENT);
    CHECK(strstr(r1.stderr_buf, errno_tok) != NULL);
    CHECK(strstr(r1.stderr_buf, "Oronix >= v0.5.9") != NULL);
    CHECK(strstr(r1.stderr_buf, "Desktop WM host") != NULL);

    /* 2. Exact-boundary overlong socket path (strlen == sizeof(sun_path)) -> immediate ENAMETOOLONG */
    struct sockaddr_un sample_addr;
    size_t sun_cap = sizeof(sample_addr.sun_path);
    char exact_long[256];
    CHECK(sun_cap < sizeof(exact_long));
    int pfx_len = snprintf(exact_long, sizeof(exact_long), "%s/", dir_tmpl);
    CHECK(pfx_len > 0 && (size_t)pfx_len < sun_cap);
    memset(exact_long + pfx_len, 'a', sun_cap - (size_t)pfx_len);
    exact_long[sun_cap] = '\0';
    CHECK(strlen(exact_long) == sun_cap);

    struct wm_proc_result r2 = run_wm_capture(exact_long, NULL, NULL, NULL);
    CHECK(r2.exited && r2.exit_code == 1);
    CHECK(r2.stdout_buf[0] == '\0');
    CHECK(strstr(r2.stderr_buf, exact_long) != NULL);
    CHECK(strstr(r2.stderr_buf, "--socket") != NULL);
    CHECK(strstr(r2.stderr_buf, "ENAMETOOLONG") != NULL);
    CHECK(strstr(r2.stderr_buf, strerror(ENAMETOOLONG)) != NULL);
    snprintf(errno_tok, sizeof(errno_tok), "errno=%d", ENAMETOOLONG);
    CHECK(strstr(r2.stderr_buf, errno_tok) != NULL);
    CHECK(strstr(r2.stderr_buf, "Oronix >= v0.5.9") != NULL);

    /* 3. Very long socket path (512 bytes) -> ENAMETOOLONG without truncating error/hint */
    char huge_long[513];
    pfx_len = snprintf(huge_long, sizeof(huge_long), "%s/", dir_tmpl);
    CHECK(pfx_len > 0 && pfx_len < 128);
    memset(huge_long + pfx_len, 'b', 512 - (size_t)pfx_len);
    huge_long[512] = '\0';

    struct wm_proc_result r3 = run_wm_capture(huge_long, NULL, NULL, NULL);
    CHECK(r3.exited && r3.exit_code == 1);
    CHECK(r3.stdout_buf[0] == '\0');
    CHECK(strstr(r3.stderr_buf, "...") != NULL);
    CHECK(strstr(r3.stderr_buf, "ENAMETOOLONG") != NULL);
    CHECK(strstr(r3.stderr_buf, errno_tok) != NULL);
    CHECK(strstr(r3.stderr_buf, "Oronix >= v0.5.9") != NULL);

    /* 4. Non-retriable connect error (ENOTDIR) -> fails immediately on attempt 1 with preserved errno */
    char not_dir_file[256], not_dir_sock[280];
    snprintf(not_dir_file, sizeof(not_dir_file), "%s/plain_file", dir_tmpl);
    FILE *fp = fopen(not_dir_file, "wb");
    CHECK(fp != NULL);
    CHECK(fclose(fp) == 0);
    snprintf(not_dir_sock, sizeof(not_dir_sock), "%s/wm.sock", not_dir_file);

    struct wm_proc_result r4 = run_wm_capture(not_dir_sock, NULL, NULL, NULL);
    CHECK(r4.exited && r4.exit_code == 1);
    CHECK(r4.stdout_buf[0] == '\0');
    CHECK(strstr(r4.stderr_buf, not_dir_sock) != NULL);
    CHECK(strstr(r4.stderr_buf, "1 attempt") != NULL);
    CHECK(strstr(r4.stderr_buf, "ENOTDIR") != NULL);
    snprintf(errno_tok, sizeof(errno_tok), "errno=%d", ENOTDIR);
    CHECK(strstr(r4.stderr_buf, errno_tok) != NULL);
    CHECK(unlink(not_dir_file) == 0);

    /* 5. Stale bound socket -> ECONNREFUSED retry exhaustion + diagnostic */
    char stale_sock[256];
    snprintf(stale_sock, sizeof(stale_sock), "%s/stale.sock", dir_tmpl);
    int sfd = socket(AF_UNIX, SOCK_STREAM, 0);
    CHECK(sfd >= 0);
    struct sockaddr_un saddr;
    memset(&saddr, 0, sizeof(saddr));
    saddr.sun_family = AF_UNIX;
    CHECK(strlen(stale_sock) < sizeof(saddr.sun_path));
    memcpy(saddr.sun_path, stale_sock, strlen(stale_sock) + 1);
    CHECK(bind(sfd, (struct sockaddr *)&saddr, sizeof(saddr)) == 0);
    close(sfd);

    struct wm_proc_result r5 = run_wm_capture(stale_sock, NULL, "2", "1");
    CHECK(r5.exited && r5.exit_code == 1);
    CHECK(r5.stdout_buf[0] == '\0');
    CHECK(strstr(r5.stderr_buf, stale_sock) != NULL);
    CHECK(strstr(r5.stderr_buf, "2 attempts") != NULL);
    CHECK(strstr(r5.stderr_buf, "ECONNREFUSED") != NULL);
    snprintf(errno_tok, sizeof(errno_tok), "errno=%d", ECONNREFUSED);
    CHECK(strstr(r5.stderr_buf, errno_tok) != NULL);
    CHECK(strstr(r5.stderr_buf, "Oronix >= v0.5.9") != NULL);
    CHECK(unlink(stale_sock) == 0);

    /* 6. Default path reporting when ORONIX_WM_SOCKET is unset (skip if a real host socket exists) */
    const char *def_sock = "/run/user/0/" ORWM_SOCKET_NAME;
    if (access(def_sock, F_OK) != 0) {
        struct wm_proc_result r6 = run_wm_capture(NULL, NULL, "2", "1");
        CHECK(r6.exited && r6.exit_code == 1);
        CHECK(r6.stdout_buf[0] == '\0');
        CHECK(strstr(r6.stderr_buf, def_sock) != NULL);
        CHECK(strstr(r6.stderr_buf, "default path") != NULL);
        CHECK(strstr(r6.stderr_buf, "ORONIX_WM_SOCKET unset") != NULL);
        CHECK(strstr(r6.stderr_buf, "errno=") != NULL);
        CHECK(strstr(r6.stderr_buf, "Oronix >= v0.5.9") != NULL);
    }
}

int main(void) {
    signal(SIGPIPE, SIG_IGN);

    const char *tmpdir = getenv("TMPDIR");
    if (!tmpdir || !tmpdir[0]) tmpdir = "/tmp";
    char dir_tmpl[128];
    snprintf(dir_tmpl, sizeof(dir_tmpl), "%s/orwm-test-XXXXXX", tmpdir);
    CHECK(mkdtemp(dir_tmpl) != NULL);

    /* 0. Fast connection-error & diagnostic regression checks */
    test_connect_diagnostics(dir_tmpl);

    char sock_path[256];
    snprintf(sock_path, sizeof(sock_path), "%s/wm.sock", dir_tmpl);

    int lfd = socket(AF_UNIX, SOCK_STREAM, 0);
    CHECK(lfd >= 0);
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    CHECK(strlen(sock_path) < sizeof(addr.sun_path));
    strncpy(addr.sun_path, sock_path, sizeof(addr.sun_path) - 1);
    CHECK(bind(lfd, (struct sockaddr *)&addr, sizeof(addr)) == 0);
    CHECK(listen(lfd, 4) == 0);

    pid_t pid = fork();
    CHECK(pid >= 0);
    if (pid == 0) {
        close(lfd);
        execl("./oronix-wm-niri", "oronix-wm-niri", "--socket", sock_path, (char *)NULL);
        perror("execl");
        _exit(127);
    }

    struct pollfd apfd = { .fd = lfd, .events = POLLIN, .revents = 0 };
    CHECK(poll(&apfd, 1, 3000) == 1);
    int cfd = accept(lfd, NULL, NULL);
    CHECK(cfd >= 0);

    struct test_host H;
    memset(&H, 0, sizeof(H));
    H.fd = cfd;

    /* 1. Verify C2H_HELLO */
    uint16_t type = 0;
    CHECK(read_one_msg(&H, &type, 1000) == 1);
    CHECK(type == ORWM_C2H_HELLO);
    struct orwm_c2h_hello c_hi;
    memcpy(&c_hi, g_buf, sizeof(c_hi));
    CHECK(c_hi.magic == ORWM_MAGIC);
    CHECK(c_hi.proto_ver == ORWM_PROTO_VER);
    CHECK((c_hi.caps & ORWM_CAP_HIT_FASTPATH) != 0);
    CHECK(strcmp(c_hi.name, "oronix-wm-niri") == 0);

    /* 2. Send H2C_HELLO (1920x1080 landscape, 320 dpi -> density 2.0, scale120 240, 120Hz) */
    struct orwm_h2c_hello h_hi = {
        .magic = ORWM_MAGIC, .proto_ver = ORWM_PROTO_VER,
        .canvas_w = 1920, .canvas_h = 1080, .density_dpi = 320, .refresh_mhz = 120000,
        .safe_l = 0, .safe_t = 40, .safe_r = 0, .safe_b = 24,
        .ime_bottom = 420, .flags = ORWM_OUT_FLAG_IME_VISIBLE,
    };
    send_h2c(cfd, ORWM_H2C_HELLO, &h_hi, sizeof(h_hi));
    drain_msgs(&H, 1000, 20);
    CHECK(H.has_scene && H.scene_hdr.layer_count >= 5);
    CHECK(H.scene_hdr.focused_win_id == 0);
    CHECK((H.scene_hdr.flags & ORWM_SCENE_WANTS_VSYNC) == 0);
    CHECK(H.scene_layers[0].i[ORWM_LI_TYPE] == ORWM_LAYER_SOLID_RECT);
    CHECK((uint32_t)H.scene_layers[0].i[ORWM_LI_COLOR0_ARGB] == 0xFF0E131DU);
    CHECK((uint32_t)H.scene_layers[0].i[ORWM_LI_COLOR1_ARGB] == 0xFF1A2234U);
    CHECK(((uint32_t)H.scene_layers[0].i[ORWM_LI_FLAGS] & ORWM_LFLAG_OPAQUE) != 0);
    CHECK(H.has_hit && H.hit_count == 0);

    /* 3. Empty-state center tap -> OPEN_LAUNCHER */
    clear_events(&H);
    struct orwm_touch_pt center_pt = { .id = 0, .x = 960.0f, .y = 540.0f };
    send_touch(cfd, ORWM_TOUCH_DOWN, 100, 0, 1, &center_pt);
    send_touch(cfd, ORWM_TOUCH_UP,   120, 0, 1, &center_pt);
    drain_msgs(&H, 500, 20);
    CHECK(has_host_action(&H, ORWM_HOST_ACT_OPEN_LAUNCHER));

    /* 4. Open 2 windows -> verify CONFIGURE_WINS, SUBMIT_SCENE, WANTS_VSYNC, VSync settle & HIT_RECTS */
    clear_events(&H);
    send_win_open(cfd, 101);
    drain_msgs(&H, 500, 20);
    CHECK(has_win_action(&H, 101, ORWM_WIN_ACT_FOCUS));
    CHECK(has_win_action(&H, 101, ORWM_WIN_ACT_SET_IME_TARGET));
    CHECK(H.cfg_count == 1 && H.cfgs[0].win_id == 101 && H.cfgs[0].scale120 == 240);
    CHECK((H.cfgs[0].wm_flags & ORWM_STATE_ACTIVATED) != 0);
    CHECK(H.hit_count == 1 && H.hits[0].win_id == 101);
    /* The initial HELLO already has a visible IME. Only safe insets reduce the column. */
    CHECK(H.hits[0].dst_y == 140 && H.hits[0].dst_h == 896 && H.cfgs[0].log_h == 448);
    CHECK(H.hits[0].flags == (ORWM_HIT_PASSTHROUGH_TOUCH | ORWM_HIT_PASSTHROUGH_POINTER | ORWM_HIT_FOCUSED));

    clear_events(&H);
    send_win_open(cfd, 202);
    drain_msgs(&H, 500, 20);
    CHECK(has_win_action(&H, 202, ORWM_WIN_ACT_FOCUS));
    CHECK(H.cfg_count == 2);
    const struct orwm_win_cfg *c1 = find_cfg(&H, 101);
    const struct orwm_win_cfg *c2 = find_cfg(&H, 202);
    CHECK(c1 && c2 && (c2->wm_flags & ORWM_STATE_ACTIVATED) && !(c1->wm_flags & ORWM_STATE_ACTIVATED));
    CHECK((H.scene_hdr.flags & ORWM_SCENE_WANTS_VSYNC) != 0);
    CHECK(H.hit_count == 0); /* cleared while animating */

    uint64_t now_ns = 1000000000ULL;
    int ticks = drive_vsync_until_settled(&H, &now_ns);
    CHECK(ticks > 2 && ticks < 200);
    CHECK((H.scene_hdr.flags & ORWM_SCENE_WANTS_VSYNC) == 0);
    CHECK(H.hit_count == 1 && H.hits[0].win_id == 202);
    const struct orwm_layer *wl2 = find_win_layer(&H, 202);
    CHECK(wl2 != NULL);
    /* Border layer behind window must be hollow (transparent fill + SDF border), never a solid blue fill */
    size_t wl2_idx = (size_t)(wl2 - H.scene_layers);
    CHECK(wl2_idx >= 1);
    const struct orwm_layer *bl2 = &H.scene_layers[wl2_idx - 1];
    CHECK(bl2->i[ORWM_LI_TYPE] == ORWM_LAYER_SOLID_RECT);
    CHECK(bl2->i[ORWM_LI_COLOR0_ARGB] == 0 && bl2->i[ORWM_LI_COLOR1_ARGB] == 0);
    CHECK(bl2->i[ORWM_LI_BORDER_ARGB] != 0 && bl2->f[ORWM_LF_BORDER_WIDTH] > 0.0f);
    float settled_x2 = wl2->f[ORWM_LF_DST_X];

    /* 5. 3-finger horizontal swipe right -> clears hit rects, moves camera 1:1, snaps to Win 101 */
    clear_events(&H);
    struct orwm_touch_pt sw0[3] = { {0, 400, 500}, {1, 450, 500}, {2, 500, 500} };
    struct orwm_touch_pt sw1[3] = { {0, 950.25f, 500}, {1, 1000.25f, 500}, {2, 1050.25f, 500} };
    send_touch(cfd, ORWM_TOUCH_DOWN, 200, 0, 3, sw0);
    drain_msgs(&H, 500, 20);
    CHECK(H.hit_count == 0); /* cleared immediately during drag */

    send_touch(cfd, ORWM_TOUCH_MOVE, 216, 0, 3, sw1);
    drain_msgs(&H, 500, 20);
    wl2 = find_win_layer(&H, 202);
    CHECK(wl2 && wl2->f[ORWM_LF_DST_X] == settled_x2 + 550.25f);
    const struct orwm_layer *wl1 = find_win_layer(&H, 101);
    CHECK(wl1 && wl1->f[ORWM_LF_DST_X] < 0 && wl1->f[ORWM_LF_DST_X] != truncf(wl1->f[ORWM_LF_DST_X]));

    send_touch(cfd, ORWM_TOUCH_UP, 232, 0, 3, sw1);
    drain_msgs(&H, 500, 20);
    CHECK(has_host_action(&H, ORWM_HOST_ACT_HAPTIC_TAP));
    CHECK(has_win_action(&H, 101, ORWM_WIN_ACT_FOCUS));
    ticks = drive_vsync_until_settled(&H, &now_ns);
    CHECK((H.scene_hdr.flags & ORWM_SCENE_WANTS_VSYNC) == 0);
    CHECK(H.hit_count == 1 && H.hits[0].win_id == 101);

    /* 6. Top-bar '+' pill tap -> OPEN_LAUNCHER + HAPTIC_TAP */
    clear_events(&H);
    struct orwm_touch_pt add_pt = { .id = 0, .x = 64.0f, .y = 68.0f };
    send_touch(cfd, ORWM_TOUCH_DOWN, 300, 0, 1, &add_pt);
    send_touch(cfd, ORWM_TOUCH_UP,   315, 0, 1, &add_pt);
    drain_msgs(&H, 500, 20);
    CHECK(has_host_action(&H, ORWM_HOST_ACT_OPEN_LAUNCHER));
    CHECK(has_host_action(&H, ORWM_HOST_ACT_HAPTIC_TAP));

    /* 7. Super+R width cycle: 0.85 -> 0.50 -> 1.00 -> 0.85 */
    int32_t w_85 = find_cfg(&H, 101)->log_w;
    send_key_tap(cfd, KEY_R, MOD_SUPER, 400);
    drain_msgs(&H, 500, 20);
    int32_t w_50 = find_cfg(&H, 101)->log_w;
    CHECK(w_50 < w_85);

    send_key_tap(cfd, KEY_R, MOD_SUPER, 430);
    drain_msgs(&H, 500, 20);
    const struct orwm_win_cfg *c100 = find_cfg(&H, 101);
    CHECK(c100->log_w > w_85 && (c100->wm_flags & ORWM_STATE_MAXIMIZED));

    send_key_tap(cfd, KEY_R, MOD_SUPER, 460);
    drain_msgs(&H, 500, 20);
    CHECK(find_cfg(&H, 101)->log_w == w_85);
    (void)drive_vsync_until_settled(&H, &now_ns);

    /* 8. Super+L focus switch (101 -> 202), normal key routing, and Back -> DISMISS_POPUPS + ESC */
    clear_events(&H);
    send_key_tap(cfd, KEY_L, MOD_SUPER, 500);
    drain_msgs(&H, 500, 20);
    CHECK(has_win_action(&H, 202, ORWM_WIN_ACT_FOCUS));
    CHECK(H.n_route_key == 0); /* Super+L press & release both swallowed */
    (void)drive_vsync_until_settled(&H, &now_ns);

    clear_events(&H);
    send_key_tap(cfd, KEY_A, 0, 540);
    drain_msgs(&H, 500, 20);
    CHECK(H.n_route_key == 2 && H.route_keys[0].win_id == 202 && H.route_keys[0].evdev_key == KEY_A);

    clear_events(&H);
    send_h2c(cfd, ORWM_H2C_BACK, NULL, 0);
    drain_msgs(&H, 500, 20);
    CHECK(has_win_action(&H, 202, ORWM_WIN_ACT_DISMISS_POPUPS));
    CHECK(H.n_route_key == 2 && H.route_keys[0].evdev_key == KEY_ESC && H.route_keys[0].state == 1);
    CHECK(H.route_keys[1].evdev_key == KEY_ESC && H.route_keys[1].state == 0);

    /* 9. Pan-only IME updates and real output changes */
    test_ime_output(&H);

    /* 9b. Top-bar 1-finger horizontal scrub, pointer routing & WIN_REQ maximize/unmaximize */
    clear_events(&H);
    struct orwm_touch_pt bar0 = { .id = 0, .x = 960.0f, .y = 68.0f };
    struct orwm_touch_pt bar1 = { .id = 0, .x = 1260.0f, .y = 68.0f };
    send_touch(cfd, ORWM_TOUCH_DOWN, 560, 0, 1, &bar0);
    send_touch(cfd, ORWM_TOUCH_MOVE, 576, 0, 1, &bar1);
    drain_msgs(&H, 500, 20);
    CHECK(H.hit_count == 0);
    send_touch(cfd, ORWM_TOUCH_UP, 592, 0, 1, &bar1);
    drain_msgs(&H, 500, 20);
    CHECK(has_host_action(&H, ORWM_HOST_ACT_HAPTIC_TAP));
    (void)drive_vsync_until_settled(&H, &now_ns);
    CHECK(H.hit_count == 1);

    /* Non-fastpath touch inside focused window routes logical coordinates */
    clear_events(&H);
    uint32_t foc_id = H.hits[0].win_id;
    struct orwm_touch_pt in_pt = {
        .id = 7,
        .x = H.hits[0].dst_x + H.hits[0].dst_w * 0.5f,
        .y = H.hits[0].dst_y + H.hits[0].dst_h * 0.5f,
    };
    send_touch(cfd, ORWM_TOUCH_DOWN, 600, 7, 1, &in_pt);
    send_touch(cfd, ORWM_TOUCH_UP,   610, 7, 1, &in_pt);
    drain_msgs(&H, 500, 20);
    CHECK(H.n_route_touch == 2 && H.last_touch.win_id == foc_id && H.last_touch.pointer_id == 7);
    CHECK(fabsf(H.last_touch.local_x - (float)H.hits[0].log_w * 0.5f) < 2.0f);
    CHECK(fabsf(H.last_touch.local_y - (float)H.hits[0].log_h * 0.5f) < 2.0f);

    /* Non-fastpath pointer routing inside focused window + Super+scroll strips */
    clear_events(&H);
    struct orwm_h2c_pointer ptr_mv = {
        .kind = ORWM_PTR_MOTION, .time_ms = 615,
        .x = H.hits[0].dst_x + H.hits[0].dst_w * 0.25f,
        .y = H.hits[0].dst_y + H.hits[0].dst_h * 0.25f,
        .arg = 0,
    };
    send_h2c(cfd, ORWM_H2C_POINTER, &ptr_mv, sizeof(ptr_mv));
    drain_msgs(&H, 500, 20);
    CHECK(H.n_route_ptr == 1 && H.last_ptr.win_id == foc_id && H.last_ptr.kind == ORWM_PTR_MOTION);
    CHECK(fabsf(H.last_ptr.local_x - (float)H.hits[0].log_w * 0.25f) < 2.0f);

    /* Toplevel maximize / unmaximize request toggles 1.00 <-> 0.85 */
    int32_t w_before_max = find_cfg(&H, foc_id)->log_w;
    struct orwm_h2c_win_req req_max = { .win_id = foc_id, .req_kind = 4, .arg0 = 0, .arg1 = 0 };
    send_h2c(cfd, ORWM_H2C_WIN_REQ, &req_max, sizeof(req_max));
    drain_msgs(&H, 500, 20);
    CHECK(find_cfg(&H, foc_id)->log_w > w_before_max);
    req_max.req_kind = 5;
    send_h2c(cfd, ORWM_H2C_WIN_REQ, &req_max, sizeof(req_max));
    drain_msgs(&H, 500, 20);
    CHECK(find_cfg(&H, foc_id)->log_w == w_before_max);

    /* 10. Offscreen culling with extra columns + Super+Q close + Super+Shift+E exit */
    send_win_open(cfd, 303);
    send_win_open(cfd, 404);
    drain_msgs(&H, 500, 20);
    (void)drive_vsync_until_settled(&H, &now_ns);
    CHECK(find_cfg(&H, 101)->culled == 1);
    CHECK(find_cfg(&H, 404)->culled == 0);

    clear_events(&H);
    send_key_tap(cfd, KEY_Q, MOD_SUPER, 600);
    drain_msgs(&H, 500, 20);
    CHECK(has_win_action(&H, 404, ORWM_WIN_ACT_CLOSE));

    struct orwm_h2c_win_close cl = { .win_id = 404 };
    send_h2c(cfd, ORWM_H2C_WIN_CLOSE, &cl, sizeof(cl));
    drain_msgs(&H, 500, 20);
    CHECK(H.cfg_count == 3 && find_cfg(&H, 404) == NULL);

    clear_events(&H);
    send_key_tap(cfd, KEY_E, MOD_SUPER | MOD_SHIFT, 640);
    drain_msgs(&H, 500, 20);
    CHECK(has_host_action(&H, ORWM_HOST_ACT_EXIT_DESKTOP));

    /* 11. Clean shutdown on EOF */
    close(cfd);
    close(lfd);
    int status = 0;
    CHECK(waitpid(pid, &status, 0) == pid);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0);

    unlink(sock_path);
    rmdir(dir_tmpl);
    printf("PASS: oronix-wm-niri end-to-end tests passed!\n");
    return 0;
}
