#pragma once

#include <android/native_window.h>
#include <jni.h>
#include <stdbool.h>
#include <stdint.h>
#include "wl_callbacks.h"

/* Only copied commands and snapshots cross the JNI / Wayland thread boundary. */
enum up_op { UP_TARGET, UP_FOCUS, UP_CLOSE, UP_POINTER, UP_KEY, UP_MODIFIERS, UP_IME, UP_IME_KEY, UP_HZ, UP_VSYNC, UP_DISMISS,
    UP_OUTPUT, UP_DATA, UP_LAYOUT, UP_DESKTOP_FRAME, UP_DESKTOP_CURSOR, UP_DESKTOP_IME, UP_DEVICE };
enum up_field { UP_PID, UP_TEXT, UP_ACTIVE, UP_REQUESTED };
struct up_layout_item { int id, w, h, scale; uint32_t states; };
struct up_layout {
    ANativeWindow *target;
    float hz;
    int count;
    struct up_layout_item items[];
};
struct up_cursor {
    ANativeWindow *target;
    int id, shape;
    bool visible;
    float x, y;
};
enum up_device_kind { DEV_TOUCH, DEV_TABLET, DEV_STYLE, DEV_RELATIVE, DEV_UNLOCK, DEV_GESTURE,
                      DEV_ENABLE, DEV_DELTA, DEV_BUTTON, DEV_AXIS, DEV_CTRL_WHEEL, DEV_WM_POINTER };
struct up_device_event {
    enum up_device_kind type;
    int kind, detail, value;
    uint32_t ms;
    int64_t us;
    float x, y, dx, dy, scale, rotation;
    bool at_cursor, logical;
};
struct up_capabilities {
    bool touch, tablet, gestures, pinch, constraint, locked, cursor;
    float x, y;
};
struct up_capabilities up_caps(int id);
void up_set_caps(int id, struct up_capabilities caps);

struct up_stage {
    int x, y, w, h, canvas_w, canvas_h;
};
// One desktop owns the panel. The WM owns the unshifted stage of each window.
struct up_desktop_ime {
    int64_t owner;
    int target, bottom, margin;
    uint32_t tap_session;
    int64_t tap_time_ms; // identity of a completed direct tap, or -1
};
struct up_viewport {
    int64_t owner;
    int w, h, client_w, client_h, bottom, margin;
    double tap_y;
};
double up_project_editor(struct up_stage st, struct up_viewport view, struct ime_snapshot *ime);
struct up_stage up_stage(int id);
void up_set_stage(int id, struct up_stage stage);

struct up_cmd {
    struct up_cmd *next;
    enum up_op type;
    int id;
    int64_t owner;
    union {
        struct { ANativeWindow *target; int width, height, logical_w, logical_h, scale, flags, refresh; };
        struct { uint32_t ms; int a, b, c, d; float x, y; char *commit, *preedit; };
        int64_t ns;
        struct up_device_event device;
        struct up_layout *layout;
        struct up_cursor cursor;
        struct up_desktop_ime ime;
        void *payload;
    };
};

bool up_prepare(int listener, int wake, int keymap, const char *path,
                int w, int h, int mm_w, int mm_h, int scale, int mhz);
int up_loop(JNIEnv *env);
void up_finish(void);

bool up_target(int id, ANativeWindow *target, ANativeWindow *expected,
               int w, int h, int vw, int vh, int scale, int flags);
bool up_post(struct up_cmd cmd);
void up_text(JNIEnv *env, int id, int session, int before, int after, jbyteArray text, jbyteArray preedit, int cursor);
int up_query(int id, enum up_field field);
bool up_dismiss(int id);

/* Called only by the service thread. */
int up_open(int pid, const char *title, const char *app, uint32_t requested);
void up_requests(int id, uint32_t requested, int event);
void up_notify(int id, enum cb_kind kind, const char *str, int a, int b);
double up_state(int id, bool text, bool popup, bool reactive, struct up_viewport view,
                struct ime_snapshot ime, const char *surrounding);
void up_apply(struct up_cmd *cmd);
void up_render(void);
int up_dispatch(void);
void up_destroy(void);

/* Desktop worker consumes only published geometry and retained GPU windows. */
struct up_tile {
    struct up_tile *next;
    struct wlgpu_win *gpu;
    int id, popup, z, x, y, width, height, canvas_w, canvas_h;
};
void up_publish(struct up_tile *tile, struct up_tile value);
void up_hud(int id, bool child, unsigned mode);
void up_request_desktop_frame(void);
void up_event(int id, enum cb_kind kind, int a, int b, int c, int d);
struct wlr_surface *up_hit(int id, float x, float y, double *sx, double *sy);
#ifdef WL_HOST_TEST
struct wlr_xdg_surface;
void wl_test_window(int id, struct wlr_xdg_surface *base);
#endif
