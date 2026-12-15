# Agent Pilot (`org.gbos.pilot` + `PilotWorkspaceDaemon` + `pilot`)

GooglebookOS（Android 17 Desktop）高精度、零干扰桌面与软件操控套件：

1. **`android/` (`org.gbos.pilot`)**：仅 ~33 KB 原生多屏无障碍服务 APK，本地回环 `127.0.0.1:7689`。
   - `getWindowsOnAllDisplays()` 15ms 级跨屏多窗口编号控件树；
   - 智能爬父节点 `ACTION_CLICK` + 按 `displayId` 派发手势兜底；
   - 原生 `ACTION_SET_TEXT` UTF-8 中文直填 + `ClipboardManager` 粘贴自动还原；
   - 事件驱动 `wait` 与最近 Toast/窗口事件捕获。
2. **`workspace/` (`PilotWorkspaceDaemon`)**：仅 ~17 KB 无依赖 DEX，本地回环 `127.0.0.1:7691`。
   - 创建带 `OWN_FOCUS | STEAL_TOP_FOCUS_DISABLED | OWN_DISPLAY_GROUP | TRUSTED | SUPPORTS_TOUCH` 标志的隐形副屏；
   - 默认无状态栏、无任务栏、无启动器，纯满画幅应用工作区；
   - `ImageReader` 显存直出抓帧（按 `frameCount` 零 CPU 缓存）+ 极简实时监工 HTML 页。
3. **`cli/pilot.py` (`pilot` / `desk-ctl`)**：统一总控 CLI。
   - 后台工作区：`pilot ws start|status|watch|snap|clear|stop`；
   - 传送门直达：`pilot routes <app>`、`pilot go <uri|shortcut|pkg/Activity> --bg`、`pilot share <app> --bg`、`pilot fn list|call`；
   - 后台语义操控：`pilot open/tree/click/type/scroll/wait/som/key --bg`；
   - 主屏排布：`pilot windows/focus/tile/resize/snap/desk/layout`。
