#!/system/bin/sh
# GooglebookOS 开机自动拉起 Agent Canvas本地服务 (127.0.0.1:7688)
(
  i=0
  while [ "$i" -lt 25 ] && [ ! -d /data/media/10 ]; do
    sleep 1
    i=$((i + 1))
  done
  [ -x /data/local/gbos-linux/start-canvas.sh ] && /system/bin/sh /data/local/gbos-linux/start-canvas.sh
) </dev/null >/data/local/gbos-linux/run/canvas-autostart.log 2>&1 &
