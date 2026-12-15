# GooglebookOS Agent Kit

[English](./README.md) | **简体中文**

将 **GooglebookOS（Android 17 Desktop / 原 ALOS）** 从一台“桌面化安卓系统”彻底改造成 **AI-Native 桌面工作站** 的完整架构思路、避坑经验、可编译源码与 Agent 复刻剧本。

> **核心定位**：零虚拟机开销、零修改系统签名、全本地回环（`127.0.0.1`）通信、主屏与 AI 后台桌面完全隔离。
> **适用对象**：已获取内核级 Root（SukiSU / Magisk / KernelSU）的 x86_64 GooglebookOS 设备（如 Chromebook / Intel 笔记本）。
> **如果你要交给其他 AI Agent 直接复刻**：直接把本仓库的 [`AGENT_REPLICATION_PLAYBOOK.md`](./AGENT_REPLICATION_PLAYBOOK.md) 喂给它按步骤执行即可。

---

## 一、整体架构全景

为什么不在 Android 上跑传统 KVM / QEMU 虚拟机？因为虚拟机内存隔离、无法直接操作宿主机桌面、也无法低延迟共享文件系统与 Android IPC。本方案采用 **零虚拟化原生 Ubuntu 24.04 chroot 共生架构**：

```text
+-------------------------------------------------------------------------+
|                   GooglebookOS (Android 17 Desktop, HSUM User 10)       |
|  +-----------------------+  +--------------------+  +----------------+  |
|  | Agent Terminal APK    |  | Agent Canvas APK   |  | Chrome Desktop |  |
|  | (org.gbos.terminal)   |  | (org.gbos.canvas)  |  | (@chrome_dev..) |  |
|  | WebView -> ttyd       |  | WebView + SSE      |  +-------+--------+  |
|  | :7682 / :7681 / :7683 |  | 127.0.0.1:7688     |          |           |
|  +-----------+-----------+  +---------+----------+          | socat     |
|              |                        |                     v           |
|              |   +--------------------+------------+   127.0.0.1:9222   |
|              |   |  org.gbos.pilot (A11y APK)      |   (chrome-ctl)     |
|              |   |  127.0.0.1:7689                 |                    |
|              |   |  getWindowsOnAllDisplays()      |                    |
|              |   +---------------+-----------------+                    |
|              |                   |                                      |
|              |   +---------------+-----------------+                    |
|              |   | PilotWorkspaceDaemon (app_proc) |                    |
|              |   | 127.0.0.1:7691 -> Display #N    |                    |
|              |   | OWN_FOCUS + NO_STEAL_TOP_FOCUS  |                    |
|              |   | 无状态栏/无任务栏纯净后台工作区     |                    |
|              |   +---------------+-----------------+                    |
+==============|===================|======================================+
               |  共享内核 + 127.0.0.1 回环 + /data/media/10 -> /sdcard
+==============v===================v======================================+
|        原生 Ubuntu 24.04 x86_64 chroot (/data/local/gbos-linux)         |
|  - CLI Agent (Gemini / Claude / Codex / OpenCode 等任意 CLI)            |
|  - host-sh (nsenter -t 1 -m + 继承 /proc/1/environ BOOTCLASSPATH)       |
|  - pilot / desk-ctl (后台工作区 + 多屏无障碍 + DeepLink + AppFunction)   |
|  - canvas-push (推送图片/导图/Mermaid/Markdown/SVG/HTML 监工页)          |
|  - chrome-ctl (零依赖 Node >=22 Chrome CDP 浏览器控制)                   |
|  - /opt/android-min-sdk (本机 3 秒直编原生 Android APK & DEX)            |
+-------------------------------------------------------------------------+
```

---

## 二、从零优化 GooglebookOS 的六大核心思路

### 1. Root 后开原生 Ubuntu 24.04（零虚拟化 chroot，而非虚拟机）
- 在 `/data/local/gbos-linux` 解压官方 Ubuntu 24.04 `ubuntu-base-24.04-base-amd64.tar.gz`，与 Android 共享同一个 Linux 内核与 `127.0.0.1` 网络栈，**零内存预分配、零 NAT 延迟、原生全核性能**。
- **三个致命坑必须避开**（已在 [`host-bridge/mount-rootfs.sh`](./host-bridge/mount-rootfs.sh) 彻底解决）：
  1. **挂载传播炸毁 `/dev/binderfs`**：Android 根挂载是 `shared`，`mount --bind /dev $R/dev` 后必须立刻 `busybox mount --make-slave $R/dev`，否则二次挂载会反向覆盖宿主机 `/dev` 导致系统服务全崩。
  2. **HSUM 多用户存储路径**：GooglebookOS 启用了 Headless System User Mode，桌面人类用户是 **`User 10`**（不是 `User 0`！），共享存储必须绑定 `/data/media/10 -> $R/sdcard`，`pm install` / `am start` / `settings` 必须显式传 `--user 10`。
  3. **`ttyd` 打开伪终端报错 `ENOENT`**：必须 `mount --bind /dev/pts $R/dev/pts`（与 `/dev/ptmx` 共用同一内核 `devpts` 实例），且挂载脚本需加 POSIX 原子目录锁防止开机并发竞态。

### 2. 把 Ubuntu + 任意 CLI Agent 封装成原生桌面终端
- 在 chroot 内用 `ttyd` 仅在 `127.0.0.1` 拉起三个独立终端会话（[`host-bridge/start-ttyd.sh`](./host-bridge/start-ttyd.sh)）：
  - `:7682` -> 通用 Agent 入口 [`host-bridge/agent-session`](./host-bridge/agent-session)（**不绑定任何特定 Agent**：优先读取 `/etc/gbos-agent.conf` 中的 `AGENT_CMD`，未配置时自动探测已装 CLI，装有 `tmux` 时自动断窗保活，命令缺失或异常退出时清晰提示原因并平滑回落 bash）
  - `:7681` -> Ubuntu 24.04 `bash -l`
  - `:7683` -> Android Root `host-sh`
- 用极简原生 Android WebView 打包成桌面 App [`terminal-app/`](./terminal-app/)（`org.gbos.terminal`，~14 KB，内置断连错误诊断页与 4 秒自动重连），并通过 `/data/adb/service.d/99-gbos-ttyd.sh` 开机自启。
- **支持外部预编译**：`terminal-app`（以及 `canvas/android`、`pilot/android`、`pilot/workspace`）都可以在外部 Linux/macOS/Windows 电脑上先编译好 `.apk` / `.dex`，直接传入 GooglebookOS 执行 `adb install --user 10` 或 `pm install --user 10` 即可，无需强求在设备内部配置 Android SDK。

### 3. 打通裸机控制权（`host-sh`）与 Agent 系统提示词设计
- 在 Ubuntu chroot 内直接调宿主机 `pm` / `am` / `cmd` / `dumpsys` 会因为挂载命名空间不同以及缺少 `BOOTCLASSPATH` 而失败。
- 解决方案是 20 行的 [`host-bridge/host-sh`](./host-bridge/host-sh)：通过 `nsenter -t 1 -m` 切回 Android 根挂载命名空间，并自动从 `/proc/1/environ` 提取 `BOOTCLASSPATH` / `ANDROID_*` 环境变量。
- **要告诉 Agent 什么，它才能顺畅操控整台桌面？** 详见可直接复制的 [`prompts/agent-system-prompt.md`](./prompts/agent-system-prompt.md)，核心只需讲清五件事：
  1. 设备运行在 `User 10`（HSUM）+ 原生 Ubuntu chroot + `/sdcard` 共享目录；
  2. `host-sh` 是通往 Android 宿主机的总入口；
  3. **四级操控优先级**（浏览器 CDP -> 原生 `AppFunction` -> DeepLink/Intent/公开 Activity 传送门 -> 多屏语义控件树/Set-of-Mark），避免无脑全屏截屏盲点；
  4. **后台工作区与自动清理纪律**（默认 `--bg` 不抢主屏；彻底完工自动 `pilot ws clear`；中途遇阻/问用户严禁误清）；
  5. **安全红线**（不碰双系统其他分区与 BIOS/SPI，所有服务只绑 `127.0.0.1`）。

### 4. 桌面可视化推送中心（Agent Canvas）
- CLI 终端只能吐纯文本，不适合看图、看思维导图、看 Mermaid 架构图、看长篇 Markdown 报告或实时监控画面。
- [`canvas/`](./canvas/) 采用 **Node 本地服务（`127.0.0.1:7688`）+ SSE 实时推送 + 原生 WebView 桌面 App（`org.gbos.canvas`）+ `canvas-push` CLI**：
  - 窗口未打开时自动 `am start --user 10` 弹出；
  - 窗口已经并排开着时，通过 SSE **实时无感刷新且绝不抢键盘焦点**；
  - 支持 `image` / `mindmap` / `mermaid` / `markdown` / `svg` / `html` 六类富媒体，支持缩放、历史侧边栏、一键保存到安卓相册（`/sdcard/Pictures/AgentCanvas`）。

### 5. 零干扰后台独立工作区与高精度 App 操控（Agent Pilot）
- 传统方案靠 `screencap` + `input tap` 有五大硬伤：慢、不能输中文、多窗口打错焦、`uiautomator` 漏窗口、而且会抢占用户鼠标和主屏。
- 本方案完全基于 **Android 17 原生公开与系统级调试接口**（`AccessibilityService`、`VirtualDisplay`、`WMShell`、`AppFunction`、`LauncherProvider`）构建，**无需修改任何系统分区或系统 APK 签名**（[`pilot/`](./pilot/)）：
  1. **多屏无障碍桥接 APK（`org.gbos.pilot`，`127.0.0.1:7689`）**：使用 `getWindowsOnAllDisplays()` 实现 **15ms 级跨屏多窗口编号控件树**、自动爬父节点语义点击、原生 `ACTION_SET_TEXT` 中文直填（加剪贴板粘贴与还原兜底）、按 `displayId` 派发手势（`GestureDescription.Builder.setDisplayId`）、事件驱动 `wait` 与 Toast 监听。
  2. **纯净无装饰后台虚拟工作区（`PilotWorkspaceDaemon`，`127.0.0.1:7691`）**：通过 Root `app_process` 创建带 `VIRTUAL_DISPLAY_FLAG_OWN_FOCUS | VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED | TRUSTED | SUPPORTS_TOUCH` 的隐形副屏（默认 `1600×1000 @ 200dpi`）：
     - 去掉 `SHOULD_SHOW_SYSTEM_DECORATIONS` 与 `setHomeSupported`，**无状态栏、无任务栏、无启动器、无软键盘**，空闲时 0 窗口 0 帧零开销；
     - 用户主屏（`Display #0`）爱干嘛干嘛，AI 在后台屏（`Display #N`）开 App、点按钮、填中文全程零抢焦点；
     - 自带 `ImageReader` 显存直出抓帧（按 `frameCount` 零 CPU 缓存），`pilot ws watch` 一键推到 Agent Canvas 开实时监工小窗；
     - 任务结束后 `pilot ws clear` 按 `taskId` 精准清理后台屏 App 且保留同一块虚拟屏复用，不涨 Display ID、不误伤主屏同名软件。
  3. **传送门快车道**：内置 `pilot fn`（直调 Android 17 原生 `AppFunction`）、`pilot routes`（自动探查任意 App 的 DeepLink / Action / 公开 Activity）、`pilot go --bg`（一行直达）、`pilot share --bg`（`ACTION_SEND` 一行传文/建笔记），以及 `WMShell desktopmode` + `cmd activity task resize` 像素级主屏分屏排版。

### 6. Chrome 浏览器直控（CDP）
- Android Chrome 启用调试后会暴露抽象 Unix 套接字 `@chrome_devtools_remote`。
- 通过 [`host-bridge/start-cdp.sh`](./host-bridge/start-cdp.sh) 用 `socat` 转发到 `127.0.0.1:9222`，再配合零依赖的 [`host-bridge/chrome-ctl`](./host-bridge/chrome-ctl) 直接操作网页 DOM、读正文、点击、填表、执行 JS。

---

## 三、仓库目录结构

```text
GooglebookOS-Agent-Kit/
├── README.md                          # 本文档：整体架构与核心优化思路
├── AGENT_REPLICATION_PLAYBOOK.md      # 傻瓜式 Agent 复刻剧本（分步命令 + 验收 + 排错）
├── prompts/
│   ├── agent-system-prompt.md         # 通用 Agent 系统提示词模板
│   └── pilot-skill.md                 # /pilot 插件规范文档
├── host-bridge/
│   ├── mount-rootfs.sh                # 防 binderfs 损坏 + 原子锁 + HSUM User 10 挂载脚本
│   ├── enter.sh                       # 进入 Ubuntu chroot 封装
│   ├── host-sh                        # nsenter + BOOTCLASSPATH 裸机宿主机控制桥
│   ├── agent-session                  # 通用 Agent CLI 启动器（支持配置、自动探测与 tmux 保活）
│   ├── start-ttyd.sh                  # 127.0.0.1 三端口 ttyd 启动器
│   ├── start-cdp.sh                   # Chrome CDP socat 桥接
│   ├── chrome-ctl                     # 零依赖 Node >=22 Chrome CDP 控制 CLI
│   └── service.d/                     # SukiSU / Magisk 开机自启脚本模板
├── terminal-app/                      # 可直接编译的 3 标签原生桌面终端 APK (org.gbos.terminal)
├── canvas/                            # 独立纯净版 Agent Canvas (服务 + CLI + Android APK)
└── pilot/                             # 完整版 Agent Pilot (多屏无障碍 APK + 离屏工作区 + CLI)
```

---

## 四、本地端口总览（全部严格绑定 `127.0.0.1`）

| 端口 | 组件 | 用途 |
| :--- | :--- | :--- |
| `7681` | `ttyd` (Ubuntu) | Ubuntu 24.04 原生 bash 会话 |
| `7682` | `ttyd` (Agent) | AI Agent CLI 主交互会话 |
| `7683` | `ttyd` (Root) | Android 宿主机 `host-sh` Root 会话 |
| `7688` | `Agent Canvas` | 富媒体桌面画布 HTTP + SSE 服务 |
| `7689` | `org.gbos.pilot` | 多屏无障碍感知、中文输入与语义操控 HTTP 桥 |
| `7691` | `PilotWorkspaceDaemon` | 无装饰零抢焦点后台虚拟工作区帧服务与监工页 |
| `9222` | `socat -> Chrome` | Chrome DevTools Protocol (CDP) 桥接 |

---

## 五、常见报错与快速排查

| 现象 / 报错 | 常见原因 | 解决方案 |
| :--- | :--- | :--- |
| 终端页显示 `Unable to connect (:7681/7682/7683)` | `ttyd` 未启动或 `/dev/pts` 未正确 bind 挂载 | 执行 `start-ttyd.sh --restart`，查看 `/data/local/gbos-linux/run/ttyd-*.log` |
| `ttyd` 日志报 `openpty: No such file or directory` | 挂载 chroot 时未执行 `mount --bind /dev/pts` | 使用仓库自带的 `mount-rootfs.sh` 重新挂载 |
| `Agent` 标签页提示 `Configured command not found` | `/etc/gbos-agent.conf` 中的 `AGENT_CMD` 未安装或不在 `PATH` | 安装对应 CLI 或修正 `/etc/gbos-agent.conf` 后点 `Reload` |
| `host-sh` 执行 `pm`/`am` 报 `Aborted` 或类找不到 | 缺少宿主机 `BOOTCLASSPATH` 或未切回 PID 1 挂载命名空间 | 确认使用 `host-bridge/host-sh` 且已装 `util-linux` (`nsenter`) |
| 安装 APK 后桌面看不到图标 / 找不到 App | HSUM 系统默认装到了 User 0 而非桌面主用户 User 10 | 安装与启动统一显式加 `--user 10` |
| `pilot` 无障碍服务未生效或被系统“受限设置”拦截 | 侧载 APK 未放行 `ACCESS_RESTRICTED_SETTINGS` 或未开启 `accessibility_enabled` | 按 Playbook Phase 6.2 对 `--user 10` 执行 `appops` 与 `settings put` |
| 后台工作区拉起后马上退出 | 未用 `/system/bin/setsid` 脱离会话且未关闭标准输入输出 | 使用 `pilot/workspace/start-workspace.sh` 启动 |

---

## 六、快速复刻入口

- **人类开发者**：按目录顺序部署 `host-bridge/` -> `terminal-app/` -> `canvas/` -> `pilot/`，再把 `prompts/agent-system-prompt.md` 填进你的 CLI Agent 配置。
- **交给 AI Agent 自动复刻**：将本仓库克隆到设备后，直接对 Agent 说：
  > “严格按照 `AGENT_REPLICATION_PLAYBOOK.md` 从 Phase 0 到 Phase 7 逐步执行，每完成一个 Phase 先跑通里面的验收命令再进下一步。”
