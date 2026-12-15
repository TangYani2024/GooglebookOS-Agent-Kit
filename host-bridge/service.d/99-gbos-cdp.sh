#!/system/bin/sh
# GooglebookOS 开机自动拉起本机回环 Chrome DevTools (127.0.0.1:9222) 桥接
(
  # 稍微错峰避免与 99-gbos-ttyd.sh 同毫秒抢挂载（mount-rootfs.sh 内部亦有互斥锁）
  sleep 2
  i=0
  while [ "$i" -lt 20 ] && [ ! -d /data/media/10 ]; do
    sleep 1
    i=$((i + 1))
  done
  [ -x /data/local/gbos-linux/start-cdp.sh ] && /system/bin/sh /data/local/gbos-linux/start-cdp.sh
) </dev/null >/data/local/gbos-linux/run/boot-cdp.log 2>&1 &
