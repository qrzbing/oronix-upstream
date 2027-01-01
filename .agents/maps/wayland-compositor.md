<!-- owns: app/jni/wayland/ -->
<!-- tests: make test-jni -->

# Wayland compositor (libwlbridge.so)

## Run and ownership

`app/java/today/honkai/oronix/WaylandServer.java` is the lazy JNI anchor. Trace prepare, loop, cancellation and finish in `app/jni/wayland/wl_jni.c`. One service thread owns the display, seat, xdg roles, buffers and event sources until finish. The listener belongs to the run. Close the acquired descriptors and unlink the socket only if its bound identity still matches.

- `app/jni/wayland/upstream/server.c` uses libwayland-server for the transport, objects, descriptor passing and dispatch. wlroots owns commits, synchronized subsurfaces, input regions, xdg configure serials, popups and protocol errors. Use its listeners and committed tree for geometry, input and drawing.
- Limit `tools/wayland-deps/android.patch` to Android porting, internal hooks and fixes the protocol text requires. Leave xdg-shell, positioner and decoration validation as wlroots ships it. Buffers are checked on commit, never on attach.
- Android and the WM enqueue copied commands through `app/jni/wayland/upstream/host.c`. Under `g_lock`, publish only queue state, window snapshots and retained desktop layer references. Drop the lock before GPU work, callbacks, Binder or blocking I/O. Rejected commands release their own target references and payloads. A stop revokes the run and wakes the event loop.
- The service thread drains the native callback FIFO. Preserve OPEN with the original PID through CLOSE on MAIN. `isRunning()` reports the published run. Gate UI operations on `visibleOnMain()`. Queue MAIN cleanup before any successor starts.
- Keep GPU init, prepare and finish under the lifecycle lock. Never join the WM worker under `g_stream_ctl_lock` or `g_lock`. Keep `WaylandServer.class` → `HOST_SYSVK_LOCK` acyclic.

## Window and buffer lifetime

Each rootless xdg_toplevel has one Android host. A null attachment unmaps content. Preserve its host identity and layout for remapping after a new bufferless commit and configure acknowledgement. Detaching the Android target preserves the Wayland mapping. Destroying the role closes its host.

- Keep the available physical canvas separate from the client-sized view. Apply the same scale to layout and attachment. Unmaximized is a default. Honor rootless maximize and fullscreen requests against the canvas. Replay current requests after WM window open. Only the WM grants desktop state.
- Negotiate each decoration on creation and mode requests. Publish the acknowledged mode on surface commit. Unmap resets client limits and requests.
- Fixed-size rootless windows choose their own dimensions even when GTK commits size limits after the first configure. Center the committed window geometry at the canvas scale and shrink oversized content uniformly. Use the same view transform for all layers, IME rectangles, pointer grabs, touches, pen and drops.
- The popup module inverts the host viewport and delegates placement to wlroots. Recheck each reactive popup on its first mapped commit and when its local bounds change. Send keyboard and IME input to the topmost mapped grab.
- Android owns output modes and individual ANativeWindow targets. Root, subsurface and popup layers use ASurfaceControl. The desktop EGL worker consumes published geometry and takes its own atomic GPU references. Remove each published layer before destroying its GPU window. Keep the EGL/GLES2 sink lazy.
- `app/jni/wayland/upstream/present.c` borrows read-only wlroots SHM mappings. Check faults during the copy before publishing pixels. Keep the latest pending buffer per surface. Keep the validated DMA-BUF import on the wlroots buffer across busy retries. Release a submitted buffer after its fence signals or the GPU drains. Tear down fence sources before destroying the display.
- Report accepted presentation feedback with full monotonic nanoseconds and sequence zero. Discard superseded, unmapped and culled feedback. Input grabs follow the committed tree even while a child still awaits its first submission.
- `app/jni/wayland/oronix_wm_proto.h` defines oronix-wm-v1 at `/run/user/0/oronix-wm.sock`. Use read/write for frames and send SCM_RIGHTS once per overlay attachment.

## Input and guest integration

- Stage the XKB keymap beside the socket, chmod 0400, reopen read-only with O_NOFOLLOW, verify its inode and unlink. Preserve the sealed memfd fallback. On Linux before 6.7, F_SEAL_WRITE on an O_RDWR memfd can break read-only shared mappings.
- `app/jni/wayland/upstream/input.c` owns keyboard focus, modifiers and text-input-v3. Route keys to the currently focused surface, preserve the negative modifier sentinel and keep preedit offsets on UTF-8 boundaries. `app/jni/wayland/upstream/devices.c` handles other seat devices and retains cursor pixels. Move an uploaded layer only when its target, detach generation and pixels match.
- `app/jni/wayland/upstream/data.c` routes commands and owns shared pipe writers. The drag module owns hover, drop and completion. The clipboard module checks the requesting seat client from wlroots and controls global visibility.
- Publish a single IME snapshot per editor change or cursor transform. Compute desktop pan from the unshifted caret and stage. Apply it once to the column content and invert it for input. Keep popup bounds stable. Use session zero for disable. Keep missing context distinct from empty text. Drop queued edits if the active editor changed.
- Deliver ordinary clipboard offers to keyboard focus. After focus moves, allow one copy with the sender's last focused press serial if the selection generation still matches. Ordinary clears and primary selection writes require focus. Isolate primary selection from Android. Hide primary and data-control globals from Box64. Gate data control on explicit opt-in.
- Keep the native diagnostic ring available without loading the bridge. Retain the 16 KB ELF alignment and zero static EGL, GLES and Vulkan dependencies.

## Verification

`make test-jni` runs real libwayland clients, lifecycle and cross-client input tests, desktop, WM IPC, GPU and log checks. `make test-wl-client` exercises real clients against the Android lifecycle and mock GPU.

`make test-wlcs` compares stock WLCS 1.8.1 against the reviewed case inventory in `app/test/wlcs/`. Keep initial configure and remap checks intact. Record a case that unmodified wlroots fails as an expected failure instead of changing wlroots. The test WM handles interactive move and resize. Rootless interaction belongs to Android. Keep modified clients diagnostic only.
