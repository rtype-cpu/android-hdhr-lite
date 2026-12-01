"""Control of the Android TV used for testing, over the network debugging link (adb).

    python tools/tv.py state                     is the TV awake, which app is in front
    python tools/tv.py free                      exit 0 if nothing of the owner's is in front (home screen, or one of ours)
    python tools/tv.py start <package>           start an app by its TV launcher entry; prints how long the start took
    python tools/tv.py stop <package>            force-stop an app
    python tools/tv.py home                      go to the home screen
    python tools/tv.py key <KEY> [<KEY> ...]     press remote buttons: UP DOWN LEFT RIGHT OK BACK HOME MENU CH+ CH- 0..9
                                                 or any Android key name (DPAD_CENTER) or number; "wait:0.5" pauses
    python tools/tv.py shot <file.png>           save a screenshot
    python tools/tv.py sh <command ...>          run a shell command on the TV
    python tools/tv.py log <seconds> <file>      collect the TV's log for that long (cleared first)

Where things are is read from the environment, or from tools/local.json (not kept in the repository):
    TV_HOST       the TV's address
    HDHR_HOST     the HDHomeRun's address (measure.py)
    ANDROID_SDK   the Android SDK folder, for its adb
    TV_ADB_KEY    optional: the private key the TV trusts, if it is not adb's usual one
Other tools import this file for adb(), shell() and the rest.
"""
import json
import os
import re
import subprocess
import sys
import time

LOCAL = {}
try:
    with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "local.json"), encoding="utf-8") as f:
        LOCAL = json.load(f)
except OSError:
    pass


def setting(name, needed=True):
    value = os.environ.get(name) or LOCAL.get(name)
    if not value and needed:
        sys.exit("%s is not set: put it in the environment or in tools/local.json" % name)
    return value or ""


HOST = setting("TV_HOST")
SERIAL = HOST if ":" in HOST else HOST + ":5555"
SDK = setting("ANDROID_SDK")
ADB = os.path.join(SDK, "platform-tools", "adb.exe" if os.name == "nt" else "adb")
KEY = setting("TV_ADB_KEY", needed=False)
ENV = dict(os.environ, ADB_VENDOR_KEYS=KEY) if KEY else dict(os.environ)

KEYS = {"UP": 19, "DOWN": 20, "LEFT": 21, "RIGHT": 22, "OK": 23, "BACK": 4, "HOME": 3, "MENU": 82, "CH+": 166, "CH-": 167,
        "PLAY": 126, "PAUSE": 127, "RED": 183, "GREEN": 184, "YELLOW": 185, "BLUE": 186, "INFO": 165, "GUIDE": 172}
OURS = ("au.home.", "com.gathin.tvhome", "com.google.android.tvlauncher", "com.google.android.apps.tv.launcherx")


def adb(*args, timeout=60, binary=False):
    r = subprocess.run([ADB, "-s", SERIAL] + list(args), env=ENV, capture_output=True, timeout=timeout)
    return r.stdout if binary else r.stdout.decode("utf-8", "replace")


def connect():
    """Connects with the trusted key. A server started without that key would make the TV ask its owner to
    approve this PC's stock key, so a server that does not know the key is restarted first."""
    out = subprocess.run([ADB, "devices"], env=ENV, capture_output=True, timeout=30).stdout.decode()
    if re.search(re.escape(SERIAL) + r"\s+device", out):
        return True
    subprocess.run([ADB, "kill-server"], env=ENV, capture_output=True, timeout=30)
    subprocess.run([ADB, "connect", SERIAL], env=ENV, capture_output=True, timeout=30)
    for _ in range(10):
        out = subprocess.run([ADB, "devices"], env=ENV, capture_output=True, timeout=30).stdout.decode()
        if re.search(re.escape(SERIAL) + r"\s+device", out):
            return True
        time.sleep(0.5)
    return False


def shell(command, timeout=60):
    return adb("shell", command, timeout=timeout)


def state():
    awake = "mWakefulness=Awake" in shell("dumpsys power | grep mWakefulness=")
    m = re.search(r"mCurrentFocus=Window\{\S+ \S+ ([^/\s}]+)/?([^\s}]*)\}", shell("dumpsys window | grep mCurrentFocus"))
    return {"awake": awake, "package": m.group(1) if m else "", "activity": m.group(2) if m else ""}


def is_free(ours=()):
    s = state()
    return (not s["awake"]) or any(s["package"].startswith(p) for p in OURS + tuple(ours)), s


def key(*names):
    for n in names:
        if n.lower().startswith("wait:"):
            time.sleep(float(n[5:]))
            continue
        code = KEYS.get(n.upper(), n)
        shell("input keyevent %s" % (code if str(code).isdigit() else ("KEYCODE_" + str(code) if not str(code).startswith("KEYCODE_") else code)))


def launcher_activity(package):
    for cat in ("android.intent.category.LEANBACK_LAUNCHER", "android.intent.category.LAUNCHER"):
        out = shell("cmd package resolve-activity --brief -c %s %s" % (cat, package)).strip().splitlines()
        if out and "/" in out[-1]:
            return out[-1].strip()
    return None


def start(package):
    act = launcher_activity(package)
    if not act:
        return None, "no launcher entry for " + package
    out = shell("am start -W -n %s" % act)
    m = re.search(r"TotalTime: (\d+)", out)
    return (int(m.group(1)) if m else None), out.strip().splitlines()[-1] if out.strip() else ""


def shot(path):
    data = adb("exec-out", "screencap", "-p", binary=True, timeout=60)
    at = data.find(b"\x89PNG")                      # this TV's screencap prints two lines of its own first
    if at < 0:
        return False
    data = data[at:]
    with open(path, "wb") as f:
        f.write(data)
    return True


def main():
    a = sys.argv[1:]
    if not a or a[0] in ("-h", "--help"):
        print(__doc__.strip())
        return 0
    if not connect():
        print("the TV at %s does not answer, or does not trust the key %s" % (SERIAL, KEY))
        return 2
    if a[0] == "state":
        print(state())
    elif a[0] == "free":
        ok, s = is_free()
        print("free" if ok else "in use", s)
        return 0 if ok else 1
    elif a[0] == "start":
        print(start(a[1]))
    elif a[0] == "stop":
        shell("am force-stop " + a[1])
    elif a[0] == "home":
        key("HOME")
    elif a[0] == "key":
        key(*a[1:])
    elif a[0] == "shot":
        print("saved" if shot(a[1]) else "no picture came back")
    elif a[0] == "sh":
        sys.stdout.write(shell(" ".join(a[1:])))
    elif a[0] == "log":
        adb("logcat", "-c")
        try:
            out = adb("logcat", "-v", "threadtime", timeout=float(a[1]))
        except subprocess.TimeoutExpired as e:
            out = (e.stdout or b"").decode("utf-8", "replace")
        open(a[2], "w", encoding="utf-8").write(out)
        print(len(out.splitlines()), "lines")
    else:
        print("unknown command; see --help")
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
