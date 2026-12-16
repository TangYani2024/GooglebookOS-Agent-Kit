#!/usr/bin/env python3
"""
Agent Pilot (pilot / gbos-pilot / desk-ctl)
Unified Android 17 Desktop, Isolated Background Workspace & App Control CLI for Google GooglebookOS.

Architecture:
  - org.gbos.pilot AccessibilityService HTTP bridge (127.0.0.1:7689) — multi-display UI tree, click, Chinese text, events
  - PilotWorkspaceDaemon (127.0.0.1:7691) — invisible zero-focus-steal Android 17 VirtualDisplay (OWN_FOCUS + STEAL_TOP_FOCUS_DISABLED)
  - SystemUI WMShell Desktop Mode & ActivityTaskManager — multi-window tiling, desks, bounds
  - Hybrid Vision Set-of-Mark (SoM) — instant single-window / background-display numbered screenshots
  - NexusLauncher LauncherProvider XML layout bridge & Android 17 native AppFunction execution
"""

import argparse
import json
import os
import re
import shlex
import signal
import sqlite3
import subprocess
import sys
import time
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

signal.signal(signal.SIGPIPE, signal.SIG_DFL)

PILOT_URL = "http://127.0.0.1:7689"
WS_URL = "http://127.0.0.1:7691"
WS_SCRIPT = "/root/gbos-pilot/workspace/start-workspace.sh"
PILOT_PKG = "org.gbos.pilot"
PILOT_SVC = "org.gbos.pilot/org.gbos.pilot.PilotAccessibilityService"
USER_ID = "10"

APP_ALIASES = {
    "qq": "com.tencent.mobileqq",
    "wechat": "com.tencent.mm",
    "wx": "com.tencent.mm",
    "微信": "com.tencent.mm",
    "bilibili": "tv.danmaku.bili",
    "b站": "tv.danmaku.bili",
    "chrome": "com.android.chrome",
    "settings": "com.android.settings",
    "设置": "com.android.settings",
    "terminal": "org.gbos.terminal",
    "终端": "org.gbos.terminal",
    "canvas": "org.gbos.canvas",
    "画布": "org.gbos.canvas",
    "files": "com.google.android.documentsui",
    "文件": "com.google.android.documentsui",
    "photos": "com.google.android.apps.photos",
    "相册": "com.google.android.apps.photos",
    "youtube": "com.google.android.youtube",
    "gmail": "com.google.android.gm",
    "clash": "com.github.metacubex.clash.meta",
    "camera": "com.google.android.desktop.camera",
    "相机": "com.google.android.desktop.camera",
    "launcher": "com.google.android.apps.nexuslauncher",
    "桌面": "com.google.android.apps.nexuslauncher",
    "editor": "com.google.android.desktop.texteditor",
    "play": "com.android.vending",
    "商店": "com.android.vending",
    "coolapk": "com.coolapk.market",
    "酷安": "com.coolapk.market",
    "twitter": "com.twitter.android",
    "x": "com.twitter.android",
    "localsend": "org.localsend.localsend_app",
    "keep": "com.google.android.keep",
    "笔记": "com.google.android.keep",
    "得物": "com.shizhuang.duapp",
    "duapp": "com.shizhuang.duapp",
}

SETTINGS_SHORTCUTS = {
    "wifi": "android.settings.WIFI_SETTINGS",
    "bluetooth": "android.settings.BLUETOOTH_SETTINGS",
    "bt": "android.settings.BLUETOOTH_SETTINGS",
    "battery": "android.intent.action.POWER_USAGE_SUMMARY",
    "display": "android.settings.DISPLAY_SETTINGS",
    "sound": "android.settings.SOUND_SETTINGS",
    "apps": "android.settings.APPLICATION_SETTINGS",
    "accessibility": "android.settings.ACCESSIBILITY_SETTINGS",
    "a11y": "android.settings.ACCESSIBILITY_SETTINGS",
    "developer": "android.settings.APPLICATION_DEVELOPMENT_SETTINGS",
    "dev": "android.settings.APPLICATION_DEVELOPMENT_SETTINGS",
    "storage": "android.settings.INTERNAL_STORAGE_SETTINGS",
    "vpn": "android.settings.VPN_SETTINGS",
    "locale": "android.settings.LOCALE_SETTINGS",
    "language": "android.settings.LOCALE_SETTINGS",
    "location": "android.settings.LOCATION_SOURCE_SETTINGS",
    "date": "android.settings.DATE_SETTINGS",
    "about": "android.settings.DEVICE_INFO_SETTINGS",
    "input": "android.settings.INPUT_METHOD_SETTINGS",
    "notifications": "android.settings.ALL_APPS_NOTIFICATION_SETTINGS",
}

KEYCODES = {
    "enter": 66, "return": 66,
    "esc": 111, "escape": 111,
    "tab": 61,
    "space": 62,
    "backspace": 67, "bs": 67,
    "del": 112, "delete": 112,
    "home": 3, "back": 4, "recents": 187, "menu": 82,
    "up": 19, "down": 20, "left": 21, "right": 22,
    "pgup": 92, "pgdn": 93, "pageup": 92, "pagedown": 93,
    "ctrl": 113, "lctrl": 113, "rctrl": 114,
    "alt": 57, "lalt": 57, "ralt": 58,
    "shift": 59, "lshift": 59, "rshift": 60,
    "meta": 117, "win": 117, "search": 117, "super": 117,
    "[": 71, "lbracket": 71,
    "]": 72, "rbracket": 72,
    "=": 70, "equals": 70, "+": 70,
    "-": 69, "minus": 69,
    "/": 76, ".": 56, ",": 55, ";": 74, "'": 75, "\\": 73,
    "0": 7, "1": 8, "2": 9, "3": 10, "4": 11,
    "5": 12, "6": 13, "7": 14, "8": 15, "9": 16,
}
for i, ch in enumerate("abcdefghijklmnopqrstuvwxyz"):
    KEYCODES[ch] = 29 + i
for i in range(1, 13):
    KEYCODES[f"f{i}"] = 130 + i


def host_sh(cmd, timeout=15):
    proc = subprocess.run(
        ["host-sh", cmd],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        timeout=timeout,
    )
    return proc.returncode, proc.stdout, proc.stderr


def run_input_cmd(cmd, timeout=15):
    rc, out, err = host_sh(cmd, timeout=timeout)
    combined = ((out or "") + "\n" + (err or "")).strip()
    bad_markers = ("Unknown command", "Error:", "Exception", "Usage: input")
    if rc != 0 or any(m in combined for m in bad_markers):
        return False, combined or f"exit_code_{rc}"
    return True, combined


def http_json(base_url, path, body=None, timeout=15):
    url = base_url + path
    data = None
    headers = {}
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json; charset=utf-8"
    req = urllib.request.Request(url, data=data, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except Exception as e:
        return {"ok": False, "error": f"unreachable: {e}"}


def api_req(path, body=None, timeout=15):
    return http_json(PILOT_URL, path, body=body, timeout=timeout)


def ws_req(path, body=None, timeout=5):
    return http_json(WS_URL, path, body=body, timeout=timeout)


def ensure_bridge(auto_enable=True):
    h = api_req("/health", timeout=2)
    if h.get("ok") and h.get("connected"):
        return h
    if not auto_enable:
        return h
    cmd = (
        f"appops set --user {USER_ID} {PILOT_PKG} ACCESS_RESTRICTED_SETTINGS allow 2>/dev/null || true; "
        f"CUR=$(settings get --user {USER_ID} secure enabled_accessibility_services); "
        f"if [ \"$CUR\" = 'null' ] || [ -z \"$CUR\" ]; then "
        f"  settings put --user {USER_ID} secure enabled_accessibility_services '{PILOT_SVC}'; "
        f"elif ! echo \"$CUR\" | grep -q '{PILOT_PKG}'; then "
        f"  settings put --user {USER_ID} secure enabled_accessibility_services \"$CUR:{PILOT_SVC}\"; "
        f"fi; "
        f"settings put --user {USER_ID} secure accessibility_enabled 1"
    )
    host_sh(cmd)
    for _ in range(10):
        time.sleep(0.25)
        h = api_req("/health", timeout=2)
        if h.get("ok") and h.get("connected"):
            return h
    return h


def ensure_workspace(auto_start=True, width=None, height=None, dpi=None, decor=False):
    st = ws_req("/status", timeout=2)
    if st.get("ok") and st.get("running") and st.get("displayId", -1) > 0:
        return st
    if not auto_start:
        return st
    cmd = [WS_SCRIPT, "start"]
    if width:
        cmd += ["--width", str(width)]
    if height:
        cmd += ["--height", str(height)]
    if dpi:
        cmd += ["--dpi", str(dpi)]
    if decor:
        cmd += ["--decor"]
    proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=15)
    if proc.returncode != 0:
        return {"ok": False, "error": proc.stderr.strip() or proc.stdout.strip()}
    try:
        return json.loads(proc.stdout.strip().splitlines()[-1])
    except Exception:
        return ws_req("/status", timeout=3)


def resolve_display_id(args, auto_start_ws=False, default_display=-1):
    bg = getattr(args, "bg", False)
    disp = getattr(args, "display", None)
    if disp is not None:
        return int(disp)
    if bg:
        st = ensure_workspace(auto_start=auto_start_ws)
        if st.get("ok") and st.get("displayId", -1) > 0:
            return int(st["displayId"])
        print(json.dumps({"ok": False, "error": "workspace_not_running", "hint": "Run: pilot ws start"}), file=sys.stderr)
        sys.exit(1)
    return default_display


def resolve_pkg_query(query):
    if not query:
        return ""
    q = query.strip()
    ql = q.lower()
    if ql in APP_ALIASES:
        return APP_ALIASES[ql]
    return q


def get_work_area(display_id=0):
    screen_w, screen_h = 2256, 1504
    top_inset = 45
    bottom_inset = 70
    if display_id > 0:
        st = ws_req("/status", timeout=2)
        if st.get("ok") and st.get("displayId") == display_id:
            screen_w = int(st.get("width", 1600))
            screen_h = int(st.get("height", 1000))
    wres = api_req(f"/windows?display={display_id}", timeout=2)
    if wres.get("ok"):
        for w in wres.get("windows", []):
            b = w.get("bounds", [0, 0, 0, 0])
            pkg = w.get("pkg", "")
            title = w.get("title", "")
            if pkg == "com.android.systemui" and b[1] == 0 and 0 < b[3] <= 120 and b[2] >= 600:
                screen_w = max(screen_w, b[2])
                top_inset = b[3]
            elif pkg == "com.google.android.apps.nexuslauncher" and ("任务栏" in title or "Taskbar" in title):
                if b[3] > 500:
                    screen_h = max(screen_h, b[3])
                    bottom_inset = max(0, b[3] - b[1])
    return 0, top_inset, screen_w, screen_h - bottom_inset


def get_desktop_tasks():
    _, wm_out, _ = host_sh(
        "dumpsys activity service com.android.systemui/.SystemUIService WMShell dump"
    )
    _, act_out, _ = host_sh(
        "dumpsys activity activities | grep -E 'Task\\{|mBounds=|topResumedActivity='"
    )
    a11y_wins = api_req("/windows", timeout=2).get("windows", [])

    desks = {}
    cur_desk = None
    in_user10 = False
    for line in wm_out.splitlines():
        s = line.strip()
        if s == "userId=10":
            in_user10 = True
        elif s.startswith("userId=") and s != "userId=10":
            in_user10 = False
        if not in_user10:
            continue
        m = re.match(r"Desk #(\d+):", s)
        if m:
            cur_desk = int(m.group(1))
            desks[cur_desk] = {"active": [], "visible": [], "zorder": [], "minimized": []}
            continue
        if cur_desk is not None:
            for key, field in [
                ("activeTasks=", "active"),
                ("visibleTasks=", "visible"),
                ("freeformTasksInZOrder=", "zorder"),
                ("minimizedTasks=", "minimized"),
            ]:
                if s.startswith(key):
                    nums = [int(x) for x in re.findall(r"\d+", s)]
                    desks[cur_desk][field] = nums

    tasks = {}
    cur_tid = None
    top_resumed_tid = None
    for line in act_out.splitlines():
        mt = re.search(
            r"\* Task\{[0-9a-f]+ #(\d+)(?: name=(\S+))? type=(\S+).*?(?:A=\d+:(\S+)|I=(\S+)).*?U=(\d+).*?(?:rootTaskId=(\d+))?.*?visible=(true|false).*?mode=(\S+)",
            line,
        )
        if mt:
            tid = int(mt.group(1))
            ttype = mt.group(3)
            pkg = mt.group(4) or (mt.group(5).split("/")[0] if mt.group(5) else "")
            if pkg.endswith(".root"):
                pkg = pkg[:-5]
            uid = int(mt.group(6))
            root_id = int(mt.group(7)) if mt.group(7) else None
            vis = mt.group(8) == "true"
            mode = mt.group(9)
            cur_tid = tid
            if ttype == "standard" and uid == int(USER_ID) and pkg:
                prev = tasks.get(tid)
                tasks[tid] = {
                    "taskId": tid,
                    "pkg": pkg,
                    "rootTaskId": root_id if root_id is not None else (prev["rootTaskId"] if prev else None),
                    "visible": vis,
                    "mode": mode,
                    "bounds": prev["bounds"] if prev else None,
                    "title": prev["title"] if prev else "",
                    "deskId": prev["deskId"] if prev else None,
                    "displayId": prev["displayId"] if prev else 0,
                    "minimized": prev["minimized"] if prev else False,
                    "focused": prev["focused"] if prev else False,
                    "zIndex": prev["zIndex"] if prev else 999,
                }
            continue
        if cur_tid in tasks:
            mb = re.search(r"mBounds=Rect\((-?\d+),\s*(-?\d+)\s*-\s*(-?\d+),\s*(-?\d+)\)", line)
            if mb and tasks[cur_tid]["bounds"] is None:
                tasks[cur_tid]["bounds"] = [int(mb.group(i)) for i in range(1, 5)]
        mr = re.search(r"topResumedActivity=ActivityRecord\{.*\st(\d+)\}", line)
        if mr:
            top_resumed_tid = int(mr.group(1))

    for desk_id, dinfo in desks.items():
        for idx, tid in enumerate(dinfo["zorder"]):
            if tid in tasks:
                tasks[tid]["deskId"] = desk_id
                tasks[tid]["zIndex"] = idx
        for tid in dinfo["minimized"]:
            if tid in tasks:
                tasks[tid]["deskId"] = desk_id
                tasks[tid]["minimized"] = True
        for tid in dinfo["active"]:
            if tid in tasks and tasks[tid]["deskId"] is None:
                tasks[tid]["deskId"] = desk_id

    for w in a11y_wins:
        if w.get("type") != "application":
            continue
        wpkg = w.get("pkg", "")
        for t in tasks.values():
            if t["pkg"] == wpkg and not t["minimized"]:
                t["displayId"] = w.get("displayId", t["displayId"])
                if w.get("title"):
                    t["title"] = w["title"]
                if w.get("focused") or w.get("active"):
                    t["focused"] = True
                if t["bounds"] is None and w.get("bounds"):
                    t["bounds"] = w["bounds"]

    if top_resumed_tid in tasks:
        tasks[top_resumed_tid]["focused"] = True

    result = sorted(tasks.values(), key=lambda x: (x["displayId"], x["minimized"], x["zIndex"], -x["taskId"]))
    return desks, result


def find_task(query, display_id=None):
    _, tasks = get_desktop_tasks()
    if display_id is not None and display_id >= 0:
        tasks = [t for t in tasks if t["displayId"] == display_id]
    if not tasks:
        return None
    if not query:
        for t in tasks:
            if t["focused"]:
                return t
        return tasks[0]
    if str(query).isdigit():
        tid = int(query)
        for t in tasks:
            if t["taskId"] == tid:
                return t
    q = resolve_pkg_query(query).lower()
    for t in tasks:
        if t["pkg"].lower() == q:
            return t
    for t in tasks:
        if q in t["pkg"].lower() or q in t.get("title", "").lower():
            return t
    return None


def send_keycombo(combo_str, display_id=-1):
    parts = [p.strip().lower() for p in combo_str.split("+") if p.strip()]
    codes = []
    for p in parts:
        if p.isdigit():
            codes.append(int(p))
        elif p in KEYCODES:
            codes.append(KEYCODES[p])
        else:
            raise ValueError(f"Unknown key: {p}")
    dflag = f"-d {display_id} " if display_id is not None and display_id >= 0 else ""
    if len(codes) == 1:
        host_sh(f"input {dflag}keyevent {codes[0]}")
    else:
        joined = " ".join(str(c) for c in codes)
        host_sh(f"input {dflag}keycombination {joined}")
    return codes


# ----------------- Workspace Commands -----------------

def get_tasks_on_display(display_id):
    """Return list of (taskId, pkg) strictly inside Display #<display_id>."""
    _, act_out, _ = host_sh("dumpsys activity activities | grep -E '^  Display #|^Display #|topDisplayFocusedRootTask|Task\\{'")
    in_disp = False
    found = []
    seen = set()
    for line in act_out.splitlines():
        s = line.strip()
        if s.startswith(f"Display #{display_id} "):
            in_disp = True
            continue
        if in_disp:
            if s.startswith("Display #") or s.startswith("topDisplayFocusedRootTask"):
                break
            mt = re.search(r"\* Task\{[0-9a-f]+ #(\d+).*?type=standard.*?(?:A=\d+:(\S+)|I=(\S+))", line)
            if mt:
                tid = int(mt.group(1))
                pkg = mt.group(2) or (mt.group(3).split("/")[0] if mt.group(3) else "")
                if pkg.endswith(".root"):
                    pkg = pkg[:-5]
                if tid not in seen:
                    seen.add(tid)
                    found.append((tid, pkg))
    return found


def clear_workspace_apps():
    st = ws_req("/status", timeout=2)
    if not st.get("ok") or st.get("displayId", -1) <= 0:
        return []
    did = st["displayId"]
    cleared = []

    # 1. Surgically remove ONLY tasks living on Display #<did> (never touches same-package apps on Display #0!)
    disp_tasks = get_tasks_on_display(did)
    for tid, pkg in disp_tasks:
        host_sh(f"cmd activity stack remove {tid}")
        cleared.append(f"{pkg}#{tid}" if pkg else f"task#{tid}")
    if disp_tasks:
        time.sleep(0.3)

    # 2. Fallback: if any app window still lingers on Display #<did> and is NOT open on Display #0, force-stop it
    main_pkgs = {
        w.get("pkg") for w in api_req("/windows?display=0", timeout=2).get("windows", [])
        if w.get("type") == "application" and w.get("pkg")
    }
    leftover = sorted({
        w.get("pkg") for w in api_req(f"/windows?display={did}", timeout=2).get("windows", [])
        if w.get("type") == "application"
        and w.get("pkg")
        and w.get("pkg") != "com.google.android.apps.nexuslauncher"
        and w.get("pkg") not in main_pkgs
    })
    for pkg in leftover:
        host_sh(f"am force-stop --user {USER_ID} '{pkg}'")
        cleared.append(pkg)
    if leftover:
        time.sleep(0.3)
    return cleared


def cmd_ws(args):
    action = args.action.lower()
    if action == "start":
        w, h = None, None
        if args.size:
            m = re.match(r"(\d+)[xX](\d+)", args.size)
            if m:
                w, h = int(m.group(1)), int(m.group(2))
        st = ensure_workspace(auto_start=True, width=w, height=h, dpi=args.dpi, decor=args.decor)
        print(json.dumps(st, ensure_ascii=False, indent=2 if not args.compact else None))
        if not st.get("ok"):
            sys.exit(1)
        return
    if action == "clear":
        cleared = clear_workspace_apps()
        st = ws_req("/status", timeout=2)
        print(json.dumps({"ok": True, "cleared": cleared, "displayId": st.get("displayId"), "keptAlive": bool(st.get("ok"))}, ensure_ascii=False))
        return
    if action == "stop":
        clear_workspace_apps()
        proc = subprocess.run([WS_SCRIPT, "stop"], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        print(proc.stdout.strip() or proc.stderr.strip())
        return
    if action == "restart":
        clear_workspace_apps()
        w, h = None, None
        if args.size:
            m = re.match(r"(\d+)[xX](\d+)", args.size)
            if m:
                w, h = int(m.group(1)), int(m.group(2))
        cmd = [WS_SCRIPT, "restart"]
        if w and h:
            cmd += ["--width", str(w), "--height", str(h)]
        if args.dpi:
            cmd += ["--dpi", str(args.dpi)]
        if args.decor:
            cmd += ["--decor"]
        proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        print(proc.stdout.strip() or proc.stderr.strip())
        return
    if action == "status":
        st = ws_req("/status", timeout=2)
        if not st.get("ok"):
            print(json.dumps({"ok": False, "running": False}, indent=2))
            return
        did = st["displayId"]
        wins = api_req(f"/windows?display={did}", timeout=2).get("windows", [])
        apps = [w for w in wins if w.get("type") == "application" and w.get("pkg")]
        out = {**st, "apps": [{"pkg": w["pkg"], "title": w["title"], "bounds": w["bounds"]} for w in apps]}
        print(json.dumps(out, ensure_ascii=False, indent=2))
        return
    if action == "snap":
        st = ensure_workspace(auto_start=False)
        if not st.get("ok"):
            print("Workspace is not running. Start with: pilot ws start", file=sys.stderr)
            sys.exit(1)
        out_path = args.out or "/tmp/pilot_ws.png"
        urllib.request.urlretrieve(WS_URL + "/frame.png", out_path)
        print(json.dumps({"ok": True, "displayId": st["displayId"], "path": out_path, "size": f"{st['width']}x{st['height']}"}))
        if args.push:
            subprocess.run(["canvas-push", out_path, "--title", f"Agent 后台桌面 (Display #{st['displayId']})", "--note", f"{st['width']}x{st['height']} 实时快照"])
        return
    if action == "watch":
        st = ensure_workspace(auto_start=True)
        if not st.get("ok"):
            print("Failed to start workspace:", st, file=sys.stderr)
            sys.exit(1)
        html = urllib.request.urlopen(WS_URL + "/view", timeout=3).read().decode("utf-8")
        viewer_path = "/tmp/pilot_ws_viewer.html"
        with open(viewer_path, "w", encoding="utf-8") as f:
            f.write(html)
        subprocess.run([
            "canvas-push", viewer_path,
            "--type", "html",
            "--title", "Agent 后台工作区",
            "--note", f"纯净无装饰实时视图 · {st['width']}×{st['height']} · 随时可关",
        ])
        print(json.dumps({"ok": True, "displayId": st["displayId"], "viewerUrl": WS_URL + "/view"}))
        return


# ----------------- Core Commands -----------------

def cmd_status(args):
    h = ensure_bridge(auto_enable=True)
    ws = ws_req("/status", timeout=2)
    desks, tasks = get_desktop_tasks()
    area = get_work_area(0)
    out = {
        "bridge": h,
        "workspace": ws if ws.get("ok") else {"running": False},
        "mainWorkArea": list(area),
        "desks": desks,
        "tasksCount": len(tasks),
    }
    if args.json:
        print(json.dumps(out, ensure_ascii=False, indent=2))
        return
    print(f"Agent Pilot Bridge : {'ONLINE' if h.get('ok') else 'OFFLINE'} (v{h.get('version','?')}, 127.0.0.1:7689, pid={h.get('pid')}, displays={h.get('displays')})")
    if ws.get("ok"):
        print(f"AI Bg Workspace   : ONLINE (Display #{ws['displayId']}, {ws['width']}x{ws['height']}@{ws['dpi']}dpi, frames={ws['frameCount']}, 127.0.0.1:7691)")
    else:
        print("AI Bg Workspace   : STOPPED (auto-starts on --bg or 'pilot ws start')")
    print(f"Main Work Area    : {area[0]},{area[1]} -> {area[2]},{area[3]} ({area[2]-area[0]}x{area[3]-area[1]})")
    print(f"Open App Tasks    : {len(tasks)}")
    for t in tasks:
        st = "FOCUSED" if t["focused"] else ("MIN" if t["minimized"] else "VIS")
        print(f"  #{t['taskId']} [d{t['displayId']}|{st:7s}] desk={t['deskId']} {t['pkg']} {t['title']!r} bounds={t['bounds']}")


def cmd_windows(args):
    ensure_bridge(auto_enable=True)
    did = resolve_display_id(args, auto_start_ws=False, default_display=-1)
    qs = f"?display={did}" if did >= 0 else ""
    a11y = api_req("/windows" + qs, timeout=2).get("windows", [])
    desks, tasks = get_desktop_tasks()
    if did >= 0:
        tasks = [t for t in tasks if t["displayId"] == did]
    if args.json:
        print(json.dumps({"displayFilter": did, "desks": desks, "tasks": tasks, "a11yWindows": a11y}, ensure_ascii=False, indent=2))
        return
    if did <= 0:
        print("=== Desktop App Tasks ===")
        for t in tasks:
            st = "FOCUSED" if t["focused"] else ("MINIMIZED" if t["minimized"] else "VISIBLE")
            print(f"  task={t['taskId']} d={t['displayId']} desk={t['deskId']} [{st:9s}] {t['pkg']} title={t['title']!r} bounds={t['bounds']}")
    if args.all or did > 0:
        print("\n=== Live Accessibility Windows ===")
        for w in a11y:
            print(f"  d={w['displayId']} win={w['id']} [{w['type']:11s}] active={w['active']} focused={w['focused']} {w['pkg']} {w['title']!r} bounds={w['bounds']}")


def cmd_tree(args):
    ensure_bridge(auto_enable=True)
    did = resolve_display_id(args, auto_start_ws=False, default_display=-1)
    params = {}
    if did >= 0:
        params["display"] = str(did)
    if args.app:
        params["pkg"] = resolve_pkg_query(args.app)
    if args.win is not None:
        params["win"] = str(args.win)
    if args.all:
        params["all"] = "1"
    if args.interactive:
        params["interactive"] = "1"
    if args.system:
        params["system"] = "1"
    if args.max:
        params["max"] = str(args.max)
    qs = ("?" + urllib.parse.urlencode(params)) if params else ""
    res = api_req("/tree" + qs)
    if args.json:
        print(json.dumps(res, ensure_ascii=False, indent=2))
        return
    if not res.get("ok"):
        print("ERROR:", res)
        sys.exit(1)
    dlabel = f"display={did}" if did >= 0 else "all-displays"
    print(f"[tree] {res.get('totalNodes')} nodes in {res.get('elapsedMs')}ms ({dlabel})")
    for w in res.get("windows", []):
        tag = "FOCUSED" if w.get("focused") else ("ACTIVE" if w.get("active") else w.get("type", ""))
        print(f"\n=== [d{w.get('displayId',0)}] WIN #{w['id']} [{tag}] {w.get('pkg')} {w.get('title','')!r} bounds={w.get('bounds')} ({w.get('nodesCount')} nodes) ===")
        for n in w.get("nodes", []):
            flags = ",".join(n.get("flags", []))
            parts = [f"#{n['n']:<3d}", f"{n.get('cls',''):<14s}"]
            if n.get("text"):
                t = n["text"].replace("\n", "\\n")
                if len(t) > 60:
                    t = t[:57] + "..."
                parts.append(f'"{t}"')
            if n.get("desc") and n.get("desc") != n.get("text"):
                d = n["desc"].replace("\n", "\\n")
                if len(d) > 40:
                    d = d[:37] + "..."
                parts.append(f'desc="{d}"')
            if n.get("hint"):
                parts.append(f'hint="{n["hint"]}"')
            if n.get("id"):
                parts.append(f'id={n["id"]}')
            if flags:
                parts.append(f"[{flags}]")
            parts.append(f"({n['cx']},{n['cy']})")
            print("  " + " ".join(parts))


def cmd_click(args):
    ensure_bridge(auto_enable=True)
    did = resolve_display_id(args, auto_start_ws=False, default_display=-1)
    if args.app and args.focus and did <= 0:
        t = find_task(args.app, display_id=0)
        if t:
            host_sh(f"dumpsys activity service com.android.systemui/.SystemUIService WMShell desktopmode moveTaskToFront {t['taskId']}")
            time.sleep(0.2)
    body = {"action": "long_click" if args.long else "click", "fallbackTap": not args.no_fallback}
    if did >= 0:
        body["displayId"] = did
    if args.target and args.target.lstrip("#").isdigit():
        body["n"] = int(args.target.lstrip("#"))
    elif args.target:
        body["textContains"] = args.target
    if args.app:
        body["pkg"] = resolve_pkg_query(args.app)
    if args.text:
        body["text"] = args.text
    if args.contains:
        body["textContains"] = args.contains
    if args.desc:
        body["desc"] = args.desc
    if args.id:
        body["id"] = args.id
    if args.index is not None:
        body["index"] = args.index
    res = api_req("/act", body)
    print(json.dumps(res, ensure_ascii=False))
    if not res.get("ok"):
        sys.exit(1)


def cmd_type(args):
    ensure_bridge(auto_enable=True)
    did = resolve_display_id(args, auto_start_ws=False, default_display=-1)
    if args.app and args.focus and did <= 0:
        t = find_task(args.app, display_id=0)
        if t:
            host_sh(f"dumpsys activity service com.android.systemui/.SystemUIService WMShell desktopmode moveTaskToFront {t['taskId']}")
            time.sleep(0.2)
    body = {
        "text": args.text,
        "mode": "paste" if args.paste else ("set_text" if args.set_text else "auto"),
        "append": args.append,
        "submit": args.submit,
        "restoreClipboard": not args.keep_clip,
    }
    if did >= 0:
        body["displayId"] = did
    if args.target and args.target.lstrip("#").isdigit():
        body["n"] = int(args.target.lstrip("#"))
    elif args.target:
        body["textFilter"] = args.target
    if args.app:
        body["pkg"] = resolve_pkg_query(args.app)
    if args.id:
        body["id"] = args.id
    if args.hint:
        body["hint"] = args.hint
    res = api_req("/type", body)
    out_did = res.get("displayId", did if did >= 0 else 0)
    if res.get("needCtrlV"):
        time.sleep(0.08)
        send_keycombo("ctrl+v", display_id=out_did)
        res["ctrlVSent"] = True
        res["ok"] = True
    if res.get("needEnter"):
        time.sleep(0.08)
        send_keycombo("enter", display_id=out_did)
        res["enterSent"] = True
        res["submitted"] = True
    print(json.dumps(res, ensure_ascii=False))
    if not res.get("ok"):
        sys.exit(1)


def cmd_scroll(args):
    ensure_bridge(auto_enable=True)
    did = resolve_display_id(args, auto_start_ws=False, default_display=-1)
    direction = args.direction.lower()
    if args.wheel:
        target_d = did if did >= 0 else 0
        area = get_work_area(target_d)
        cx, cy = (area[0] + area[2]) // 2, (area[1] + area[3]) // 2
        if args.app:
            t = find_task(args.app, display_id=target_d)
            if t and t.get("bounds"):
                b = t["bounds"]
                cx, cy = (b[0] + b[2]) // 2, (b[1] + b[3]) // 2
        delta = -args.steps * 3 if direction == "down" else (args.steps * 3 if direction == "up" else 0)
        hdelta = -args.steps * 3 if direction == "right" else (args.steps * 3 if direction == "left" else 0)
        ok = True
        err_msg = ""
        if delta != 0:
            ok, err_msg = run_input_cmd(f"input mouse -d {target_d} scroll {cx} {cy} --axis VSCROLL,{delta}")
        if ok and hdelta != 0:
            ok, err_msg = run_input_cmd(f"input mouse -d {target_d} scroll {cx} {cy} --axis HSCROLL,{hdelta}")
        if not ok:
            print(json.dumps({"ok": False, "displayId": target_d, "method": "mouse_wheel", "at": [cx, cy], "error": err_msg}, ensure_ascii=False))
            sys.exit(1)
        print(json.dumps({"ok": True, "displayId": target_d, "method": "mouse_wheel", "at": [cx, cy]}))
        return

    body = {"action": f"scroll_{direction}"}
    if did >= 0:
        body["displayId"] = did
    if args.target and args.target.lstrip("#").isdigit():
        body["n"] = int(args.target.lstrip("#"))
    if args.app:
        body["pkg"] = resolve_pkg_query(args.app)
    res = None
    for _ in range(max(1, args.steps)):
        res = api_req("/act", body)
        if not res.get("ok"):
            break
        if args.steps > 1:
            time.sleep(0.18)
    print(json.dumps(res, ensure_ascii=False))


def cmd_wait(args):
    ensure_bridge(auto_enable=True)
    did = resolve_display_id(args, auto_start_ws=False, default_display=-1)
    body = {"timeoutMs": int(args.timeout * 1000), "gone": args.gone}
    if did >= 0:
        body["displayId"] = did
    if args.app:
        body["pkg"] = resolve_pkg_query(args.app)
    if args.text:
        body["text"] = args.text
    if args.contains:
        body["textContains"] = args.contains
    if args.id:
        body["id"] = args.id
    if args.desc:
        body["desc"] = args.desc
    res = api_req("/wait", body, timeout=args.timeout + 5)
    print(json.dumps(res, ensure_ascii=False))
    if not res.get("ok"):
        sys.exit(1)


def cmd_events(args):
    ensure_bridge(auto_enable=True)
    res = api_req(f"/events?limit={args.limit}")
    if args.json:
        print(json.dumps(res, ensure_ascii=False, indent=2))
        return
    for ev in res.get("events", []):
        ts = time.strftime("%H:%M:%S", time.localtime(ev.get("ts", 0) / 1000.0))
        print(f"  [{ts}] {ev.get('type',''):22s} {ev.get('pkg','')} {ev.get('cls','')} text={ev.get('text','')!r}")


def cmd_clip(args):
    ensure_bridge(auto_enable=True)
    if args.action == "get":
        res = api_req("/clipboard")
        print(res.get("text", "") if not args.json else json.dumps(res, ensure_ascii=False))
    else:
        res = api_req("/clipboard", {"text": args.text or ""})
        print(json.dumps(res, ensure_ascii=False))


def cmd_key(args):
    did = resolve_display_id(args, auto_start_ws=False, default_display=-1)
    name = args.combo.lower()
    # Global actions only apply to main display; for background display send display-scoped keyevent!
    if did <= 0 and name in ("allapps", "all_apps", "notifications", "quick_settings", "dismiss_notifications", "recents", "home", "back"):
        ensure_bridge(auto_enable=True)
        act = "all_apps" if name == "allapps" else name
        res = api_req("/global", {"action": act})
        print(json.dumps(res, ensure_ascii=False))
        return
    codes = send_keycombo(args.combo, display_id=did)
    print(json.dumps({"ok": True, "displayId": did, "combo": args.combo, "keycodes": codes}))


def _parse_stroke_points(tokens):
    pts = []
    nums = []
    for tok in tokens:
        t = tok.strip()
        if not t:
            continue
        if "," in t:
            if nums:
                raise ValueError("Cannot mix x,y pairs with bare coordinate numbers")
            parts = [p.strip() for p in t.split(",") if p.strip() != ""]
            if len(parts) != 2:
                raise ValueError(f"Invalid coordinate pair: {t}")
            pts.append([float(parts[0]), float(parts[1])])
        else:
            nums.append(float(t))
    if nums:
        if len(nums) % 2 != 0:
            raise ValueError("Coordinate list must contain an even number of values")
        for i in range(0, len(nums), 2):
            pts.append([nums[i], nums[i + 1]])
    if len(pts) < 2:
        raise ValueError("stroke requires at least 2 points")
    return pts


def _parse_stylus_points(tokens, default_pressure=None, default_tilt=None):
    """Parse points like x,y or x,y:pressure or x,y:pressure:tilt (also bare x y pairs)."""
    pts = []
    nums = []
    for tok in tokens:
        t = tok.strip()
        if not t:
            continue
        if "," in t:
            if nums:
                raise ValueError("Cannot mix x,y pairs with bare coordinate numbers")
            if ":" in t:
                xy_part, *extra = t.split(":")
            else:
                xy_part, extra = t, []
            xy = [p.strip() for p in xy_part.split(",") if p.strip() != ""]
            if len(xy) != 2:
                raise ValueError(f"Invalid point: {t}")
            pt = [float(xy[0]), float(xy[1])]
            if len(extra) >= 1 and extra[0].strip() != "":
                pt.append(float(extra[0]))
            elif default_pressure is not None:
                pt.append(float(default_pressure))
            if len(extra) >= 2 and extra[1].strip() != "":
                pt.append(float(extra[1]))
            elif default_tilt is not None and len(pt) == 3:
                pt.append(float(default_tilt))
            pts.append(pt)
        else:
            nums.append(float(t))
    if nums:
        if len(nums) % 2 != 0:
            raise ValueError("Coordinate list must contain an even number of values")
        for i in range(0, len(nums), 2):
            pt = [nums[i], nums[i + 1]]
            if default_pressure is not None:
                pt.append(float(default_pressure))
            pts.append(pt)
    return pts


def _ws_input_inject(payload, auto_start=False):
    st = ws_req("/status", timeout=1.0)
    if not (st.get("ok") and st.get("inputInjection")):
        if not auto_start:
            return None
        ensure_workspace(auto_start=True)
        st = ws_req("/status", timeout=1.5)
        if not (st.get("ok") and st.get("inputInjection")):
            return None
    return ws_req("/input", payload, timeout=15)


def cmd_stylus(args):
    did = resolve_display_id(args, auto_start_ws=True, default_display=0)
    op = args.op.lower()
    if op == "hover":
        x, y = float(args.coords[0]), float(args.coords[1])
        payload = {"kind": "stylus_hover", "displayId": did, "x": x, "y": y, "tilt": args.tilt}
        if args.meta:
            payload["meta"] = args.meta
        res = _ws_input_inject(payload, auto_start=True)
    elif op == "tap":
        x, y = float(args.coords[0]), float(args.coords[1])
        payload = {"kind": "stylus_tap", "displayId": did, "x": x, "y": y, "pressure": args.pressure, "tilt": args.tilt}
        if args.duration:
            payload["durationMs"] = args.duration
        if args.meta:
            payload["meta"] = args.meta
        res = _ws_input_inject(payload, auto_start=True)
    elif op == "stroke":
        pts = _parse_stylus_points(args.coords)
        if len(pts) < 2:
            raise ValueError("stylus stroke requires at least 2 points")
        payload = {
            "kind": "stylus_stroke",
            "displayId": did,
            "points": pts,
            "pressure": args.pressure,
            "tilt": args.tilt,
            "smooth": not args.sharp,
            "taper": args.taper,
            "hoverBefore": not args.no_hover,
        }
        if args.duration:
            payload["durationMs"] = args.duration
        if args.meta:
            payload["meta"] = args.meta
        res = _ws_input_inject(payload, auto_start=True)
    else:
        res = {"ok": False, "error": f"unknown_stylus_op:{op}"}
    if not res:
        res = {"ok": False, "error": "workspace_input_daemon_unavailable"}
    print(json.dumps(res, ensure_ascii=False))
    if not res.get("ok"):
        sys.exit(1)


def cmd_mouse(args):
    did = resolve_display_id(args, auto_start_ws=False, default_display=0)
    op = args.op.lower()
    meta = getattr(args, "meta", None) or ""
    button = getattr(args, "button", None) or "left"

    if op == "click":
        x, y = float(args.coords[0]), float(args.coords[1])
        clicks = int(float(args.coords[2])) if len(args.coords) > 2 else 1
        res = _ws_input_inject(
            {"kind": "mouse_click", "displayId": did, "x": x, "y": y, "button": button, "clicks": clicks, "meta": meta},
            auto_start=True,
        )
        print(json.dumps(res or {"ok": False, "error": "input_daemon_unavailable"}, ensure_ascii=False))
        if not (res and res.get("ok")):
            sys.exit(1)
        return
    if op == "tap":
        if meta or button != "left":
            x, y = float(args.coords[0]), float(args.coords[1])
            res = _ws_input_inject(
                {"kind": "mouse_click", "displayId": did, "x": x, "y": y, "button": button, "clicks": 1, "meta": meta},
                auto_start=True,
            )
            print(json.dumps(res or {"ok": False, "error": "input_daemon_unavailable"}, ensure_ascii=False))
            if not (res and res.get("ok")):
                sys.exit(1)
            return
        ensure_bridge(auto_enable=True)
        payload = {"kind": "tap", "displayId": did, "x": int(float(args.coords[0])), "y": int(float(args.coords[1]))}
        if args.duration:
            payload["durationMs"] = args.duration
        res = api_req("/gesture", payload)
        print(json.dumps(res, ensure_ascii=False))
        if not res.get("ok"):
            sys.exit(1)
    elif op == "dclick":
        ensure_bridge(auto_enable=True)
        res = api_req("/gesture", {"kind": "double_tap", "displayId": did, "x": int(float(args.coords[0])), "y": int(float(args.coords[1]))})
        print(json.dumps(res, ensure_ascii=False))
        if not res.get("ok"):
            sys.exit(1)
    elif op == "long":
        ensure_bridge(auto_enable=True)
        payload = {"kind": "long_press", "displayId": did, "x": int(float(args.coords[0])), "y": int(float(args.coords[1]))}
        if args.duration:
            payload["durationMs"] = args.duration
        res = api_req("/gesture", payload)
        print(json.dumps(res, ensure_ascii=False))
        if not res.get("ok"):
            sys.exit(1)
    elif op == "swipe":
        ensure_bridge(auto_enable=True)
        x1, y1, x2, y2 = [int(float(v)) for v in args.coords[:4]]
        dur = args.duration if args.duration else (int(float(args.coords[4])) if len(args.coords) > 4 else 220)
        res = api_req("/gesture", {"kind": "swipe", "displayId": did, "x1": x1, "y1": y1, "x2": x2, "y2": y2, "durationMs": dur})
        print(json.dumps(res, ensure_ascii=False))
        if not res.get("ok"):
            sys.exit(1)
    elif op == "stroke":
        ensure_bridge(auto_enable=True)
        pts = _parse_stroke_points(args.coords)
        payload = {"kind": "stroke", "displayId": did, "points": pts, "smooth": not args.sharp}
        if args.duration:
            payload["durationMs"] = args.duration
        res = api_req("/gesture", payload)
        print(json.dumps(res, ensure_ascii=False))
        if not res.get("ok"):
            sys.exit(1)
    elif op == "drag":
        x1, y1, x2, y2 = [float(v) for v in args.coords[:4]]
        dur = args.duration if args.duration else (int(float(args.coords[4])) if len(args.coords) > 4 else 280)
        # Prefer true desktop TOOL_TYPE_MOUSE button-hold drag via workspace daemon (supports Shift/Ctrl+drag!)
        ws_res = _ws_input_inject(
            {"kind": "mouse_drag", "displayId": did, "x1": x1, "y1": y1, "x2": x2, "y2": y2, "button": button, "durationMs": dur, "meta": meta},
            auto_start=bool(meta or button != "left"),
        )
        if ws_res and ws_res.get("ok"):
            print(json.dumps({"ok": True, "displayId": did, "op": "drag", "method": "mouse_inject", "button": button, "meta": meta, "from": [x1, y1], "to": [x2, y2]}))
            return
        ok, err_msg = run_input_cmd(f"input touchscreen -d {did} draganddrop {int(x1)} {int(y1)} {int(x2)} {int(y2)} {dur}")
        if not ok:
            print(json.dumps({"ok": False, "displayId": did, "op": "drag", "from": [x1, y1], "to": [x2, y2], "error": err_msg}, ensure_ascii=False))
            sys.exit(1)
        print(json.dumps({"ok": True, "displayId": did, "op": "drag", "method": "shell_draganddrop", "from": [x1, y1], "to": [x2, y2]}))
    elif op == "hover":
        x, y = float(args.coords[0]), float(args.coords[1])
        ws_res = _ws_input_inject({"kind": "mouse_move", "displayId": did, "x": x, "y": y, "meta": meta}, auto_start=bool(meta))
        if ws_res and ws_res.get("ok"):
            print(json.dumps({"ok": True, "displayId": did, "op": "hover", "method": "mouse_inject", "at": [x, y]}))
            return
        ok, err_msg = run_input_cmd(f"input mouse -d {did} motionevent MOVE {int(x)} {int(y)}")
        if not ok:
            print(json.dumps({"ok": False, "displayId": did, "op": "hover", "at": [x, y], "error": err_msg}, ensure_ascii=False))
            sys.exit(1)
        print(json.dumps({"ok": True, "displayId": did, "op": "hover", "at": [x, y]}))
    elif op == "rclick":
        x, y = float(args.coords[0]), float(args.coords[1])
        ws_res = _ws_input_inject({"kind": "mouse_click", "displayId": did, "x": x, "y": y, "button": "right", "clicks": 1, "meta": meta}, auto_start=False)
        if ws_res and ws_res.get("ok"):
            print(json.dumps({"ok": True, "displayId": did, "op": "rclick", "method": "mouse_inject", "at": [x, y]}))
            return
        ok, err_msg = run_input_cmd(f"input mouse -d {did} motionevent MOVE {int(x)} {int(y)} && input -d {did} keyevent 82")
        if not ok:
            print(json.dumps({"ok": False, "displayId": did, "op": "rclick", "at": [x, y], "error": err_msg}, ensure_ascii=False))
            sys.exit(1)
        print(json.dumps({"ok": True, "displayId": did, "op": "rclick", "at": [x, y]}))
    elif op == "wheel":
        x, y, v = float(args.coords[0]), float(args.coords[1]), float(args.coords[2])
        h = float(args.coords[3]) if len(args.coords) > 3 else 0.0
        ws_res = _ws_input_inject({"kind": "mouse_scroll", "displayId": did, "x": x, "y": y, "vscroll": v, "hscroll": h, "meta": meta}, auto_start=bool(meta or h != 0.0))
        if ws_res and ws_res.get("ok"):
            print(json.dumps({"ok": True, "displayId": did, "op": "wheel", "method": "mouse_inject", "at": [x, y], "vscroll": v, "hscroll": h, "meta": meta}))
            return
        ok, err_msg = run_input_cmd(f"input mouse -d {did} scroll {int(x)} {int(y)} --axis VSCROLL,{v}")
        if not ok:
            print(json.dumps({"ok": False, "displayId": did, "op": "wheel", "at": [x, y], "vscroll": v, "error": err_msg}, ensure_ascii=False))
            sys.exit(1)
        print(json.dumps({"ok": True, "displayId": did, "op": "wheel", "at": [x, y], "vscroll": v}))


def cmd_focus(args):
    t = find_task(args.query)
    if not t:
        print(json.dumps({"ok": False, "error": "task_not_found", "query": args.query}))
        sys.exit(1)
    host_sh(f"dumpsys activity service com.android.systemui/.SystemUIService WMShell desktopmode moveTaskToFront {t['taskId']}")
    print(json.dumps({"ok": True, "taskId": t["taskId"], "pkg": t["pkg"], "title": t["title"]}))


def cmd_resize(args):
    t = find_task(args.query)
    if not t:
        print(json.dumps({"ok": False, "error": "task_not_found", "query": args.query}))
        sys.exit(1)
    vals = [int(v) for v in re.split(r"[,\s]+", args.bounds.strip())]
    if len(vals) != 4:
        print("Bounds must be L,T,R,B", file=sys.stderr)
        sys.exit(1)
    l, top, r, b = vals
    host_sh(f"dumpsys activity service com.android.systemui/.SystemUIService WMShell desktopmode moveTaskToFront {t['taskId']}")
    host_sh(f"cmd activity task resize {t['taskId']} {l} {top} {r} {b}")
    print(json.dumps({"ok": True, "taskId": t["taskId"], "pkg": t["pkg"], "bounds": [l, top, r, b]}))


def compute_tile_rect(preset, area, ratio=0.5):
    l, t, r, b = area
    w = r - l
    h = b - t
    pad = 8
    mx = l + int(w * ratio)
    my = t + h // 2
    p = preset.lower()
    if p == "left":
        return [l + pad, t + pad, mx - pad // 2, b - pad]
    if p == "right":
        return [mx + pad // 2, t + pad, r - pad, b - pad]
    if p == "top-left":
        return [l + pad, t + pad, mx - pad // 2, my - pad // 2]
    if p == "top-right":
        return [mx + pad // 2, t + pad, r - pad, my - pad // 2]
    if p == "bottom-left":
        return [l + pad, my + pad // 2, mx - pad // 2, b - pad]
    if p == "bottom-right":
        return [mx + pad // 2, my + pad // 2, r - pad, b - pad]
    if p == "max":
        return [l, t, r, b]
    if p == "center":
        cw, ch = int(w * 0.68), int(h * 0.82)
        cl = l + (w - cw) // 2
        ct = t + (h - ch) // 2
        return [cl, ct, cl + cw, ct + ch]
    raise ValueError(f"Unknown tile preset: {preset}")


def cmd_tile(args):
    area = get_work_area(0)
    if args.preset.lower() == "split":
        if not args.query2:
            print("split requires two app queries: pilot tile split <app1> <app2>", file=sys.stderr)
            sys.exit(1)
        t1 = find_task(args.query, display_id=0)
        t2 = find_task(args.query2, display_id=0)
        if not t1 or not t2:
            print(json.dumps({"ok": False, "error": "task_not_found", "t1": bool(t1), "t2": bool(t2)}))
            sys.exit(1)
        r1 = compute_tile_rect("left", area, args.ratio)
        r2 = compute_tile_rect("right", area, args.ratio)
        host_sh(
            f"dumpsys activity service com.android.systemui/.SystemUIService WMShell desktopmode moveTaskToFront {t1['taskId']}; "
            f"cmd activity task resize {t1['taskId']} {r1[0]} {r1[1]} {r1[2]} {r1[3]}; "
            f"dumpsys activity service com.android.systemui/.SystemUIService WMShell desktopmode moveTaskToFront {t2['taskId']}; "
            f"cmd activity task resize {t2['taskId']} {r2[0]} {r2[1]} {r2[2]} {r2[3]}"
        )
        print(json.dumps({"ok": True, "left": {"taskId": t1["taskId"], "pkg": t1["pkg"], "bounds": r1}, "right": {"taskId": t2["taskId"], "pkg": t2["pkg"], "bounds": r2}}))
        return

    t = find_task(args.query, display_id=0)
    if not t:
        print(json.dumps({"ok": False, "error": "task_not_found", "query": args.query}))
        sys.exit(1)
    rect = compute_tile_rect(args.preset, area, args.ratio)
    host_sh(
        f"dumpsys activity service com.android.systemui/.SystemUIService WMShell desktopmode moveTaskToFront {t['taskId']}; "
        f"cmd activity task resize {t['taskId']} {rect[0]} {rect[1]} {rect[2]} {rect[3]}"
    )
    print(json.dumps({"ok": True, "taskId": t["taskId"], "pkg": t["pkg"], "preset": args.preset, "bounds": rect}))


def cmd_snap(args):
    did = resolve_display_id(args, auto_start_ws=False, default_display=0)
    op = args.op.lower()
    if op in ("peek", "unpeek"):
        host_sh(f"dumpsys activity service com.android.systemui/.SystemUIService WMShell desktopmode {op}")
        print(json.dumps({"ok": True, "op": op}))
        return
    if args.query and did == 0:
        t = find_task(args.query, display_id=0)
        if t:
            host_sh(f"dumpsys activity service com.android.systemui/.SystemUIService WMShell desktopmode moveTaskToFront {t['taskId']}")
            time.sleep(0.18)
    mapping = {
        "left": "meta+[",
        "right": "meta+]",
        "max": "meta+=",
        "min": "meta+-",
        "close": "meta+w",
        "fullscreen": "meta+ctrl+up",
        "desktop": "meta+ctrl+down",
    }
    if op not in mapping:
        print(f"Unknown snap op: {op}", file=sys.stderr)
        sys.exit(1)
    send_keycombo(mapping[op], display_id=did)
    print(json.dumps({"ok": True, "displayId": did, "op": op, "shortcut": mapping[op]}))


def cmd_desk(args):
    sub = args.action.lower()
    base = "dumpsys activity service com.android.systemui/.SystemUIService WMShell desktopmode"
    if sub == "list":
        desks, _ = get_desktop_tasks()
        print(json.dumps({"ok": True, "desks": desks}, indent=2))
    elif sub == "new":
        activate = "true" if args.activate else "false"
        host_sh(f"{base} createDesk 0 {activate}")
        print(json.dumps({"ok": True, "action": "createDesk", "activate": args.activate}))
    elif sub == "switch":
        if not args.desk_id:
            print("Need desk_id", file=sys.stderr)
            sys.exit(1)
        host_sh(f"{base} activateDesk {args.desk_id}")
        print(json.dumps({"ok": True, "action": "activateDesk", "deskId": int(args.desk_id)}))
    elif sub == "remove":
        if not args.desk_id:
            print("Need desk_id", file=sys.stderr)
            sys.exit(1)
        host_sh(f"{base} removeDesk {args.desk_id}")
        print(json.dumps({"ok": True, "action": "removeDesk", "deskId": int(args.desk_id)}))
    elif sub == "move":
        t = find_task(args.task)
        tid = t["taskId"] if t else 0
        host_sh(f"{base} moveTaskToDesk {tid} {args.desk_id}")
        print(json.dumps({"ok": True, "action": "moveTaskToDesk", "taskId": tid, "deskId": int(args.desk_id)}))


def lookup_launch_target(query):
    q = resolve_pkg_query(query)
    _, pkgs_out, _ = host_sh(f"pm list packages --user {USER_ID}")
    pkgs = [l.replace("package:", "").strip() for l in pkgs_out.splitlines() if l.startswith("package:")]
    if q in pkgs:
        return q
    ql = q.lower()
    tmp_db = "/tmp/pilot_launcher_ro.db"
    host_sh(f"cp /data/user/{USER_ID}/com.google.android.apps.nexuslauncher/databases/launcher_15_by_8.db /data/local/gbos-linux{tmp_db} 2>/dev/null || true")
    if os.path.exists(tmp_db):
        try:
            con = sqlite3.connect(tmp_db)
            for title, intent in con.execute("SELECT title, intent FROM favorites WHERE title IS NOT NULL AND intent IS NOT NULL"):
                if ql in title.lower():
                    m = re.search(r"component=([^/;]+)/", intent)
                    if m:
                        return m.group(1)
            con.close()
        except Exception:
            pass
    matches = [p for p in pkgs if ql in p.lower()]
    if matches:
        matches.sort(key=len)
        return matches[0]
    return q


def cmd_open(args):
    did = resolve_display_id(args, auto_start_ws=True, default_display=0)
    pkg = lookup_launch_target(args.app)
    _, out, _ = host_sh(
        f"cmd package resolve-activity --user {USER_ID} --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER {pkg} | tail -n 1"
    )
    comp = out.strip()
    dflag = f"--display {did} " if did > 0 else ""
    if "/" in comp and "No activity" not in comp:
        host_sh(f"am start --user {USER_ID} {dflag}-n '{comp}'")
    else:
        if did > 0:
            host_sh(f"am start --user {USER_ID} --display {did} -a android.intent.action.MAIN -c android.intent.category.LAUNCHER '{pkg}'")
        else:
            host_sh(f"monkey -p '{pkg}' -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1")

    result = {"ok": True, "displayId": did, "pkg": pkg, "component": comp if "/" in comp else None}
    if args.tile or args.bounds:
        target_task = None
        for _ in range(15):
            time.sleep(0.25)
            t = find_task(pkg, display_id=did)
            if t and not t["minimized"]:
                target_task = t
                break
        if target_task:
            if args.bounds:
                vals = [int(v) for v in re.split(r"[,\s]+", args.bounds.strip())]
            else:
                vals = compute_tile_rect(args.tile, get_work_area(did))
            host_sh(f"cmd activity task resize {target_task['taskId']} {vals[0]} {vals[1]} {vals[2]} {vals[3]}")
            result["taskId"] = target_task["taskId"]
            result["bounds"] = vals
    print(json.dumps(result, ensure_ascii=False))


def cmd_som(args):
    from PIL import Image, ImageDraw, ImageFont

    ensure_bridge(auto_enable=True)
    did = resolve_display_id(args, auto_start_ws=False, default_display=0)
    crop_box = None
    pkg_filter = ""
    win_label = f"Bg Workspace (Display #{did})" if did > 0 else "Main Desktop"

    if args.app:
        t = find_task(args.app, display_id=did)
        if t:
            if args.focus and did == 0:
                host_sh(f"dumpsys activity service com.android.systemui/.SystemUIService WMShell desktopmode moveTaskToFront {t['taskId']}")
                time.sleep(0.25)
                t = find_task(t["taskId"]) or t
            pkg_filter = t["pkg"]
            win_label = f"{t['pkg']} ({t.get('title','')})"
            if t.get("bounds"):
                crop_box = list(t["bounds"])
        else:
            pkg_filter = resolve_pkg_query(args.app)

    tree = api_req(f"/tree?display={did}")

    if args.app and not crop_box:
        pf = pkg_filter.lower()
        union = None
        for w in tree.get("windows", []):
            wp = (w.get("pkg") or "").lower()
            wt = (w.get("title") or "").lower()
            if pf in wp or pf in wt:
                wb = w.get("bounds")
                if wb and wb[2] > wb[0] and wb[3] > wb[1]:
                    if union is None:
                        union = list(wb)
                    else:
                        union[0] = min(union[0], wb[0])
                        union[1] = min(union[1], wb[1])
                        union[2] = max(union[2], wb[2])
                        union[3] = max(union[3], wb[3])
        if union:
            crop_box = union

    raw_png = "/tmp/pilot_raw_screen.png"
    out_png = args.out or ("/tmp/pilot_ws_som.png" if did > 0 else "/tmp/pilot_som.png")
    if did > 0:
        urllib.request.urlretrieve(WS_URL + "/frame.png", raw_png)
    else:
        host_sh(f"screencap -p /data/local/gbos-linux{raw_png}")

    img = Image.open(raw_png).convert("RGBA")
    ox, oy = 0, 0
    if crop_box:
        l = max(0, min(img.width - 1, crop_box[0]))
        t = max(0, min(img.height - 1, crop_box[1]))
        r = max(l + 1, min(img.width, crop_box[2]))
        b = max(t + 1, min(img.height, crop_box[3]))
        img = img.crop((l, t, r, b))
        ox, oy = l, t

    overlay = Image.new("RGBA", img.size, (0, 0, 0, 0))
    draw = ImageDraw.Draw(overlay)
    try:
        font = ImageFont.truetype("/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf", 16)
    except Exception:
        font = ImageFont.load_default()

    min_layer = -1
    if args.app:
        pf = pkg_filter.lower()
        layers = [
            w.get("layer", 0)
            for w in tree.get("windows", [])
            if pf in (w.get("pkg") or "").lower() or pf in (w.get("title") or "").lower()
        ]
        if layers:
            min_layer = min(layers)

    legend = []
    for w in tree.get("windows", []):
        if min_layer >= 0 and w.get("layer", 0) < min_layer:
            continue
        for n in w.get("nodes", []):
            flags = set(n.get("flags", []))
            if not (flags & {"click", "long", "edit", "check", "scroll"}):
                continue
            nb = n["bounds"]
            x1, y1, x2, y2 = nb[0] - ox, nb[1] - oy, nb[2] - ox, nb[3] - oy
            if x2 <= 0 or y2 <= 0 or x1 >= img.width or y1 >= img.height:
                continue
            x1, y1 = max(0, x1), max(0, y1)
            x2, y2 = min(img.width - 1, x2), min(img.height - 1, y2)

            if "edit" in flags:
                color = (0, 180, 255, 220)
            elif "click" in flags or "check" in flags:
                color = (255, 65, 65, 220)
            else:
                color = (40, 200, 120, 170)

            draw.rectangle([x1, y1, x2, y2], outline=color, width=2)
            tag = str(n["n"])
            tb = draw.textbbox((0, 0), tag, font=font)
            tw, th = tb[2] - tb[0], tb[3] - tb[1]
            lx = min(max(0, x1), max(0, img.width - tw - 8))
            ly = max(0, y1 - th - 4) if y1 >= th + 6 else y1
            draw.rectangle([lx, ly, lx + tw + 6, ly + th + 4], fill=(color[0], color[1], color[2], 235))
            draw.text((lx + 3, ly + 1), tag, fill=(255, 255, 255, 255), font=font)
            legend.append(n)

    merged = Image.alpha_composite(img, overlay).convert("RGB")
    merged.save(out_png)

    print(f"[som] saved: {out_png} ({merged.width}x{merged.height}) display={did} target={win_label} boxes={len(legend)}")
    for n in legend[:80]:
        lbl = n.get("text") or n.get("desc") or n.get("hint") or n.get("id") or n.get("cls")
        print(f"  #{n['n']:<3d} [{','.join(n.get('flags',[]))}] {lbl!r} ({n['cx']},{n['cy']})")
    if args.push:
        subprocess.run(["canvas-push", out_png, "--title", f"SoM: {win_label}", "--note", f"Display #{did} · {len(legend)} boxes"])


def cmd_layout(args):
    _, out, err = host_sh(
        f"content call --user {USER_ID} --uri content://com.google.android.apps.nexuslauncher.settings --method EXPORT_LAYOUT_XML"
    )
    m = re.search(r"KEY_LAYOUT=(<\?xml.*</workspace>)", out, re.S)
    if not m:
        print("Failed to export launcher layout:", out[:400], err[:200], file=sys.stderr)
        sys.exit(1)
    xml_str = m.group(1)
    if args.action == "export":
        if args.out:
            with open(args.out, "w", encoding="utf-8") as f:
                f.write(xml_str)
            print(f"Exported desktop layout XML to {args.out} ({len(xml_str)} bytes)")
        else:
            print(xml_str)
        return
    root = ET.fromstring(xml_str)
    print(f"Desktop Grid: {root.attrib.get('columns')}x{root.attrib.get('rows')}")
    for el in root:
        tag = el.tag
        c = el.attrib.get("container", "workspace")
        if tag == "folder":
            title = el.attrib.get("title", "Folder")
            children = [ch.attrib.get("packageName", "?") for ch in el]
            print(f"  [folder] {title!r} at ({el.attrib.get('x')},{el.attrib.get('y')}) -> {children}")
        else:
            pkg = el.attrib.get("packageName", el.attrib.get("className", ""))
            pos = f"rank={el.attrib.get('rank')}" if c == "hotseat" else f"({el.attrib.get('x')},{el.attrib.get('y')})"
            print(f"  [{c:9s}] {pos:<10s} {pkg}")


def cmd_fn(args):
    if args.action == "list":
        pkg_flag = f"--package {shlex.quote(args.pkg)}" if args.pkg else ""
        _, out, _ = host_sh(f"cmd app_function list-app-functions --user {USER_ID} {pkg_flag}")
        data = json.loads(out)
        if args.json:
            print(json.dumps(data, ensure_ascii=False, indent=2))
            return
        for pkg, items in data.items():
            print(f"=== {pkg} ({len(items)}) ===")
            for item in items:
                for _, v in item.items():
                    if isinstance(v, dict) and "functionId" in v:
                        fid = v["functionId"][0]
                        en = v.get("enabledByDefault", ["?"])[0]
                        desc = (v.get("description", [""])[0] if v.get("description") else "").replace("\n", " ")[:90]
                        print(f"  - [en={en}] {fid}: {desc}")
    elif args.action == "call":
        if not args.pkg or not args.id:
            print("Need --pkg and --id", file=sys.stderr)
            sys.exit(1)
        params_str = args.params or "{}"
        parts = [
            f"cmd app_function execute-app-function --user {USER_ID}",
            f"--package {shlex.quote(args.pkg)}",
            f"--function {shlex.quote(args.id)}",
            f"--parameters {shlex.quote(params_str)}",
            f"--timeout-duration {int(args.timeout)}",
        ]
        if args.pending_intent_path:
            parts.append(f"--pending-intent-path {shlex.quote(args.pending_intent_path)}")
        if args.activity_id:
            parts.append(f"--activity-id {shlex.quote(args.activity_id)}")
        if args.brief_yaml:
            parts.append("--brief-yaml")
        _, out, err = host_sh(" ".join(parts), timeout=max(15, int(args.timeout) + 5))
        print(out.strip() or err.strip())
    elif args.action in ("enable", "disable"):
        if not args.pkg or not args.id:
            print("Need --pkg and --id", file=sys.stderr)
            sys.exit(1)
        inner = f"cmd app_function set-enabled --user {USER_ID} --package {shlex.quote(args.pkg)} --function {shlex.quote(args.id)} --state {args.action}"
        rc, out, err = host_sh(f"su 2000 -c {shlex.quote(inner)}")
        print(json.dumps({"ok": rc == 0, "pkg": args.pkg, "id": args.id, "state": args.action, "output": (out or err).strip()}, ensure_ascii=False))
        if rc != 0:
            sys.exit(1)
    elif args.action == "state":
        if not args.pkg or not args.id:
            print("Need --pkg and --id", file=sys.stderr)
            sys.exit(1)
        inner = f"cmd app_function get-app-function-states --user {USER_ID} --package {shlex.quote(args.pkg)} --function {shlex.quote(args.id)}"
        rc, out, err = host_sh(f"su 2000 -c {shlex.quote(inner)}")
        print(out.strip() or err.strip())
        if rc != 0:
            sys.exit(1)


def _parse_notification_record(raw_text, key):
    rec = {"key": key, "pkg": "", "title": "", "text": "", "bigText": ""}
    parts = key.split("|")
    if len(parts) >= 2:
        rec["pkg"] = parts[1]
    def _extract(field):
        m = re.search(rf"{re.escape(field)}=\w+\s*\((.*)\)\s*$", raw_text, re.M)
        return m.group(1).strip() if m else ""
    rec["title"] = _extract("android.title")
    rec["text"] = _extract("android.text")
    rec["bigText"] = _extract("android.bigText")
    return rec


def cmd_notify(args):
    act = args.action.lower()
    if act == "list":
        _, out, _ = host_sh("cmd notification list")
        keys = [k.strip() for k in out.splitlines() if k.strip()]
        if args.pkg:
            pf = resolve_pkg_query(args.pkg).lower()
            keys = [k for k in keys if pf in k.lower()]
        keys = keys[: max(1, args.limit)]
        records = []
        for k in keys:
            _, detail, _ = host_sh(f"cmd notification get {shlex.quote(k)}")
            records.append(_parse_notification_record(detail, k))
        if args.json:
            print(json.dumps({"ok": True, "count": len(records), "notifications": records}, ensure_ascii=False, indent=2))
            return
        if not records:
            print("(no active notifications)")
            return
        for idx, r in enumerate(records, 1):
            body = r["bigText"] or r["text"]
            title = r["title"] or "(untitled)"
            print(f"#{idx:<2d} [{r['pkg']}] {title} — {body[:120]}")
            if args.verbose:
                print(f"    key={r['key']}")
    elif act == "post":
        if not args.text:
            print("Need notification text", file=sys.stderr)
            sys.exit(1)
        tag = args.tag or f"pilot_{int(time.time())}"
        cmd = ["cmd notification post"]
        if args.title:
            cmd.append(f"-t {shlex.quote(args.title)}")
        cmd.append(shlex.quote(tag))
        cmd.append(shlex.quote(args.text))
        rc, out, err = host_sh(" ".join(cmd))
        print(json.dumps({"ok": rc == 0, "tag": tag, "title": args.title, "text": args.text, "output": (out or err).strip()}, ensure_ascii=False))
        if rc != 0:
            sys.exit(1)
    elif act == "dnd":
        mode = (args.text or "off").lower()
        rc, out, err = host_sh(f"cmd notification set_dnd {shlex.quote(mode)}")
        print(json.dumps({"ok": rc == 0, "dnd": mode, "output": (out or err).strip()}, ensure_ascii=False))
        if rc != 0:
            sys.exit(1)
    elif act == "snooze":
        if not args.text:
            print("Need notification key", file=sys.stderr)
            sys.exit(1)
        rc, out, err = host_sh(f"cmd notification snooze --for {int(args.ms)} {shlex.quote(args.text)}")
        print(json.dumps({"ok": rc == 0, "key": args.text, "ms": args.ms, "output": (out or err).strip()}, ensure_ascii=False))
        if rc != 0:
            sys.exit(1)


def cmd_sys(args):
    act = args.action.lower()
    if act == "brightness":
        did = args.display if args.display is not None else 0
        if args.value is None:
            rc, out, err = host_sh(f"cmd display get-brightness --id {did}")
            print(json.dumps({"ok": rc == 0, "displayId": did, "brightness": out.strip() or err.strip()}, ensure_ascii=False))
        else:
            val = max(0.0, min(1.0, float(args.value)))
            rc, out, err = host_sh(f"cmd display set-brightness {val} --id {did}")
            print(json.dumps({"ok": rc == 0, "displayId": did, "brightness": val, "output": (out or err).strip()}, ensure_ascii=False))
            if rc != 0:
                sys.exit(1)
    elif act == "night":
        if args.value is None:
            rc, out, err = host_sh("cmd uimode night")
            print(json.dumps({"ok": rc == 0, "night": (out or err).strip()}, ensure_ascii=False))
        else:
            v = args.value.lower()
            rc, out, err = host_sh(f"cmd uimode night {shlex.quote(v)}")
            print(json.dumps({"ok": rc == 0, "night": (out or err).strip()}, ensure_ascii=False))
            if rc != 0:
                sys.exit(1)
    elif act == "saturation":
        if args.value is None:
            print("Need integer level 0~100", file=sys.stderr)
            sys.exit(1)
        lvl = max(0, min(100, int(round(float(args.value)))))
        if args.app:
            pkg = lookup_launch_target(args.app)
            rc, out, err = host_sh(f"cmd color_display set-layer-saturation {lvl} com.android.shell {shlex.quote(pkg)}")
            print(json.dumps({"ok": rc == 0, "pkg": pkg, "saturation": lvl, "output": (out or err).strip()}, ensure_ascii=False))
        else:
            rc, out, err = host_sh(f"cmd color_display set-saturation {lvl}")
            print(json.dumps({"ok": rc == 0, "global": True, "saturation": lvl, "output": (out or err).strip()}, ensure_ascii=False))
        if rc != 0:
            sys.exit(1)
    elif act == "display-mode":
        did = args.display if args.display is not None else 0
        rc, out, err = host_sh(f"cmd display get-active-mode {did}")
        print((out or err).strip())
    elif act == "device-state":
        _, cur, _ = host_sh("cmd device_state print-state")
        _, states, _ = host_sh("cmd device_state print-states")
        print(f"Current: {cur.strip()}\n{states.strip()}")
    elif act == "status-icons":
        _, out, _ = host_sh("cmd statusbar get-status-icons")
        print(out.strip())


def _resolve_task_id(query, display_id=None):
    if query and str(query).isdigit():
        return int(query), ""
    t = find_task(query, display_id=display_id)
    if t:
        return t["taskId"], t["pkg"]
    # Fallback search in background workspace tasks
    if display_id is None:
        ws = ws_req("/status", timeout=1.0)
        if ws.get("ok"):
            for tid, pkg in get_tasks_on_display(ws["displayId"]):
                if query.lower() in pkg.lower() or resolve_pkg_query(query).lower() in pkg.lower():
                    return tid, pkg
    return None, ""


def cmd_win(args):
    op = args.op.lower()
    if op == "move":
        if not args.target:
            print("Need app query or taskId", file=sys.stderr)
            sys.exit(1)
        tid, pkg = _resolve_task_id(args.target)
        if not tid:
            print(json.dumps({"ok": False, "error": "task_not_found", "query": args.target}))
            sys.exit(1)
        if args.to_main:
            rc, out, err = host_sh(f"cmd activity display move-stack {tid} 0")
            if rc != 0:
                rc, out, err = host_sh(f"cmd window shell desktopmode moveToNextDisplay {tid}")
        elif args.to_bg:
            ws = ensure_workspace(auto_start=True)
            rc, out, err = host_sh(f"cmd activity display move-stack {tid} {ws['displayId']}")
            if rc != 0:
                rc, out, err = host_sh(f"cmd window shell desktopmode moveToNextDisplay {tid}")
        else:
            rc, out, err = host_sh(f"cmd window shell desktopmode moveToNextDisplay {tid}")
        print(json.dumps({"ok": rc == 0, "op": "move", "taskId": tid, "pkg": pkg, "output": (out or err).strip()}, ensure_ascii=False))
        if rc != 0:
            sys.exit(1)
    elif op == "unlock-resize":
        if not args.target:
            print("Need app query or taskId", file=sys.stderr)
            sys.exit(1)
        tid, pkg = _resolve_task_id(args.target)
        if not tid:
            print(json.dumps({"ok": False, "error": "task_not_found", "query": args.target}))
            sys.exit(1)
        rc, out, err = host_sh(f"cmd activity task resizeable {tid} 3")
        print(json.dumps({"ok": rc == 0, "op": "unlock-resize", "taskId": tid, "pkg": pkg, "mode": "resizeable_and_pipable", "output": (out or err).strip()}, ensure_ascii=False))
        if rc != 0:
            sys.exit(1)
    elif op == "reset-bounds":
        if not args.target or args.target.lower() == "all":
            rc, out, err = host_sh("cmd window shell desktopmode clearAllRememberedBounds")
            print(json.dumps({"ok": rc == 0, "op": "reset-bounds", "target": "all", "output": (out or err).strip()}, ensure_ascii=False))
        else:
            pkg = lookup_launch_target(args.target)
            rc, out, err = host_sh(f"cmd window shell desktopmode clearRememberedBounds {shlex.quote(pkg)}")
            print(json.dumps({"ok": rc == 0, "op": "reset-bounds", "pkg": pkg, "output": (out or err).strip()}, ensure_ascii=False))
        if rc != 0:
            sys.exit(1)
    elif op == "fullscreen":
        if not args.target:
            print("Need app query or taskId", file=sys.stderr)
            sys.exit(1)
        tid, pkg = _resolve_task_id(args.target)
        if not tid:
            print(json.dumps({"ok": False, "error": "task_not_found", "query": args.target}))
            sys.exit(1)
        rc, out, err = host_sh(f"cmd window shell desktopmode moveTaskOutOfDesk {tid}")
        print(json.dumps({"ok": rc == 0, "op": "fullscreen", "taskId": tid, "pkg": pkg, "output": (out or err).strip()}, ensure_ascii=False))
        if rc != 0:
            sys.exit(1)
    elif op == "split-swap":
        rc, out, err = host_sh("cmd window shell splitscreen switchSplitPosition")
        print(json.dumps({"ok": rc == 0, "op": "split-swap", "output": (out or err).strip()}, ensure_ascii=False))
        if rc != 0:
            sys.exit(1)
    elif op == "split-exit":
        if not args.target:
            print("Need app query or taskId to keep on top", file=sys.stderr)
            sys.exit(1)
        tid, pkg = _resolve_task_id(args.target)
        if not tid:
            print(json.dumps({"ok": False, "error": "task_not_found", "query": args.target}))
            sys.exit(1)
        rc, out, err = host_sh(f"cmd window shell splitscreen exitSplitScreen {tid}")
        print(json.dumps({"ok": rc == 0, "op": "split-exit", "taskId": tid, "pkg": pkg, "output": (out or err).strip()}, ensure_ascii=False))
        if rc != 0:
            sys.exit(1)


def cmd_routes(args):
    """Discover an app's DeepLink schemes, standard Actions, exported Activities, and AppFunctions."""
    pkg = lookup_launch_target(args.app)
    _, out, _ = host_sh(f"dumpsys package {shlex.quote(pkg)}")
    if "Unable to find package" in out or not out.strip():
        print(json.dumps({"ok": False, "error": "package_not_found", "pkg": pkg}))
        sys.exit(1)

    # Extract strictly the Activity Resolver Table section
    act_section = out
    m_start = re.search(r"Activity Resolver Table:", out)
    if m_start:
        rest = out[m_start.end():]
        m_end = re.search(r"\n\s*(?:Receiver|Service|Provider) Resolver Table:", rest)
        act_section = rest[:m_end.start()] if m_end else rest

    schemes = sorted(set(re.findall(r'Scheme: "([^"]+)"', act_section)))
    authorities = sorted(set(re.findall(r'Authority: "([^"]+)"', act_section)))
    actions = sorted(set(re.findall(r'Action: "([^"]+)"', act_section)))
    activities = sorted(set(re.findall(r"\s[0-9a-f]+\s+(" + re.escape(pkg) + r"/[^\s]+)\s+filter", act_section)))

    # Map key actions -> handling activities
    action_map = {}
    cur_comp = None
    for line in act_section.splitlines():
        mc = re.search(r"\s[0-9a-f]+\s+(" + re.escape(pkg) + r"/[^\s]+)\s+filter", line)
        if mc:
            cur_comp = mc.group(1)
            continue
        ma = re.search(r'Action: "([^"]+)"', line)
        if ma and cur_comp:
            act_name = ma.group(1)
            action_map.setdefault(act_name, set()).add(cur_comp)
    action_map_clean = {k: sorted(v) for k, v in sorted(action_map.items())}

    # Check if this package exposes Android 17 AppFunctions
    app_fns = []
    try:
        _, fn_out, _ = host_sh(f"cmd app_function list-app-functions --user {USER_ID} --package {shlex.quote(pkg)}")
        if fn_out.strip().startswith("{"):
            fn_data = json.loads(fn_out)
            for items in fn_data.values():
                for item in items:
                    for _, v in item.items():
                        if isinstance(v, dict) and "functionId" in v:
                            app_fns.append(v["functionId"][0])
    except Exception:
        pass

    result = {
        "ok": True,
        "pkg": pkg,
        "appFunctions": app_fns,
        "schemes": schemes,
        "authorities": authorities[:40] if not args.all else authorities,
        "actions": actions,
        "actionHandlers": action_map_clean,
        "exportedActivities": activities if args.all else activities[:30],
        "totalActivities": len(activities),
    }
    if args.json:
        print(json.dumps(result, ensure_ascii=False, indent=2))
        return

    print(f"=== Routes for {pkg} ===")
    if app_fns:
        print(f"  AppFunctions ({len(app_fns)}): {', '.join(app_fns[:8])}{' ...' if len(app_fns) > 8 else ''}")
    else:
        print("  AppFunctions : (none)")
    print(f"  DeepLink Schemes ({len(schemes)}): {', '.join(schemes) if schemes else '(none)'}")
    if authorities:
        lim = len(authorities) if args.all else 15
        print(f"  Hosts/Authorities ({len(authorities)}): {', '.join(authorities[:lim])}{' ...' if len(authorities) > lim else ''}")
    key_acts = [a for a in actions if any(k in a for k in ("VIEW", "SEND", "SEARCH", "CREATE", "EDIT", "INSERT", "SETTINGS", "PICK"))]
    if key_acts:
        print(f"  Key Actions ({len(key_acts)}):")
        for a in (key_acts if args.all else key_acts[:15]):
            handlers = action_map_clean.get(a, [])
            h_str = ", ".join(h.split("/", 1)[-1] for h in handlers[:3])
            print(f"    - {a} -> {h_str}")
    lim_a = len(activities) if args.all else 20
    print(f"  Exported Activities ({len(activities)}):")
    for a in activities[:lim_a]:
        print(f"    - {a}")
    if len(activities) > lim_a:
        print(f"    ... (+{len(activities) - lim_a} more, pass --all to list all)")


def _build_extras_flags(args):
    flags = []
    for item in (getattr(args, "es", None) or []) + (getattr(args, "extra", None) or []):
        if "=" in item:
            k, v = item.split("=", 1)
            flags += ["--es", shlex.quote(k), shlex.quote(v)]
    for item in (getattr(args, "ei", None) or []):
        if "=" in item:
            k, v = item.split("=", 1)
            flags += ["--ei", shlex.quote(k), shlex.quote(v)]
    for item in (getattr(args, "ez", None) or []):
        if "=" in item:
            k, v = item.split("=", 1)
            flags += ["--ez", shlex.quote(k), shlex.quote(v)]
    return flags


def cmd_go(args):
    """Teleport directly via DeepLink URI, Intent Action, Settings shorthand, or pkg/Activity."""
    did = resolve_display_id(args, auto_start_ws=True, default_display=0)
    target = args.target.strip()
    parts = ["am", "start", "--user", USER_ID]
    if did > 0:
        parts += ["--display", str(did)]

    kind = ""
    if "://" in target or re.match(r"^(mailto|tel|geo|smsto|sms|package):", target, re.I):
        kind = "deeplink"
        act = args.action or "android.intent.action.VIEW"
        parts += ["-a", shlex.quote(act), "-d", shlex.quote(target)]
    elif "/" in target:
        kind = "component"
        pkg_part, act_part = target.split("/", 1)
        pkg_part = resolve_pkg_query(pkg_part)
        comp = f"{pkg_part}/{act_part}"
        if args.action:
            parts += ["-a", shlex.quote(args.action)]
        parts += ["-n", shlex.quote(comp)]
    elif target.lower() in SETTINGS_SHORTCUTS:
        kind = "settings_shortcut"
        act = SETTINGS_SHORTCUTS[target.lower()]
        parts += ["-a", shlex.quote(act)]
    else:
        kind = "action"
        parts += ["-a", shlex.quote(target)]

    if args.pkg:
        parts += ["-p", shlex.quote(lookup_launch_target(args.pkg))]
    if args.type:
        parts += ["-t", shlex.quote(args.type)]
    parts += _build_extras_flags(args)

    cmd_str = " ".join(parts)
    rc, out, err = host_sh(cmd_str)
    ok = (rc == 0) and ("Error:" not in out) and ("Exception" not in err) and ("Exception" not in out)
    res = {
        "ok": ok,
        "kind": kind,
        "displayId": did,
        "target": target,
        "stdout": out.strip(),
    }
    if err.strip():
        res["stderr"] = err.strip()
    print(json.dumps(res, ensure_ascii=False))
    if not ok:
        sys.exit(1)


def cmd_share(args):
    """Send text/title directly into an app via standard ACTION_SEND (e.g. Keep, Coolapk, Mail)."""
    did = resolve_display_id(args, auto_start_ws=True, default_display=0)
    pkg = lookup_launch_target(args.app)
    text = args.text
    if args.file:
        with open(args.file, "r", encoding="utf-8") as f:
            text = f.read()
    if text is None:
        print("Need --text or --file", file=sys.stderr)
        sys.exit(1)

    parts = [
        "am", "start", "--user", USER_ID,
    ]
    if did > 0:
        parts += ["--display", str(did)]
    parts += [
        "-a", "android.intent.action.SEND",
        "-t", shlex.quote(args.type or "text/plain"),
        "-p", shlex.quote(pkg),
        "--es", "android.intent.extra.TEXT", shlex.quote(text),
    ]
    if args.title:
        parts += ["--es", "android.intent.extra.SUBJECT", shlex.quote(args.title)]

    cmd_str = " ".join(parts)
    rc, out, err = host_sh(cmd_str)
    ok = (rc == 0) and ("Error:" not in out) and ("Exception" not in err) and ("Exception" not in out)
    res = {
        "ok": ok,
        "displayId": did,
        "pkg": pkg,
        "title": args.title,
        "textLen": len(text),
        "stdout": out.strip(),
    }
    if err.strip():
        res["stderr"] = err.strip()
    print(json.dumps(res, ensure_ascii=False))
    if not ok:
        sys.exit(1)


def add_display_flags(sp):
    sp.add_argument("--bg", "--ws", dest="bg", action="store_true", help="Operate strictly on Agent's isolated background desktop (zero interference to user's main screen)")
    sp.add_argument("--display", type=int, default=None, help="Explicit target displayId (0=main screen)")


def main():
    p = argparse.ArgumentParser(prog="pilot", description="Agent Pilot — Isolated Background Desktop & App Control Plugin")
    sub = p.add_subparsers(dest="cmd", required=True)

    # Workspace subcommand
    s = sub.add_parser("ws", aliases=["workspace"], help="Manage Agent's isolated background virtual desktop")
    s.add_argument("action", choices=["start", "clear", "stop", "restart", "status", "snap", "watch"])
    s.add_argument("--size", help="Resolution WxH (default 1600x1000)")
    s.add_argument("--dpi", type=int, help="Density DPI (default 200)")
    s.add_argument("--decor", action="store_true", help="Enable optional StatusBar/Taskbar/Launcher chrome (off by default)")
    s.add_argument("-o", "--out", help="Output PNG path for snap")
    s.add_argument("--push", action="store_true", help="Push snapshot to Agent Canvas")
    s.add_argument("--compact", action="store_true")
    s.set_defaults(func=cmd_ws)

    s = sub.add_parser("status", help="Show bridge health, background workspace, and open apps")
    s.add_argument("--json", action="store_true")
    s.set_defaults(func=cmd_status)

    s = sub.add_parser("windows", help="List desktop app windows and bounds")
    add_display_flags(s)
    s.add_argument("--all", action="store_true")
    s.add_argument("--json", action="store_true")
    s.set_defaults(func=cmd_windows)

    s = sub.add_parser("tree", help="Instant multi-display numbered UI tree (~15ms)")
    add_display_flags(s)
    s.add_argument("--app", help="Filter by package/alias/title")
    s.add_argument("--win", type=int)
    s.add_argument("--interactive", "-i", action="store_true")
    s.add_argument("--all", "-a", action="store_true")
    s.add_argument("--system", action="store_true")
    s.add_argument("--max", type=int, default=600)
    s.add_argument("--json", action="store_true")
    s.set_defaults(func=cmd_tree)

    s = sub.add_parser("click", help="Semantic click by #num, text, id, or desc")
    add_display_flags(s)
    s.add_argument("target", nargs="?")
    s.add_argument("--app")
    s.add_argument("--text")
    s.add_argument("--contains")
    s.add_argument("--desc")
    s.add_argument("--id")
    s.add_argument("--index", type=int)
    s.add_argument("--long", action="store_true")
    s.add_argument("--focus", action="store_true")
    s.add_argument("--no-fallback", action="store_true")
    s.set_defaults(func=cmd_click)

    s = sub.add_parser("type", help="Type arbitrary UTF-8/Chinese text into focused or target input")
    add_display_flags(s)
    s.add_argument("text")
    s.add_argument("--target")
    s.add_argument("--app")
    s.add_argument("--id")
    s.add_argument("--hint")
    s.add_argument("--append", action="store_true")
    s.add_argument("--paste", action="store_true")
    s.add_argument("--set-text", action="store_true")
    s.add_argument("--keep-clip", action="store_true")
    s.add_argument("--submit", action="store_true")
    s.add_argument("--focus", action="store_true")
    s.set_defaults(func=cmd_type)

    s = sub.add_parser("scroll", help="Scroll down/up/left/right")
    add_display_flags(s)
    s.add_argument("direction", choices=["down", "up", "left", "right"])
    s.add_argument("--app")
    s.add_argument("--target")
    s.add_argument("--steps", type=int, default=1)
    s.add_argument("--wheel", action="store_true")
    s.set_defaults(func=cmd_scroll)

    s = sub.add_parser("wait", help="Event-driven wait for UI element")
    add_display_flags(s)
    s.add_argument("--app")
    s.add_argument("--text")
    s.add_argument("--contains")
    s.add_argument("--id")
    s.add_argument("--desc")
    s.add_argument("--gone", action="store_true")
    s.add_argument("--timeout", type=float, default=8.0)
    s.set_defaults(func=cmd_wait)

    s = sub.add_parser("events", help="Show recent window changes & Toast notifications")
    s.add_argument("--limit", type=int, default=20)
    s.add_argument("--json", action="store_true")
    s.set_defaults(func=cmd_events)

    s = sub.add_parser("clip", help="Read or write Android clipboard (UTF-8)")
    s.add_argument("action", choices=["get", "set"])
    s.add_argument("text", nargs="?")
    s.add_argument("--json", action="store_true")
    s.set_defaults(func=cmd_clip)

    s = sub.add_parser("key", help="Send key or shortcut combo (supports --bg)")
    add_display_flags(s)
    s.add_argument("combo")
    s.set_defaults(func=cmd_key)

    s = sub.add_parser("mouse", help="Desktop mouse / touch gesture actions (supports --bg, --meta, --button)")
    add_display_flags(s)
    s.add_argument("op", choices=["click", "tap", "dclick", "long", "swipe", "stroke", "drag", "hover", "rclick", "wheel"])
    s.add_argument("coords", nargs="+")
    s.add_argument("--duration", type=int, default=None, help="Gesture duration in ms")
    s.add_argument("--sharp", action="store_true", help="Disable bezier curve smoothing for stroke")
    s.add_argument("--button", choices=["left", "right", "middle", "back", "forward"], default="left", help="Mouse button for click/drag")
    s.add_argument("--meta", default="", help="Concurrent modifier keys (e.g. ctrl, shift, alt, ctrl+shift)")
    s.set_defaults(func=cmd_mouse)

    s = sub.add_parser("stylus", help="Pressure-sensitive virtual stylus injection (TOOL_TYPE_STYLUS with pressure/tilt/hover)")
    add_display_flags(s)
    s.add_argument("op", choices=["stroke", "tap", "hover"])
    s.add_argument("coords", nargs="+", help="Points as x,y[:pressure[:tilt]] ... or x y")
    s.add_argument("--pressure", type=float, default=0.75, help="Default pen pressure 0.05~1.0")
    s.add_argument("--tilt", type=float, default=0.35, help="Stylus tilt angle in radians")
    s.add_argument("--taper", action="store_true", help="Natural calligraphy pressure ramp (light start/end, heavy middle)")
    s.add_argument("--sharp", action="store_true", help="Disable bezier curve smoothing")
    s.add_argument("--no-hover", action="store_true", help="Skip pre-stroke hover positioning")
    s.add_argument("--duration", type=int, default=None, help="Stroke duration in ms")
    s.add_argument("--meta", default="", help="Concurrent modifier keys")
    s.set_defaults(func=cmd_stylus)

    s = sub.add_parser("open", help="Open app by name/alias/package (use --bg for isolated background desktop!)")
    add_display_flags(s)
    s.add_argument("app")
    s.add_argument("--tile")
    s.add_argument("--bounds")
    s.set_defaults(func=cmd_open)

    s = sub.add_parser("focus", help="Bring main-screen desktop window to front")
    s.add_argument("query", nargs="?")
    s.set_defaults(func=cmd_focus)

    s = sub.add_parser("resize", help="Resize window to exact bounds L,T,R,B")
    s.add_argument("query")
    s.add_argument("bounds")
    s.set_defaults(func=cmd_resize)

    s = sub.add_parser("tile", help="Tile one or two apps on main desktop")
    s.add_argument("preset", choices=["left", "right", "top-left", "top-right", "bottom-left", "bottom-right", "center", "max", "split"])
    s.add_argument("query")
    s.add_argument("query2", nargs="?")
    s.add_argument("--ratio", type=float, default=0.5)
    s.set_defaults(func=cmd_tile)

    s = sub.add_parser("snap", help="Native ALOS desktop snap/min/max/close/peek shortcuts")
    add_display_flags(s)
    s.add_argument("op", choices=["left", "right", "max", "min", "close", "peek", "unpeek", "fullscreen", "desktop"])
    s.add_argument("query", nargs="?")
    s.set_defaults(func=cmd_snap)

    s = sub.add_parser("desk", help="Manage WMShell virtual desks on Display 0")
    s.add_argument("action", choices=["list", "new", "switch", "remove", "move"])
    s.add_argument("desk_id", nargs="?")
    s.add_argument("--task")
    s.add_argument("--activate", action="store_true")
    s.set_defaults(func=cmd_desk)

    s = sub.add_parser("som", help="Capture Set-of-Mark numbered annotated screenshot (supports --bg!)")
    add_display_flags(s)
    s.add_argument("--app")
    s.add_argument("--focus", action="store_true")
    s.add_argument("-o", "--out")
    s.add_argument("--push", action="store_true")
    s.set_defaults(func=cmd_som)

    s = sub.add_parser("layout", help="Inspect or export NexusLauncher desktop/taskbar layout")
    s.add_argument("action", choices=["list", "export"])
    s.add_argument("-o", "--out")
    s.set_defaults(func=cmd_layout)

    s = sub.add_parser("fn", help="List, enable/disable, inspect, or invoke Android 17 native AppFunctions")
    s.add_argument("action", choices=["list", "call", "enable", "disable", "state"])
    s.add_argument("--pkg")
    s.add_argument("--id")
    s.add_argument("--params")
    s.add_argument("--pending-intent-path", help="Extract & send PendingIntent at dot-path from response extras")
    s.add_argument("--activity-id", help="Target active activity ID from 'fn state'")
    s.add_argument("--timeout", type=int, default=30)
    s.add_argument("--brief-yaml", action="store_true")
    s.add_argument("--json", action="store_true")
    s.set_defaults(func=cmd_fn)

    s = sub.add_parser("notify", help="Read full system notifications, post notifications, or toggle Do Not Disturb")
    s.add_argument("action", choices=["list", "post", "dnd", "snooze"])
    s.add_argument("text", nargs="?", help="Message body (post), mode on|off|priority|alarms (dnd), or key (snooze)")
    s.add_argument("--title", help="Notification title (for post)")
    s.add_argument("--tag", help="Notification tag (for post)")
    s.add_argument("--pkg", help="Filter notifications by package/alias (for list)")
    s.add_argument("--limit", type=int, default=20)
    s.add_argument("--ms", type=int, default=60000, help="Snooze duration in ms")
    s.add_argument("-v", "--verbose", action="store_true")
    s.add_argument("--json", action="store_true")
    s.set_defaults(func=cmd_notify)

    s = sub.add_parser("sys", help="Direct Android 17 / GBOS system controls (brightness, night mode, per-app saturation, display, state)")
    s.add_argument("action", choices=["brightness", "night", "saturation", "display-mode", "device-state", "status-icons"])
    s.add_argument("value", nargs="?", help="Value (brightness 0~1, night yes|no|auto, saturation 0~100)")
    s.add_argument("--app", help="Target app for per-app color saturation")
    s.add_argument("--display", type=int, default=None, help="Target displayId (default 0)")
    s.set_defaults(func=cmd_sys)

    s = sub.add_parser("win", help="Advanced GBOS WMShell window controls (cross-display move, unlock-resize, reset-bounds, fullscreen, split)")
    s.add_argument("op", choices=["move", "unlock-resize", "reset-bounds", "fullscreen", "split-swap", "split-exit"])
    s.add_argument("target", nargs="?", help="App query, package name, taskId, or 'all'")
    s.add_argument("--to-main", action="store_true", help="Move task to Display #0 (main screen)")
    s.add_argument("--to-bg", action="store_true", help="Move task to isolated background workspace")
    s.set_defaults(func=cmd_win)

    s = sub.add_parser("routes", help="Discover an app's DeepLink schemes, Actions, exported Activities & AppFunctions")
    s.add_argument("app", help="App alias, Chinese name, or package name")
    s.add_argument("--all", "-a", action="store_true", help="List all hosts and activities without truncation")
    s.add_argument("--json", action="store_true")
    s.set_defaults(func=cmd_routes)

    s = sub.add_parser("go", help="Direct teleport via DeepLink URI, Intent Action, settings shortcut, or pkg/Activity")
    add_display_flags(s)
    s.add_argument("target", help="URI (dewuapp://...), settings shorthand (wifi/bluetooth/battery/...), Action, or pkg/Activity")
    s.add_argument("--action", "-a", help="Override Intent action (default VIEW for URIs)")
    s.add_argument("--pkg", "-p", help="Target package name or alias")
    s.add_argument("--type", "-t", help="MIME type (e.g. text/plain)")
    s.add_argument("--extra", "--es", dest="es", action="append", help="String extra key=value (repeatable)")
    s.add_argument("--ei", action="append", help="Int extra key=value (repeatable)")
    s.add_argument("--ez", action="append", help="Bool extra key=true|false (repeatable)")
    s.set_defaults(func=cmd_go)

    s = sub.add_parser("share", help="Send text/title directly into an app via standard ACTION_SEND (e.g. Keep, Coolapk)")
    add_display_flags(s)
    s.add_argument("app", help="Target app alias or package (e.g. keep, coolapk)")
    s.add_argument("--title", help="Extra SUBJECT / title")
    s.add_argument("--text", help="Extra TEXT content (UTF-8 / Chinese)")
    s.add_argument("-f", "--file", help="Read TEXT content from UTF-8 file")
    s.add_argument("--type", default="text/plain", help="MIME type (default text/plain)")
    s.set_defaults(func=cmd_share)

    args = p.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
