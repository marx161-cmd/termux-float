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
    return fn() or None       # one last look: a single slow dumpsys/IPC call can eat the whole window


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
    # only the player's own notification (id 1): the comrade card (id 10) is a Float notification too
    notif = bool(re.search(r"NotificationRecord\([^)]*pkg=com\.termux\.window[^)]*id=1 ", sh("dumpsys notification")))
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


# ---------------- Task 4: audio mode (video decoder off) + battery ----------------
def hw_video_codecs():
    p = sh("su -c 'pidof com.termux.window'").strip()
    if not p: return 0
    out = sh("dumpsys media.resource_manager", root=True)
    blk = out.split(f"Pid: {p}\n", 1)[1].split("    Pid: ", 1)[0] if f"Pid: {p}\n" in out else ""
    return blk.count("hw-video-codec:[]:1") // 2 if "battery/hw-video-codec" in blk else blk.count("hw-video-codec")


def vid_off():
    v = prop("vid")
    return v in (False, "no")


def looping(fixture="h264_1080p.mp4"):
    ok = fresh(fixture)
    ipc("set_property", "loop-file", "inf")
    return ok


def case_hide_audio():
    if not looping(): result("FAIL", "hide_audio", "not playing"); return
    before = hw_video_codecs()
    service("HIDE"); time.sleep(2)
    after = hw_video_codecs()
    adv, a, b = advancing()
    tracks = prop("current-tracks/video/id")
    if not vid_off(): result("FAIL", "hide_audio", f"vid={prop('vid')}")
    elif tracks is not None: result("FAIL", "hide_audio", f"video track still selected ({tracks})")
    elif after >= before or after != 0: result("FAIL", "hide_audio", f"hw video codecs {before}->{after}")
    elif not adv: result("FAIL", "hide_audio", f"audio stopped {a}->{b}")
    else: result("PASS", "hide_audio", f"vid=no, hw video codecs {before}->{after}, audio advancing")
    stop()


def case_video_resume(hidden_secs="15"):
    if not looping("vp9_1080p.webm"): result("FAIL", "video_resume", "not playing"); return
    service("HIDE"); time.sleep(int(hidden_secs))
    service("SHOW")
    ok = wait_for(lambda: not vid_off() and (prop("estimated-frame-number") is not None), 6)
    time.sleep(1)                                   # let the exact seek settle
    vt, apos = prop("time-pos") or 0, prop("audio-pts")
    apos = vt if apos is None else apos
    f0 = prop("estimated-frame-number") or 0; time.sleep(1.5); f1 = prop("estimated-frame-number") or 0
    if not ok: result("FAIL", "video_resume", "video did not come back")
    elif f1 == f0: result("FAIL", "video_resume", f"picture frozen at frame {f0}")
    elif abs(vt - apos) > 1.0: result("FAIL", "video_resume", f"video {vt:.2f} vs audio {apos:.2f}")
    else: result("PASS", "video_resume", f"after {hidden_secs}s hidden: video back, frames {f0}->{f1}, A/V {vt:.2f}/{apos:.2f}")
    stop()


def screen_off_on():
    sh("input keyevent KEYCODE_SLEEP")
    mid = wait_for(vid_off, 3)                       # audio mode must follow the screen within 3 s
    sh("input keyevent KEYCODE_WAKEUP")
    return mid


def case_screen_cycle():
    if not looping(): result("FAIL", "screen_cycle", "not playing"); return
    mid = screen_off_on()
    back = wait_for(lambda: not vid_off(), 40)        # needs unlock (PiP/players hidden on the lock screen)
    result("PASS" if mid and back else "FAIL", "screen_cycle", f"screen off: vid off={mid}; after on+unlock: video back={bool(back)}")
    stop()


def case_screen_cycle_hidden():
    if not looping(): result("FAIL", "screen_cycle_hidden", "not playing"); return
    service("HIDE"); time.sleep(2)
    screen_off_on(); time.sleep(8)
    adv, a, b = advancing()
    result("PASS" if vid_off() and adv else "FAIL", "screen_cycle_hidden", f"stays audio: vid off={vid_off()}, audio {a:.1f}->{b:.1f}")
    stop()


def case_audio_file():
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    view("file://" + FIX + "tone.opus", "audio/ogg")
    ok = wait_for(lambda: (prop("time-pos") or 0) > 1, 15)
    shown = wait_for(lambda: "PlayerActivity" in sh("dumpsys activity activities | grep -i resumed"), 5)
    controls = wait_for(lambda: ui_find("Pause"), 5)
    codecs = hw_video_codecs()
    if not ok: result("FAIL", "audio_file", "not playing")
    elif not shown or not controls: result("FAIL", "audio_file", f"screen={bool(shown)} controls={bool(controls)} (music = controls over see-through)")
    elif codecs: result("FAIL", "audio_file", f"{codecs} hw video codecs")
    else: result("PASS", "audio_file", "plays, controls screen shown, no video codec")
    stop()


def cpu_ticks():
    p = sh("su -c 'pidof com.termux.window'").strip()
    st = sh(f"cat /proc/{p}/stat", root=True).split(")")[-1].split()
    return int(st[11]) + int(st[12])   # utime + stime (fields 14, 15)


def case_battery(secs="60"):
    secs = int(secs)
    # A: a 4K AV1 video in audio mode (screen gone, decoder off)
    if not looping("av1_hdr10_2160p.mkv"): result("FAIL", "battery", "not playing"); return
    ipc("set_property", "volume", 5)                # quiet: the user may be near the phone
    service("HIDE"); time.sleep(3)
    t0 = cpu_ticks(); time.sleep(secs); va = cpu_ticks() - t0
    layer = "SurfaceView[com.termux.window" in sh("dumpsys SurfaceFlinger --list", root=True)
    stop()
    # B: plain audio file
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    view("file://" + FIX + "tone.opus", "audio/ogg"); wait_for(lambda: (prop("time-pos") or 0) > 1, 15)
    ipc("set_property", "loop-file", "inf"); ipc("set_property", "volume", 5); time.sleep(2)
    t0 = cpu_ticks(); time.sleep(secs); au = cpu_ticks() - t0
    stop()
    ratio = va / max(au, 1)
    msg = f"CPU over {secs}s: video-in-audio-mode {va} ticks ({va/secs:.1f}%), tone {au} ticks ({au/secs:.1f}%), ratio {ratio:.2f}; GPU layer while hidden={layer}"
    result("PASS" if ratio <= 1.5 and not layer else "FAIL", "battery", msg)


def case_relaunch_no_loop():
    """Screen off then on under the lock screen while full screen: at most one PiP relaunch, never a loop."""
    if not looping(): result("FAIL", "relaunch_no_loop", "not playing"); return
    sh("logcat -c")
    sh("input keyevent KEYCODE_SLEEP"); time.sleep(1); sh("input keyevent KEYCODE_WAKEUP"); time.sleep(10)
    n = logcat().count("relaunch into PiP")
    adv, a, b = advancing()
    result("PASS" if n <= 1 and adv else "FAIL", "relaunch_no_loop", f"{n} relaunches in 10 s, audio {a:.1f}->{b:.1f}")
    stop()


CASES.update({"relaunch_no_loop": case_relaunch_no_loop, "hide_audio": case_hide_audio, "video_resume": case_video_resume, "screen_cycle": case_screen_cycle,
              "screen_cycle_hidden": case_screen_cycle_hidden, "audio_file": case_audio_file, "battery": case_battery})


# ---------------- final review fixes ----------------
def crashed_since(mark):
    out = sh("logcat -d -v epoch -b crash", timeout=10)
    return any(PKG in l and float(l.split()[0]) > mark for l in out.splitlines() if l[:1].isdigit()) or \
        "Fatal signal" in sh(f"logcat -d -v epoch -s DEBUG:* libc:F", timeout=10)


def case_teardown_race():
    """STOP then an immediate PLAY (and STOP right after a video-only PLAY): no crash, the new file plays."""
    sh("/system/bin/am force-stop " + PKG); time.sleep(1); sh("logcat -c -b all")
    mark = time.time()
    service("PLAY", uri=FIX + "videoonly_portrait.mp4"); time.sleep(0.05); service("STOP")
    time.sleep(4)
    service("PLAY", uri=FIX + "h264_1080p.mp4"); time.sleep(0.3); service("STOP"); time.sleep(0.2)
    service("PLAY", uri=FIX + "vp9_1080p.webm")
    ok = wait_for(lambda: str(prop("path") or "").endswith("vp9_1080p.webm") and (prop("time-pos") or 0) > 1, 15)
    crash = "Fatal signal" in sh("logcat -d -b crash") or "FATAL EXCEPTION" in sh("logcat -d -b crash")
    alive = service_running()
    if crash: result("FAIL", "teardown_race", "crash logged")
    elif not ok: result("FAIL", "teardown_race", f"queued PLAY lost (path={prop('path')}, service running={alive})")
    else: result("PASS", "teardown_race", "no crash, PLAY after STOP plays")
    stop()


def case_ipc_quit():
    """'quit' over the IPC socket must not leave a zombie: service + notification go, next PLAY works."""
    if not fresh(): result("FAIL", "ipc_quit", "not playing"); return
    ipc("quit"); gone = wait_for(lambda: not service_running(), 6)
    service("PLAY", uri=FIX + "h264_1080p.mp4")
    again = wait_for(lambda: (prop("time-pos") or 0) > 1, 15)
    result("PASS" if gone and again else "FAIL", "ipc_quit", f"service gone after quit={bool(gone)}, next PLAY plays={bool(again)}")
    stop()


def case_view_reject():
    """The exported opener only accepts file (/sdcard, /storage), content and http(s)."""
    sh("/system/bin/am force-stop " + PKG); time.sleep(1); sh("logcat -c")
    bad = ["av://lavfi:sine=frequency=1000", "fdclose://5", "file:///data/system/packages.xml", "memory://x"]
    for u in bad:
        sh(f"/system/bin/am start -a android.intent.action.VIEW -d '{u}' -n {OPEN}")
        time.sleep(1.5)
    loaded = [l for l in logcat().splitlines() if "loadfile" in l]
    result("PASS" if not loaded else "FAIL", "view_reject", "all rejected" if not loaded else f"loaded: {loaded}")
    stop()


def case_hook_timeout_locked():
    """Video-only file while the screen is off (no surface possible): video decoding must stay off."""
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    sh("input keyevent KEYCODE_SLEEP"); time.sleep(2)
    service("PLAY", uri=FIX + "videoonly_portrait.mp4"); time.sleep(6)
    codecs, v = hw_video_codecs(), prop("vid")
    sh("input keyevent KEYCODE_WAKEUP")
    ok = codecs == 0 and v in (False, "no", None)
    result("PASS" if ok else "FAIL", "hook_timeout_locked", f"hw video codecs={codecs}, vid={v}")
    stop()


def case_notif_actions():
    """Notification has Pause/Stop; the pause action toggles mpv pause (music has no screen yet)."""
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    view("file://" + FIX + "tone.opus", "audio/ogg"); wait_for(lambda: (prop("time-pos") or 0) > 1, 15)
    n = sh("dumpsys notification --noredact")
    i = n.find("key=0|com.termux.window|1|")          # the player's own notification (id 1), not the comrade card
    blk = n[i:][:4000] if i >= 0 else ""
    has = "Pause" in blk and "Stop" in blk
    service("TOGGLE_PAUSE"); time.sleep(1); paused = prop("pause")
    service("TOGGLE_PAUSE"); time.sleep(1); resumed = prop("pause") is False
    result("PASS" if has and paused is True and resumed else "FAIL", "notif_actions",
           f"actions in notification={has}, pause->{paused}, again->{not resumed and 'still paused' or 'playing'}")
    stop()


CASES.update({"teardown_race": case_teardown_race, "ipc_quit": case_ipc_quit, "view_reject": case_view_reject,
              "hook_timeout_locked": case_hook_timeout_locked, "notif_actions": case_notif_actions})


# ---------------- plan 3: MediaSession ----------------

def session_block(tag=None):
    """One session's block from dumpsys media_session: from its header line '    <tag> com.termux.window/<tag>/<id>'
    to the next session header. tag None = first session of our package."""
    out = sh("dumpsys media_session")
    hdr = re.compile(r"^    (\S+) (\S+)/(\S+)/(\d+) \(userId=\d+\)$", re.M)
    heads = list(hdr.finditer(out))
    for i, m in enumerate(heads):
        if m.group(2) != PKG or (tag is not None and m.group(3) != tag):
            continue
        end = heads[i + 1].start() if i + 1 < len(heads) else len(out)
        return out[m.start():end]
    return ""


def local_session():
    return session_block("Float")


def play_tone(force_stop=True):
    if force_stop:                 # (also kills the comrade remote: remote tests pass False)
        sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    view("file://" + FIX + "tone.opus", "audio/ogg")
    return wait_for(lambda: (prop("time-pos") or 0) > 1, 15)


def case_session_state():
    """MediaSession exists, is active and follows mpv's pause; title = media-title."""
    play_tone()
    b1 = wait_for(lambda: "state=PLAYING(3)" in local_session() and local_session(), 5) or local_session()
    ipc("set_property", "pause", True)
    b2 = wait_for(lambda: "state=PAUSED(2)" in local_session() and local_session(), 3) or local_session()
    title = prop("media-title") or "?"
    ok = "active=true" in b1 and "state=PLAYING(3)" in b1 and "state=PAUSED(2)" in b2 and title in b1
    result("PASS" if ok else "FAIL", "session_state",
           f"playing={'PLAYING(3)' in b1} active={'active=true' in b1} paused={'PAUSED(2)' in b2} title_in_meta={title in b1}")
    stop()


def case_session_keys():
    """Media key play-pause reaches mpv through the session (remote on test topics: a stray key must never reach
    the user's real comrade playback)."""
    play_tone(); remote_test_mode(); time.sleep(1)
    mbs = re.search(r"Media button session is (\S+)", sh("dumpsys media_session"))
    sh("cmd media_session dispatch play-pause"); time.sleep(1.5); p1 = prop("pause")
    mbs = re.search(r"Media button session is (\S+)", sh("dumpsys media_session"))
    sh("cmd media_session dispatch play-pause"); time.sleep(1.5); p2 = prop("pause")
    result("PASS" if p1 is True and p2 is False else "FAIL", "session_keys", f"after key1 pause={p1}, key2 pause={p2}")
    stop(); remote_restore()


def case_session_seek():
    """Seek is offered (ACTION_SEEK_TO=256) and the duration metadata matches mpv."""
    play_tone(); time.sleep(1)
    b = local_session()
    import re
    m = re.search(r"actions=(\d+)", b)
    acts = int(m.group(1)) if m else 0
    # dumpsys prints only the metadata key count: tone.opus has title + duration (no artist) = 2
    d = re.search(r"metadata: size=(\d+)", b)
    size = int(d.group(1)) if d else -1
    ok = acts & 256 and size == 2 and (prop("duration") or 0) > 0
    result("PASS" if ok else "FAIL", "session_seek", f"actions={acts} seek={bool(acts & 256)} metadata keys={size} (want 2: title+duration)")
    stop()


def case_session_no_resurrect():
    """After STOP, a media key must not start the player again."""
    play_tone(); stop(); time.sleep(1)
    sh("cmd media_session dispatch play"); time.sleep(2)
    alive = service_running() or os.path.exists(IPC) and prop("pid") is not None
    result("FAIL" if alive else "PASS", "session_no_resurrect", f"service/mpv alive after key={alive}")
    stop()


CASES.update({"session_state": case_session_state, "session_keys": case_session_keys,
              "session_seek": case_session_seek, "session_no_resurrect": case_session_no_resurrect})


# ---------------- plan 3: hardening ----------------

def notif_text():
    n = sh("dumpsys notification --noredact")
    return n


def case_old_libmpv():
    """A loadable lib that isn't a usable libmpv -> user-visible notification, service gone, no crash."""
    sh("/system/bin/am force-stop " + PKG); time.sleep(1); sh("logcat -c")
    service("PROBE", uri="file://" + FIX + "h264_1080p.mp4", libpath="/system/lib64/libc.so")
    time.sleep(4)
    shown = "Termux mpv" in notif_text()
    crash = PKG in sh("logcat -d -b crash", timeout=10)
    ok = shown and not crash and not service_running()
    result("PASS" if ok else "FAIL", "old_libmpv", f"notification={shown} crash={crash} service={service_running()}")


def case_missing_notice():
    """Missing libmpv -> the same visible notification."""
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    service("PROBE", uri="file://" + FIX + "h264_1080p.mp4", libpath="/nonexistent/libmpv.so")
    time.sleep(4)
    shown = "Termux mpv" in notif_text()
    result("PASS" if shown else "FAIL", "missing_notice", f"notification shown={shown}")


def app_pid():
    return sh("pidof " + PKG, root=True).strip().split(" ")[0]


def fd_count(pid):
    if not pid:
        return -1
    out = sh(f"ls /proc/{pid}/fd", root=True)
    return -1 if "No such file" in out else len(out.split())


def case_fd_leak():
    """content:// opens whose PLAY never reaches mpv (queued during teardown, replaced) must not leak fds.
    Measured while playing (the process exits after a plain STOP)."""
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    uri = "content://media/external/video/media/" + media_uri("h264_1080p.mp4")
    view(uri); wait_for(lambda: (prop("time-pos") or 0) > 2, 15); time.sleep(2)
    pid = app_pid(); base = fd_count(pid)
    service("STOP")
    for _ in range(20):
        view(uri)
    wait_for(lambda: (prop("time-pos") or 0) > 2, 20); time.sleep(2)
    after = fd_count(app_pid()) if app_pid() == pid else -1
    ok = base > 0 and after > 0 and after - base <= 3
    result("PASS" if ok else "FAIL", "fd_leak", f"fds while playing: before={base} after storm={after} (same pid={app_pid() == pid})")
    stop()


def case_service_killed():
    """Service stopped from outside (am stopservice ~ system kill path): onDestroy cleans up mpv + receiver."""
    sh("/system/bin/am force-stop " + PKG); time.sleep(1); sh("logcat -c")
    view("file://" + FIX + "tone.opus", "audio/ogg"); wait_for(lambda: (prop("time-pos") or 0) > 1, 15)
    sh("am stopservice -n " + SVC); time.sleep(3)
    log = sh("logcat -d -v brief", timeout=20)
    leaked = "IntentReceiverLeaked" in log or "has leaked IntentReceiver" in log
    mpv_alive = prop("time-pos") is not None
    ok = not leaked and not mpv_alive
    result("PASS" if ok else "FAIL", "service_killed", f"receiver leaked={leaked} mpv still answering={mpv_alive}")
    stop()


CASES.update({"old_libmpv": case_old_libmpv, "missing_notice": case_missing_notice, "fd_leak": case_fd_leak,
              "service_killed": case_service_killed})


# ---------------- plan 3: comrade remote ----------------
RSVC = PKG + "/.remote.RemoteService"
TP = "cybersyn/test"                       # test topic prefix: the real relay never publishes here
COMRADE = "comrade@100.108.8.60"
ART = "0015d121229e2eefac1588a5fe47f3980995403a398a221d686d14ad207d6b63"   # an art file cached on comrade


def remote(action, **extras):
    ex = " ".join(f"--es {k} {json.dumps(str(v))}" for k, v in extras.items())
    return sh(f"am startservice -n {RSVC} -a {ACT}{action} {ex}")


def cpub(msg, topic=TP + "/comrade/media/status"):
    """Publish on comrade's broker. Two shells (phone, comrade) parse the line: quote for both."""
    import shlex
    payload = msg if isinstance(msg, str) else json.dumps(msg, separators=(",", ":"))
    remote_cmd = f"mosquitto_pub -h 127.0.0.1 -t {shlex.quote(topic)} -m {shlex.quote(payload)}"
    sh(f"ssh -o BatchMode=yes {COMRADE} {shlex.quote(remote_cmd)}")


def fake(title="FloatTest", playing=True, **kw):
    p = {"name": "test", "title": title, "artist": "Tester", "is_playing": playing, "position_ms": 1000,
         "length_ms": 200000, "can_seek": True, "can_play": True, "can_pause": True, "can_go_next": True,
         "can_go_previous": True}
    p.update(kw)
    return {"players": [p], "active": "test"}


def remote_session():
    return session_block("comrade")


def remote_test_mode(**extras):
    remote("REMOTE_ON", prefix=TP, **extras); time.sleep(3)


def rstatus():
    try:
        return open("/data/data/com.termux/files/usr/tmp/float-remote.status").read()
    except OSError:
        return ""


def remote_restore():
    remote("REMOTE_ON")                    # back to the real topics


def case_remote_card():
    """Fake comrade status -> a 'comrade' session, PLAYING, with the title; pause status -> PAUSED."""
    remote_test_mode()
    cpub(fake())
    b1 = wait_for(lambda: "state=PLAYING(3)" in remote_session() and remote_session(), 8) or remote_session()
    cpub(fake(playing=False))
    b2 = wait_for(lambda: "state=PAUSED(2)" in remote_session() and remote_session(), 6) or remote_session()
    ok = "FloatTest" in b1 and "PLAYING(3)" in b1 and "PAUSED(2)" in b2
    result("PASS" if ok else "FAIL", "remote_card", f"title={'FloatTest' in b1} playing={'PLAYING(3)' in b1} paused={'PAUSED(2)' in b2}")
    cpub({"players": []}); remote_restore()


def case_remote_action():
    """A session command reaches comrade's action topic."""
    remote_test_mode()
    cpub(fake()); wait_for(lambda: "FloatTest" in remote_session(), 8)
    sub = subprocess.Popen(f"ssh -o BatchMode=yes {COMRADE} timeout 10 mosquitto_sub -h 127.0.0.1 -C 1 -t {TP}/comrade/action",
                           shell=True, stdout=subprocess.PIPE, text=True)
    time.sleep(2.5)
    remote("REMOTE_CMD", cmd="mpris.pause")
    out = (sub.communicate(timeout=15)[0] or "").strip()
    result("PASS" if out == "mpris.pause" else "FAIL", "remote_action", f"comrade received {out!r}")
    cpub({"players": []}); remote_restore()


def case_remote_gone():
    """Empty player list -> card gone at once; silence for 30 s -> card gone too."""
    remote_test_mode()
    cpub(fake()); wait_for(lambda: "FloatTest" in remote_session(), 8)
    cpub({"players": []})
    gone1 = wait_for(lambda: remote_session() == "", 5)
    cpub(fake()); wait_for(lambda: "FloatTest" in remote_session(), 8)
    gone2 = wait_for(lambda: remote_session() == "", 40, step=2)
    result("PASS" if gone1 and gone2 else "FAIL", "remote_gone", f"empty list -> gone={bool(gone1)}, 30 s silence -> gone={bool(gone2)}")
    remote_restore()


def case_remote_offline():
    """Unreachable broker: no crash, connect attempts back off (<= 7 in 40 s)."""
    remote_test_mode(port="1")
    time.sleep(40)
    st = rstatus()
    import re
    m = re.search(r"attempts=(\d+)", st)
    tries = int(m.group(1)) if m and "broker=100.108.8.60:1 " in st else -1
    crash = PKG in sh("logcat -d -b crash", timeout=10)
    alive = "RemoteService" in sh("dumpsys activity services " + PKG)
    ok = 1 <= tries <= 7 and not crash and alive
    result("PASS" if ok else "FAIL", "remote_offline", f"connect attempts in 40 s={tries} crash={crash} service alive={alive}")
    remote_restore()


def case_remote_vs_local():
    """Local playback + comrade status ticks: local never paused; the media key goes to local (started last)."""
    remote_test_mode()
    cpub(fake()); wait_for(lambda: "FloatTest" in remote_session(), 8)
    play_tone(force_stop=False); time.sleep(1)
    paused_by_tick = False
    for _ in range(8):
        cpub(fake()); time.sleep(1)
        if prop("pause") is True: paused_by_tick = True
    sub = subprocess.Popen(f"ssh -o BatchMode=yes {COMRADE} timeout 8 mosquitto_sub -h 127.0.0.1 -C 1 -t {TP}/comrade/action",
                           shell=True, stdout=subprocess.PIPE, text=True)
    time.sleep(2.5)
    mbs = re.search(r"Media button session is (\S+)", sh("dumpsys media_session"))
    sh("cmd media_session dispatch play-pause"); time.sleep(1.5)
    local_paused = prop("pause") is True
    sent = (sub.communicate(timeout=15)[0] or "").strip()
    ok = not paused_by_tick and local_paused and sent == ""
    result("PASS" if ok else "FAIL", "remote_vs_local", f"ticks paused local={paused_by_tick}, key paused local={local_paused}, key sent to comrade={sent!r}, "
           f"media button session={mbs.group(1) if mbs else '?'}")
    stop(); cpub({"players": []}); remote_restore()


def case_remote_art():
    """album_art_hash -> art fetched from comrade (ssh) and set on the session (metadata gets a 3rd+ key)."""
    sh("logcat -c")
    remote_test_mode()
    cpub(fake(album_art_hash=ART, album_art_ready=True))
    ok = wait_for(lambda: "remote: art " + ART[:12] in logcat(), 15)
    b = remote_session()
    import re
    m = re.search(r"metadata: size=(\d+)", b)
    size = int(m.group(1)) if m else -1
    # title, artist, duration, art = 4
    result("PASS" if ok and size >= 4 else "FAIL", "remote_art", f"art logged={bool(ok)} metadata keys={size} (want >= 4)")
    cpub({"players": []}); remote_restore()


CASES.update({"remote_card": case_remote_card, "remote_action": case_remote_action, "remote_gone": case_remote_gone,
              "remote_offline": case_remote_offline, "remote_vs_local": case_remote_vs_local, "remote_art": case_remote_art})


def remote_notif_present():
    n = sh("dumpsys notification --noredact")
    return "pkg=com.termux.window" in n and "id=10 " in n.replace("id=10,", "id=10 ")


def case_remote_card_while_local():
    """Comrade card stays shown while local plays (only its media keys step back)."""
    remote_test_mode()
    cpub(fake()); wait_for(lambda: "FloatTest" in remote_session(), 8)
    play_tone(force_stop=False); time.sleep(2)
    cpub(fake(playing=False)); time.sleep(2)
    shown = remote_notif_present()
    paused_state = "PAUSED(2)" in remote_session()
    result("PASS" if shown and paused_state else "FAIL", "remote_card_while_local",
           f"comrade notification shown={shown}, card follows status={paused_state}")
    stop(); cpub({"players": []}); remote_restore()


def case_remote_keys_after_local():
    """Local stopped -> the media key controls comrade again."""
    remote_test_mode()
    cpub(fake()); wait_for(lambda: "FloatTest" in remote_session(), 8)
    play_tone(force_stop=False); time.sleep(1); stop(); time.sleep(1)
    sub = subprocess.Popen(f"ssh -o BatchMode=yes {COMRADE} timeout 8 mosquitto_sub -h 127.0.0.1 -C 1 -t {TP}/comrade/action",
                           shell=True, stdout=subprocess.PIPE, text=True)
    time.sleep(2.5)
    sh("cmd media_session dispatch play-pause")
    sent = (sub.communicate(timeout=15)[0] or "").strip()
    mbs = re.search(r"Media button session is (\S+)", sh("dumpsys media_session"))
    ours = bool(mbs) and mbs.group(1).startswith(PKG + "/comrade/")
    # Android routes keys by recent AUDIO playback; the comrade card plays none, so another app (TTS...) may win.
    kind = "PASS" if sent.startswith("mpris.") else ("FAIL" if ours else "SKIP")
    result(kind, "remote_keys_after_local",
           f"comrade received {sent!r}, media button session={mbs.group(1) if mbs else '?'}")
    cpub({"players": []}); remote_restore()


CASES.update({"remote_card_while_local": case_remote_card_while_local, "remote_keys_after_local": case_remote_keys_after_local})


# ---------------- plan 3: player-screen controls ----------------

CTL = {"Close": "ctl_close", "Back 10 seconds": "ctl_back10", "Forward 10 seconds": "ctl_fwd10",
       "Picture in picture": "ctl_pip", "Seek": "ctl_seek", "Pause": "ctl_playpause", "Play": "ctl_playpause"}
VIEW = re.compile(r"^( *)\S+\{\S+ (\S)\S* \S+ (-?\d+),(-?\d+)-(-?\d+),(-?\d+)(?: #\S+ ([^}\s]+))?")


def ui_views():
    """Visible views of the top activity with ids: id -> (cx, cy). From `dumpsys activity top` (works while the screen
    keeps changing, unlike uiautomator, which waits for an idle UI forever). Bounds there are parent-relative."""
    out = sh("dumpsys activity top", timeout=20)
    i = out.rfind("PlayerActivity")
    if "View Hierarchy" not in out or i < 0:
        return {}
    out = out[out.find("View Hierarchy", out.rfind("ACTIVITY com.termux.window/.player.PlayerActivity")):]
    stack, found = [], {}                         # (indent, abs_left, abs_top, visible)
    for line in out.splitlines()[1:]:
        m = VIEW.match(line)
        if not m:
            if stack and not line.startswith("      "): break
            continue
        ind = len(m.group(1)); vis = m.group(2) != "G"       # controls hide with GONE
        l, t, r, b = (int(m.group(k)) for k in (3, 4, 5, 6))
        while stack and stack[-1][0] >= ind: stack.pop()
        pl, pt, pv = (stack[-1][1], stack[-1][2], stack[-1][3]) if stack else (0, 0, True)
        al, at, v = pl + l, pt + t, pv and vis
        stack.append((ind, al, at, v))
        vid = m.group(7)
        if vid and vid.startswith("app:id/ctl_") and v:
            found[vid[7:]] = (al + (r - l) // 2, at + (b - t) // 2)
    return found


def ui_all(view_id):
    """All visible views with this id, top to bottom (rows of the browser list): [(cx, cy), ...]."""
    out = sh("dumpsys activity top", timeout=20)
    j = out.rfind("ACTIVITY com.termux.window/")
    out = out[out.find("View Hierarchy", j):] if j >= 0 else ""
    stack, found = [], []
    for line in out.splitlines()[1:]:
        m = VIEW.match(line)
        if not m:
            if stack and not line.startswith("      "): break
            continue
        ind = len(m.group(1)); vis = m.group(2) != "G"
        l, t, r, b = (int(m.group(k)) for k in (3, 4, 5, 6))
        while stack and stack[-1][0] >= ind: stack.pop()
        pl, pt, pv = (stack[-1][1], stack[-1][2], stack[-1][3]) if stack else (0, 0, True)
        al, at, v = pl + l, pt + t, pv and vis
        stack.append((ind, al, at, v))
        if m.group(7) == "app:id/" + view_id and v:
            found.append((al + (r - l) // 2, at + (b - t) // 2))
    return sorted(found, key=lambda c: c[1])


def ui_find(desc):
    """'Pause'/'Play' also need mpv's state (same button)."""
    c = ui_views().get(CTL[desc])
    if c and desc in ("Pause", "Play") and (prop("pause") is True) != (desc == "Play"):
        return None
    return c


def ui_tap(desc):
    c = ui_find(desc)
    if c:
        sh(f"input tap {c[0]} {c[1]}")
    return c


def play_video_screen():
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    view("file://" + FIX + "h264_1080p.mp4")
    return wait_for(lambda: (prop("time-pos") or 0) > 1, 15)


def show_controls():
    if not ui_find("Pause") and not ui_find("Play"):
        sh("input tap 640 1428")           # centre tap toggles the controls
        time.sleep(0.8)


def case_controls_pause():
    play_video_screen(); show_controls()
    t1 = ui_tap("Pause"); time.sleep(1); p1 = prop("pause")
    show_controls()
    t2 = ui_tap("Play"); time.sleep(1); p2 = prop("pause")
    ok = t1 and t2 and p1 is True and p2 is False
    result("PASS" if ok else "FAIL", "controls_pause", f"pause button={bool(t1)} -> pause={p1}; play button={bool(t2)} -> pause={p2}")
    stop()


def case_controls_skip():
    play_video_screen(); show_controls(); time.sleep(0.5)
    a = prop("time-pos") or 0
    t = ui_tap("Forward 10 seconds"); time.sleep(1.5)
    b = prop("time-pos") or 0
    show_controls()
    ui_tap("Back 10 seconds"); time.sleep(1.5)
    c = prop("time-pos") or 0
    ok = t and b - a >= 8 and b - c >= 8
    result("PASS" if ok else "FAIL", "controls_skip", f"t {a:.1f} -> +10 {b:.1f} -> -10 {c:.1f}")
    stop()


def case_controls_autohide():
    play_video_screen(); show_controls()
    vis = bool(ui_find("Pause"))
    time.sleep(5)
    hidden = not ui_find("Pause")
    sh("input tap 640 1428"); time.sleep(0.8)
    back = bool(ui_find("Pause"))
    ok = vis and hidden and back
    result("PASS" if ok else "FAIL", "controls_autohide", f"shown={vis} hidden after 5 s={hidden} tap shows again={back}")
    stop()


def case_controls_close():
    play_video_screen(); show_controls()
    t = ui_tap("Close"); time.sleep(2)
    gone = "PlayerActivity" not in sh("dumpsys activity activities | grep -i resumed")
    a = prop("time-pos") or 0; time.sleep(2); b = prop("time-pos") or 0
    ok = t and gone and b > a and prop("vid") is False
    result("PASS" if ok else "FAIL", "controls_close", f"close={bool(t)} screen gone={gone} audio {a:.1f}->{b:.1f} vid={prop('vid')}")
    stop()


def case_controls_pip():
    play_video_screen(); show_controls()
    t = ui_tap("Picture in picture"); time.sleep(2)
    win = sh("dumpsys window windows")
    pip = "mWindowingMode=pinned" in (win[win.find("PlayerActivity}"):][:6000] if "PlayerActivity}" in win else "")
    result("PASS" if t and pip else "FAIL", "controls_pip", f"pip button={bool(t)} pinned={pip}")
    stop()


CASES.update({"controls_pause": case_controls_pause,
              "controls_autohide": case_controls_autohide, "controls_close": case_controls_close,
              "controls_pip": case_controls_pip})


# ---------------- plan 3 final review fixes ----------------

def comrade_gets_key():
    sub = subprocess.Popen(f"ssh -o BatchMode=yes {COMRADE} timeout 8 mosquitto_sub -h 127.0.0.1 -C 1 -t {TP}/comrade/action",
                           shell=True, stdout=subprocess.PIPE, text=True)
    time.sleep(2.5)
    sh("cmd media_session dispatch play-pause")
    return (sub.communicate(timeout=15)[0] or "").strip()


def case_keys_takeover():
    """Local paused, then comrade starts playing -> keys go to comrade; local plays again -> keys back to local."""
    remote_test_mode()
    cpub(fake(playing=False)); wait_for(lambda: "FloatTest" in remote_session(), 8)
    play_tone(force_stop=False); time.sleep(1)
    ipc("set_property", "pause", True); time.sleep(1)
    cpub(fake(playing=True)); time.sleep(2)
    sent = comrade_gets_key(); local_still_paused = prop("pause") is True
    ipc("set_property", "pause", False); time.sleep(1.5)
    cpub(fake(playing=False)); time.sleep(1)
    sent2 = comrade_gets_key(); local_paused_by_key = prop("pause") is True
    ok = sent.startswith("mpris.") and local_still_paused and sent2 == "" and local_paused_by_key
    # Android routes keys by recent AUDIO; the comrade card plays none (see MediaKeys) -> informational
    result("PASS" if ok else ("FAIL" if not local_paused_by_key else "SKIP"), "keys_takeover",
           f"comrade took keys: sent={sent!r} local stayed paused={local_still_paused}; local back: comrade sent={sent2!r} local paused by key={local_paused_by_key}")
    stop(); cpub({"players": []}); remote_restore()


def case_local_eof():
    """A finished local file (keep-open) is STOPPED in the session, not PLAYING/PAUSED forever."""
    play_tone(); ipc("seek", 88, "absolute"); time.sleep(4)
    b = local_session()
    ok = "state=STOPPED(1)" in b or ("active=false" in b)
    result("PASS" if ok else "FAIL", "local_eof", "session after eof: " + (re.search(r"\{state=(\S+),", b).group(1) if "{state=" in b else "none"))
    stop()


def case_remote_retained():
    """A retained (old) 'playing' status must not create a ghost card on (re)connect."""
    cpub_r = lambda m: sh(f"ssh -o BatchMode=yes {COMRADE} " + __import__("shlex").quote(
        f"mosquitto_pub -h 127.0.0.1 -r -t {TP}/comrade/media/status -m " + __import__("shlex").quote(json.dumps(m, separators=(',', ':')))))
    cpub_r(fake(title="GhostCard"))
    remote_restore(); time.sleep(2)
    remote_test_mode(); time.sleep(3)
    ghost = "GhostCard" in remote_session()
    sh(f"ssh -o BatchMode=yes {COMRADE} mosquitto_pub -h 127.0.0.1 -r -n -t {TP}/comrade/media/status")   # clear retained
    cpub(fake(title="LiveCard")); live = wait_for(lambda: "LiveCard" in remote_session(), 8)
    result("PASS" if not ghost and live else "FAIL", "remote_retained", f"ghost card from retained={ghost}, live status still creates card={bool(live)}")
    cpub({"players": []}); remote_restore()


def case_remote_revive():
    """After a force-stop, opening a file revives the comrade remote."""
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    view("file://" + FIX + "tone.opus", "audio/ogg"); time.sleep(4)
    alive = "RemoteService" in sh("dumpsys activity services " + PKG)
    result("PASS" if alive else "FAIL", "remote_revive", f"RemoteService running after open={alive}")
    stop()


CASES.update({"keys_takeover": case_keys_takeover, "local_eof": case_local_eof, "remote_retained": case_remote_retained,
              "remote_revive": case_remote_revive})


# ---------------- HDR auto-switch (user 2026-11-08: subtitles don't matter) ----------------

def hdr_layer():
    out = sh("dumpsys SurfaceFlinger", root=True, timeout=20)
    return "BT2020" in out and ("PQ" in out or "HLG" in out) and PKG in out


def case_hdr_auto():
    """HDR file -> vo switches to mediacodec_embed (10-bit PQ to the display), still playing; next SDR file -> gpu."""
    if not looping("av1_hdr10_2160p.mkv"): result("FAIL", "hdr_auto", "HDR file not playing"); return   # 10 s clip
    vo1 = wait_for(lambda: prop("current-vo") == "mediacodec_embed" and "mediacodec_embed", 10) or prop("current-vo")
    adv1, a, b = advancing()
    hdr = hdr_layer()
    service("PLAY", uri="file://" + FIX + "h264_1080p.mp4")
    wait_for(lambda: (prop("time-pos") or 0) > 1.5 and "h264" in (prop("path") or ""), 15)
    vo2 = wait_for(lambda: prop("current-vo") == "gpu" and "gpu", 10) or prop("current-vo")
    adv2, c, d = advancing()
    ok = vo1 == "mediacodec_embed" and adv1 and vo2 == "gpu" and adv2
    result("PASS" if ok else "FAIL", "hdr_auto",
           f"HDR: vo={vo1} playing={adv1} ({a:.1f}->{b:.1f}) PQ layer={hdr}; then SDR: vo={vo2} playing={adv2}")
    stop()


CASES.update({"hdr_auto": case_hdr_auto})


# ---------------- browser ----------------
ALBUM = FIX + "album/"


def browse(d=FIX):
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    sh(f"/system/bin/am start -n {PKG}/.player.BrowseActivity --es dir {d.rstrip('/')}")
    ok = wait_for(lambda: len(ui_all("browse_row")) >= 3, 8)
    time.sleep(1.2)                       # taps during the open animation are dropped
    return ok


def fixture_names():
    """What the browser lists in FIX: folders first, then media files, case-insensitive."""
    names = sh(f"ls -1 {FIX}").split()
    dirs = sorted([n for n in names if not "." in n], key=str.lower)
    files = sorted([n for n in names if n.rsplit(".", 1)[-1].lower() in ("mp4", "mkv", "webm", "opus", "mp3", "flac")], key=str.lower)
    return dirs + files


def case_browse_play():
    """Tap a video row -> it plays, the rest of the folder is queued."""
    names = fixture_names()
    if not browse(): result("FAIL", "browse_play", "browser rows not shown"); return
    i = names.index("h264_1080p.mp4")
    rows = ui_all("browse_row")
    sh(f"input tap {rows[i][0] - 200} {rows[i][1]}")
    ok = wait_for(lambda: "h264_1080p" in (prop("path") or ""), 15)
    count = prop("playlist-count")
    want = len(names) - i                 # it + the files after it (folders excluded)
    result("PASS" if ok and count == want else "FAIL", "browse_play", f"plays={bool(ok)} playlist={count} (want {want})")
    stop()


def case_browse_folder():
    """Play-folder button on the album row -> its 2 songs."""
    if not browse(): result("FAIL", "browse_folder", "browser rows not shown"); return
    btn = ui_all("browse_play_folder")
    if not btn: result("FAIL", "browse_folder", "no play-folder button"); return
    sh(f"input tap {btn[0][0]} {btn[0][1]}")
    ok = wait_for(lambda: "album/" in (prop("path") or ""), 15)
    count = prop("playlist-count")
    result("PASS" if ok and count == 2 else "FAIL", "browse_folder", f"plays album={bool(ok)} playlist={count} (want 2)")
    stop()


def case_browse_fav():
    """Star a file -> it is listed on the Favorites tab; star again -> gone."""
    names = fixture_names()
    if not browse(): result("FAIL", "browse_fav", "browser rows not shown"); return
    i = names.index("tone.opus")
    stars = ui_all("browse_star")
    sh(f"input tap {stars[i][0]} {stars[i][1]}"); time.sleep(0.8)
    tab = ui_all("browse_tab_favs"); sh(f"input tap {tab[0][0]} {tab[0][1]}"); time.sleep(1)
    rows = ui_all("browse_row")
    fav_rows = len(rows)
    s2 = ui_all("browse_star")
    if s2: sh(f"input tap {s2[-1][0]} {s2[-1][1]}"); time.sleep(0.8)      # un-star (cleanup)
    after = len(ui_all("browse_row"))
    ok = fav_rows >= 1 and after == fav_rows - 1
    result("PASS" if ok else "FAIL", "browse_fav", f"favorites rows after star={fav_rows}, after un-star={after}")
    sh("input keyevent KEYCODE_BACK")


def case_browse_queue():
    """Long-press a file while something plays -> appended to the playlist."""
    names = fixture_names()
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    view("file://" + FIX + "tone.opus", "audio/ogg"); wait_for(lambda: (prop("time-pos") or 0) > 1, 15)
    sh(f"/system/bin/am start -n {PKG}/.player.BrowseActivity --es dir {FIX.rstrip('/')}")
    wait_for(lambda: len(ui_all("browse_row")) >= 3, 8)
    before = prop("playlist-count") or 0
    i = names.index("vp9_1080p.webm")
    rows = ui_all("browse_row")
    sh(f"input swipe {rows[i][0] - 200} {rows[i][1]} {rows[i][0] - 200} {rows[i][1]} 900"); time.sleep(1.5)
    after = prop("playlist-count") or 0
    still = "tone" in (prop("path") or "")
    result("PASS" if after == before + 1 and still else "FAIL", "browse_queue", f"playlist {before}->{after}, current unchanged={still}")
    sh("input keyevent KEYCODE_BACK"); stop()


CASES.update({"browse_play": case_browse_play, "browse_folder": case_browse_folder, "browse_fav": case_browse_fav,
              "browse_queue": case_browse_queue})


# ---------------- touch gestures (scope 2026-11-08, user design) ----------------

def ui_size(view_id):
    """(w, h) of the first visible view with this id in the top activity."""
    out = sh("dumpsys activity top", timeout=20)
    j = out.rfind("ACTIVITY com.termux.window/")
    for line in (out[j:] if j >= 0 else "").splitlines():
        m = VIEW.match(line)
        if m and m.group(7) == "app:id/" + view_id and m.group(2) != "G":
            return int(m.group(5)) - int(m.group(3)), int(m.group(6)) - int(m.group(4))
    return None


def video_up(fixture="h264_1080p.mp4"):
    sh("/system/bin/am force-stop " + PKG); time.sleep(1)
    view("file://" + FIX + fixture)
    ok = wait_for(lambda: (prop("time-pos") or 0) > 1, 15)
    ipc("set_property", "loop-file", "inf")
    time.sleep(4)                         # menu shown at open auto-hides after 3 s
    return ok


def case_gesture_scrub():
    """Horizontal drag scrubs; a fast drag covers more time than an equally long slow one."""
    video_up("h264_long.mp4"); ipc("set_property", "pause", True); ipc("seek", 5, "absolute"); time.sleep(1)
    a = prop("time-pos") or 0
    sh("input swipe 400 1700 800 1700 1500"); time.sleep(1.5)        # slow, 400 px
    b = prop("time-pos") or 0
    ipc("seek", 5, "absolute"); time.sleep(1)
    sh("input swipe 400 1700 800 1700 120"); time.sleep(1.5)         # fast, same 400 px
    c = prop("time-pos") or 0
    sh("input swipe 800 1700 400 1700 1500"); time.sleep(1.5)        # back = earlier
    d = prop("time-pos") or 0
    ok = b > a + 3 and c - 5 > (b - a) * 1.5 and d < c
    result("PASS" if ok else "FAIL", "gesture_scrub", f"(120 s clip) slow +{b - a:.1f}s, fast +{c - 5:.1f}s, back {c:.1f}->{d:.1f}")
    stop()


def case_gesture_playpause():
    """Invisible tap zone top right (below the status bar) toggles pause; no menu needed."""
    video_up()
    sh("input tap 1180 230"); time.sleep(1); p1 = prop("pause")
    sh("input tap 1180 230"); time.sleep(1); p2 = prop("pause")
    result("PASS" if p1 is True and p2 is False else "FAIL", "gesture_playpause", f"tap1 pause={p1}, tap2 pause={p2}")
    stop()


def case_gesture_menu():
    """Tap in empty space shows the menu (seek bar + browser); no ±10 s buttons any more."""
    video_up()
    hidden = not ui_views().get("ctl_seek")
    sh("input tap 640 1500"); time.sleep(0.8)
    v = ui_views()
    shown = bool(v.get("ctl_seek")) and bool(v.get("ctl_browse"))
    no_jumps = "ctl_back10" not in v and "ctl_fwd10" not in v
    ok = hidden and shown and no_jumps
    result("PASS" if ok else "FAIL", "gesture_menu", f"hidden before={hidden} shown after tap={shown} no ±10 buttons={no_jumps}")
    stop()


def case_gesture_zoom():
    """Vertical drag on the left half zooms the video (bigger than fit); down again shrinks back."""
    video_up()
    w0 = (ui_size("player_surface") or (0, 0))[0]
    sh("input swipe 300 1900 300 1100 600"); time.sleep(1)          # up = zoom in
    w1 = (ui_size("player_surface") or (0, 0))[0]
    sh("input swipe 300 1100 300 2300 600"); time.sleep(1)          # down = back to fit (not below)
    w2 = (ui_size("player_surface") or (0, 0))[0]
    playing = prop("pause") is False
    ok = w0 > 0 and w1 > w0 * 1.3 and abs(w2 - w0) <= 4 and playing
    result("PASS" if ok else "FAIL", "gesture_zoom", f"width fit={w0} zoomed={w1} back={w2} still playing={playing}")
    stop()


CASES.update({"gesture_scrub": case_gesture_scrub, "gesture_playpause": case_gesture_playpause,
              "gesture_menu": case_gesture_menu, "gesture_zoom": case_gesture_zoom})

if __name__ == "__main__":
    if len(sys.argv) < 2 or sys.argv[1] not in CASES:
        print("usage: float-player-test.py <" + "|".join(CASES) + "> [args]"); sys.exit(2)
    CASES[sys.argv[1]](*sys.argv[2:])
    sys.exit(rc)
