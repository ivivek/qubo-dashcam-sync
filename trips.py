"""Drives and distance in GPS files, for upload and sync summaries (same rules as the app's Trips.kt).

Reads only point times and the camera's per-file distance (pDS), never coordinates.
"""
import datetime
import os
import re

GAP_MS = 5 * 60_000                  # camera: ignition off > 5 min = new trip (DESIGN.md 1.9)
GPS_NAME = re.compile(r"G_\d+\.gps", re.I)
PDS = re.compile(rb"\tpDS-(-?[\d.]+)")
MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"]


def km(data):
    """Distance driven within one file's bytes: pDS (km) restarts at 0 in every file (DESIGN.md 1.7)."""
    vals = []
    for m in PDS.finditer(data):
        try:
            vals.append(float(m.group(1)))
        except ValueError:
            pass
    return max(vals, default=0.0)


def _span(path):
    """(first, last) point time in ms, or None without points."""
    first = last = None
    with open(path, "rb") as f:
        for line in f:
            if not line.startswith(b"T-"):
                continue
            try:
                t = int(line[2:].split(b"\t", 1)[0])
            except ValueError:
                continue
            first = t if first is None else first
            last = t if last is None else max(last, t)
    return None if first is None else (first, last)


def _day_before(name):
    """'01-Jan-2026' -> '31-Dec-2025' (locale-free), or None."""
    try:
        d, mon, y = name.split("-")
        day = datetime.date(int(y), MONTHS.index(mon) + 1, int(d)) - datetime.timedelta(days=1)
    except ValueError:
        return None
    return f"{day.day:02d}-{MONTHS[day.month - 1]}-{day.year}"


def count(changed):
    """Drives with new data in `changed` (paths of .../Recordings/<day>/GPS/G_*.gps): all GPS files
    of those days and the day before (a drive past midnight) are split where points stop for more
    than 5 min, and the parts holding a changed file are counted."""
    changed = {os.path.realpath(p) for p in changed}
    if not changed:
        return 0
    dirs = {os.path.dirname(p) for p in changed}
    for d in list(dirs):
        day_dir = os.path.dirname(d)
        prev = _day_before(os.path.basename(day_dir))
        if prev:
            dirs.add(os.path.join(os.path.dirname(day_dir), prev, "GPS"))
    spans = []
    for d in dirs:
        try:
            names = os.listdir(d)
        except OSError:
            continue
        for n in names:
            if GPS_NAME.fullmatch(n):
                p = os.path.realpath(os.path.join(d, n))
                s = _span(p)
                if s:
                    spans.append((s, p))
    spans.sort()
    trips, last_end, counted = 0, None, False
    for (first, last), p in spans:
        if last_end is None or first - last_end > GAP_MS:
            counted = False                  # a new drive starts here
        if not counted and p in changed:
            trips += 1
            counted = True
        last_end = last if last_end is None else max(last_end, last)
    return trips


def text(trips, dist):
    """'2 trips, 34.5 km', or '' without trips."""
    return f"{trips} trip{'' if trips == 1 else 's'}, {dist:.1f} km" if trips else ""
