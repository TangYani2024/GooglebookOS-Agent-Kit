---
name: pilot
description: GooglebookOS 独立后台桌面与软件操控插件（pilot / desk-ctl）。支持在无装饰、零抢焦点的独立 Android 17 虚拟工作区中后台操控任意 App，全程不干扰用户主屏；同时支持 15ms 跨屏控件树、原生中文输入、DeepLink/AppFunction 直达、Set-of-Mark 标注图与 WMShell 分屏排版。
---

# `/pilot` — 独立后台桌面与软件操控插件

底层由两套仅监听 `127.0.0.1` 的本机服务协同驱动：
- **多屏无障碍桥接 APK**（`org.gbos.pilot`，`127.0.0.1:7689`，开机自启）：跨屏多窗口控件树（`getWindowsOnAllDisplays`）、语义点击、原生中文直填（`ACTION_SET_TEXT` + 剪贴板还原兜底）、事件驱动等待与 Toast 捕获。
- **离屏虚拟工作区守护进程**（`PilotWorkspaceDaemon`，`127.0.0.1:7691`，单例复用）：基于 Android 17 `VIRTUAL_DISPLAY_FLAG_OWN_FOCUS | STEAL_TOP_FOCUS_DISABLED | TRUSTED | SUPPORTS_TOUCH` 挂载纯净无装饰隐形副屏（默认 `1600x1000 @ 200dpi`，无状态栏/任务栏/副屏启动器，带零空转帧缓存与极简实时监工页）。

## 1. 核心原则与自动清理纪律

- **优先后台无打扰（`--bg`）**：非主屏展示类操作优先加 `--bg` 在后台工作区执行，绝不抢用户主屏鼠标与焦点。
- **彻底完工自动清理（`pilot ws clear`）**：全部目标步骤确认完成并交付、且用户未要求保留画面时，自动执行 `pilot ws clear` 仅移除后台屏上的任务并保留同一块虚拟屏复用（不涨 Display ID，绝不误伤主屏同名 App）。
- **中途遇阻严禁误清**：凡遇到登录、验证码、人机校验、报错、需用户确认敏感操作（付款/删除/发送）或需询问意见时，**严禁执行 `pilot ws clear` 或 `pilot ws stop`**，完整保留当前页面。
- **随时监工**：运行 `pilot ws watch` 推送极简实时监工窗到 Agent Canvas，关窗不影响后台任务。

## 2. 四级操控优先级

1. **网页 / Chrome**：`chrome-ctl`（CDP 直控 DOM）；
2. **原生 `AppFunction`**：`pilot fn list` -> `pilot fn call`（纯 JSON，免开界面）；
3. **传送门直达**：先 `pilot routes <app>` 查捷径，优先 `pilot go <uri|shortcut|pkg/Activity> --bg` 或 `pilot share <app> --title "..." --text "..." --bg` 一步空降；
4. **语义控件树 & 混合视觉**：`pilot tree --bg` + `pilot click/type/scroll/wait --bg`；自绘/游戏界面用 `pilot som --bg -o /tmp/ws_som.png`。

## 3. 常用命令速查

```bash
# 后台独立工作区管理
pilot ws start [--size 1600x1000] [--dpi 200] [--decor]
pilot ws status
pilot ws watch                   # 在 Agent Canvas 打开实时监工小窗
pilot ws snap -o /tmp/ws.png     # 20ms 显存直出快照
pilot ws clear                   # 仅清 App，保留虚拟屏单例复用（推荐）
pilot ws stop                    # 彻底销毁虚拟屏

# 传送门与免 UI 直调
pilot routes <app>               # 自动探查 DeepLink / Action / 公开 Activity / AppFunction
pilot go bluetooth --bg          # 系统设置快捷词直达（wifi/bluetooth/battery/apps/dev/vpn/...）
pilot go "https://..." --bg      # DeepLink 直达后台工作区
pilot share keep --title "标题" --text "正文" --bg
pilot fn list [--pkg com.android.settings]
pilot fn state --pkg com.android.settings --id getBatteryDeviceState
pilot fn call --pkg com.android.settings --id getBatteryDeviceState --params '{}' [--pending-intent-path ...]
pilot fn enable|disable --pkg ... --id ...

# 压感手写笔、桌面键鼠（支持并发修饰键）、通知与系统直控
pilot stylus stroke 300,400:0.15 550,320:0.95 800,420:0.2 --taper --bg
pilot stylus hover|tap 500 500 [--pressure 0.8] [--tilt 0.35] --bg
pilot mouse click|drag|hover|rclick|wheel ... [--button left|right|middle] [--meta ctrl+shift] --bg
pilot mouse swipe 300 400 700 400 --bg
pilot mouse stroke 300,400 450,320 600,420 --bg
pilot notify list [--pkg ...] [--limit 20]
pilot notify post "正文" --title "标题"
pilot notify dnd on|off|priority|alarms
pilot sys brightness [0.0~1.0]
pilot sys night [yes|no|auto]
pilot sys saturation <0~100> [--app <app>]
pilot sys display-mode|device-state|status-icons
pilot win move <app|taskId> [--to-main|--to-bg]
pilot win unlock-resize <app|taskId>
pilot win reset-bounds <app|all>
pilot win fullscreen <app|taskId>
pilot win split-swap|split-exit <app>

# 后台语义操控（零干扰主屏）
pilot open <app> --bg
pilot tree --bg [--app <app>] [-i]
pilot click <编号|文字> --bg [--app <app>] [--text ...] [--contains ...] [--id ...]
pilot type "任意中文文本" --bg [--target <编号>] [--app <app>] [--submit]
pilot scroll down --bg [--steps 2] [--wheel]
pilot wait --contains "关键词" --bg [--gone] [--timeout 8]
pilot som --bg -o /tmp/ws_som.png
pilot key back --bg

# 主屏窗口管理
pilot status
pilot windows [--all] [--bg]
pilot open <app> --tile right
pilot tile split <app1> <app2> --ratio 0.5
pilot focus <app>
pilot resize <app> 100,60,1200,1300
pilot snap left|right|max|min|close|peek [app]
pilot layout list
```
