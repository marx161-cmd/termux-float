#!/data/data/com.termux/files/usr/bin/python
# DESC: Phone tests for the Float player (com.termux.window). Drives it with am/IPC, reads logcat/dumpsys.
# ARGS: <case> [args...]   e.g.  probe mediacodec_embed mediacodec | missing_libmpv
# Prints "PASS|FAIL|SKIP <case> <reason>"; exit 0 only if no FAIL.
import json, os, socket, subprocess, sys, time

PKG = "com.termux.window"
SVC = PKG + "/.player.PlayerService"
ACT = PKG + ".action."
IPC = "/data/data/com.termux/files/usr/tmp/float-mpv.sock"
FIX = "/sdcard/Movies/hwdec-fixtures/"
rc = 0


def sh(cmd, root=False, timeout=30):
    if root:
        cmd = "su -c " + json.dumps(cmd)
    r = subprocess.run(cmd, shell=True, capture_output=True, text=True, timeout=timeout)
    return r.stdout + r.stderr


def result(kind, case, why):
    global rc
    print(f"{kind} {case} {why}", flush=True)
    if kind == "FAIL":
        rc = 1


def service(action, **extras):
    ex = " ".join(f"--es {k} {json.dumps(str(v))}" for k, v in extras.items())
    return sh(f"am startservice -n {SVC} -a {ACT}{action} {ex}")


def ipc(*command, timeout=3.0):
    """One mpv JSON IPC request -> 'data' (or None)."""
    try:
        s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        s.settimeout(timeout)
        s.connect(IPC)
        s.sendall((json.dumps({"command": list(command), "request_id": 1}) + "\n").encode())
        buf = b""
        while True:
            chunk = s.recv(65536)
            if not chunk:
                return None
            buf += chunk
            for line in buf.split(b"\n"):
                if line.strip():
                    msg = json.loads(line)
                    if msg.get("request_id") == 1:
                        return msg.get("data")
    except (OSError, ValueError):
        return None
    finally:
        s.close()


def prop(name):
    return ipc("get_property", name)


def logcat():
    return sh("logcat -d -v brief -s FloatPlayer:*")


def sf_layers():
    out = sh("dumpsys SurfaceFlinger", root=True, timeout=20)
    lines = out.splitlines()
    keep = []
    for i, l in enumerate(lines):
        if PKG in l and ("Layer" in l or "SurfaceView" in l or "pixelformat" in l.lower()):
            keep += lines[i:i + 12]
    return "\n".join(keep)


def wait_for(fn, secs, step=0.5):
    end = time.time() + secs
    while time.time() < end:
        v = fn()
        if v:
            return v
        time.sleep(step)
    return None


def service_running():
    return "* ServiceRecord{" in sh("dumpsys activity services " + PKG) and "PlayerService" in sh("dumpsys activity services " + PKG)


def anr_count():
    return len([l for l in sh("ls /data/anr", root=True).split() if l.startswith("anr_")])


def stop():
    service("STOP")
    time.sleep(1.5)


# ---------------- cases ----------------

def case_probe(vo, hwdec, fixture="av1_hdr10_2160p.mkv"):
    name = f"probe[{vo},{hwdec}]"
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)   # Termux's `am` has no force-stop
    sh("logcat -c")
    service("PROBE", uri="file://" + FIX + fixture, vo=vo, hwdec=hwdec)
    t = wait_for(lambda: (prop("time-pos") or 0) > 3 and prop("time-pos"), 25)
    log = logcat()
    if "loaded libmpv" not in log:
        result("FAIL", name, "libmpv not loaded: " + " | ".join(l for l in log.splitlines() if "libmpv" in l)[-300:])
        stop(); return
    if not t:
        result("FAIL", name, f"no playback (time-pos={prop('time-pos')}); log tail: " + log.splitlines()[-1][:200] if log.strip() else "no log")
        stop(); return
    hw = prop("hwdec-current")
    vo_cur = prop("current-vo")
    fmt = prop("video-params/hw-pixelformat") or prop("video-params/pixelformat")
    layers = sf_layers()
    print(f"  info {name}: time-pos={t:.1f} hwdec-current={hw} current-vo={vo_cur} pixfmt={fmt}")
    for l in layers.splitlines():
        if any(k in l.lower() for k in ("format", "dataspace", "layer", "buffer")):
            print("  sf  " + l.strip()[:160])
    result("PASS", name, f"plays (hwdec={hw}, vo={vo_cur}, fmt={fmt})")
    stop()


def case_missing_libmpv():
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    sh("logcat -c")
    service("PROBE", uri="file://" + FIX + "h264_1080p.mp4", libpath="/nonexistent/libmpv.so")
    time.sleep(4)
    log = logcat()
    crash = sh("logcat -d -b crash", timeout=10)
    alive_svc = PKG in sh("dumpsys activity services " + PKG)
    if "libmpv not loadable" not in log:
        result("FAIL", "missing_libmpv", "no 'libmpv not loadable' log")
    elif PKG in crash and "FATAL" in crash:
        result("FAIL", "missing_libmpv", "crash logged")
    elif service_running():
        result("FAIL", "missing_libmpv", "service still running")
    else:
        result("PASS", "missing_libmpv", "error logged, service stopped, no crash")


def case_stop_no_anr(vo="mediacodec_embed", hwdec="mediacodec"):
    """STOP while hardware-decoding into a surface: service gone fast, no ANR (main-thread deadlock)."""
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    before = anr_count()
    service("PROBE", uri="file://" + FIX + "h264_1080p.mp4", vo=vo, hwdec=hwdec)
    if not wait_for(lambda: (prop("time-pos") or 0) > 2, 20):
        result("FAIL", "stop_no_anr", "did not start playing"); return
    t0 = time.time(); service("STOP")
    gone = wait_for(lambda: not service_running(), 8)
    took = time.time() - t0
    time.sleep(max(0, 22 - took))             # an execute-service ANR fires after 20 s
    if not gone: result("FAIL", "stop_no_anr", "service still running 8 s after STOP")
    elif anr_count() > before: result("FAIL", "stop_no_anr", "ANR recorded")
    else: result("PASS", "stop_no_anr", f"stopped in {took:.1f}s, no ANR")


CASES = {"probe": case_probe, "missing_libmpv": case_missing_libmpv, "stop_no_anr": case_stop_no_anr}


# ---------------- Task 2: service + transparent player screen + PiP ----------------
import re

def fresh(fixture="h264_1080p.mp4", show=True):
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    service("PLAY", uri="file://" + FIX + fixture)
    return wait_for(lambda: (prop("time-pos") or 0) > 2, 20)


def advancing(secs=3):
    a = prop("time-pos") or 0
    time.sleep(secs)
    b = prop("time-pos") or 0
    return b > a + secs * 0.5, a, b


def activity_block():
    out = sh("dumpsys activity activities")
    return "\n".join(l for l in out.splitlines() if "PlayerActivity" in l or "pinned" in l.lower() or "mode=" in l)


def player_window():
    out = sh("dumpsys window windows")
    blocks = out.split("Window #")
    return next((b for b in blocks if "PlayerActivity" in b and "SurfaceView" not in b.split("\n")[0]), "")


def surface_frame():
    out = sh("dumpsys SurfaceFlinger", root=True, timeout=20)
    m = re.search(r"Output Layer [^\n]*SurfaceView\[com\.termux\.window[^\n]*\n(?:[^\n]*\n){0,30}?[^\n]*displayFrame=\[(\d+) (\d+) (\d+) (\d+)\]", out)
    return tuple(map(int, m.groups())) if m else None


def no_recents_task():
    # only the visible list ("* Recent #N: Task{...}"), not mHiddenTasks
    return not any(PKG in l for l in sh("dumpsys activity recents").splitlines() if "* Recent #" in l)


def case_play():
    if not fresh(): result("FAIL", "play", "not playing"); return
    w = player_window()
    if "PlayerActivity" not in sh("dumpsys activity activities | grep -i resumed"):
        result("FAIL", "play", "PlayerActivity not resumed")
    elif "TRANSLUCENT" not in w and "TRANSPARENT" not in w:
        result("FAIL", "play", "player window not translucent")
    else:
        result("PASS", "play", "playing, translucent player resumed")
    stop()


def case_aspect():
    if not fresh("vp9_1080p.webm"): result("FAIL", "aspect", "not playing"); return
    time.sleep(1)
    f = surface_frame()
    if not f: result("FAIL", "aspect", "no SurfaceView layer"); stop(); return
    w, h = f[2] - f[0], f[3] - f[1]
    ok = abs(h - w * 9 / 16) <= 2 and w >= 1270
    result("PASS" if ok else "FAIL", "aspect", f"surface {w}x{h} (16:9 wants {w}x{round(w*9/16)})")
    stop()


def case_pip():
    if not fresh(): result("FAIL", "pip", "not playing"); return
    sh("input keyevent KEYCODE_HOME"); time.sleep(2.5)
    win = sh("dumpsys window windows")
    blk = win[win.find("PlayerActivity}"):][:6000] if "PlayerActivity}" in win else ""
    pinned = "mWindowingMode=pinned" in blk
    adv, a, b = advancing()
    vid = prop("vid")
    if not pinned: result("FAIL", "pip", "PlayerActivity not in PiP")
    elif not adv: result("FAIL", "pip", f"playback stalled {a}->{b}")
    elif vid in (False, "no"): result("FAIL", "pip", "video off in PiP")
    else: result("PASS", "pip", "in PiP, playing, video on")
    stop()


def case_pip_swipe(fixture="h264_1080p.mp4"):
    """Gesture navigation (swipe up from the bottom edge, launcher-handled) must enter PiP too."""
    if not fresh(fixture): result("FAIL", "pip_swipe", "not playing"); return
    sh("input swipe 640 2850 640 1400 250"); t0 = time.time()
    def pinned():
        win = sh("dumpsys window windows")
        blk = win[win.find("PlayerActivity}"):][:6000] if "PlayerActivity}" in win else ""
        return "mWindowingMode=pinned" in blk
    ok = wait_for(pinned, 6)
    result("PASS" if ok else "FAIL", "pip_swipe", f"{fixture}: pinned={bool(ok)} after {time.time()-t0:.1f}s")
    stop()


def case_close_screen():
    if not fresh(): result("FAIL", "close_screen", "not playing"); return
    service("HIDE"); time.sleep(2)
    adv, a, b = advancing()
    if PKG + "/.player.PlayerActivity" in sh("dumpsys activity activities | grep -i resumed"):
        result("FAIL", "close_screen", "activity still shown")
    elif not adv: result("FAIL", "close_screen", f"audio stopped {a}->{b}")
    elif not no_recents_task(): result("FAIL", "close_screen", "task left in recents")
    else: result("PASS", "close_screen", "screen gone, playback continues, no recents task")
    stop()


def case_kill_ui():
    if not fresh(): result("FAIL", "kill_ui", "not playing"); return
    service("HIDE"); time.sleep(1)
    sh("/system/bin/am kill " + PKG); time.sleep(1)
    adv, a, b = advancing()
    result("PASS" if adv else "FAIL", "kill_ui", f"background kill -> time-pos {a:.1f}->{b:.1f}")
    stop()


def case_screen_off():
    if not fresh(): result("FAIL", "screen_off", "not playing"); return
    sh("input keyevent KEYCODE_SLEEP"); time.sleep(1)
    adv, a, b = advancing(5)
    sh("input keyevent KEYCODE_WAKEUP")
    result("PASS" if adv else "FAIL", "screen_off", f"screen off -> time-pos {a:.1f}->{b:.1f} (screen woken again)")
    stop()


def case_stop():
    if not fresh(): result("FAIL", "stop", "not playing"); return
    service("STOP")
    gone = wait_for(lambda: not service_running(), 8)
    act = "PlayerActivity" in sh("dumpsys activity activities | grep -i resumed")
    notif = "com.termux.window" in sh("dumpsys notification | grep -E 'NotificationRecord.*termux.window'")
    if not gone: result("FAIL", "stop", "service still running")
    elif act: result("FAIL", "stop", "activity still shown")
    elif notif: result("FAIL", "stop", "notification left")
    else: result("PASS", "stop", "service, screen and notification gone")


def case_pip_screen_cycle(cycles="3", fixture="av1_hdr10_2160p.mkv"):
    """PiP survives screen off/on: after the PiP is back (unlock), the picture moves within 1.5 s, every cycle."""
    if not fresh(fixture): result("FAIL", "pip_screen_cycle", "not playing"); return
    ipc("set_property", "loop-file", "inf")
    sh("input keyevent KEYCODE_HOME"); time.sleep(3)
    for i in range(int(cycles)):
        sh("logcat -c")
        sh("input keyevent KEYCODE_SLEEP"); time.sleep(2); sh("input keyevent KEYCODE_WAKEUP")
        back = wait_for(lambda: "surfaceCreated" in logcat(), 40)
        if not back: result("FAIL", "pip_screen_cycle", f"cycle {i+1}: PiP never came back (locked?)"); return
        time.sleep(1.5)
        f0 = prop("estimated-frame-number") or 0; time.sleep(2); f1 = prop("estimated-frame-number") or 0
        moving = f1 != f0
        print(f"  cycle {i+1}: frames {f0}->{f1}")
        if not moving: result("FAIL", "pip_screen_cycle", f"cycle {i+1}: picture frozen"); return
    result("PASS", "pip_screen_cycle", f"{cycles} cycles, picture moving after each (PiP left up)")


CASES.update({"pip_swipe": case_pip_swipe, "pip_screen_cycle": case_pip_screen_cycle, "play": case_play, "aspect": case_aspect, "pip": case_pip, "close_screen": case_close_screen,
              "kill_ui": case_kill_ui, "screen_off": case_screen_off, "stop": case_stop})


# ---------------- Task 3: open from MiXplorer (ACTION_VIEW), always replace ----------------
OPEN = PKG + "/.player.OpenActivity"


def view(uri, mime="video/*"):
    return sh(f"/system/bin/am start -a android.intent.action.VIEW -d {json.dumps(uri)} -t {mime} -n {OPEN} --grant-read-uri-permission")


def media_uri(name):
    out = sh(f"content query --uri content://media/external/video/media --projection _id:_data --where \"_data LIKE '%{name}'\"")
    m = re.search(r"_id=(\d+)", out)
    if not m:   # not indexed yet: ask MediaStore to scan the fixture dir, then retry
        sh(f"/system/bin/am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file://{FIX}{name}"); time.sleep(3)
        out = sh(f"content query --uri content://media/external/video/media --projection _id:_data --where \"_data LIKE '%{name}'\"")
        m = re.search(r"_id=(\d+)", out)
    return f"content://media/external/video/media/{m.group(1)}" if m else None


def playing_path(suffix, secs=15):
    # retries through brief IPC gaps while the surface is being rebuilt for the new file
    return wait_for(lambda: (str(prop("path") or "").endswith(suffix) or None) and (prop("time-pos") or 0) > 0.5, secs, step=0.3)


def case_view_file():
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    view("file://" + FIX + "h264_1080p.mp4", "video/mp4")
    ok = playing_path("h264_1080p.mp4")
    result("PASS" if ok else "FAIL", "view_file", f"path={prop('path')} time-pos={prop('time-pos')}")
    stop()


def case_content_uri():
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    u = media_uri("vp9_1080p.webm")
    if not u: result("FAIL", "content_uri", "fixture not in MediaStore"); return
    view(u, "video/webm")
    ok = wait_for(lambda: str(prop("path") or "").startswith("fdclose://") and (prop("time-pos") or 0) > 0.5, 15)
    result("PASS" if ok else "FAIL", "content_uri", f"{u} -> path={prop('path')} time-pos={prop('time-pos')}")
    stop()


def case_replace():
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    view("file://" + FIX + "h264_1080p.mp4", "video/mp4"); playing_path("h264_1080p.mp4"); time.sleep(2)
    view("file://" + FIX + "vp9_1080p.webm", "video/webm")
    ok = playing_path("vp9_1080p.webm")
    t = prop("time-pos") or 99
    procs = sh("su -c 'pidof com.termux.window'").split()
    if not ok: result("FAIL", "replace", f"second file not playing (path={prop('path')})")
    elif t > 3: result("FAIL", "replace", f"time-pos {t} - old position carried over?")
    elif len(procs) != 1: result("FAIL", "replace", f"{len(procs)} player processes")
    else: result("PASS", "replace", "second file replaced the first, one process")
    stop()


def case_rapid_replace():
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    view("file://" + FIX + "hevc10_2160p.mkv", "video/x-matroska"); time.sleep(0.1)
    view("file://" + FIX + "h264_1080p.mp4", "video/mp4")
    ok = playing_path("h264_1080p.mp4"); time.sleep(2)
    still = str(prop("path") or "").endswith("h264_1080p.mp4")
    result("PASS" if ok and still else "FAIL", "rapid_replace", f"path={prop('path')}")
    stop()


def case_no_task():
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    view("file://" + FIX + "h264_1080p.mp4", "video/mp4"); playing_path("h264_1080p.mp4")
    # The visible player's own task is listed while on top (Android shows the top task even if excluded);
    # what must not exist is a task from the invisible opener (affinity "" -> plain "A=1000:com.termux.window}").
    opener = "OpenActivity" in sh("dumpsys activity activities | grep -E 'ActivityRecord'")
    opener_task = any("A=1000:com.termux.window}" in l for l in sh("dumpsys activity recents").splitlines() if "* Recent #" in l)
    result("PASS" if not opener and not opener_task else "FAIL", "no_task",
           f"opener alive={opener}, opener task in recents={opener_task}")
    stop()


def case_video_only():
    """Screen recording without audio: must play (video waits for the surface instead of the file ending)."""
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    view("file://" + FIX + "videoonly_portrait.mp4", "video/mp4")
    ok = wait_for(lambda: (prop("time-pos") or 0) > 1.5, 15)
    fr = prop("estimated-frame-number")
    hw = prop("hwdec-current")
    result("PASS" if ok and fr else "FAIL", "video_only", f"time-pos={prop('time-pos')} frames={fr} hwdec={hw}")
    stop()


CASES.update({"video_only": case_video_only, "view_file": case_view_file, "content_uri": case_content_uri, "replace": case_replace,
              "rapid_replace": case_rapid_replace, "no_task": case_no_task})

if __name__ == "__main__":
    if len(sys.argv) < 2 or sys.argv[1] not in CASES:
        print("usage: float-player-test.py <" + "|".join(CASES) + "> [args]"); sys.exit(2)
    CASES[sys.argv[1]](*sys.argv[2:])
    sys.exit(rc)
