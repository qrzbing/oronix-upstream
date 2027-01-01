[← README](../README.md) | English | [简体中文](zh-CN/desktop-and-casting.md)

# Desktop, External Display & `scrcpy` Virtual Display

Oronix includes a built-in pure-C Wayland compositor, on-demand rootless X11 (`Xwayland`), audio/gamepad/portal bridges, external display projection with Graphics Tablet Mode, pluggable external Linux Desktop Window Managers (`oronix-wm-v1`), and built-in refinements for streaming to a PC with `scrcpy --new-display`.

---

## Display Modes at a Glance

| Mode | Best For | Multi-Window Model | Audio & Input |
| :--- | :--- | :--- | :--- |
| **On-Device Multi-Window** | Everyday use on phones, tablets, foldables, and Samsung DeX / Android Desktop | Each Linux top-level window maps 1:1 to a native Android multitasking window (split-screen, freeform, recents) | Local Android AAudio; touch, stylus, relative trackpad, captured mouse, physical keyboard, IME, virtual gamepads |
| **External Display Projection** | Connecting a phone or stylus tablet to a USB-C DP Alt Mode / HDMI monitor or Miracast TV | Single-window `ASurfaceControl` external-display projection with floating 4-edge glass Dock, All Apps Start Menu, and `Alt+Tab` cycling (auto-yields to DeX / Android Desktop) | Local Android audio routing; phone acts as a pure-black OLED Touchpad Companion, ExpressKeys rail, or **Graphics Tablet**, plus captured mouse & direct keyboard |
| **External Linux Desktop WM (`oronix-wm-v1`)** | Full multi-window Linux desktop inside a single Android surface on tablets, external displays, or virtual displays | Any `.desktop` entry tagged `X-Oronix-Desktop-WM=true` (e.g., `oronix-wm-niri` or custom user WM packages) launches `DesktopHostActivity` to manage all windows of that instance | Shared native AAudio, zero-copy desktop compositor sink, dual-sibling hardware cursor, IME, KeyBridge shortcuts, clipboard, drag-and-drop, and gamepads |
| **PC Streaming (`scrcpy --new-display`)** | Using Linux apps or a full Linux Desktop WM from a PC over USB or Wi-Fi ADB | 1 large virtual display hosting a full Desktop WM (recommended), or 2–3 concurrent `--new-display` windows for individual rootless apps | PC hardware-accelerated video + Opus playback audio (`--audio-source=playback`); UHID keyboard, mouse, and gamepad passthrough (or SDK mouse on Android 10–14) |

---

## Native Wayland & Rootless X11 Windows

### 1:1 Android Multitasking Windows

Oronix's shared Wayland compositor maps every Linux top-level window 1:1 to an Android multitasking window, supporting:

- **Android split-screen & freeform windows**, **Multi-Resume foreground stacking** (without spurious background-launch notifications), **secondary-display targeting**, **desktop/XR wide layouts** (with pointer/ray hover), and standard Android Recents.
- **Per-window viewport and virtual resolution** support centered `1:1`, aspect-fit and client-chosen sizes. Save a default per app or switch in **Running Tasks**. In `client` and `client@fit` modes, resizable windows can still request maximization or fullscreen on the available canvas.
- **Per-app display & launch overrides**: long-press any app card inside an instance to customize DPI scaling, window size & virtual resolution, orientation, cursor panning & automatic keyboard opening, Back action, launch recipe, arguments, and environment variables.

### On-Demand Rootless X11

Legacy X11 applications automatically launch rootless `Xwayland` via `xwayland-satellite`, complete with:

- **X11 Unicode / CJK IME** input from Android soft or hardware keyboards.
- **Android → X11 `XDND` drag-and-drop** for dragging files, images, and text into X11 apps such as WPS Office.

For the full list of implemented Wayland protocols, see [Architecture](./architecture.md).

---

## Input, Clipboard & Drag-and-Drop

### Touch, Virtual Trackpad & Captured Mouse

- **Direct touch & hardware cursor**: Default direct touch with touch-to-pointer fallback for desktop apps that do not handle touch directly, plus hardware-composited cursors, pipelined 120/144 Hz `dmabuf` presentation, and per-display peak refresh-rate requests (including Android 15+ / API 35+ ARR high-Hz voting).
- **Relative Trackpad mode** (**Settings → Touch & Trackpad**, opt-in): Turns the entire screen (including letterbox bars) into a laptop-style touchpad with physical-millimeter acceleration, 1-finger move/tap/double-tap-drag, 2-finger tap right-click, 2-finger scroll and pinch (with automatic `Ctrl+Wheel` fallback for apps without native pinch gesture support), and safe 3-finger tap middle-click (plus an optional 3-finger drag middle-click toggle).
- **Captured physical mouse**: Uses Android pointer capture for 1:1 raw relative deltas in 3D apps and games. Press **`Ctrl+Alt+G`** (customizable) at any time to release pointer capture.
- **Desktop peripherals**: Supports mouse side back/forward buttons and full numpad input (`NumLock`).

### Stylus & Pen Support

- Native **pressure**, **tilt**, **hover distance**, and **barrel buttons**, with hardware tablet cursor support and automatic pointer fallback.
- **Hardened palm rejection** with **2-finger pinch breakout**, so you can rest your palm while still pinching to zoom.
- **Pen / eraser switching** supporting standard tail eraser buttons as well as **OPPO / OnePlus Pencil double-tap**.

### IME, Keyboard Shortcuts, Modifier Rail, HUD & Back Navigation

- **Wayland CJK / Unicode IME**. Rootless windows and the Niri desktop pan by default to reveal the text cursor without resizing Linux windows. Long-press an app card to control panning and automatic keyboard opening independently. See [Keyboard and IME](keyboard-and-ime.md).
- **Hardware Keyboard & Shortcuts** (**Settings → Hardware Keyboard & Shortcuts**, zero extra permissions):
  - Choose local **Physical Keyboard Input (Local / Desktop / XR)** mode (**Android IME Bridge (Default)** vs. **Direct Passthrough (Desktop / XR)**), and under **Android IME Bridge** optionally enable the single-screen **Android IME Window with Physical Keyboard** policy (**Hidden (Default)** / **Floating Button (Manual On-Demand)** / **Auto-Follow Text Input (Candidate Bar)**) so IMEs with compact hardware candidate bars (e.g., Gboard) can display candidates without blind typing.
  - Customize **Unlock Pointer** (default `Ctrl+Alt+G`), **Cycle External Windows** (default `Alt+Tab`, with `Shift` reverse cycling and safe presets such as ``Alt+` `` / `Ctrl+Alt+Tab`), **Toggle Start Menu** (default `Ctrl+Alt+Space`), and **Toggle Android IME** (default disabled; presets `Ctrl+Alt+K` / `I` / `O`) live across all open windows and external displays.
  - Remap 5 physical key slots (`CapsLock` → `Esc`/`Left Ctrl`/`Left Super`/disabled, `Right Alt` → `Left Super`/`Right Ctrl`/`Esc`, `Right Ctrl` → `Left Super`/`Right Alt`, `Esc` → `CapsLock`/`` ` ``, `` ` `` → `Esc`) before host shortcuts evaluate, with automatic `CapsLock` lock-bit handling and per-side modifier separation.
  - Built-in chord recorder detects OS/OEM shortcut hijacking in real time and offers one-tap safe preset chips; `onKeyPreIme()` recovers chords and remapped keys from Android IMEs without breaking CJK composition.
  - **Optional Oronix KeyBridge Companion APK (`today.honkai.oronix.keybridge`)**: Separate `~42 KB` (release), zero-permission (zero `INTERNET`, `canRetrieveWindowContent="false"`) companion APK ([`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard)) that reclaims OS-hijacked `Super/Win`, `Alt+Tab`, `Alt+F4`, and opt-in `Esc`/`Ctrl+Space` without adding Accessibility permission to the main APK.
- **Floating Modifier & MMB Rail + Soft-Keyboard Shortcut Routing** (**Settings → Touch & Trackpad**, off by default): Collapsible left- or right-edge pill providing `Ctrl`, `Shift`, `Alt`, `MMB` (with Blender Continuous Grab support), `Esc`, `Undo`, and a quick `Pad` toggle (tap = one-shot, hold = chord, long-press or double-tap = lock). Active `Ctrl`/`Alt`/`Super` also routes soft-keyboard text edits and `Backspace`/`Delete` (including line-start and Emoji surrogate pairs) as Linux evdev shortcuts across Wayland and X11 windows without breaking normal CJK/Shift typing. See [Keyboard, IME, Shortcuts & KeyBridge](./keyboard-and-ime.md) for the full guide.
- **Performance HUD** (**Settings → Performance HUD**, off by default): Optional touch-passthrough capsule showing live GPU rendering mode and FPS.
- **Configurable Back Navigation** (**Settings → Window Back Action**, overridable per app): Always dismisses open popup menus first, then triggers your chosen action — **`Esc` (default)**, `XF86Back`, move window to background, double-back close, or ignore (prevents accidental edge swipes while drawing or gaming).

### Clipboard & Drag-and-Drop

- **Bidirectional clipboard** syncs plain UTF-8 text (up to **1 MiB**) and raster images (up to **16 MiB**) between Android and Linux. The app with keyboard focus receives clipboard offers. After you switch apps, the previous app can finish one copy triggered by its last key press, mouse press or touch if the clipboard is unchanged.
- **Linux middle-click primary selection**: Works across Linux Wayland apps while staying strictly isolated from Android's system clipboard (and disabled for Box64 clients).
- **Android → Linux drag-and-drop**: Drag files, images, or text from Android apps in split-screen or freeform mode directly into Wayland and X11 Linux windows.
- **CLI clipboard (`wl-copy` / `wl-paste`)**: Disabled by default to prevent unfocused background processes from snooping your clipboard (opt in under **Settings → Rendering & Compatibility**; see [Security & Limitations](./security-and-limitations.md)).

---

## Audio, Virtual Gamepads & Desktop Portals

### Audio (PulseAudio → AAudio)

- Built-in PulseAudio TCP bridge feeding low-latency Android **AAudio** playback (down to **18–25 ms** on hardware MMAP streams, with safe latency floors for FastMixer and Bluetooth A2DP), automatic native sample-rate resampling, automatic stream reopen across output route switches, and ALSA-to-PulseAudio routing for ALSA-only apps.
- **3-state Audio Focus policies** (**Settings → Audio & Microphone**):
  - **Standard (Default)**: Soft-mutes on focus loss or calls, ducks on short notifications, and restores automatically.
  - **Duck Only (Never Mute)**: Lowers volume when other apps play or calls arrive; never mutes on focus loss.
  - **Ignore Audio Focus**: Mixes Linux audio freely with Android music or podcasts.
- **Headphone-unplug protection**: Disconnecting wired or Bluetooth headphones automatically soft-ramps Linux audio to mute without pausing guest playback clocks, and displays a one-tap **Restore Audio** notification.
- **Opt-in Microphone Capture (`oronix-source`)**: Disabled by default under **Settings → Audio & Microphone** (requires runtime `RECORD_AUDIO` permission). Fans out a single shared Android **AAudio** input stream across concurrent Linux recorders with anti-aliased resampling, incremental `peak_detect` metering, live PulseAudio hot-plug events, 3 selectable Android HAL presets (**Voice Communication**, **Standard Recording**, **Unprocessed/Raw**), live recording status in the service notification, and a one-tap **Disable Mic** kill-switch.

### Virtual Gamepad Bridge

- Exposes up to **16 connected USB, Bluetooth, or built-in handheld Android gamepads** into Linux guests as standard `/dev/input/event*` devices with live hotplug events, automatically filtering out OEM kernel `/dev/uinput` virtual injectors (such as `uinput-xiaomi`), touchscreen/alphabetic omni-injectors, and BLE HID keyboards while preserving non-rumble controllers and DualSense touchpads.
- Supports **Android 12+ dual-motor haptic rumble feedback** (single-motor fallback on Android 10–11), with deadzone, layout, and controller test controls under **Settings → Gamepad**.

### Portals & Android File Access

- Runs an on-demand `dbus-daemon` and minimal `xdg-desktop-portal` providing:
  - **`OpenURI` & `OpenFile`**: Opens links (`http`, `https`, `mailto`, `tel`) and zero-permission local home files (`file://` / `xdg-open`) in Android apps.
  - **`FileChooser` (Linux-native first)**: GTK, Qt, and Electron apps use their built-in Linux file dialogs by default, while pure-portal apps such as Zed launch in-container `zenity` or `kdialog` Wayland dialogs returning direct container paths. An opt-in **Android File Picker (SAF)** mode for opening files is also available under **Settings → File Dialogs**; saving and folder selection always use a Linux dialog (automatically preferring Linux native while projecting to an external display).
  - **`Settings`**: Syncs Android light/dark appearance preferences to Linux apps.
- **Android Files integration**: A built-in zero-permission document provider exposes each instance's home directory in Android's Files app and system pickers, enforcing symlink-escape checks and excluding `.ssh`.

---

## External Display Projection & Graphics Tablet Mode

Connect a **USB-C DisplayPort Alt Mode / HDMI** monitor or **Miracast** wireless presentation display and configure behavior under **Settings → External Display**:

- **Single-window `ASurfaceControl` projection**: Renders Linux windows directly on the external monitor at its native refresh rate with independent external display VSync, live resolution/scaling updates, automatic **`4K → 1080p Fit`** HWC scaling (plus **Native 1×**, **Native 2× (HiDPI)**, **1080p Fit**, and **720p Fit** presets), and seamless unplug handback to your phone screen.
- **DeX & Android Desktop cooperation**: Auto-yields to Samsung DeX and Android 15–16 native desktop mode by default, controlled by a 3-state mode preference (**Auto (Recommended)**, **Force Oronix Projection**, or **Native Multi-Window Desktop**). Virtual displays created by `scrcpy` are automatically ignored by auto-projection so PC streaming never conflicts with external monitor mode.
- **Pure-black OLED Touchpad Companion**: Your phone acts as a full-screen OLED touchpad (with **Default OLED Dim Mode** to reduce burn-in), a landscape **left/right mirrorable vertical ExpressKeys rail**, and a **`Shift` / `Ctrl` / `Alt` / `Super` / `MMB`** modifier bar. Plugging in a physical mouse drives the external display's hardware cursor directly.
- **Graphics Tablet Mode** (for stylus tablets & pen-enabled phones):
  - **Hybrid** (finger trackpad + absolute stylus with palm rejection) or **Pen Only** lock (blocks single-finger and palm touches while keeping 2-finger zoom and pan).
  - **Aspect-ratio-locked active-area framing** so circles never stretch, **`100%` / `75%` / `50%`** active area scaling, **left-handed 180° flip**, and app-following tablet cursor or always-reticle hardware cursor modes.
- **External desktop controls**:
  - **4-edge macOS-style floating glass Dock** with an **All Apps** Start Menu launcher — toggleable via **`Ctrl+Alt+Space`** (customizable, works even with 0 open windows), supporting hardware-keyboard direct typing (including first-character CJK composition without popping the phone soft keyboard), highlighted first match with `Enter` / soft-keyboard Search to launch, and remap-aware `Esc` dismissal — plus a dark long-press menu and customizable **`Alt+Tab`** window cycling.
  - **Direct Passthrough (Desktop / XR)** for physical keyboards (configured under **Settings → Hardware Keyboard & Shortcuts** for single-screen/Desktop/XR and **Settings → External Display** for external displays) so hardware typing never triggers a phone keyboard bar, plus on-demand phone CJK IME that never resizes the external window.
  - Native Linux file dialogs appear directly on the external monitor.

---

## External Linux Desktop Window Managers (`oronix-wm-v1`)

Alongside 1:1 rootless Android windows, any Linux instance can launch an external Linux desktop window manager simply by installing a `.desktop` entry tagged with `X-Oronix-Desktop-WM=true`:

- **App-like launch & zero global toggles**: Regular apps continue opening 1:1 rootless fullscreen by default. Opening a desktop WM app from the instance app list (or a pinned Android home-screen shortcut) launches `DesktopHostActivity` over the per-instance `oronix-wm-v1` binary IPC socket (`/run/user/0/oronix-wm.sock`), hosting all windows of that instance while active and cleanly falling back to rootless mode when closed.
- **Reference WM (`oronix-wm-niri`) & user-customizable desktop packages**: Oronix ships the reference horizontal-scrolling WM [`wm/oronix-wm-niri/`](../wm/oronix-wm-niri/) — install **Niri Desktop (`wm-niri`)** in one tap from **Package Store → Oronix Curated / Recommended** (prebuilt in the packages channel), or pick the **Starter Desktop** or standalone **Niri Desktop Workbench** preset. Advanced users can also package and launch **any custom Linux desktop WM** speaking the `oronix-wm-v1` protocol (`app/jni/wayland/oronix_wm_proto.h`) by providing a `.desktop` entry with `X-Oronix-Desktop-WM=true`.
- **Full native host integration**: Shares Oronix's zero-copy GLES2/AHB desktop compositor sink (`wlgpu_stream.c`), dual-sibling hardware cursor `SurfaceControl`, IME, KeyBridge shortcuts, clipboard, drag-and-drop, modifier rail, and gamepad passthrough.

---

## Streaming to a PC with `scrcpy --new-display`

To stream Oronix Linux apps or a full Linux desktop to a PC over USB or Wi-Fi ADB, pair Oronix with upstream **[`scrcpy`](https://github.com/Genymobile/scrcpy)** using Android's native virtual display (`--new-display`). This keeps zero streaming/encoder complexity inside Oronix while delivering hardware-accelerated H.264/HEVC/AV1 video, low-latency Opus audio, and UHID peripheral passthrough directly from Android.

### Recommended: Single-Window Full Desktop WM Workflow

Launch Oronix inside a dedicated `scrcpy` virtual display and open **Niri Desktop (`oronix-wm-niri`)** — or any custom `X-Oronix-Desktop-WM=true` Linux Desktop WM — inside that window:

```bash
scrcpy --new-display=2560x1440/160 -x --no-vd-system-decorations \
  --keyboard=uhid --mouse=uhid --audio-source=playback \
  --start-app=today.honkai.oronix
```

Key flags and benefits:

- **`-x` / `--flex-display` (`scrcpy v4.0+`)**: Dynamically resizes the Android virtual display whenever you resize or maximize the `scrcpy` window on your PC (on **`scrcpy v5.0+`**, add `--hwdec=auto` for hardware-accelerated PC decoding).
- **`--no-vd-system-decorations`**: Hides Android's virtual-display chrome so your Linux Desktop WM fills the entire PC window cleanly.
- **UHID peripherals & Opus audio**: `--keyboard=uhid --mouse=uhid` (and optional `--gamepad=uhid`) pass keyboard, mouse, and controller input directly to Android as virtual HID devices, while `--audio-source=playback` streams Linux AAudio playback to your PC via Opus.
- **Full custom Desktop WM compatibility**: Because `DesktopHostActivity` renders the entire Linux Desktop WM inside a single Android surface, one `scrcpy` window gives you unlimited tiled/scrolling Linux windows with **any** custom Linux Desktop WM package at single-encoder efficiency.

### Multi-Window `scrcpy` Workflow (2–3 Rootless Apps)

If you prefer separate OS-native windows on your PC desktop for individual rootless Linux apps, you can launch **2–3 concurrent `scrcpy --new-display` windows** and start each app inside its own display:

```bash
# Window 1
scrcpy --new-display=1920x1080/160 -x --no-vd-system-decorations \
  --keyboard=uhid --mouse=uhid --start-app=today.honkai.oronix

# Window 2 (independent virtual display)
scrcpy --new-display=1600x1000/160 -x --no-vd-system-decorations \
  --keyboard=uhid --mouse=uhid --start-app=today.honkai.oronix
```

> [!NOTE]
> **SoC hardware `MediaCodec` slot limits**: Every concurrent `scrcpy --new-display` opens an independent hardware video encoder session on your phone/tablet. Mobile SoCs have strict concurrent `MediaCodec` encoder slot limits and scale memory/thermals with each encoder. When running **more than 3 Linux windows** simultaneously, use **1 large Desktop WM virtual display** instead of spawning many separate `scrcpy` windows.

### Practical Notes & Oronix Virtual-Display Refinements

- **Android 10–14 vs. Android 15+ `--mouse=uhid`**:
  - On **Android 15+**, `--mouse=uhid` works directly on `scrcpy --new-display` virtual displays.
  - On **Android 10–14**, UHID mouse routing to virtual displays is not supported by the OS — omit `--mouse=uhid` so `scrcpy` falls back to its default SDK mouse injection.
  - On **Xiaomi HyperOS / MIUI**, enable **USB debugging (Security settings)** in Developer Options if SDK input injection is blocked, and verify virtual-display / permission prompts if `--new-display` fails to initialize.
- **Chinese / CJK IME**:
  - With `--keyboard=uhid`, input goes through Linux as a physical keyboard — use an in-container Linux IME such as **`fcitx5`** inside your Desktop WM or Linux session for native CJK composition, or set **Physical Keyboard Input** to **Android IME Bridge** / use Android's IME if you prefer host Android input methods.
- **Built-in Oronix virtual-display refinements**:
  - **Caller-display launch pinning (`setLaunchDisplayId`)**: When you open `DesktopHostActivity`, a rootless Linux app, or the built-in terminal from Oronix running on a `scrcpy` virtual display, Oronix pins the launched Activity to the caller's display ID so windows open right inside the virtual display instead of jumping back to your phone screen.
  - **Automatic `"scrcpy"` virtual-display guard**: Oronix's External Display monitor automatically ignores virtual displays named `"scrcpy"`, preventing External Display auto-projection and the OLED Touchpad Companion from hijacking an active `scrcpy` session.
