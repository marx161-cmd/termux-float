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
    elif "ServiceRecord" in sh("dumpsys activity services " + PKG) and "PlayerService" in sh("dumpsys activity services " + PKG):
        result("FAIL", "missing_libmpv", "service still running")
    else:
        result("PASS", "missing_libmpv", "error logged, service stopped, no crash")


CASES = {"probe": case_probe, "missing_libmpv": case_missing_libmpv}

if __name__ == "__main__":
    if len(sys.argv) < 2 or sys.argv[1] not in CASES:
        print("usage: float-player-test.py <" + "|".join(CASES) + "> [args]"); sys.exit(2)
    CASES[sys.argv[1]](*sys.argv[2:])
    sys.exit(rc)
