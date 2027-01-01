/* Compact black-box libwayland-client tests for clipboard, primary isolation,
 * focus/ringset hardening, data-control opt-in, Box64 policy, Android DnD,
 * and restart lifecycle. Unused offer objects omit listeners so
 * libwayland-client ignores their events cleanly. */
#define _GNU_SOURCE
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>
#include <wayland-client.h>

#include "xdg-shell-client-protocol.h"
#include "primary-selection-unstable-v1-client-protocol.h"
#include "ext-data-control-v1-client-protocol.h"
#include "wlr-data-control-unstable-v1-client-protocol.h"
#include "data_host.h"

struct src_rec {
    const void *data;
    size_t len;
    int sends, cancelled;
};

struct client {
    struct wl_display *dpy;
    struct wl_registry *reg;
    struct wl_compositor *comp;
    struct wl_shm *shm;
    struct wl_seat *seat;
    struct xdg_wm_base *wm;
    struct wl_data_device_manager *ddm;
    struct wl_data_device *dd;
    struct zwp_primary_selection_device_manager_v1 *pm;
    struct zwp_primary_selection_device_v1 *pd;
    struct wl_keyboard *kbd;

    uint32_t ext_dc_name, wlr_dc_name;
    int saw_prim, saw_ext_dc, saw_wlr_dc;
    uint32_t enter_serial, leave_serial, press_serial, release_serial;
    int kb_enters, kb_focused;

    struct wl_surface *surf;
    struct xdg_surface *xdg;
    struct xdg_toplevel *top;
    int configures, win_id;

    struct wl_data_offer *sel_offer, *dnd_offer;
    uint32_t dnd_serial, dnd_action;
    int sel_events, dnd_enters, dnd_drops, dnd_leaves, dnd_act_events;
    wl_fixed_t dnd_x, dnd_y;

    struct zwp_primary_selection_offer_v1 *prim_offer;
    int prim_events;

    struct ext_data_control_offer_v1 *ext_sel;
    int ext_finished, wlr_finished;
};

static void sync_c(struct client *c) { assert(wl_display_roundtrip(c->dpy) >= 0); }

static void write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = buf;
    for (size_t off = 0; off < len; ) {
        ssize_t n = write(fd, p + off, len - off);
        if (n < 0 && errno == EINTR) continue;
        assert(n > 0);
        off += (size_t)n;
    }
}

static size_t drain_pipe(struct client *c, int pfd[2], void *out, size_t cap) {
    close(pfd[1]);
    assert(wl_display_flush(c->dpy) >= 0);
    uint8_t *dst = out;
    size_t tot = 0;
    for (;;) {
        uint8_t tmp[4096];
        ssize_t n = read(pfd[0], tmp, sizeof(tmp));
        if (n > 0) {
            if (dst && tot < cap) {
                size_t room = cap - tot;
                memcpy(dst + tot, tmp, (size_t)n < room ? (size_t)n : room);
            }
            tot += (size_t)n;
            continue;
        }
        if (n == 0) break;
        assert(errno == EINTR);
    }
    close(pfd[0]);
    if (dst && cap) dst[tot < cap ? tot : cap - 1] = '\0';
    return tot;
}

static size_t read_offer(struct client *c, struct wl_data_offer *o, const char *mime, void *out, size_t cap) {
    int pfd[2];
    assert(pipe2(pfd, O_CLOEXEC) == 0);
    wl_data_offer_receive(o, mime, pfd[1]);
    return drain_pipe(c, pfd, out, cap);
}

static void assert_offer_eq(struct client *c, struct wl_data_offer *o,
                            const char *mime, const void *want, size_t len) {
    uint8_t buf[64];
    assert(o && len < sizeof(buf));
    assert(read_offer(c, o, mime, buf, sizeof(buf)) == len && !memcmp(buf, want, len));
}

static void write_tmp(const char *name, const void *data, size_t len, char *out, size_t cap) {
    snprintf(out, cap, "%s/%s", data_host_dir(), name);
    int fd = open(out, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    assert(fd >= 0);
    write_all(fd, data, len);
    close(fd);
}

static void src_reply(struct src_rec *r, int fd) {
    r->sends++;
    if (r->data && r->len) write_all(fd, r->data, r->len);
    close(fd);
}

/* --- Minimal protocol listeners --- */

static void on_offer_act(void *d, struct wl_data_offer *o, uint32_t a) {
    (void)o;
    struct client *c = d;
    c->dnd_action = a;
    c->dnd_act_events++;
}
static const struct wl_data_offer_listener k_dnd_offer_l = { .action = on_offer_act };

static void on_dd_offer(void *d, struct wl_data_device *dd, struct wl_data_offer *o) {
    (void)d; (void)dd; (void)o;
}
static void on_dd_enter(void *d, struct wl_data_device *dd, uint32_t serial,
                        struct wl_surface *s, wl_fixed_t x, wl_fixed_t y, struct wl_data_offer *o) {
    (void)dd; (void)s;
    struct client *c = d;
    c->dnd_x = x;
    c->dnd_y = y;
    if (c->dnd_offer) wl_data_offer_destroy(c->dnd_offer);
    c->dnd_offer = o;
    c->dnd_serial = serial;
    c->dnd_enters++;
}
static void on_dd_leave(void *d, struct wl_data_device *dd) { (void)dd; ((struct client *)d)->dnd_leaves++; }
static void on_dd_motion(void *d, struct wl_data_device *dd, uint32_t t, wl_fixed_t x, wl_fixed_t y) {
    (void)d; (void)dd; (void)t; (void)x; (void)y;
}
static void on_dd_drop(void *d, struct wl_data_device *dd) { (void)dd; ((struct client *)d)->dnd_drops++; }
static void on_dd_sel(void *d, struct wl_data_device *dd, struct wl_data_offer *o) {
    (void)dd;
    struct client *c = d;
    if (c->sel_offer) wl_data_offer_destroy(c->sel_offer);
    c->sel_offer = o;
    c->sel_events++;
}
static const struct wl_data_device_listener k_dd_l = {
    .data_offer = on_dd_offer, .enter = on_dd_enter, .leave = on_dd_leave,
    .motion = on_dd_motion, .drop = on_dd_drop, .selection = on_dd_sel,
};

static void on_pd_offer(void *d, struct zwp_primary_selection_device_v1 *pd,
                        struct zwp_primary_selection_offer_v1 *o) { (void)d; (void)pd; (void)o; }
static void on_pd_sel(void *d, struct zwp_primary_selection_device_v1 *pd,
                      struct zwp_primary_selection_offer_v1 *o) {
    (void)pd;
    struct client *c = d;
    if (c->prim_offer) zwp_primary_selection_offer_v1_destroy(c->prim_offer);
    c->prim_offer = o;
    c->prim_events++;
}
static const struct zwp_primary_selection_device_v1_listener k_pd_l = {
    .data_offer = on_pd_offer, .selection = on_pd_sel,
};

static void on_ext_offer(void *d, struct ext_data_control_device_v1 *dev,
                         struct ext_data_control_offer_v1 *o) { (void)d; (void)dev; (void)o; }
static void on_ext_sel(void *d, struct ext_data_control_device_v1 *dev,
                       struct ext_data_control_offer_v1 *o) {
    (void)dev;
    struct client *c = d;
    if (c->ext_sel) ext_data_control_offer_v1_destroy(c->ext_sel);
    c->ext_sel = o;
}
static void on_ext_prim(void *d, struct ext_data_control_device_v1 *dev,
                        struct ext_data_control_offer_v1 *o) {
    (void)d; (void)dev;
    if (o) ext_data_control_offer_v1_destroy(o);
}
static void on_ext_fin(void *d, struct ext_data_control_device_v1 *dev) {
    (void)dev; ((struct client *)d)->ext_finished++;
}
static const struct ext_data_control_device_v1_listener k_ext_dev_l = {
    .data_offer = on_ext_offer, .selection = on_ext_sel,
    .finished = on_ext_fin, .primary_selection = on_ext_prim,
};

static void on_wlr_offer(void *d, struct zwlr_data_control_device_v1 *dev,
                         struct zwlr_data_control_offer_v1 *o) { (void)d; (void)dev; (void)o; }
static void on_wlr_sel(void *d, struct zwlr_data_control_device_v1 *dev,
                       struct zwlr_data_control_offer_v1 *o) {
    (void)d; (void)dev;
    if (o) zwlr_data_control_offer_v1_destroy(o);
}
static void on_wlr_fin(void *d, struct zwlr_data_control_device_v1 *dev) {
    (void)dev; ((struct client *)d)->wlr_finished++;
}
static const struct zwlr_data_control_device_v1_listener k_wlr_dev_l = {
    .data_offer = on_wlr_offer, .selection = on_wlr_sel,
    .finished = on_wlr_fin, .primary_selection = on_wlr_sel,
};

static void on_src_send(void *d, struct wl_data_source *s, const char *m, int fd) { (void)s; (void)m; src_reply(d, fd); }
static void on_src_can(void *d, struct wl_data_source *s) { (void)s; ((struct src_rec *)d)->cancelled++; }
static const struct wl_data_source_listener k_src_l = { .send = on_src_send, .cancelled = on_src_can };

static void on_psrc_send(void *d, struct zwp_primary_selection_source_v1 *s, const char *m, int fd) { (void)s; (void)m; src_reply(d, fd); }
static void on_psrc_can(void *d, struct zwp_primary_selection_source_v1 *s) { (void)s; ((struct src_rec *)d)->cancelled++; }
static const struct zwp_primary_selection_source_v1_listener k_psrc_l = { .send = on_psrc_send, .cancelled = on_psrc_can };

static void on_esrc_send(void *d, struct ext_data_control_source_v1 *s, const char *m, int fd) { (void)s; (void)m; src_reply(d, fd); }
static void on_esrc_can(void *d, struct ext_data_control_source_v1 *s) { (void)s; ((struct src_rec *)d)->cancelled++; }
static const struct ext_data_control_source_v1_listener k_esrc_l = { .send = on_esrc_send, .cancelled = on_esrc_can };

static void on_kb_map(void *d, struct wl_keyboard *k, uint32_t f, int fd, uint32_t sz) {
    (void)d; (void)k; (void)f; (void)sz; close(fd);
}
static void on_kb_enter(void *d, struct wl_keyboard *k, uint32_t s, struct wl_surface *sf, struct wl_array *ks) {
    (void)k; (void)sf; (void)ks;
    struct client *c = d;
    c->enter_serial = s; c->kb_enters++; c->kb_focused = 1;
}
static void on_kb_leave(void *d, struct wl_keyboard *k, uint32_t s, struct wl_surface *sf) {
    (void)k; (void)sf;
    struct client *c = d;
    c->leave_serial = s; c->kb_focused = 0;
}
static void on_kb_key(void *d, struct wl_keyboard *k, uint32_t s, uint32_t t, uint32_t key, uint32_t state) {
    (void)k; (void)t; (void)key;
    struct client *c = d;
    if (state == WL_KEYBOARD_KEY_STATE_PRESSED) c->press_serial = s;
    else c->release_serial = s;
}
static void on_touch_down(void *d, struct wl_touch *touch, uint32_t s, uint32_t t, struct wl_surface *sf,
                          int32_t id, wl_fixed_t x, wl_fixed_t y) {
    (void)touch; (void)t; (void)sf; (void)id; (void)x; (void)y;
    ((struct client *)d)->press_serial = s;
}
static void on_touch_up(void *d, struct wl_touch *touch, uint32_t s, uint32_t t, int32_t id) {
    (void)touch; (void)t; (void)id;
    ((struct client *)d)->release_serial = s;
}
static void on_touch_frame(void *d, struct wl_touch *touch) { (void)d; (void)touch; }
static void on_kb_mods(void *d, struct wl_keyboard *k, uint32_t s, uint32_t a, uint32_t b, uint32_t c, uint32_t g) {
    (void)d; (void)k; (void)s; (void)a; (void)b; (void)c; (void)g;
}
static void on_kb_rep(void *d, struct wl_keyboard *k, int32_t r, int32_t dl) {
    (void)d; (void)k; (void)r; (void)dl;
}
static const struct wl_keyboard_listener k_kb_l = {
    .keymap = on_kb_map, .enter = on_kb_enter, .leave = on_kb_leave,
    .key = on_kb_key, .modifiers = on_kb_mods, .repeat_info = on_kb_rep,
};

static void on_xdg_cfg(void *d, struct xdg_surface *x, uint32_t s) {
    ((struct client *)d)->configures++;
    xdg_surface_ack_configure(x, s);
}
static const struct xdg_surface_listener k_xdg_l = { .configure = on_xdg_cfg };

static void on_global(void *d, struct wl_registry *r, uint32_t name, const char *ifn, uint32_t v) {
    struct client *c = d;
    if (!strcmp(ifn, "wl_compositor")) c->comp = wl_registry_bind(r, name, &wl_compositor_interface, v < 4 ? v : 4);
    else if (!strcmp(ifn, "wl_shm")) c->shm = wl_registry_bind(r, name, &wl_shm_interface, 1);
    else if (!strcmp(ifn, "wl_seat")) c->seat = wl_registry_bind(r, name, &wl_seat_interface, v < 5 ? v : 5);
    else if (!strcmp(ifn, "xdg_wm_base")) c->wm = wl_registry_bind(r, name, &xdg_wm_base_interface, 1);
    else if (!strcmp(ifn, "wl_data_device_manager")) c->ddm = wl_registry_bind(r, name, &wl_data_device_manager_interface, 3);
    else if (!strcmp(ifn, "zwp_primary_selection_device_manager_v1")) {
        c->saw_prim++;
        c->pm = wl_registry_bind(r, name, &zwp_primary_selection_device_manager_v1_interface, 1);
    } else if (!strcmp(ifn, "ext_data_control_manager_v1")) { c->saw_ext_dc++; c->ext_dc_name = name; }
    else if (!strcmp(ifn, "zwlr_data_control_manager_v1")) { c->saw_wlr_dc++; c->wlr_dc_name = name; }
}
static void on_global_rm(void *d, struct wl_registry *r, uint32_t name) {
    (void)r;
    struct client *c = d;
    if (name == c->ext_dc_name) c->ext_dc_name = 0;
    if (name == c->wlr_dc_name) c->wlr_dc_name = 0;
}
static const struct wl_registry_listener k_reg_l = { .global = on_global, .global_remove = on_global_rm };

/* --- Client helpers --- */

static struct wl_data_source *make_src(struct client *c, struct src_rec *r,
                                       const char *mime, const void *data, size_t len) {
    *r = (struct src_rec){ .data = data, .len = len };
    struct wl_data_source *src = wl_data_device_manager_create_data_source(c->ddm);
    wl_data_source_add_listener(src, &k_src_l, r);
    wl_data_source_offer(src, mime);
    return src;
}

static struct zwp_primary_selection_source_v1 *make_psrc(struct client *c, struct src_rec *r,
                                                         const void *data, size_t len) {
    *r = (struct src_rec){ .data = data, .len = len };
    struct zwp_primary_selection_source_v1 *src =
        zwp_primary_selection_device_manager_v1_create_source(c->pm);
    zwp_primary_selection_source_v1_add_listener(src, &k_psrc_l, r);
    zwp_primary_selection_source_v1_offer(src, "text/plain;charset=utf-8");
    return src;
}

static void client_connect(struct client *c, const char *path, int interactive) {
    memset(c, 0, sizeof(*c));
    c->dpy = wl_display_connect(path);
    assert(c->dpy);
    c->reg = wl_display_get_registry(c->dpy);
    wl_registry_add_listener(c->reg, &k_reg_l, c);
    sync_c(c);
    assert(c->seat && c->ddm);
    if (interactive) {
        c->kbd = wl_seat_get_keyboard(c->seat);
        wl_keyboard_add_listener(c->kbd, &k_kb_l, c);
        c->dd = wl_data_device_manager_get_data_device(c->ddm, c->seat);
        wl_data_device_add_listener(c->dd, &k_dd_l, c);
        if (c->pm) {
            c->pd = zwp_primary_selection_device_manager_v1_get_device(c->pm, c->seat);
            zwp_primary_selection_device_v1_add_listener(c->pd, &k_pd_l, c);
        }
        sync_c(c);
    }
}

static void client_map(struct client *c, int host_waits) {
    c->surf = wl_compositor_create_surface(c->comp);
    c->xdg = xdg_wm_base_get_xdg_surface(c->wm, c->surf);
    c->top = xdg_surface_get_toplevel(c->xdg);
    xdg_surface_add_listener(c->xdg, &k_xdg_l, c);
    wl_surface_commit(c->surf);
    sync_c(c);
    if (host_waits) c->win_id = data_host_wait_open(NULL);
    while (!c->configures) assert(wl_display_dispatch(c->dpy) >= 0);

    int bytes = 320 * 200 * 4;
    int fd = memfd_create("data-shm", MFD_CLOEXEC);
    assert(fd >= 0 && ftruncate(fd, bytes) == 0);
    struct wl_shm_pool *pool = wl_shm_create_pool(c->shm, fd, bytes);
    close(fd);
    struct wl_buffer *b = wl_shm_pool_create_buffer(pool, 0, 320, 200, 320 * 4, WL_SHM_FORMAT_XRGB8888);
    wl_shm_pool_destroy(pool);
    wl_surface_attach(c->surf, b, 0, 0);
    wl_surface_commit(c->surf);
    wl_buffer_destroy(b);
    sync_c(c);
}

static void client_close(struct client *c, int wait_close) {
    if (c->sel_offer) wl_data_offer_destroy(c->sel_offer);
    if (c->dnd_offer) wl_data_offer_destroy(c->dnd_offer);
    if (c->prim_offer) zwp_primary_selection_offer_v1_destroy(c->prim_offer);
    if (c->ext_sel) ext_data_control_offer_v1_destroy(c->ext_sel);
    if (c->pd) zwp_primary_selection_device_v1_destroy(c->pd);
    if (c->pm) zwp_primary_selection_device_manager_v1_destroy(c->pm);
    if (c->dd) wl_data_device_release(c->dd);
    if (c->ddm) wl_data_device_manager_destroy(c->ddm);
    if (c->kbd) wl_keyboard_release(c->kbd);
    if (c->top) xdg_toplevel_destroy(c->top);
    if (c->xdg) xdg_surface_destroy(c->xdg);
    if (c->surf) wl_surface_destroy(c->surf);
    if (c->wm) xdg_wm_base_destroy(c->wm);
    if (c->seat) wl_seat_release(c->seat);
    if (c->shm) wl_shm_destroy(c->shm);
    if (c->comp) wl_compositor_destroy(c->comp);
    if (c->reg) wl_registry_destroy(c->reg);
    sync_c(c);
    wl_display_disconnect(c->dpy);
    if (wait_close && c->win_id > 0) data_host_wait_close(c->win_id);
}

static void focus_sync(struct client *target, struct client *other) {
    int prev = target->kb_enters;
    data_host_focus(target->win_id, 1);
    while (target->kb_enters == prev) assert(wl_display_dispatch(target->dpy) >= 0);
    if (other) sync_c(other);
}

static int run_box64_child(const char *path) {
    struct client box;
    client_connect(&box, path, 1);
    assert(!box.saw_prim && !box.saw_ext_dc && !box.saw_wlr_dc);
    client_map(&box, 0);
    while (!box.kb_focused || !box.sel_offer) assert(wl_display_dispatch(box.dpy) >= 0);
    assert_offer_eq(&box, box.sel_offer, "text/plain;charset=utf-8", "keep-safe", 9);

    struct src_rec r;
    struct wl_data_source *src = make_src(&box, &r, "text/plain;charset=utf-8", "box64", 5);
    wl_data_device_set_selection(box.dd, src, box.enter_serial);
    sync_c(&box);
    assert(!r.cancelled && !r.sends);
    wl_data_device_set_selection(box.dd, NULL, box.enter_serial);
    sync_c(&box);

    wl_data_source_destroy(src);
    client_close(&box, 0);
    return 0;
}

/* --- Core test scenarios --- */

static void test_clipboard(struct client *a, struct client *b) {
    puts("[data_test] 1. bidirectional clipboard");
    focus_sync(a, b);

    /* Host -> Guest >64KB async pipe write. */
    size_t big = 131072;
    uint8_t *in = malloc(big), *out = malloc(big + 1);
    assert(in && out);
    memset(in, 'Z', big);
    int prev = a->sel_events;
    data_host_set_clip_text(in, big);
    while (a->sel_events == prev) assert(wl_display_dispatch(a->dpy) >= 0);
    assert(read_offer(a, a->sel_offer, "text/plain", out, big + 1) == big && !memcmp(in, out, big));
    free(in); free(out);

    /* Guest -> Host text + source-gone backup persistence + explicit NULL clear. */
    uint32_t seq = data_host_clip_seq();
    struct src_rec gs;
    struct wl_data_source *src = make_src(a, &gs, "text/plain;charset=utf-8", "hello-guest", 11);
    wl_data_device_set_selection(a->dd, src, a->enter_serial);
    assert(wl_display_flush(a->dpy) >= 0);
    while (!gs.sends) assert(wl_display_dispatch(a->dpy) >= 0);
    char got[32] = {0};
    assert(data_host_wait_clip_text(seq, got, sizeof(got)) == 11 && !strcmp(got, "hello-guest"));

    wl_data_source_destroy(src);
    sync_c(a);
    focus_sync(b, a);
    while (!b->sel_offer) assert(wl_display_dispatch(b->dpy) >= 0);
    assert_offer_eq(b, b->sel_offer, "text/plain;charset=utf-8", "hello-guest", 11);

    prev = b->sel_events;
    wl_data_device_set_selection(b->dd, NULL, b->enter_serial);
    while (b->sel_events == prev) assert(wl_display_dispatch(b->dpy) >= 0);
    assert(!b->sel_offer);

    /* Rich host file + expectedGen CAS, then Guest -> Host image file (CB_CLIP_FILE). */
    const uint8_t png[] = { 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3, 4 };
    char png_path[192], clip_dir[192], fpath[256] = {0}, fmime[96] = {0};
    write_tmp("in.png", png, sizeof(png), png_path, sizeof(png_path));

    int gen = data_host_selection_gen();
    assert(gen > 0 && !data_host_set_clip_rich(gen + 99, "no", 2, "image/png", png_path));
    prev = b->sel_events;
    assert(data_host_set_clip_rich(gen, "cap", 3, "image/png", png_path));
    while (b->sel_events == prev) assert(wl_display_dispatch(b->dpy) >= 0);
    assert_offer_eq(b, b->sel_offer, "image/png", png, sizeof(png));
    (void)unlink(png_path);

    snprintf(clip_dir, sizeof(clip_dir), "%s/clip", data_host_dir());
    assert(mkdir(clip_dir, 0700) == 0);
    data_host_set_clip_dir(clip_dir);
    uint32_t fseq = data_host_file_seq();
    struct src_rec is;
    struct wl_data_source *isrc = make_src(b, &is, "image/png", png, sizeof(png));
    wl_data_device_set_selection(b->dd, isrc, b->enter_serial);
    assert(wl_display_flush(b->dpy) >= 0);
    while (!is.sends) assert(wl_display_dispatch(b->dpy) >= 0);
    int fgen = 0;
    assert(data_host_wait_clip_file(fseq, &fgen, fpath, sizeof(fpath), fmime, sizeof(fmime)));
    assert(fgen > 0 && !strcmp(fmime, "image/png"));
    uint8_t disk[32];
    int fd = open(fpath, O_RDONLY | O_CLOEXEC);
    assert(fd >= 0 && read(fd, disk, sizeof(disk)) == (ssize_t)sizeof(png) && !memcmp(disk, png, sizeof(png)));
    close(fd);
    (void)unlink(fpath); (void)rmdir(clip_dir);
    wl_data_source_destroy(isrc);
    sync_c(b);
}

static uint32_t copy_input(struct client *a, void (*send)(int)) {
    assert(a->kb_focused);
    a->press_serial = a->release_serial = 0;
    send(a->win_id);
    while (!a->release_serial) assert(wl_display_dispatch(a->dpy) >= 0);
    assert(a->press_serial && a->press_serial != a->release_serial);
    return a->press_serial;
}

static void reject_copy(struct client *a, struct client *b, uint32_t serial) {
    int gen = data_host_selection_gen(), prev = b->sel_events;
    struct src_rec bad;
    struct wl_data_source *src = make_src(a, &bad, "text/plain", "bad", 3);
    wl_data_device_set_selection(a->dd, src, serial);
    sync_c(a); sync_c(b);
    assert(bad.cancelled == 1 && !bad.sends);
    assert(data_host_selection_gen() == gen && b->sel_events == prev);
    wl_data_source_destroy(src);
}

static void delayed_copy(struct client *a, struct client *b, uint32_t serial) {
    assert(!a->kb_focused && b->kb_focused);
    int prev_a = a->sel_events, prev_b = b->sel_events;
    uint32_t seq = data_host_clip_seq();
    struct src_rec r;
    struct wl_data_source *src = make_src(a, &r, "text/plain", "delayed", 7);
    wl_data_device_set_selection(a->dd, src, serial);
    sync_c(a); sync_c(b);
    assert(!r.cancelled && r.sends == 1);
    assert(a->sel_events == prev_a && b->sel_events == prev_b + 1 && b->sel_offer);
    char buf[32];
    assert(data_host_wait_clip_text(seq, buf, sizeof(buf)) == 7 && !strcmp(buf, "delayed"));

    /* B reads from the live source over its own connection. */
    int pipefd[2];
    assert(pipe2(pipefd, O_CLOEXEC) == 0);
    wl_data_offer_receive(b->sel_offer, "text/plain", pipefd[1]);
    sync_c(b); sync_c(a);
    assert(drain_pipe(b, pipefd, buf, sizeof(buf)) == 7 && !strcmp(buf, "delayed"));
    reject_copy(a, b, serial);
    assert(!r.cancelled);
    wl_data_source_destroy(src);
    sync_c(a); sync_c(b);
}

static void test_delayed_copy(struct client *a, struct client *b) {
    puts("[data_test] delayed clipboard after a focus change");
    focus_sync(a, b);
    uint32_t older = copy_input(a, data_host_copy_key);
    uint32_t key = copy_input(a, data_host_copy_key);
    focus_sync(b, a);
    reject_copy(a, b, older);
    reject_copy(a, b, a->release_serial);
    reject_copy(a, b, a->leave_serial);

    /* A delayed copy cannot clear the clipboard or change primary selection. */
    int gen = data_host_selection_gen(), prev = b->sel_events;
    wl_data_device_set_selection(a->dd, NULL, key);
    struct src_rec p;
    struct zwp_primary_selection_source_v1 *ps = make_psrc(a, &p, "primary", 7);
    zwp_primary_selection_device_v1_set_selection(a->pd, ps, key);
    sync_c(a); sync_c(b);
    assert(p.cancelled == 1 && b->sel_events == prev && data_host_selection_gen() == gen);
    zwp_primary_selection_source_v1_destroy(ps);
    delayed_copy(a, b, key);

    /* Android does not advance the Wayland selection serial. */
    focus_sync(a, b);
    key = copy_input(a, data_host_copy_key);
    focus_sync(b, a);
    prev = b->sel_events;
    data_host_set_clip_text("newer", 5);
    while (b->sel_events == prev) assert(wl_display_dispatch(b->dpy) >= 0);
    reject_copy(a, b, key);
    assert_offer_eq(b, b->sel_offer, "text/plain", "newer", 5);

    /* A new focus period invalidates an unused press even with no clipboard write. */
    focus_sync(a, b);
    key = copy_input(a, data_host_copy_key);
    focus_sync(b, a);
    focus_sync(a, b);
    focus_sync(b, a);
    reject_copy(a, b, key);

    /* A newer clear takes precedence even with no selection source left
     * for wlroots to use when comparing serials. */
    focus_sync(a, b);
    key = copy_input(a, data_host_copy_key);
    focus_sync(b, a);
    wl_data_device_set_selection(b->dd, NULL, b->enter_serial);
    sync_c(b);
    assert(!b->sel_offer);
    reject_copy(a, b, key);

    const struct wl_touch_listener listener = {
        .down = on_touch_down, .up = on_touch_up, .frame = on_touch_frame,
    };
    struct wl_touch *touch = wl_seat_get_touch(a->seat);
    wl_touch_add_listener(touch, &listener, a);
    sync_c(a);
    focus_sync(a, b);
    uint32_t tap = copy_input(a, data_host_tap);
    focus_sync(b, a);
    reject_copy(a, b, a->release_serial);
    delayed_copy(a, b, tap);
    wl_touch_release(touch);
}

static void test_focus_and_primary(const char *path, struct client *a, struct client *b) {
    puts("[data_test] 2. focus isolation, ringset-full defense, primary isolation");
    focus_sync(a, b);
    uint32_t seq = data_host_clip_seq();
    struct src_rec sa;
    struct wl_data_source *src_a = make_src(a, &sa, "text/plain;charset=utf-8", "owner-A", 7);
    wl_data_device_set_selection(a->dd, src_a, a->enter_serial);
    assert(wl_display_flush(a->dpy) >= 0);
    while (!sa.sends) assert(wl_display_dispatch(a->dpy) >= 0);
    assert(data_host_wait_clip_text(seq, NULL, 0) == 7);

    focus_sync(b, a);
    uint32_t a_old_serial = a->leave_serial;

    /* Fill both 128-entry ringsets; unfocused A with recycled OR fresh leave_serial
     * must be rejected & cancelled and must not clear selection. */
    for (int i = 0; i < 135; i++) {
        data_host_focus(a->win_id, 1);
        data_host_focus(b->win_id, 1);
        if ((i & 15) == 15) { sync_c(a); sync_c(b); }
    }
    sync_c(a); sync_c(b);
    assert(!a->kb_focused && b->kb_focused);

    seq = data_host_clip_seq();
    struct src_rec bad, ring;
    struct wl_data_source *rsrc = make_src(a, &ring, "text/plain;charset=utf-8", "ring", 4);
    struct wl_data_source *bsrc = make_src(a, &bad, "text/plain;charset=utf-8", "bad", 3);
    wl_data_device_set_selection(a->dd, rsrc, a_old_serial);
    wl_data_device_set_selection(a->dd, bsrc, a->leave_serial);
    wl_data_device_set_selection(a->dd, NULL, a->leave_serial);
    sync_c(a); sync_c(b);
    assert(ring.cancelled == 1 && bad.cancelled == 1 && data_host_clip_seq() == seq && b->sel_offer);
    wl_data_source_destroy(rsrc);
    wl_data_source_destroy(bsrc);
    wl_data_source_destroy(src_a);
    sync_c(a);

    /* Primary selection: isolated from Android; unfocused & seat-less spoof rejected. */
    seq = data_host_clip_seq();
    struct src_rec pb, pb2;
    struct zwp_primary_selection_source_v1 *ps_b = make_psrc(b, &pb, "prim-B", 6);
    int prev = b->prim_events;
    zwp_primary_selection_device_v1_set_selection(b->pd, ps_b, b->enter_serial);
    while (b->prim_events == prev) assert(wl_display_dispatch(b->dpy) >= 0);
    assert(b->prim_offer && data_host_clip_seq() == seq);

    focus_sync(a, b);
    struct zwp_primary_selection_source_v1 *ps_b2 = make_psrc(b, &pb2, "bad", 3);
    zwp_primary_selection_device_v1_set_selection(b->pd, ps_b2, b->leave_serial);
    sync_c(b);
    assert(pb2.cancelled == 1 && !pb.cancelled);
    zwp_primary_selection_source_v1_destroy(ps_b2);

    data_host_set_allow_dc(1);
    struct client spoof;
    client_connect(&spoof, path, 0);
    struct zwp_primary_selection_device_v1 *spd =
        zwp_primary_selection_device_manager_v1_get_device(spoof.pm, spoof.seat);
    wl_seat_release(spoof.seat);
    spoof.seat = NULL;
    sync_c(&spoof);
    struct zwp_primary_selection_source_v1 *ps_sp =
        zwp_primary_selection_device_manager_v1_create_source(spoof.pm);
    zwp_primary_selection_source_v1_offer(ps_sp, "text/plain;charset=utf-8");
    zwp_primary_selection_device_v1_set_selection(spd, ps_sp, a->enter_serial);
    sync_c(&spoof); sync_c(b);
    assert(!pb.cancelled);
    zwp_primary_selection_source_v1_destroy(ps_sp);
    zwp_primary_selection_device_v1_destroy(spd);
    client_close(&spoof, 0);
    data_host_set_allow_dc(0);

    zwp_primary_selection_source_v1_destroy(ps_b);
    sync_c(b);
}

static void test_data_control_and_box64(const char *path, const char *exe,
                                        struct client *a, struct client *b) {
    puts("[data_test] 3. data-control opt-in and Box64");
    focus_sync(b, a);

    struct client dc;
    client_connect(&dc, path, 0);
    assert(!dc.saw_ext_dc && !dc.saw_wlr_dc);

    data_host_set_clip_text("before-dc", 9);
    data_host_set_allow_dc(1);
    while (!dc.ext_dc_name || !dc.wlr_dc_name) assert(wl_display_dispatch(dc.dpy) >= 0);

    struct ext_data_control_manager_v1 *ext_m =
        wl_registry_bind(dc.reg, dc.ext_dc_name, &ext_data_control_manager_v1_interface, 1);
    struct ext_data_control_device_v1 *ext_d = ext_data_control_manager_v1_get_data_device(ext_m, dc.seat);
    ext_data_control_device_v1_add_listener(ext_d, &k_ext_dev_l, &dc);
    struct zwlr_data_control_manager_v1 *wlr_m =
        wl_registry_bind(dc.reg, dc.wlr_dc_name, &zwlr_data_control_manager_v1_interface, 2);
    struct zwlr_data_control_device_v1 *wlr_d = zwlr_data_control_manager_v1_get_data_device(wlr_m, dc.seat);
    zwlr_data_control_device_v1_add_listener(wlr_d, &k_wlr_dev_l, &dc);
    sync_c(&dc);

    int pfd[2];
    assert(dc.ext_sel && pipe2(pfd, O_CLOEXEC) == 0);
    ext_data_control_offer_v1_receive(dc.ext_sel, "text/plain;charset=utf-8", pfd[1]);
    uint8_t buf[32] = {0};
    assert(drain_pipe(&dc, pfd, buf, sizeof(buf)) == 9 && !memcmp(buf, "before-dc", 9));

    /* ext_data_control: set selection, clear selection, set primary (isolated). */
    uint32_t seq = data_host_clip_seq();
    struct src_rec er = { .data = "from-ext-dc", .len = 11 };
    struct ext_data_control_source_v1 *es = ext_data_control_manager_v1_create_data_source(ext_m);
    ext_data_control_source_v1_add_listener(es, &k_esrc_l, &er);
    ext_data_control_source_v1_offer(es, "text/plain;charset=utf-8");
    ext_data_control_device_v1_set_selection(ext_d, es);
    assert(wl_display_flush(dc.dpy) >= 0);
    while (!er.sends) assert(wl_display_dispatch(dc.dpy) >= 0);
    assert(data_host_wait_clip_text(seq, buf, sizeof(buf)) == 11 && !strcmp((char *)buf, "from-ext-dc"));
    ext_data_control_source_v1_destroy(es);

    int prev_b = b->sel_events;
    ext_data_control_device_v1_set_selection(ext_d, NULL);
    sync_c(&dc);
    while (b->sel_events == prev_b) assert(wl_display_dispatch(b->dpy) >= 0);
    assert(!b->sel_offer);

    seq = data_host_clip_seq();
    int prev_p = b->prim_events;
    struct ext_data_control_source_v1 *ep = ext_data_control_manager_v1_create_data_source(ext_m);
    ext_data_control_source_v1_offer(ep, "text/plain;charset=utf-8");
    ext_data_control_device_v1_set_primary_selection(ext_d, ep);
    sync_c(&dc);
    while (b->prim_events == prev_p) assert(wl_display_dispatch(b->dpy) >= 0);
    assert(b->prim_offer && data_host_clip_seq() == seq);
    ext_data_control_source_v1_destroy(ep);

    /* Box64 child while allow_dc=1: hides globals, no cancelled, clipboard preserved. */
    data_host_set_clip_text("keep-safe", 9);
    sync_c(b);
    char link[192];
    snprintf(link, sizeof(link), "%s/box64", data_host_dir());
    (void)unlink(link);
    assert(symlink(exe, link) == 0);
    seq = data_host_clip_seq();
    pid_t pid = fork();
    assert(pid >= 0);
    if (pid == 0) {
        char *av[] = { link, "--box64", (char *)path, NULL };
        execv(link, av);
        _exit(127);
    }
    int bpid = 0, bwin = data_host_wait_open(&bpid), st = 0;
    assert(bpid == pid);
    data_host_focus(bwin, 1);
    assert(waitpid(pid, &st, 0) == pid && WIFEXITED(st) && !WEXITSTATUS(st));
    data_host_wait_close(bwin);
    (void)unlink(link);
    assert(data_host_clip_seq() == seq);
    focus_sync(b, a);
    assert_offer_eq(b, b->sel_offer, "text/plain;charset=utf-8", "keep-safe", 9);

    /* Disable data-control: devices finish, globals removed, retired manager stays dead. */
    data_host_set_allow_dc(0);
    while (!dc.ext_finished || !dc.wlr_finished) assert(wl_display_dispatch(dc.dpy) >= 0);
    sync_c(&dc);
    assert(!dc.ext_dc_name && !dc.wlr_dc_name);

    data_host_set_allow_dc(1);
    while (!dc.ext_dc_name) assert(wl_display_dispatch(dc.dpy) >= 0);
    struct client rchk = {0};
    struct ext_data_control_device_v1 *rdev = ext_data_control_manager_v1_get_data_device(ext_m, dc.seat);
    ext_data_control_device_v1_add_listener(rdev, &k_ext_dev_l, &rchk);
    sync_c(&dc);
    assert(rchk.ext_finished == 1);
    ext_data_control_device_v1_destroy(rdev);
    data_host_set_allow_dc(0);

    ext_data_control_device_v1_destroy(ext_d);
    ext_data_control_manager_v1_destroy(ext_m);
    zwlr_data_control_device_v1_destroy(wlr_d);
    zwlr_data_control_manager_v1_destroy(wlr_m);
    client_close(&dc, 0);
}

static void test_dnd(struct client *a) {
    puts("[data_test] 4. Android two-phase DnD and guest drag cancel");
    focus_sync(a, NULL);

    /* Fast-path hover -> COPY-only negotiation -> accept -> drop (mem + file). */
    const char *mimes[] = { "text/plain", "application/octet-stream" };
    int pe = a->dnd_enters;
    assert(data_host_dnd_enter(a->win_id, 40.f, 50.f, mimes, 2));
    while (a->dnd_enters == pe) assert(wl_display_dispatch(a->dpy) >= 0);
    struct wl_data_offer *hover_id = a->dnd_offer;
    wl_data_offer_add_listener(hover_id, &k_dnd_offer_l, a);

    int pa = a->dnd_act_events;
    wl_data_offer_set_actions(hover_id,
                              WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY | WL_DATA_DEVICE_MANAGER_DND_ACTION_MOVE,
                              WL_DATA_DEVICE_MANAGER_DND_ACTION_MOVE);
    while (a->dnd_act_events == pa) assert(wl_display_dispatch(a->dpy) >= 0);
    assert(a->dnd_action == WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY);

    wl_data_offer_accept(hover_id, a->dnd_serial, "text/plain");
    sync_c(a);
    assert(data_host_dnd_motion(a->win_id, 100, 60.f, 70.f) == 1);

    const uint8_t fb[] = { 0xde, 0xad, 0xbe, 0xef };
    char fpath[192];
    write_tmp("drop.bin", fb, sizeof(fb), fpath, sizeof(fpath));

    const void *bufs[] = { "fast-drop", NULL };
    const size_t lens[] = { 9, 0 };
    const char *paths[] = { NULL, fpath };
    pe = a->dnd_enters;
    int pd = a->dnd_drops, pl = a->dnd_leaves;
    assert(data_host_dnd_drop(a->win_id, 64.f, 72.f, mimes, bufs, lens, paths, 2));
    while (a->dnd_drops == pd || a->dnd_leaves == pl) assert(wl_display_dispatch(a->dpy) >= 0);
    assert(a->dnd_enters == pe && a->dnd_offer == hover_id);
    assert_offer_eq(a, a->dnd_offer, "text/plain", "fast-drop", 9);
    assert_offer_eq(a, a->dnd_offer, "application/octet-stream", fb, sizeof(fb));
    wl_data_offer_finish(a->dnd_offer);
    wl_data_offer_destroy(a->dnd_offer);
    a->dnd_offer = NULL;
    (void)unlink(fpath);

    /* Qt6 hover-time receive() gets EOF and forces fresh offer on drop. */
    const char *qt[] = { "text/plain" };
    pe = a->dnd_enters;
    assert(data_host_dnd_enter(a->win_id, 30.f, 30.f, qt, 1));
    while (a->dnd_enters == pe) assert(wl_display_dispatch(a->dpy) >= 0);
    struct wl_data_offer *qhover = a->dnd_offer;
    wl_data_offer_accept(qhover, a->dnd_serial, "text/plain");
    assert(read_offer(a, qhover, "text/plain", NULL, 0) == 0);

    const void *qbufs[] = { "qt6-fresh" };
    const size_t qlens[] = { 9 };
    pe = a->dnd_enters; pd = a->dnd_drops;
    assert(data_host_dnd_drop(a->win_id, 30.f, 30.f, qt, qbufs, qlens, NULL, 1));
    while (a->dnd_drops == pd) assert(wl_display_dispatch(a->dpy) >= 0);
    assert(a->dnd_enters == pe + 1 && a->dnd_offer && a->dnd_offer != qhover);
    assert_offer_eq(a, a->dnd_offer, "text/plain", "qt6-fresh", 9);
    wl_data_offer_finish(a->dnd_offer);
    wl_data_offer_destroy(a->dnd_offer);
    a->dnd_offer = NULL;

    /* Reject hover + nativeDndLeave; guest start_drag cancelled. */
    pe = a->dnd_enters;
    assert(data_host_dnd_enter(a->win_id, 20.f, 20.f, qt, 1));
    while (a->dnd_enters == pe) assert(wl_display_dispatch(a->dpy) >= 0);
    wl_data_offer_accept(a->dnd_offer, a->dnd_serial, NULL);
    sync_c(a);
    assert(data_host_dnd_motion(a->win_id, 200, 22.f, 22.f) == 0);
    pl = a->dnd_leaves;
    data_host_dnd_leave(a->win_id);
    while (a->dnd_leaves == pl) assert(wl_display_dispatch(a->dpy) >= 0);

    struct src_rec dr;
    struct wl_data_source *ds = make_src(a, &dr, "text/plain", "drag", 4);
    wl_data_device_start_drag(a->dd, ds, a->surf, NULL, a->enter_serial);
    sync_c(a);
    assert(dr.cancelled == 1);
    wl_data_source_destroy(ds);

    // The column shrank to 160x100 while staging, but the client is still
    // 320x200. The saved logical point must not be scaled a second time.
    int64_t token = data_host_desktop(a->win_id);
    pe = a->dnd_enters;
    assert(data_host_dnd_enter(a->win_id, 240, 150, qt, 1));
    while (a->dnd_enters == pe) assert(wl_display_dispatch(a->dpy) >= 0);
    assert(a->dnd_x == wl_fixed_from_int(240) && a->dnd_y == wl_fixed_from_int(150));
    pl = a->dnd_leaves;
    data_host_close_desktop(token);
    while (a->dnd_leaves == pl) assert(wl_display_dispatch(a->dpy) >= 0);
}

static void test_restart(void) {
    puts("[data_test] 5. restart lifecycle");
    const char *path = data_host_start();
    struct client c;
    client_connect(&c, path, 1);
    assert(!c.saw_ext_dc && !c.saw_wlr_dc);
    client_map(&c, 1);
    focus_sync(&c, NULL);
    int prev = c.sel_events;
    data_host_set_clip_text("run2", 4);
    while (c.sel_events == prev) assert(wl_display_dispatch(c.dpy) >= 0);
    assert_offer_eq(&c, c.sel_offer, "text/plain;charset=utf-8", "run2", 4);
    client_close(&c, 1);
    data_host_stop();
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);
    alarm(25);
    setvbuf(stdout, NULL, _IOLBF, 0);
    if (argc == 3 && !strcmp(argv[1], "--box64")) return run_box64_child(argv[2]);

    char exe[512];
    ssize_t n = readlink("/proc/self/exe", exe, sizeof(exe) - 1);
    assert(n > 0);
    exe[n] = '\0';

    const char *path = data_host_start();
    struct client a, b;
    client_connect(&a, path, 1);
    client_connect(&b, path, 1);
    client_map(&a, 1);
    client_map(&b, 1);

    test_clipboard(&a, &b);
    test_delayed_copy(&a, &b);
    test_focus_and_primary(path, &a, &b);
    test_data_control_and_box64(path, exe, &a, &b);
    test_dnd(&a);

    client_close(&b, 1);
    client_close(&a, 1);
    data_host_stop();

    test_restart();
    puts("[data_test] ALL PASSED");
    return 0;
}
