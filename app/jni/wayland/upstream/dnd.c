/*
 * Android two-phase host-to-guest Drag & Drop (wl_data_device v3) and
 * guest-initiated drag cancellation on wlroots 0.20.3.
 *
 * Two-phase contract:
 *   - Phase 1 (hover): nativeDndEnter/Motion/Leave run asynchronously on the
 *     service thread, publishing accepted state in `dnd_snap` under g_lock.
 *     Only COPY/NONE actions are ever negotiated.
 *   - Phase 2 (drop): nativeDndDrop delivers synchronously on the Android DnD
 *     worker, reusing hover offers on the fast path unless hover MIME/target
 *     mismatched, rejected, or received_during_hover (Qt6 quirk) forces a
 *     fresh offer.
 */
#define _GNU_SOURCE
#ifndef WLR_USE_UNSTABLE
#define WLR_USE_UNSTABLE
#endif

#include "wlbridge_priv.h"
#include "host.h"
#include "data.h"
#include "data_priv.h"

#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <wayland-server.h>
#include <wlr/types/wlr_compositor.h>
#include <wlr/types/wlr_data_device.h>
#include <wlr/types/wlr_seat.h>

enum {
    DND_MAX_MIMES     = 16,
    DND_MAX_DROPS     = 4,
    DND_MAX_MEM_BYTES = 4 * 1024 * 1024,
};

struct dnd_item {
    char mime[DATA_MAX_MIME_LEN];
    uint8_t *data;
    size_t len;
    char *file_path;
};

/* Cross-thread DnD hover snapshot protected strictly by g_lock. */
static struct {
    int hover_win_id;
    bool hover_accepted;
} dnd_snap;

enum dnd_cmd_kind {
    DND_CMD_ENTER,
    DND_CMD_MOTION,
    DND_CMD_LEAVE,
    DND_CMD_DROP,
};

/* Only final drop delivery runs synchronously on the Android DnD worker.
 * Hover and all MAIN operations remain asynchronous. */
struct drop_result {
    pthread_mutex_t lock;
    pthread_cond_t changed;
    enum { DROP_PENDING, DROP_SENT, DROP_CANCELLED } state;
};

struct dnd_cmd {
    struct data_cmd_hdr hdr;
    enum dnd_cmd_kind kind;
    int win_id;
    union {
        struct {
            float x, y;
            uint32_t time_ms;
            char mimes[DND_MAX_MIMES][DATA_MAX_MIME_LEN];
            int nmimes;
        } hover;
        struct {
            float x, y;
            struct dnd_item items[DND_MAX_MIMES];
            int nitems;
            struct drop_result *result;
        } drop;
    };
};

struct dnd_drop;

struct dnd_offer {
    struct wl_list link;
    struct wl_resource *res;
    struct wl_resource *dev;
    struct wl_listener dev_destroy;
    struct up_dnd *owner;
    struct dnd_drop *drop;
    uint32_t selected_action;
    bool in_hover;
};

struct dnd_drop {
    struct wl_list link;
    struct wl_list offers;
    struct dnd_item items[DND_MAX_MIMES];
    int nitems;
    uint32_t seq;
    bool finished;
};

struct dnd_hover {
    bool active;
    int win_id;
    struct wlr_surface *surface;
    struct wlr_seat_client *seat_client;
    struct wl_listener surface_destroy;
    struct wl_listener seat_client_destroy;
    struct wl_list offers;
    char mimes[DND_MAX_MIMES][DATA_MAX_MIME_LEN];
    int nmimes;
    bool accepted;
    bool rejected;
    bool received_during_hover;
    char accepted_mime[DATA_MAX_MIME_LEN];
    wl_fixed_t last_fx, last_fy;
};

struct up_dnd {
    bool active;
    struct wl_display *display;
    struct wlr_seat *seat;
    struct wl_listener seat_destroy;
    struct wl_listener req_start_drag;

    struct dnd_hover hover;
    struct wl_list drops; /* dnd_drop.link */
    int ndrops;
    uint32_t drop_seq;
};

static struct up_dnd dnd;

static void publish_hover_snap(int win_id, bool accepted) {
    pthread_mutex_lock(&g_lock);
    dnd_snap.hover_win_id = win_id;
    dnd_snap.hover_accepted = accepted;
    pthread_mutex_unlock(&g_lock);
}

/* Cancel guest-initiated drags immediately without leaking wlr_drag. */
static void on_request_start_drag(struct wl_listener *l, void *data) {
    struct up_dnd *d = wl_container_of(l, d, req_start_drag);
    struct wlr_seat_request_start_drag_event *ev = data;
    if (!ev || !ev->drag) return;
    if (ev->drag->source) {
        wlr_data_source_destroy(ev->drag->source);
    } else if (d->seat) {
        wlr_seat_start_drag(d->seat, ev->drag, ev->serial);
        wlr_seat_keyboard_end_grab(d->seat);
    }
}

/* --- Host -> guest Drag & Drop (wl_data_device v3) --- */

static void dnd_drop_free(struct up_dnd *d, struct dnd_drop *drop);

static void dnd_offer_detach(struct dnd_offer *offer) {
    if (offer->res) wl_resource_set_user_data(offer->res, NULL);
    wl_list_remove(&offer->dev_destroy.link);
    wl_list_remove(&offer->link);
    free(offer);
}

static void on_dnd_offer_dev_destroy(struct wl_listener *l, void *data) {
    (void)data;
    struct dnd_offer *offer = wl_container_of(l, offer, dev_destroy);
    if (offer->in_hover) {
        /* A new device on the same seat needs its own offer and enter. */
        struct up_dnd *d = offer->owner;
        dnd_offer_detach(offer);
        if (wl_list_empty(&d->hover.offers)) publish_hover_snap(d->hover.win_id, false);
        return;
    }
    offer->dev = NULL;
    wl_list_remove(&offer->dev_destroy.link);
    wl_list_init(&offer->dev_destroy.link);
}

static void dnd_offer_handle_accept(struct wl_client *client, struct wl_resource *res,
                                    uint32_t serial, const char *mime) {
    (void)client;
    (void)serial;
    struct dnd_offer *offer = wl_resource_get_user_data(res);
    if (!offer || !offer->in_hover || !offer->owner || !offer->owner->hover.active) return;
    struct dnd_hover *h = &offer->owner->hover;
    if (mime && mime[0]) {
        h->accepted = true;
        h->rejected = false;
        snprintf(h->accepted_mime, sizeof(h->accepted_mime), "%s", mime);
    } else {
        h->accepted = false;
        h->rejected = true;
        h->accepted_mime[0] = '\0';
    }
    publish_hover_snap(h->win_id, h->accepted);
}

static void dnd_offer_handle_receive(struct wl_client *client, struct wl_resource *res,
                                     const char *mime, int32_t fd) {
    (void)client;
    struct dnd_offer *offer = wl_resource_get_user_data(res);
    if (!offer || !offer->owner || !mime || !mime[0]) {
        close(fd);
        return;
    }
    if (!offer->drop) {
        /* Qt6 caches an empty hover-time receive() per offer; force a fresh offer on drop. */
        if (offer->in_hover && offer->owner->hover.active) {
            offer->owner->hover.received_during_hover = true;
        }
        close(fd);
        return;
    }
    const struct dnd_item *found = NULL;
    for (int i = 0; i < offer->drop->nitems; i++) {
        if (strcmp(offer->drop->items[i].mime, mime) == 0) {
            found = &offer->drop->items[i];
            break;
        }
    }
    if (!found) {
        close(fd);
    } else if (found->data) {
        up_data_write_mem(fd, found->data, found->len);
    } else if (found->file_path) {
        up_data_write_file(fd, found->file_path);
    } else {
        close(fd);
    }
}

static void dnd_offer_handle_destroy(struct wl_client *client, struct wl_resource *res) {
    (void)client;
    wl_resource_destroy(res);
}

static void dnd_offer_handle_finish(struct wl_client *client, struct wl_resource *res) {
    (void)client;
    struct dnd_offer *offer = wl_resource_get_user_data(res);
    if (offer && offer->drop) {
        offer->drop->finished = true;
    }
}

static void dnd_offer_handle_set_actions(struct wl_client *client, struct wl_resource *res,
                                         uint32_t dnd_actions, uint32_t preferred) {
    (void)client;
    const uint32_t all = WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY |
                         WL_DATA_DEVICE_MANAGER_DND_ACTION_MOVE |
                         WL_DATA_DEVICE_MANAGER_DND_ACTION_ASK;
    if (dnd_actions & ~all) {
        wl_resource_post_error(res, WL_DATA_OFFER_ERROR_INVALID_ACTION_MASK,
                               "invalid action mask %x", dnd_actions);
        return;
    }
    if (preferred && (!(preferred & dnd_actions) || __builtin_popcount(preferred) > 1)) {
        wl_resource_post_error(res, WL_DATA_OFFER_ERROR_INVALID_ACTION,
                               "invalid preferred action %x", preferred);
        return;
    }
    struct dnd_offer *offer = wl_resource_get_user_data(res);
    if (!offer) return;
    /* Only COPY or NONE is offered for Android drops, never MOVE. */
    uint32_t chosen = (dnd_actions & WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY)
                          ? WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY
                          : WL_DATA_DEVICE_MANAGER_DND_ACTION_NONE;
    offer->selected_action = chosen;
    if (wl_resource_get_version(res) >= WL_DATA_OFFER_ACTION_SINCE_VERSION) {
        wl_data_offer_send_action(res, chosen);
    }
}

static const struct wl_data_offer_interface k_dnd_offer_impl = {
    .accept = dnd_offer_handle_accept,
    .receive = dnd_offer_handle_receive,
    .destroy = dnd_offer_handle_destroy,
    .finish = dnd_offer_handle_finish,
    .set_actions = dnd_offer_handle_set_actions,
};

static void dnd_offer_resource_destroy(struct wl_resource *res) {
    struct dnd_offer *offer = wl_resource_get_user_data(res);
    if (!offer) return;
    struct up_dnd *d = offer->owner;
    struct dnd_drop *drop = offer->drop;
    bool was_hover = offer->in_hover;
    offer->res = NULL;
    dnd_offer_detach(offer);
    if (was_hover && d && d->hover.active && wl_list_empty(&d->hover.offers)) {
        d->hover.accepted = false;
        d->hover.accepted_mime[0] = '\0';
        publish_hover_snap(d->hover.win_id, false);
    }
    if (drop && wl_list_empty(&drop->offers)) {
        dnd_drop_free(d, drop);
    }
}

static void dnd_drop_free(struct up_dnd *d, struct dnd_drop *drop) {
    struct dnd_offer *offer, *tmp;
    wl_list_for_each_safe(offer, tmp, &drop->offers, link) {
        dnd_offer_detach(offer);
    }
    for (int i = 0; i < drop->nitems; i++) {
        free(drop->items[i].data);
        free(drop->items[i].file_path);
    }
    wl_list_remove(&drop->link);
    if (d) d->ndrops--;
    free(drop);
}

static struct dnd_drop *dnd_drop_alloc(struct up_dnd *d) {
    if (d->ndrops >= DND_MAX_DROPS) {
        struct dnd_drop *victim = NULL;
        for (int pass = 0; pass < 2 && !victim; pass++) {
            struct dnd_drop *cand;
            wl_list_for_each(cand, &d->drops, link) {
                if (pass == 0 && !cand->finished) continue;
                if (!victim || (int32_t)(cand->seq - victim->seq) < 0) victim = cand;
            }
        }
        if (victim) dnd_drop_free(d, victim);
    }
    struct dnd_drop *drop = calloc(1, sizeof(*drop));
    if (!drop) return NULL;
    wl_list_init(&drop->offers);
    drop->seq = ++d->drop_seq;
    wl_list_insert(&d->drops, &drop->link);
    d->ndrops++;
    return drop;
}

static void dnd_hover_cancel(struct up_dnd *d, bool send_leave) {
    struct dnd_hover *h = &d->hover;
    if (!h->active) return;
    h->active = false;
    wl_list_remove(&h->surface_destroy.link);
    wl_list_init(&h->surface_destroy.link);
    wl_list_remove(&h->seat_client_destroy.link);
    wl_list_init(&h->seat_client_destroy.link);

    struct dnd_offer *offer, *tmp;
    wl_list_for_each_safe(offer, tmp, &h->offers, link) {
        if (send_leave && offer->dev) {
            wl_data_device_send_leave(offer->dev);
        }
        dnd_offer_detach(offer);
    }
    h->win_id = 0;
    h->surface = NULL;
    h->seat_client = NULL;
    h->nmimes = 0;
    h->accepted = false;
    h->rejected = false;
    h->received_during_hover = false;
    h->accepted_mime[0] = '\0';
    publish_hover_snap(0, false);
}

static void on_hover_surface_destroy(struct wl_listener *l, void *data) {
    (void)data;
    struct up_dnd *d = wl_container_of(l, d, hover.surface_destroy);
    dnd_hover_cancel(d, true);
}

static void on_hover_seat_client_destroy(struct wl_listener *l, void *data) {
    (void)data;
    struct up_dnd *d = wl_container_of(l, d, hover.seat_client_destroy);
    dnd_hover_cancel(d, false);
}

static int dnd_send_offers_and_enter(struct up_dnd *d, struct wlr_seat_client *sc,
                                     struct wlr_surface *target, wl_fixed_t fx, wl_fixed_t fy,
                                     const char *const *mimes, int nmimes,
                                     struct wl_list *out_offers, struct dnd_drop *drop,
                                     bool is_hover) {
    int created = 0;
    uint32_t serial = wl_display_next_serial(d->display);
    struct wl_resource *dev;
    wl_resource_for_each(dev, &sc->data_devices) {
        uint32_t ver = (uint32_t)wl_resource_get_version(dev);
        struct dnd_offer *offer = calloc(1, sizeof(*offer));
        if (!offer) continue;
        struct wl_resource *ores = wl_resource_create(sc->client, &wl_data_offer_interface, (int)ver, 0);
        if (!ores) {
            free(offer);
            wl_client_post_no_memory(sc->client);
            continue;
        }
        wl_resource_set_implementation(ores, &k_dnd_offer_impl, offer, dnd_offer_resource_destroy);
        offer->res = ores;
        offer->dev = dev;
        offer->owner = d;
        offer->drop = drop;
        offer->in_hover = is_hover;
        offer->selected_action = (ver >= WL_DATA_OFFER_ACTION_SINCE_VERSION)
                                     ? WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY
                                     : WL_DATA_DEVICE_MANAGER_DND_ACTION_NONE;
        offer->dev_destroy.notify = on_dnd_offer_dev_destroy;
        wl_resource_add_destroy_listener(dev, &offer->dev_destroy);
        wl_list_insert(out_offers, &offer->link);

        wl_data_device_send_data_offer(dev, ores);
        for (int i = 0; i < nmimes; i++) {
            if (mimes[i] && mimes[i][0]) wl_data_offer_send_offer(ores, mimes[i]);
        }
        if (ver >= WL_DATA_OFFER_ACTION_SINCE_VERSION) {
            wl_data_offer_send_source_actions(ores, WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY);
            wl_data_offer_send_action(ores, WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY);
        }
        wl_data_device_send_enter(dev, serial, target->resource, fx, fy, ores);
        wl_data_device_send_motion(dev, now_ms(), fx, fy);
        created++;
    }
    return created;
}

static bool dnd_hover_start(struct up_dnd *d, int win_id, struct wlr_surface *target,
                            double sx, double sy, const char *const *mimes, int nmimes) {
    if (!d->seat || !target) return false;
    struct wlr_seat_client *sc = wlr_seat_client_for_wl_client(
        d->seat, wl_resource_get_client(target->resource));
    if (!sc || wl_list_empty(&sc->data_devices)) return false;

    wlr_seat_pointer_notify_clear_focus(d->seat);

    wl_fixed_t fx = wl_fixed_from_double(sx);
    wl_fixed_t fy = wl_fixed_from_double(sy);
    wl_list_init(&d->hover.offers);
    if (dnd_send_offers_and_enter(d, sc, target, fx, fy, mimes, nmimes,
                                  &d->hover.offers, NULL, true) <= 0) {
        return false;
    }

    struct dnd_hover *h = &d->hover;
    h->active = true;
    h->win_id = win_id;
    h->surface = target;
    h->seat_client = sc;
    h->surface_destroy.notify = on_hover_surface_destroy;
    wl_signal_add(&target->events.destroy, &h->surface_destroy);
    h->seat_client_destroy.notify = on_hover_seat_client_destroy;
    wl_signal_add(&sc->events.destroy, &h->seat_client_destroy);
    h->nmimes = nmimes > DND_MAX_MIMES ? DND_MAX_MIMES : nmimes;
    for (int i = 0; i < h->nmimes; i++) {
        snprintf(h->mimes[i], sizeof(h->mimes[i]), "%s", mimes[i] ? mimes[i] : "");
    }
    h->accepted = false;
    h->rejected = false;
    h->received_during_hover = false;
    h->accepted_mime[0] = '\0';
    h->last_fx = fx;
    h->last_fy = fy;
    publish_hover_snap(win_id, false);
    return true;
}

static void apply_dnd_enter(struct up_dnd *d, const struct dnd_cmd *cmd) {
    dnd_hover_cancel(d, true);
    double sx = 0.0, sy = 0.0;
    struct wlr_surface *target = up_hit(cmd->win_id, cmd->hover.x, cmd->hover.y, &sx, &sy);
    if (!target) return;
    const char *ptrs[DND_MAX_MIMES];
    for (int i = 0; i < cmd->hover.nmimes; i++) ptrs[i] = cmd->hover.mimes[i];
    (void)dnd_hover_start(d, cmd->win_id, target, sx, sy, ptrs, cmd->hover.nmimes);
}

static void apply_dnd_motion(struct up_dnd *d, const struct dnd_cmd *cmd) {
    struct dnd_hover *h = &d->hover;
    if (!h->active || h->win_id != cmd->win_id) return;

    double sx = 0.0, sy = 0.0;
    struct wlr_surface *target = up_hit(cmd->win_id, cmd->hover.x, cmd->hover.y, &sx, &sy);
    if (!target) {
        dnd_hover_cancel(d, true);
        return;
    }

    if (target != h->surface) {
        char saved[DND_MAX_MIMES][DATA_MAX_MIME_LEN];
        const char *ptrs[DND_MAX_MIMES];
        int nm = h->nmimes;
        for (int i = 0; i < nm; i++) {
            memcpy(saved[i], h->mimes[i], sizeof(saved[i]));
            ptrs[i] = saved[i];
        }
        dnd_hover_cancel(d, true);
        (void)dnd_hover_start(d, cmd->win_id, target, sx, sy, ptrs, nm);
        return;
    }

    wl_fixed_t fx = wl_fixed_from_double(sx);
    wl_fixed_t fy = wl_fixed_from_double(sy);
    struct dnd_offer *offer;
    wl_list_for_each(offer, &h->offers, link) {
        if (offer->dev) wl_data_device_send_motion(offer->dev, cmd->hover.time_ms, fx, fy);
    }
    h->last_fx = fx;
    h->last_fy = fy;
}

void up_data_cancel_hover(int id) {
    if (dnd.hover.active && (id <= 0 || dnd.hover.win_id == id)) dnd_hover_cancel(&dnd, true);
}

static bool apply_dnd_drop(struct up_dnd *d, struct dnd_cmd *cmd) {
    if (!d->seat || cmd->drop.nitems <= 0) {
        if (d->hover.active && d->hover.win_id == cmd->win_id) dnd_hover_cancel(d, true);
        return false;
    }
    double sx = 0.0, sy = 0.0;
    struct wlr_surface *target = up_hit(cmd->win_id, cmd->drop.x, cmd->drop.y, &sx, &sy);
    struct wlr_seat_client *sc = target
        ? wlr_seat_client_for_wl_client(d->seat, wl_resource_get_client(target->resource))
        : NULL;
    if (!target || !sc || wl_list_empty(&sc->data_devices)) {
        if (d->hover.active && d->hover.win_id == cmd->win_id) dnd_hover_cancel(d, true);
        return false;
    }

    wl_fixed_t fx = wl_fixed_from_double(sx);
    wl_fixed_t fy = wl_fixed_from_double(sy);
    struct dnd_hover *h = &d->hover;
    bool use_fast = false;
    if (h->active && !h->received_during_hover &&
        h->win_id == cmd->win_id && h->surface == target && h->seat_client == sc &&
        !wl_list_empty(&h->offers)) {
        if (h->accepted && h->accepted_mime[0]) {
            for (int i = 0; i < cmd->drop.nitems; i++) {
                if (strcmp(cmd->drop.items[i].mime, h->accepted_mime) == 0) {
                    use_fast = true;
                    break;
                }
            }
        } else if (!h->rejected && h->nmimes == cmd->drop.nitems) {
            bool all_match = true;
            for (int i = 0; i < cmd->drop.nitems; i++) {
                bool found = false;
                for (int j = 0; j < h->nmimes; j++) {
                    if (strcmp(cmd->drop.items[i].mime, h->mimes[j]) == 0) { found = true; break; }
                }
                if (!found) { all_match = false; break; }
            }
            use_fast = all_match;
        }
    }

    struct dnd_drop *drop = dnd_drop_alloc(d);
    if (!drop) {
        if (h->active && h->win_id == cmd->win_id) dnd_hover_cancel(d, true);
        return false;
    }

    if (use_fast) {
        struct dnd_offer *offer, *tmp;
        wl_list_for_each_safe(offer, tmp, &h->offers, link) {
            wl_list_remove(&offer->link);
            offer->in_hover = false;
            offer->drop = drop;
            wl_list_insert(&drop->offers, &offer->link);
            if (offer->dev && (fx != h->last_fx || fy != h->last_fy)) {
                wl_data_device_send_motion(offer->dev, now_ms(), fx, fy);
            }
            if (offer->res &&
                wl_resource_get_version(offer->res) >= WL_DATA_OFFER_ACTION_SINCE_VERSION &&
                offer->selected_action != WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY) {
                offer->selected_action = WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY;
                wl_data_offer_send_action(offer->res, WL_DATA_DEVICE_MANAGER_DND_ACTION_COPY);
            }
        }
        /* Clear hover listeners/state without sending leave before drop. */
        dnd_hover_cancel(d, false);
    } else {
        dnd_hover_cancel(d, true);
        wlr_seat_pointer_notify_clear_focus(d->seat);
        const char *ptrs[DND_MAX_MIMES];
        for (int i = 0; i < cmd->drop.nitems; i++) ptrs[i] = cmd->drop.items[i].mime;
        if (dnd_send_offers_and_enter(d, sc, target, fx, fy, ptrs, cmd->drop.nitems,
                                      &drop->offers, drop, false) <= 0) {
            dnd_drop_free(d, drop);
            return false;
        }
    }

    /* Transfer payload ownership from cmd into drop. */
    drop->nitems = cmd->drop.nitems;
    memcpy(drop->items, cmd->drop.items, (size_t)drop->nitems * sizeof(drop->items[0]));
    cmd->drop.nitems = 0;

    bool sent = false;
    struct dnd_offer *offer;
    wl_list_for_each(offer, &drop->offers, link) {
        if (offer->dev) {
            wl_data_device_send_drop(offer->dev);
            sent = true;
            wl_data_device_send_leave(offer->dev);
        }
    }
    if (!sent) dnd_drop_free(d, drop);
    return sent;
}

/* --- Lifecycle & command dispatch --- */

static void detach_seat_listeners(struct up_dnd *d) {
    if (!d->seat) return;
    wl_list_remove(&d->seat_destroy.link);
    wl_list_remove(&d->req_start_drag.link);
    d->seat = NULL;
}

static void on_seat_destroy(struct wl_listener *l, void *data) {
    (void)data;
    struct up_dnd *d = wl_container_of(l, d, seat_destroy);
    dnd_hover_cancel(d, false);
    detach_seat_listeners(d);
}

static void complete_drop(struct dnd_cmd *cmd, bool sent) {
    struct drop_result *result = cmd->drop.result;
    if (!result) return;
    cmd->drop.result = NULL;
    pthread_mutex_lock(&result->lock);
    result->state = sent ? DROP_SENT : DROP_CANCELLED;
    pthread_cond_signal(&result->changed);
    pthread_mutex_unlock(&result->lock);
}

bool up_dnd_init(struct wl_display *display, struct wlr_seat *seat) {
    if (!display || !seat) return false;
    if (dnd.active) up_dnd_finish();

    memset(&dnd, 0, sizeof(dnd));
    dnd.active = true;
    dnd.display = display;
    dnd.seat = seat;
    wl_list_init(&dnd.hover.offers);
    wl_list_init(&dnd.hover.surface_destroy.link);
    wl_list_init(&dnd.hover.seat_client_destroy.link);
    wl_list_init(&dnd.drops);

    dnd.seat_destroy.notify = on_seat_destroy;
    wl_signal_add(&seat->events.destroy, &dnd.seat_destroy);
    dnd.req_start_drag.notify = on_request_start_drag;
    wl_signal_add(&seat->events.request_start_drag, &dnd.req_start_drag);

    publish_hover_snap(0, false);
    return true;
}

void up_dnd_apply(void *payload) {
    struct dnd_cmd *cmd = payload;
    if (!cmd || !dnd.active) return;

    switch (cmd->kind) {
    case DND_CMD_ENTER:
        apply_dnd_enter(&dnd, cmd);
        break;
    case DND_CMD_MOTION:
        apply_dnd_motion(&dnd, cmd);
        break;
    case DND_CMD_LEAVE:
        up_data_cancel_hover(cmd->win_id);
        break;
    case DND_CMD_DROP:
        complete_drop(cmd, apply_dnd_drop(&dnd, cmd));
        break;
    }
}

void up_dnd_dispose(void *payload) {
    struct dnd_cmd *cmd = payload;
    if (!cmd) return;
    if (cmd->kind == DND_CMD_DROP) {
        for (int i = 0; i < cmd->drop.nitems; i++) {
            free(cmd->drop.items[i].data);
            free(cmd->drop.items[i].file_path);
        }
        complete_drop(cmd, false);
    }
    free(cmd);
}

void up_dnd_finish(void) {
    if (dnd.active) {
        dnd.active = false;
        dnd_hover_cancel(&dnd, false);
        struct dnd_drop *drop, *drop_tmp;
        wl_list_for_each_safe(drop, drop_tmp, &dnd.drops, link) {
            dnd_drop_free(&dnd, drop);
        }
        detach_seat_listeners(&dnd);
        memset(&dnd, 0, sizeof(dnd));
    }

    pthread_mutex_lock(&g_lock);
    memset(&dnd_snap, 0, sizeof(dnd_snap));
    pthread_mutex_unlock(&g_lock);
}

static bool running(void) {
    pthread_mutex_lock(&g_lock);
    bool active = g_running != 0;
    pthread_mutex_unlock(&g_lock);
    return active;
}

bool up_data_hovering(void) {
    return dnd.hover.active;
}

/* --- DnD JNI exports --- */

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDndEnter(JNIEnv *env, jclass cls, jint winId,
                                                      jfloat x, jfloat y, jobjectArray jMimes) {
    (void)cls;
    if (winId <= 0 || !running() || up_query(winId, UP_PID) <= 0) {
        return JNI_FALSE;
    }
    struct dnd_cmd *cmd = calloc(1, sizeof(*cmd));
    if (!cmd) return JNI_FALSE;
    cmd->hdr.domain = DATA_DOM_DND;
    cmd->kind = DND_CMD_ENTER;
    cmd->win_id = winId;
    cmd->hover.x = x;
    cmd->hover.y = y;

    int nmimes = 0;
    if (jMimes) {
        jsize n = (*env)->GetArrayLength(env, jMimes);
        for (jsize i = 0; i < n && nmimes < DND_MAX_MIMES; i++) {
            jstring js = (jstring)(*env)->GetObjectArrayElement(env, jMimes, i);
            if (!js) continue;
            const char *s = (*env)->GetStringUTFChars(env, js, NULL);
            if (s && s[0]) {
                bool dup = false;
                for (int k = 0; k < nmimes; k++) {
                    if (strcmp(cmd->hover.mimes[k], s) == 0) { dup = true; break; }
                }
                if (!dup) {
                    snprintf(cmd->hover.mimes[nmimes++], DATA_MAX_MIME_LEN, "%s", s);
                }
            }
            if (s) (*env)->ReleaseStringUTFChars(env, js, s);
            (*env)->DeleteLocalRef(env, js);
        }
    }
    cmd->hover.nmimes = nmimes;

    (void)up_dismiss(winId);
    return up_data_post(winId, cmd);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDndMotion(JNIEnv *env, jclass cls, jint winId,
                                                       jint timeMs, jfloat x, jfloat y) {
    (void)env;
    (void)cls;
    if (winId <= 0 || !running() || up_query(winId, UP_PID) <= 0) {
        return JNI_FALSE;
    }
    struct dnd_cmd *cmd = calloc(1, sizeof(*cmd));
    if (cmd) {
        cmd->hdr.domain = DATA_DOM_DND;
        cmd->kind = DND_CMD_MOTION;
        cmd->win_id = winId;
        cmd->hover.time_ms = (uint32_t)timeMs;
        cmd->hover.x = x;
        cmd->hover.y = y;
        (void)up_data_post(winId, cmd);
    }
    pthread_mutex_lock(&g_lock);
    jboolean accepted = (dnd_snap.hover_win_id == winId && dnd_snap.hover_accepted) ? JNI_TRUE : JNI_FALSE;
    pthread_mutex_unlock(&g_lock);
    return accepted;
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDndLeave(JNIEnv *env, jclass cls, jint winId) {
    (void)env;
    (void)cls;
    if (!running()) return;
    struct dnd_cmd *cmd = calloc(1, sizeof(*cmd));
    if (!cmd) return;
    cmd->hdr.domain = DATA_DOM_DND;
    cmd->kind = DND_CMD_LEAVE;
    cmd->win_id = winId;
    (void)up_data_post(0, cmd);
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_nativeDndDrop(JNIEnv *env, jclass cls, jint winId,
                                                     jfloat x, jfloat y,
                                                     jobjectArray jMimes,
                                                     jobjectArray jPayloads,
                                                     jobjectArray jFilePaths) {
    (void)cls;
    struct dnd_cmd *cmd = calloc(1, sizeof(*cmd));
    if (!cmd) return JNI_FALSE;
    cmd->hdr.domain = DATA_DOM_DND;
    cmd->kind = DND_CMD_DROP;
    cmd->win_id = winId;
    cmd->drop.x = x;
    cmd->drop.y = y;

    int nitems = 0;
    if (jMimes) {
        jsize nm = (*env)->GetArrayLength(env, jMimes);
        jsize np = jPayloads ? (*env)->GetArrayLength(env, jPayloads) : 0;
        jsize nf = jFilePaths ? (*env)->GetArrayLength(env, jFilePaths) : 0;
        for (jsize i = 0; i < nm && nitems < DND_MAX_MIMES; i++) {
            jstring jm = (jstring)(*env)->GetObjectArrayElement(env, jMimes, i);
            if (!jm) continue;
            const char *ms = (*env)->GetStringUTFChars(env, jm, NULL);
            char mtmp[DATA_MAX_MIME_LEN];
            mtmp[0] = '\0';
            if (ms && ms[0]) snprintf(mtmp, sizeof(mtmp), "%s", ms);
            if (ms) (*env)->ReleaseStringUTFChars(env, jm, ms);
            (*env)->DeleteLocalRef(env, jm);
            if (!mtmp[0]) continue;

            bool dup = false;
            for (int k = 0; k < nitems; k++) {
                if (strcmp(cmd->drop.items[k].mime, mtmp) == 0) { dup = true; break; }
            }
            if (dup) continue;

            uint8_t *data = NULL;
            size_t len = 0;
            bool empty_ok = false;
            if (jPayloads && i < np) {
                jbyteArray jp = (jbyteArray)(*env)->GetObjectArrayElement(env, jPayloads, i);
                if (jp) {
                    jsize plen = (*env)->GetArrayLength(env, jp);
                    if (plen == 0) {
                        empty_ok = true;
                    } else if (plen > 0) {
                        size_t clen = (size_t)plen > DND_MAX_MEM_BYTES
                                          ? DND_MAX_MEM_BYTES
                                          : (size_t)plen;
                        data = malloc(clen);
                        if (data) {
                            (*env)->GetByteArrayRegion(env, jp, 0, (jsize)clen, (jbyte *)data);
                            len = clen;
                        }
                    }
                    (*env)->DeleteLocalRef(env, jp);
                }
            }

            char *fpath = NULL;
            if (!data && jFilePaths && i < nf) {
                jstring jf = (jstring)(*env)->GetObjectArrayElement(env, jFilePaths, i);
                if (jf) {
                    const char *fs = (*env)->GetStringUTFChars(env, jf, NULL);
                    if (fs && fs[0]) fpath = strdup(fs);
                    if (fs) (*env)->ReleaseStringUTFChars(env, jf, fs);
                    (*env)->DeleteLocalRef(env, jf);
                }
            }

            if (!data && !fpath && !empty_ok) continue;
            snprintf(cmd->drop.items[nitems].mime, DATA_MAX_MIME_LEN, "%s", mtmp);
            cmd->drop.items[nitems].data = data;
            cmd->drop.items[nitems].len = len;
            cmd->drop.items[nitems].file_path = fpath;
            nitems++;
        }
    }
    cmd->drop.nitems = nitems;

    if (nitems == 0 || winId <= 0 || !running() || up_query(winId, UP_PID) <= 0) {
        up_dnd_dispose(cmd);
        if (winId > 0 && running()) {
            struct dnd_cmd *lv = calloc(1, sizeof(*lv));
            if (lv) {
                lv->hdr.domain = DATA_DOM_DND;
                lv->kind = DND_CMD_LEAVE;
                lv->win_id = winId;
                (void)up_data_post(0, lv);
            }
        }
        return JNI_FALSE;
    }

    (void)up_dismiss(winId);
    struct drop_result result = { PTHREAD_MUTEX_INITIALIZER, PTHREAD_COND_INITIALIZER, DROP_PENDING };
    cmd->drop.result = &result;
    /* Disposal also signals on a rejected post, stale window or shutdown. */
    up_data_post(winId, cmd);
    pthread_mutex_lock(&result.lock);
    while (result.state == DROP_PENDING) pthread_cond_wait(&result.changed, &result.lock);
    pthread_mutex_unlock(&result.lock);
    pthread_cond_destroy(&result.changed);
    pthread_mutex_destroy(&result.lock);
    return result.state == DROP_SENT;
}
