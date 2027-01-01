/* Real protocol traffic through the Android lifecycle and mock output. */
#define _GNU_SOURCE
#include <assert.h>
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
#include <wayland-client.h>
#include <drm_fourcc.h>
#include "linux-dmabuf-v1-client-protocol.h"
#include "xdg-shell-client-protocol.h"
#include "xdg-decoration-unstable-v1-client-protocol.h"
#include "presentation-time-client-protocol.h"
#include "text-input-unstable-v3-client-protocol.h"
#include "viewporter-client-protocol.h"
#include "host.h"
#include "oronix_wm_proto.h"

enum { MAXIMIZED = 1u << XDG_TOPLEVEL_STATE_MAXIMIZED, FULLSCREEN = 1u << XDG_TOPLEVEL_STATE_FULLSCREEN };

struct client {
    struct wl_display *display;
    struct wl_registry *registry;
    struct wl_seat *seat;
    struct zwp_text_input_manager_v3 *text;
    int downs, cancelled, popup_configured;
    uint32_t mode;
    wl_fixed_t touch_x, touch_y, pointer_x, pointer_y;
    struct wl_compositor *compositor;
    struct wl_shm *shm;
    struct zwp_linux_dmabuf_v1 *dma;
    struct xdg_wm_base *wm;
    struct zxdg_decoration_manager_v1 *deco_mgr;
    struct zxdg_toplevel_decoration_v1 *deco;
    struct wp_presentation *presentation;
    struct wp_viewporter *viewporter;
    struct wl_surface *surface;
    uint32_t deco_mode;
    int configures, deco_configures, width, height, releases, presented, discarded;
    uint64_t tick;
};

static void global(void *data, struct wl_registry *r, uint32_t name, const char *iface, uint32_t v) {
    struct client *c = data;
    if (!strcmp(iface, "wl_compositor")) {
        assert(v >= 6);
        c->compositor = wl_registry_bind(r, name, &wl_compositor_interface, 6);
    } else if (!strcmp(iface, "zwp_linux_dmabuf_v1")) {
        c->dma = wl_registry_bind(r, name, &zwp_linux_dmabuf_v1_interface, 3);
    } else if (!strcmp(iface, "wl_seat")) {
        c->seat = wl_registry_bind(r, name, &wl_seat_interface, 5);
    } else if (!strcmp(iface, "zwp_text_input_manager_v3")) {
        c->text = wl_registry_bind(r, name, &zwp_text_input_manager_v3_interface, 1);
    } else if (!strcmp(iface, "wl_shm")) {
        c->shm = wl_registry_bind(r, name, &wl_shm_interface, 1);
    } else if (!strcmp(iface, "xdg_wm_base")) {
        assert(v >= 3);
        c->wm = wl_registry_bind(r, name, &xdg_wm_base_interface, 3);
    } else if (!strcmp(iface, "zxdg_decoration_manager_v1")) {
        c->deco_mgr = wl_registry_bind(r, name, &zxdg_decoration_manager_v1_interface, 1);
    } else if (!strcmp(iface, "wp_presentation")) {
        c->presentation = wl_registry_bind(r, name, &wp_presentation_interface, 1);
    } else if (!strcmp(iface, "wp_viewporter")) {
        c->viewporter = wl_registry_bind(r, name, &wp_viewporter_interface, 1);
    }
}

static void sync_client(struct client *c) {
    assert(wl_display_roundtrip(c->display) >= 0);
}

static void connect_client(struct client *c, const char *path) {
    static const struct wl_registry_listener listener = { .global = global };
    c->display = wl_display_connect(path);
    assert(c->display);
    c->registry = wl_display_get_registry(c->display);
    assert(!wl_registry_add_listener(c->registry, &listener, c));
    sync_client(c);
    assert(c->compositor && c->shm && c->dma && c->wm && c->presentation && c->viewporter);
    c->surface = wl_compositor_create_surface(c->compositor);
}

static void disconnect_client(struct client *c) {
    zwp_text_input_manager_v3_destroy(c->text);
    wl_seat_release(c->seat);
    wl_surface_destroy(c->surface);
    wp_viewporter_destroy(c->viewporter);
    wp_presentation_destroy(c->presentation);
    if (c->deco_mgr) zxdg_decoration_manager_v1_destroy(c->deco_mgr);
    xdg_wm_base_destroy(c->wm);
    zwp_linux_dmabuf_v1_destroy(c->dma);
    wl_shm_destroy(c->shm);
    wl_compositor_destroy(c->compositor);
    wl_registry_destroy(c->registry);
    wl_display_disconnect(c->display);
}

static void configure(void *data, struct xdg_surface *xdg, uint32_t serial) {
    struct client *c = data;
    c->configures++;
    printf("configure #%d serial=%u size=%dx%d -> ack\n", c->configures, serial, c->width, c->height);
    assert((c->width > 0 && c->height == 200) || (!c->mode && !c->width && !c->height));
    xdg_surface_ack_configure(xdg, serial);
}

static void deco_configure(void *data, struct zxdg_toplevel_decoration_v1 *d, uint32_t mode) {
    (void)d;
    struct client *c = data;
    c->deco_configures++;
    c->deco_mode = mode;
}

static void size(void *data, struct xdg_toplevel *top, int32_t w, int32_t h, struct wl_array *states) {
    (void)top;
    struct client *c = data;
    c->mode = 0;
    uint32_t *state;
    wl_array_for_each(state, states) {
        if (*state == XDG_TOPLEVEL_STATE_MAXIMIZED || *state == XDG_TOPLEVEL_STATE_FULLSCREEN) {
            c->mode |= 1u << *state;
        }
    }
    c->width = w;
    c->height = h;
}

static void release(void *data, struct wl_buffer *buffer) {
    struct client *c = data;
    printf("release #%d\n", ++c->releases);
    wl_buffer_destroy(buffer);
}

static void presented(void *data, struct wp_presentation_feedback *fb,
                      uint32_t hi, uint32_t lo, uint32_t ns, uint32_t refresh,
                      uint32_t seq_hi, uint32_t seq_lo, uint32_t flags) {
    (void)refresh; (void)seq_hi; (void)seq_lo;
    struct client *c = data;
    assert((((uint64_t)hi << 32) | lo) * 1000000000ULL + ns == c->tick);
    assert(flags & WP_PRESENTATION_FEEDBACK_KIND_VSYNC);
    printf("presented #%d\n", ++c->presented);
    wp_presentation_feedback_destroy(fb);
}

static void discarded(void *data, struct wp_presentation_feedback *fb) {
    struct client *c = data;
    printf("discarded #%d\n", ++c->discarded);
    wp_presentation_feedback_destroy(fb);
}

static void feedback(struct client *c) {
    static const struct wp_presentation_feedback_listener listener = {
        .presented = presented, .discarded = discarded
    };
    struct wp_presentation_feedback *fb = wp_presentation_feedback(c->presentation, c->surface);
    assert(!wp_presentation_feedback_add_listener(fb, &listener, c));
}

static void tick(struct client *c) {
    c->tick += 16666667ULL;
    host_vsync(c->tick);
    sync_client(c);
}

static void draw(struct client *c, int frame) {
    static const struct wl_buffer_listener listener = { .release = release };
    assert(c->width > 0 && c->height == 200);
    int bytes = c->width * c->height * 4;
    int fd = memfd_create("client-shm", MFD_CLOEXEC);
    assert(fd >= 0 && !ftruncate(fd, bytes));
    assert(write(fd, &frame, sizeof(frame)) == sizeof(frame));
    struct wl_shm_pool *pool = wl_shm_create_pool(c->shm, fd, bytes);
    close(fd);
    struct wl_buffer *b = wl_shm_pool_create_buffer(pool, 0, c->width, c->height, c->width * 4,
                                                     WL_SHM_FORMAT_XRGB8888);
    wl_shm_pool_destroy(pool);
    assert(!wl_buffer_add_listener(b, &listener, c));
    feedback(c);
    printf("attach SHM #%d -> commit\n", frame);
    wl_surface_attach(c->surface, b, 0, 0);
    wl_surface_damage(c->surface, 0, 0, c->width, c->height);
    wl_surface_commit(c->surface);
    sync_client(c);
    while (c->releases < frame) assert(wl_display_dispatch(c->display) >= 0);
    assert(c->releases == frame && host_shm_count() == frame && c->presented == frame - 1);
    tick(c);
    while (c->presented < frame) assert(wl_display_dispatch(c->display) >= 0);
    assert(c->presented == frame);
}

struct callback { int index, *completed; };

static void done(void *data, struct wl_callback *cb, uint32_t time) {
    (void)time;
    struct callback *item = data;
    assert((*item->completed)++ == item->index);
    wl_callback_destroy(cb);
}

/* Only Android vsync may complete a committed callback. */
static void frame(struct client *c) {
    static const struct wl_callback_listener listener = { .done = done };
    int completed = 0;
    enum { count = 33 };
    struct callback items[count];
    for (int i = 0; i < count; i++) {
        items[i] = (struct callback){ i, &completed };
        assert(!wl_callback_add_listener(wl_surface_frame(c->surface), &listener, &items[i]));
    }
    wl_surface_commit(c->surface);
    sync_client(c);
    assert(!completed);
    tick(c);
    while (completed < count) assert(wl_display_dispatch(c->display) >= 0);
    assert(completed == count);
}

static void next_configure(struct client *c) {
    int previous = c->configures;
    while (previous == c->configures) assert(wl_display_dispatch(c->display) >= 0);
}

static void remap(struct client *c, struct xdg_toplevel *top) {
    for (int cycle = 1; cycle <= 2; cycle++) {
        xdg_toplevel_set_fullscreen(top, NULL);
        next_configure(c);
        host_expect_requests(0, 1);
        assert(c->mode == FULLSCREEN && c->width == 320);
        int prev = c->configures;
        feedback(c);
        puts("attach NULL -> commit");
        wl_surface_attach(c->surface, NULL, 0, 0);
        wl_surface_commit(c->surface);
        sync_client(c);
        host_expect_requests(0, 0);
        assert(c->discarded == cycle && c->configures == prev);
        if (c->deco) {
            c->width = c->height = 0;
            zxdg_toplevel_decoration_v1_set_mode(c->deco, cycle == 1
                ? ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE
                : ZXDG_TOPLEVEL_DECORATION_V1_MODE_CLIENT_SIDE);
        }
        puts("empty commit");
        wl_surface_commit(c->surface);
        while (c->configures == prev) assert(wl_display_dispatch(c->display) >= 0);
        printf("remap cycle=%d new configures=%d\n", cycle, c->configures - prev);
        assert(c->configures == prev + 1 && c->width == 320 && c->mode == MAXIMIZED);
        assert(c->deco_mode == ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
        draw(c, cycle + 1);
    }
}

static void dmabuf(struct client *c) {
    static const struct wl_buffer_listener listener = { .release = release };
    struct zwp_linux_buffer_params_v1 *params = zwp_linux_dmabuf_v1_create_params(c->dma);
    int fd = memfd_create("mock-dma", MFD_CLOEXEC);
    assert(fd >= 0 && !ftruncate(fd, 320 * 200 * 4));
    zwp_linux_buffer_params_v1_add(params, fd, 0, 0, 320 * 4, 0, DRM_FORMAT_MOD_LINEAR);
    close(fd);
    struct wl_buffer *b = zwp_linux_buffer_params_v1_create_immed(params, 320, 200, DRM_FORMAT_XRGB8888, 0);
    zwp_linux_buffer_params_v1_destroy(params);
    assert(!wl_buffer_add_listener(b, &listener, c));
    sync_client(c);
    host_check_dma(0, 0);
    int prev = c->releases;
    wl_surface_attach(c->surface, b, 0, 0);
    wl_surface_commit(c->surface);
    sync_client(c);
    sync_client(c);
    host_check_dma(1, 0); // first submit busy, keep the import and the buffer
    assert(c->releases == prev);
    tick(c);
    sync_client(c);
    host_check_dma(2, 0);
    assert(c->releases == prev); // the GPU still owns the buffer
    host_signal_dma();
    while (c->releases == prev) assert(wl_display_dispatch(c->display) >= 0);
    sync_client(c);
    host_check_dma(2, 1);
}

static void touch_down(void *data, struct wl_touch *touch, uint32_t serial, uint32_t ms,
                 struct wl_surface *surface, int id, wl_fixed_t x, wl_fixed_t y) {
    (void)touch; (void)serial; (void)ms;
    struct client *c = data;
    assert(surface == c->surface && id == 1);
    c->touch_x = x;
    c->touch_y = y;
    c->downs++;
}
static void touch_cancel(void *data, struct wl_touch *touch) {
    (void)touch;
    ((struct client *)data)->cancelled++;
}
static void touch_frame(void *data, struct wl_touch *touch) { (void)data; (void)touch; }
static void popup_ack(void *data, struct xdg_surface *x, uint32_t serial) {
    ((struct client *)data)->popup_configured++;
    xdg_surface_ack_configure(x, serial);
}

struct popup_probe {
    struct client *c;
    int configured, x, y, w, h, done;
    uint32_t token;
};

static void probe_surface_cfg(void *data, struct xdg_surface *x, uint32_t serial) {
    struct popup_probe *p = data;
    p->configured++;
    xdg_surface_ack_configure(x, serial);
}
static void probe_popup_cfg(void *data, struct xdg_popup *x, int32_t px, int32_t py,
                            int32_t pw, int32_t ph) {
    (void)x;
    struct popup_probe *p = data;
    p->x = px; p->y = py; p->w = pw; p->h = ph;
}
static void probe_popup_done(void *data, struct xdg_popup *x) {
    (void)x;
    ((struct popup_probe *)data)->done++;
}
static void probe_popup_repositioned(void *data, struct xdg_popup *x, uint32_t token) {
    (void)x;
    ((struct popup_probe *)data)->token = token;
}

static struct xdg_positioner *make_pos(struct xdg_wm_base *wm, int ax, int ay, int aw, int ah,
                                       int w, int h, uint32_t anchor, uint32_t gravity,
                                       uint32_t ca, int reactive) {
    struct xdg_positioner *pos = xdg_wm_base_create_positioner(wm);
    xdg_positioner_set_size(pos, w, h);
    xdg_positioner_set_anchor_rect(pos, ax, ay, aw, ah);
    xdg_positioner_set_anchor(pos, anchor);
    xdg_positioner_set_gravity(pos, gravity);
    xdg_positioner_set_constraint_adjustment(pos, ca);
    if (reactive) xdg_positioner_set_reactive(pos);
    return pos;
}

static void wait_probe_cfg(struct popup_probe *p, int target) {
    while (p->configured < target) assert(wl_display_dispatch(p->c->display) >= 0);
}

static struct wl_buffer *shm_buffer(struct client *c, int w, int h) {
    int fd = memfd_create("paint", MFD_CLOEXEC);
    assert(fd >= 0 && !ftruncate(fd, w*h*4));
    struct wl_shm_pool *pool = wl_shm_create_pool(c->shm, fd, w*h*4);
    close(fd);
    struct wl_buffer *b = wl_shm_pool_create_buffer(pool, 0, w, h, w*4, WL_SHM_FORMAT_XRGB8888);
    wl_shm_pool_destroy(pool);
    return b;
}

static void shm_commit(struct client *c, struct wl_surface *s, int w, int h) {
    struct wl_buffer *b = shm_buffer(c, w, h);
    wl_surface_attach(s, b, 0, 0);
    wl_surface_damage(s, 0, 0, w, h);
    wl_surface_commit(s);
    wl_buffer_destroy(b);
    sync_client(c);
}

// wl_surface.attach only changes pending state. The role is validated when a
// buffer is committed, so this client never reaches OPEN.
static void reject_unconfigured_commit(const char *path) {
    struct client c = {0};
    connect_client(&c, path);
    struct wl_buffer *b = shm_buffer(&c, 32, 32);
    struct xdg_surface *x = xdg_wm_base_get_xdg_surface(c.wm, c.surface);
    struct xdg_toplevel *top = xdg_surface_get_toplevel(x);
    wl_surface_attach(c.surface, b, 0, 0);
    wl_surface_commit(c.surface);
    assert(wl_display_roundtrip(c.display) < 0 && wl_display_get_error(c.display) == EPROTO);
    const struct wl_interface *iface = NULL;
    uint32_t error = wl_display_get_protocol_error(c.display, &iface, NULL);
    assert(iface == &xdg_surface_interface && error == XDG_SURFACE_ERROR_UNCONFIGURED_BUFFER);
    wl_buffer_destroy(b);
    xdg_toplevel_destroy(top);
    xdg_surface_destroy(x);
    disconnect_client(&c);
}

// Keep fractional size and scaled bounds independent. WLCS 1.8.1 trips both
// checks on the same commit and expects OUT_OF_BUFFER to take precedence.
static void reject_viewport(const char *path, enum wp_viewport_error expected) {
    struct client c = {0};
    connect_client(&c, path);
    struct wp_viewport *vp = wp_viewporter_get_viewport(c.viewporter, c.surface);
    wl_surface_set_buffer_scale(c.surface, 2);
    wp_viewport_set_destination(vp, 50, 50);
    wp_viewport_set_source(vp, wl_fixed_from_double(49.5), 0,
                           wl_fixed_from_double(50.5), wl_fixed_from_int(50));
    shm_commit(&c, c.surface, 200, 100); // exactly at the scaled right edge
    if (expected == WP_VIEWPORT_ERROR_BAD_SIZE) {
        wp_viewport_set_destination(vp, -1, -1);
    } else {
        wp_viewport_set_source(vp, wl_fixed_from_int(50), 0,
                               wl_fixed_from_double(50.5), wl_fixed_from_int(50));
    }
    wl_surface_commit(c.surface);
    assert(wl_display_roundtrip(c.display) < 0 && wl_display_get_error(c.display) == EPROTO);
    const struct wl_interface *iface = NULL;
    uint32_t id = 0;
    assert(wl_display_get_protocol_error(c.display, &iface, &id) == expected);
    assert(iface == &wp_viewport_interface && id == wl_proxy_get_id((struct wl_proxy *)vp));
    wp_viewport_destroy(vp);
    disconnect_client(&c);
}

// GTK commits fixed limits together with the first buffer, after configure.
static void fixed_dialog(struct client *c, struct xdg_surface *base, struct xdg_toplevel *top) {
    int prev = c->configures;
    host_bind(480, 300, 180);
    while (c->configures == prev) assert(wl_display_dispatch(c->display) >= 0);
    assert(c->mode == MAXIMIZED);
    int submitted = host_shm_count();
    xdg_toplevel_set_min_size(top, 120, 60);
    xdg_toplevel_set_max_size(top, 120, 60);
    xdg_surface_set_window_geometry(base, 4, 8, 120, 60);
    shm_commit(c, c->surface, 128, 76);
    while (c->mode) assert(wl_display_dispatch(c->display) >= 0);
    xdg_toplevel_set_maximized(top);
    next_configure(c);
    assert(!c->mode && !c->width && !c->height);
    xdg_toplevel_unset_maximized(top);
    next_configure(c);

    int before = c->downs;
    host_touch(0, 14, 18); // margin: must not claim this touch ID
    host_touch(0, 174, 120);
    while (c->downs == before) assert(wl_display_dispatch(c->display) >= 0);
    assert(c->touch_x == wl_fixed_from_int(20) && c->touch_y == wl_fixed_from_int(18));
    host_touch(4, 174, 120);

    // Centered 120x60 dialog (4x8 shadow) in 480x300 @ 1.5x -> logical bounds [-100..220] x [-70..130].
    static const struct xdg_surface_listener xs_l = { probe_surface_cfg };
    static const struct xdg_popup_listener xp_l = {
        probe_popup_cfg, probe_popup_done, probe_popup_repositioned,
    };
    struct popup_probe p1 = { .c = c }, p2 = { .c = c };
    struct wl_surface *s1 = wl_compositor_create_surface(c->compositor);
    struct xdg_surface *xs1 = xdg_wm_base_get_xdg_surface(c->wm, s1);
    struct xdg_positioner *pos1 = make_pos(c->wm, 0, 0, 120, 60, 140, 80,
        XDG_POSITIONER_ANCHOR_TOP_LEFT, XDG_POSITIONER_GRAVITY_TOP_LEFT,
        XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_X | XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_Y, 0);
    struct xdg_popup *xp1 = xdg_surface_get_popup(xs1, base, pos1);
    xdg_surface_add_listener(xs1, &xs_l, &p1);
    xdg_popup_add_listener(xp1, &xp_l, &p1);
    xdg_positioner_destroy(pos1);
    wl_surface_commit(s1);
    wait_probe_cfg(&p1, 1);
    assert(p1.x == -100 && p1.y == -70 && p1.w == 140 && p1.h == 80);

    // Reposition with token and slide inside the same SurfaceView bounds.
    struct xdg_positioner *pos1b = make_pos(c->wm, 0, 0, 120, 60, 110, 80,
        XDG_POSITIONER_ANCHOR_BOTTOM_RIGHT, XDG_POSITIONER_GRAVITY_BOTTOM_RIGHT,
        XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_X | XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_Y, 0);
    xdg_popup_reposition(xp1, pos1b, 77);
    xdg_positioner_destroy(pos1b);
    wait_probe_cfg(&p1, 2);
    assert(p1.token == 77 && p1.x == 110 && p1.y == 50 && p1.w == 110 && p1.h == 80);
    shm_commit(c, s1, 110, 80);
    host_wait_popup(1);

    // Nested popup constrained against the root toplevel's SurfaceView bounds.
    struct wl_surface *s2 = wl_compositor_create_surface(c->compositor);
    struct xdg_surface *xs2 = xdg_wm_base_get_xdg_surface(c->wm, s2);
    struct xdg_positioner *pos2 = make_pos(c->wm, 0, 0, 110, 80, 40, 30,
        XDG_POSITIONER_ANCHOR_BOTTOM_RIGHT, XDG_POSITIONER_GRAVITY_BOTTOM_RIGHT,
        XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_X | XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_Y, 0);
    struct xdg_popup *xp2 = xdg_surface_get_popup(xs2, xs1, pos2);
    xdg_surface_add_listener(xs2, &xs_l, &p2);
    xdg_popup_add_listener(xp2, &xp_l, &p2);
    xdg_positioner_destroy(pos2);
    wl_surface_commit(s2);
    wait_probe_cfg(&p2, 1);
    assert(p2.x == 70 && p2.y == 50 && p2.w == 40 && p2.h == 30);
    shm_commit(c, s2, 40, 30);
    host_wait_popup(2);
    xdg_popup_destroy(xp2); xdg_surface_destroy(xs2); wl_surface_destroy(s2);
    sync_client(c);
    host_wait_popup(1);
    xdg_popup_destroy(xp1); xdg_surface_destroy(xs1); wl_surface_destroy(s1);
    sync_client(c);
    host_wait_popup(0);

    xdg_toplevel_set_min_size(top, 480, 180);
    xdg_toplevel_set_max_size(top, 480, 180);
    xdg_surface_set_window_geometry(base, 0, 0, 480, 180);
    shm_commit(c, c->surface, 480, 180);

    // The next mapping must not inherit the previous fixed dialog's limits.
    wl_surface_attach(c->surface, NULL, 0, 0);
    wl_surface_commit(c->surface);
    xdg_toplevel_set_fullscreen(top, NULL);
    wl_surface_commit(c->surface);
    next_configure(c);
    assert(c->mode == FULLSCREEN && c->width == 320);
    xdg_toplevel_unset_fullscreen(top);
    next_configure(c);
    xdg_surface_set_window_geometry(base, 0, 0, 320, 200);
    shm_commit(c, c->surface, 320, 200);
    while (c->mode != MAXIMIZED) assert(wl_display_dispatch(c->display) >= 0);
    assert(c->width == 320 && c->height == 200);
    assert(host_shm_count() == submitted + 5);
    host_bind(320, 200, 120);
}

static void editor_delete(void *data, struct zwp_text_input_v3 *ti, uint32_t before, uint32_t after) {
    (void)ti;
    assert(before == 3 && after == 0);
    *(int *)data = 1;
}

static void editor_done(void *data, struct zwp_text_input_v3 *ti, uint32_t serial) {
    (void)ti;
    assert(serial == 3 && *(int *)data == 1);
    *(int *)data = 2;
}

static void editor_snapshots(struct client *c) {
    struct zwp_text_input_v3 *ti = zwp_text_input_manager_v3_get_text_input(c->text, c->seat);
    host_focus();
    sync_client(c);
    // Identical editors on one text-input object, no intervening disable.
    for (unsigned i = 1; i <= 2; i++) {
        zwp_text_input_v3_enable(ti);
        zwp_text_input_v3_set_cursor_rectangle(ti, 0, 0, 72, 24);
        zwp_text_input_v3_commit(ti);
        sync_client(c);
        struct ime_snapshot ime = host_wait_editor(i, i, NULL);
        assert(ime.logical_width == 72 && ime.logical_height == 24);
    }

    zwp_text_input_v3_set_content_type(ti, ZWP_TEXT_INPUT_V3_CONTENT_HINT_SPELLCHECK,
                                       ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_EMAIL);
    zwp_text_input_v3_set_surrounding_text(ti, "a中", 4, 1);
    zwp_text_input_v3_set_text_change_cause(ti, ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_OTHER);
    zwp_text_input_v3_set_cursor_rectangle(ti, 7, 4, 1, 18);
    zwp_text_input_v3_commit(ti);
    sync_client(c);
    for (int scale = 1; scale <= 2; scale++) {
        if (scale == 2) host_bind(640, 400, 240); // geometry only
        struct ime_snapshot ime = host_wait_editor(2, 3, "a中");
        assert(ime.hint == ZWP_TEXT_INPUT_V3_CONTENT_HINT_SPELLCHECK);
        assert(ime.purpose == ZWP_TEXT_INPUT_V3_CONTENT_PURPOSE_EMAIL);
        assert(ime.cursor == 4 && ime.anchor == 1 && ime.cause == ZWP_TEXT_INPUT_V3_CHANGE_CAUSE_OTHER);
        assert(ime.x == 7 * scale && ime.y == 4 * scale && ime.width == scale && ime.height == 18 * scale);
        assert(ime.logical_width == 1 && ime.logical_height == 18);
        tick(c); // unchanged frame must not enqueue another snapshot
    }
    // A delayed edit from the first editor must never reach its replacement.
    static const struct zwp_text_input_v3_listener edits = {
        .delete_surrounding_text = editor_delete, .done = editor_done
    };
    int phase = 0;
    assert(!zwp_text_input_v3_add_listener(ti, &edits, &phase));
    host_delete_before(1, 4);
    host_delete_before(2, 3);
    while (phase != 2) assert(wl_display_dispatch(c->display) >= 0);

    zwp_text_input_v3_set_surrounding_text(ti, "", 0, 0);
    zwp_text_input_v3_commit(ti);
    sync_client(c);
    host_wait_editor(2, 4, ""); // Only the surrounding text changed.
    zwp_text_input_v3_enable(ti);
    zwp_text_input_v3_commit(ti);
    sync_client(c);
    struct ime_snapshot ime = host_wait_editor(3, 5, NULL);
    assert(!ime.hint && !ime.purpose && !ime.width && !ime.height);
    assert(ime.logical_width == -1 && ime.logical_height == -1);
    zwp_text_input_v3_disable(ti);
    zwp_text_input_v3_commit(ti);
    sync_client(c);
    host_wait_editor(0, 0, NULL);
    zwp_text_input_v3_destroy(ti);
    host_bind(320, 200, 120);
}

static void touch_up(void *data, struct wl_touch *touch, uint32_t serial, uint32_t ms, int id) {
    (void)data; (void)touch; (void)serial; (void)ms; (void)id;
}

static void pointer_motion(void *data, struct wl_pointer *ptr, uint32_t ms, wl_fixed_t x, wl_fixed_t y) {
    (void)ptr; (void)ms;
    struct client *c = data;
    c->pointer_x = x;
    c->pointer_y = y;
}

static void pointer_enter(void *data, struct wl_pointer *ptr, uint32_t serial, struct wl_surface *surface,
                          wl_fixed_t x, wl_fixed_t y) {
    (void)surface;
    pointer_motion(data, ptr, serial, x, y);
}

static void pointer_frame(void *data, struct wl_pointer *ptr) { (void)data; (void)ptr; }
static void pointer_leave(void *data, struct wl_pointer *ptr, uint32_t serial, struct wl_surface *surface) {
    (void)data; (void)ptr; (void)serial; (void)surface;
}

static void desktop_pan(struct client *c, struct xdg_surface *parent) {
    static const struct wl_touch_listener events = { .down = touch_down, .up = touch_up, .cancel = touch_cancel, .frame = touch_frame };
    static const struct wl_pointer_listener pointer = {
        .enter = pointer_enter, .leave = pointer_leave, .motion = pointer_motion, .frame = pointer_frame
    };
    struct wl_touch *touch = wl_seat_get_touch(c->seat);
    wl_touch_add_listener(touch, &events, c);
    struct wl_pointer *ptr = wl_seat_get_pointer(c->seat);
    wl_pointer_add_listener(ptr, &pointer, c);
    struct zwp_text_input_v3 *ti = zwp_text_input_manager_v3_get_text_input(c->text, c->seat);
    host_focus();
    host_desktop_panel(0);
    sync_client(c);
    zwp_text_input_v3_enable(ti);
    zwp_text_input_v3_set_cursor_rectangle(ti, 140, 155, 2, 18);
    zwp_text_input_v3_commit(ti);
    sync_client(c);
    struct ime_snapshot ime = host_wait_editor(4, 1, NULL);
    assert(ime.x == 440 && ime.y == 255);
    int before = c->configures;
    // Only presentation changes. The client, editor session, serial and
    // logical input location all stay fixed, including at non-unit scale.
    const struct { int h, inset; float lift; } cases[] = {
        {200, 180, 65}, {200, 220, 105}, {200, 0, 0}, {100, 240, 38.5f}, {300, 144, 115.5f}
    };
    for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); i++) {
        int h = cases[i].h;
        float scale = h / 200.f, lift = cases[i].lift;
        if (h != 200) {
            host_desktop_place(80, 100, h * 8 / 5, h);
            ime = host_wait_editor(4, 1, NULL);
            assert(ime.y == 100 + (155 * h + 100) / 200);
        }
        host_desktop_panel(cases[i].inset);
        ime = host_wait_editor(4, 1, NULL);
        assert(ime.x == (h == 200 ? 300 : 80) + 140 * scale && ime.y == 100 + 155 * scale - lift);
        assert(ime.height == 18 * scale && ime.logical_height == 18);
        host_desktop_expect_pan(lift, h);
        int downs = c->downs;
        host_desktop_point(140, 155 - lift / scale, ORWM_TOUCH_DOWN, 1);
        while (c->downs == downs) assert(wl_display_dispatch(c->display) >= 0);
        assert(c->touch_x == wl_fixed_from_int(140) && c->touch_y == wl_fixed_from_int(155));
        assert(c->pointer_x == c->touch_x && c->pointer_y == c->touch_y);
        host_desktop_point(0, 0, ORWM_TOUCH_CANCEL, 40);
        if (h != 200) {
            host_desktop_panel(0);
            ime = host_wait_editor(4, 1, NULL);
            assert(ime.y == 100 + (155 * h + 100) / 200);
        }
        sync_client(c);
        assert(c->configures == before);
    }
    zwp_text_input_v3_disable(ti);
    zwp_text_input_v3_commit(ti);
    sync_client(c);
    host_wait_editor(0, 0, NULL);
    zwp_text_input_v3_destroy(ti);
    // A fixed-size client commits half the column size. Use the actual
    // surface size when mapping both a click and a touch back to it.
    host_desktop_place(300, 100, 320, 200);
    xdg_surface_set_window_geometry(parent, 0, 0, 160, 100);
    shm_commit(c, c->surface, 160, 100);
    host_desktop_point(140, 160, ORWM_TOUCH_DOWN, 12);
    host_desktop_point(140, 160, ORWM_TOUCH_UP, 15);
    // A tap does not stand in for a missing caret, in either routing order.
    host_desktop_panel(180);
    sync_client(c);
    sync_client(c);
    host_desktop_place(300, 100, 320, 200);
    host_desktop_check_pan(0, 200);
    host_desktop_point(140, 160, ORWM_TOUCH_DOWN, 98);
    host_desktop_point(140, 160, ORWM_TOUCH_UP, 100);
    sync_client(c);
    sync_client(c);
    host_desktop_place(300, 100, 320, 200);
    host_desktop_check_pan(0, 200);

    ti = zwp_text_input_manager_v3_get_text_input(c->text, c->seat);
    zwp_text_input_v3_enable(ti);
    zwp_text_input_v3_commit(ti);
    sync_client(c);
    ime = host_wait_editor(5, 1, NULL);
    assert(!ime.width && !ime.height);
    host_desktop_place(300, 100, 320, 200);
    host_desktop_check_pan(0, 200);
    zwp_text_input_v3_set_cursor_rectangle(ti, 70, 78, 0, 2);
    zwp_text_input_v3_commit(ti);
    sync_client(c);
    ime = host_wait_editor(5, 2, NULL);
    assert(ime.y == 204 && ime.height == 4);
    host_desktop_expect_pan(52, 200);
    int downs = c->downs;
    host_desktop_point(140, 104, ORWM_TOUCH_DOWN, 132);
    while (c->downs == downs) assert(wl_display_dispatch(c->display) >= 0);
    assert(c->touch_x == wl_fixed_from_int(70) && c->touch_y == wl_fixed_from_int(78));
    assert(c->pointer_x == c->touch_x && c->pointer_y == c->touch_y);
    host_desktop_point(0, 0, ORWM_TOUCH_CANCEL, 140);
    zwp_text_input_v3_disable(ti);
    zwp_text_input_v3_commit(ti);
    sync_client(c);
    host_wait_editor(0, 0, NULL);
    host_desktop_expect_pan(0, 200);
    zwp_text_input_v3_destroy(ti);
    host_desktop_panel(0);
    xdg_surface_set_window_geometry(parent, 0, 0, 320, 200);
    shm_commit(c, c->surface, 320, 200);
    assert(before == c->configures);
    wl_touch_release(touch);
    wl_pointer_release(ptr);
}

static void transitions(struct client *c, struct xdg_surface *parent, struct xdg_toplevel *top) {
    static const struct wl_touch_listener events = { .down = touch_down, .cancel = touch_cancel, .frame = touch_frame };
    static const struct xdg_surface_listener config = { popup_ack };
    struct wl_touch *touch = wl_seat_get_touch(c->seat);
    wl_touch_add_listener(touch, &events, c);
    editor_snapshots(c);

    struct xdg_positioner *pos = xdg_wm_base_create_positioner(c->wm);
    xdg_positioner_set_size(pos, 40, 40);
    xdg_positioner_set_anchor_rect(pos, 30, 30, 8, 8);
    struct wl_surface *s = wl_compositor_create_surface(c->compositor);
    struct xdg_surface *xs = xdg_wm_base_get_xdg_surface(c->wm, s);
    struct xdg_popup *popup = xdg_surface_get_popup(xs, parent, pos);
    xdg_surface_add_listener(xs, &config, c);
    xdg_positioner_destroy(pos);
    wl_surface_commit(s);
    while (!c->popup_configured) assert(wl_display_dispatch(c->display) >= 0);
    shm_commit(c, s, 40, 40);
    host_wait_popup(1);
    tick(c);
    xdg_popup_destroy(popup);
    xdg_surface_destroy(xs);
    wl_surface_destroy(s);
    sync_client(c);
    host_wait_popup(0);

    host_touch(0, 14, 18);
    while (c->downs < 1) assert(wl_display_dispatch(c->display) >= 0);
    host_bind(0, 0, 0);
    while (!c->cancelled) assert(wl_display_dispatch(c->display) >= 0);
    host_touch(4, 14, 18);
    host_bind(320, 200, 120);
    host_touch(0, 14, 18);
    while (c->downs < 2) assert(wl_display_dispatch(c->display) >= 0);
    assert(c->cancelled == 1);
    host_touch(4, 14, 18);
    // The client can commit fullscreen before Android resizes its old view.
    host_client_view(120, 90);
    while (c->mode) assert(wl_display_dispatch(c->display) >= 0);
    xdg_toplevel_set_fullscreen(top, NULL);
    next_configure(c);
    assert(c->mode == FULLSCREEN && c->width == 320);
    shm_commit(c, c->surface, 320, 200);
    host_expect_view(0, 7, 120, 75);
    host_client_view(480, 300);
    shm_commit(c, c->surface, 320, 200);
    host_expect_view(0, 0, 480, 300);
    xdg_toplevel_unset_fullscreen(top);
    next_configure(c);
    assert(!c->mode);
    fixed_dialog(c, parent, top);
    wl_touch_release(touch);
    sync_client(c);

    host_desktop();
    shm_commit(c, c->surface, 320, 200); // deliberately no frame or presentation request
    host_wait_damage();
    sync_client(c);
    xdg_toplevel_set_fullscreen(top, NULL);
    next_configure(c);
    assert(!c->mode && c->width == 320); // only WM layout can grant it
    host_desktop_state(1);
    next_configure(c);
    assert(c->mode == (MAXIMIZED | FULLSCREEN));
    xdg_toplevel_unset_fullscreen(top);
    next_configure(c);
    assert(c->mode == (MAXIMIZED | FULLSCREEN));
    host_desktop_state(0);
    next_configure(c);
    assert(!c->mode);

    // Desktop canvas (640x400): window at x=300..620 lets popup cross parent to x=340 (canvas 640).
    static const struct xdg_surface_listener xs_l = { probe_surface_cfg };
    static const struct xdg_popup_listener xp_l = {
        probe_popup_cfg, probe_popup_done, probe_popup_repositioned,
    };
    host_desktop_place(300, 100, 320, 200);
    desktop_pan(c, parent);
    struct popup_probe pd = { .c = c };
    struct wl_surface *sd = wl_compositor_create_surface(c->compositor);
    struct xdg_surface *xsd = xdg_wm_base_get_xdg_surface(c->wm, sd);
    struct xdg_positioner *posd = make_pos(c->wm, 0, 0, 320, 200, 60, 40,
        XDG_POSITIONER_ANCHOR_RIGHT, XDG_POSITIONER_GRAVITY_RIGHT,
        XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_X | XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_Y, 1);
    struct xdg_popup *xpd = xdg_surface_get_popup(xsd, parent, posd);
    xdg_surface_add_listener(xsd, &xs_l, &pd);
    xdg_popup_add_listener(xpd, &xp_l, &pd);
    xdg_positioner_destroy(posd);
    wl_surface_commit(sd);
    wait_probe_cfg(&pd, 1);
    assert(pd.x == 280 && pd.y == 80 && pd.w == 60 && pd.h == 40 && pd.token == 0);
    // Move after configure, before the first mapped commit exposes current.reactive.
    host_desktop_place(350, 100, 320, 200);
    shm_commit(c, sd, 60, 40);
    host_wait_popup(1);
    sync_client(c);
    assert(pd.configured == 2 && pd.x == 230);

    // A reactive popup follows its parent visually without changing its layout bounds.
    struct zwp_text_input_v3 *ti = zwp_text_input_manager_v3_get_text_input(c->text, c->seat);
    zwp_text_input_v3_enable(ti);
    zwp_text_input_v3_set_cursor_rectangle(ti, 140, 155, 2, 18);
    zwp_text_input_v3_commit(ti);
    sync_client(c);
    host_wait_editor(6, 1, NULL);
    int before = c->configures;
    host_desktop_panel(180);
    assert(host_wait_editor(6, 1, NULL).y == 190);
    host_desktop_expect_pan(65, 200);
    host_desktop_panel(0);
    assert(host_wait_editor(6, 1, NULL).y == 255);
    sync_client(c);
    assert(c->configures == before && !pd.done && pd.configured == 2);
    zwp_text_input_v3_disable(ti);
    zwp_text_input_v3_commit(ti);
    sync_client(c);
    host_wait_editor(0, 0, NULL);
    zwp_text_input_v3_destroy(ti);

    // Moving desktop window left gives room; reactive popup slides back out without repositioned.
    host_desktop_place(100, 100, 320, 200);
    wait_probe_cfg(&pd, 3);
    assert(pd.x == 320 && pd.y == 80 && pd.token == 0);

    // Offscreen left desktop window (dst_x=-80) constrains left-anchored popup into visible canvas.
    host_desktop_place(-80, 100, 320, 200);
    struct xdg_positioner *posd2 = make_pos(c->wm, 0, 0, 320, 200, 60, 40,
        XDG_POSITIONER_ANCHOR_LEFT, XDG_POSITIONER_GRAVITY_LEFT,
        XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_X, 1);
    xdg_popup_reposition(xpd, posd2, 91);
    xdg_positioner_destroy(posd2);
    wait_probe_cfg(&pd, 4);
    assert(pd.token == 91 && pd.x == 80 && pd.y == 80);

    xdg_popup_destroy(xpd); xdg_surface_destroy(xsd); wl_surface_destroy(sd);
    sync_client(c);
    host_wait_popup(0);
    host_desktop_close();

    // Desktop -> rootless must clear desktop stage bounds and constrain to rootless 320x200.
    host_bind(320, 200, 120);
    sync_client(c);
    struct popup_probe pr = { .c = c };
    struct wl_surface *sr = wl_compositor_create_surface(c->compositor);
    struct xdg_surface *xsr = xdg_wm_base_get_xdg_surface(c->wm, sr);
    struct xdg_positioner *posr = make_pos(c->wm, 0, 0, 320, 200, 60, 40,
        XDG_POSITIONER_ANCHOR_RIGHT, XDG_POSITIONER_GRAVITY_RIGHT,
        XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_X, 0);
    struct xdg_popup *xpr = xdg_surface_get_popup(xsr, parent, posr);
    xdg_surface_add_listener(xsr, &xs_l, &pr);
    xdg_popup_add_listener(xpr, &xp_l, &pr);
    xdg_positioner_destroy(posr);
    wl_surface_commit(sr);
    wait_probe_cfg(&pr, 1);
    assert(pr.x == 260 && pr.y == 80);
    xdg_popup_destroy(xpr); xdg_surface_destroy(xsr); wl_surface_destroy(sr);
    sync_client(c);
}

enum client_case { VALID, SHORT_LAST_PAGE, TRUNCATED_DURING_UPLOAD, ATTACH_BEFORE_CONFIGURE };

static void run(enum client_case scenario) {
    static const struct xdg_surface_listener xdg_listener = { .configure = configure };
    static const struct xdg_toplevel_listener top_listener = { .configure = size };
    static const struct zxdg_toplevel_decoration_v1_listener deco_listener = { .configure = deco_configure };
    alarm(15); /* A watchdog only. Ordering uses protocol replies and host callbacks. */
    setvbuf(stdout, NULL, _IOLBF, 0);
    struct client c = { .tick = 5100000000123456ULL };
    const char *path = host_start();
    if (scenario == VALID) {
        reject_unconfigured_commit(path);
        reject_viewport(path, WP_VIEWPORT_ERROR_BAD_SIZE);
        reject_viewport(path, WP_VIEWPORT_ERROR_OUT_OF_BUFFER);
    }
    connect_client(&c, path);
    struct xdg_surface *x = xdg_wm_base_get_xdg_surface(c.wm, c.surface);
    struct xdg_toplevel *top = xdg_surface_get_toplevel(x);
    assert(!xdg_surface_add_listener(x, &xdg_listener, &c));
    assert(!xdg_toplevel_add_listener(top, &top_listener, &c));
    assert(c.deco_mgr);
    c.deco = zxdg_decoration_manager_v1_get_toplevel_decoration(c.deco_mgr, top);
    assert(!zxdg_toplevel_decoration_v1_add_listener(c.deco, &deco_listener, &c));
    zxdg_toplevel_decoration_v1_set_mode(c.deco, ZXDG_TOPLEVEL_DECORATION_V1_MODE_CLIENT_SIDE);
    if (scenario == VALID) xdg_toplevel_set_maximized(top);
    wl_surface_commit(c.surface);
    struct wl_buffer *early = NULL;
    if (scenario == ATTACH_BEFORE_CONFIGURE) {
        // GTK 3 attaches a window it painted while hidden right after the
        // initial commit and commits it once the configure is acknowledged.
        early = shm_buffer(&c, 320, 200);
        wl_surface_attach(c.surface, early, 0, 0);
    }
    sync_client(&c);
    if (c.deco) {
        zxdg_toplevel_decoration_v1_set_mode(c.deco, ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
        sync_client(&c);
        assert(!c.deco_configures && !c.configures);
    }
    host_open();
    while (!c.configures) assert(wl_display_dispatch(c.display) >= 0);
    assert(c.configures == 1 && c.width == 320 && c.deco_configures == 1);
    assert(c.deco_mode == ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
    int expected_decorations;
    if (scenario == ATTACH_BEFORE_CONFIGURE) {
        expected_decorations = 1; // the first buffer commits the negotiated mode
        int submitted = host_shm_count();
        wl_surface_commit(c.surface);
        sync_client(&c);
        assert(host_shm_count() == submitted + 1);
        wl_buffer_destroy(early);
    } else if (scenario != VALID) {
        expected_decorations = 1; // the first buffer commits the negotiated mode
        int bytes = 320 * 200 * 4 + 1;
        int fd = memfd_create("truncated", MFD_CLOEXEC);
        assert(fd >= 0 && !ftruncate(fd, bytes));
        struct wl_shm_pool *pool = wl_shm_create_pool(c.shm, fd, bytes);
        struct wl_buffer *b = wl_shm_pool_create_buffer(pool, 1, 320, 200, 1280, WL_SHM_FORMAT_XRGB8888);
        wl_shm_pool_destroy(pool);
        if (scenario == SHORT_LAST_PAGE) {
            assert(!ftruncate(fd, bytes - 1));
        } else {
            host_truncate_during_upload(fd);
        }
        wl_surface_attach(c.surface, b, 0, 0);
        wl_surface_commit(c.surface);
        while (wl_display_roundtrip(c.display) >= 0) {}
        assert(wl_display_get_error(c.display) == EPROTO);
        const struct wl_interface *iface = NULL;
        uint32_t id = 0;
        assert(wl_display_get_protocol_error(c.display, &iface, &id) == WL_SHM_ERROR_INVALID_FD);
        assert(iface == &wl_buffer_interface && id == wl_proxy_get_id((struct wl_proxy *)b));
        close(fd);
        wl_buffer_destroy(b);
    } else {
        expected_decorations = 2; // one bind and one final unbind across replacements
        host_expect_requests(1, 0);
        xdg_toplevel_unset_maximized(top);
        next_configure(&c);
        host_expect_requests(0, 0);
        wl_surface_commit(c.surface);
        sync_client(&c);
        // Replace an acknowledged decoration before attaching the first buffer.
        // Its successor must receive its own initial mode, even if identical.
        zxdg_toplevel_decoration_v1_destroy(c.deco);
        c.deco = zxdg_decoration_manager_v1_get_toplevel_decoration(c.deco_mgr, top);
        assert(!zxdg_toplevel_decoration_v1_add_listener(c.deco, &deco_listener, &c));
        zxdg_toplevel_decoration_v1_set_mode(c.deco, ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
        // This empty commit precedes the replacement object's first reply.
        wl_surface_commit(c.surface);
        next_configure(&c);
        assert(c.deco_configures == 2);
        draw(&c, 1);
        zxdg_toplevel_decoration_v1_unset_mode(c.deco);
        next_configure(&c);
        assert(c.deco_mode == ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
        frame(&c);
        remap(&c, top);
        dmabuf(&c);
        transitions(&c, x, top);
    }
    zxdg_toplevel_decoration_v1_destroy(c.deco);
    if (scenario == VALID) {
        wl_surface_commit(c.surface);
        sync_client(&c);
    }
    xdg_toplevel_destroy(top);
    xdg_surface_destroy(x);
    if (scenario == VALID || scenario == ATTACH_BEFORE_CONFIGURE) sync_client(&c);
    disconnect_client(&c);
    host_stop(expected_decorations);
}

int main(void) {
    run(ATTACH_BEFORE_CONFIGURE);
    run(SHORT_LAST_PAGE);
    run(TRUNCATED_DURING_UPLOAD);
    run(VALID);
    return 0;
}
