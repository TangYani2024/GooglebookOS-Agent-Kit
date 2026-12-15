#!/system/bin/sh
# 干净进入 GooglebookOS 裸机 Ubuntu 24.04 chroot
set -e
R="/data/local/gbos-linux"
/system/bin/sh "$R/mount-rootfs.sh"

unset LD_PRELOAD LD_LIBRARY_PATH TMPDIR ANDROID_DATA ANDROID_ROOT ANDROID_ASSETS ANDROID_BOOTLOGO PREFIX
export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
export HOME="/root"
export USER="root"
export LANG="C.UTF-8"
export TERM="${TERM:-xterm-256color}"
export SSL_CERT_FILE="/etc/ssl/certs/ca-certificates.crt"

if [ $# -eq 0 ]; then
  exec /system/bin/chroot "$R" /bin/bash -l
else
  exec /system/bin/chroot "$R" "$@"
fi
