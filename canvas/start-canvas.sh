#!/system/bin/sh
# 幂等启动/重启 Agent Canvas本地服务 (127.0.0.1:7688)
# 既可从宿主机执行: /system/bin/sh /data/local/gbos-linux/start-canvas.sh [--restart]
# 也可在 Ubuntu chroot 内执行: /bin/sh /start-canvas.sh [--restart]
set -e

RESTART=0
[ "${1:-}" = "--restart" ] && RESTART=1

IN_HOST=0
if [ -d /data/local/gbos-linux/root ] && [ -x /system/bin/chroot ]; then
  IN_HOST=1
  R="/data/local/gbos-linux"
  [ -x "$R/mount-rootfs.sh" ] && /system/bin/sh "$R/mount-rootfs.sh"
  PIDFILE="$R/run/gbos-canvas.pid"
  LOGFILE="$R/run/gbos-canvas.log"
else
  PIDFILE="/run/gbos-canvas.pid"
  LOGFILE="/run/gbos-canvas.log"
fi

is_alive() {
  [ -f "$PIDFILE" ] || return 1
  pid="$(cat "$PIDFILE" 2>/dev/null || true)"
  [ -n "$pid" ] || return 1
  kill -0 "$pid" 2>/dev/null || return 1
  grep -qs "gbos-canvas/server/server.mjs" "/proc/$pid/cmdline" 2>/dev/null
}

if [ "$RESTART" = "1" ] && is_alive; then
  kill "$(cat "$PIDFILE")" 2>/dev/null || true
  sleep 0.2
  rm -f "$PIDFILE"
fi

if is_alive; then
  echo "  gbos-canvas (127.0.0.1:7688) 已在运行 (pid=$(cat "$PIDFILE"))"
  exit 0
fi

rm -f "$PIDFILE"
mkdir -p "$(dirname "$PIDFILE")"

if [ "$IN_HOST" = "1" ]; then
  unset LD_PRELOAD LD_LIBRARY_PATH TMPDIR ANDROID_DATA ANDROID_ROOT ANDROID_ASSETS ANDROID_BOOTLOGO PREFIX
  export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
  export HOME="/root"
  export USER="root"
  export LANG="C.UTF-8"
  /system/bin/setsid /system/bin/sh -c 'echo $$ > "$1"; shift; exec "$@"' _ "$PIDFILE" \
    /system/bin/chroot "$R" /usr/local/bin/node /root/gbos-canvas/server/server.mjs \
    </dev/null >"$LOGFILE" 2>&1 &
else
  setsid /bin/sh -c 'echo $$ > "$1"; shift; exec "$@"' _ "$PIDFILE" \
    /usr/local/bin/node /root/gbos-canvas/server/server.mjs \
    </dev/null >"$LOGFILE" 2>&1 &
fi

sleep 0.4
if is_alive; then
  echo "  已启动 gbos-canvas -> http://127.0.0.1:7688 (pid=$(cat "$PIDFILE"))"
else
  echo "  警告: gbos-canvas 启动可能失败，日志:"
  tail -n 10 "$LOGFILE" 2>/dev/null || true
  exit 1
fi
