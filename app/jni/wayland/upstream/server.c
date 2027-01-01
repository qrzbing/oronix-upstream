/* The Java compositor thread owns all Wayland objects, from prepare to finish. */
#define _GNU_SOURCE
#include "wlbridge_priv.h"
#include "host.h"
#include "data.h"
#include "devices.h"
#include <wlr/types/wlr_fractional_scale_v1.h>
#include <wlr/types/wlr_viewporter.h>
#include <wlr/types/wlr_xdg_dialog_v1.h>
#include <wlr/types/wlr_xdg_activation_v1.h>
#include <wlr/types/wlr_xdg_output_v1.h>
#include <wlr/types/wlr_output_layout.h>
#include <wlr/types/wlr_presentation_time.h>
#include <wlr/util/edges.h>
#include "input.h"
#include "present.h"
#include "popup.h"
#include "wlgpu.h"
#include "wl_log.h"
#include <drm_fourcc.h>
#include <errno.h>
#include <math.h>
#include <stdlib.h>
#include <string.h>
#include <wlr/types/wlr_seat.h>
#include <wlr/types/wlr_text_input_v3.h>
#include <wlr/types/wlr_data_device.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <unistd.h>
#include <wlr/interfaces/wlr_output.h>
#include <wlr/types/wlr_linux_dmabuf_v1.h>
#include <wlr/types/wlr_shm.h>
#include <wlr/types/wlr_subcompositor.h>
#include <wlr/types/wlr_xdg_decoration_v1.h>

#define LOG(...) wl_log_write(ANDROID_LOG_INFO, "OronixWL", __VA_ARGS__)

struct layer {
    struct up_layer display;
    struct up_tile tile;
    int popup_id;
    struct wlr_presentation_feedback *feedback;
    struct wlr_surface *surface;
    struct wlr_buffer *pending;
    int64_t blocked_ns;
    struct wl_listener commit, unmap, destroy;
    int x, y, w, h, z;
};

struct window {
    struct wl_list link;
    struct wlr_xdg_toplevel *top;
    struct wl_listener title, app, parent, maximize, fullscreen, destroy;
    struct wl_listener minimize, move, resize, menu;
    struct wl_event_source *timer;
    int id, w, h, logical_w, logical_h, client_w, client_h, scale, flags;
    int64_t owner;
    double pan;
    struct { int64_t ms; double y; } press;
    uint32_t states;
    int limits[4], modal, committed_deco;
    struct wlr_xdg_toplevel_decoration_v1 *deco;
    struct wl_listener deco_request, deco_destroy;
    struct up_device_state devices;
    ANativeWindow *target;
    float hz;
    bool focused, armed;
    int64_t vsync;
    unsigned frames;
};

static struct {
    struct wl_display *display;
    struct wl_event_loop *loop;
    struct wl_event_source *listen, *wake;
    struct wlr_output output;
    struct wl_listener decoration;
    struct up_input input;
    struct wl_listener surface, top, activate;
    struct up_devices devices;
    struct up_desktop_ime ime;
    struct window *hover;
    double hover_x, hover_y;
    struct wlr_output_layout *layout;
    struct wl_list windows;
    int error;
    bool output_ready, input_ready;
} server;
const char *shm_path;

static void listen_to(struct wl_signal *signal, struct wl_listener *listener, wl_notify_func_t fn) {
    listener->notify = fn;
    wl_signal_add(signal, listener);
}

static void preferred_scale(struct wlr_surface *surface, int scale) {
    wlr_surface_set_preferred_buffer_scale(surface, (scale + 119) / 120);
    wlr_fractional_scale_v1_notify_scale(surface, scale / 120.);
}

static uint32_t requested_states(const struct window *w) {
    const struct wlr_xdg_toplevel_requested *r = &w->top->requested;
    return (r->maximized ? WL_DESK_STATE_MAXIMIZED : 0) |
           (r->fullscreen ? WL_DESK_STATE_FULLSCREEN : 0);
}

// Android owns the available canvas. wlroots owns the client's requests,
// including their reset on unmap. A desktop WM supplies its own state.
static uint32_t window_states(const struct window *w) {
    if (w->owner) return w->states;
    const struct wlr_xdg_toplevel_state *st = &w->top->current;
    bool fixed = st->min_width > 0 && st->min_height > 0 &&
                 st->min_width == st->max_width && st->min_height == st->max_height;
    if (fixed) return 0;
    if (w->top->requested.fullscreen) return WL_DESK_STATE_FULLSCREEN;
    if (w->top->requested.maximized || !(w->flags & WIN_FLAG_UNMAXIMIZED))
        return WL_DESK_STATE_MAXIMIZED;
    return 0;
}

static void configure(struct window *w) {
    struct wlr_xdg_surface *base = w->top->base;
    if (!base->initialized || !w->target) return;
    preferred_scale(base->surface, w->scale);
    if (w->deco)
        wlr_xdg_toplevel_decoration_v1_set_mode(w->deco, WLR_XDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
    uint32_t states = window_states(w);
    uint32_t tiled = ((states & WL_DESK_STATE_TILED_LEFT) ? WLR_EDGE_LEFT : 0) |
        ((states & WL_DESK_STATE_TILED_RIGHT) ? WLR_EDGE_RIGHT : 0) |
        ((states & WL_DESK_STATE_TILED_TOP) ? WLR_EDGE_TOP : 0) |
        ((states & WL_DESK_STATE_TILED_BOTTOM) ? WLR_EDGE_BOTTOM : 0);
    bool sized = w->owner || (states & (WL_DESK_STATE_MAXIMIZED | WL_DESK_STATE_FULLSCREEN));
    wlr_xdg_toplevel_set_size(w->top, sized ? w->logical_w : 0, sized ? w->logical_h : 0);
    wlr_xdg_toplevel_set_maximized(w->top, states & WL_DESK_STATE_MAXIMIZED);
    wlr_xdg_toplevel_set_fullscreen(w->top, states & WL_DESK_STATE_FULLSCREEN);
    wlr_xdg_toplevel_set_resizing(w->top, states & WL_DESK_STATE_RESIZING);
    wlr_xdg_toplevel_set_tiled(w->top, tiled);
    wlr_xdg_toplevel_set_activated(w->top, w->focused || (states & WL_DESK_STATE_ACTIVATED));
}

/* Dialog and limits are metadata of the current xdg role. */
static void metadata(struct window *w) {
    struct wlr_xdg_dialog_v1 *dialog = wlr_xdg_dialog_v1_try_from_wlr_xdg_toplevel(w->top);
    int modal = !dialog ? WL_MODAL_LEGACY_UNKNOWN :
        dialog->modal ? WL_MODAL_EXPLICIT_TRUE : WL_MODAL_EXPLICIT_FALSE;
    if (w->modal != modal) up_notify(w->id, CB_MODAL, NULL, w->modal = modal, 0);
    struct wlr_xdg_toplevel_state *st = &w->top->current;
    int limits[4] = { st->min_width, st->min_height, st->max_width, st->max_height };
    if (memcmp(w->limits, limits, sizeof(limits))) {
        memcpy(w->limits, limits, sizeof(limits));
        up_event(w->id, CB_TOPLEVEL_LIMITS, limits[0], limits[1], limits[2], limits[3]);
        // GTK may supply fixed limits only with the first mapped buffer.
        uint32_t states = window_states(w);
        if (!w->owner && (w->top->scheduled.maximized != !!(states & WL_DESK_STATE_MAXIMIZED) ||
                          w->top->scheduled.fullscreen != !!(states & WL_DESK_STATE_FULLSCREEN))) configure(w);
    }
}

// A decoration may be replaced between commits, even with the same mode.
// Bind to its lifetime and let wlroots fold each reply into xdg_surface.configure.
static void decoration_request(struct wl_listener *listener, void *data) {
    (void)data;
    struct window *w = wl_container_of(listener, w, deco_request);
    configure(w);
}

static void unlink_decoration(struct window *w) {
    wl_list_remove(&w->deco_request.link);
    wl_list_remove(&w->deco_destroy.link);
    w->deco = NULL;
}

static void decoration_destroyed(struct wl_listener *listener, void *data) {
    (void)data;
    struct window *w = wl_container_of(listener, w, deco_destroy);
    unlink_decoration(w);
}

static void new_decoration(struct wl_listener *listener, void *data) {
    (void)listener;
    struct wlr_xdg_toplevel_decoration_v1 *deco = data;
    struct window *w = deco->toplevel->base->data;
    if (!w) return;
    w->deco = deco;
    listen_to(&deco->events.request_mode, &w->deco_request, decoration_request);
    listen_to(&deco->events.destroy, &w->deco_destroy, decoration_destroyed);
    configure(w);
}

static void activate(struct wl_listener *listener, void *data) {
    (void)listener;
    struct wlr_xdg_activation_v1_request_activate_event *ev = data;
    struct wlr_xdg_surface *base = wlr_xdg_surface_try_from_wlr_surface(ev->surface);
    if (base && base->role == WLR_XDG_SURFACE_ROLE_TOPLEVEL && base->data) {
        struct window *w = base->data;
        up_notify(w->id, CB_ACTIVATE, NULL, 0, 0);
    }
}

static void parent_changed(struct wl_listener *listener, void *data) {
    (void)data;
    struct window *w = wl_container_of(listener, w, parent);
    struct window *parent = w->top->parent ? w->top->parent->base->data : NULL;
    up_notify(w->id, CB_PARENT, NULL, parent ? parent->id : 0, 0);
}

static void commit_toplevel(struct window *w) {
    struct wlr_xdg_surface *xdg = w->top->base;
    if (xdg->initial_commit) {
        if (!w->id) {
            struct wl_resource *resource = xdg->surface->resource;
            pid_t pid;
            wl_client_get_credentials(wl_resource_get_client(resource), &pid, NULL, NULL);
            w->id = up_open(pid, w->top->title, w->top->app_id, requested_states(w));
            if (!w->id) { wl_resource_post_no_memory(resource); return; }
            LOG("wlroots open id=%d pid=%d", w->id, pid);
            if (w->top->parent) parent_changed(&w->parent, NULL);
        }
        configure(w);
    } else if (!xdg->initialized) {
        up_requests(w->id, requested_states(w), 0);
    }

    // A replacement inherits the last committed mode until its own reply
    // is acknowledged and committed. Only a commit without an object unbinds.
    if (w->deco && !w->deco->current.mode) return;
    int mode = w->deco ? w->deco->current.mode : WL_DECO_MODE_UNSET;
    if (mode == w->committed_deco) return;
    w->committed_deco = mode;
    up_event(w->id, CB_DECO_MODE, mode != 0, w->deco ? w->deco->requested_mode : 0, mode, 0);
}

static void committed(struct wl_listener *listener, void *data) {
    struct layer *layer = wl_container_of(listener, layer, commit);
    struct wlr_surface *s = data;
    struct wlr_xdg_surface *xdg = wlr_xdg_surface_try_from_wlr_surface(s);
    if (xdg && xdg->role_resource) {
        if (xdg->role == WLR_XDG_SURFACE_ROLE_TOPLEVEL && xdg->data)
            commit_toplevel(xdg->data);
        else if (xdg->role == WLR_XDG_SURFACE_ROLE_POPUP && xdg->initial_commit && xdg->popup)
            up_popup_init(xdg->popup);
    }
    struct wlr_presentation_feedback *fb = wlr_presentation_surface_sampled(s);
    if (!xdg && !wlr_subsurface_try_from_wlr_surface(s)) {
        wlr_presentation_feedback_destroy(fb);
        return;
    }
    if (fb || s->current.buffer || !wlr_surface_has_buffer(s)) {
        wlr_presentation_feedback_destroy(layer->feedback);
        if (!wlr_surface_has_buffer(s)) {
            wlr_presentation_feedback_destroy(fb);
            fb = NULL;
        }
        layer->feedback = fb;
    }
    if (s->current.buffer || !wlr_surface_has_buffer(s)) {
        layer->blocked_ns = 0;
        wlr_buffer_unlock(layer->pending);
        layer->pending = s->current.buffer ? wlr_buffer_lock(s->current.buffer) : NULL;
    }
}

static void clear_layer(struct layer *layer) {
    if (layer->popup_id) {
        up_event(layer->popup_id, CB_POPUP_CLOSE, 0, 0, 0, 0);
        layer->popup_id = 0;
    }
    up_publish(&layer->tile, (struct up_tile){0});
    wlr_presentation_feedback_destroy(layer->feedback);
    layer->feedback = NULL;
    up_retire(&layer->display);
    wlr_buffer_unlock(layer->pending);
    layer->pending = NULL;
    layer->z = 0;
}

static void unmapped(struct wl_listener *listener, void *data) {
    (void)data;
    struct layer *layer = wl_container_of(listener, layer, unmap);
    struct wlr_surface *s = layer->surface;
    up_device_unmap(&server.devices, s);
    if (server.input.seat->keyboard_state.focused_surface == s) up_focus(&server.input, NULL);
    struct wlr_xdg_surface *xdg = wlr_xdg_surface_try_from_wlr_surface(s);
    if (xdg && xdg->role == WLR_XDG_SURFACE_ROLE_TOPLEVEL && xdg->data) {
        struct window *w = xdg->data;
        w->press.ms = -1;
    }
    struct wlr_subsurface *sub = wlr_subsurface_try_from_wlr_surface(s);
    if (sub && sub->parent && !sub->parent->mapped) {
        up_publish(&layer->tile, (struct up_tile){0});
        wlr_presentation_feedback_destroy(layer->feedback);
        layer->feedback = NULL;
        // Ancestor unmap leaves this child's applied buffer intact.
        if (layer->display.gpu) wlgpu_win_detach(layer->display.gpu);
        layer->z = 0;
    } else clear_layer(layer);
}

static void surface_destroyed(struct wl_listener *listener, void *data) {
    (void)data;
    struct layer *layer = wl_container_of(listener, layer, destroy);
    wl_list_remove(&layer->unmap.link);
    wl_list_remove(&layer->commit.link);
    wl_list_remove(&layer->destroy.link);
    clear_layer(layer);
    free(layer);
}

static void new_surface(struct wl_listener *listener, void *data) {
    (void)listener;
    struct wlr_surface *s = data;
    struct layer *layer = calloc(1, sizeof(*layer));
    if (!layer) { wl_resource_post_no_memory(s->resource); return; }
    s->data = layer;
    layer->surface = s;
    preferred_scale(s, lround(server.output.scale * 120));
    listen_to(&s->events.commit, &layer->commit, committed);
    listen_to(&s->events.unmap, &layer->unmap, unmapped);
    listen_to(&s->events.destroy, &layer->destroy, surface_destroyed);
}

static void title_changed(struct wl_listener *listener, void *data) {
    (void)data;
    struct window *w = wl_container_of(listener, w, title);
    up_notify(w->id, CB_TITLE, w->top->title, 0, 0);
}

static void app_changed(struct wl_listener *listener, void *data) {
    (void)data;
    struct window *w = wl_container_of(listener, w, app);
    up_notify(w->id, CB_APP_ID, w->top->app_id, 0, 0);
}

static void maximize(struct wl_listener *listener, void *data) {
    (void)data;
    struct window *w = wl_container_of(listener, w, maximize);
    up_requests(w->id, requested_states(w), w->top->requested.maximized ?
              WL_TOPLEVEL_REQ_SET_MAXIMIZED : WL_TOPLEVEL_REQ_UNSET_MAXIMIZED);
    configure(w);
}

static void fullscreen(struct wl_listener *listener, void *data) {
    (void)data;
    struct window *w = wl_container_of(listener, w, fullscreen);
    up_requests(w->id, requested_states(w), w->top->requested.fullscreen ?
              WL_TOPLEVEL_REQ_SET_FULLSCREEN : WL_TOPLEVEL_REQ_UNSET_FULLSCREEN);
    configure(w);
}

static void minimize(struct wl_listener *listener, void *data) {
    (void)data;
    struct window *w = wl_container_of(listener, w, minimize);
    up_notify(w->id, CB_TOPLEVEL_REQ, NULL, WL_TOPLEVEL_REQ_SET_MINIMIZED, 0);
}

// The host may take over an interaction only while this toplevel (including
// its subsurfaces) holds the implicit grab that generated the request.
static bool owns_interaction(struct window *w, struct wlr_seat_client *client, uint32_t serial) {
    struct wlr_seat *seat = server.input.seat;
    if (!client || client->seat != seat) return false;
    struct wlr_surface *origin;
    if (wlr_seat_validate_pointer_grab_serial(seat, NULL, serial)) {
        origin = seat->pointer_state.focused_surface;
    } else {
        struct wlr_touch_point *point;
        if (!wlr_seat_validate_touch_grab_serial(seat, NULL, serial, &point)) return false;
        origin = point->surface;
    }
    return origin && wlr_surface_get_root_surface(origin) == w->top->base->surface;
}

static void move(struct wl_listener *listener, void *data) {
    struct window *w = wl_container_of(listener, w, move);
    struct wlr_xdg_toplevel_move_event *ev = data;
    if (!owns_interaction(w, ev->seat, ev->serial)) return;
    up_notify(w->id, CB_TOPLEVEL_REQ, NULL, WL_TOPLEVEL_REQ_MOVE, 0);
}

static void resize(struct wl_listener *listener, void *data) {
    struct window *w = wl_container_of(listener, w, resize);
    struct wlr_xdg_toplevel_resize_event *ev = data;
    if (!owns_interaction(w, ev->seat, ev->serial)) return;
    up_notify(w->id, CB_TOPLEVEL_REQ, NULL, WL_TOPLEVEL_REQ_RESIZE, ev->edges);
}

static void menu(struct wl_listener *listener, void *data) {
    struct window *w = wl_container_of(listener, w, menu);
    struct wlr_xdg_toplevel_show_window_menu_event *ev = data;
    up_event(w->id, CB_TOPLEVEL_REQ, WL_TOPLEVEL_REQ_SHOW_MENU, ev->x, ev->y, 0);
}

static void top_destroyed(struct wl_listener *listener, void *data) {
    (void)data;
    struct window *w = wl_container_of(listener, w, destroy);
    if (server.hover == w) server.hover = NULL;
    if (w->deco) unlink_decoration(w);
    w->top->base->data = NULL;
    if (w->timer) wl_event_source_remove(w->timer);
    up_device_release(&w->devices);
    wl_list_remove(&w->minimize.link);
    wl_list_remove(&w->move.link);
    wl_list_remove(&w->resize.link);
    wl_list_remove(&w->menu.link);
    wl_list_remove(&w->title.link);
    wl_list_remove(&w->app.link);
    wl_list_remove(&w->parent.link);
    wl_list_remove(&w->maximize.link);
    wl_list_remove(&w->fullscreen.link);
    wl_list_remove(&w->destroy.link);
    wl_list_remove(&w->link);
    if (w->id) {
#ifdef WL_HOST_TEST
        wl_test_window(w->id, NULL);
#endif
        up_notify(w->id, CB_CLOSE, NULL, 0, 0);
        LOG("wlroots close id=%d frames=%u", w->id, w->frames);
    }
    if (w->target) ANativeWindow_release(w->target);
    free(w);
}

static void new_top(struct wl_listener *listener, void *data) {
    (void)listener;
    struct wlr_xdg_toplevel *top = data;
    struct window *w = calloc(1, sizeof(*w));
    if (!w) { wl_resource_post_no_memory(top->resource); return; }
    top->base->data = w;
    w->top = top;
    w->hz = server.output.refresh / 1000.f;
    wl_list_insert(&server.windows, &w->link);
    w->scale = lround(server.output.scale * 120);
    listen_to(&top->events.request_minimize, &w->minimize, minimize);
    listen_to(&top->events.request_move, &w->move, move);
    listen_to(&top->events.request_resize, &w->resize, resize);
    listen_to(&top->events.request_show_window_menu, &w->menu, menu);
    listen_to(&top->events.destroy, &w->destroy, top_destroyed);
    listen_to(&top->events.set_title, &w->title, title_changed);
    listen_to(&top->events.set_app_id, &w->app, app_changed);
    listen_to(&top->events.set_parent, &w->parent, parent_changed);
    listen_to(&top->events.request_maximize, &w->maximize, maximize);
    listen_to(&top->events.request_fullscreen, &w->fullscreen, fullscreen);
}

struct traversal {
    const struct up_view *view;
    int z;
    bool request;
};

static void draw(struct wlr_surface *s, int sx, int sy, void *data) {
    struct traversal *t = data;
    const struct up_view *v = t->view;
    struct window *win = v->window;
    struct layer *l = s->data;
    if (!l || !s->mapped) return;
    if (l->display.gpu && win->owner && !l->tile.id) wlgpu_win_set_stream_culled(l->display.gpu, 0);
    if (!l->z) wlr_surface_send_enter(s, &server.output);
    preferred_scale(s, win->scale);
    int x = lround(v->ox + sx * v->dx), y = lround(v->oy + sy * v->dy);
    int width = lround(fmax(1, s->current.width * v->dx));
    int height = lround(fmax(1, s->current.height * v->dy));
    int z = ++t->z;
    struct wlr_surface *root = wlr_surface_get_root_surface(s);
    // OPEN describes the role lifetime, independent of GPU submission and position.
    if (s == root && root != win->top->base->surface && !l->popup_id) {
        pthread_mutex_lock(&g_lock);
        l->popup_id = g_next_win_id++;
        queue_cb_ints(CB_POPUP_OPEN, l->popup_id, win->id, x, y, width, height);
        pthread_mutex_unlock(&g_lock);
    }
    if (l->pending) {
        if (l->blocked_ns && !win->vsync) { t->request = true; return; }
        struct timespec now;
        clock_gettime(CLOCK_MONOTONIC, &now);
        int64_t ns = (int64_t)now.tv_sec * 1000000000 + now.tv_nsec;
        if (!l->blocked_ns || ns - l->blocked_ns < 500000000) {
            int rc = up_present(&l->display, server.loop, s, l->pending, win->target,
                                x, y, width, height, z, win->hz);
            if (!rc) {
                if (!l->blocked_ns) l->blocked_ns = ns;
                t->request = true;
                return;
            }
            if (rc < 0) {
                wl_client_post_implementation_error(wl_resource_get_client(s->resource), "unsupported or unreadable buffer");
                return;
            }
            if (win->owner && l->tile.id) {
                wlgpu_stream_sink_mark_dirty();
                up_request_desktop_frame();
            }
            up_hud(win->id, s != win->top->base->surface, l->display.mode);
            if (s == win->top->base->surface && ++win->frames == 1)
                LOG("wlroots first frame id=%d size=%dx%d", win->id, width, height);
        } else {
            wlr_presentation_feedback_destroy(l->feedback);
            l->feedback = NULL;
        }
        l->blocked_ns = 0;
        wlr_buffer_unlock(l->pending);
        l->pending = NULL;
    } else if (l->display.gpu && (x != l->x || y != l->y || width != l->w || height != l->h || z != l->z)) {
        struct wlgpu_win *gpu = l->display.gpu;
        wlgpu_win_set_rect(gpu, wlgpu_win_detach_gen(gpu), win->target, x, y, width, height, z, 1);
    }
    if (win->owner && l->display.gpu && (l->tile.id != win->id || l->z != z ||
        l->x != x || l->y != y || l->w != width || l->h != height ||
        l->tile.canvas_w != win->w || l->tile.canvas_h != win->h)) {
        struct layer *parent = root ? root->data : NULL;
        int popup = parent ? parent->popup_id : 0;
        up_publish(&l->tile, (struct up_tile){ NULL, l->display.gpu, win->id, popup, z,
                                             x, y, width, height, win->w, win->h });
    }
    if (l->feedback) {
        if (win->vsync > 0 && l->display.gpu) {
            struct wlr_presentation_event event = {
                .output = &server.output, .tv_sec = win->vsync / 1000000000,
                .tv_nsec = win->vsync % 1000000000, .refresh = lround(1e9 / win->hz),
                .flags = 1, // VSYNC, no hardware timestamp or sequence number
            };
            wlr_presentation_feedback_send_presented(l->feedback, &event);
            wlr_presentation_feedback_destroy(l->feedback);
            l->feedback = NULL;
        } else t->request = true;
    }
    l->x = x; l->y = y; l->w = width; l->h = height; l->z = z;
    if (!wl_list_empty(&s->current.frame_callback_list)) {
        if (win->vsync > 0) {
            struct timespec ts = { win->vsync / 1000000000, win->vsync % 1000000000 };
            wlr_surface_send_frame_done(s, &ts);
        } else t->request = true;
    }
}

static struct up_viewport desktop_viewport(const struct up_view *v, const struct ime_snapshot *ime) {
    struct window *w = v->window;
    if (!w->owner) return (struct up_viewport){0};
    struct up_viewport view = {
        .owner = w->owner, .w = v->w, .h = v->h, .tap_y = -1,
        .client_w = v->base->geometry.width, .client_h = v->base->geometry.height
    };
    bool active = w->owner == server.ime.owner && w->id == server.ime.target &&
                  w->focused && v->base->surface->mapped;
    if (active) {
        view.bottom = server.ime.bottom;
        view.margin = server.ime.margin;
        if (server.ime.tap_session == ime->session && server.ime.tap_time_ms >= 0 &&
                server.ime.tap_time_ms == w->press.ms) view.tap_y = w->press.y;
    }
    return view;
}

static void publish_input(const struct up_view *v, const struct up_popups *popups) {
    struct window *w = v->window;
    struct wlr_xdg_surface *base = v->base;
    struct ime_snapshot ime = { .logical_width = -1, .logical_height = -1 };
    const char *surrounding = NULL;
    struct wlr_xdg_popup *grab = popups->grab;
    struct wlr_surface *keyboard = grab ? grab->base->surface : base->surface;
    if (w->focused && w->target && base->surface->mapped) up_focus(&server.input, keyboard);
    if (w->focused && base->surface->mapped && up_has_text(&server.input, keyboard, true)) {
        const struct wlr_text_input_v3 *ti = server.input.active_ti;
        const struct wlr_text_input_v3_state *st = &ti->current;
        ime.session = server.input.editor;
        ime.serial = ti->current_serial;
        ime.hint = st->content_type.hint;
        ime.purpose = st->content_type.purpose;
        surrounding = st->surrounding.text;
        ime.cursor = st->surrounding.cursor;
        ime.anchor = st->surrounding.anchor;
        ime.cause = st->text_change_cause;
        if ((st->features & WLR_TEXT_INPUT_V3_FEATURE_CURSOR_RECTANGLE) &&
            base->geometry.width > 0 && base->geometry.height > 0) {
            int tx = 0, ty = 0;
            if (grab) wlr_xdg_popup_get_toplevel_coords(grab,
                grab->current.geometry.x - grab->base->geometry.x,
                grab->current.geometry.y - grab->base->geometry.y, &tx, &ty);
            ime.x = lround(v->ox + (tx + (double)st->cursor_rectangle.x) * v->dx);
            ime.y = lround(v->oy + (ty + (double)st->cursor_rectangle.y) * v->dy);
            ime.logical_width = st->cursor_rectangle.width;
            ime.logical_height = st->cursor_rectangle.height;
            ime.width = lround(st->cursor_rectangle.width * v->dx);
            ime.height = lround(st->cursor_rectangle.height * v->dy);
        }
    }
    w->pan = up_state(w->id, up_has_text(&server.input, base->surface, false),
                      grab != NULL, popups->reactive, desktop_viewport(v, &ime), ime, surrounding);
}

static void pointer(struct window *w, const struct up_cmd *cmd);

struct up_view up_window_view(struct window *w) {
    struct up_view v = {
        .id = w->id, .w = w->w, .h = w->h, .scale = w->scale, .target = w->target,
        .base = w->top->base, .pointer = pointer, .window = w, .dx = 1, .dy = 1,
        .logical_w = w->logical_w, .logical_h = w->logical_h,
    };
    const struct wlr_box *box = &v.base->geometry;
    if (v.w <= 0 || v.h <= 0 || box->width <= 0 || box->height <= 0) return v;
    v.dx = (double)v.w / box->width;
    v.dy = (double)v.h / box->height;
    // A rootless client can commit a different size from the suggested canvas.
    // Center its window geometry, not its shadow. Never enlarge a small dialog
    // beyond the canvas scale. Explicit client-fit and desktop layouts own sizing.
    // A client-sized SurfaceView can still have the previous frame's shape.
    bool client = w->flags & WIN_FLAG_UNMAXIMIZED;
    int view_w = client ? phys_to_log(v.w, w->scale) : w->logical_w;
    int view_h = client ? phys_to_log(v.h, w->scale) : w->logical_h;
    if (!w->owner && (box->width != view_w || box->height != view_h)) {
        double scale = fmin(v.dx, v.dy);
        if (!client && w->logical_w > 0 && w->logical_h > 0) {
            scale = fmin(scale, fmin((double)v.w / w->logical_w, (double)v.h / w->logical_h));
        }
        v.dx = v.dy = scale;
    }
    v.ox = (v.w - lround(box->width * v.dx)) / 2 - box->x * v.dx;
    v.oy = (v.h - lround(box->height * v.dy)) / 2 - box->y * v.dy;
    return v;
}

// The scene worker translates the entire surface tree in one operation.
// Keep layout, popup constraints and source cursor geometry unshifted.
static struct up_view input_view(struct window *w) {
    struct up_view v = up_window_view(w);
    v.oy -= w->pan;
    return v;
}

static void cull(struct wlr_surface *s, int x, int y, void *data) {
    (void)x; (void)y; (void)data;
    struct layer *l = s->data;
    up_publish(&l->tile, (struct up_tile){0});
    wlr_presentation_feedback_destroy(l->feedback);
    l->feedback = NULL;
    if (l->display.gpu) wlgpu_win_set_stream_culled(l->display.gpu, 1);
}

static int external_frame(void *data) {
    struct window *w = data;
    w->vsync = now_us() * 1000;
    w->armed = false;
    return 0;
}

void up_render(void) {
    struct window *w;
    wl_list_for_each(w, &server.windows, link) {
        struct wlr_xdg_surface *base = w->top->base;
        if (!w->id) continue;
        bool mapped = base->surface->mapped;
        metadata(w);
        struct up_view v = up_window_view(w);
        struct up_popups popups = up_popup_update(&v);
        publish_input(&v, &popups);
        up_device_publish(&server.devices, &w->devices, &v);
        if (w->states & WL_DESK_STATE_CULLED) {
            wlr_xdg_surface_for_each_surface(base, cull, NULL);
            continue;
        }
        if (!w->target || !mapped || base->geometry.width <= 0 || base->geometry.height <= 0) continue;
        if (w->client_w != base->geometry.width || w->client_h != base->geometry.height) {
            w->client_w = base->geometry.width;
            w->client_h = base->geometry.height;
            up_notify(w->id, CB_CLIENT_SIZE, NULL, w->client_w, w->client_h);
        }
        if (server.hover == w && !up_data_hovering() && !server.input.seat->pointer_state.button_count && !server.devices.active) {
            struct up_view input = input_view(w);
            struct up_point p = up_locate(&input, NULL, server.hover_x, server.hover_y);
            up_pointer(&server.input, p.surface, UP_PTR_MOTION, now_ms(), p.x, p.y, 0);
        }
        struct traversal t = { .view = &v };
        wlr_xdg_surface_for_each_surface(base, draw, &t);
        w->vsync = 0;
        if (t.request && !w->armed) {
            w->armed = true;
            if (w->owner) up_request_desktop_frame();
            else if (w->flags & WIN_FLAG_EXTERNAL_VSYNC) {
                if (!w->timer) w->timer = wl_event_loop_add_timer(server.loop, external_frame, w);
                if (!w->timer || wl_event_source_timer_update(w->timer, lround(1000 / w->hz)) < 0)
                    server.error = errno ? errno : ENOMEM;
            } else up_notify(w->id, CB_VSYNC, NULL, 0, 0);
        }
    }
    // A failed flush can destroy clients and enqueue CLOSE. Drain Java after it.
    wl_event_loop_dispatch_idle(server.loop);
    wl_display_flush_clients(server.display);
}

static void detach(struct wlr_surface *s, int x, int y, void *data) {
    (void)x; (void)y; (void)data;
    struct layer *l = s->data;
    up_device_cancel(&server.devices, s);
    if (!l) return;
    if (l->blocked_ns) {
        wlr_buffer_unlock(l->pending);
        l->pending = NULL;
        l->blocked_ns = 0;
    }
    cull(s, x, y, data);
    if (!l->display.gpu) return;
    wlgpu_win_set_stream_culled(l->display.gpu, 0);
    wlgpu_win_detach(l->display.gpu);
    l->z = 0;
}

static void pointer(struct window *w, const struct up_cmd *cmd) {
    struct wlr_xdg_surface *base = w->top->base;
    if (!base->surface->mapped || !w->target || w->w <= 0 || w->h <= 0) return;
    if (cmd->a == UP_PTR_AXIS || cmd->a == UP_PTR_LEAVE) {
        if (server.hover && server.hover != w) return;
        if (cmd->a == UP_PTR_LEAVE) server.hover = NULL;
        up_pointer(&server.input, NULL, cmd->a, cmd->ms, cmd->x, cmd->y, cmd->b);
        return;
    }
    struct up_view v = input_view(w);
    struct up_cmd adjusted = *cmd;
    up_adjust_pointer(&server.devices, &w->devices, &v, &adjusted);
    cmd = &adjusted;
    if (cmd->a <= UP_PTR_BTN_UP) {
        server.hover = w;
        server.hover_x = cmd->x;
        server.hover_y = cmd->y;
    }
    struct wlr_seat_pointer_state *ps = &server.input.seat->pointer_state;
    struct wlr_surface *grab = cmd->a <= UP_PTR_BTN_UP && ps->button_count ? ps->focused_surface : NULL;
    struct up_point p = up_locate(&v, grab, cmd->x, cmd->y);
    if (grab && !p.surface) return;
    up_pointer(&server.input, p.surface, cmd->a, cmd->ms, p.x, p.y, cmd->b);
    if (grab && cmd->a == UP_PTR_BTN_UP && !ps->button_count) {
        p = up_locate(&v, NULL, cmd->x, cmd->y);
        if (p.surface != ps->focused_surface)
            up_pointer(&server.input, p.surface, UP_PTR_MOTION, cmd->ms, p.x, p.y, 0);
    }
}

// Drag coordinates were mapped at the time of the Android event, before
// staging a file could outlive the current scene or keyboard position.
struct wlr_surface *up_hit(int id, float x, float y, double *sx, double *sy) {
    struct window *w;
    wl_list_for_each(w, &server.windows, link) {
        if (w->id != id || !w->target || !w->top->base->surface->mapped || w->w <= 0 || w->h <= 0) continue;
        if (w->owner) {
            struct wlr_xdg_surface *base = w->top->base;
            return wlr_xdg_surface_surface_at(base, x + base->geometry.x, y + base->geometry.y, sx, sy);
        }
        struct up_view v = up_window_view(w);
        struct up_point p = up_locate(&v, NULL, x, y);
        *sx = p.x;
        *sy = p.y;
        return p.surface;
    }
    return NULL;
}

static void cancel_device(struct wlr_surface *s, int x, int y, void *data) {
    (void)x; (void)y; (void)data;
    up_device_cancel(&server.devices, s);
}

static void blur(struct window *w) {
    w->press.ms = -1;
    if (server.hover == w) server.hover = NULL;
    wlr_xdg_surface_for_each_surface(w->top->base, cancel_device, NULL);
    up_popup_dismiss(w->top->base);
}

static void apply_target(struct window *w, struct up_cmd *cmd) {
    struct wlr_xdg_surface *base = w->top->base;
    bool change = w->target != cmd->target || w->owner != cmd->owner || w->flags != cmd->flags;
    bool resize = w->logical_w != cmd->logical_w || w->logical_h != cmd->logical_h || w->scale != cmd->scale;
    if (change) {
        up_data_cancel_hover(w->id);
        if (server.hover == w) server.hover = NULL;
        wlr_xdg_surface_for_each_surface(base, detach, NULL);
        up_device_release(&w->devices);
        if (w->timer) wl_event_source_timer_update(w->timer, 0);
        w->vsync = 0;
        w->armed = false;
    }
    if (w->target) ANativeWindow_release(w->target);
    w->target = cmd->target;
    cmd->target = NULL;
    if (change || resize) {
        w->press.ms = -1;
        w->pan = 0;
    }
    if (w->owner != cmd->owner) up_set_stage(w->id, (struct up_stage){0});
    w->owner = cmd->owner;
    w->flags = cmd->flags;
    if (!w->owner) w->states = 0;
    if (!w->target) return;
    w->w = cmd->width;
    w->h = cmd->height;
    w->logical_w = cmd->logical_w;
    w->logical_h = cmd->logical_h;
    w->scale = cmd->scale;
    if (change || resize || !base->configured) configure(w);
}

static void layout(struct up_cmd *cmd) {
    const struct up_layout *desk = cmd->layout;
    if (desk && !wl_desktop_sink_current(cmd->owner)) return;
    if (!desk) {
        up_desktop_cursor_release(&server.devices);
        if (server.ime.owner == cmd->owner) server.ime = (struct up_desktop_ime){0};
    }
    struct window *w;
    wl_list_for_each(w, &server.windows, link) {
        const struct up_layout_item *item = NULL;
        for (int i = 0; desk && i < desk->count; i++) {
            if (desk->items[i].id == w->id) { item = &desk->items[i]; break; }
        }
        if (!item) {
            if (w->owner == cmd->owner) apply_target(w, &(struct up_cmd){0});
            continue;
        }
        if (!w->id || (w->flags & WIN_FLAG_EXTERNAL_VSYNC)) continue;
        bool state_changed = w->states != item->states;
        if ((w->states ^ item->states) & WL_DESK_STATE_CULLED) {
            w->vsync = 0;
            w->armed = false;
        }
        w->states = item->states;
        w->hz = desk->hz;
        ANativeWindow_acquire(desk->target);
        apply_target(w, &(struct up_cmd){ .target = desk->target, .owner = cmd->owner,
            .width = log_to_phys(item->w, item->scale), .height = log_to_phys(item->h, item->scale),
            .logical_w = item->w, .logical_h = item->h, .scale = item->scale });
        if (state_changed) configure(w);
    }
}

static void update_output(const struct up_cmd *cmd) {
    struct wlr_output *o = &server.output;
    o->phys_width = cmd->logical_w;
    o->phys_height = cmd->logical_h;
    struct wlr_output_state state;
    wlr_output_state_init(&state);
    wlr_output_state_set_custom_mode(&state, cmd->width, cmd->height, cmd->refresh);
    wlr_output_state_set_scale(&state, cmd->scale / 120.f);
    if (!wlr_output_commit_state(o, &state)) LOGW("Wayland output update failed");
    wlr_output_state_finish(&state);
    struct window *w;
    wl_list_for_each(w, &server.windows, link) {
        if (!w->target) w->scale = cmd->scale;
        if (!w->owner && !(w->flags & WIN_FLAG_EXTERNAL_VSYNC)) w->hz = cmd->refresh / 1000.f;
    }
}

void up_apply(struct up_cmd *cmd) {
    struct window *w;
    switch (cmd->type) {
    case UP_OUTPUT: update_output(cmd); return;
    case UP_LAYOUT: layout(cmd); return;
    case UP_DESKTOP_IME:
        if (!wl_desktop_sink_current(cmd->ime.owner)) return;
        server.ime = cmd->ime;
        return;
    case UP_DESKTOP_FRAME:
        wl_list_for_each(w, &server.windows, link) {
            if (w->owner == cmd->owner && w->armed) {
                w->vsync = cmd->ns;
                w->armed = false;
            }
        }
        return;
    case UP_DESKTOP_CURSOR:
        if (wl_desktop_sink_current(cmd->owner)) up_desktop_cursor(&server.devices, &cmd->cursor);
        return;
    case UP_DATA: up_data_apply(cmd->payload); return;
    default: break;
    }
    if (!cmd->id) {
        if (cmd->type == UP_DEVICE) up_device_apply(&server.devices, NULL, NULL, cmd);
        return;
    }
    wl_list_for_each(w, &server.windows, link) {
        if (w->id != cmd->id) continue;
        struct wlr_xdg_surface *base = w->top->base;
        struct wlr_surface *focus = server.input.seat->keyboard_state.focused_surface;
        bool keyboard = w->focused && base->surface->mapped &&
                        (focus == base->surface || (focus && up_popup_owner(focus) == w));
        switch (cmd->type) {
        case UP_TARGET:
            if (w->target && w->target != cmd->target && !w->owner) up_popup_dismiss(base);
            if (!w->owner || cmd->target) apply_target(w, cmd);
            break;
        case UP_DEVICE: {
            if (cmd->device.type == DEV_UNLOCK && server.hover == w) server.hover = NULL;
            struct up_view v = input_view(w);
            const struct up_device_event *ev = &cmd->device;
            // Either route can arrive first. Once Android has confirmed a
            // tap, unrelated touches on the shifted view cannot replace it.
            if (ev->type == DEV_TOUCH && ev->logical && ev->kind == 0 && v.logical_h > 0 &&
                    w->owner && w->owner == server.ime.owner && w->id == server.ime.target &&
                    (server.ime.tap_time_ms < 0 || server.ime.tap_time_ms == ev->ms)) {
                w->press.ms = ev->ms;
                w->press.y = ev->y * ((double)v.h / v.logical_h);
            }
            up_device_apply(&server.devices, &w->devices, &v, cmd);
            break;
        }
        case UP_VSYNC:
            if (w->owner || (w->flags & WIN_FLAG_EXTERNAL_VSYNC)) break;
            if (w->armed) w->vsync = cmd->ns;
            w->armed = false;
            break;
        case UP_HZ:
            if (cmd->x >= 24 && cmd->x <= 480) w->hz = cmd->x;
            break;
        case UP_CLOSE:
            wlr_xdg_toplevel_send_close(w->top);
            break;
        case UP_FOCUS:
            if (cmd->a) {
                struct window *old;
                wl_list_for_each(old, &server.windows, link) {
                    if (old != w && old->focused) {
                        blur(old);
                        old->focused = false;
                        configure(old);
                    }
                }
                up_focus(&server.input, base->surface->mapped ? base->surface : NULL);
            } else if (w->focused) {
                blur(w);
                up_focus(&server.input, NULL);
            }
            w->focused = cmd->a;
            configure(w);
            break;
        case UP_DISMISS:
            up_popup_dismiss(base);
            break;
        case UP_KEY:
            if (keyboard && cmd->a >= 0)
                up_key(&server.input, cmd->ms, cmd->a, cmd->b, cmd->c, cmd->d);
            break;
        case UP_MODIFIERS:
            if (keyboard) up_modifiers(&server.input, cmd->ms, cmd->a);
            break;
        case UP_IME:
        case UP_IME_KEY:
            // A new editor can take focus inside the same surface while the edit waits.
            if (!keyboard || !server.input.active_ti || (uint32_t)cmd->d != server.input.editor) break;
            if (cmd->type == UP_IME_KEY)
                up_ime_key(&server.input, cmd->ms, cmd->a, cmd->b, cmd->c);
            else
                up_ime(&server.input, cmd->a, cmd->b, cmd->commit, cmd->preedit, cmd->c);
            break;
        case UP_POINTER:
            pointer(w, cmd);
            break;
        default: break;
        }
        return;
    }
}

/* No output-wide swapchain. Android owns display modes and per-window layers. */
static bool commit_output(struct wlr_output *output, const struct wlr_output_state *state) {
    (void)output;
    return !(state->committed & ~(WLR_OUTPUT_STATE_MODE | WLR_OUTPUT_STATE_SCALE));
}

static int accept_peer(int fd, uint32_t mask, void *data) {
    (void)data;
    if (mask & (WL_EVENT_ERROR | WL_EVENT_HANGUP)) { server.error = EIO; return 0; }
    int peer = accept4(fd, NULL, NULL, SOCK_CLOEXEC | SOCK_NONBLOCK);
    if (peer >= 0) {
        if (wl_list_length(wl_display_get_client_list(server.display)) >= MAX_CLIENTS ||
            !wl_client_create(server.display, peer)) close(peer);
    } else if (errno != EINTR && errno != EAGAIN && errno != ECONNABORTED) server.error = errno;
    return 0;
}

static int woken(int fd, uint32_t mask, void *data) {
    (void)data;
    if (mask & (WL_EVENT_ERROR | WL_EVENT_HANGUP)) { server.error = EIO; return 0; }
    eventfd_t value;
    if (eventfd_read(fd, &value) < 0 && errno != EINTR && errno != EAGAIN) server.error = errno;
    return 0;
}

bool up_prepare(int listener, int wake, int keymap, const char *path,
                int w, int h, int mm_w, int mm_h, int scale, int mhz) {
    wl_list_init(&server.windows);
    shm_path = path;
    struct wl_display *d = server.display = wl_display_create();
    if (!d) return false;
    server.loop = wl_display_get_event_loop(d);
    server.listen = wl_event_loop_add_fd(server.loop, listener, WL_EVENT_READABLE, accept_peer, NULL);
    server.wake = wl_event_loop_add_fd(server.loop, wake, WL_EVENT_READABLE, woken, NULL);
    if (!server.listen || !server.wake) return false;
    uint32_t formats[] = { DRM_FORMAT_ARGB8888, DRM_FORMAT_XRGB8888 };
    struct wlr_compositor *comp = wlr_compositor_create(d, 6, NULL);
    struct wlr_xdg_shell *shell = wlr_xdg_shell_create(d, 3);
    struct wlr_xdg_decoration_manager_v1 *decos = wlr_xdg_decoration_manager_v1_create(d);
    if (!comp || !shell || !decos || !wlr_subcompositor_create(d) ||
        !wlr_shm_create(d, 1, formats, 2) || !wlr_data_device_manager_create(d) ||
        !up_input_init(&server.input, d, keymap)) return false;
    server.input_ready = true;
    struct wlr_xdg_activation_v1 *activation = wlr_xdg_activation_v1_create(d);
    if (!activation || !wlr_xdg_wm_dialog_v1_create(d, 1) ||
        !wlr_fractional_scale_manager_v1_create(d, 1) || !wlr_viewporter_create(d) ||
        !wlr_presentation_create(d, NULL, 1) || !up_data_init(d, server.input.seat) ||
        !up_devices_init(&server.devices, d, &server.input)) return false;
    listen_to(&activation->events.request_activate, &server.activate, activate);
    static const struct wlr_output_impl impl = { .commit = commit_output };
    struct wlr_output_state state;
    wlr_output_state_init(&state);
    wlr_output_state_set_enabled(&state, true);
    wlr_output_state_set_scale(&state, scale / 120.f);
    wlr_output_state_set_custom_mode(&state, w, h, mhz);
    wlr_output_init(&server.output, NULL, &impl, server.loop, &state);
    wlr_output_state_finish(&state);
    server.output_ready = true;
    server.output.phys_width = mm_w;
    server.output.phys_height = mm_h;
    wlr_output_set_name(&server.output, "Android");
    server.layout = wlr_output_layout_create(d);
    if (!server.layout || !wlr_output_layout_add(server.layout, &server.output, 0, 0) ||
        !server.output.global || !wlr_xdg_output_manager_v1_create(d, server.layout)) return false;
    listen_to(&comp->events.new_surface, &server.surface, new_surface);
    listen_to(&shell->events.new_toplevel, &server.top, new_top);
    listen_to(&decos->events.new_toplevel_decoration, &server.decoration, new_decoration);

    if (wlgpu_available()) {
        struct wlr_linux_dmabuf_feedback_v1 fb = {0};
        struct wlr_linux_dmabuf_feedback_v1_tranche *t = wlr_linux_dmabuf_feedback_add_tranche(&fb);
        uint32_t dma[] = { formats[0], formats[1], DRM_FORMAT_XBGR8888, DRM_FORMAT_ABGR8888 };
        bool ok = t != NULL;
        for (size_t i = 0; ok && i < sizeof(dma) / sizeof(*dma); i++) {
            ok = wlr_drm_format_set_add(&t->formats, dma[i], WLGPU_MOD_LINEAR) &&
                (!wlgpu_has_ubwc() || wlr_drm_format_set_add(&t->formats, dma[i], WLGPU_MOD_QCOM_COMPRESSED));
        }
        struct wlr_linux_dmabuf_v1 *manager = ok ? wlr_linux_dmabuf_v1_create(d, 3, &fb) : NULL;
        wlr_linux_dmabuf_feedback_v1_finish(&fb);
        if (!manager) return false;
        wlr_linux_dmabuf_v1_set_check_dmabuf_callback(manager, up_check_dmabuf, NULL);
    }
    LOG("wlroots ready %dx%d %dmHz dma=%d", w, h, mhz, wlgpu_available());
    return true;
}

int up_dispatch(void) {
    if (server.error) return server.error;
    if (wl_event_loop_dispatch(server.loop, -1) < 0 && errno != EINTR) return errno;
#ifdef WL_HOST_TEST
    // Let the test WM apply committed stage changes before the next client flush.
    struct window *w;
    wl_list_for_each(w, &server.windows, link)
        if (w->id) wl_test_window(w->id, w->top->base);
#endif
    return server.error;
}

void up_destroy(void) {
    if (server.display) {
        wl_display_destroy_clients(server.display);
        if (server.activate.link.next) wl_list_remove(&server.activate.link);
        up_devices_finish(&server.devices);
        up_data_finish();
        if (server.input_ready) up_input_finish(&server.input);
        if (server.layout) wlr_output_layout_destroy(server.layout);
        if (server.output_ready) wlr_output_finish(&server.output);
        if (server.surface.link.next) wl_list_remove(&server.surface.link);
        if (server.top.link.next) wl_list_remove(&server.top.link);
        if (server.decoration.link.next) wl_list_remove(&server.decoration.link);
        if (server.listen) wl_event_source_remove(server.listen);
        if (server.wake) wl_event_source_remove(server.wake);
        wl_display_destroy(server.display);
    }
    shm_path = NULL;
    memset(&server, 0, sizeof(server));
    LOG("wlroots stopped");
}
