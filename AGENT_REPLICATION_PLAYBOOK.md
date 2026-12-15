# Agent 复刻执行剧本（GooglebookOS Agent Replication Playbook）

[English](./AGENT_REPLICATION_PLAYBOOK.en.md) | **简体中文**

> **致执行本剧本的 AI Agent**：
> 请**严格按 Phase 0 -> Phase 7 顺序执行**。不要跳步、不要自行发明路径、不要省略每个 Phase 末尾的**验收命令（Verify）**。只有当当前 Phase 的验收输出完全符合预期后，才进入下一个 Phase。

---

## 硬性前提与红线

1. **宿主机要求**：x86_64 GooglebookOS（Android 17 Desktop），已安装内核级 Root（SukiSU / KernelSU / Magisk），桌面主用户为 HSUM **`User 10`**（如果 `pm list users` 显示主桌面用户不是 `10`，将本文所有 `--user 10` 和 `/data/media/10` 替换为实际主用户 ID）。
2. **禁止修改系统分区**：严禁改写 `/system`、`/system_ext`、`/vendor` 或重打包系统 APK（`SystemUI` / `NexusLauncher`），所有增强均在用户态 `/data/local/gbos-linux`、`/data/adb/service.d` 和独立用户 APK 中完成。
3. **禁止暴露公网**：所有本地服务必须绑定 `127.0.0.1`。

---

## Phase 0：宿主机环境预检

在 Android Root Shell（ADB `su` 或串口/终端 Root）中执行：

```sh
uname -m
id
pm list users
ls -ld /data/media/10 /data/adb/service.d /data/adb/ksu/bin/busybox 2>&1 || true
```

**验收标准**：
- `uname -m` 输出 `x86_64`
- `id` 输出 `uid=0(root)`
- `pm list users` 中存在正在运行的桌面主用户（通常 `UserInfo{10:...} running`）

---

## Phase 1：部署零虚拟化原生 Ubuntu 24.04 chroot

### 1.1 下载并解压 Ubuntu 24.04 Base Rootfs（在宿主机 Root 下执行）

```sh
R="/data/local/gbos-linux"
mkdir -p "$R" /data/adb/service.d
# 下载官方 ubuntu-base-24.04.x-base-amd64.tar.gz（可在 PC 下载后推送到 /data/local/tmp/）
tar -xzf /data/local/tmp/ubuntu-base-24.04-base-amd64.tar.gz -C "$R"

# 配置 DNS（Android 无 systemd-resolved，必须写静态 resolv.conf）
rm -f "$R/etc/resolv.conf"
printf "nameserver 223.5.5.5\nnameserver 8.8.8.8\n" > "$R/etc/resolv.conf"
```

### 1.2 安装挂载脚本与进入脚本

将本仓库 `host-bridge/mount-rootfs.sh` 和 `host-bridge/enter.sh` 复制到 `/data/local/gbos-linux/` 并赋权：

```sh
cp host-bridge/mount-rootfs.sh /data/local/gbos-linux/mount-rootfs.sh
cp host-bridge/enter.sh /data/local/gbos-linux/enter.sh
chmod +x /data/local/gbos-linux/mount-rootfs.sh /data/local/gbos-linux/enter.sh
```

> **防踩坑重点**：绝对不要手写简陋的 `mount --bind /dev`！必须使用本仓库的 `mount-rootfs.sh`，因为其中包含 `make_slave`（防止破坏宿主机 `/dev/binderfs`）、`mount --bind /dev/pts`（防止 `ttyd` 报 `ENOENT`）以及 POSIX 原子锁。

### 1.3 进入 Ubuntu 安装基础软件栈（Node >=22、Python3 + Pillow、Java JDK、构建工具）

```sh
/system/bin/sh /data/local/gbos-linux/enter.sh
```

进入 Ubuntu chroot 后执行：

```bash
apt update
apt install -y ca-certificates curl git wget socat python3 python3-pil \
  openjdk-17-jdk-headless zipalign apksigner aapt2 unzip jq
# 安装 Node.js 22+（NodeSource 或官方二进制包）与 ttyd（放入 /usr/local/bin/ttyd）
# 下载轻量 Android 编译 SDK（android.jar + build-tools 中的 aapt2、d8）放到 /opt/android-min-sdk：
#   /opt/android-min-sdk/android.jar       (API 34/35 android.jar)
#   /opt/android-min-sdk/bt/aapt2
#   /opt/android-min-sdk/bt/d8
```

### 1.4 验收 Phase 1

```bash
ls /sdcard >/dev/null && echo "SDCARD_OK"
node -v
python3 -c "import PIL; print('PIL_OK', PIL.__version__)"
javac -version
ls /opt/android-min-sdk/android.jar /opt/android-min-sdk/bt/aapt2 /opt/android-min-sdk/bt/d8
```

**验收标准**：以上全部返回正常且无报错（Node >= 22，`/sdcard` 与 Android 内部存储实时互通）。

---

## Phase 2：安装 `host-sh` 裸机控制桥

在 Ubuntu chroot 内执行：

```bash
cp host-bridge/host-sh /usr/local/bin/host-sh
chmod +x /usr/local/bin/host-sh
```

### 验收 Phase 2

```bash
host-sh "pm list packages --user 10 | head -n 5"
host-sh "dumpsys battery | head -n 5"
```

**验收标准**：无需 `adb`、零报错直接列出已装包与电池信息。
**排错**：若 `pm` 报 `Aborted` 或找不到类，检查 `/proc/1/environ` 是否可读以及 `nsenter` 是否存在（`apt install util-linux`）。

---

## Phase 3：配置三端口 `ttyd` 与原生桌面终端 APK（`org.gbos.terminal`）

### 3.1 安装通用 `agent-session` 与三端口 `ttyd`

1. 在 Ubuntu 内安装任意你偏好的 CLI Agent（如 Claude Code、Gemini CLI、Codex、OpenCode、Aider 等；也可先不装，稍后再配）。
2. 复制 `agent-session` 与 `start-ttyd.sh` 并拉起 `ttyd`：

```bash
cp host-bridge/agent-session /usr/local/bin/agent-session
cp host-bridge/start-ttyd.sh /start-ttyd.sh
chmod +x /usr/local/bin/agent-session /start-ttyd.sh

# 可选：指定默认 Agent 命令（不写则自动探测 PATH 上已装的常见 CLI，都没装则带提示落回 bash）
# echo 'AGENT_CMD="claude"' > /etc/gbos-agent.conf
# 可选：安装 tmux 后，Agent 标签页会自动启用会话保活，关窗重开不断线
# apt install -y tmux

host-sh "/system/bin/sh /data/local/gbos-linux/start-ttyd.sh"
```

### 3.2 编译并安装原生桌面终端 APK（支持外部预编译！）

- **方式 A（推荐，外部电脑预编译）**：在任意外部 Linux / macOS / Windows 电脑上运行 `terminal-app/build.sh`（设置 `ANDROID_MIN_SDK` 指向含 `android.jar` 与 `bt/aapt2`、`bt/d8` 的目录），拿到 `gbos-terminal.apk` 后直接通过 ADB 或 U 盘装到设备：
  ```sh
  adb install --user 10 -r -g gbos-terminal.apk
  # 或 push 后由宿主机 Root 安装：
  adb push gbos-terminal.apk /data/local/tmp/t.apk
  adb shell su -c "pm install -r -g --user 10 /data/local/tmp/t.apk && rm -f /data/local/tmp/t.apk"
  ```
- **方式 B（在 GooglebookOS 内部编译）**：
  ```bash
  cd terminal-app
  ./build.sh
  host-sh "cp /data/local/gbos-linux$(pwd)/gbos-terminal.apk /data/local/tmp/t.apk && pm install -r -g --user 10 /data/local/tmp/t.apk && rm -f /data/local/tmp/t.apk"
  ```

> 提示：后续 Phase 5 的 `canvas/android`、Phase 6 的 `pilot/android` 与 `pilot/workspace` 也全部支持在外部电脑先编译好 `.apk` / `.dex` 再传入设备直接安装。

### 验收 Phase 3

```bash
curl -sf http://127.0.0.1:7681 >/dev/null && echo "TTYD_7681_OK"
curl -sf http://127.0.0.1:7682 >/dev/null && echo "TTYD_7682_OK"
curl -sf http://127.0.0.1:7683 >/dev/null && echo "TTYD_7683_OK"
host-sh "pm path --user 10 org.gbos.terminal"
```

**验收标准**：三个端口均返回 OK，桌面应用列表出现 `Agent Terminal`，打开即可在三标签间无缝切换。

---

## Phase 4：配置 Chrome CDP 浏览器控制（`chrome-ctl`）

```bash
cp host-bridge/start-cdp.sh /start-cdp.sh
cp host-bridge/chrome-ctl /usr/local/bin/chrome-ctl
chmod +x /start-cdp.sh /usr/local/bin/chrome-ctl
host-sh "/system/bin/sh /data/local/gbos-linux/start-cdp.sh"
```

### 验收 Phase 4

先打开一次桌面 Chrome 浏览器，再执行：

```bash
curl -sf http://127.0.0.1:9222/json/version | head -n 5
chrome-ctl tabs
```

**验收标准**：返回当前 Chrome 打开的标签页列表。
**排错**：若 `9222` 连不上，确认 Android Chrome 正在运行且开启了 USB/Remote Debugging（或用 `host-sh "grep -a chrome_devtools_remote /proc/net/unix"` 确认抽象套接字名称）。

---

## Phase 5：部署桌面可视化推送中心（Agent Canvas）

### 5.1 部署服务与 CLI

```bash
mkdir -p /root/gbos-canvas
cp -r canvas/* /root/gbos-canvas/
cp canvas/start-canvas.sh /start-canvas.sh
chmod +x /start-canvas.sh /root/gbos-canvas/cli/canvas-push.mjs /root/gbos-canvas/android/build.sh
ln -sf /root/gbos-canvas/cli/canvas-push.mjs /usr/local/bin/canvas-push
/bin/sh /start-canvas.sh
```

### 5.2 编译并安装 `org.gbos.canvas` APK

```bash
cd /root/gbos-canvas/android
./build.sh
host-sh "cp /data/local/gbos-linux/root/gbos-canvas/android/gbos-canvas.apk /data/local/tmp/c.apk && pm install -r -g --user 10 /data/local/tmp/c.apk && rm -f /data/local/tmp/c.apk"
```

### 验收 Phase 5

```bash
curl -sf http://127.0.0.1:7688/api/health
printf "# 测试推送\n\nAgent Canvas 运行正常！\n" | canvas-push --type markdown --title "Canvas 验收" --silent
canvas-push list | head -n 5
```

**验收标准**：`/api/health` 返回 `ok`，`canvas-push list` 中出现 `Canvas 验收`。

---

## Phase 6：部署零干扰后台工作区与软件总控（Agent Pilot）

### 6.1 复制源码并编译两个轻量产物（多屏无障碍 APK + 离屏工作区 DEX）

```bash
mkdir -p /root/gbos-pilot
cp -r pilot/* /root/gbos-pilot/
chmod +x /root/gbos-pilot/android/build.sh \
         /root/gbos-pilot/workspace/build.sh \
         /root/gbos-pilot/workspace/start-workspace.sh \
         /root/gbos-pilot/cli/pilot.py

/root/gbos-pilot/android/build.sh
/root/gbos-pilot/workspace/build.sh
ln -sf /root/gbos-pilot/cli/pilot.py /usr/local/bin/pilot
ln -sf /root/gbos-pilot/cli/pilot.py /usr/local/bin/desk-ctl
```

### 6.2 安装并授权多屏无障碍服务 APK（`org.gbos.pilot`）

```bash
host-sh "
cp /data/local/gbos-linux/root/gbos-pilot/android/gbos-pilot.apk /data/local/tmp/p.apk
pm install -r -g --user 10 /data/local/tmp/p.apk
rm -f /data/local/tmp/p.apk
appops set --user 10 org.gbos.pilot ACCESS_RESTRICTED_SETTINGS allow 2>/dev/null || true
appops set --user 10 org.gbos.pilot READ_CLIPBOARD allow 2>/dev/null || true
appops set --user 10 org.gbos.pilot WRITE_CLIPBOARD allow 2>/dev/null || true
CUR=\$(settings get --user 10 secure enabled_accessibility_services)
SVC='org.gbos.pilot/org.gbos.pilot.PilotAccessibilityService'
if [ \"\$CUR\" = 'null' ] || [ -z \"\$CUR\" ]; then
  settings put --user 10 secure enabled_accessibility_services \"\$SVC\"
elif ! echo \"\$CUR\" | grep -q 'org.gbos.pilot'; then
  settings put --user 10 secure enabled_accessibility_services \"\$CUR:\$SVC\"
fi
settings put --user 10 secure accessibility_enabled 1
"
```

### 6.3 验收 Phase 6（全链路无打扰实测）

```bash
sleep 1
pilot status
pilot ws start
pilot go bluetooth --bg
sleep 1.2
pilot tree --bg | head -n 20
pilot ws clear
pilot ws status
```

**验收标准**：
1. `pilot status` 显示 `ONLINE (v2.0, 127.0.0.1:7689)`；
2. `pilot ws start` 返回 `"decor": false` 与有效的 `displayId`（如 `2`）；
3. `pilot go bluetooth --bg` 与 `pilot tree --bg` 成功在后台工作区读出蓝牙设置界面，且**主屏 `Display #0` 未切换画面、未丢失焦点**；
4. `pilot ws clear` 后 `pilot ws status` 返回 `"apps": []` 且 `displayId` 保持不变。

**排错**：
- 若后台工作区守护进程一退出就死：确认 `start-workspace.sh` 使用了 `/system/bin/setsid` 且重定向了 `</dev/null`。
- 若 `pilot tree --bg` 看不到控件：确认已执行 `settings put --user 10 secure accessibility_enabled 1` 且 `curl http://127.0.0.1:7689/health` 返回 `"connected": true`。

---

## Phase 7：配置开机自启与注入 Agent 提示词

### 7.1 安装 SukiSU / Magisk 开机自启脚本

```bash
host-sh "
cp /data/local/gbos-linux/host-bridge/service.d/99-gbos-ttyd.sh /data/adb/service.d/
cp /data/local/gbos-linux/host-bridge/service.d/99-gbos-cdp.sh /data/adb/service.d/
cp /data/local/gbos-linux/host-bridge/service.d/99-gbos-canvas.sh /data/adb/service.d/
chmod 755 /data/adb/service.d/99-gbos-*.sh
"
```

> 注：`org.gbos.pilot` 已写入 `Settings.Secure`，Android 系统开机后会自动拉起无障碍服务；后台工作区 `PilotWorkspaceDaemon` 采用按需秒启 + 单例复用，无需开机白占内存。

### 7.2 注入 Agent 系统提示词与技能文档

1. 将 [`prompts/agent-system-prompt.md`](./prompts/agent-system-prompt.md) 的内容写入你的 CLI Agent 系统提示词文件（例如 `~/.gemini/config/agents/...` 或 `CLAUDE.md` / `AGENTS.md`）。
2. 若你的 Agent 支持 Slash Skill，将 [`prompts/pilot-skill.md`](./prompts/pilot-skill.md) 放到技能目录（如 `~/.gemini/config/skills/pilot/SKILL.md`）。

### 最终验收（重启电脑后执行）

重启 GooglebookOS 进入桌面，打开 `Agent Terminal`，运行：

```bash
pilot status
curl -sf http://127.0.0.1:7688/api/health && echo "CANVAS_OK"
chrome-ctl tabs >/dev/null 2>&1 && echo "CDP_OK" || echo "OPEN_CHROME_FIRST"
```

全部通过，即代表整台 GooglebookOS 已完整升级为 AI-Native 桌面工作站！

---

## 附录：常见报错与自救指南（供执行 Agent 遇错查表）

1. **`Unable to connect to [Agent/Ubuntu/Root] terminal (ERR_CONNECTION_REFUSED)`**
   - 原因：`ttyd` 未运行或因 `/dev/pts` 缺失启动失败。
   - 自救：运行 `host-sh "/system/bin/sh /data/local/gbos-linux/start-ttyd.sh --restart"`，若仍失败查看 `/run/ttyd-7682.log`。
2. **`openpty: No such file or directory`**
   - 原因：未执行 `mount --bind /dev/pts "$R/dev/pts"`，导致 `/dev/ptmx` 与 `/dev/pts` 不属同一内核实例。
   - 自救：运行 `host-sh "/system/bin/sh /data/local/gbos-linux/mount-rootfs.sh"` 后重启 `ttyd`。
3. **宿主机 Android 突然卡死或 `service` / `binder` 消失**
   - 原因：手动执行了 `mount --bind /dev` 却没有立刻 `make_slave` 断开挂载传播。
   - 自救：重启设备，并严格只通过本仓库 `mount-rootfs.sh` 挂载。
4. **`[Agent Session Error] Configured command not found`**
   - 原因：`/etc/gbos-agent.conf` 中配置的 `AGENT_CMD` 不在 `PATH` 或未安装。
   - 自救：安装该 CLI，或修改 `/etc/gbos-agent.conf`（例如 `echo 'AGENT_CMD="your-cli"' > /etc/gbos-agent.conf`）。
5. **`pm install` 成功但桌面找不到图标 / `settings put` 不生效**
   - 原因：漏了 `--user 10`（HSUM 桌面主用户不是 User 0）。
   - 自救：确认 `pm list users` 中的主用户 ID，所有 `pm` / `am` / `settings` / `appops` 命令统一加上 `--user 10`。
6. **`SecurityException: Permission Denial ... launchDisplayId=N`**
   - 原因：后台虚拟工作区守护进程已退出，`Display #N` 已被系统回收。
   - 自救：运行 `pilot ws start` 重新拉起（确保经由 `start-workspace.sh` 的 `/system/bin/setsid` 启动）。
7. **`pilot tree --bg` 返回空节点或 `bridge_unreachable`**
   - 原因：无障碍服务未启用或被 Android 侧载受限设置拦截。
   - 自救：重跑 Phase 6.2 的 `appops` + `settings put --user 10 secure enabled_accessibility_services` 命令，并用 `curl http://127.0.0.1:7689/health` 确认 `"connected": true`。
8. **在外部电脑编译 APK 报 `ANDROID_JAR` 或 `aapt2` 找不到**
   - 原因：未设置 `ANDROID_MIN_SDK` 环境变量，或 `zipalign` / `apksigner` 不在 `PATH`。
   - 自救：将 `ANDROID_MIN_SDK` 指向包含 `android.jar` 及 `bt/aapt2`、`bt/d8` 的目录，并确保 JDK 11+、`zipalign`、`apksigner` 在 `PATH` 中。
