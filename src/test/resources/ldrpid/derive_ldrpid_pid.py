#!/usr/bin/env python3
"""Hand oracle of the LDRPID "PID analysis" table (screens.md section 5).

Reads only the raw CSV rows and the BIN bytes (the KFLDRL rpm axis, through the XDF text); it neither imports
nor ports MxT code. Prints the literals of src/test/kotlin/replay/LdrpidPidLiterals.kt with --kotlin.

    python3 src/test/resources/ldrpid/derive_ldrpid_pid.py [--kotlin]

Definitions (Captain's brief):
  * A WOT row is wdkba >= 80 %. It belongs to the KFLDRL rpm breakpoint nearest to nmot (the midpoint goes
    up; below the first and above the last breakpoint it is the first and the last).
  * The error is e = actual - setpoint, in mbar:
      ME7    actual pvdks_w, setpoint plsol_w, else plsol (never pssol_w); the setpoint is absent when the
             log has neither column;
      MED17  actual pvdg1_w, setpoint pvds_w.
  * Avg |error| = mean |e|; Overshoot = max(0, max e); Within +-50 = 100 * count(|e| <= 50) / count,
    each over the WOT rows of the breakpoint that have a setpoint. A row without a setpoint counts as a
    WOT sample but is in none of the three. "Not logged" when no row of the breakpoint has a setpoint.
  * A row counts only when every channel the app needs parses (ME7: TimeStamp, nmot, wdkba, pus_w, ldtvm,
    pvdks_w, gangi), exactly the rows the logs hold.
  * Duty cells = the number of duty-axis (KFLDRL x axis) columns of the measured Boost table with at least one
    sample in the breakpoint's row. A WOT row with pressure - ambient > 0 (ME7 pvdks_w - pus_w, MED17 pvdg1_w -
    pu_w) is a sample of the cell (its rpm breakpoint, the duty breakpoint nearest to ldtvm / ldtvm_w); this is
    the non-linear cell rule of derive_ldrpid_w4.py, whose readers are used.
  * Shown as the screen does: one decimal and " mbar", a whole percent, rounded half up (Decimal, exact).
"""
import argparse
import csv
import sys
from decimal import Decimal, ROUND_HALF_UP, InvalidOperation
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import derive_ldrpid_w4 as w4  # only for its XDF reader and the nearest-breakpoint rule

ROOT = w4.ROOT


def dec(text):
    try:
        value = Decimal(text.strip())
    except InvalidOperation:
        return None
    return value if value.is_finite() else None


def me7_rows(path):
    """(wdkba, nmot, actual, plsol_w or None, plsol or None) per row that parses."""
    lines = path.read_text(encoding="latin-1").split("\n")
    start = next(i for i, line in enumerate(lines) if line.lstrip().startswith("TimeStamp"))
    header = [h.strip() for h in lines[start].split(",")]
    need = [header.index(n) for n in ("TimeStamp", "nmot", "wdkba", "pus_w", "ldtvm", "pvdks_w", "gangi")]
    wide = header.index("plsol_w") if "plsol_w" in header else None
    coarse = header.index("plsol") if "plsol" in header else None
    rows = []
    for line in lines[start + 1:]:
        fields = line.split(",")
        try:
            if any(dec(fields[c]) is None for c in need):
                continue
        except IndexError:
            continue
        pick = lambda c: None if c is None or c >= len(fields) else dec(fields[c])
        rows.append((dec(fields[header.index("wdkba")]), dec(fields[header.index("nmot")]),
                     dec(fields[header.index("pvdks_w")]), pick(wide), pick(coarse)))
    return rows, ("plsol_w" if wide is not None else "plsol" if coarse is not None else None)


def med17_rows(path):
    with path.open(encoding="latin-1", newline="") as handle:
        records = list(csv.reader(handle))
    header = records[1]
    col = lambda n: next(i for i, h in enumerate(header) if "(%s)" % n in h)
    cols = [col(n) for n in ("wdkba", "nmot_w", "pvdg1_w", "pvds_w", "pu_w", "ldtvm_w")]
    rows = []
    for record in records[2:]:
        try:
            values = [dec(record[c]) for c in cols]
        except IndexError:
            continue
        if any(v is None for v in values[:2] + values[4:]):
            continue
        rows.append((values[0], values[1], values[2], values[3], None))
    return rows, "pvds_w"


def nearest_index(axis, value):
    return min(range(len(axis)), key=lambda i: (abs(axis[i] - value), -i))


def half_up(value, places):
    """Java's %.Nf: the shortest decimal that identifies the double, rounded half up."""
    return Decimal(repr(float(value))).quantize(Decimal(1).scaleb(-places), rounding=ROUND_HALF_UP)


TIES = []


def duty_cells(path_names, reader, rpm_axis, duty_axis):
    """Per rpm breakpoint: the duty columns that hold at least one measured sample."""
    columns = [set() for _ in rpm_axis]
    for name in path_names:
        for _number, wdkba, nmot, pressure, ambient, duty in reader(ROOT / name):
            if wdkba < 80.0 or pressure - ambient <= 0:
                continue
            columns[w4.nearest(rpm_axis, nmot)].add(w4.nearest(duty_axis, duty))
    return [len(c) for c in columns]


def analyse(rows, rpm_axis, platform, duty_counts):
    """The sums run in double arithmetic in row order, as the screen's do: a few means land exactly on a
    rounding tie in decimal (x.x5), and which side a double falls on is the arithmetic's, not a choice."""
    samples = [0] * len(rpm_axis)
    n = [0] * len(rpm_axis)
    total = [0.0] * len(rpm_axis)
    exact_total = [Decimal(0)] * len(rpm_axis)
    over = [0.0] * len(rpm_axis)
    within = [0] * len(rpm_axis)
    for wdkba, nmot, actual, a, b in rows:
        if wdkba < 80:
            continue
        i = nearest_index([float(r) for r in rpm_axis], float(nmot))
        samples[i] += 1
        target = (a if a is not None else b) if platform == "ME7" else a
        if target is None:
            continue
        e = float(actual) - float(target)
        n[i] += 1
        total[i] += abs(e)
        exact_total[i] += abs(actual - target)
        over[i] = max(over[i], e)
        within[i] += abs(e) <= 50
    out = []
    for i, rpm in enumerate(rpm_axis):
        if n[i] == 0:
            out.append((rpm, samples[i], duty_counts[i], None, None, None))
            continue
        avg = total[i] / n[i]
        exact_avg = exact_total[i] / n[i]
        if half_up(avg, 1) != half_up(exact_avg, 1):
            TIES.append("rpm %s: decimal-exact Avg |error| %s, double arithmetic %s" % (rpm, exact_avg, avg))
        pct = 100.0 * within[i] / n[i]
        out.append((rpm, samples[i], duty_counts[i], "%s mbar" % half_up(avg, 1), "%s mbar" % half_up(max(over[i], 0.0), 1),
                    "%s%%" % half_up(pct, 0)))
    return out


PAIRS = [
    ("551M stock", "ME7", w4.ME7_XDF, "example/me7/bin/8D0907551M-0002.bin", w4.ME7_LOGS),
    ("551M nyet 5120", "ME7", w4.ME7_XDF, "example/me7/bin/8D0907551M-002_5120-stock_map-nyet.bin", w4.ME7_LOGS),
    ("404E stock", "MED17", w4.MED17_XDF, "example/med17/404E/MED17_1_62_STOCK.bin", w4.MED17_LOGS),
    ("404E OTS stage-1", "MED17", w4.MED17_XDF, "example/med17/404E/ots/ots-stage-1.bin", w4.MED17_LOGS),
]


def derive(label, platform, xdf, bin_name, logs):
    image = (ROOT / bin_name).read_bytes()
    drl = w4.xdf_table(ROOT / xdf, "KFLDRL" if platform == "ME7" else "KF to linearize boost pressure = fTV")
    rpm = [Decimal(str(w * drl["y"].factor)) for w in drl["y"].words(image, 16)]
    reader = me7_rows if platform == "ME7" else med17_rows
    duty_axis = [w * drl["x"].factor for w in drl["x"].words(image, 10)]
    duty_counts = duty_cells(logs, w4.me7_samples if platform == "ME7" else w4.med17_samples,
                             [w * drl["y"].factor for w in drl["y"].words(image, 16)], duty_axis)
    rows, sources = [], []
    for log in logs:
        part, source = reader(ROOT / log)
        rows += part
        sources.append((log.rsplit("/", 1)[1], source, len(part)))
    return label, rpm, analyse(rows, rpm, platform, duty_counts), sources


def kotlin(derived):
    out = ["package replay", "", "/**",
           " * Generated by `python3 src/test/resources/ldrpid/derive_ldrpid_pid.py --kotlin` from the raw log rows and the",
           " * KFLDRL rpm axis of each BIN; do not edit by hand. A row is (rpm, WOT rows, Duty cells, Avg |error|, Overshoot, Within +-50);",
           " * null where no WOT row of the breakpoint has a setpoint.",
           " */", "object LdrpidPidLiterals {",
           "    class Row(val rpm: Int, val samples: Int, val dutyCells: Int, val avgError: String?, val overshoot: String?, val within: String?)", "",
           "    val all: Map<String, List<Row>> = mapOf("]
    for label, rpm, rows, sources in derived:
        out.append("        // %s" % "; ".join("%s: setpoint from %s, %d rows" % s for s in sources))
        out.append('        "%s" to listOf(' % label)
        for r, s, d, a, o, w in rows:
            q = lambda t: "null" if t is None else '"%s"' % t
            out.append("            Row(%d, %d, %d, %s, %s, %s)," % (int(r), s, d, q(a), q(o), q(w)))
        out.append("        ),")
    out += ["    )", "}", ""]
    return "\n".join(out)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--kotlin", action="store_true")
    args = parser.parse_args()
    derived = [derive(*p) for p in PAIRS]
    if args.kotlin:
        print(kotlin(derived), end="")
        return
    for label, rpm, rows, sources in derived:
        print("// ---- %s %s" % (label, sources))
        for row in rows:
            print(row)
    for tie in TIES:
        print("// double vs decimal: " + tie, file=sys.stderr)


if __name__ == "__main__":
    main()
