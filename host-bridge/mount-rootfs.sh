#!/system/bin/sh
# 幂等挂载伪文件系统与当前 HSUM (User 10) 共享存储
# 修复：
#   1) 使用原子目录锁防止开机 service.d (ttyd/cdp) 并发竞态；
#   2) 绑定挂载后立刻用 busybox --make-slave/--make-private 切断反向传播，
#      杜绝二次 bind /dev 经由 shared:2 反向叠盖宿主机 /dev 导致 /dev/binderfs 与 cgroup 消失；
#   3) 在挂载 $R/dev 之后再创建 $R/dev/pts 与 $R/dev/shm，解决开机报 dev/shm 不存在的问题。
set -e
R="/data/local/gbos-linux"
BB="/data/adb/ksu/bin/busybox"
LOCKDIR="$R/run/.mount-rootfs.lock"

mkdir -p "$R/run"

# --- POSIX 原子互斥锁（带残留锁自动恢复） ---
acquire_lock() {
  local tries=0
  while ! mkdir "$LOCKDIR" 2>/dev/null; do
    if [ -f "$LOCKDIR/pid" ]; then
      local owner
      owner="$(cat "$LOCKDIR/pid" 2>/dev/null || true)"
      if [ -n "$owner" ] && ! kill -0 "$owner" 2>/dev/null; then
        rm -rf "$LOCKDIR" 2>/dev/null || true
        continue
      fi
    fi
    tries=$((tries + 1))
    if [ "$tries" -ge 100 ]; then
      # 最多等 10 秒，超时认为残留锁
      rm -rf "$LOCKDIR" 2>/dev/null || true
      mkdir "$LOCKDIR" 2>/dev/null || return 1
      break
    fi
    sleep 0.1
  done
  echo "$$" > "$LOCKDIR/pid" 2>/dev/null || true
}

release_lock() {
  rm -rf "$LOCKDIR" 2>/dev/null || true
}

acquire_lock
trap release_lock EXIT INT TERM

is_mounted() {
  if [ -r /proc/self/mountinfo ]; then
    awk -v t="$1" '$5 == t { f=1; exit } END { exit !f }' /proc/self/mountinfo
  else
    grep -qs " $1 " /proc/mounts
  fi
}

make_slave() {
  if [ -x "$BB" ]; then
    "$BB" mount --make-slave "$1" 2>/dev/null || "$BB" mount --make-private "$1" 2>/dev/null || true
  fi
}

make_private() {
  if [ -x "$BB" ]; then
    "$BB" mount --make-private "$1" 2>/dev/null || true
  fi
}

mkdir -p "$R/proc" "$R/sys" "$R/dev" "$R/sdcard" "$R/tmp" "$R/run"

if ! is_mounted "$R/proc"; then
  mount -t proc proc "$R/proc"
fi
make_private "$R/proc"

if ! is_mounted "$R/sys"; then
  mount -t sysfs sysfs "$R/sys"
fi
make_private "$R/sys"

if ! is_mounted "$R/dev"; then
  mount --bind /dev "$R/dev"
fi
# 极其关键：立刻将 $R/dev 脱离宿主机 /dev (shared:2) 的双向传播，变为单向 slave
make_slave "$R/dev"

# 必须在 $R/dev 挂载并隔离传播后再建子目录并挂载 pts/shm
mkdir -p "$R/dev/pts" "$R/dev/shm"

# 必须 bind 宿主机 /dev/pts，确保与 /dev/ptmx 同属一个内核 devpts 实例，否则 ttyd openpty 会报 ENOENT
if ! is_mounted "$R/dev/pts"; then
  mount --bind /dev/pts "$R/dev/pts" 2>/dev/null || mount -t devpts devpts "$R/dev/pts"
fi
make_slave "$R/dev/pts"

if ! is_mounted "$R/dev/shm"; then
  mount -t tmpfs -o mode=1777 tmpfs "$R/dev/shm"
fi
make_private "$R/dev/shm"

# ALOS 启用 HSUM，人类桌面主账户是 User 10 (/data/media/10)
if ! is_mounted "$R/sdcard"; then
  for d in /data/media/10 /storage/emulated/10 /data/media/0 /storage/emulated/0; do
    if [ -d "$d" ]; then
      mount --bind "$d" "$R/sdcard"
      break
    fi
  done
fi
if is_mounted "$R/sdcard"; then
  make_slave "$R/sdcard"
fi
