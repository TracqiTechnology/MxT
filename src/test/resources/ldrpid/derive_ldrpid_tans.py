#!/usr/bin/env python3
"""Hand oracle of Boost Control's default "At 20 °C" on the 551M.

Reads only the raw CSV rows, the XDF text and the BIN bytes, and prints the literals of
src/test/kotlin/replay/LdrpidTansReplayTest.kt. It neither imports nor ports MxT code; the XDF reading and the
binning are derive_ldrpid_w4.py's.

    python3 src/test/resources/ldrpid/derive_ldrpid_tans.py

Rules:
  * A WOT sample is wdkba >= 80 %. Its boost over ambient, pvdks_w - pus_w, is brought to 20 °C by the
    square root of the temperature ratio (ME7 FR, "Wurzel tnorm/tans"):
        boost_20 = boost / sqrt((20 + 273.15) / (tans + 273.15))
    Air colder than 20 °C makes more boost, so it is divided by a number above 1.
  * Samples with positive boost go to the nearest rpm row and duty column of KFLDRL's own axes. A cell
    shows its mean in psi (1 hPa = 0.0145038 psi), at most two decimals.
"""
import math
from pathlib import Path

from derive_ldrpid_w4 import ME7_LOGS, ME7_XDF, PSI, ROOT, nearest, shown, xdf_table

BIN = "example/me7/bin/8D0907551M-0002.bin"


def samples(path):
    lines = path.read_text(encoding="latin-1").split("\n")
    start = next(i for i, line in enumerate(lines) if line.lstrip().startswith("TimeStamp"))
    header = [h.strip() for h in lines[start].split(",")]
    columns = [header.index(n) for n in ("wdkba", "nmot", "pvdks_w", "pus_w", "ldtvm", "tans")]
    for line in lines[start + 1:]:
        fields = line.split(",")
        try:
            row = [float(fields[c]) for c in columns[:5]]
        except (ValueError, IndexError):
            continue
        try:
            tans = float(fields[columns[5]])
        except (ValueError, IndexError):
            tans = None
        yield row + [tans]


def main():
    image = (ROOT / BIN).read_bytes()
    drl = xdf_table(ROOT / ME7_XDF, "KFLDRL")
    rpm = [w * drl["y"].factor for w in drl["y"].words(image, 16)]
    tv = [w * drl["x"].factor for w in drl["x"].words(image, 10)]

    wot, without, coldest, hottest = 0, 0, None, None
    cells, logged = {}, {}
    for name in ME7_LOGS:
        for wdkba, nmot, pressure, ambient, duty, tans in samples(ROOT / name):
            if wdkba < 80.0:
                continue
            wot += 1
            if tans is None:
                without += 1
                continue
            coldest = tans if coldest is None else min(coldest, tans)
            hottest = tans if hottest is None else max(hottest, tans)
            boost = pressure - ambient
            if boost > 0:
                key = (nearest(rpm, nmot), nearest(tv, duty))
                cells.setdefault(key, []).append(boost / math.sqrt(293.15 / (tans + 273.15)))
                logged.setdefault(key, []).append(boost)

    def mean(values):
        return sum(values) / len(values)

    moved = sum(shown(mean(cells[k]) * PSI) != shown(mean(logged[k]) * PSI) for k in cells)
    print("// %d WOT samples of %s, tans %.2f to %.2f °C, %d without it; %d of %d cells read" % (
        wot, " and ".join(Path(n).name for n in ME7_LOGS), coldest, hottest, without, moved, len(cells)))
    print("// differently from the same rows as logged (row, column, psi at 20 °C | psi as logged, samples)")
    print("const val WOT_SAMPLES = %d" % wot)
    print("val cells = listOf(")
    for row, column in sorted(cells):
        print('    Cell(%d, %d, "%s"), // %d rpm, %s as logged, %d' % (
            row, column, shown(mean(cells[row, column]) * PSI), rpm[row],
            shown(mean(logged[row, column]) * PSI), len(cells[row, column])))
    print(")")


if __name__ == "__main__":
    main()
