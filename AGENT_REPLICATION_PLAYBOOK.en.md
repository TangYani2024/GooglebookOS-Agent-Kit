# GooglebookOS Agent Replication Playbook

**English** | [简体中文](./AGENT_REPLICATION_PLAYBOOK.md)

> **Instructions for the Executing AI Agent**:
> Execute **Phase 0 through Phase 7 strictly in order**. Do not skip phases, do not invent alternate paths, and always run the **Verify** block at the end of each phase before moving on.

---

## Ground Rules & Safety Boundaries

1. **Target Host**: x86_64 GooglebookOS (Android 17 Desktop) with kernel-level Root (SukiSU / KernelSU / Magisk). The desktop user under HSUM is **`User 10`** (if `pm list users` shows a different running desktop user ID, replace `--user 10` and `/data/media/10` accordingly).
2. **Zero System-Partition Modification**: Never modify `/system`, `/system_ext`, `/vendor`, or re-sign system APKs. Everything lives cleanly under `/data/local/gbos-linux`, `/data/adb/service.d`, and normal user APKs.
3. **Loopback Only**: Every local daemon (`ttyd`, `CDP`, `Canvas`, `Pilot`, `Workspace`) must bind strictly to `127.0.0.1`.

---

## Phase 0: Host Pre-Flight Check

Run in an Android Root shell (`adb shell su` or device root shell):

```sh
uname -m
id
pm list users
ls -ld /data/media/10 /data/adb/service.d /data/adb/ksu/bin/busybox 2>&1 || true
```

**Verify**:
- `uname -m` prints `x86_64`
- `id` prints `uid=0(root)`
- `pm list users` shows the active desktop user (typically `UserInfo{10:...} running`)

---

## Phase 1: Deploy Zero-VM Native Ubuntu 24.04 Chroot

### 1.1 Extract Ubuntu 24.04 Base Rootfs (Host Root)

```sh
R="/data/local/gbos-linux"
mkdir -p "$R" /data/adb/service.d
# Download official ubuntu-base-24.04.x-base-amd64.tar.gz and push to /data/local/tmp/
tar -xzf /data/local/tmp/ubuntu-base-24.04-base-amd64.tar.gz -C "$R"

# Static DNS (Android has no systemd-resolved)
rm -f "$R/etc/resolv.conf"
printf "nameserver 223.5.5.5\nnameserver 8.8.8.8\n" > "$R/etc/resolv.conf"
```

### 1.2 Install Rootfs Mounter & Entrypoint

```sh
cp host-bridge/mount-rootfs.sh /data/local/gbos-linux/mount-rootfs.sh
cp host-bridge/enter.sh /data/local/gbos-linux/enter.sh
chmod +x /data/local/gbos-linux/mount-rootfs.sh /data/local/gbos-linux/enter.sh
```

> **Critical**: Always use `host-bridge/mount-rootfs.sh`. It isolates mount propagation with `make_slave` (protecting host `/dev/binderfs`), bind-mounts `/dev/pts` (preventing `ttyd` `openpty: ENOENT`), binds HSUM `/data/media/10 -> /sdcard`, and uses a POSIX atomic lock.

### 1.3 Install Core Packages Inside Ubuntu Chroot

```sh
/system/bin/sh /data/local/gbos-linux/enter.sh
```

Inside Ubuntu:

```bash
apt update
apt install -y ca-certificates curl git wget socat python3 python3-pil \
  openjdk-17-jdk-headless zipalign apksigner aapt2 unzip jq util-linux
# Optional: apt install -y tmux   (enables persistent Agent sessions across terminal closes)
# Install Node.js >= 22 and ttyd (/usr/local/bin/ttyd).
# Optional (if compiling APKs on-device instead of an external PC):
# place android.jar + build-tools (aapt2, d8) in /opt/android-min-sdk/{android.jar,bt/aapt2,bt/d8}
```

### Verify Phase 1

```bash
ls /sdcard >/dev/null && echo "SDCARD_OK"
node -v
python3 -c "import PIL; print('PIL_OK', PIL.__version__)"
```

---

## Phase 2: Install `host-sh` Bare-Metal Host Bridge

Inside Ubuntu chroot:

```bash
cp host-bridge/host-sh /usr/local/bin/host-sh
chmod +x /usr/local/bin/host-sh
```

### Verify Phase 2

```bash
host-sh "pm list packages --user 10 | head -n 5"
host-sh "dumpsys battery | head -n 5"
```

---

## Phase 3: Configure 3-Port `ttyd`, Generic `agent-session` & Native Terminal APK

### 3.1 Install `agent-session` & Start `ttyd`

```bash
cp host-bridge/agent-session /usr/local/bin/agent-session
cp host-bridge/start-ttyd.sh /start-ttyd.sh
chmod +x /usr/local/bin/agent-session /start-ttyd.sh

# Optional: configure any CLI agent you installed (auto-detects common CLIs if omitted)
# echo 'AGENT_CMD="claude"' > /etc/gbos-agent.conf

host-sh "/system/bin/sh /data/local/gbos-linux/start-ttyd.sh"
```

### 3.2 Build & Install `org.gbos.terminal` APK (External PC or On-Device)

- **Option A — External PC Pre-Build (Recommended for fresh setups)**:
  Compile on any Linux/macOS/Windows host with JDK 11+ and Android build tools:
  ```bash
  export ANDROID_MIN_SDK=/path/to/android-min-sdk
  cd terminal-app && ./build.sh
  adb install --user 10 -r -g gbos-terminal.apk
  # Or via root pm install:
  adb push gbos-terminal.apk /data/local/tmp/t.apk
  adb shell su -c "pm install -r -g --user 10 /data/local/tmp/t.apk && rm -f /data/local/tmp/t.apk"
  ```
- **Option B — On-Device Build inside Ubuntu chroot**:
  ```bash
  cd terminal-app && ./build.sh
  host-sh "cp /data/local/gbos-linux$(pwd)/gbos-terminal.apk /data/local/tmp/t.apk && pm install -r -g --user 10 /data/local/tmp/t.apk && rm -f /data/local/tmp/t.apk"
  ```

> Note: `canvas/android`, `pilot/android`, and `pilot/workspace` also support Option A (external PC pre-build) identically.

### Verify Phase 3

```bash
curl -sf http://127.0.0.1:7681 >/dev/null && echo "TTYD_7681_OK"
curl -sf http://127.0.0.1:7682 >/dev/null && echo "TTYD_7682_OK"
curl -sf http://127.0.0.1:7683 >/dev/null && echo "TTYD_7683_OK"
host-sh "pm path --user 10 org.gbos.terminal"
```

---

## Phase 4: Configure Chrome CDP Bridge (`chrome-ctl`)

```bash
cp host-bridge/start-cdp.sh /start-cdp.sh
cp host-bridge/chrome-ctl /usr/local/bin/chrome-ctl
chmod +x /start-cdp.sh /usr/local/bin/chrome-ctl
host-sh "/system/bin/sh /data/local/gbos-linux/start-cdp.sh"
```

### Verify Phase 4

Open Chrome on the desktop once, then run:

```bash
curl -sf http://127.0.0.1:9222/json/version | head -n 5
chrome-ctl tabs
```

---

## Phase 5: Deploy Desktop Visualizer (`Agent Canvas`)

```bash
mkdir -p /root/gbos-canvas
cp -r canvas/* /root/gbos-canvas/
cp canvas/start-canvas.sh /start-canvas.sh
chmod +x /start-canvas.sh /root/gbos-canvas/cli/canvas-push.mjs /root/gbos-canvas/android/build.sh
ln -sf /root/gbos-canvas/cli/canvas-push.mjs /usr/local/bin/canvas-push
/bin/sh /start-canvas.sh

# Build & install APK (or install pre-built gbos-canvas.apk from PC)
cd /root/gbos-canvas/android && ./build.sh
host-sh "cp /data/local/gbos-linux/root/gbos-canvas/android/gbos-canvas.apk /data/local/tmp/c.apk && pm install -r -g --user 10 /data/local/tmp/c.apk && rm -f /data/local/tmp/c.apk"
```

### Verify Phase 5

```bash
curl -sf http://127.0.0.1:7688/api/health
printf "# Smoke Test\n\nAgent Canvas is online.\n" | canvas-push --type markdown --title "Canvas Check" --silent
canvas-push list | head -n 5
```

---

## Phase 6: Deploy Multi-Display Bridge & Background Workspace (`Agent Pilot`)

### 6.1 Build & Install CLI, Accessibility APK & Workspace DEX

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

### 6.2 Install & Enable `org.gbos.pilot` AccessibilityService on `User 10`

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

### Verify Phase 6 (Zero-Interference End-to-End Test)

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

**Verify**:
1. `pilot status` reports `ONLINE (v2.0, 127.0.0.1:7689)`.
2. `pilot ws start` returns `"decor": false` and a valid `displayId`.
3. `pilot go bluetooth --bg` + `pilot tree --bg` reads Bluetooth settings strictly on the background display while **main Display #0 never switches or loses focus**.
4. `pilot ws clear` leaves `"apps": []` and keeps the same `displayId` alive for reuse.

---

## Phase 7: Enable Boot Autostart & Load Agent System Prompt

```bash
host-sh "
cp /data/local/gbos-linux/host-bridge/service.d/99-gbos-ttyd.sh /data/adb/service.d/
cp /data/local/gbos-linux/host-bridge/service.d/99-gbos-cdp.sh /data/adb/service.d/
cp /data/local/gbos-linux/host-bridge/service.d/99-gbos-canvas.sh /data/adb/service.d/
chmod 755 /data/adb/service.d/99-gbos-*.sh
"
```

Load [`prompts/agent-system-prompt.md`](./prompts/agent-system-prompt.md) into your CLI agent's system prompt (and optionally copy [`prompts/pilot-skill.md`](./prompts/pilot-skill.md) to its skills directory).

Reboot the device, open `Agent Terminal`, and confirm:

```bash
pilot status
curl -sf http://127.0.0.1:7688/api/health && echo "CANVAS_OK"
chrome-ctl tabs >/dev/null 2>&1 && echo "CDP_OK" || echo "OPEN_CHROME_FIRST"
```

---

## Appendix: Troubleshooting Reference

1. **`Unable to connect to [Agent/Ubuntu/Root] terminal (ERR_CONNECTION_REFUSED)`**: Run `host-sh "/system/bin/sh /data/local/gbos-linux/start-ttyd.sh --restart"` and inspect `/run/ttyd-7682.log`.
2. **`openpty: No such file or directory`**: Re-run `mount-rootfs.sh` so host `/dev/pts` is bind-mounted into `$R/dev/pts`, then restart `ttyd`.
3. **Host Android freezes or `/dev/binderfs` disappears**: Never run bare `mount --bind /dev` without `make_slave`. Reboot and only use `host-bridge/mount-rootfs.sh`.
4. **`[Agent Session Error] Configured command not found`**: Install the CLI specified in `/etc/gbos-agent.conf` or update `AGENT_CMD`.
5. **APK installs without errors but does not show up**: Pass `--user 10` (HSUM main desktop user) to `pm install`, `am start`, `settings`, and `appops`.
6. **`SecurityException: Permission Denial ... launchDisplayId=N`**: The background workspace daemon exited and the display was released. Start it via `pilot ws start` (uses `/system/bin/setsid`).
7. **`pilot tree --bg` returns 0 nodes / `bridge_unreachable`**: Re-run Phase 6.2 `appops` + `settings put` commands and confirm `curl http://127.0.0.1:7689/health` shows `"connected": true`.
8. **External PC APK build cannot find `android.jar` / `aapt2`**: Set `export ANDROID_MIN_SDK=/path/to/android-min-sdk` and ensure JDK 11+, `zipalign`, and `apksigner` are on `PATH`.
