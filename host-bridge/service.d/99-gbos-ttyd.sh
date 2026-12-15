#!/system/bin/sh
# GooglebookOS 开机自动拉起本机回环 ttyd (127.0.0.1:7681/7682/7683)
(
  # 最多等 20 秒让 User 10 存储 (/data/media/10) 就绪
  i=0
  while [ "$i" -lt 20 ] && [ ! -d /data/media/10 ]; do
    sleep 1
    i=$((i + 1))
  done
  [ -x /data/local/gbos-linux/start-ttyd.sh ] && /system/bin/sh /data/local/gbos-linux/start-ttyd.sh
) </dev/null >/data/local/gbos-linux/run/boot-autostart.log 2>&1 &
