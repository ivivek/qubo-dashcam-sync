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


def _points(path, new_from):
    """[(time ms, new?)] for each point; points starting at byte `new_from` or later are new."""
    out, pos = [], 0
    with open(path, "rb") as f:
        for line in f:
            start, pos = pos, pos + len(line)
            if not line.startswith(b"T-"):
                continue
            try:
                out.append((int(line[2:].split(b"\t", 1)[0]), start >= new_from))
            except ValueError:
                continue
    return out


def _day_before(name):
    """'01-Jan-2026' -> '31-Dec-2025' (locale-free), or None."""
    try:
        d, mon, y = name.split("-")
        day = datetime.date(int(y), MONTHS.index(mon) + 1, int(d)) - datetime.timedelta(days=1)
    except ValueError:
        return None
    return f"{day.day:02d}-{MONTHS[day.month - 1]}-{day.year}"


def count(changed):
    """Drives with new points. `changed`: {path of .../Recordings/<day>/GPS/G_*.gps: bytes it had
    before} (0 = new file; a plain list of paths = all new). The points of all GPS files of those
    days and the day before (a drive past midnight) are split where they stop for more than 5 min,
    also inside one file (the camera sometimes keeps a file across a stop), and the parts holding
    new points are counted."""
    if not isinstance(changed, dict):
        changed = dict.fromkeys(changed, 0)
    changed = {os.path.realpath(p): old for p, old in changed.items()}
    if not changed:
        return 0
    dirs = {os.path.dirname(p) for p in changed}
    for d in list(dirs):
        day_dir = os.path.dirname(d)
        prev = _day_before(os.path.basename(day_dir))
        if prev:
            dirs.add(os.path.join(os.path.dirname(day_dir), prev, "GPS"))
    points = []
    for d in dirs:
        try:
            names = os.listdir(d)
        except OSError:
            continue
        for n in names:
            if GPS_NAME.fullmatch(n):
                p = os.path.realpath(os.path.join(d, n))
                points += _points(p, changed.get(p, float("inf")))
    points.sort()
    trips, last, counted = 0, None, False
    for t, new in points:
        if last is None or t - last > GAP_MS:
            counted = False                  # a new drive starts here
        if not counted and new:
            trips += 1
            counted = True
        last = t
    return trips


def text(trips, dist):
    """'2 trips, 34.5 km', or '' without trips."""
    return f"{trips} trip{'' if trips == 1 else 's'}, {dist:.1f} km" if trips else ""
