#include "wlbridge_priv.h"
#include "host.h"
#include "data.h"
#include <math.h>

/* g_lock protects just the FIFO and these MAIN-visible snapshots. 'target'
 * borrows the latest ref owned by the command queue or the display thread. */
static struct slot {
    int id, pid;
    ANativeWindow *target;
    bool text, popup, tracks_stage;
    uint32_t requested;
    struct ime_snapshot ime;
    struct up_tile *tiles;
    struct up_capabilities caps;
    struct up_stage stage;
    int64_t owner;
    int client_w, client_h;
    double pan;
    uint64_t hud;
} slots[MAX_WINS];
static struct up_cmd *head, *tail;
static int error;

static struct slot *lookup(int id) {
    for (size_t i = 0; i < MAX_WINS; ++i) if (slots[i].id == id) return &slots[i];
    return NULL;
}

int up_open(int pid, const char *title, const char *app, uint32_t requested) {
    pthread_mutex_lock(&g_lock);
    struct slot *s = lookup(0);
    int id = 0;
    if (s && g_running) {
        id = g_next_win_id++;
        *s = (struct slot){ .id = id, .pid = pid, .requested = requested };
        queue_cb_open(id, title, app, pid);
    }
    pthread_mutex_unlock(&g_lock);
    return id;
}

// Persistent requests belong to the window snapshot. Never replay transient
// interactions or a previous mapping's requests when a WM opens the window.
void up_requests(int id, uint32_t requested, int event) {
    if (!id) return;
    pthread_mutex_lock(&g_lock);
    struct slot *s = lookup(id);
    if (s) {
        s->requested = requested;
        if (event) queue_cb_ints(CB_TOPLEVEL_REQ, id, event, 0, 0, 0, 0);
    }
    pthread_mutex_unlock(&g_lock);
}

void up_notify(int id, enum cb_kind kind, const char *str, int a, int b) {
    pthread_mutex_lock(&g_lock);
    struct slot *s = lookup(id);
    if (s && id) {
        if (kind == CB_CLOSE) *s = (struct slot){0};
        if (str) queue_cb(kind, id, str, NULL);
        else queue_cb_ints(kind, id, a, b, 0, 0, 0);
    }
    pthread_mutex_unlock(&g_lock);
}

// The serial covers all committed text state. The view can move or scale
// the cursor independently, without a new text-input commit.
static bool ime_changed(const struct ime_snapshot *old, const struct ime_snapshot *ime) {
    if (ime->session != old->session) return true;
    return ime->session && (ime->serial != old->serial ||
        ime->x != old->x || ime->y != old->y || ime->width != old->width || ime->height != old->height ||
        ime->logical_width != old->logical_width || ime->logical_height != old->logical_height);
}

// The editor arrives in unshifted window pixels. Project it through the very
// same stage that the worker uses to place tiles. A tap can guide the view but
// must never be advertised to Android as a real insertion marker.
double up_project_editor(struct up_stage st, struct up_viewport view, struct ime_snapshot *ime) {
    if (view.w <= 0 || view.h <= 0) return 0;
    if (st.w <= 0 || st.h <= 0) {
        ime->x = ime->y = ime->width = ime->height = 0;
        return 0;
    }
    double sx = (double)st.w / view.w, sy = (double)st.h / view.h;
    bool caret = ime->width > 0 || ime->height > 0;
    double y = caret ? ime->y : view.tap_y;
    double edge = (double)st.canvas_h - view.bottom;
    double lift = 0;
    if (view.bottom > 0 && edge > fmax(0, st.y) && y >= 0 && y < view.h &&
            (!caret || (ime->x >= 0 && ime->x < view.w && ime->height >= 0))) {
        double top = st.y + y * sy;
        double bottom = top + (caret ? fmax(0, ime->height) * sy : 0);
        // Never expose space below the window or lift the insertion point
        // behind the top of its column, even with a very tall keyboard.
        double limit = fmin((double)st.y + st.h - edge, top - fmax(0, st.y));
        lift = fmax(0, fmin(limit, bottom + view.margin - edge));
    }
    if (caret) {
        ime->x = lround(st.x + ime->x * sx);
        ime->y = lround(st.y + ime->y * sy - lift);
        if (ime->width > 0) ime->width = lround(fmax(1, ime->width * sx));
        if (ime->height > 0) ime->height = lround(fmax(1, ime->height * sy));
    }
    return lift / sy;
}

double up_state(int id, bool text, bool popup, bool reactive, struct up_viewport view,
                struct ime_snapshot ime, const char *surrounding) {
    double pan = 0;
    bool moved = false;
    pthread_mutex_lock(&g_lock);
    struct slot *s = lookup(id);
    if (s && id) {
        s->text = text;
        pan = up_project_editor(s->stage, view, &ime);
        moved = s->pan != pan;
        s->pan = pan;
        s->owner = view.owner;
        s->client_w = view.client_w;
        s->client_h = view.client_h;
        if (ime_changed(&s->ime, &ime)) {
            queue_cb_ime(id, &ime, surrounding);
            s->ime = ime;
        }
        s->popup = popup;
        s->tracks_stage = reactive || (view.w > 0 && (ime.session || view.bottom > 0));
    }
    pthread_mutex_unlock(&g_lock);
    if (moved) {
        wlgpu_stream_sink_mark_dirty();
        up_request_desktop_frame();
    }
    return pan;
}

int up_query(int id, enum up_field field) {
    pthread_mutex_lock(&g_lock);
    struct slot *s = lookup(id);
    int result = 0;
    if (s) switch (field) {
    case UP_PID: result = s->pid; break;
    case UP_TEXT: result = s->text; break;
    case UP_ACTIVE: result = s->ime.session != 0; break;
    case UP_REQUESTED: result = s->requested; break;
    }
    pthread_mutex_unlock(&g_lock);
    return result;
}

static void dispose(struct up_cmd *cmd) {
    if (cmd->type == UP_TARGET && cmd->target) ANativeWindow_release(cmd->target);
    if (cmd->type == UP_DATA) up_data_dispose(cmd->payload);
    if (cmd->type == UP_LAYOUT && cmd->layout) {
        ANativeWindow_release(cmd->layout->target);
        free(cmd->layout);
    }
    if (cmd->type == UP_DESKTOP_CURSOR && cmd->cursor.target) ANativeWindow_release(cmd->cursor.target);
    if (cmd->type == UP_IME) {
        free(cmd->commit);
        free(cmd->preedit);
    }
}

static bool enqueue(struct up_cmd value, ANativeWindow *expected) {
    struct up_cmd *cmd = malloc(sizeof(*cmd));
    bool queued = false;
    pthread_mutex_lock(&g_lock);
    struct slot *s = value.id ? lookup(value.id) : NULL;
    bool global = value.id == 0 && (value.type == UP_OUTPUT || value.type == UP_DATA ||
            value.type == UP_LAYOUT || value.type == UP_DESKTOP_FRAME ||
            value.type == UP_DESKTOP_CURSOR || value.type == UP_DESKTOP_IME || value.type == UP_DEVICE);
    if (!cmd) error = ENOMEM;
    if (cmd && g_running && (global || (s && (!expected || s->target == expected) &&
            (value.type != UP_DISMISS || s->popup)))) {
        *cmd = value;
        if (value.type == UP_TARGET) s->target = value.target;
        if (tail) tail->next = cmd;
        else head = cmd;
        tail = cmd;
        queued = true;
    }
    pthread_mutex_unlock(&g_lock);
    if (queued || !cmd) wake_server();
    if (!queued) {
        dispose(&value);
        free(cmd);
    }
    if (expected) ANativeWindow_release(expected);
    return queued;
}

bool up_post(struct up_cmd cmd) { return enqueue(cmd, NULL); }

bool up_dismiss(int id) {
    return enqueue((struct up_cmd){ .id = id, .type = UP_DISMISS }, NULL);
}

bool up_target(int id, ANativeWindow *target, ANativeWindow *expected,
               int w, int h, int vw, int vh, int scale, int flags) {
    int s = scale > 120 ? scale : 120;
    return enqueue((struct up_cmd){ .id = id, .type = UP_TARGET, .target = target,
        .width = w, .height = h, .scale = s, .flags = flags,
        .logical_w = phys_to_log(vw > 0 ? vw : w, s),
        .logical_h = phys_to_log(vh > 0 ? vh : h, s) }, expected);
}

static char *copy_bytes(JNIEnv *env, jbyteArray bytes) {
    if (!bytes) return NULL;
    jsize len = (*env)->GetArrayLength(env, bytes);
    char *buf = malloc((size_t)len + 1);
    if (buf) {
        (*env)->GetByteArrayRegion(env, bytes, 0, len, (jbyte *)buf);
        buf[len] = 0;
    }
    return buf;
}

void up_text(JNIEnv *env, int id, int session, int before, int after, jbyteArray text, jbyteArray preedit, int cursor) {
    struct up_cmd cmd = { .id = id, .type = UP_IME, .a = before, .b = after, .c = cursor, .d = session };
    cmd.commit = copy_bytes(env, text);
    cmd.preedit = copy_bytes(env, preedit);
    if ((text && !cmd.commit) || (preedit && !cmd.preedit)) dispose(&cmd);
    else up_post(cmd);
}

static void consume(struct up_cmd *cmd, bool run) {
    while (cmd) {
        struct up_cmd *next = cmd->next;
        if (run) up_apply(cmd);
        dispose(cmd);
        free(cmd);
        cmd = next;
    }
}

int up_loop(JNIEnv *env) {
    int rc = 0;
    for (;;) {
        pthread_mutex_lock(&g_lock);
        if (!rc) rc = error ? error : cb_fatal_locked();
        if (rc || !g_running) {
            g_running = 0;
            pthread_mutex_unlock(&g_lock);
            return rc;
        }
        struct up_cmd *commands = head;
        head = tail = NULL;
        pthread_mutex_unlock(&g_lock);
        consume(commands, true);
        up_render();
        drain_cbs(env);
        rc = up_dispatch();
    }
}

void up_finish(void) {
    up_destroy();
    pthread_mutex_lock(&g_lock);
    struct up_cmd *commands = head;
    head = tail = NULL;
    error = 0;
    memset(slots, 0, sizeof(slots));
    pthread_mutex_unlock(&g_lock);
    consume(commands, false);
}

void up_event(int id, enum cb_kind kind, int a, int b, int c, int d) {
    if (!id) return;
    pthread_mutex_lock(&g_lock);
    queue_cb_ints(kind, id, a, b, c, d, 0);
    pthread_mutex_unlock(&g_lock);
}

void up_request_desktop_frame(void) {
    pthread_mutex_lock(&g_lock);
    queue_cb_desktop_vsync_locked();
    pthread_mutex_unlock(&g_lock);
}

void up_hud(int id, bool child, unsigned mode) {
    if (!__atomic_load_n(&g_hud_enabled, __ATOMIC_RELAXED)) return;
    pthread_mutex_lock(&g_lock);
    struct slot *s = lookup(id);
    if (s) {
        unsigned shift = child ? 24 : 0, flags = child ? 50 : 48;
        uint64_t mask = (0xffffffULL << shift) | (3ULL << flags);
        uint64_t count = ((s->hud >> shift) + 1) & 0xffffff;
        s->hud = (s->hud & ~mask) | (count << shift) | ((uint64_t)mode << flags);
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_today_honkai_oronix_WaylandServer_nativeSetHudEnabled(JNIEnv *env, jclass cls, jboolean enabled) {
    (void)env; (void)cls;
    int on = enabled ? 1 : 0;
    int prev = __atomic_exchange_n(&g_hud_enabled, on, __ATOMIC_ACQ_REL);
    if (prev == 0 && on == 1) {
        pthread_mutex_lock(&g_lock);
        for (size_t i = 0; i < MAX_WINS; ++i) slots[i].hud &= (1ULL << 48) - 1;
        pthread_mutex_unlock(&g_lock);
    }
}

JNIEXPORT jlong JNICALL
Java_today_honkai_oronix_WaylandServer_nativeWindowHudStats(JNIEnv *env, jclass cls, jint winId) {
    (void)env; (void)cls;
    if (pthread_mutex_trylock(&g_lock) != 0) return (jlong)-1;
    struct slot *s = lookup(winId);
    uint64_t packed = s ? s->hud : 0;
    pthread_mutex_unlock(&g_lock);
    if (!s) return 0;
    unsigned sub_mode = (packed >> 50) & 3;
    int gpu_avail = wlgpu_available() != 0;
    int ubwc = wlgpu_has_ubwc() != 0;
    int sync = wlgpu_has_sync_fd();
    int drv_mode = wlgpu_driver_mode() & 7;
    packed |= (gpu_avail ? (1ULL << 52) : 0ULL)
                    | (ubwc ? (1ULL << 53) : 0ULL)
                    | ((sync & WLGPU_SYNC_FD_CAP) ? (1ULL << 54) : 0ULL)
                    | ((sync & WLGPU_SYNC_EXPORT_OK) ? (1ULL << 55) : 0ULL)
                    | ((sync & WLGPU_SYNC_POLL_FALLBK) ? (1ULL << 56) : 0ULL)
                    | (1ULL << 57) /* WL_HUD_FLAG_HAS_SC: guaranteed on API 29+ */
                    | (sub_mode != 0U ? (1ULL << 58) : 0ULL)
                    | ((uint64_t)drv_mode << 59)
                    | (1ULL << 62);
    return (jlong)packed;
}

/* The loop unpublishes a layer before releasing its GPU window. A scene
 * acquires its own atomic reference while the published pointer is pinned. */
void up_publish(struct up_tile *tile, struct up_tile value) {
    if (!tile->id && !value.id) return;
    pthread_mutex_lock(&g_lock);
    struct slot *s = tile->id ? lookup(tile->id) : NULL;
    if (s) {
        struct up_tile **pp = &s->tiles;
        while (*pp && *pp != tile) pp = &(*pp)->next;
        if (*pp) *pp = tile->next;
    }
    *tile = value;
    s = value.id ? lookup(value.id) : NULL;
    if (s) {
        struct up_tile **pp = &s->tiles;
        while (*pp && (*pp)->z < tile->z) pp = &(*pp)->next;
        tile->next = *pp;
        *pp = tile;
    }
    pthread_mutex_unlock(&g_lock);
    wlgpu_stream_sink_mark_dirty();
    up_request_desktop_frame();
}

static inline int f32_is_finite(float x) {
    uint32_t u = 0;
    memcpy(&u, &x, sizeof(u));
    return (u & 0x7F800000U) != 0x7F800000U;
}

static inline float f32_clean(float x, float def) {
    return f32_is_finite(x) ? x : def;
}

static inline int32_t f32_to_i32_round(float x) {
    if (!f32_is_finite(x)) return 0;
    if (x >= 2147483520.0f) return INT32_MAX;
    if (x <= -2147483520.0f) return INT32_MIN;
    return (int32_t)(x >= 0.0f ? (x + 0.5f) : (x - 0.5f));
}

/* The EGL worker may outlive the Wayland display. */
int wl_desktop_expand_scene_cb(const int32_t *ints, const float *floats, int ncmds,
                               struct wlgpu_comp_layer *out_layers, int cap,
                               int32_t canvas_w, int32_t canvas_h, void *user) {
    (void)user;
    if (!ints || !floats || !out_layers || ncmds <= 0 || cap <= 0) return 0;
    if (ncmds > WLGPU_SCENE_MAX_INPUT_LAYERS) ncmds = WLGPU_SCENE_MAX_INPUT_LAYERS;

    int order[WLGPU_SCENE_MAX_INPUT_LAYERS];
    for (int i = 0; i < ncmds; i++) order[i] = i;
    /* Stable insertion sort by zOrder ascending */
    for (int i = 1; i < ncmds; i++) {
        int key = order[i];
        int32_t kz = ints[key * WLGPU_SCENE_INT_STRIDE + WLGPU_SCENE_I_Z_ORDER];
        int j = i - 1;
        while (j >= 0 && ints[order[j] * WLGPU_SCENE_INT_STRIDE + WLGPU_SCENE_I_Z_ORDER] > kz) {
            order[j + 1] = order[j];
            j--;
        }
        order[j + 1] = key;
    }

    int n = 0;
    bool stage_changed = false;
    pthread_mutex_lock(&g_lock);
    for (int k = 0; k < ncmds && n < cap; k++) {
        int idx = order[k];
        const int32_t *iv = ints + idx * WLGPU_SCENE_INT_STRIDE;
        const float *fv = floats + idx * WLGPU_SCENE_FLOAT_STRIDE;
        int32_t type = iv[WLGPU_SCENE_I_TYPE];
        uint32_t sflags = (uint32_t)iv[WLGPU_SCENE_I_FLAGS];

        float dst_x = fv[WLGPU_SCENE_F_DST_X];
        float dst_y = fv[WLGPU_SCENE_F_DST_Y];
        float dst_w = fv[WLGPU_SCENE_F_DST_W];
        float dst_h = fv[WLGPU_SCENE_F_DST_H];
        float alpha = fv[WLGPU_SCENE_F_ALPHA];
        if (!f32_is_finite(dst_x) || !f32_is_finite(dst_y) ||
            !f32_is_finite(dst_w) || !f32_is_finite(dst_h) || !f32_is_finite(alpha)) {
            continue;
        }
        if (alpha < 0.0f) alpha = 0.0f;
        if (alpha > 1.0f) alpha = 1.0f;
        if (alpha <= 0.0005f) continue;

        if (type != WLGPU_SCENE_TYPE_WAYLAND_POPUP && (!(dst_w > 0.0f) || !(dst_h > 0.0f))) {
            continue;
        }

        float radius = f32_clean(fv[WLGPU_SCENE_F_CORNER_RADIUS], 0.0f);
        if (radius < 0.0f) radius = 0.0f;
        float bw_or_sp = f32_clean(fv[WLGPU_SCENE_F_BORDER_WIDTH], 0.0f);
        float blur = f32_clean(fv[WLGPU_SCENE_F_SHADOW_BLUR], 0.0f);
        if (blur < 0.0f) blur = 0.0f;

        uint16_t lflags = 0;
        if (sflags & WLGPU_SCENE_FLAG_OPAQUE)         lflags |= WLGPU_LAYER_FLAG_FORCE_OPAQUE;
        if (sflags & WLGPU_SCENE_FLAG_CLIP_ROUNDED)   lflags |= WLGPU_LAYER_FLAG_CLIP_ROUNDED;
        if (sflags & WLGPU_SCENE_FLAG_FILTER_NEAREST) lflags |= WLGPU_LAYER_FLAG_NEAREST;
        if (sflags & WLGPU_SCENE_FLAG_PREMULTIPLIED)  lflags |= WLGPU_LAYER_FLAG_PREMULT_SRC;
        if (sflags & WLGPU_SCENE_FLAG_GRAD_HORIZ)     lflags |= WLGPU_LAYER_FLAG_GRAD_HORIZ;
        if (sflags & WLGPU_SCENE_FLAG_SHADOW_HOLLOW)  lflags |= WLGPU_LAYER_FLAG_SHADOW_HOLLOW;
        if (sflags & WLGPU_SCENE_FLAG_CSD_CROP)       lflags |= WLGPU_LAYER_FLAG_CSD_CROP;

        int32_t cx = 0, cy = 0, cw = 0, ch = 0;
        if (sflags & WLGPU_SCENE_FLAG_CLIP_RECT) {
            float fcx = fv[WLGPU_SCENE_F_CLIP_X], fcy = fv[WLGPU_SCENE_F_CLIP_Y];
            float fcw = fv[WLGPU_SCENE_F_CLIP_W], fch = fv[WLGPU_SCENE_F_CLIP_H];
            if (f32_is_finite(fcx) && f32_is_finite(fcy) &&
                f32_is_finite(fcw) && f32_is_finite(fch) && fcw > 0.0f && fch > 0.0f) {
                cx = f32_to_i32_round(fcx);
                cy = f32_to_i32_round(fcy);
                cw = f32_to_i32_round(fcw);
                ch = f32_to_i32_round(fch);
                if (cw > 0 && ch > 0) lflags |= WLGPU_LAYER_FLAG_CLIP_RECT;
            }
        }

        float u0 = 0.0f, v0 = 0.0f, u1 = 1.0f, v1 = 1.0f;
        if (sflags & WLGPU_SCENE_FLAG_UV_CROP) {
            float fu0 = fv[WLGPU_SCENE_F_UV_L], fv0 = fv[WLGPU_SCENE_F_UV_T];
            float fu1 = fv[WLGPU_SCENE_F_UV_R], fv1 = fv[WLGPU_SCENE_F_UV_B];
            if (f32_is_finite(fu0) && f32_is_finite(fv0) &&
                f32_is_finite(fu1) && f32_is_finite(fv1) &&
                fu1 > fu0 && fv1 > fv0) {
                u0 = fu0; v0 = fv0; u1 = fu1; v1 = fv1;
                lflags |= WLGPU_LAYER_FLAG_UV_CROP;
            }
        }

        struct wlgpu_comp_layer tmpl;
        memset(&tmpl, 0, sizeof(tmpl));
        tmpl.flags = lflags;
        tmpl.dst_x = dst_x;
        tmpl.dst_y = dst_y;
        tmpl.dst_w = dst_w;
        tmpl.dst_h = dst_h;
        tmpl.clip_x = cx;
        tmpl.clip_y = cy;
        tmpl.clip_w = cw;
        tmpl.clip_h = ch;
        tmpl.uv_u0 = u0;
        tmpl.uv_v0 = v0;
        tmpl.uv_u1 = u1;
        tmpl.uv_v1 = v1;
        tmpl.alpha = alpha;
        tmpl.corner_radius = radius;
        tmpl.color0 = (uint32_t)iv[WLGPU_SCENE_I_COLOR0_ARGB];
        tmpl.color1 = (uint32_t)iv[WLGPU_SCENE_I_COLOR1_ARGB];
        tmpl.border_color = (uint32_t)iv[WLGPU_SCENE_I_BORDER_ARGB];
        tmpl.border_width = bw_or_sp > 0.0f ? bw_or_sp : 0.0f;
        tmpl.shadow_spread = bw_or_sp;
        tmpl.shadow_blur = blur;

        switch (type) {
        case WLGPU_SCENE_TYPE_SOLID_RECT:
            tmpl.kind = WLGPU_LAYER_SOLID_RECT;
            tmpl.opaque = ((sflags & WLGPU_SCENE_FLAG_OPAQUE) && alpha >= 0.999f &&
                           radius <= 0.0f && tmpl.border_width <= 0.0f) ? 1 : 0;
            out_layers[n++] = tmpl;
            break;

        case WLGPU_SCENE_TYPE_SHADOW_RECT:
            tmpl.kind = WLGPU_LAYER_SHADOW;
            tmpl.opaque = 0;
            out_layers[n++] = tmpl;
            break;

        case WLGPU_SCENE_TYPE_OVERLAY_TEXTURE: {
            int32_t tid = iv[WLGPU_SCENE_I_TARGET_ID];
            if (tid < 1 || tid > WLGPU_OVERLAY_MAX_SLOTS) break;
            tmpl.kind = WLGPU_LAYER_OVERLAY_TEX;
            tmpl.tex_id = (uint32_t)tid;
            tmpl.opaque = ((sflags & WLGPU_SCENE_FLAG_OPAQUE) && alpha >= 0.999f &&
                           radius <= 0.0f) ? 1 : 0;
            out_layers[n++] = tmpl;
            break;
        }


        case WLGPU_SCENE_TYPE_WAYLAND_WINDOW:
        case WLGPU_SCENE_TYPE_WAYLAND_POPUP: {
            struct slot *s = lookup(iv[WLGPU_SCENE_I_TARGET_ID]);
            if (!s) break;
            bool popup = type == WLGPU_SCENE_TYPE_WAYLAND_POPUP;
            if (!popup && s->tiles && canvas_w > 0 && canvas_h > 0) {
                struct up_stage next = {
                    .x = f32_to_i32_round(dst_x),
                    .y = f32_to_i32_round(dst_y),
                    .w = f32_to_i32_round(dst_w),
                    .h = f32_to_i32_round(dst_h),
                    .canvas_w = canvas_w,
                    .canvas_h = canvas_h,
                };
                if (memcmp(&s->stage, &next, sizeof(next))) {
                    s->stage = next;
                    if (g_running && s->tracks_stage) stage_changed = true;
                }
            }
            int sub = iv[WLGPU_SCENE_I_SUB_TARGET];
            for (struct up_tile *t = s->tiles; t && n < cap; t = t->next) {
                if (popup ? (!t->popup || (sub && sub != t->popup)) :
                        (t->popup && !(sflags & WLGPU_SCENE_FLAG_INCLUDE_POPUPS))) continue;
                float dx = popup ? (dst_w > 0 ? dst_w : 1) : dst_w / t->canvas_w;
                float dy = popup ? (dst_h > 0 ? dst_h : 1) : dst_h / t->canvas_h;
                struct wlgpu_comp_layer layer = tmpl;
                layer.kind = WLGPU_LAYER_WAYLAND_AHB;
                layer.gw = t->gpu;
                layer.dst_x += t->x * dx;
                layer.dst_y += (t->y - s->pan) * dy;
                layer.dst_w = t->width * dx;
                layer.dst_h = t->height * dy;
                if (t->popup) layer.flags &= ~(WLGPU_LAYER_FLAG_CLIP_RECT | WLGPU_LAYER_FLAG_CLIP_ROUNDED);
                // Included popups can extend across columns. During a pan keep
                // their vertical motion inside the work area below the WM bar.
                if (!popup && s->pan > 0 && !(layer.flags & WLGPU_LAYER_FLAG_CLIP_RECT)) {
                    layer.flags |= WLGPU_LAYER_FLAG_CLIP_RECT;
                    layer.clip_x = 0;
                    layer.clip_w = canvas_w;
                    layer.clip_y = s->stage.y;
                    layer.clip_h = s->stage.h;
                }
                wlgpu_win_ref(layer.gw);
                out_layers[n++] = layer;
            }
            break;
        }
        }
    }
    pthread_mutex_unlock(&g_lock);
    if (stage_changed) wake_server();
    return n;
}

struct up_stage up_stage(int id) {
    pthread_mutex_lock(&g_lock);
    struct slot *s = lookup(id);
    struct up_stage st = s ? s->stage : (struct up_stage){0};
    pthread_mutex_unlock(&g_lock);
    return st;
}

JNIEXPORT jboolean JNICALL
Java_today_honkai_oronix_WaylandServer_desktopDropPoint(
    JNIEnv *env, jclass cls, jlong owner, jint id, jfloat x, jfloat y, jfloatArray out) {
    (void)cls;
    if (id <= 0 || !out || (*env)->GetArrayLength(env, out) < 4 || !wl_desktop_sink_current(owner))
        return JNI_FALSE;
    // Freeze the inverse scene transform now. The staged drop may arrive
    // after a keyboard change or a horizontal scroll.
    pthread_mutex_lock(&g_lock);
    struct slot *s = lookup(id);
    struct up_stage st = s ? s->stage : (struct up_stage){0};
    bool placed = s && s->owner == owner && s->tiles && s->tiles->canvas_h > 0;
    double pan = placed ? s->pan / s->tiles->canvas_h : 0;
    int w = placed ? s->client_w : 0, h = placed ? s->client_h : 0;
    pthread_mutex_unlock(&g_lock);
    double dx = (double)x - st.x, dy = (double)y - st.y;
    if (w <= 0 || h <= 0 || !(dx >= 0 && dx < st.w && dy >= 0 && dy < st.h)) return JNI_FALSE;
    jfloat point[] = { dx * w / st.w, (dy / st.h + pan) * h, w, h };
    if (point[0] >= w || point[1] >= h) return JNI_FALSE;
    (*env)->SetFloatArrayRegion(env, out, 0, 4, point);
    return JNI_TRUE;
}

void up_set_stage(int id, struct up_stage stage) {
    bool wake = false;
    pthread_mutex_lock(&g_lock);
    struct slot *s = lookup(id);
    if (s && id && memcmp(&s->stage, &stage, sizeof(stage))) {
        s->stage = stage;
        wake = g_running && s->tracks_stage;
    }
    pthread_mutex_unlock(&g_lock);
    if (wake) wake_server();
}

struct up_capabilities up_caps(int id) {
    pthread_mutex_lock(&g_lock);
    struct slot *s = lookup(id);
    struct up_capabilities caps = s ? s->caps : (struct up_capabilities){0};
    pthread_mutex_unlock(&g_lock);
    return caps;
}

void up_set_caps(int id, struct up_capabilities caps) {
    pthread_mutex_lock(&g_lock);
    struct slot *s = lookup(id);
    if (s && id) {
        if (caps.locked != s->caps.locked) queue_cb_ints(CB_PTR_LOCK, id, caps.locked, 0, 0, 0, 0);
        s->caps = caps;
    }
    pthread_mutex_unlock(&g_lock);
}
