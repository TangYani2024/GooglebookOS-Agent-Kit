#!/system/bin/sh
# 在本机回环 127.0.0.1 幂等启动/重启 3 个独立 ttyd 终端端口（外网不可达）：
#   7682 -> agent (Agent CLI / 交互终端)
#   7681 -> Ubuntu 24.04 (bash)
#   7683 -> Android Root (host-sh)
set -e
R="/data/local/gbos-linux"
/system/bin/sh "$R/mount-rootfs.sh"

RESTART=0
[ "${1:-}" = "--restart" ] && RESTART=1

unset LD_PRELOAD LD_LIBRARY_PATH TMPDIR ANDROID_DATA ANDROID_ROOT ANDROID_ASSETS ANDROID_BOOTLOGO PREFIX
export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
export HOME="/root"
export USER="root"
export LANG="C.UTF-8"
export TERM="xterm-256color"
export SSL_CERT_FILE="/etc/ssl/certs/ca-certificates.crt"

is_alive() {
  pidfile="$1"
  [ -f "$pidfile" ] || return 1
  pid="$(cat "$pidfile" 2>/dev/null || true)"
  [ -n "$pid" ] || return 1
  kill -0 "$pid" 2>/dev/null || return 1
  grep -qs "ttyd" "/proc/$pid/cmdline" 2>/dev/null
}

start_one() {
  port="$1"
  title="$2"
  shift 2
  pidfile="$R/run/ttyd-$port.pid"
  logfile="$R/run/ttyd-$port.log"

  if [ "$RESTART" = "1" ] && is_alive "$pidfile"; then
    kill "$(cat "$pidfile")" 2>/dev/null || true
    sleep 0.2
    rm -f "$pidfile"
  fi

  if is_alive "$pidfile"; then
    echo "  ttyd [$title] (127.0.0.1:$port) 已在运行 (pid=$(cat "$pidfile"))"
    return 0
  fi

  rm -f "$pidfile"
  # 使用 setsid + 彻底重定向 0/1/2 并在 exec 前写入真实 PID，既绝不阻塞父进程又保证 PID 100% 精准
  /system/bin/setsid /system/bin/sh -c 'echo $$ > "$1"; shift; exec "$@"' _ "$pidfile" \
    /system/bin/chroot "$R" /usr/local/bin/ttyd \
    -W \
    -i 127.0.0.1 \
    -p "$port" \
    -t "titleFixed=$title" \
    -t "disableLeaveAlert=true" \
    -t "fontSize=16" \
    -t "cursorBlink=true" \
    -t "fontFamily=JetBrains Mono, Cascadia Code, Noto Sans Mono CJK SC, Droid Sans Mono, monospace" \
    -t 'theme={"background":"#111318","foreground":"#e6edf3","cursor":"#38bdf8","selectionBackground":"#264f78"}' \
    "$@" </dev/null >"$logfile" 2>&1 &
  sleep 0.3
  if is_alive "$pidfile"; then
    echo "  已启动 ttyd [$title] -> http://127.0.0.1:$port (pid=$(cat "$pidfile"))"
  else
    echo "  警告: ttyd [$title] (:$port) 启动可能失败，日志:"
    tail -n 8 "$logfile" 2>/dev/null || true
  fi
}

start_one 7682 "Agent"  /usr/local/bin/agent-session
start_one 7681 "Ubuntu" /bin/bash -l
start_one 7683 "Root"   /usr/local/bin/host-sh
