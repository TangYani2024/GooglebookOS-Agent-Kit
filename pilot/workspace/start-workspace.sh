#!/usr/bin/env bash
set -euo pipefail

ACTION="start"
WIDTH="${PILOT_WS_WIDTH:-1600}"
HEIGHT="${PILOT_WS_HEIGHT:-1000}"
DPI="${PILOT_WS_DPI:-200}"
PORT="${PILOT_WS_PORT:-7691}"
DECOR_FLAG=""

while [ $# -gt 0 ]; do
  case "$1" in
    start|stop|restart|status) ACTION="$1" ;;
    --width) WIDTH="$2"; shift ;;
    --height) HEIGHT="$2"; shift ;;
    --dpi) DPI="$2"; shift ;;
    --port) PORT="$2"; shift ;;
    --decor) DECOR_FLAG="--decor" ;;
  esac
  shift
done

PIDFILE="/run/agent-workspace.pid"
LOGFILE="/run/agent-workspace.log"
HOST_DEX="/data/local/gbos-linux/root/gbos-pilot/workspace/workspace.dex"
HOST_PIDFILE="/data/local/gbos-linux/run/agent-workspace.pid"
HOST_LOGFILE="/data/local/gbos-linux/run/agent-workspace.log"

mkdir -p /run

is_alive() {
  curl -sf "http://127.0.0.1:${PORT}/status" >/dev/null 2>&1
}

stop_ws() {
  if is_alive; then
    curl -sf -X POST "http://127.0.0.1:${PORT}/stop" >/dev/null 2>&1 || true
    sleep 0.35
  fi
  if [ -f "$PIDFILE" ]; then
    pid="$(cat "$PIDFILE" 2>/dev/null || true)"
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
      kill "$pid" 2>/dev/null || true
      sleep 0.2
    fi
    rm -f "$PIDFILE"
  fi
  # Clean any stray orphan PilotWorkspaceDaemon so duplicate virtual displays never accumulate
  host-sh "pkill -f PilotWorkspaceDaemon 2>/dev/null || true" >/dev/null 2>&1 || true
}

if [ "$ACTION" = "status" ]; then
  if is_alive; then
    curl -s "http://127.0.0.1:${PORT}/status"
    echo ""
    exit 0
  else
    echo '{"ok":false,"running":false}'
    exit 1
  fi
fi

if [ "$ACTION" = "stop" ]; then
  stop_ws
  echo '{"ok":true,"stopped":true}'
  exit 0
fi

if [ "$ACTION" = "restart" ]; then
  stop_ws
fi

if is_alive; then
  curl -s "http://127.0.0.1:${PORT}/status"
  echo ""
  exit 0
fi

# Guard against orphan processes holding port/display
host-sh "pkill -f PilotWorkspaceDaemon 2>/dev/null || true" >/dev/null 2>&1 || true
rm -f "$PIDFILE" "$LOGFILE"
host-sh "/system/bin/setsid /system/bin/sh -c 'echo \$\$ > \"\$1\"; shift; exec \"\$@\"' _ '$HOST_PIDFILE' /system/bin/env CLASSPATH='$HOST_DEX' app_process / org.gbos.pilot.workspace.PilotWorkspaceDaemon --width '$WIDTH' --height '$HEIGHT' --dpi '$DPI' --port '$PORT' $DECOR_FLAG </dev/null >'$HOST_LOGFILE' 2>&1 &"

for _ in $(seq 1 25); do
  if is_alive; then
    curl -s "http://127.0.0.1:${PORT}/status"
    echo ""
    exit 0
  fi
  sleep 0.2
done

echo "ERROR: workspace daemon failed to start:" >&2
cat "$LOGFILE" >&2 || true
exit 1
