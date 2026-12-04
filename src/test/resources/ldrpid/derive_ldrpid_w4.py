#!/usr/bin/env python3
"""Hand oracle of the LDRPID real-app workflow (W4).

Reads only the raw CSV rows, the XDF text and the BIN bytes, and prints the Kotlin literals of
src/test/kotlin/replay/LdrpidW4.kt. It neither imports nor ports MxT code.

    python3 src/test/resources/ldrpid/derive_ldrpid_w4.py [--full] [--private <repo with 404E files>]

Rules, from the Funktionsrahmen (LDRPID, APP 1. and APP 5.; MED17.1.62 EA855 EVO and ME7):
  * KFLDRL is calibrated from pvd = f(ldtvm): pvd the pressure before the throttle (ME7 pvdks_w,
    MED17 pvdg1_w), relative to ambient (pus_w, pu_w); ldtvm the controller duty (ME7 ldtvm,
    MED17 ldtvm_w). A WOT sample is wdkba >= 80 % with positive relative boost. Each sample goes to
    the nearest rpm row and the nearest duty column of KFLDRL's own axes (a tie goes up). The Boost
    Tables show a cell's mean in psi (1 hPa = 0.0145038 psi), at most two decimals.
  * A row can be linearized only where boost rises with duty: two or more measured duty cells, each
    mean above the one before. Every other row keeps the BIN's.
  * KFLDIMX's load axis spans the linearized boost of the computed rows, rounded out to 100 hPa and
    kept inside the BIN's own axis, in equal steps; a stored word drops the fraction the scale cannot
    hold. A kept row is the BIN's row read at the new breakpoints the way the ECU looks it up
    (linear between breakpoints, held at the ends).
  * A computed KFLDIMX cell at x within the row's line is TV_last * (x - L0) / (L_last - L0).
"""
import argparse
import csv
import html
import math
import re
import struct
from fractions import Fraction
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
PSI = 0.0145038

ME7_XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
ME7_LOGS = [
    "example/me7/logs/me7/log_typical_20180722_131032.csv",
    "example/me7/logs/me7/log_typical_20200922_105012.csv",
]
MED17_XDF = "example/med17/404E/404E_normal.xdf"
MED17_LOGS = [
    "example/med17/logs/2023-05-19_21.31.12_log.csv",
    "example/med17/logs/2024-10-25_17.50.39_log.csv",
]


class Axis:
    def __init__(self, block, base):
        self.at = int(re.search(r'mmedaddress="(0x[0-9A-Fa-f]+)"', block).group(1), 16) - base
        flags = int(re.search(r'mmedtypeflags="(0x[0-9A-Fa-f]+)"', block).group(1), 16)
        assert flags & 0x02, "LSB first expected"
        self.signed = bool(flags & 0x01)
        assert re.search(r'mmedelementsizebits="16"', block)
        equation = html.unescape(re.search(r'equation="(.*?)"', block).group(1))
        self.factor = float(re.fullmatch(r"\s*(?:X\s*\*\s*([0-9.]+)(?:-0\.0)?|([0-9.]+)\s*\*\s*X)\s*", equation)
                            .group(1) or re.search(r"([0-9.]+)\s*\*\s*X", equation).group(1))

    def words(self, image, count):
        return list(struct.unpack_from("<%d%s" % (count, "h" if self.signed else "H"), image, self.at))


def xdf_table(path, title):
    """z, x and y of the table called [title], following the XDF's axis links."""
    text = path.read_text(encoding="utf-8", errors="replace")
    offset = re.search(r'<BASEOFFSET offset="(\d+)" subtract="(\d)"', text)
    base = int(offset.group(1)) if offset else 0
    tables = re.findall(r"<XDFTABLE .*?</XDFTABLE>", text, re.S)

    def axis_blocks(table):
        return {m.group(1): m.group(0) for m in re.finditer(r'<XDFAXIS id="(\w)".*?</XDFAXIS>', table, re.S)}

    wanted = [t for t in tables if html.unescape(re.search(r"<title>(.*?)</title>", t, re.S).group(1)) == title]
    assert len(wanted) == 1, (title, len(wanted))
    blocks = axis_blocks(wanted[0])
    result = {"z": Axis(blocks["z"], base)}
    for axis in "xy":
        link = re.search(r'linkobjid="(0x[0-9A-Fa-f]+)"', blocks[axis])
        if link:
            target = [t for t in tables if 'uniqueid="%s"' % link.group(1) in t]
            assert len(target) == 1
            result[axis] = Axis(axis_blocks(target[0])["z"], base)
        else:
            result[axis] = Axis(blocks[axis], base)
        result[axis + "n"] = None
    return result


def me7_samples(path):
    lines = path.read_text(encoding="latin-1").split("\n")
    start = next(i for i, line in enumerate(lines) if line.lstrip().startswith("TimeStamp"))
    header = [h.strip() for h in lines[start].split(",")]
    columns = [header.index(n) for n in ("wdkba", "nmot", "pvdks_w", "pus_w", "ldtvm")]
    for number, line in enumerate(lines[start + 1:], start + 2):
        fields = line.split(",")
        try:
            yield (number,) + tuple(float(fields[c]) for c in columns)
        except (ValueError, IndexError):
            continue


def med17_samples(path):
    with path.open(encoding="latin-1", newline="") as handle:
        records = list(csv.reader(handle))
    header = records[1]
    columns = [next(i for i, h in enumerate(header) if "(%s)" % n in h)
               for n in ("wdkba", "nmot_w", "pvdg1_w", "pu_w", "ldtvm_w")]
    for number, record in enumerate(records[2:], 3):
        try:
            yield (number,) + tuple(float(record[c]) for c in columns)
        except (ValueError, IndexError):
            continue


def nearest(axis, value):
    """Index of the breakpoint nearest to [value]; a tie goes to the upper one."""
    return min(range(len(axis)), key=lambda i: (abs(axis[i] - value), -i))


def shown(value):
    text = "%.2f" % value
    return text.rstrip("0").rstrip(".") if "." in text else text


def word_of(value_in_words):
    """The stored word of an exact value counted in words: the fraction is dropped."""
    nearest_word = round(value_in_words)
    if abs(value_in_words - nearest_word) < Fraction(1, 10 ** 6):
        return int(nearest_word)
    return math.floor(value_in_words)


def lookup(xs, row, x):
    """The ECU's linear lookup of one row, held at the ends."""
    if x <= xs[0]:
        return Fraction(row[0])
    if x >= xs[-1]:
        return Fraction(row[-1])
    upper = next(i for i, b in enumerate(xs) if b > x)
    lower = upper - 1
    return row[lower] + (x - xs[lower]) / (xs[upper] - xs[lower]) * (row[upper] - row[lower])


def derive(pair, files):
    label, platform, xdf_name, bin_name, edits = pair
    image = files(bin_name).read_bytes()
    xdf = files(xdf_name)
    if platform == "ME7":
        drl, imx = xdf_table(xdf, "KFLDRL"), xdf_table(xdf, "KFLDIMX")
        logs, reader = ME7_LOGS, me7_samples
    else:
        drl = xdf_table(xdf, "KF to linearize boost pressure = fTV")
        imx = xdf_table(xdf, "LDR I controller limitation map")
        logs, reader = MED17_LOGS, med17_samples

    rpm = [w * drl["y"].factor for w in drl["y"].words(image, 16)]
    tv_words = drl["x"].words(image, 10)
    tv = [w * drl["x"].factor for w in tv_words]
    drl_words = [drl["z"].words(image[:], 160)[r * 10:(r + 1) * 10] for r in range(16)]
    imx_words = [imx["z"].words(image, 128)[r * 8:(r + 1) * 8] for r in range(16)]
    imx_x_words = imx["x"].words(image, 8)

    cells = {}
    wot = 0
    for name in logs:
        for number, wdkba, nmot, pressure, ambient, duty in reader(files(name)):
            if wdkba < 80.0:
                continue
            wot += 1
            if pressure - ambient > 0:
                key = (nearest(rpm, nmot), nearest(tv, duty))
                cells.setdefault(key, []).append((pressure - ambient, "%s:%d" % (Path(name).name[:19], number)))
    mean = {key: sum(v for v, _ in values) / len(values) for key, values in cells.items()}

    def rising(row, values):
        columns = sorted(c for r, c in values if r == row)
        return len(columns) >= 2 and all(values[row, b] > values[row, a] for a, b in zip(columns, columns[1:]))

    data_rows = sorted({r for r, _ in mean})
    computed = [r for r in data_rows if rising(r, mean)]
    between = [r for r in range(16) if r not in data_rows
               and any(d < r for d in data_rows) and any(d > r for d in data_rows)
               and max(d for d in data_rows if d < r) in computed
               and min(d for d in data_rows if d > r) in computed]
    assert not between, "these logs have no row between two computed rows"

    edited = dict(mean)
    for row, column, text in edits:
        assert (row, column) in mean, "only a measured cell is edited"
        edited[row, column] = float(text) / PSI
    edited_rows = sorted({r for r, _, _ in edits})
    assert all(r not in computed and rising(r, edited) for r in edited_rows), "each edit makes its row rise"
    after = sorted(computed + edited_rows)

    # KFLDIMX load axis after the edit. Every computed row's line starts below 100 hPa or at a
    # measured 0 % cell, and ends above the BIN's axis or at a measured last cell.
    def axis_for(rows, values):
        lows, highs = [], []
        for r in rows:
            columns = sorted(c for rr, c in values if rr == r)
            lows.append(values[r, 0] if 0 in columns else values[r, columns[0]] * max(tv[0], 1.0) / max(tv[columns[0]], 1.0))
            highs.append(values[r, 9] if 9 in columns else values[r, columns[-1]])
        factor = Fraction(str(imx["x"].factor))
        native = [imx_x_words[0] * factor, imx_x_words[-1] * factor]
        low = max(Fraction(math.floor(min(lows) / 100) * 100), native[0])
        high = min(Fraction(math.ceil(max(highs) / 100) * 100), native[1])
        # an unmeasured end only moves the axis if it lands inside the BIN's axis
        for r in rows:
            if (r, 9) not in values:
                assert max(highs) >= float(native[1]) or high == native[1]
        axis = [low + (high - low) * i / 7 for i in range(8)]
        return axis, [word_of(x / factor) for x in axis]

    axis, axis_words = axis_for(after, edited)
    stored_x = [w * Fraction(str(imx["x"].factor)) for w in imx_x_words]
    kept_imx = {r: [word_of(lookup(stored_x, imx_words[r], x)) for x in axis] for r in range(16) if r not in after}

    # KFLDIMX cells of the computed rows whose line starts and ends on measured cells.
    literal_imx = []
    for r in after:
        if (r, 0) in edited and (r, 9) in edited:
            low, high = edited[r, 0], edited[r, 9]
            for c, x in enumerate(axis):
                if low < float(x) < high:
                    duty = tv[-1] * (float(x) - low) / (high - low)
                    literal_imx.append((r, c, int(math.floor(duty / 0.005))))

    print("// ---- %s: %s (%d WOT samples) ----" % (label, bin_name, wot))
    print("// KFLDRL z 0x%X, x 0x%X, y 0x%X; KFLDIMX z 0x%X, x 0x%X (factor %s), y 0x%X"
          % (drl["z"].at, drl["x"].at, drl["y"].at, imx["z"].at, imx["x"].at, imx["x"].factor, imx["y"].at))
    print("rpm = listOf(%s)," % ", ".join(str(int(v)) for v in rpm))
    print("tvWords = listOf(%s)," % ", ".join(map(str, tv_words)))
    print("stockDrl = words(")
    for r in drl_words:
        print('    "%s",' % " ".join(map(str, r)))
    print("),")
    print("stockImx = words(")
    for r in imx_words:
        print('    "%s",' % " ".join(map(str, r)))
    print("),")
    print("stockImxX = listOf(%s)," % ", ".join(map(str, imx_x_words)))
    print("measured = listOf(")
    for r in data_rows:
        entries = ['Measured(%d, %d, "%s")' % (r, c, shown(mean[r, c] * PSI)) for rr, c in sorted(mean) if rr == r]
        notes = ["%d:%.1f hPa/%d [%s]" % (c, mean[r, c], len(cells[r, c]), cells[r, c][0][1])
                 for rr, c in sorted(mean) if rr == r]
        print("    // %d rpm: %s" % (rpm[r], "; ".join(notes)))
        print("    %s," % ", ".join(entries))
    print("),")
    print("computed = listOf(%s)," % ", ".join(map(str, computed)))
    print("notRising = listOf(%s)," % ", ".join(str(r) for r in data_rows if r not in computed))
    print("noData = listOf(%s)," % ", ".join(str(r) for r in range(16) if r not in data_rows))
    print("edits = listOf(%s)," % ", ".join('Edit(%d, %d, "%s")' % e for e in edits))
    print("// new KFLDIMX axis: %s hPa" % " ".join("%.4f" % float(x) for x in axis))
    print("newImxX = listOf(%s)," % ", ".join(map(str, axis_words)))
    if computed:
        _, loaded_words = axis_for(computed, mean)
        assert loaded_words == axis_words, "the edit does not move the axis"
    print("keptImx = mapOf(")
    for r, words in sorted(kept_imx.items()):
        print('    %d to "%s",' % (r, " ".join(map(str, words))))
    print("),")
    print("literalImx = listOf(%s)," % ", ".join("Word(%d, %d, %d)" % w for w in literal_imx))


def pairs(full):
    me7 = [("551M stock", "ME7", ME7_XDF, "example/me7/bin/8D0907551M-0002.bin", [(12, 8, "31.62")]),
           ("551M nyet 5120", "ME7", ME7_XDF, "example/me7/bin/8D0907551M-002_5120-stock_map-nyet.bin",
            [(12, 8, "31.62")])]
    med17 = [("404E stock", "MED17", MED17_XDF, "example/med17/404E/MED17_1_62_STOCK.bin",
              [(10, 4, "7.25"), (10, 5, "8.7")]),
             ("404E OTS stage-1", "MED17", MED17_XDF, "example/med17/404E/ots/ots-stage-1.bin",
              [(10, 4, "7.25"), (10, 5, "8.7")])]
    if full:
        me7.append(("551M stock MAP 5120", "ME7", ME7_XDF, "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin",
                    [(12, 8, "31.62")]))
        for path in sorted((ROOT / "example/med17/404E/ots").glob("ots-stage-*.bin")):
            if path.name != "ots-stage-1.bin":
                med17.append(("404E OTS " + path.stem[4:], "MED17", MED17_XDF,
                              str(path.relative_to(ROOT)), [(10, 4, "7.25"), (10, 5, "8.7")]))
    return me7 + med17


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--full", action="store_true", help="the push-to-master pairs too")
    args = parser.parse_args()
    for pair in pairs(args.full):
        derive(pair, lambda name: ROOT / name)


if __name__ == "__main__":
    main()
