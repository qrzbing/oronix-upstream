<!-- owns: app/java/today/honkai/oronix/input/ -->
<!-- tests: make test-java && make test-jni -->

# Input, IME, Shortcuts & KeyBridge

## Input boundary

`app/java/today/honkai/oronix/input/` translates Android touch, trackpad, captured mouse, stylus pressure/tilt, keyboard and modifier rail events. Trace focus and device changes through the window or phone controller to `WaylandServer` and the Wayland seat, or to X11 IME. Keep decisions host-testable and independent of `store/`.

- Keep physical keyboard mode, shortcuts, remapping and KeyBridge in `SECTION_KEYBINDINGS`. The display host resolves per-app Pan or Overlay before the global default (Pan). Migrate legacy Resize to Pan. Keep automatic keyboard opening independent. Ignore OEM `uinput*` virtual devices consistently with gamepad filtering.
- `localHwKbdImeWindow` applies only to single-screen `android_ime` with hardware keyboard. Preserve config bundle round trips. Direct mode bypasses it.
- Default `off` hides the IME window. `manual` offers a draggable toggle. `auto` follows committed editors for candidates. Keep X11 and non-text-input windows accessible manually.
- Each host owns an `ImeState` with three groups: guest target, keyboard policy, user intent. Derive the level (`DIRECT`, `BRIDGE`, `SHOW`) from them and never store it. Only `syncPlatform()` in the controller calls Android, and only while the window has focus. Guest focus ends in `onPause`, not on window focus loss. One `WaylandInputConnection` serves a whole binding: Android calls `onCreateInputConnection` several times and drops some answers without closing them.
- Holding the floating button opens `ImeActionMenu`, a view inside the host window so the guest field keeps focus.
- `ImeDebugHud` exists only while `wayland_ime_debug_hud` is on. Report new diagnostics through the controller's `trace()`.
- `TOGGLE_IME` works in rootless, desktop and phone touchpad hosts. Default disabled, presets Ctrl+Alt+K/I/O. Preserve v1 delta-encoded bindings.

## Composition and key ownership

- Apply `onKeyPreIme()` policy to Wayland, trackpad and start-menu search. Respect CJK composing state. Pair intercepted key downs with their ups (16 slots) so the app never receives orphan releases.
- On start-menu open save capture state and clear Wayland focus to release opening-chord modifiers. With hardware keyboards pre-focus search with `setShowSoftInputOnFocus(false)` so the first CJK character composes. Restore focus and virtual modifiers on close.
- Route composing, commit deltas and delete shortcuts in local and touchpad hosts for `zwp_text_input_v3` and manual/X11 IME. Intercept composition only under non-Shift virtual modifiers. Remove automatic A–Z Shift there so Ctrl+C does not become Ctrl+Shift+C.
- Handle `deleteSurroundingTextInCodePoints` before UTF-16 conversion to protect line starts and surrogate pairs. Keep plain text separate from shortcut dispatch and preserve FIFO order while X11 IME is busy.
- Record non-modifier actions during a hold to distinguish sticky taps. Defer restart during batch edits and flush when virtual modifiers clear. Reconcile Android View and Binder modifier state with sequence watermarks and effective depressed keys in both dispatch and shortcut recording.

## KeyBridge trust and IPC v1

`app/java/today/honkai/oronix/input/KeyBridgeProtocol.java` defines the frozen contract with `today.honkai.oronix.keybridge` (versionCode ≥27). Keep Accessibility in the separate, same-cert, zero-permission companion UID with no INTERNET and `canRetrieveWindowContent=false`. The main Manifest and APK may query the package but cannot declare `BIND_ACCESSIBILITY_SERVICE` or `AccessibilityService`.

- Verify both peers **before reading Parcel bytes**. Require a single-package UID, `checkSignatures` and symmetric SHA-256 comparison with `MessageDigest.isEqual` under cleared calling identity.
- The companion enforces `maxAllowedScope` (default `SCOPE_SHORTCUTS`). Reject lockscreen, screen-off and invalid window IDs. Allow `SCOPE_ALL` only fullscreen and downgrade in multi-window. Keep the leaf lock clear of Binder and framework calls.
- Run synchronous registration and status queries off the UI thread. Enforce monotonic key sequence and reject events older than the active host attachment. Send 60-byte primitive key payloads with `FLAG_ONEWAY`.
- Validate at most eight custom rules and keycodes ≤1024. Preserve 32-slot stuck-key protection and clean up on Binder death, unbind and destroy.
- Never intercept the 27 permanent system keys. These include HOME, BACK, CALL, ENDCALL, `VOLUME_*`, POWER, CAMERA, HEADSETHOOK, playback controls, MUTE, APP_SWITCH, ASSIST, `BRIGHTNESS_*`, SLEEP, WAKEUP, VOICE_ASSIST and ALL_APPS.

## Known Debt (Do Not Imitate)

The 250 ms locked-modifier `restartInput` debounce coordinates competing edits. If composition races recur, put edit, flush and restart transitions under one owner and test their order.

## Verification

```bash
# Pure-JVM input/IME/KeyBridge tests + zero-Android and Manifest hygiene checks
make test-java

# Real client focus and modifier routing plus upstream input conformance
make build/wl_callback_order_test && ./build/wl_callback_order_test
make test-wlcs
```

Run `make check-sync` in `Era-Nova/oronix-keyboard` for the vendored IPC contract. See `docs/keyboard-and-ime.md`.
