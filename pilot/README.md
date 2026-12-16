# Agent Pilot (`org.gbos.pilot` + `PilotWorkspaceDaemon` + `pilot`)

GooglebookOS（Android 17 Desktop）高精度、零干扰桌面与软件操控套件：

1. **`android/` (`org.gbos.pilot`, v2.1)**：仅 ~33 KB 原生多屏无障碍服务 APK，本地回环 `127.0.0.1:7689`。
   - `getWindowsOnAllDisplays()` 15ms 级跨屏多窗口编号控件树；
   - **精确匹配优先**的节点检索（`--desc`/`--id`/`--contains`/`--hint` 优先匹配完全一致的按钮，避免被底层长文案卡片误触）+ 智能爬父节点 `ACTION_CLICK` + 按 `displayId` 派发手势兜底；
   - 原生 `ACTION_SET_TEXT` UTF-8 中文直填 + `ClipboardManager` 粘贴自动还原；
   - 原生多屏 `tap` / `swipe` 与多点二次贝塞尔平滑曲线 `stroke` 手势；
   - 事件驱动 `wait` 与最近 Toast/窗口事件捕获。
2. **`workspace/` (`PilotWorkspaceDaemon`, v2.2)**：仅 ~27 KB 无依赖 DEX，本地回环 `127.0.0.1:7691`。
   - 创建带 `OWN_FOCUS | STEAL_TOP_FOCUS_DISABLED | OWN_DISPLAY_GROUP | TRUSTED | SUPPORTS_TOUCH` 标志的隐形副屏；
   - 默认无状态栏、无任务栏、无启动器，纯满画幅应用工作区；
   - `ImageReader` 显存直出抓帧（按 `frameCount` 零 CPU 缓存）+ 极简实时监工 HTML 页；
   - **原生 `POST /input` 毫秒级直注引擎**（`InputManagerGlobal.injectInputEvent`）：支持真压感手写笔（`TOOL_TYPE_STYLUS` 含压力 `0.05~1.0`、倾角 `AXIS_TILT`、悬停与自动笔锋）与真桌面鼠标（`TOOL_TYPE_MOUSE` 含左右中键按下拖动、悬停、滚轮与 `Ctrl`/`Shift`/`Alt` 并发修饰键）。
3. **`cli/pilot.py` (`pilot` / `desk-ctl`)**：统一总控 CLI。
   - 后台工作区：`pilot ws start|status|watch|snap|clear|stop`；
   - 压感笔与桌面键鼠：`pilot stylus stroke|tap|hover --bg`、`pilot mouse click|drag|hover|rclick|wheel|swipe|stroke [--button ...] [--meta ctrl+shift] --bg`；
   - 传送门与免 UI 直调：`pilot routes <app>`、`pilot go <uri|shortcut|pkg/Activity> --bg`、`pilot share <app> --bg`、`pilot fn list|state|call|enable|disable`；
   - 系统通知与硬件直控：`pilot notify list|post|dnd|snooze`、`pilot sys brightness|night|saturation|display-mode|device-state|status-icons`；
   - 后台语义操控：`pilot open/tree/click/type/scroll/wait/som/key --bg`；
   - 主屏排布与跨屏窗口控制：`pilot windows/focus/tile/resize/snap/desk/layout`、`pilot win move|unlock-resize|reset-bounds|fullscreen|split-swap|split-exit`。
