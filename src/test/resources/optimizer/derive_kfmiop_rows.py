#!/usr/bin/env python3
"""Hand oracle of the Optimizer's KFMIOP rows and KFMIRL inverse on the 551M (#170, #171).

Reads only the raw CSV rows, the XDF text and the BIN bytes, and prints the literals of
src/test/kotlin/replay/OptimizerKfmiopLiterals.kt. It neither imports nor ports MxT code.

    python3 src/test/resources/optimizer/derive_kfmiop_rows.py [--kotlin]

Rules, from the Funktionsrahmen (ME7 FB MDMAX 1.40, me7-raw.txt :107264-107267; APP MDBAS :109612):
  * KFMIOP is the torque normalised to MDNORM over (nmot, load), dyno-measured. mimax_w = KFMIOP(nmot,
    rlmax_w) * FMIVL, so a KFMIOP row that is too low caps the load request rlsol_w below LDRXN (191).
  * A WOT row: wdkba >= 80 with every channel the analysis reads (nmot, rlsol_w, rl_w, pssol_w, pvdks_w,
    pus_w, ldtvm) present. These are 1488 rows on the two 551M logs that carry pssol_w.
  * KFMIOP rpm breakpoint r takes the WOT rows with |nmot - r| < 250. Of those, the capped ones are at
    nmot >= 3500 with rlsol_w < 0.95 * 191 (below 3500 rpm the torque ramp is expected to limit rlsol).
  * The row's factor is min(191 / mean(capped rlsol_w), 1.30); the row is scaled when it is above 1.005.
  * KFMIOP z holds u16 words (0.001526 * X), so a scaled row fits only when its largest word times the
    factor is at most 65535 (100.00641 %). A row that does not fit is left as the BIN has it (#145:
    refuse, never clamp), and a stored word drops the fraction the scale cannot hold.
  * KFMIRL is the inverse of KFMIOP ("KFMIRL ist invers zum Kennfeld KFMIOP", me7-raw.txt :128517);
    the stock BIN's KFMIRL is that inverse at its own rpm rows, so a KFMIRL row whose two bracketing
    KFMIOP rows are not scaled keeps the BIN's values.
"""
import argparse
import html
import json
import re
import struct
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
BIN = "example/me7/bin/8D0907551M-0002.bin"
LOGS = [
    "example/me7/logs/me7/log_typical_20180722_131032.csv",
    "example/me7/logs/me7/log_typical_20200922_105012.csv",
]
LDRXN = 191.0
CHANNELS = ("wdkba", "nmot", "rlsol_w", "rl_w", "pssol_w", "pvdks_w", "pus_w", "ldtvm")


def table_block(xdf, title):
    start = xdf.index("<title>%s</title>" % title)
    end = xdf.index("</XDFTABLE>", start)
    return xdf[start:end]


def axis(block, axis_id):
    part = re.search(r'<XDFAXIS id="%s".*?</XDFAXIS>' % axis_id, block, re.S).group(0)
    at = int(re.search(r'mmedaddress="(0x[0-9A-Fa-f]+)"', part).group(1), 16)
    equation = html.unescape(re.search(r'equation="(.*?)"', part).group(1))
    factor = float(re.search(r"([0-9.]+)\s*\*\s*X", equation).group(1))
    count = int(re.search(r"<indexcount>(\d+)</indexcount>", part).group(1)) if axis_id != "z" else None
    return at, factor, count


def words(image, at, count):
    return list(struct.unpack_from("<%dH" % count, image, at))


def wot_rows(path):
    lines = path.read_text(encoding="latin-1").split("\n")
    start = next(i for i, line in enumerate(lines) if line.lstrip().startswith("TimeStamp"))
    header = [h.strip() for h in lines[start].split(",")]
    if any(c not in header for c in CHANNELS):
        return
    columns = [header.index(c) for c in CHANNELS]
    for line in lines[start + 1:]:
        fields = line.split(",")
        try:
            row = dict(zip(CHANNELS, (float(fields[c]) for c in columns)))
        except (ValueError, IndexError):
            continue
        if row["wdkba"] >= 80.0:
            yield row


def derive():
    xdf = (ROOT / XDF).read_text(encoding="latin-1")
    image = (ROOT / BIN).read_bytes()

    rows = [row for log in LOGS for row in wot_rows(ROOT / log)]
    assert len(rows) == 1488, "WOT rows %d, the W9 oracle counts 1488" % len(rows)

    kfmiop = table_block(xdf, "KFMIOP")
    z_at, z_factor, _ = axis(kfmiop, "z")
    y_at, y_factor, y_count = axis(kfmiop, "y")
    x_at, x_factor, x_count = axis(kfmiop, "x")
    assert (x_count, y_count) == (11, 16)
    rpm = [w * y_factor for w in words(image, y_at, y_count)]
    load = [w * x_factor for w in words(image, x_at, x_count)]
    z = [words(image, z_at + r * x_count * 2, x_count) for r in range(y_count)]

    kfmiop_rows = []
    for r, target in enumerate(rpm):
        near = [row for row in rows if abs(row["nmot"] - target) < 250.0]
        capped = [row["rlsol_w"] for row in near if row["nmot"] >= 3500.0 and row["rlsol_w"] < 0.95 * LDRXN]
        peak = max(z[r])
        entry = {"rpm": target, "peak": peak, "words": z[r], "capped": len(capped)}
        if capped and sum(capped) / len(capped) > 0:
            factor = min(LDRXN / (sum(capped) / len(capped)), 1.30)
            entry["factor"] = factor
            entry["scaled"] = factor > 1.005
            entry["fits"] = peak * factor <= 65535 + 1e-9
            if entry["scaled"]:
                entry["reach"] = peak * factor * z_factor
        else:
            entry["factor"] = 1.0
            entry["scaled"] = False
            entry["fits"] = True
        entry["written"] = (
            [int(w * entry["factor"]) for w in z[r]] if entry["scaled"] and entry["fits"] else list(z[r])
        )
        kfmiop_rows.append(entry)

    kfmirl = table_block(xdf, "KFMIRL")
    lz_at, lz_factor, _ = axis(kfmirl, "z")
    ly_at, ly_factor, ly_count = axis(kfmirl, "y")
    lx_at, lx_factor, lx_count = axis(kfmirl, "x")
    lrpm = [w * ly_factor for w in words(image, ly_at, ly_count)]
    torque = [w * lx_factor for w in words(image, lx_at, lx_count)]
    lz = [[w * lz_factor for w in words(image, lz_at + r * lx_count * 2, lx_count)] for r in range(ly_count)]

    kfmirl_rows = []
    for r, target in enumerate(lrpm):
        below = [i for i, v in enumerate(rpm) if v <= target]
        if not below or target > rpm[-1]:
            bracket = []  # outside KFMIOP's span: the whole row stays
        elif target == rpm[below[-1]]:
            bracket = [below[-1]]
        else:
            bracket = [below[-1], below[-1] + 1]
        kfmirl_rows.append({
            "rpm": target,
            "bracket": bracket,
            "bracketScaled": any(kfmiop_rows[i]["scaled"] for i in bracket),
            "stock": lz[r],
        })
    return {
        "wotRows": len(rows),
        "kfmiopZ": z_at, "kfmiopCols": x_count, "kfmiopFactor": z_factor,
        "kfmiop": kfmiop_rows,
        "kfmirlZ": lz_at, "kfmirlCols": lx_count, "kfmirlTorque": torque,
        "kfmirl": kfmirl_rows,
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--kotlin", action="store_true")
    args = parser.parse_args()
    result = derive()
    if not args.kotlin:
        print(json.dumps(result, indent=1))
        return
    print("// Generated by src/test/resources/optimizer/derive_kfmiop_rows.py --kotlin; do not edit by hand.")
    print("package replay\n\nobject OptimizerKfmiopLiterals {")
    print("    class Row(val rpm: Double, val peak: Int, val factor: Double, val scaled: Boolean, "
          "val fits: Boolean, val words: List<Int>, val written: List<Int>)")
    print("    class RlRow(val rpm: Double, val bracket: List<Int>, val bracketScaled: Boolean, val stock: List<Double>)")
    print("    val kfmiop = listOf(")
    for e in result["kfmiop"]:
        print("        Row(%r, %d, %r, %s, %s, listOf(%s), listOf(%s))," % (
            e["rpm"], e["peak"], e["factor"], str(e["scaled"]).lower(), str(e["fits"]).lower(),
            ", ".join(map(str, e["words"])), ", ".join(map(str, e["written"]))))
    print("    )")
    print("    val kfmirlTorque = listOf(%s)" % ", ".join(repr(t) for t in result["kfmirlTorque"]))
    print("    val kfmirl = listOf(")
    for e in result["kfmirl"]:
        print("        RlRow(%r, listOf(%s), %s, listOf(%s))," % (
            e["rpm"], ", ".join(map(str, e["bracket"])), str(e["bracketScaled"]).lower(),
            ", ".join(repr(v) for v in e["stock"])))
    print("    )\n}")


if __name__ == "__main__":
    main()
