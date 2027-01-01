#ifndef ORONIX_WL_CLIENT_HOST_H
#define ORONIX_WL_CLIENT_HOST_H

#include <stdint.h>
#include "wl_callbacks.h"

const char *host_start(void);
void host_open(void);
void host_bind(int width, int height, int scale);
void host_client_view(int width, int height);
void host_expect_view(int x, int y, int w, int h);
void host_vsync(uint64_t ns);
int host_shm_count(void);
void host_signal_dma(void);
void host_check_dma(int attempts, int freed);
void host_truncate_during_upload(int fd);
void host_expect_requests(int maximized, int fullscreen);
void host_stop(int decorations);
void host_focus(void);
void host_delete_before(int session, int bytes);
struct ime_snapshot host_wait_editor(uint32_t session, uint32_t serial, const char *surrounding);
void host_touch(int kind, int x, int y);
void host_wait_popup(int open);
void host_desktop(void);
void host_desktop_state(int both);
void host_desktop_place(int x, int y, int width, int height);
void host_desktop_panel(int inset);
void host_desktop_fallback(int session, int64_t tap_ms);
void host_desktop_expect_pan(float lift, int height);
void host_desktop_point(float x, float y, int action, uint32_t ms);
void host_desktop_close(void);
void host_wait_damage(void);

#endif
