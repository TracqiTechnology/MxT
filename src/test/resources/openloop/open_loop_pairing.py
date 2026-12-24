"""Which wideband AFR belongs to which ME7 sample, for the derivations of the Open Loop expected values.

No MxT code is executed. The rule, from the logs themselves:

  offset   Both logs are recorded on one computer. ME7Logger states when it started ("Log started at:") and counts
           its TimeStamp from there; a Zeitronix export carries the time of day. The export can be whole time zones
           off, so the clocks agree modulo a quarter of an hour. Within 5 s of that, the offset (wideband time = ME7
           time + offset) is the one with the smallest RMS difference between the two engine speeds, on a 0.02 s grid
           that starts where both logs start together.
  pulls    ME7: throttle >= 80, B_lr = 0 and rpm >= 2000 at the first sample, throttle > 80 for the minimum number of
           samples, until the throttle falls below 80. Zeitronix: the same with AFR < 16. An ME7 pull counts when
           Zeitronix pulls cover at least half of it.
  AFR      The Zeitronix sample nearest in time (the earlier of two equally near), no further than 0.25 s away. It has to
           belong to a Zeitronix pull: as the throttle opens, the sensor still reads the lean gas from before.
"""
import bisect
import csv
import math
import re

TIME_ZONE_STEP, CLOCK_TOLERANCE, GRID = 900.0, 5.0, 0.02


def read_me7_start(path):
    with open(path, encoding="latin-1") as f:
        for line in f:
            m = re.search(r"Log started at:\s*\S+\s+\d+:(\d+):([\d.]+)", line)
            if m:
                return int(m.group(1)) * 60 + float(m.group(2))
    raise AssertionError(f"{path} states no start time")


def read_zeitronix(path):
    out = {"T": [], "RPM": [], "TPS": [], "AFR": []}
    with open(path, newline="", encoding="latin-1") as f:
        col = None
        for rec in csv.reader(f):
            cells = [c.strip() for c in rec]
            if col is None:
                if "Zt-2 AFR" in cells:
                    col = {"T": cells.index("Time"), "RPM": cells.index("Zt-2 RPM"),
                           "TPS": cells.index("Zt-2 TPS"), "AFR": cells.index("Zt-2 AFR")}
                continue
            h, m, s = cells[col["T"]].split(":")
            out["T"].append(int(h) * 3600.0 + int(m) * 60.0 + float(s))
            for name in ("RPM", "TPS", "AFR"):
                out[name].append(float(cells[col[name]]))
    return out


def rms_rpm(t, rpm, zt, zrpm, offset):
    total = n = 0
    k = 0
    for ti, ri in zip(t, rpm):
        x = ti + offset
        while k < len(zt) and zt[k] < x:
            k += 1
        if k == 0 or k == len(zt):
            continue
        a = (x - zt[k - 1]) / (zt[k] - zt[k - 1])
        total += (zrpm[k - 1] + a * (zrpm[k] - zrpm[k - 1]) - ri) ** 2
        n += 1
    return math.sqrt(total / n)


def find_offset(t, rpm, start_clock, z):
    """(offset, RMS rpm difference). First 0.1 s apart over the clock tolerance, then every grid point near the best."""
    together = z["T"][0] - t[0]
    error = (together - start_clock + TIME_ZONE_STEP / 2) % TIME_ZONE_STEP - TIME_ZONE_STEP / 2
    first = math.ceil((-error - CLOCK_TOLERANCE) / GRID)
    last = math.floor((-error + CLOCK_TOLERANCE) / GRID)
    def fit(k):
        return rms_rpm(t, rpm, z["T"], z["RPM"], together + k * GRID)
    near = min(range(first, last + 1, 5), key=fit)
    best = min(range(near - 5, near + 6), key=fit)
    return together + best * GRID, fit(best)


def find_pulls(tps, min_points, start_ok):
    pulls, i, n = [], 0, len(tps)
    while i < n:
        if start_ok(i) and i + min_points < n and all(x > 80.0 for x in tps[i:i + min_points]):
            end = next((j for j in range(i, n) if tps[j] < 80.0), n - 1)
            pulls.append((i, end))
            i = end + 1
        else:
            i += 1
    return pulls


def nearest_afr(z, wide, t):
    k = bisect.bisect_left(z["T"], t)
    candidates = [i for i in (k - 1, k) if 0 <= i < len(z["T"])]
    i = min(candidates, key=lambda i: abs(z["T"][i] - t))
    in_pull = any(c <= i < d for c, d in wide)
    return z["AFR"][i] if in_pull and abs(z["T"][i] - t) <= 0.25 and z["AFR"][i] > 0 else None


def measured_pulls(me7_path, zeitronix_path, t, rpm, tps, b_lr, min_me7=75, min_afr=150):
    """[(first, end, [AFR per sample])] of the ME7 rows given, and what the pairing found."""
    z = read_zeitronix(zeitronix_path)
    offset, rms = find_offset(t, rpm, read_me7_start(me7_path), z)
    me7 = find_pulls(tps, min_me7, lambda i: tps[i] >= 80.0 and b_lr[i] == 0.0 and rpm[i] >= 2000.0)
    wide = find_pulls(z["TPS"], min_afr, lambda i: z["TPS"][i] >= 80.0 and z["RPM"][i] >= 2000.0 and z["AFR"][i] < 16.0)
    out = []
    for a, b in me7:
        covered = sum(max(0.0, min(z["T"][d - 1], t[b - 1] + offset) - max(z["T"][c], t[a] + offset)) for c, d in wide)
        if covered >= 0.5 * (t[b - 1] - t[a]):
            out.append((a, b, [nearest_afr(z, wide, t[i] + offset) for i in range(a, b)]))
    return out, {"offset": offset, "rms": rms, "me7": len(me7), "wideband": len(wide), "measured": len(out)}
