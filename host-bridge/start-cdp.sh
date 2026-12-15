#!/system/bin/sh
# 在本机回环 127.0.0.1:9222 幂等启动/重启 Chrome DevTools (CDP) 转发桥接（外网不可达）
# 将 Android Chrome 抽象套接字 @chrome_devtools_remote 转发到 127.0.0.1:9222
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

PIDFILE="$R/run/chrome-cdp.pid"
LOGFILE="$R/run/chrome-cdp.log"

is_alive() {
  [ -f "$PIDFILE" ] || return 1
  pid="$(cat "$PIDFILE" 2>/dev/null || true)"
  [ -n "$pid" ] || return 1
  kill -0 "$pid" 2>/dev/null || return 1
  grep -qs "socat" "/proc/$pid/cmdline" 2>/dev/null
}

if [ "$RESTART" = "1" ] && is_alive; then
  kill "$(cat "$PIDFILE")" 2>/dev/null || true
  sleep 0.2
  rm -f "$PIDFILE"
fi

if is_alive; then
  echo "  chrome-cdp (127.0.0.1:9222) 已在运行 (pid=$(cat "$PIDFILE"))"
  exit 0
fi

rm -f "$PIDFILE"
mkdir -p "$R/run"

/system/bin/setsid /system/bin/sh -c 'echo $$ > "$1"; shift; exec "$@"' _ "$PIDFILE" \
  /system/bin/chroot "$R" /usr/bin/socat \
  TCP4-LISTEN:9222,bind=127.0.0.1,reuseaddr,fork \
  ABSTRACT-CONNECT:chrome_devtools_remote </dev/null >"$LOGFILE" 2>&1 &

sleep 0.3
if is_alive; then
  echo "  已启动 chrome-cdp 桥接 -> http://127.0.0.1:9222 (pid=$(cat "$PIDFILE"))"
else
  echo "  警告: chrome-cdp (127.0.0.1:9222) 启动可能失败，日志:"
  tail -n 8 "$LOGFILE" 2>/dev/null || true
  exit 1
fi
