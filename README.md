# GooglebookOS Agent Kit

**English** | [简体中文](./README.zh-CN.md)

Complete architecture, battle-tested scripts, buildable Android APKs, and an agent-executable playbook for turning **GooglebookOS (Android 17 Desktop / ALOS)** into an **AI-native desktop workstation**.

> **Design Principles**: Zero VM overhead, zero system-partition modification or APK signature breakage, strict loopback-only (`127.0.0.1`) IPC, agent-agnostic CLI support, and a dedicated background virtual desktop that never steals focus or cursor from the user's main screen.
>
> **Target Environment**: Rooted x86_64 GooglebookOS devices (SukiSU / KernelSU / Magisk) running Android 17 Desktop (HSUM `User 10`).
>
> **Handing this repo to an AI Agent to reproduce?** Point it directly to [`AGENT_REPLICATION_PLAYBOOK.en.md`](./AGENT_REPLICATION_PLAYBOOK.en.md) (or [`AGENT_REPLICATION_PLAYBOOK.md`](./AGENT_REPLICATION_PLAYBOOK.md) for Chinese).

---

## 1. System Architecture

Instead of running a heavyweight KVM/QEMU virtual machine (which isolates memory, adds NAT/network latency, and blocks direct desktop interaction), this stack runs a **zero-virtualization native Ubuntu 24.04 x86_64 chroot** sharing the host Android kernel, loopback network (`127.0.0.1`), and user storage:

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
|              |   | Decoration-free bg workspace    |                    |
|              |   +---------------+-----------------+                    |
+==============|===================|======================================+
               |  Shared kernel + 127.0.0.1 loopback + /data/media/10 -> /sdcard
+==============v===================v======================================+
|        Native Ubuntu 24.04 x86_64 chroot (/data/local/gbos-linux)       |
|  - Any CLI Agent (Claude Code / Gemini CLI / Codex / OpenCode / Aider)  |
|  - host-sh (nsenter -t 1 -m + /proc/1/environ BOOTCLASSPATH bridge)     |
|  - pilot / desk-ctl (bg workspace + multi-display a11y + DeepLink/Fn)   |
|  - canvas-push (push images, mindmaps, Mermaid, Markdown, SVG, HTML)    |
|  - chrome-ctl (zero-dependency Node >=22 Chrome CDP controller)         |
|  - /opt/android-min-sdk (optional on-device 3s APK & DEX compilation)   |
+-------------------------------------------------------------------------+
```

---

## 2. Six Core Optimizations

### 1. Zero-VM Native Ubuntu 24.04 Chroot (`host-bridge/mount-rootfs.sh`)
Extract an official `ubuntu-base-24.04-base-amd64.tar.gz` into `/data/local/gbos-linux`. Three Android 17 Desktop pitfalls are already solved in [`host-bridge/mount-rootfs.sh`](./host-bridge/mount-rootfs.sh):
1. **Preventing `/dev/binderfs` corruption**: Android mounts `/` with `shared` propagation. Immediately after `mount --bind /dev $R/dev`, `mount-rootfs.sh` runs `busybox mount --make-slave $R/dev` so mount events inside the chroot never propagate back and wipe out host `/dev/binderfs` or cgroups.
2. **HSUM `User 10` storage & package targeting**: GooglebookOS uses Headless System User Mode (HSUM), where the interactive desktop user is **`User 10`** (not `User 0`). Internal storage is bind-mounted from `/data/media/10` to `/sdcard`, and `pm`/`am`/`settings` commands explicitly pass `--user 10`.
3. **PTY & boot concurrency safety**: `mount --bind /dev/pts $R/dev/pts` keeps `/dev/ptmx` and `/dev/pts` in the same kernel `devpts` instance (preventing `ttyd` `openpty: ENOENT`), guarded by a POSIX atomic directory lock for parallel `service.d` boot scripts.

### 2. Agent-Agnostic 3-Tab Native Desktop Terminal (`terminal-app/` + `host-bridge/agent-session`)
- `host-bridge/start-ttyd.sh` starts three loopback-only `ttyd` sessions:
  - `:7682` (`Agent`) -> [`host-bridge/agent-session`](./host-bridge/agent-session): **not locked to any specific AI CLI**. Reads `AGENT_CMD` from `/etc/gbos-agent.conf`, auto-detects installed CLIs (`claude`, `gemini`, `codex`, `opencode`, `aider`), enables optional `tmux` persistence so closing the window never kills an active session, and prints actionable diagnostics on missing commands or non-zero exits.
  - `:7681` (`Ubuntu`) -> `/bin/bash -l`
  - `:7683` (`Root`) -> `/usr/local/bin/host-sh`
- [`terminal-app/`](./terminal-app/) wraps these three ports in a ~14 KB native resizable Android Desktop WebView APK (`org.gbos.terminal`) with a built-in connection diagnostics screen and 4-second auto-reconnect.
- **External PC Pre-Compilation Supported**: `terminal-app` (as well as `canvas/android`, `pilot/android`, and `pilot/workspace`) can be compiled on any external Linux/macOS/Windows machine with JDK 11+ and Android build tools, then installed onto GooglebookOS via `adb install --user 10` or `pm install --user 10`.

### 3. Bare-Metal Host Bridge (`host-sh`) & System Prompt Design
- Running Android commands (`pm`, `am`, `cmd`, `dumpsys`) from inside a Linux chroot fails unless you re-enter PID 1's mount namespace and restore `BOOTCLASSPATH`. [`host-bridge/host-sh`](./host-bridge/host-sh) handles this transparently via `nsenter -t 1 -m` + `/proc/1/environ`.
- [`prompts/agent-system-prompt.md`](./prompts/agent-system-prompt.md) provides a clean, neutral drop-in prompt teaching any CLI agent:
  1. The HSUM `User 10` + Ubuntu chroot + `/sdcard` shared layout;
  2. `host-sh` for direct Android root control;
  3. The **4-tier execution hierarchy** (`Chrome CDP` -> `Android 17 AppFunction` -> `DeepLink / Intent / exported Activity` -> `multi-display semantic UI tree / Set-of-Mark`) so agents stop wasting tokens on blind full-screen screenshots;
  4. **Background workspace & cleanup discipline** (default `--bg` to avoid interrupting the user; auto `pilot ws clear` on full completion; strictly **never** clear when blocked on login, CAPTCHA, errors, or awaiting user confirmation);
  5. Safety boundaries (loopback-only binding, never touching dual-boot OS partitions or BIOS/SPI flash).

### 4. Desktop Rich-Media Visualizer (`canvas/` — Agent Canvas)
A standalone, zero-dependency local Node server (`127.0.0.1:7688`) + SSE live push + ~17 KB native Android WebView desktop app (`org.gbos.canvas`) + `canvas-push` CLI:
- Automatically pops open if closed; **silently live-refreshes via SSE without stealing keyboard focus** when already open side-by-side.
- Supports `image` (pan/zoom, transparency grid, one-click Save to Gallery), interactive `mindmap`, `mermaid` diagrams, `markdown` reports, `svg`, and interactive `html` cards (including live workspace monitoring).

### 5. Zero-Interference Background Workspace & Multi-Display App Control (`pilot/` — Agent Pilot)
Built entirely on **native Android 17 public & system debugging interfaces** (`AccessibilityService`, `VirtualDisplay`, `WMShell`, `AppFunction`, `LauncherProvider`) — **zero system partition edits, zero APK re-signing**:
1. **Multi-Display Accessibility Bridge (`org.gbos.pilot`, `127.0.0.1:7689`)**:
   - ~33 KB APK using `getWindowsOnAllDisplays()` for **~15 ms multi-window numbered UI trees** across all displays.
   - Smart ancestor-climbing `ACTION_CLICK` with display-scoped gesture fallback (`GestureDescription.Builder.setDisplayId`).
   - Native UTF-8 / CJK text input via `ACTION_SET_TEXT` with automatic `ClipboardManager` paste + restore fallback.
   - Event-driven `wait` (no blind `sleep` polling) and recent Toast/window event capture.
2. **Decoration-Free Background Virtual Workspace (`PilotWorkspaceDaemon`, `127.0.0.1:7691`)**:
   - ~17 KB DEX launched via Root `app_process` (`setsid`) creating an invisible virtual display (`1600x1000 @ 200dpi`) with `VIRTUAL_DISPLAY_FLAG_OWN_FOCUS | VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED | OWN_DISPLAY_GROUP | TRUSTED | SUPPORTS_TOUCH | ALWAYS_UNLOCKED`.
   - Omits `SHOULD_SHOW_SYSTEM_DECORATIONS` and `setHomeSupported` by default: **no StatusBar, no Taskbar, no secondary Launcher, no soft keyboard** — 0 windows and 0 frames when idle, full-bleed app canvas when active.
   - Zero-CPU frame caching keyed by `frameCount`, instant PNG/JPEG memory capture (`pilot ws snap` / `pilot som --bg`), and a minimal live monitor (`pilot ws watch` -> Agent Canvas).
   - Singleton reuse via `pilot ws clear`: surgically removes tasks only on the background display (`cmd activity stack remove <taskId>`) without touching same-package apps on the main display and without incrementing Android's display ID.
3. **Zero-UI Fast-Paths**:
   - `pilot fn list|call` — invoke Android 17 native `AppFunction`s with JSON I/O;
   - `pilot routes <app>` — inspect any app's DeepLink schemes, standard Actions, exported Activities, and AppFunctions;
   - `pilot go <uri|shortcut|pkg/Activity> --bg` & `pilot share <app> --title ... --text ... --bg` — teleport directly into target screens or pre-filled share sheets;
   - Main-screen tiling (`pilot tile`, `pilot resize`, `pilot snap`, `pilot layout`).

### 6. Chrome Browser Control (`host-bridge/chrome-ctl` + `start-cdp.sh`)
Bridges Android Chrome's abstract Unix socket `@chrome_devtools_remote` to `http://127.0.0.1:9222` via `socat`, paired with a zero-dependency Node >=22 CLI (`chrome-ctl`) for tab listing, navigation, DOM text/element inspection, clicking, typing, JS evaluation, and screenshots.

---

## 3. Repository Layout

```text
GooglebookOS-Agent-Kit/
├── README.md                          # English overview (this file)
├── README.zh-CN.md                    # Chinese overview
├── AGENT_REPLICATION_PLAYBOOK.en.md   # Step-by-step agent playbook (English)
├── AGENT_REPLICATION_PLAYBOOK.md      # Step-by-step agent playbook (Chinese)
├── LICENSE                            # MIT License
├── prompts/
│   ├── agent-system-prompt.md         # Drop-in neutral Agent System Prompt template
│   └── pilot-skill.md                 # /pilot slash-command skill specification
├── host-bridge/
│   ├── mount-rootfs.sh                # HSUM User 10 + make_slave + atomic lock rootfs mounter
│   ├── enter.sh                       # Clean Ubuntu chroot entrypoint
│   ├── host-sh                        # nsenter + BOOTCLASSPATH Android host command bridge
│   ├── agent-session                  # Generic CLI Agent launcher (config + auto-detect + tmux)
│   ├── start-ttyd.sh                  # Loopback 3-port ttyd launcher
│   ├── start-cdp.sh                   # Chrome CDP socat bridge (127.0.0.1:9222)
│   ├── chrome-ctl                     # Zero-dependency Node >=22 Chrome CDP CLI
│   └── service.d/                     # SukiSU / Magisk boot autostart scripts
├── terminal-app/                      # Buildable 3-tab desktop WebView terminal APK
├── canvas/                            # Standalone Agent Canvas (server + CLI + Android APK)
└── pilot/                             # Agent Pilot (multi-display a11y APK + bg workspace + CLI)
```

---

## 4. Loopback Port Map (All Strictly `127.0.0.1`)

| Port | Component | Purpose |
| :--- | :--- | :--- |
| `7681` | `ttyd` (Ubuntu) | Native Ubuntu 24.04 login shell |
| `7682` | `ttyd` (Agent) | Generic `/usr/local/bin/agent-session` (configurable CLI + optional `tmux`) |
| `7683` | `ttyd` (Root) | Android host Root shell (`host-sh`) |
| `7688` | `Agent Canvas` | Desktop rich-media HTTP + SSE visualizer |
| `7689` | `org.gbos.pilot` | Multi-display Accessibility HTTP bridge |
| `7691` | `PilotWorkspaceDaemon` | Decoration-free background virtual display frame & monitor server |
| `9222` | `socat -> Chrome` | Chrome DevTools Protocol (CDP) bridge |

---

## 5. Common Errors & Quick Troubleshooting

| Symptom / Error | Likely Cause | Fix |
| :--- | :--- | :--- |
| Terminal shows `Unable to connect (:7681/7682/7683)` | `ttyd` not running or `/dev/pts` missing | Run `start-ttyd.sh --restart`; check `/data/local/gbos-linux/run/ttyd-*.log` |
| `openpty: No such file or directory` | `/dev/pts` not bind-mounted from host | Re-run `host-bridge/mount-rootfs.sh` and restart `ttyd` |
| `Agent` tab prints `Configured command not found` | `AGENT_CMD` in `/etc/gbos-agent.conf` is not installed or not in `PATH` | Install the CLI or edit `/etc/gbos-agent.conf`, then click `Reload` |
| `host-sh` `pm`/`am` fails with `Aborted` / class not found | Missing `BOOTCLASSPATH` or `nsenter` | Ensure `host-bridge/host-sh` is used and `util-linux` (`nsenter`) is installed |
| APK installs cleanly but does not appear on desktop | Installed to User 0 instead of HSUM User 10 | Always pass `--user 10` to `pm install`, `am start`, and `settings` |
| Accessibility service blocked / disconnected | Android sideloaded Restricted Settings restriction | Run `appops set --user 10 org.gbos.pilot ACCESS_RESTRICTED_SETTINGS allow` and re-enable in `Settings.Secure` |
| Background workspace exits immediately after launch | Spawned without `/system/bin/setsid` + closed stdio | Launch via `pilot/workspace/start-workspace.sh` |

---

## 6. Quick Start

- **Humans**: Deploy in order `host-bridge/` -> `terminal-app/` -> `canvas/` -> `pilot/` (APKs can be built externally on a PC or directly inside the Ubuntu chroot), then load `prompts/agent-system-prompt.md` into your preferred CLI agent.
- **AI Agents**: Clone this repository and instruct your agent:
  > "Follow `AGENT_REPLICATION_PLAYBOOK.en.md` strictly from Phase 0 through Phase 7, running and passing every phase's verification check before moving on."
