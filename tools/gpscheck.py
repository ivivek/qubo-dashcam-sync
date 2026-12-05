#!/usr/bin/env python3
"""Was GPS missing on the camera, or lost in sync / GPX building? Aggregates only.

    python3 tools/gpscheck.py local FOOTAGE_DIR [DAY ...]   # synced copy (phone pull, Pi, laptop)
    python3 tools/gpscheck.py camera [IP] [DAY ...]         # what the camera has (GET only)

DAY like 04-Dec-2026 (default: every day found). Prints file names, sizes, point
counts, durations and clock times - never coordinates or file contents.
"""
import os
import re
import sys
import time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))

GPS_NAME = re.compile(r"G_(\d+)\.gps$", re.I)
EPOCH_NAME = re.compile(r"_(\d{13})\.(mp4|jpe?g)$", re.I)
LOCAL_NAME = re.compile(r"_(\d{14})\.(mp4|jpe?g)$", re.I)          # EVENT_ddmmyyyyHHMMSS.jpeg
FIELD = re.compile(r"^(T|LT|LG|S|DS)-?([NSEW]?)(-?[\d.]+)$")
DAY = re.compile(r"^\d{2}-[A-Za-z]{3}-\d{4}$")


def hm(ms):
    return time.strftime("%H:%M:%S", time.localtime(ms / 1000))


def media_ms(name):
    m = EPOCH_NAME.search(name)
    if m:
        return int(m.group(1))
    m = LOCAL_NAME.search(name)
    if m:
        return int(time.mktime(time.strptime(m.group(1), "%d%m%Y%H%M%S")) * 1000)
    return None


def camera_on(clips):
    """Sorted clip start times -> 'dd-Mon HH:MM-HH:MM, ...' runs (clips are ~1 min; a break > 3 min = off)."""
    runs, start = [], clips[0]
    for a, b in zip(clips, clips[1:]):
        if b - a > 180000:
            runs.append((start, a))
            start = b
    runs.append((start, clips[-1]))
    return ", ".join(f"{time.strftime('%d-%b', time.localtime(a / 1000))} {hm(a)}-{hm(b)}" for a, b in runs)


def gps_stats(path):
    """Point counts and timing of one .gps file; coordinates are checked, never kept."""
    lines = valid = nofix = moving = 0
    ts, ds = [], []
    for line in open(path, errors="replace"):
        if not line.strip():
            continue
        lines += 1
        d = {}
        for fld in line.strip().split("\t"):
            m = FIELD.match(fld.strip())
            if m:
                d[m.group(1)] = float(m.group(3))
        if not {"T", "LT", "LG"} <= d.keys() or (d["LT"] == 0 and d["LG"] == 0):
            nofix += 1
            continue
        valid += 1
        ts.append(d["T"])
        moving += d.get("S", 0) > 0
        if "DS" in d:
            ds.append(d["DS"])
    ts.sort()
    gap = max((b - a for a, b in zip(ts, ts[1:])), default=0) / 1000
    return dict(lines=lines, valid=valid, nofix=nofix, moving=moving,
                first=ts[0] if ts else None, last=ts[-1] if ts else None, maxgap=gap,
                ds0=ds[0] if ds else None, ds1=ds[-1] if ds else None)


def report_local(root, days):
    devs = [d for d in sorted(os.listdir(root)) if os.path.isdir(os.path.join(root, d, "Recordings"))]
    names = {d for dev in devs for d in os.listdir(os.path.join(root, dev, "Recordings"))
             if os.path.isdir(os.path.join(root, dev, "Recordings", d))}
    odd = sorted(n for n in names if not DAY.match(n))
    all_days = sorted(names - set(odd), key=lambda d: time.strptime(d, "%d-%b-%Y"))
    print(f"== Recordings/: {len(names)} folders: {', '.join(all_days + odd)}")
    if odd:
        print(f"  NOT a normal date folder (the app and sync.py skip these): {', '.join(odd)}")
    for day in [d for d in all_days if not days or d in days] + odd:   # odd folders always shown
        print(f"\n== {day}")
        files, media, clips = [], [], []
        for dev in devs:
            g = os.path.join(root, dev, "Recordings", day, "GPS")
            files += [os.path.join(g, f) for f in os.listdir(g) if GPS_NAME.search(f)] if os.path.isdir(g) else []
            for sub in (os.path.join(root, dev, "Recordings", day),
                        os.path.join(root, dev, "Images", day), os.path.join(root, dev, "Timelapse", day)):
                for _, _, fs in os.walk(sub):                  # Timelapse/<day>/DRIVE_MODE/1/
                    media += [ms for f in fs if (ms := media_ms(f))]
            rec = os.path.join(root, dev, "Recordings", day)
            clips += [ms for f in os.listdir(rec) if f.lower().endswith(".mp4") and (ms := media_ms(f))]
        if clips:
            print(f"  {len(clips)} video clips; camera on (from clip times): {camera_on(sorted(clips))}")
        files.sort(key=lambda p: int(GPS_NAME.search(p).group(1)))
        total_valid, prev_last = 0, None
        for p in files:
            s = gps_stats(p)
            total_valid += s["valid"]
            start = int(GPS_NAME.search(p).group(1))
            between = f"  (+{(start - prev_last) / 60000:.1f} min after previous file)" if prev_last else ""
            span = f"{hm(s['first'])}-{hm(s['last'])} ({(s['last'] - s['first']) / 60000:.1f} min)" if s["first"] else "no valid points"
            trip = (f" trip-km {s['ds0']:.1f}->{s['ds1']:.1f}" if s["ds0"] is not None else "")
            print(f"  {os.path.basename(p)} starts {hm(start)} {os.path.getsize(p)} B: lines={s['lines']} "
                  f"valid={s['valid']} nofix={s['nofix']} moving={s['moving']} span {span} "
                  f"max-gap {s['maxgap']:.0f}s{trip}{between}")
            prev_last = s["last"] or start
        if not files:
            print("  no GPS files")
        if media:
            print(f"  photos/videos synced for this day: {len(media)}, {hm(min(media))}-{hm(max(media))}")
        gpx = os.path.join(root, "gpx", f"{day}.gpx")
        if os.path.exists(gpx):
            n = sum(line.count("<trkpt") for line in open(gpx, errors="replace"))
            ok = "OK" if n == total_valid else "MISMATCH"
            print(f"  gpx: {n} points, GPS files: {total_valid} valid points -> {ok}")
        else:
            print(f"  gpx: missing (GPS files: {total_valid} valid points)")


def report_camera(ip, days):
    sys.argv = ["sync.py", ip]
    import sync                                    # GET-only listing helpers, prints 'listing ...'
    for dev in [e for e in sync.list_dir(sync.ROOT) or [] if e.endswith("/")]:
        day_dirs = [e for e in sync.list_dir(dev + "Recordings/") or [] if e.endswith("/")]
        names = [d.rstrip("/").rsplit("/", 1)[-1] for d in day_dirs]
        odd = [n for n in names if not DAY.match(n)]
        print(f"\n== camera Recordings/: {len(names)} folders: {', '.join(names)}")
        if odd:
            print(f"  NOT a normal date folder (the app and sync.py skip these): {', '.join(odd)}")
        for d, day in zip(day_dirs, names):
            if days and day not in days and day not in odd:    # odd folders are always shown
                continue
            entries = sync.list_dir(d) or []
            clips = sorted(ms for e in entries if (ms := media_ms(e)))
            gps = sorted((e for e in sync.list_dir(d + "GPS/") or [] if GPS_NAME.search(e)),
                         key=lambda e: int(GPS_NAME.search(e).group(1)))
            # clip names carry the camera clock: a reset clock shows up as odd dates/times here
            print(f"\n== camera {day}: {len(clips)} video clips"
                  + (f", {time.strftime('%d-%b %H:%M:%S', time.localtime(clips[0] / 1000))}"
                     f" - {time.strftime('%d-%b %H:%M:%S', time.localtime(clips[-1] / 1000))}" if clips else ""))
            if clips:
                print(f"  camera on (from clip times): {camera_on(clips)}")
            for e in gps:
                print(f"  {e.rsplit('/', 1)[-1]} starts {hm(int(GPS_NAME.search(e).group(1)))} "
                      f"~{sync.SIZES.get(e, 0)} B (~{sync.SIZES.get(e, 0) // 100} points)")
            if not gps:
                print("  no GPS files")


if __name__ == "__main__":
    if len(sys.argv) < 2 or sys.argv[1] not in ("local", "camera"):
        sys.exit(__doc__)
    rest = sys.argv[2:]
    if sys.argv[1] == "local":
        if not rest:
            sys.exit(__doc__)
        report_local(rest[0], [d for d in rest[1:] if DAY.match(d)])
    else:
        ip = rest[0] if rest and not DAY.match(rest[0]) else "192.168.1.1"
        report_camera(ip, [d for d in rest if DAY.match(d)])
