<!-- owns: app/java/today/honkai/oronix/display/, app/java/today/honkai/oronix/desktop/, wm/ -->
<!-- tests: make test-java && make test-jni -->

# Display, External Projection, `scrcpy` VD & Desktop WM

## Display ownership

- `app/java/today/honkai/oronix/display/WaylandActivity.java` hosts a rootless window. `display/` owns surface lifetime, task matching, popups, viewport, HUD and external projection including the phone touchpad and tablet controls.
- `app/java/today/honkai/oronix/desktop/DesktopHostActivity.java` hosts a desktop session. Bind the launch Intent and desktop host to the same instance session and compositor run. The desktop worker serializes WM attempts, IPC and shutdown. Release the session task after queued socket and child cleanup. `wm/oronix-wm-niri/` is the reference Linux peer.
- Neither package may depend on `store/`. Keep task matching and display/desktop policy free of Android references. Trace launch, surface detach and close through `WaylandServer` when changing lifetime.

## Window attribution

- `AppProcessRunner` registers a `PendingLaunch` before fork. Revoke only that registration on failure or cancellation, including after splash handoff. Keep successful launches eligible after launcher exit. Require the original instance session and compositor run for insertion, splash handoff and matching. A peer may keep the same compositor alive across an instance restart. The desktop menu requests the launch once through the service.
- `WaylandWindowRegistry` uses `WindowTaskMatcher` to choose the owner in order of Xwayland PID, Xwayland SID, running app (PID, PGID, SID), parent window, then sole running instance.
- Leave unknown owners empty until asynchronous `ProcInstanceMapper` resolution. Consume metadata only within the identified instance, matching app ID for up to 30 s or falling back to its latest launch within 12 s.

## Android routing and lifecycle

- Rootless and single-window external presentation render directly through `ASurfaceControl`. Reserve the EGL sink for desktop composition. On API 35 use `View.setRequestedFrameRate` and `WindowManager.LayoutParams.setFrameRatePowerSavingsBalanced(false)` for adaptive refresh.
- IME occlusion changes presentation only. Keep rootless and reference desktop logical sizes and scale stable. Pan the rootless SurfaceView and drop overlay together. Prefer the reported caret, then a direct tap for this opening only. Discard it on editor replacement, handoff or panel close. Replay the current editor on attach.
- The reference WM keeps columns and hit rectangles fixed during keyboard changes. The desktop host sends the effective IME target and occlusion to the compositor under the sink token. Freeze drop coordinates before staging files.
- Preserve caller display ID with `ActivityOptions.setLaunchDisplayId` when opening desktop, rootless or terminal activities from secondary displays including `scrcpy --new-display`.
- Exclude scrcpy virtual displays from auto-projection and phone touchpad activation. Preserve USB-C DP Alt Mode, HDMI and wireless Miracast detection. Yield by default to DeX and Android Desktop.
- Apply window events once on MAIN in service order. Recheck the run on delivery and the original entry for async work. WM events and stops also require the original owner token. Only the registered host can unregister itself.
- Keep the old sink token through failed replacement. Serialize WM socket setup and joins on the desktop worker and recheck the host and token before applying results on MAIN. Apply configuration changes without recreating the desktop host. Recreation destroys the surface and active WM session.

## External Linux WM protocol

- Launch `.desktop` entries tagged `X-Oronix-Desktop-WM=true` via the PTY pipe or allow manual socket attach. Export `ORONIX_WM_SOCKET=/run/user/0/oronix-wm.sock` and `WAYLAND_DISPLAY=wayland-0`.
- Retry after 300 and 800 ms. Stop on the third rapid crash and reset the count after 10 s uptime.
- Keep `oronix-wm-v1` scene layers aligned 1:1 with `WLGPU_SCENE_{I,F}_*` for the lazy-loaded EGL/GLES2 sink. Plain read/write avoids Janux SIGSYS on hot frames. Use `SCM_RIGHTS` only once per `ORWM_C2H_OVERLAY_ATTACH`.

## Known Debt (Do Not Imitate)

`RunningTasksDialog` uses the heuristic matches from `WindowTaskMatcher` to select a launch token for termination. A window started from a terminal can share metadata with an unrelated managed application. A display match alone cannot establish process ownership.

`ShortcutLaunchActivity` checks the instance and app on window activation, but accepts any window-open event. A window from another instance can complete a pending shortcut launch.

The 600 ms background activity launch grace period masks false alerts when secondary dialogs arrive during another window’s pause/resume transition. Preserve that behavior. If races recur, model the in-flight launch and its outcome explicitly before adjusting timers.

## Verification

```bash
# Pure-JVM display & desktop unit tests + arch gate
make test-java

# Native Wayland external-display, HUD, desktop sink & wm-ipc tests
make test-jni

# Reference external Linux WM host unit tests
make -C wm/oronix-wm-niri test
```

See `docs/desktop-and-casting.md` for user-visible behavior.
