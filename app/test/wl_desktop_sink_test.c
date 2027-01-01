/* Sink ownership, overlays and bounded reaper handoff are Android contracts. */
#include "wl_test_harness.h"
#include "upstream/host.h"
#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static void init_sink_env(void) {
    g_cls = NULL;
    g_running = 0;
    up_finish();
    wl_test_gpu_enable_mock(1);
    wl_test_jni_reset();
    g_running = 1;
    g_cls = (jclass)1;
    g_mid_open = (jmethodID)1;
    g_mid_close = (jmethodID)2;
    g_mid_vsync = (jmethodID)4;
    g_mid_popup_open = (jmethodID)5;
    g_mid_popup_close = (jmethodID)6;
}

static void desktop_projection(void) {
    struct up_stage stage = { .x = 70, .y = 100, .w = 320, .h = 200, .canvas_w = 640, .canvas_h = 400 };
    struct up_viewport view = { .w = 640, .h = 400, .bottom = 180, .margin = 12 };
    struct ime_snapshot ime = {0};
    // A missing caret leaves the column at its original position.
    assert(up_project_editor(stage, view, &ime) == 0);
    assert(!ime.x && !ime.y && !ime.width && !ime.height);
    ime = (struct ime_snapshot){ .x = 640, .y = 320, .height = 20 };
    assert(up_project_editor(stage, view, &ime) == 0);
    ime = (struct ime_snapshot){ .x = 20, .y = 400, .height = 20 };
    assert(up_project_editor(stage, view, &ime) == 0);
    // Overlay still projects a real caret into desktop coordinates.
    view.bottom = 0;
    ime = (struct ime_snapshot){ .x = 20, .y = 320, .height = 20 };
    assert(up_project_editor(stage, view, &ime) == 0 && ime.x == 80 && ime.y == 260);
    view.bottom = 180;
    ime = (struct ime_snapshot){ .x = 20, .y = 60, .height = 20 };
    assert(up_project_editor(stage, view, &ime) == 0 && ime.x == 80 && ime.y == 130);
    view.bottom = 298; // gap smaller than the caret
    ime = (struct ime_snapshot){ .x = 20, .y = 300, .height = 20 };
    assert(up_project_editor(stage, view, &ime) == 300 && ime.y == stage.y);
    view.bottom = 180;
    ime = (struct ime_snapshot){ .x = 20, .y = 398, .height = 20 };
    assert(up_project_editor(stage, view, &ime) == 160); // never leave a gap
    ime = (struct ime_snapshot){ .x = 20, .y = 300, .height = 20 };
    assert(up_project_editor((struct up_stage){0}, view, &ime) == 0 && !ime.height);
}

/* The scene renderer consumes a published, ordered snapshot. */
static void scene_snapshot(void) {
    init_sink_env();
    int id = up_open(getpid(), "demo", "app", 0);
    struct wlgpu_win *root = NULL, *child = NULL;
    assert(id && wlgpu_win_ensure(&root) && wlgpu_win_ensure(&child));
    struct up_tile a = {0}, b = {0};
    up_publish(&b, (struct up_tile){NULL, child, id, 0, 2, 25, 10, 40, 20, 100, 50});
    up_publish(&a, (struct up_tile){NULL, root, id, 0, 1, 0, 0, 100, 50, 100, 50});
    int32_t iv[WLGPU_SCENE_INT_STRIDE] = {
        [WLGPU_SCENE_I_TYPE] = WLGPU_SCENE_TYPE_WAYLAND_WINDOW,
        [WLGPU_SCENE_I_TARGET_ID] = id,
    };
    float fv[WLGPU_SCENE_FLOAT_STRIDE] = {
        [WLGPU_SCENE_F_DST_X] = 10, [WLGPU_SCENE_F_DST_Y] = 15,
        [WLGPU_SCENE_F_DST_W] = 200, [WLGPU_SCENE_F_DST_H] = 100,
        [WLGPU_SCENE_F_ALPHA] = 1,
    };
    struct wlgpu_comp_layer layers[2];
    assert(wl_desktop_expand_scene_cb(iv, fv, 1, layers, 2, 800, 600, NULL) == 2);
    assert(layers[0].gw == root && layers[1].gw == child);
    assert(layers[1].dst_x == 60 && layers[1].dst_y == 35 && layers[1].dst_w == 80);
    wlgpu_win_unref(layers[0].gw);
    wlgpu_win_unref(layers[1].gw);
    struct up_viewport view = { .w = 100, .h = 50, .bottom = 530 };
    assert(up_state(id, true, false, false, view,
                    (struct ime_snapshot){ .y = 35, .height = 2, .width = 1 }, NULL) == 9.5);
    up_publish(&b, (struct up_tile){NULL, child, id, 7, 2, 25, 10, 40, 20, 100, 50});
    iv[WLGPU_SCENE_I_FLAGS] = WLGPU_SCENE_FLAG_INCLUDE_POPUPS;
    assert(wl_desktop_expand_scene_cb(iv, fv, 1, layers, 2, 800, 600, NULL) == 2);
    assert(layers[0].dst_y == -4 && layers[1].dst_y == 16);
    assert(layers[1].clip_y == 15 && layers[1].clip_h == 100);
    wlgpu_win_unref(layers[1].gw);
    iv[WLGPU_SCENE_I_TYPE] = WLGPU_SCENE_TYPE_WAYLAND_POPUP;
    iv[WLGPU_SCENE_I_SUB_TARGET] = 7;
    fv[WLGPU_SCENE_F_DST_W] = fv[WLGPU_SCENE_F_DST_H] = 2;
    assert(wl_desktop_expand_scene_cb(iv, fv, 1, &layers[1], 1, 800, 600, NULL) == 1);
    assert(layers[1].gw == child && layers[1].dst_y == 16);
    up_publish(&a, (struct up_tile){0});
    up_publish(&b, (struct up_tile){0});
    wlgpu_win_destroy(&root);
    wlgpu_win_destroy(&child);
    assert(wl_desktop_expand_scene_cb(iv, fv, 1, layers, 2, 800, 600, NULL) == 0);
    wlgpu_win_unref(layers[0].gw);
    wlgpu_win_unref(layers[1].gw);
    up_notify(id, CB_CLOSE, NULL, 0, 0);
    assert(!g_wl_gpu.live_gws);
    cb_reset_on_stop();
}

/* Suite 1: owner_token exclusivity, atomic DESKTOP->DESKTOP replaceToken handoff & stale/invalid-mode rejection */
static void test_suite1_owner_token_arbitration(void) {
    init_sink_env();
    ANativeWindow nw1 = { .dummy = 1 }, nw2 = { .dummy = 2 }, nw3 = { .dummy = 3 };

    /* Invalid mode (0 / removed Atlas mode) rejected */
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&nw1, NULL, 1920, 1080, 60, 0, 0, 1) == 0);
    assert(g_wl_gpu.live_grefs == 0);

    /* Open first Desktop sink -> monotonic token > 0 */
    jlong tok1 = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&nw1, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0, 1);
    assert(tok1 > 0 && g_wl_gpu.live_grefs == 1 && wlgpu_stream_sink_mode() == WLGPU_SINK_MODE_DESKTOP);

    /* replaceToken == 0 rejected while busy */
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&nw2, NULL, 1920, 1080, 60, WLGPU_SINK_MODE_DESKTOP, 0, 1) == 0);
    /* Wrong replaceToken rejected */
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&nw2, NULL, 1920, 1080, 60, WLGPU_SINK_MODE_DESKTOP, tok1 + 99, 1) == 0);
    /* Invalid mode rejected even with valid replaceToken */
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&nw2, NULL, 1280, 720, 60, 0, tok1, 1) == 0);
    assert(g_wl_gpu.live_grefs == 1);

    /* Atomic silent DESKTOP -> DESKTOP replace with matching replaceToken -> monotonic tok2 > tok1 */
    jlong tok2 = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&nw2, NULL, 1280, 720, 60, WLGPU_SINK_MODE_DESKTOP, tok1, 1);
    assert(tok2 > tok1 && g_wl_gpu.live_grefs == 1 && wlgpu_stream_sink_mode() == WLGPU_SINK_MODE_DESKTOP);

    /* Stale tok1 silently rejected across ALL tokenized endpoints */
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok1, JNI_TRUE, 150) == JNI_FALSE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopResizeSink(
        &g_wl_jni_env, g_cls, tok1, 800, 600) == JNI_FALSE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopSubmitScene(
        &g_wl_jni_env, g_cls, tok1, NULL, NULL, 0, (jint)0xFF000000U, 1) == JNI_FALSE);
    /* Active tok2 succeeds on Desktop resize & scene submit */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopResizeSink(
        &g_wl_jni_env, g_cls, tok2, 800, 600) == JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopSubmitScene(
        &g_wl_jni_env, g_cls, tok2, NULL, NULL, 0, (jint)0xFF000000U, 2) == JNI_TRUE);
    assert(wl_test_wait_desk_frames(1, 500) == 1);

    /* Close active tok2 -> idle; can now open tok3 with replaceToken == 0 */
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok2, JNI_TRUE, 150) == JNI_TRUE);
    assert(g_wl_gpu.live_grefs == 0);
    jlong tok3 = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&nw3, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0, 1);
    assert(tok3 > tok2);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok3, JNI_TRUE, 150) == JNI_TRUE);
    assert(g_wl_gpu.live_grefs == 0);
    printf("  [PASS] Suite 1: owner_token mutual exclusion, DESKTOP replaceToken switch & stale/mode rejection\n");
}

/* Suite 4: Overlay 64-slot / 16 MiB single / 32 MiB total quota & dirty-rect bounds */
static void test_suite4_overlay_quota_and_dirty_rects(void) {
    init_sink_env();
    ANativeWindow enc_nw = { .dummy = 30 };
    jlong tok = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0, 1);
    assert(tok > 0);

    size_t sz16m = 16U * 1024U * 1024U;
    uint8_t *buf = calloc(1, sz16m);
    assert(buf != NULL);
    struct wl_test_direct_buf db = { .addr = buf, .cap = (jlong)sz16m };

    /* Partial upload to unallocated slot rejected */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
        &g_wl_jni_env, g_cls, tok, 1, 256, 256, 10, 10, 32, 32, (jobject)&db, 0, 256 * 4) == JNI_FALSE);

    /* Allocate 2 x 16 MiB = 32 MiB exact cap -> third slot rejected */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
        &g_wl_jni_env, g_cls, tok, 1, 2048, 2048, 0, 0, 0, 0, (jobject)&db, 0, 2048 * 4) == JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
        &g_wl_jni_env, g_cls, tok, 2, 2048, 2048, 0, 0, 0, 0, (jobject)&db, 0, 2048 * 4) == JNI_TRUE);
    assert(g_wl_gpu.desk_overlay_total_bytes == 32U * 1024U * 1024U);
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
        &g_wl_jni_env, g_cls, tok, 3, 16, 16, 0, 0, 0, 0, (jobject)&db, 0, 16 * 4) == JNI_FALSE);

    /* Partial dirty-rect update inside allocated slot 1 succeeds; OOB dirty rect fails */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
        &g_wl_jni_env, g_cls, tok, 1, 2048, 2048, 64, 32, 128, 96, (jobject)&db, 1024, 2048 * 4) == JNI_TRUE);
    assert(g_wl_gpu.desk_last_ov_dx == 64 && g_wl_gpu.desk_last_ov_dy == 32 &&
           g_wl_gpu.desk_last_ov_dw == 128 && g_wl_gpu.desk_last_ov_dh == 96);
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
        &g_wl_jni_env, g_cls, tok, 1, 2048, 2048, 2000, 0, 100, 10, (jobject)&db, 0, 2048 * 4) == JNI_FALSE);

    /* Free all (texId == 0) then fill all 64 slots cleanly; slot 65 rejected */
    Java_today_honkai_oronix_WaylandServer_nativeDesktopFreeOverlay(&g_wl_jni_env, g_cls, tok, 0);
    assert(g_wl_gpu.desk_overlay_total_bytes == 0 && g_wl_gpu.desk_overlay_active_slots == 0);
    for (int id = 1; id <= 64; id++) {
        assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
            &g_wl_jni_env, g_cls, tok, id, 16, 16, 0, 0, 0, 0, (jobject)&db, 0, 16 * 4) == JNI_TRUE);
    }
    assert(g_wl_gpu.desk_overlay_active_slots == 64);
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopUploadOverlay(
        &g_wl_jni_env, g_cls, tok, 65, 16, 16, 0, 0, 0, 0, (jobject)&db, 0, 16 * 4) == JNI_FALSE);

    free(buf);
    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok, JNI_TRUE, 150) == JNI_TRUE);
    assert(g_wl_gpu.live_grefs == 0);
    printf("  [PASS] Suite 4: Overlay 64-slot / 16 MiB / 32 MiB quota & dirty-rect bounds\n");
}

/* Suite 5: Pause / Resume & Resize & 0 Hz idle */
static void test_suite5_pause_resize_and_idle(void) {
    init_sink_env();
    ANativeWindow enc_nw = { .dummy = 40 };
    jlong tok = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&enc_nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0, 1);
    assert(tok > 0);

    /* Idle: 0 wakeups */
    usleep(20000);
    assert(g_wl_gpu.desk_comp_wake_count == 0 && g_wl_gpu.desk_comp_frame_count == 0);

    /* Resize preserves active sink */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopResizeSink(
        &g_wl_jni_env, g_cls, tok, 2560, 1440) == JNI_TRUE);
    assert(g_wl_gpu.desk_resize_count == 1 && g_wl_gpu.desk_last_resize_w == 2560 && g_wl_gpu.desk_last_resize_h == 1440);

    /* Pause suppresses composite on submit until resumed */
    Java_today_honkai_oronix_WaylandServer_nativeDesktopSetPaused(&g_wl_jni_env, g_cls, tok, JNI_TRUE);
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopSubmitScene(
        &g_wl_jni_env, g_cls, tok, NULL, NULL, 0, (jint)0xFF000000U, 5) == JNI_TRUE);
    usleep(25000);
    assert(g_wl_gpu.desk_comp_frame_count == 0);

    Java_today_honkai_oronix_WaylandServer_nativeDesktopSetPaused(&g_wl_jni_env, g_cls, tok, JNI_FALSE);
    assert(wl_test_wait_desk_frames(1, 500) == 1);

    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok, JNI_TRUE, 150) == JNI_TRUE);
    assert(g_wl_gpu.live_grefs == 0);
    printf("  [PASS] Suite 5: Pause/Resume, Resize & strict 0 Hz idle sleep\n");
}

/* Suite 6: Anti-ANR 150ms bounded close -> wl-sink-reaper handoff -> GlobalRef retirement */
static pthread_mutex_t g_block_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t  g_block_cv = PTHREAD_COND_INITIALIZER;
static int g_block_entered = 0;
static int g_block_release = 0;

static void hook_block_comp_frame(uint64_t seq) {
    (void)seq;
    pthread_mutex_lock(&g_block_mu);
    g_block_entered = 1;
    pthread_cond_broadcast(&g_block_cv);
    while (!g_block_release) {
        pthread_cond_wait(&g_block_cv, &g_block_mu);
    }
    pthread_mutex_unlock(&g_block_mu);
}

static jlong block_sink(ANativeWindow *nw, jlong generation) {
    pthread_mutex_lock(&g_block_mu);
    g_block_entered = 0;
    g_block_release = 0;
    pthread_mutex_unlock(&g_block_mu);
    g_wl_gpu.ops.on_desk_comp_frame = hook_block_comp_frame;

    jlong tok1 = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0, generation);
    assert(tok1 > 0);

    /* Trigger a frame so wl-comp blocks inside hook_block_comp_frame (simulating wedged eglSwapBuffers) */
    assert(Java_today_honkai_oronix_WaylandServer_nativeDesktopSubmitScene(
        &g_wl_jni_env, g_cls, tok1, NULL, NULL, 0, (jint)0xFF000000U, 1) == JNI_TRUE);
    pthread_mutex_lock(&g_block_mu);
    while (!g_block_entered) pthread_cond_wait(&g_block_cv, &g_block_mu);
    pthread_mutex_unlock(&g_block_mu);
    g_wl_gpu.ops.on_desk_comp_frame = NULL;
    return tok1;
}

static void unblock_sink(void) {
    pthread_mutex_lock(&g_block_mu);
    g_block_release = 1;
    pthread_cond_broadcast(&g_block_cv);
    pthread_mutex_unlock(&g_block_mu);
    assert(wl_test_wait_reaper_done(1, 1000));
}

static void test_suite6_bounded_close_anti_anr_reaper(void) {
    init_sink_env();
    ANativeWindow nw_stuck = { .dummy = 50 }, nw_fresh = { .dummy = 51 };
    jlong tok1 = block_sink(&nw_stuck, 1);
    assert(g_wl_gpu.live_grefs == 1);

    /* Main thread calls 150ms bounded close -> MUST return JNI_FALSE promptly (~150ms, never ANR!) */
    uint64_t t0_us = now_us();
    jboolean joined = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok1, JNI_TRUE, 150);
    uint64_t elapsed_ms = (now_us() - t0_us) / 1000ULL;
    assert(joined == JNI_FALSE);
    assert(elapsed_ms >= 130ULL && elapsed_ms < 450ULL);
    assert(g_wl_gpu.cnt_sink_reaper_handoff == 1);
    /* encSurface GlobalRef MUST STILL BE ALIVE while stuck wl-comp still holds enc_nw (zero UAF!) */
    assert(g_wl_gpu.live_grefs == 1);

    /* Main thread can immediately open a fresh sink while old stuck ctx is owned by reaper */
    jlong tok2 = Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, g_cls, (jobject)&nw_fresh, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0, 1);
    assert(tok2 > tok1 && g_wl_gpu.live_grefs == 2);

    /* The current service thread can release the retired reference. */
    unblock_sink();
    assert(!g_wl_gpu.cnt_reaper_attach && g_wl_gpu.live_grefs == 2);
    wl_drain_retired_jobjects(&g_wl_jni_env);
    assert(g_wl_gpu.live_grefs == 1);

    assert(Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
        &g_wl_jni_env, g_cls, tok2, JNI_TRUE, 150) == JNI_TRUE);
    assert(g_wl_gpu.live_grefs == 0 && g_wl_gpu.live_gws == 0);
    printf("  [PASS] Suite 6: Anti-ANR 150ms bounded close (%llu ms) -> wl-sink-reaper -> 0 leaked GlobalRefs\n",
           (unsigned long long)elapsed_ms);
}

static void test_suite6_after_finish(int restart) {
    alarm(10);
    g_cls = NULL;
    g_running = 0;
    up_finish();
    wl_test_gpu_enable_mock(1);
    char path[100];
    snprintf(path, sizeof(path), "/tmp/oronix-sink-%ld.sock", (long)getpid());
    assert(wl_test_server_start(&g_wl_jni_env, (jclass)1, (jstring)path, 1920, 1080,
                                240, 150, 120, 60000));
    pthread_mutex_lock(&g_lock);
    jlong generation = g_running;
    pthread_mutex_unlock(&g_lock);
    ANativeWindow nw = { .dummy = 52 };
    jlong token = block_sink(&nw, generation);
    /* Exercise both an earlier timeout and a stalled sink still active at finish. */
    if (restart) {
        assert(!Java_today_honkai_oronix_WaylandServer_nativeStreamSinkCloseToken(
            &g_wl_jni_env, g_cls, token, JNI_FALSE, 0));
    }
    assert(wl_test_server_stop() == 0 && g_wl_gpu.live_grefs == 1);
    if (restart) {
        assert(wl_test_server_start(&g_wl_jni_env, (jclass)1, (jstring)path, 1920, 1080,
                                    240, 150, 120, 60000));
    }
    /* A caller that passed Java's check before stop must not open an idle sink. */
    assert(!Java_today_honkai_oronix_WaylandServer_nativeStreamSinkOpenEx(
        &g_wl_jni_env, (jclass)1, &nw, NULL, 1920, 1080, 120, WLGPU_SINK_MODE_DESKTOP, 0, generation));
    unblock_sink();
    assert(g_wl_gpu.cnt_reaper_attach == 1 && g_wl_gpu.cnt_reaper_detach == 1);
    assert(g_wl_gpu.live_grefs == restart); /* Only the successor's class may remain. */
    if (restart) assert(wl_test_server_stop() == 0);
    assert(g_wl_gpu.live_grefs == 0);
    alarm(0);
}

int main(void) {
    desktop_projection();
    scene_snapshot();
    test_suite1_owner_token_arbitration();
    test_suite4_overlay_quota_and_dirty_rects();
    test_suite5_pause_resize_and_idle();
    test_suite6_bounded_close_anti_anr_reaper();
    test_suite6_after_finish(0);
    test_suite6_after_finish(1);
    puts("Desktop sink checks passed");
    return 0;
}
