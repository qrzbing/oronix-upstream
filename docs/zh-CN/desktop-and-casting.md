[← README](../../README_zh.md) | [English](../desktop-and-casting.md) | 简体中文

# 桌面窗口、外接显示器与 `scrcpy` 虚拟屏串流

Oronix 内置纯 C 实现的 Wayland 合成器、按需启动的无根 X11（`Xwayland`）、音频/手柄/Portal 桥接层、带数位板模式的外接显示器投屏、可插拔外部 Linux 桌面窗口管理器（`oronix-wm-v1`），并针对通过 `scrcpy --new-display` 虚拟屏向电脑串流做了专项适配。

---

## 显示模式一览

| 模式 | 适用场景 | 多窗口模型 | 音频与输入 |
| :--- | :--- | :--- | :--- |
| **本机多窗口** | 手机、平板、折叠屏以及三星 DeX / Android 桌面模式的日常使用 | 每个 Linux 顶层窗口 1:1 映射为原生 Android 多任务窗口（分屏、浮窗、最近任务） | 本地 Android AAudio；触控、手写笔、相对触控板、鼠标捕获、实体键盘、输入法、虚拟手柄 |
| **外接显示器投屏** | 手机或手写笔平板通过 USB-C DP Alt Mode / HDMI 或 Miracast 连接显示器或电视 | 单窗口 `ASurfaceControl` 外屏投屏，配备四边可选悬浮毛玻璃停靠栏（Dock）、「全部应用」启动菜单与 `Alt+Tab` 切换（自动退让 DeX / Android 桌面模式） | 本地 Android 音频输出；手机化身为纯黑 OLED 触控板伴侣、ExpressKeys 快捷条或**数位板**，支持鼠标捕获与实体键盘直通 |
| **外部 Linux 桌面 WM（`oronix-wm-v1`）** | 在平板、外接显示器或虚拟屏上的单一 Android 画面内运行完整多窗 Linux 桌面 | 任意标记 `X-Oronix-Desktop-WM=true` 的 `.desktop` 应用（如 `oronix-wm-niri` 或用户自定桌面包）拉起 `DesktopHostActivity` 统一托管该实例全部窗口 | 共享本地 AAudio、零拷贝桌面合成槽位、独立硬件光标、中文输入法、KeyBridge 快捷键、剪贴板、拖放与手柄 |
| **电脑串流（`scrcpy --new-display`）** | 通过 USB 或 Wi-Fi ADB 将 Linux 应用或完整 Linux 桌面串流到电脑 | 推荐 1 个大虚拟屏承载完整桌面 WM；也支持 2–3 个并发 `--new-display` 窗口运行独立无根应用 | 电脑端硬件解码视频 + Opus 音频回传（`--audio-source=playback`）；UHID 键盘、鼠标与手柄直通（Android 10–14 回退 SDK 鼠标） |

---

## 原生 Wayland 与无根 X11 窗口

### 1:1 Android 多任务窗口

Oronix 共享 Wayland 合成器将每个 Linux 顶层窗口 1:1 映射为独立的 Android 多任务窗口，支持：

- **Android 分屏与自由浮窗**、**Multi-Resume 前台多窗焦点栈**（避免误触发后台启动通知）、**指定副屏启动**、**桌面/XR 宽屏布局**（支持指针与射线悬停），以及标准 Android 最近任务卡片。
- **每窗口视口与虚拟分辨率**支持 `1:1` 居中、等比缩放和客户端自定尺寸。可按应用保存，也可在**运行中任务**中切换。在 `client` 和 `client@fit` 模式下，可调整大小的窗口仍能请求最大化或全屏，使用当前可用画布。
- **按应用定制显示与启动项**：在实例内长按任意应用卡片，即可单独覆盖 DPI 缩放、窗口大小与虚拟分辨率、横竖屏方向、软键盘自动避让与自动弹出、返回键行为、启动配方、附加参数及环境变量。

### 按需启动无根 X11

传统 X11 应用会通过 `xwayland-satellite` 按需自动拉起无根 `Xwayland`，并配套提供：

- **X11 Unicode / 中文输入法**：支持通过 Android 软键盘或实体键盘配合系统输入法向 X11 窗口输入中文。
- **Android → X11 `XDND` 拖放**：支持从 Android 端将文件、图片与文本直接拖入 WPS Office 等 X11 应用。

完整的 Wayland 协议实现清单请参阅 [系统架构](./architecture.md)。

---

## 输入、剪贴板与拖放

### 触控、虚拟触控板与鼠标捕获

- **直接触控与硬件光标**：默认采用直接触控（对不支持触控的桌面应用自动回退为指针事件），并支持硬件图层合成光标、120/144 Hz 流水线 `dmabuf` 呈现与按显示设备请求峰值刷新率（含 Android 15+ / API 35+ ARR 高刷投票）。
- **相对触控板模式**（**设置 → 触控与触控板**，可选开启）：将整块屏幕（包含黑边留白区）变为笔记本式触控板，具备物理毫米级速度加速、单指移动/轻触/双击拖动、双指轻触右键、双指滚动与捏合缩放（对不支持原生捏合手势的应用自动回退为 `Ctrl+滚轮`），以及安全的三指轻触中键（另提供可选的三指拖动中键开关）。
- **实体鼠标捕获**：通过 Android 指针捕获为 3D 软件与游戏提供 1:1 原始相对位移增量。随时按 **`Ctrl+Alt+G`**（可自定义）即可强制释放指针捕获。
- **桌面外设支持**：支持鼠标前进/后退侧键以及完整的小键盘输入（含 `NumLock` 同步）。

### 手写笔支持

- 原生传递**压感**、**倾角**、**悬停距离**与**笔身按键**，支持硬件笔尖光标并自动向未适配应用回退指针事件。
- **强化防误触**搭配**双指捏合破窗**：手掌自然搭在屏幕上书写绘画时，仍可随时双指捏合缩放画布。
- **笔 / 橡皮切换**：兼容标准笔尾橡皮键以及 **OPPO / 一加手写笔笔身双击**切换。

### 输入法、快捷键与改键、悬浮修饰条、性能浮窗与返回导航

- **Wayland 中文 / Unicode 输入法**。无根窗口和 Niri 桌面默认按需上移画面露出光标，保持 Linux 窗口尺寸稳定。长按应用卡片可分别设置软键盘自动避让和自动弹出。详见[键盘与输入法](keyboard-and-ime.md)。
- **实体键盘与快捷键**（**设置 → 实体键盘与快捷键**，零额外权限）：
  - 配置本机 **实体键盘输入（单屏 / 桌面 / XR）** 模式（**安卓输入法桥接（默认）** 或 **实体键盘直通（桌面 / XR）**）；选择 **安卓输入法桥接** 时，可按需开启单屏 **实体键盘安卓输入法窗口**（**隐藏（默认）** / **保留悬浮按钮（按需手动唤起）** / **自动跟随输入框（候选条）**），适配 Gboard 等精简实体键盘候选条输入法。
  - 即时自定义 **解锁指针**（默认 `Ctrl+Alt+G`）、**切换外屏窗口**（默认 `Alt+Tab`，支持 `Shift` 反向切换及 ``Alt+` `` / `Ctrl+Alt+Tab` 免拦截预设）、**开关开始菜单**（默认 `Ctrl+Alt+Space`）与 **开关安卓输入法**（默认禁用，预设 `Ctrl+Alt+K` / `I` / `O`），修改立即可用于全部已开窗口与外接屏。
  - 支持 5 槽位实体键→Linux evdev 重映射（`CapsLock` → `Esc`/`Left Ctrl`/`Left Super`/禁用、`Right Alt` → `Left Super`/`Right Ctrl`/`Esc`、`Right Ctrl` → `Left Super`/`Right Alt`、`Esc` → `CapsLock`/`` ` ``、`` ` `` → `Esc`），重映射优先于宿主快捷键生效，自动处理大写锁定标志位并分离左右修饰键。
  - 内置组合键录制器可实时探测 OEM 系统抢键并引导一键点选安全预设；同时通过 `onKeyPreIme()` 在不干扰中文拼音组字的前提下，免权限抢回被 Android 输入法误吞的组合键与改键。
  - **可选 Oronix KeyBridge 伴生插件（`today.honkai.oronix.keybridge`）**：独立约 `42 KB`（Release）、零权限（无 `INTERNET`、`canRetrieveWindowContent="false"`）伴生 APK（[`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard)），在不给 Oronix 主包引入无障碍权限的前提下，按需从系统层抢回 `Super/Win`、`Alt+Tab`、`Alt+F4` 以及可选的裸 `Esc`/`Ctrl+Space`。
- **悬浮修饰键与中键条 + 软键盘快捷路由**（**设置 → 触控与触控板**，默认关闭）：可停靠在屏幕左/右边缘的可折叠悬浮药丸，展开提供 `Ctrl`、`Shift`、`Alt`、`MMB`（支持 Blender Continuous Grab 连续拖拽）、`Esc`、`撤销` 与快捷 `触控` 开关（点按单次生效、按住组合、长按或双击锁定）；激活 `Ctrl`/`Alt`/`Super` 时，软键盘字符输入与退格删除（含行首与 Emoji 代理对）也会在 Wayland 与 X11 窗口中自动路由为 Linux 快捷键，且不干扰正常中文拼音与粘贴。完整说明请参阅 [键盘、输入法与 KeyBridge](./keyboard-and-ime.md)。
- **性能浮窗**（**设置 → 性能浮窗 (GPU / FPS)**，默认关闭）：可选的触摸穿透悬浮胶囊，实时展示当前 GPU 渲染路径与帧率。
- **可配置返回导航**（**设置 → 窗口返回行为**，支持单应用覆盖）：始终优先关闭当前打开的弹出菜单，之后再执行所选动作——**发送 `Esc`（默认）**、`XF86Back`、退回后台、双击关闭窗口或忽略（避免绘画或游戏时边缘滑动误触）。

### 剪贴板与拖放

- **双向剪贴板**在 Android 与 Linux 之间同步纯 UTF-8 文本（上限 **1 MiB**）与光栅图片（上限 **16 MiB**）。拥有键盘焦点的应用接收剪贴板通知。切换应用后，只要剪贴板内容没有变化，原应用仍可完成由最后一次按键、鼠标按下或触摸触发的一次复制。
- **Linux 中键主选区**：在 Linux Wayland 应用间支持划词中键粘贴，与 Android 系统剪贴板严格隔离，且对 Box64 客户端自动关闭。
- **Android → Linux 拖放**：在分屏或浮窗模式下，可直接将 Android 应用中的文件、图片或文本拖入 Wayland 与 X11 窗口。
- **命令行剪贴板（`wl-copy` / `wl-paste`）**：默认关闭，防止无焦点后台进程静默窃取剪贴板内容（如需开启请前往 **设置 → 渲染与兼容选项**，详见 [安全与已知限制](./security-and-limitations.md)）。

---

## 音频、虚拟手柄与桌面 Portal

### 音频（PulseAudio → AAudio）

- 内置 PulseAudio TCP 音频桥，对接低延迟 Android **AAudio** 播放（硬件 MMAP 流延迟低至 **18–25 ms**，同时为 FastMixer 与蓝牙 A2DP 保留安全延迟下限），支持原生采样率自动重采样、输出设备切换时自动无缝重开流，并配置 ALSA → PulseAudio 路由以兼容纯 ALSA 应用。
- **三态音频焦点策略**（**设置 → 音频与麦克风**）：
  - **标准（默认）**：失焦或来电时平滑静音，短暂提示音时压低音量，焦点恢复后自动还原。
  - **仅压低音量（不静音）**：来电或其他应用播放时压低 Linux 音量，永不因失焦静音。
  - **忽略音频焦点**：不抢占音频焦点，让 Linux 音频与 Android 音乐或播客自由混音。
- **拔耳机防社死保护**：拔出有线耳机或断开蓝牙音频时，自动以软斜坡将 Linux 音频静音（不暂停客体播放时钟），并在通知栏提供一键**恢复音量**操作。
- **可选麦克风采集（`oronix-source`）**：在 **设置 → 音频与麦克风** 中默认关闭（需授予运行时 `RECORD_AUDIO` 权限）。采用单路共享 Android **AAudio** 采集中心向多路并发 Linux 录音流无锁扇出，支持抗混叠下采样、增量式 `peak_detect` 电平表、PulseAudio 实时热插拔事件、3 档 Android HAL 采集模式（**语音通话** / **标准录音** / **原始未处理**），并在服务通知栏实时显示就绪/录音状态与一键**关闭麦克风**熔断。

### 虚拟手柄桥接

- 最多可将 **16 个已连接的 USB、蓝牙或内置掌机 Android 手柄**以标准 `/dev/input/event*` 设备透传给 Linux 客体并支持实时热插拔；自动过滤 OEM 内核 `/dev/uinput` 虚拟注入器（如 `uinput-xiaomi`）、触控/字母全能注入器与蓝牙键盘，同时完整保留无震动手柄与 DualSense 触控板。
- 支持 **Android 12+ 双马达力反馈震动**（Android 10–11 自动回退单马达），可在 **设置 → 游戏手柄** 中配置死区、键位布局并测试手柄震动。

### 桌面 Portal 与 Android 文件访问

- 按需运行 `dbus-daemon` 与精简 `xdg-desktop-portal`，提供以下桌面能力：
  - **`OpenURI` 与 `OpenFile`**：直接调用 Android 应用打开网页链接（`http`、`https`、`mailto`、`tel`）以及实例家目录内的零权限本地文件（`file://` / `xdg-open`）。
  - **`FileChooser`（默认 Linux 原生优先）**：GTK、Qt 与 Electron 应用默认直接使用内置 Linux 文件对话框；Zed 等纯 Portal 应用则调用容器内的 `zenity` 或 `kdialog` 原生 Wayland 对话框并直接返回容器路径。亦可在 **设置 → 文件对话框** 中按需启用仅用于打开文件的 **Android 文件选择器 (SAF)** 模式，保存与选目录始终使用 Linux 对话框（外接显示器投屏时仍自动优先使用 Linux 原生对话框）。
  - **`Settings`**：将 Android 系统的浅色/深色外观设置同步给 Linux 应用。
- **Android 系统「文件」集成**：内置零权限系统文档提供程序，将各实例的家目录直接暴露给 Android「文件」应用与系统选取器，内置符号链接逃逸校验并严格排除 `.ssh`。

---

## 外接显示器投屏与数位板模式

接入 **USB-C DP Alt Mode / HDMI** 显示器或 **Miracast** 无线投屏设备后，可在 **设置 → 外接显示器** 中配置投屏体验：

- **单窗口 `ASurfaceControl` 外屏投屏**：以外接显示器原生刷新率直接渲染 Linux 窗口，配备外屏独立 VSync、实时分辨率/缩放热更新、默认 **`4K → 1080p 适配`** HWC 硬件缩放（并提供 **原生 1×**、**原生 2×（HiDPI）**、**1080p 适配** 与 **720p 适配** 预设），以及拔线后无缝回迁手机屏幕。
- **与 DeX 及 Android 原生桌面模式协作**：默认自动退让三星 DeX 与 Android 15–16 原生桌面模式，可通过三态模式策略（**自动（推荐）**、**强制 Oronix 投屏** 或 **始终原生多窗桌面**）自由控制；`scrcpy` 创建的虚拟显示器会被自动投屏守卫忽略，避免干扰电脑串流。
- **纯黑 OLED 触控板伴侣**：手机化身为全屏纯黑 OLED 触控板（支持**默认开启 OLED 省电暗屏**降低烧屏风险），横屏提供可左右镜像切换的竖向 ExpressKeys 快捷条，以及 `Shift` / `Ctrl` / `Alt` / `Super` / `MMB` 修饰键栏。接入实体鼠标时可直接驱动外接屏硬件光标。
- **数位板模式**（面向手写笔平板与带笔手机）：
  - 支持**混合**（手指相对触控板 + 手写笔绝对数位板与防误触）或**纯数位板**锁定（屏蔽单指与手掌误触，同时保留双指缩放和平移）。
  - **等比例映射区边框**保证画圆绝不变形，提供 **`100%` / `75%` / `50%`** 映射区域缩放、**左手 180° 翻转**，以及跟随应用或始终准星的外屏硬件光标模式。
- **外接桌面操控**：
  - **四边可选的 macOS 风格悬浮毛玻璃停靠栏（Dock）**，集成**全部应用**启动菜单——支持 **`Ctrl+Alt+Space`**（可自定义，空外屏同样可用）一键开关、实体键盘直输搜索（兼顾中文输入法首字不漏拼且不误弹软键盘）、首个匹配项高亮与 `Enter` / 软键盘搜索键一键启动，以及兼容重映射 `Esc` 的防穿透关闭——并配备暗色长按菜单与可自定义的 **`Alt+Tab`** 窗口轮切。
  - **实体键盘直通（桌面 / XR）**（单屏/桌面/XR 在 **设置 → 实体键盘与快捷键** 配置，外接显示器在 **设置 → 外接显示器** 配置），外接键盘打字不会触发手机输入法条；需要时仍可按需唤起手机端中文软键盘，且绝不挤压外屏画面。
  - 原生 Linux 文件对话框直接在外接显示器上弹出。

---

## 外部 Linux 桌面窗口管理器（`oronix-wm-v1`）

除默认的 1:1 无根 Android 独立窗口外，任意 Linux 实例均可通过安装带有 `X-Oronix-Desktop-WM=true` 的 `.desktop` 应用按需启动完整桌面环境：

- **像普通应用一样启动，零全局开关**：日常点击任何普通应用仍默认 1:1 无根全屏；在实例应用列表（或固定到主屏的快捷方式）中点击桌面应用，即通过按实例隔离的 `oronix-wm-v1` 二进制 IPC 套接字（`/run/user/0/oronix-wm.sock`）拉起 `DesktopHostActivity`，在桌面活跃期间自动接管该实例新窗口，退出后无缝回到无根多窗。
- **内置参考桌面（`oronix-wm-niri`）与用户可定制桌面包**：内置参考横向卷轴桌面 [`wm/oronix-wm-niri/`](../../wm/oronix-wm-niri/)，可在 **软件包商店 → 推荐 / Oronix 特色** 一键安装 **Niri 桌面（`wm-niri`）**（由软件包频道预编译分发），或直接选用 **桌面入门套件** / 独立的 **Niri 卷轴桌面工作台** 预设。进阶用户也可以自行打包并安装**任意实现 `oronix-wm-v1` 协议（`app/jni/wayland/oronix_wm_proto.h`）且带有 `X-Oronix-Desktop-WM=true` 的自定义 Linux 桌面 WM 包**。
- **完整复用宿主原生能力**：共享 Oronix 零拷贝 GLES2/AHB 桌面合成槽位（`wlgpu_stream.c`）、独立硬件光标 `SurfaceControl`、中文输入法、KeyBridge 快捷键、剪贴板、拖放、修饰键条与手柄透传。

---

## 通过 `scrcpy --new-display` 串流到电脑

如需通过 USB 或 Wi-Fi ADB 将 Oronix 中的 Linux 应用或完整桌面串流到电脑，推荐直接使用上游 **[`scrcpy`](https://github.com/Genymobile/scrcpy)** 的 Android 原生虚拟屏模式（`--new-display`）。这种方式让 Oronix 自身保持零编码器负担，同时享受 Android 原生硬件 H.264/HEVC/AV1 编码、低延迟 Opus 音频回传与 UHID 键鼠/手柄透传。

### 推荐方案：单窗口完整桌面 WM 工作流

在独立的 `scrcpy` 虚拟屏中拉起 Oronix，再在其中打开 **Niri 桌面（`oronix-wm-niri`）** 或任意自定义的 `X-Oronix-Desktop-WM=true` Linux 桌面 WM：

```bash
scrcpy --new-display=2560x1440/160 -x --no-vd-system-decorations \
  --keyboard=uhid --mouse=uhid --audio-source=playback \
  --start-app=today.honkai.oronix
```

核心参数与优势：

- **`-x` / `--flex-display`（`scrcpy v4.0+`）**：在电脑上缩放或最大化 `scrcpy` 窗口时，动态调整 Android 虚拟屏分辨率（在 **`scrcpy v5.0+`** 上可额外添加 `--hwdec=auto` 启用电脑端硬件解码）。
- **`--no-vd-system-decorations`**：隐藏 Android 虚拟屏自带的标题栏与导航栏，让 Linux 桌面 WM 干净铺满整个电脑窗口。
- **UHID 外设与 Opus 音频**：`--keyboard=uhid --mouse=uhid`（以及可选的 `--gamepad=uhid`）将电脑键盘、鼠标与手柄直接作为虚拟 HID 外设透传给 Android；`--audio-source=playback` 通过 Opus 将 Linux AAudio 播放音频实时回传至电脑。
- **全面兼容自定义 Linux 桌面 WM**：`DesktopHostActivity` 在单一 Android 画面内承载整个 Linux 桌面 WM，仅需 1 路硬件视频编码即可流畅运行任意自定义 Linux 桌面 WM 与多窗口工作流。

### 多窗口 `scrcpy` 工作流（2–3 个独立无根应用）

如果希望在电脑桌面上将单个无根 Linux 应用作为独立的原生窗口排布，也可以并发启动 **2–3 个 `scrcpy --new-display` 窗口**并在各自虚拟屏中打开不同应用：

```bash
# 窗口 1
scrcpy --new-display=1920x1080/160 -x --no-vd-system-decorations \
  --keyboard=uhid --mouse=uhid --start-app=today.honkai.oronix

# 窗口 2（独立虚拟显示器）
scrcpy --new-display=1600x1000/160 -x --no-vd-system-decorations \
  --keyboard=uhid --mouse=uhid --start-app=today.honkai.oronix
```

> [!NOTE]
> **SoC 硬件 `MediaCodec` 编码槽位上限**：每个并发 `scrcpy --new-display` 都会在手机/平板上占用一路独立的硬件视频编码器。移动端 SoC 的并发 `MediaCodec` 硬件编码器槽位有限，且多路编码会显著增加内存与发热。需要同时运行**超过 3 个 Linux 窗口**时，请优先使用**单个大尺寸桌面 WM 虚拟屏**，而非继续多开 `scrcpy` 进程。

### 实用说明与 Oronix 内置虚拟屏优化

- **Android 10–14 与 Android 15+ 的 `--mouse=uhid` 差异**：
  - 在 **Android 15+** 上，虚拟屏（`--new-display`）可直接配合 `--mouse=uhid` 使用。
  - 在 **Android 10–14** 上，系统不支持在虚拟屏上路由 UHID 鼠标——请去掉 `--mouse=uhid`，让 `scrcpy` 自动回退至默认 SDK 鼠标注入。
  - 在 **小米 HyperOS / MIUI** 上，使用 SDK 键鼠注入时需在开发者选项中开启 **USB 调试（安全设置）**；若虚拟屏无法启动，请一并检查系统的虚拟显示/后台弹出界面权限。
- **中文输入法（IME）**：
  - 使用 `--keyboard=uhid` 时，键盘事件作为物理键盘输入进入 Linux——推荐在桌面 WM 或 Linux 实例内运行 **`fcitx5`** 等客体中文输入法；若习惯使用 Android 系统输入法，也可在 Oronix 中保持 **实体键盘输入 → 安卓输入法桥接** 或改用 Android IME。
- **Oronix 内置虚拟屏专项优化**：
  - **跟随调用方显示器启动（`setLaunchDisplayId`）**：在 `scrcpy` 虚拟屏中的 Oronix 界面内启动 `DesktopHostActivity`、无根 Linux 应用或内置终端时，Oronix 会自动将目标 Activity 绑定到调用方所在的显示器 ID，避免窗口误跳回手机主屏。
  - **自动忽略 `"scrcpy"` 虚拟显示器**：Oronix 外接显示器监控器会自动识别并跳过名称为 `"scrcpy"` 的虚拟显示器，防止外接屏自动投屏与手机 OLED 触控板伴侣抢占正在进行的 `scrcpy` 会话。
