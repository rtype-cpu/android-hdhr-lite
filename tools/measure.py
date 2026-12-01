"""Measurements of a TV app from the outside, the same for any app (Silicondust's or ours).

    python tools/measure.py video <package> [seconds]     how steadily pictures reach the screen
    python tools/measure.py comb <package> [shots]        do screenshots of the playing picture show interlace combing
    python tools/measure.py load <package> [seconds]      processor and memory use
    python tools/measure.py change <package> <KEY> [n]    channel-change time for a button (CH+ ...), n times
    python tools/measure.py ui <package> <KEY> [n]        how long the interface takes to answer a button

"video" reads the display system's own record of the app's video layer (the last 127 pictures: when each
was wanted and when it was shown), several times over the given seconds. It reports the screen's refresh,
the picture rate, how even the gaps between pictures are, and how many gaps were a refresh or more longer
than the usual one (a picture held too long: seen as a hitch in movement).

"comb" takes screenshots (they include the video on this TV) and measures, in each, how much rougher the
picture is from one line to the next than from one line to the next but one. Interlaced video shown
without deinterlacing has teeth on moving edges, which makes neighbouring lines differ far more.

"change" presses the button and times, from the press: the HDHomeRun reporting the new channel streaming
(asked ten times a second), and the first new picture reaching the screen (from the video layer's record).

"ui" presses a button and times how long until the app's own layer shows a new frame.
"""
import json
import os
import re
import sys
import time
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import tv

BOX = tv.setting("HDHR_HOST")
NEVER = 9223372036854775807


def layers(package):
    out = tv.shell("dumpsys SurfaceFlinger --list")
    video = [l.strip() for l in out.splitlines() if l.startswith("SurfaceView - " + package)]
    main = [l.strip() for l in out.splitlines() if l.startswith(package + "/")]
    return (video[0] if video else None), (main[0] if main else None)


def latency(layer):
    """(refresh period ms, [(wanted, shown, ready) in ms]) for the layer's last pictures"""
    out = tv.shell("dumpsys SurfaceFlinger --latency '%s'" % layer).split()
    if not out:
        return 0.0, []
    period = int(out[0]) / 1e6
    v = [int(x) for x in out[1:]]
    rows = [(v[i] / 1e6, v[i + 1] / 1e6, v[i + 2] / 1e6) for i in range(0, len(v) - 2, 3) if v[i + 1] and v[i + 1] != NEVER]
    return period, rows


def cmd_video(package, seconds=20):
    video, _ = layers(package)
    if not video:
        print("no video layer for", package)
        return
    shown = {}
    period = 0
    end = time.time() + seconds
    while time.time() < end:
        period, rows = latency(video)
        for w, s, r in rows:
            shown[round(s, 3)] = w
        time.sleep(1.0)
    t = sorted(shown)
    gaps = [b - a for a, b in zip(t, t[1:]) if b - a < 1000]
    if len(gaps) < 10:
        print("too few pictures recorded:", len(t))
        return
    gs = sorted(gaps)
    usual = gs[len(gs) // 2]
    long_ = [g for g in gaps if g > usual + period * 0.75]
    short = [g for g in gaps if g < usual - period * 0.75]
    print("screen refresh %.2f ms (%.2f a second)" % (period, 1000 / period if period else 0))
    print("pictures recorded %d over %.1f s: %.2f a second" % (len(t), (t[-1] - t[0]) / 1000, (len(t) - 1) / ((t[-1] - t[0]) / 1000)))
    print("gap between pictures: usual %.2f ms, shortest %.2f, longest %.2f" % (usual, gs[0], gs[-1]))
    print("gaps a refresh or more longer than usual: %d (%.1f a minute); shorter: %d" % (len(long_), len(long_) / ((t[-1] - t[0]) / 60000), len(short)))
    kinds = {}
    for g in gaps:
        k = round(g / period) if period else 0
        kinds[k] = kinds.get(k, 0) + 1
    print("how many refreshes each picture stayed: " + ", ".join("%d refreshes x %d" % (k, n) for k, n in sorted(kinds.items())))


def cmd_comb(package, shots=6):
    import numpy as np
    from PIL import Image
    os.makedirs("work", exist_ok=True)
    for i in range(shots):
        path = os.path.join("work", "comb-%s-%d.png" % (package.split(".")[-1], i))
        if not tv.shot(path):
            print("no screenshot")
            return
        y = np.asarray(Image.open(path).convert("L"), dtype=np.float32)
        y = y[60:-60, 60:-60]
        one = np.abs(y[1:-1] - y[:-2]).mean()               # a line against its neighbour
        two = np.abs(y[2:] - y[:-2]).mean()                 # a line against the next but one
        # where the picture is combed, a line differs more from its neighbours than they do from each other
        teeth = (np.abs(y[1:-1] - (y[:-2] + y[2:]) / 2) - np.abs(y[2:] - y[:-2]) / 2).clip(0).mean()
        print("%s  %dx%d  line to line %.2f, line to next-but-one %.2f, ratio %.2f, teeth %.2f" % (path, y.shape[1] + 120, y.shape[0] + 120, one, two, one / two if two else 0, teeth))
        time.sleep(1.2)


def cmd_load(package, seconds=20):
    use = []
    end = time.time() + seconds
    while time.time() < end:
        out = tv.shell("top -b -n 1 -m 30")
        for line in out.splitlines():
            if line.rstrip().endswith(package):
                f = line.split()
                use.append(float(f[8]))
        time.sleep(2)
    mem = re.search(r"TOTAL PSS:\s+(\d+)|TOTAL:\s+(\d+)", tv.shell("dumpsys meminfo " + package))
    kb = int(next(g for g in mem.groups() if g)) if mem else 0
    if use:
        print("processor: average %.0f%% of one core, highest %.0f%% (%d readings)" % (sum(use) / len(use), max(use), len(use)))
    print("memory: %.0f MB" % (kb / 1024))


def tuner_now():
    try:
        st = json.load(urllib.request.urlopen("http://%s/status.json" % BOX, timeout=2))
    except Exception:
        return []
    return [(t.get("VctNumber"), t.get("NetworkRate", 0)) for t in st if t.get("TargetIP") == tv.HOST.split(":")[0]]


def cmd_change(package, button, n=5):
    """The change is timed by the screen alone: the pause in the video layer's record between the last
    picture of the old channel and the first of the new. How long the button press took to reach the TV
    (a second or two over the debugging link) is not part of it."""
    video, _ = layers(package)
    pauses = []
    for i in range(n):
        before = tuner_now()
        shown = set()
        _, rows = latency(video)
        shown.update(round(s, 3) for w, s, r in rows)
        base = max(shown) if shown else 0            # pauses that ended before the press are earlier changes' own
        t0 = time.time()
        tv.key(button)
        t_tuner = None
        now = before
        while time.time() - t0 < 14:
            _, rows = latency(video)
            shown.update(round(s, 3) for w, s, r in rows)
            if t_tuner is None:
                now = tuner_now()
                if now and before and now[0][0] != before[0][0] and now[0][1] > 0:
                    t_tuner = time.time()
            t = sorted(shown)
            gaps = [(y - x, y) for x, y in zip(t, t[1:]) if y > base]
            # done once pictures have been flowing again for a second and a half after a pause
            if gaps and max(gaps)[0] > 300 and t[-1] - max(gaps)[1] > 1500:
                break
            time.sleep(0.3)
        t = sorted(shown)
        gaps = [y - x for x, y in zip(t, t[1:]) if y > base]
        pause = max(gaps) if gaps and max(gaps) > 300 else None
        pauses.append(pause)
        print("change %d to %s: screen without a new picture for %s" % (i + 1, now[0][0] if now else "?", "%.0f ms" % pause if pause else "? (no new picture seen in 14 s)"))
        time.sleep(2.0)
    ok = [p for p in pauses if p]
    if ok:
        print("pause: average %.0f ms, best %.0f, worst %.0f (%d of %d changes)" % (sum(ok) / len(ok), min(ok), max(ok), len(ok), n))


def cmd_ui(package, button, n=8):
    _, main = layers(package)
    if not main:
        print("no layer for", package)
        return
    times = []
    for i in range(n):
        _, rows = latency(main)
        last = rows[-1][1] if rows else 0
        t0 = time.time()
        tv.key(button)
        spent = (time.time() - t0) * 1000
        time.sleep(0.8)
        _, rows = latency(main)
        new = [s for w, s, r in rows if s > last]
        times.append((len(new), spent))
    print("frames the app drew after each press (within 0.8 s):", [t[0] for t in times])


if __name__ == "__main__":
    a = sys.argv[1:]
    if len(a) < 2 or a[0] in ("-h", "--help"):
        print(__doc__.strip())
        sys.exit(0)
    if not tv.connect():
        sys.exit("the TV does not answer")
    if a[0] == "video":
        cmd_video(a[1], float(a[2]) if len(a) > 2 else 20)
    elif a[0] == "comb":
        cmd_comb(a[1], int(a[2]) if len(a) > 2 else 6)
    elif a[0] == "load":
        cmd_load(a[1], float(a[2]) if len(a) > 2 else 20)
    elif a[0] == "change":
        cmd_change(a[1], a[2], int(a[3]) if len(a) > 3 else 5)
    elif a[0] == "ui":
        cmd_ui(a[1], a[2], int(a[3]) if len(a) > 3 else 8)
