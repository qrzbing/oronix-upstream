/* Minimal host-side bridge for real libwayland-client clipboard & DnD tests. */
#include "wl_test_harness.h"
#include "data_host.h"

#include <assert.h>
#include <errno.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

struct obj_array {
    jsize len;
    jobject items[8];
};

static struct JNINativeInterface_ g_vtable;
static JNIEnv g_env;

static jstring new_str(JNIEnv *e, const char *s) {
    (void)e;
    static _Thread_local char slots[4][256];
    static _Thread_local unsigned idx;
    char *dst = slots[idx++ & 3U];
    snprintf(dst, sizeof(slots[0]), "%s", s ? s : "");
    return (jstring)dst;
}

static jobject get_obj_elem(JNIEnv *e, jobjectArray arr, jsize i) {
    (void)e;
    struct obj_array *a = (struct obj_array *)arr;
    assert(a && i >= 0 && i < a->len);
    return a->items[i];
}

static struct {
    char dir[96], path[128];
    ANativeWindow targets[MAX_WINS];
    pthread_mutex_t mu;
    pthread_cond_t cv;
    int open_id, open_pid;
    uint64_t closed_mask;
    uint32_t clip_seq, file_seq;
    uint8_t clip_buf[4096];
    size_t clip_len;
    int file_gen;
    char file_path[256], file_mime[96];
} dhost;

static void deadline_ms(struct timespec *ts, int ms) {
    clock_gettime(CLOCK_REALTIME, ts);
    ts->tv_sec += ms / 1000;
    ts->tv_nsec += (long)(ms % 1000) * 1000000L;
    if (ts->tv_nsec >= 1000000000L) { ts->tv_sec++; ts->tv_nsec -= 1000000000L; }
}

static void on_cb(JNIEnv *env, jclass cls, jmethodID mid, va_list ap) {
    (void)cls;
    pthread_mutex_lock(&dhost.mu);
    if (mid == g_mid_open) {
        assert(!dhost.open_id);
        dhost.open_id = va_arg(ap, jint);
        (void)va_arg(ap, jstring);
        (void)va_arg(ap, jstring);
        dhost.open_pid = va_arg(ap, jint);
    } else if (mid == g_mid_close) {
        int id = va_arg(ap, jint);
        assert(id > 0 && id < 64);
        dhost.closed_mask |= 1ULL << id;
    } else if (mid == g_mid_clip_set) {
        jbyteArray arr = va_arg(ap, jbyteArray);
        jsize len = arr ? (*env)->GetArrayLength(env, arr) : 0;
        dhost.clip_len = (size_t)len > sizeof(dhost.clip_buf) ? sizeof(dhost.clip_buf) : (size_t)len;
        if (dhost.clip_len) (*env)->GetByteArrayRegion(env, arr, 0, (jsize)dhost.clip_len, (jbyte *)dhost.clip_buf);
        dhost.clip_seq++;
    } else if (mid == g_mid_clip_file) {
        dhost.file_gen = va_arg(ap, jint);
        jstring jp = va_arg(ap, jstring), jm = va_arg(ap, jstring);
        const char *ps = jp ? (*env)->GetStringUTFChars(env, jp, NULL) : "";
        const char *ms = jm ? (*env)->GetStringUTFChars(env, jm, NULL) : "";
        snprintf(dhost.file_path, sizeof(dhost.file_path), "%s", ps ? ps : "");
        snprintf(dhost.file_mime, sizeof(dhost.file_mime), "%s", ms ? ms : "");
        if (jp && ps) (*env)->ReleaseStringUTFChars(env, jp, ps);
        if (jm && ms) (*env)->ReleaseStringUTFChars(env, jm, ms);
        dhost.file_seq++;
    } else {
        pthread_mutex_unlock(&dhost.mu);
        return;
    }
    pthread_cond_broadcast(&dhost.cv);
    pthread_mutex_unlock(&dhost.mu);
}

#define DJNI(name) Java_today_honkai_oronix_WaylandServer_native##name
#define DENV &g_env, g_cls

const char *data_host_start(void) {
    if (!g_env) {
        g_vtable = *g_wl_jni_env;
        g_vtable.NewStringUTF = new_str;
        g_vtable.GetObjectArrayElement = get_obj_elem;
        g_env = &g_vtable;
    }
    memset(&dhost, 0, sizeof(dhost));
    pthread_mutex_init(&dhost.mu, NULL);
    pthread_cond_init(&dhost.cv, NULL);
    strcpy(dhost.dir, "/tmp/oronix-data-XXXXXX");
    assert(mkdtemp(dhost.dir));
    snprintf(dhost.path, sizeof(dhost.path), "%s/w", dhost.dir);
    wl_test_gpu_enable_mock(1);
    wl_test_jni_set_hooks(&(struct wl_test_jni_hooks){ .call_static_void = on_cb });
    assert(wl_test_server_start(&g_env, (jclass)1, (jstring)dhost.path,
                                320, 200, 240, 150, 120, 60000));
    return dhost.path;
}

void data_host_stop(void) {
    assert(wl_test_server_stop() == 0);
    wl_test_jni_reset();
    assert(!g_wl_gpu.live_gws && !g_wl_gpu.live_gbufs);
    pthread_cond_destroy(&dhost.cv);
    pthread_mutex_destroy(&dhost.mu);
    (void)unlink(dhost.path);
    (void)rmdir(dhost.dir);
}

const char *data_host_dir(void) { return dhost.dir; }

int data_host_wait_open(int *out_pid) {
    struct timespec dl;
    deadline_ms(&dl, 5000);
    pthread_mutex_lock(&dhost.mu);
    while (!dhost.open_id) assert(pthread_cond_timedwait(&dhost.cv, &dhost.mu, &dl) == 0);
    int id = dhost.open_id;
    if (out_pid) *out_pid = dhost.open_pid;
    dhost.open_id = 0;
    pthread_mutex_unlock(&dhost.mu);
    assert(id > 0 && id < MAX_WINS);
    assert(DJNI(AttachSurface)(DENV, id, (jobject)&dhost.targets[id], 320, 200, 0, 0, 120, 0));
    return id;
}

void data_host_wait_close(int win_id) {
    struct timespec dl;
    deadline_ms(&dl, 5000);
    pthread_mutex_lock(&dhost.mu);
    while (!(dhost.closed_mask & (1ULL << win_id))) {
        assert(pthread_cond_timedwait(&dhost.cv, &dhost.mu, &dl) == 0);
    }
    pthread_mutex_unlock(&dhost.mu);
}

void data_host_focus(int win_id, int focused) { DJNI(SetFocus)(DENV, win_id, focused ? JNI_TRUE : JNI_FALSE); }
void data_host_copy_key(int win_id) {
    DJNI(Key)(DENV, win_id, 10, 46, 1, 4, 0); /* Ctrl+C */
    DJNI(Key)(DENV, win_id, 11, 46, 0, 0, 0);
}
void data_host_tap(int win_id) {
    wl_input_route_touch_logical_c(win_id, 0, 0, 20, 1, 30, 30);
    wl_input_route_touch_logical_c(win_id, 0, 2, 21, 1, 30, 30);
}
void data_host_set_clip_dir(const char *dir) { DJNI(SetClipboardDir)(DENV, (jstring)dir); }
int data_host_selection_gen(void) { return (int)DJNI(SelectionGen)(DENV); }
void data_host_set_allow_dc(int allow) { DJNI(SetAllowDataControl)(DENV, allow ? JNI_TRUE : JNI_FALSE); }

void data_host_set_clip_text(const void *data, size_t len) {
    struct wl_test_byte_array ba = { .len = (jsize)len, .data = data };
    DJNI(SetHostClipboard)(DENV, data ? (jbyteArray)&ba : NULL);
}

int data_host_set_clip_rich(int expected_gen, const void *text, size_t text_len,
                            const char *mime, const char *path) {
    struct wl_test_byte_array ba = { .len = (jsize)text_len, .data = text };
    struct obj_array jm = { .len = 1, .items = { (jobject)mime } };
    struct obj_array jp = { .len = 1, .items = { (jobject)path } };
    return DJNI(SetHostClipboardRich)(DENV, expected_gen, text ? (jbyteArray)&ba : NULL,
                                      (jobjectArray)&jm, (jobjectArray)&jp) == JNI_TRUE;
}

uint32_t data_host_clip_seq(void) {
    pthread_mutex_lock(&dhost.mu);
    uint32_t s = dhost.clip_seq;
    pthread_mutex_unlock(&dhost.mu);
    return s;
}

ssize_t data_host_wait_clip_text(uint32_t after_seq, void *out, size_t cap) {
    struct timespec dl;
    deadline_ms(&dl, 3000);
    pthread_mutex_lock(&dhost.mu);
    while (dhost.clip_seq <= after_seq) {
        if (pthread_cond_timedwait(&dhost.cv, &dhost.mu, &dl) == ETIMEDOUT) break;
    }
    ssize_t n = dhost.clip_seq > after_seq ? (ssize_t)dhost.clip_len : -1;
    if (n >= 0 && out && cap) {
        size_t cp = (size_t)n < cap ? (size_t)n : cap - 1;
        memcpy(out, dhost.clip_buf, cp);
        ((char *)out)[cp] = '\0';
    }
    pthread_mutex_unlock(&dhost.mu);
    return n;
}

uint32_t data_host_file_seq(void) {
    pthread_mutex_lock(&dhost.mu);
    uint32_t s = dhost.file_seq;
    pthread_mutex_unlock(&dhost.mu);
    return s;
}

int data_host_wait_clip_file(uint32_t after_seq, int *out_gen,
                             char *out_path, size_t path_cap,
                             char *out_mime, size_t mime_cap) {
    struct timespec dl;
    deadline_ms(&dl, 3000);
    pthread_mutex_lock(&dhost.mu);
    while (dhost.file_seq <= after_seq) {
        if (pthread_cond_timedwait(&dhost.cv, &dhost.mu, &dl) == ETIMEDOUT) break;
    }
    int ok = dhost.file_seq > after_seq;
    if (ok) {
        if (out_gen) *out_gen = dhost.file_gen;
        snprintf(out_path, path_cap, "%s", dhost.file_path);
        snprintf(out_mime, mime_cap, "%s", dhost.file_mime);
    }
    pthread_mutex_unlock(&dhost.mu);
    return ok;
}

int data_host_dnd_enter(int win_id, float x, float y, const char *const *mimes, int nmimes) {
    struct obj_array jm = { .len = nmimes };
    for (int i = 0; i < nmimes; i++) jm.items[i] = (jobject)mimes[i];
    return DJNI(DndEnter)(DENV, win_id, x, y, (jobjectArray)&jm) == JNI_TRUE;
}

int data_host_dnd_motion(int win_id, uint32_t ms, float x, float y) {
    return DJNI(DndMotion)(DENV, win_id, (jint)ms, x, y) == JNI_TRUE;
}

void data_host_dnd_leave(int win_id) { DJNI(DndLeave)(DENV, win_id); }

int64_t data_host_desktop(int win_id) {
    int64_t token = DJNI(StreamSinkOpenEx)(DENV, &dhost.targets[0], NULL, 640, 400, 60,
                                            WLGPU_SINK_MODE_DESKTOP, 0, wl_test_server_generation());
    int size[] = {160, 100}, scale = 120, culled = 0;
    unsigned flags = 0;
    assert(token && wl_desktop_set_windows_c(token, &win_id, size, &scale, &flags, &culled, 1, 60));
    return token;
}

void data_host_close_desktop(int64_t token) {
    assert(DJNI(StreamSinkCloseToken)(DENV, token, 1, 150));
}

int data_host_dnd_drop(int win_id, float x, float y,
                       const char *const *mimes, const void *const *bufs,
                       const size_t *lens, const char *const *paths, int nitems) {
    struct obj_array jm = { .len = nitems }, jp = { .len = nitems }, jf = { .len = nitems };
    struct wl_test_byte_array bas[8];
    for (int i = 0; i < nitems; i++) {
        jm.items[i] = (jobject)mimes[i];
        if (bufs && bufs[i]) {
            bas[i] = (struct wl_test_byte_array){ .len = (jsize)lens[i], .data = bufs[i] };
            jp.items[i] = (jobject)&bas[i];
        }
        if (paths && paths[i]) jf.items[i] = (jobject)paths[i];
    }
    return DJNI(DndDrop)(DENV, win_id, x, y, (jobjectArray)&jm,
                         bufs ? (jobjectArray)&jp : NULL,
                         paths ? (jobjectArray)&jf : NULL) == JNI_TRUE;
}
