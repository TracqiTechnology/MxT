#!/usr/bin/env python3
"""Hand oracle of the sample counts the Fuel trim inspector names ("Corrected from N samples averaging x % trim.").

Reads only the raw DS1 CSV rows and the 404E rk_w axes (the XDF text and the BIN bytes); it neither imports nor
ports MxT code. The filter set is the Funktionsrahmen's learning conditions documented in
src/test/kotlin/replay/FuelTrimW3Interactions.kt (object FuelTrimW3), applied to the channels these logs carry:

  * warm engine: tmot > 65 C (TMRAA start value, l.1123927, l.1124575-1124579); a row before the log's first tmot
    sample is not known warm;
  * lambda setpoint in range: 0.98 < lamsbg_w < 1.02 (LAMGAMN / LAMGAMX, l.1124045), and for KLTONLRALAF seconds
    after it returns to the range the row is left out: 1, 3, 5 s after 1, 5, 15 s outside (tables 5415/5416,
    l.1125045-1125095), linear between, flat beyond;
  * no RPM transient above 1000 rpm/s between a row and the one before it;
  * tmot, lamsbg_w, fra_w are slow channels, held until their next sample;
  * row trim = (frm_w * fra_w - 1) * 100 % (rka_w is 0 in every row).

A row gives a cell weight where its rpm lies between the cell's neighbouring breakpoints and its load lies
between the cell's neighbouring load breakpoints, both ends excluded (a row on a breakpoint belongs to that
breakpoint alone; below the first / above the last breakpoint it belongs to the end one). That is the bilinear
support the inspector counts. The nearest cell's rows are printed as well, to compare with FuelTrimW3's
REGRESSION_CELLS (n=11, mean -15.54 at (5,5)).

    python3 src/test/resources/fueltrim/derive_fuel_trim_counts.py [--kotlin]
"""
import csv
import statistics
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
BIN = ROOT / "example/med17/404E/MED17_1_62_STOCK.bin"
RPM_AT, LOAD_AT = 0x47406, 0x47426          # y and x axis of "Rel fuel mass fac inj type corr HO1 Gasoline 0"
LOGS = {
    "regression": "example/med17/logs/2024-10-25_17.50.39_log.csv",
    "warm": "example/med17/logs/2024-05-19_00.38.06_log.csv",
    "cold": "example/med17/logs/2023-05-19_21.08.33_log.csv",
}
CHANNELS = {"nmot": "nmot_w", "load": "rl_w", "tmot": "tmot", "lam": "lamsbg_w", "fra": "fra_w", "frm": "frm_w"}


def axes():
    image = BIN.read_bytes()
    word = lambda at, i: image[at + 2 * i] | (image[at + 2 * i + 1] << 8)
    return [word(RPM_AT, i) * 0.25 for i in range(16)], [word(LOAD_AT, i) * 0.0234375 for i in range(16)]


def number(text):
    try:
        return float(text)
    except ValueError:
        return None


def delay(outside):
    curve = [(1.0, 1.0), (5.0, 3.0), (15.0, 5.0)]
    if outside <= curve[0][0]:
        return curve[0][1]
    for (x0, y0), (x1, y1) in zip(curve, curve[1:]):
        if outside <= x1:
            return y0 + (outside - x0) / (x1 - x0) * (y1 - y0)
    return curve[-1][1]


def rows(path):
    """(time, rpm, load, trim %) of every row that counts."""
    with (ROOT / path).open(encoding="latin-1", newline="") as handle:
        records = list(csv.reader(handle))
    header = records[1]
    col = {k: next(i for i, h in enumerate(header) if "(%s)" % v in h) for k, v in CHANNELS.items()}
    held = {"tmot": None, "lam": None, "fra": None}
    left_at, enabled_at = None, float("-inf")
    previous = None
    out = []
    for record in records[2:]:
        t = number(record[0])
        if t is None:
            continue
        for k in held:
            v = number(record[col[k]]) if col[k] < len(record) else None
            if v is not None:
                held[k] = v
        # lambda window: leaving it starts the clock, returning to it sets the re-enable time
        lam = held["lam"]
        lam_out = lam is not None and abs(lam - 1.0) >= 0.02
        delayed = False
        if lam is not None:
            if lam_out:
                left_at = t if left_at is None else left_at
            else:
                if left_at is not None:
                    enabled_at = t + delay(t - left_at)
                left_at = None
                delayed = t < enabled_at
        rpm = number(record[col["nmot"]]) if col["nmot"] < len(record) else None
        load = number(record[col["load"]]) if col["load"] < len(record) else None
        frm = number(record[col["frm"]]) if col["frm"] < len(record) else None
        transient = False
        if previous is not None and rpm is not None and previous[1] is not None and t > previous[0]:
            transient = abs(rpm - previous[1]) / (t - previous[0]) > 1000.0
        if rpm is not None:
            previous = (t, rpm)
        if held["tmot"] is None or held["tmot"] <= 65.0 or lam is None or lam_out or delayed or transient:
            continue
        if rpm is None or load is None or frm is None or held["fra"] is None:
            continue
        out.append((t, rpm, load, (frm * held["fra"] - 1.0) * 100.0))
    return out


def support(value, axis):
    """Breakpoints a value gives weight to."""
    if value <= axis[0]:
        return {0}
    if value >= axis[-1]:
        return {len(axis) - 1}
    for i in range(1, len(axis)):
        if axis[i] >= value:
            lo = i - 1
            break
    t = (value - axis[lo]) / (axis[lo + 1] - axis[lo])
    return {lo} if t < 1e-9 else {lo + 1} if t > 1 - 1e-9 else {lo, lo + 1}


def nearest(value, axis):
    return min(range(len(axis)), key=lambda i: (abs(axis[i] - value), i))


def count(name, cell):
    rpm_axis, load_axis = axes()
    r, c = cell
    data = rows(LOGS[name])
    near = [row for row in data if nearest(row[1], rpm_axis) == r and nearest(row[2], load_axis) == c]
    bilinear = [row for row in data if r in support(row[1], rpm_axis) and c in support(row[2], load_axis)]
    return near, bilinear


def main():
    for name, cell in (("regression", (5, 5)), ("regression", (6, 3)), ("regression", (9, 7)), ("warm", (8, 12)), ("cold", (0, 3))):
        near, bilinear = count(name, cell)
        trims = [row[3] for row in near]
        print("%s %s: nearest-cell rows %d%s; rows with weight on the cell %d" % (
            name, cell, len(near),
            " (mean %.2f, median %.2f)" % (statistics.mean(trims), statistics.median(trims)) if trims else "",
            len(bilinear)))


if __name__ == "__main__":
    main()
