# Agent Terminal (`org.gbos.terminal`)

极简三标签原生 Android 桌面终端壳（编译后仅 ~14 KB），对应本地回环 `ttyd` 三个端口：
- **Agent**（`http://127.0.0.1:7682`）：运行通用入口 `/usr/local/bin/agent-session`（读取 `/etc/gbos-agent.conf` 中的 `AGENT_CMD`，不绑定任何特定 Agent；支持自动探测已装 CLI 与可选 `tmux` 断窗保活）。
- **Ubuntu**（`http://127.0.0.1:7681`）：原生 Ubuntu 24.04 登录 shell（`/bin/bash -l`）。
- **Root**（`http://127.0.0.1:7683`）：通过 `host-sh` 进入 Android 宿主机 Root shell。

内置断连诊断页：当某个端口未就绪时，会明确展示失败的 URL、错误码、常见排查点与重启命令，并每 4 秒自动重连。

## 支持两种编译方式

### 方式 A：在外部电脑先编译好 APK，再传进设备安装（推荐新手 / 首次部署）
在任意装有 JDK 11+ 与 Android Build Tools（`aapt2`、`d8`、`zipalign`、`apksigner`）的 Linux / macOS / Windows 电脑上即可直接构建，**无需先在 GooglebookOS 里配编译环境**：

```bash
export ANDROID_MIN_SDK=/path/to/android-min-sdk   # 包含 android.jar 与 bt/aapt2、bt/d8
cd terminal-app
./build.sh
# 生成 gbos-terminal.apk 后通过 ADB 安装到桌面主用户 User 10：
adb install --user 10 -r -g gbos-terminal.apk
# 或者推到设备本地用 Root 安装：
adb push gbos-terminal.apk /data/local/tmp/t.apk
adb shell su -c "pm install -r -g --user 10 /data/local/tmp/t.apk && rm -f /data/local/tmp/t.apk"
```

### 方式 B：在 GooglebookOS 的 Ubuntu chroot 内原地编译安装
```bash
cd terminal-app
./build.sh
host-sh "cp /data/local/gbos-linux$(pwd)/gbos-terminal.apk /data/local/tmp/t.apk && pm install -r -g --user 10 /data/local/tmp/t.apk && rm -f /data/local/tmp/t.apk"
```

> 同理，本仓库中的 `canvas/android`、`pilot/android` 与 `pilot/workspace` 也全部支持在外部电脑提前编好成品（`.apk` / `.dex`）再推入设备直接安装使用。
