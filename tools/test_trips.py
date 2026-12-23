#!/usr/bin/env python3
"""trips.count on synthetic GPS files (made-up points, temp folder): python3 tools/test_trips.py"""
import os
import sys
import tempfile

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import trips

FAILS = []
T0 = 1767261600_000                                # 01-Jan-2026 10:00 UTC (made up)


def pts(start_ms, n, step_ms=2000):
    return "".join(f"T-{start_ms + k * step_ms}\tLT-N1.000000\tLG-E1.000000\tpDS-{k * 0.01:.2f}\n"
                   for k in range(n)).encode()


def check(name, ok):
    print(("ok   " if ok else "FAIL ") + name)
    if not ok:
        FAILS.append(name)


with tempfile.TemporaryDirectory() as tmp:
    gps = os.path.join(tmp, "DEV", "Recordings", "01-Jan-2026", "GPS")
    os.makedirs(gps)

    def write(name, data):
        p = os.path.join(gps, name)
        with open(p, "wb") as f:
            f.write(data)
        return p

    # two back-to-back files = one drive
    a = write("G_1.gps", pts(T0, 150))
    b = write("G_2.gps", pts(T0 + 300_000, 150))
    check("back-to-back files: 1 trip", trips.count([a, b]) == 1)

    # a later file after a 30-min stop = a second drive
    c = write("G_3.gps", pts(T0 + 40 * 60_000, 50))
    check("file after a 30-min stop: 2 trips", trips.count([a, b, c]) == 2)
    check("only the later file is new: 1 trip", trips.count([c]) == 1)
    os.remove(c)

    # one file kept across a 69-min stop (seen on a real camera): two drives
    before = pts(T0 + 10 * 60_000, 30)
    after = pts(T0 + 10 * 60_000 + 69 * 60_000, 30)
    d = write("G_4.gps", before + after)
    check("gap inside one file: 2 trips", trips.count({d: 0}) == 2)
    check("file grew across the gap: only the new drive counts", trips.count({d: len(before)}) == 1)
    check("file grew within a drive: 1 trip", trips.count({d: len(before) + len(after) // 2}) == 1)

print("all ok" if not FAILS else f"{len(FAILS)} FAILED")
sys.exit(1 if FAILS else 0)
