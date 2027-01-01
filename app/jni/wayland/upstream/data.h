#pragma once

#include <stdbool.h>

struct wl_display;
struct wlr_seat;

/* The service thread owns selections, offers, async pipes and globals.
 * The producer also calls dispose on failed posts and cancelled runs. */
bool up_data_init(struct wl_display *display, struct wlr_seat *seat);
void up_data_apply(void *payload);
void up_data_dispose(void *payload);
void up_data_finish(void);
bool up_data_hovering(void);
void up_data_cancel_hover(int id);
