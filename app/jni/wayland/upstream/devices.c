#include "wlbridge_priv.h"
#include "devices.h"
#include "oronix_wm_proto.h"
#include <math.h>
#include <drm_fourcc.h>
#include <wlr/types/wlr_buffer.h>
#include <wlr/interfaces/wlr_tablet_tool.h>
#include <wlr/types/wlr_pointer_constraints_v1.h>
#include <wlr/types/wlr_pointer_gestures_v1.h>
#include <wlr/types/wlr_relative_pointer_v1.h>
#include <wlr/types/wlr_tablet_v2.h>
#include <wlr/types/wlr_xdg_shell.h>
#include <wlr/util/region.h>

static void add(struct wl_signal *signal, struct wl_listener *l, wl_notify_func_t fn) {
    l->notify = fn;
    wl_signal_add(signal, l);
}

static void constraint_gone(struct wl_listener *l, void *data) {
    (void)data;
    struct up_devices *d = wl_container_of(l, d, constraint_destroy);
    wl_list_remove(&l->link);
    d->active = NULL;
}

static void constrain(struct up_devices *d, struct wlr_pointer_constraint_v1 *next) {
    if (d->active == next) return;
    if (d->active) {
        struct wlr_pointer_constraint_v1 *old = d->active;
        constraint_gone(&d->constraint_destroy, NULL);
        wlr_pointer_constraint_v1_send_deactivated(old);
    }
    if (next) {
        d->active = next;
        add(&next->events.destroy, &d->constraint_destroy, constraint_gone);
        wlr_pointer_constraint_v1_send_activated(next);
    }
}

static void clear_cursor(struct up_devices *d) {
    if (d->cursor_surface) {
        wl_list_remove(&d->cursor_destroy.link);
        wl_list_remove(&d->cursor_commit.link);
        d->cursor_surface = NULL;
    }
    cursor_pix_unref(d->pixels);
    d->pixels = NULL;
}

static void cursor_gone(struct wl_listener *l, void *data) {
    (void)data;
    struct up_devices *d = wl_container_of(l, d, cursor_destroy);
    clear_cursor(d);
}

static void cursor_commit(struct wl_listener *l, void *data) {
    struct up_devices *d = wl_container_of(l, d, cursor_commit);
    struct wlr_surface *s = data;
    struct wlr_buffer *b = s->current.buffer;
    if (!b && wlr_surface_has_buffer(s)) return;
    cursor_pix_unref(d->pixels);
    d->pixels = NULL;
    d->hidden = !b;
    if (!b || b->width > MAX_CURSOR_DIM || b->height > MAX_CURSOR_DIM) return;
    void *ptr;
    size_t stride;
    uint32_t format;
    if (!wlr_buffer_begin_data_ptr_access(b, WLR_BUFFER_DATA_PTR_ACCESS_READ, &ptr, &format, &stride)) return;
    if ((format == DRM_FORMAT_ARGB8888 || format == DRM_FORMAT_XRGB8888) && stride >= 4U*b->width) {
        d->pixels = cursor_pix_alloc(b->width, b->height);
        if (d->pixels && !wl_shm_copy_bgra(d->pixels->rgba, b->width, ptr, stride,
                                           b->width, b->height, format == DRM_FORMAT_XRGB8888)) {
            cursor_pix_unref(d->pixels);
            d->pixels = NULL;
        }
    }
    wlr_buffer_end_data_ptr_access(b);
}

static void set_cursor(struct wl_listener *l, void *data) {
    struct up_devices *d = wl_container_of(l, d, set_cursor);
    struct wlr_seat_pointer_request_set_cursor_event *ev = data;
    if (ev->seat_client != d->input->seat->pointer_state.focused_client) return;
    d->hx = ev->hotspot_x;
    d->hy = ev->hotspot_y;
    if (d->cursor_surface == ev->surface && ev->surface) return;
    clear_cursor(d);
    d->cursor_surface = ev->surface;
    d->hidden = !ev->surface;
    if (ev->surface) {
        add(&ev->surface->events.commit, &d->cursor_commit, cursor_commit);
        add(&ev->surface->events.destroy, &d->cursor_destroy, cursor_gone);
    }
}

bool up_devices_init(struct up_devices *d, struct wl_display *display, struct up_input *in) {
    d->input = in;
    d->relative = wlr_relative_pointer_manager_v1_create(display);
    d->constraints = wlr_pointer_constraints_v1_create(display);
    d->gestures = wlr_pointer_gestures_v1_create(display);
    struct wlr_tablet_manager_v2 *manager = wlr_tablet_v2_create(display);
    if (!d->relative || !d->constraints || !d->gestures || !manager) return false;
    add(&in->seat->events.request_set_cursor, &d->set_cursor, set_cursor);
    static const struct wlr_tablet_impl impl = { .name = "Android" };
    wlr_tablet_init(&d->tablet, &impl, "Android stylus");
    d->tablet_v2 = wlr_tablet_create(manager, in->seat, &d->tablet.base);
    if (!d->tablet_v2) return false;
    for (int i = 0; i < 2; ++i) {
        struct wlr_tablet_tool *tool = &d->tools[i];
        tool->type = i ? WLR_TABLET_TOOL_TYPE_ERASER : WLR_TABLET_TOOL_TYPE_PEN;
        tool->hardware_serial = i + 1;
        tool->tilt = tool->pressure = tool->distance = true;
        wl_signal_init(&tool->events.destroy);
        d->tool_v2[i] = wlr_tablet_tool_create(manager, in->seat, tool);
        if (!d->tool_v2[i]) return false;
    }
    return true;
}

static void cursor_reset(struct up_cursor_layer *c) {
    wlgpu_win_destroy(&c->gpu);
    cursor_pix_unref(c->pix);
    *c = (struct up_cursor_layer){0};
}

static struct cursor_pix *cached_pix(struct cursor_pix **slot, int size, bool reticle) {
    if (!*slot || (*slot)->w != (uint32_t)size) {
        struct cursor_pix *pix = reticle ? cursor_rasterize_tablet_reticle(size)
                                         : cursor_rasterize_default_arrow(size);
        if (!pix) return NULL;
        cursor_pix_unref(*slot);
        *slot = pix;
    }
    return *slot;
}

void up_desktop_cursor_release(struct up_devices *d) {
    cursor_reset(&d->desktop_cursor);
    wlgpu_desktop_set_soft_cursor(0, 0, 0, 0, NULL, 0, 0, 0);
}

void up_devices_finish(struct up_devices *d) {
    if (d->set_cursor.link.next) wl_list_remove(&d->set_cursor.link);
    clear_cursor(d);
    cursor_reset(&d->desktop_cursor);
    cursor_pix_unref(d->arrow);
    cursor_pix_unref(d->reticle);
    d->arrow = d->reticle = NULL;
    for (int i = 0; i < 2; ++i) {
        if (d->tool_v2[i]) wl_signal_emit_mutable(&d->tools[i].events.destroy, &d->tools[i]);
    }
    if (d->tablet.impl) wlr_tablet_finish(&d->tablet);
}

void up_device_release(struct up_device_state *st) {
    cursor_reset(&st->cursor);
    st->positioned = false;
}

static bool bound(struct wl_list *list, struct wl_client *client) {
    struct wl_resource *resource;
    wl_resource_for_each(resource, list)
        if (wl_resource_get_client(resource) == client) return true;
    return false;
}

static void position(struct up_device_state *st, const struct up_view *v, double x, double y) {
    st->x = fmin(fmax(0, x), v->w - 1);
    st->y = fmin(fmax(0, y), v->h - 1);
    st->positioned = true;
}

static void paint(struct up_devices *d, struct up_cursor_layer *c, ANativeWindow *target,
                  int x, int y, int scale, int shape, bool visible) {
    if (!target) {
        cursor_reset(c);
        return;
    }
    if (!visible || (shape == WL_DESK_CURSOR_CLIENT && d->hidden)) {
        if (c->target != target) cursor_reset(c);
        else if (c->gpu && c->visible) {
            wlgpu_cursor_move(c->gpu, wlgpu_win_detach_gen(c->gpu), NULL, 0, 0, 0, 0, CURSOR_Z, 0);
            c->visible = false;
        }
        return;
    }
    struct cursor_pix *pix = shape == WL_DESK_CURSOR_CLIENT ? d->pixels : NULL;
    int size = cursor_default_size_px(scale);
    int hx = cursor_default_hotspot(size), hy = hx;
    if (pix) {
        hx = d->hx * d->cursor_surface->current.scale;
        hy = d->hy * d->cursor_surface->current.scale;
    } else if (shape < 0) {
        pix = cached_pix(&d->reticle, size, true);
        hx = hy = size / 2;
    } else {
        pix = cached_pix(&d->arrow, size, false);
    }
    if (!pix) return;
    if (c->gpu && c->target == target && c->pix == pix && c->gen == wlgpu_win_detach_gen(c->gpu)) {
        wlgpu_cursor_move(c->gpu, c->gen, target, x - hx, y - hy, pix->w, pix->h, CURSOR_Z, 1);
        c->visible = true;
        return;
    }
    if (!wlgpu_win_ensure(&c->gpu)) return;
    uint32_t gen = wlgpu_win_detach_gen(c->gpu);
    if (wlgpu_present_rgba(c->gpu, gen, target, x - hx, y - hy, pix->w, pix->h,
                           CURSOR_Z, pix->rgba, pix->w, pix->h) == 1 &&
        wlgpu_win_detach_gen(c->gpu) == gen) {
        cursor_pix_ref(pix);
        cursor_pix_unref(c->pix);
        c->pix = pix;
        c->target = target;
        c->gen = gen;
        c->visible = true;
    } else {
        cursor_pix_unref(c->pix);
        c->pix = NULL;
        c->target = NULL;
    }
}

void up_desktop_cursor(struct up_devices *d, const struct up_cursor *c) {
    if (c->target || !c->visible) {
        paint(d, &d->desktop_cursor, c->target, c->x, c->y, 120, c->shape, c->visible);
        wlgpu_desktop_set_soft_cursor(0, 0, 0, 0, NULL, 0, 0, 0);
    } else {
        cursor_reset(&d->desktop_cursor);
        bool hidden = c->shape == WL_DESK_CURSOR_CLIENT && d->hidden;
        struct cursor_pix *pix = hidden ? NULL :
            (c->shape == WL_DESK_CURSOR_CLIENT && d->pixels) ? d->pixels :
            cached_pix(&d->arrow, cursor_default_size_px(120), false);
        if (!pix) {
            wlgpu_desktop_set_soft_cursor(0, 0, 0, 0, NULL, 0, 0, 0);
            return;
        }
        int hx = pix == d->pixels ? d->hx * d->cursor_surface->current.scale : cursor_default_hotspot(pix->w);
        int hy = pix == d->pixels ? d->hy * d->cursor_surface->current.scale : hx;
        wlgpu_desktop_set_soft_cursor(c->x, c->y, hx, hy, pix->rgba, pix->w, pix->h, 1);
    }
}

void up_device_publish(struct up_devices *d, struct up_device_state *st, const struct up_view *v) {
    struct wlr_seat *seat = d->input->seat;
    struct wlr_surface *s = v->base->surface;
    struct wl_client *client = wl_resource_get_client(s->resource);
    struct wlr_seat_client *sc = wlr_seat_client_for_wl_client(seat, client);
    struct wlr_surface *focus = seat->pointer_state.focused_surface;
    struct wlr_pointer_constraint_v1 *next = NULL;
    if (focus && seat->keyboard_state.focused_surface == wlr_surface_get_root_surface(focus))
        next = wlr_pointer_constraints_v1_constraint_for_surface(d->constraints, focus, seat);
    if (next && !pixman_region32_contains_point(&next->region, floor(seat->pointer_state.sx),
                                                floor(seat->pointer_state.sy), NULL)) next = NULL;
    constrain(d, next);
    bool active = next && wlr_surface_get_root_surface(focus) == s;
    bool pinch = bound(&d->gestures->pinches, client);
    bool cursor = st->enabled && st->positioned && s->mapped && v->target;
    up_set_caps(v->id, (struct up_capabilities){
        .touch = sc && !wl_list_empty(&sc->touches), .tablet = wlr_surface_accepts_tablet_v2(s, d->tablet_v2),
        .pinch = pinch, .gestures = pinch || bound(&d->gestures->swipes, client) || bound(&d->gestures->holds, client),
        .constraint = active, .locked = active && next->type == WLR_POINTER_CONSTRAINT_V1_LOCKED,
        .cursor = cursor && !d->hidden, .x = cursor ? st->x : -1, .y = cursor ? st->y : -1,
    });
}

void up_adjust_pointer(struct up_devices *d, struct up_device_state *st, const struct up_view *v, struct up_cmd *cmd) {
    if (cmd->a > UP_PTR_BTN_UP) return;
    struct wlr_seat_pointer_state *ps = &d->input->seat->pointer_state;
    if (d->active && ps->focused_surface == d->active->surface &&
        wlr_surface_get_root_surface(ps->focused_surface) == v->base->surface && st->positioned) {
        double sx = ps->sx, sy = ps->sy, dx = 1 / v->dx, dy = 1 / v->dy;
        if (d->active->type == WLR_POINTER_CONSTRAINT_V1_CONFINED &&
            wlr_region_confine(&d->active->region, ps->sx, ps->sy, ps->sx+(cmd->x-st->x)*dx,
                               ps->sy+(cmd->y-st->y)*dy, &sx, &sy) && dx > 0 && dy > 0) {
            cmd->x = st->x + (sx - ps->sx)/dx;
            cmd->y = st->y + (sy - ps->sy)/dy;
        } else { cmd->x = st->x; cmd->y = st->y; }
    }
    position(st, v, cmd->x, cmd->y);
    if (st->enabled) paint(d, &st->cursor, v->target, st->x, st->y, v->scale, WL_DESK_CURSOR_CLIENT, true);
}

struct grab_point {
    struct wlr_surface *grab;
    struct up_point point;
};

static void localize(struct wlr_surface *s, int x, int y, void *data) {
    struct grab_point *p = data;
    if (s == p->grab) {
        p->point.surface = s;
        p->point.x -= x;
        p->point.y -= y;
    }
}

// Hit testing and implicit grabs follow the committed tree, even before
// the first successful Android submission of a child.
struct up_point up_locate(const struct up_view *v, struct wlr_surface *grab, double x, double y) {
    struct grab_point p = { .grab = grab, .point = { NULL, (x - v->ox) / v->dx, (y - v->oy) / v->dy } };
    if (grab) wlr_xdg_surface_for_each_surface(v->base, localize, &p);
    else p.point.surface = wlr_xdg_surface_surface_at(v->base, p.point.x, p.point.y, &p.point.x, &p.point.y);
    return p.point;
}

static void emit_pointer(const struct up_view *v, uint32_t ms, int kind, float x, float y, int arg) {
    v->pointer(v->window, &(struct up_cmd){ .ms = ms, .a = kind, .x = x, .y = y, .b = arg });
}

static void touch(struct wlr_seat *seat, const struct up_view *v, const struct up_device_event *ev, double x, double y) {
    struct wlr_seat_client *sc = wlr_seat_client_for_wl_client(seat, wl_resource_get_client(v->base->surface->resource));
    int id = ev->detail;
    if (!sc || wl_list_empty(&sc->touches)) {
        if (ev->logical && ev->kind != 3) {
            int kind = ev->kind == 4 ? UP_PTR_LEAVE : ev->kind == 1 ? UP_PTR_MOTION :
                       ev->kind == 2 ? UP_PTR_BTN_UP : UP_PTR_BTN_DOWN;
            emit_pointer(v, ev->ms, kind, x, y, 0x110);
        }
        return;
    }
    struct wlr_touch_point *old = wlr_seat_touch_get_point(seat, id);
    if (ev->kind == 0 && !old) {
        struct up_point p = up_locate(v, NULL, x, y);
        if (p.surface) wlr_seat_touch_notify_down(seat, p.surface, ev->ms, id, p.x, p.y);
    } else if (ev->kind == 1 && old && old->surface) {
        struct up_point p = up_locate(v, old->surface, x, y);
        if (p.surface) wlr_seat_touch_notify_motion(seat, ev->ms, id, p.x, p.y);
    } else if (ev->kind == 2 && old && old->client == sc) {
        wlr_seat_touch_notify_up(seat, ev->ms, id);
    } else if (ev->kind == 4) {
        wlr_seat_touch_notify_cancel(seat, sc);
    }
    if (ev->kind == 3 || ev->logical) wlr_seat_touch_notify_frame(seat);
}

static void tablet(struct up_devices *d, struct up_device_state *st, const struct up_view *v,
                   const struct up_device_event *ev) {
    int i = ev->detail == 1;
    struct wlr_tablet_v2_tablet_tool *tool = d->tool_v2[i];
    if (ev->kind >= 4) {
        for (int j = 0; j < 2; ++j) {
            if (d->tool_v2[j]->focused_surface) wlr_tablet_v2_tablet_tool_notify_proximity_out(d->tool_v2[j]);
            d->buttons[j] = 0;
        }
        paint(d, &st->cursor, v->target, 0, 0, v->scale, 0, false);
        return;
    }
    struct up_point p = up_locate(v, tool->is_down ? tool->focused_surface : NULL, ev->x, ev->y);
    if (!p.surface || !wlr_surface_accepts_tablet_v2(p.surface, d->tablet_v2)) return;
    if (d->tool_v2[!i]->focused_surface) wlr_tablet_v2_tablet_tool_notify_proximity_out(d->tool_v2[!i]);
    if (tool->focused_surface != p.surface) wlr_tablet_v2_tablet_tool_notify_proximity_in(tool, d->tablet_v2, p.surface);
    wlr_tablet_v2_tablet_tool_notify_motion(tool, p.x, p.y);
    wlr_tablet_v2_tablet_tool_notify_pressure(tool, ev->scale);
    wlr_tablet_v2_tablet_tool_notify_distance(tool, ev->rotation);
    wlr_tablet_v2_tablet_tool_notify_tilt(tool, ev->dx, ev->dy);
    if (ev->kind == 1 && !tool->is_down) wlr_tablet_v2_tablet_tool_notify_down(tool);
    if ((ev->kind == 3 || ev->kind == 0) && tool->is_down) wlr_tablet_v2_tablet_tool_notify_up(tool);
    for (int b = 0; b < 2; ++b) {
        if ((d->buttons[i] ^ ev->value) & (1 << b))
            wlr_tablet_v2_tablet_tool_notify_button(tool, 0x14b + b, !!(ev->value & (1 << b)));
    }
    d->buttons[i] = ev->value;
    if (st->enabled || d->style == WL_TABLET_CURSOR_RETICLE)
        paint(d, &st->cursor, v->target, ev->x, ev->y, v->scale, d->style ? -1 : 0, true);
}

static void gesture(struct up_devices *d, const struct up_device_event *e) {
    struct wlr_seat *seat = d->input->seat;
    struct wlr_pointer_gestures_v1 *g = d->gestures;
    switch (e->kind) {
    case 1:
        if (!e->detail) wlr_pointer_gestures_v1_send_swipe_begin(g, seat, e->ms, e->value);
        else if (e->detail == 1) wlr_pointer_gestures_v1_send_swipe_update(g, seat, e->ms, e->dx, e->dy);
        else wlr_pointer_gestures_v1_send_swipe_end(g, seat, e->ms, e->detail == 3);
        break;
    case 2:
        if (!e->detail) wlr_pointer_gestures_v1_send_pinch_begin(g, seat, e->ms, e->value);
        else if (e->detail == 1) wlr_pointer_gestures_v1_send_pinch_update(g, seat, e->ms, e->dx, e->dy, e->scale, e->rotation);
        else wlr_pointer_gestures_v1_send_pinch_end(g, seat, e->ms, e->detail == 3);
        break;
    case 3:
        if (!e->detail) wlr_pointer_gestures_v1_send_hold_begin(g, seat, e->ms, e->value);
        else if (e->detail != 1) wlr_pointer_gestures_v1_send_hold_end(g, seat, e->ms, e->detail == 3);
    }
}

/* An unmapped surface retires its own points only. Protocol cancel would
 * also invalidate other windows of the same client. */
void up_device_unmap(struct up_devices *d, struct wlr_surface *surface) {
    struct wlr_seat *seat = d->input->seat;
    struct wlr_touch_point *point, *tmp;
    bool frame = false;
    wl_list_for_each_safe(point, tmp, &seat->touch_state.touch_points, link) {
        if (point->surface == surface) {
            wlr_seat_touch_notify_up(seat, now_ms(), point->touch_id);
            frame = true;
        }
    }
    if (frame) wlr_seat_touch_notify_frame(seat);
    up_device_cancel(d, surface);
}

/* End only sequences owned by this surface, before losing the old target.
 * wl_touch.cancel ends all points for the affected seat client. */
void up_device_cancel(struct up_devices *d, struct wlr_surface *surface) {
    struct wlr_seat *seat = d->input->seat;
    struct wlr_touch_point *point;
    wl_list_for_each(point, &seat->touch_state.touch_points, link) {
        if (point->surface != surface) continue;
        wlr_seat_touch_notify_cancel(seat, point->client);
        break;
    }
    if (d->gesture_target == surface) {
        gesture(d, &(struct up_device_event){ .kind = d->gesture, .detail = 3, .ms = now_ms() });
        d->gesture_target = NULL;
    }
    for (int i = 0; i < 2; i++) {
        if (d->tool_v2[i]->focused_surface == surface) {
            wlr_tablet_v2_tablet_tool_notify_proximity_out(d->tool_v2[i]);
            d->buttons[i] = 0;
        }
    }
    if (d->active && d->active->surface == surface) constrain(d, NULL);
    if (seat->pointer_state.focused_surface == surface)
        up_pointer(d->input, NULL, UP_PTR_LEAVE, now_ms(), 0, 0, 0);
}

void up_device_apply(struct up_devices *d, struct up_device_state *st, const struct up_view *v, const struct up_cmd *cmd) {
    const struct up_device_event *e = &cmd->device;
    if (e->type == DEV_STYLE) { d->style = e->kind; return; }
    if (!v || !st) return;
    if (e->type == DEV_ENABLE) {
        st->enabled = e->kind;
        if (!st->enabled) { up_device_release(st); return; }
    }
    if (!v->target || v->w <= 0 || v->h <= 0 || !v->base->surface->mapped) return;
    struct wlr_seat *seat = d->input->seat;
    if (!st->positioned) position(st, v, v->w/2., v->h/2.);
    double dx = v->dx, dy = v->dy;
    // The WM reports coordinates in its configured column. An application
    // may commit different dimensions. Only up_locate inverts the client view.
    double x = e->x, y = e->y;
    if (e->logical) {
        if (v->logical_w <= 0 || v->logical_h <= 0) return;
        x *= (double)v->w / v->logical_w;
        y *= (double)v->h / v->logical_h;
    }
    switch (e->type) {
    case DEV_TOUCH: touch(seat, v, e, x, y); return;
    case DEV_TABLET: tablet(d, st, v, e); return;
    case DEV_STYLE: return;
    case DEV_RELATIVE:
        if (seat->pointer_state.focused_surface &&
            wlr_surface_get_root_surface(seat->pointer_state.focused_surface) == v->base->surface)
            wlr_relative_pointer_manager_v1_send_relative_motion(d->relative, seat, e->us,
                e->dx/dx, e->dy/dy, e->dx/dx, e->dy/dy);
        return;
    case DEV_UNLOCK:
        if (d->active && wlr_surface_get_root_surface(d->active->surface) == v->base->surface) {
            constrain(d, NULL);
            up_pointer(d->input, NULL, UP_PTR_LEAVE, e->ms, 0, 0, 0);
        }
        return;
    case DEV_GESTURE:
        if (!e->detail) emit_pointer(v, e->ms, UP_PTR_MOTION, e->at_cursor ? st->x : x, e->at_cursor ? st->y : y, 0);
        if (!e->detail) {
            d->gesture = e->kind;
            d->gesture_target = seat->pointer_state.focused_surface;
        }
        if (d->gesture_target && e->kind == d->gesture) gesture(d, e);
        if (e->detail >= 2) d->gesture_target = NULL;
        return;
    case DEV_WM_POINTER:
        if (e->kind == ORWM_PTR_SCROLL_H || e->kind == ORWM_PTR_SCROLL_V) {
            if (x >= 0 && y >= 0) emit_pointer(v, e->ms, UP_PTR_MOTION, x, y, 0);
            emit_pointer(v, e->ms, UP_PTR_AXIS, e->kind == ORWM_PTR_SCROLL_V ? e->detail : 0,
                         e->kind == ORWM_PTR_SCROLL_H ? e->detail : 0, 0);
        } else emit_pointer(v, e->ms, e->kind == ORWM_PTR_LEAVE ? UP_PTR_LEAVE : e->kind, x, y, e->detail);
        return;
    case DEV_ENABLE: emit_pointer(v, e->ms, UP_PTR_MOTION, st->x, st->y, 0); return;
    case DEV_DELTA:
        if (d->active) wlr_relative_pointer_manager_v1_send_relative_motion(d->relative, seat,
            (uint64_t)e->ms * 1000, e->dx, e->dy, e->dx, e->dy);
        emit_pointer(v, e->ms, UP_PTR_MOTION, fmin(fmax(st->x+e->dx*dx, 0), v->w-1),
                     fmin(fmax(st->y+e->dy*dy, 0), v->h-1), 0);
        return;
    case DEV_BUTTON: emit_pointer(v, e->ms, e->kind ? UP_PTR_BTN_DOWN : UP_PTR_BTN_UP, st->x, st->y, e->detail); return;
    case DEV_AXIS:
        emit_pointer(v, e->ms, UP_PTR_MOTION, st->x, st->y, 0);
        emit_pointer(v, e->ms, UP_PTR_AXIS, e->dx, e->dy, e->detail);
        return;
    case DEV_CTRL_WHEEL: {
        emit_pointer(v, e->ms, UP_PTR_MOTION, st->x, st->y, 0);
        struct wlr_keyboard_modifiers m = d->input->kbd.modifiers;
        m.depressed |= WL_VIRT_MOD_CTRL;
        wlr_seat_keyboard_notify_modifiers(seat, &m);
        emit_pointer(v, e->ms, UP_PTR_AXIS, 15 * clamp_f32(e->detail, -4, 4), 0, 0);
        wlr_seat_keyboard_notify_modifiers(seat, &d->input->kbd.modifiers);
        return;
    }
    }
}
