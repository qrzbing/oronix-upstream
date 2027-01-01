#ifndef ORONIX_WL_CLIENT_DATA_HOST_H
#define ORONIX_WL_CLIENT_DATA_HOST_H

#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>

const char *data_host_start(void);
void data_host_stop(void);
const char *data_host_dir(void);

int data_host_wait_open(int *out_pid);
void data_host_wait_close(int win_id);
void data_host_focus(int win_id, int focused);
void data_host_copy_key(int win_id);
void data_host_tap(int win_id);

void data_host_set_clip_text(const void *data, size_t len);
void data_host_set_clip_dir(const char *dir);
int data_host_selection_gen(void);
int data_host_set_clip_rich(int expected_gen, const void *text, size_t text_len,
                            const char *mime, const char *path);
void data_host_set_allow_dc(int allow);

uint32_t data_host_clip_seq(void);
ssize_t data_host_wait_clip_text(uint32_t after_seq, void *out, size_t cap);
uint32_t data_host_file_seq(void);
int data_host_wait_clip_file(uint32_t after_seq, int *out_gen,
                             char *out_path, size_t path_cap,
                             char *out_mime, size_t mime_cap);

int data_host_dnd_enter(int win_id, float x, float y, const char *const *mimes, int nmimes);
int data_host_dnd_motion(int win_id, uint32_t ms, float x, float y);
void data_host_dnd_leave(int win_id);
int64_t data_host_desktop(int win_id);
void data_host_close_desktop(int64_t token);
int data_host_dnd_drop(int win_id, float x, float y,
                       const char *const *mimes, const void *const *bufs,
                       const size_t *lens, const char *const *paths, int nitems);

#endif
