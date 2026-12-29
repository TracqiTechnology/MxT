#!/usr/bin/env python3
"""Hand oracle of the LDRPID real-app workflow (W4).

Reads only the raw CSV rows, the XDF text and the BIN bytes, and prints the literals of
src/test/kotlin/replay/LdrpidW4Literals.kt. It neither imports nor ports MxT code. The 404E files and
The tuner's logs are the private ones `./gradlew installPrivateTestData` puts in example/med17.

    python3 src/test/resources/ldrpid/derive_ldrpid_w4.py [--kotlin]

Rules, from the Funktionsrahmen (LDRPID, APP 1. and APP 5.; MED17.1.62 EA855 EVO and ME7):
  * KFLDRL is calibrated from pvd = f(ldtvm): pvd the pressure before the throttle (ME7 pvdks_w,
    MED17 pvdg1_w), relative to ambient (pus_w, pu_w); ldtvm the controller duty (ME7 ldtvm,
    MED17 ldtvm_w). A WOT sample is wdkba >= 80 % with positive relative boost. Each sample goes to
    the nearest rpm row and the nearest duty column of KFLDRL's own axes (a tie goes up). The Boost
    Tables show a cell's mean in psi (1 hPa = 0.0145038 psi), at most two decimals.
  * A row can be linearized only where boost rises with duty: two or more measured duty cells, each
    mean above the one before. Every other row keeps the BIN's.
  * KFLDIMX's load axis spans the linearized boost of the computed rows, rounded out to 100 hPa and
    kept inside the BIN's own axis, in equal steps; a stored word rounds to the nearest count (#452).
    A kept row is the BIN's row read at the new breakpoints the way the ECU looks it up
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
    """The stored word of an exact value counted in words: rounded to nearest (#452)."""
    return int(round(value_in_words))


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
    label, platform, xdf_name, bin_name, edits = pair[:5]
    x_scale = pair[5] if len(pair) > 5 else None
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
    if x_scale is not None:
        # #173: the same words read through SPL08LDUW's equation, the other definition of 0x12B26
        imx["x"].factor = x_scale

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

    # KFLDIMX load axis: the computed rows' linearized boost, rounded out to 100 hPa and kept inside
    # the BIN's own axis. A line runs from the row's 0 % boost to its last-duty boost. Where no row
    # measured an end, the end is the screen's extrapolation, which no FR text fixes: the axis below
    # holds only if the smallest line start stays under [line_start_below] hPa, and the test reads
    # the Linear Boost table to check it. Every upper end is a measured cell or lies past the BIN's axis.
    factor = Fraction(str(imx["x"].factor))
    native = (imx_x_words[0] * factor, imx_x_words[-1] * factor)

    def axis_for(rows, values):
        starts = [Fraction(values[r, 0] / 1.0) for r in rows if (r, 0) in values]
        ends = [Fraction(max(values[r, c] for rr, c in values if rr == r)) for r in rows]
        if all((r, 0) in values for r in rows):
            low = max(Fraction(math.floor(min(starts) / 100) * 100), native[0])
            below = None
        else:
            low = native[0]
            below = (math.floor(native[0] / 100) + 1) * 100
        high = Fraction(math.ceil(max(ends) / 100) * 100)
        assert high >= native[1] or all((r, 9) in values for r in rows), "an unmeasured end moves the axis"
        high = min(high, native[1])
        words = [word_of((low + (high - low) * i / 7) / factor) for i in range(8)]
        return words, below

    axis_words, below = axis_for(after, edited)
    if computed:
        assert axis_for(computed, mean)[0] == axis_words, "the edit does not move the axis"
    # The ECU sees the breakpoints as stored: a map value belongs to the stored word.
    axis = [w * factor for w in axis_words]
    stored_x = [w * factor for w in imx_x_words]
    zf = imx["z"].factor

    def lookup_ieee(row, x):
        # Interpolate decoded IEEE-754 engineering values (matching BinParser/BinWriter), so exact
        # half-count ties (e.g. 404E stock row 6 col 7: (50.83 + 56.585)/2 = 53.707499999999996
        # -> 10741.499999999998 -> 10741) resolve identically to double arithmetic.
        fx = float(x)
        xs = [float(v) for v in stored_x]
        if fx <= xs[0]:
            return row[0]
        if fx >= xs[-1]:
            return row[-1]
        upper = next(i for i, b in enumerate(xs) if b > fx)
        lower = upper - 1
        z0, z1 = row[lower] * zf, row[upper] * zf
        z = z0 + (fx - xs[lower]) / (xs[upper] - xs[lower]) * (z1 - z0)
        return int(round(z / zf))

    kept_imx = {r: [lookup_ieee(imx_words[r], x) for x in axis] for r in range(16) if r not in after}

    # KFLDIMX cells of the computed rows whose line starts and ends on measured cells.
    literal_imx = []
    for r in after:
        if (r, 0) in edited and (r, 9) in edited:
            low, high = edited[r, 0], edited[r, 9]
            for c, x in enumerate(axis):
                if low < float(x) < high:
                    duty = tv[-1] * (float(x) - low) / (high - low)
                    literal_imx.append((r, c, int(round(duty / 0.005))))

    measured = []
    for r in data_rows:
        entries = ['Measured(%d, %d, "%s")' % (r, c, shown(mean[r, c] * PSI)) for rr, c in sorted(mean) if rr == r]
        notes = ["%d:%.1f hPa/%d [%s]" % (c, mean[r, c], len(cells[r, c]), cells[r, c][0][1])
                 for rr, c in sorted(mean) if rr == r]
        measured.append("// %d rpm: %s" % (rpm[r], "; ".join(notes)))
        measured.append("%s," % ", ".join(entries))

    def words_block(rows):
        return ["words("] + ['    "%s",' % " ".join(map(str, r)) for r in rows] + [")"]

    def ints(values):
        return ["listOf(%s)" % ", ".join(map(str, values))]

    blocks = [
        ("rpm", ints(int(v) for v in rpm)),
        ("tvWords", ints(tv_words)),
        ("stockDrl", words_block(drl_words)),
        ("stockImx", words_block(imx_words)),
        ("stockImxX", ints(imx_x_words)),
        ("measured", ["listOf("] + ["    " + line for line in measured] + [")"]),
        ("computed", ints(computed) if computed else ["emptyList<Int>()"]),
        ("notRising", ints(r for r in data_rows if r not in computed)),
        ("noData", ints(r for r in range(16) if r not in data_rows)),
        ("edits", ["listOf(%s)" % ", ".join('Edit(%d, %d, "%s")' % e for e in edits)]),
        ("lineStartBelowHpa", [str(below) if below else "null"]),
        ("newImxX", ["// %s hPa" % " ".join("%.4f" % float(x) for x in axis)] + ints(axis_words)),
        ("keptImx", ["mapOf("] + ['    %d to row("%s"),' % (r, " ".join(map(str, w))) for r, w in sorted(kept_imx.items())]
         + [")"]),
        ("literalImx", ["listOf(%s)" % ", ".join("Word(%d, %d, %d)" % w for w in literal_imx)]
         if literal_imx else ["emptyList<Word>()"]),
    ]
    header = "%s: %s, %d WOT samples. KFLDRL z 0x%X, x 0x%X, y 0x%X; KFLDIMX z 0x%X, x 0x%X (%s * X), y 0x%X" % (
        label, Path(bin_name).name, wot, drl["z"].at, drl["x"].at, drl["y"].at,
        imx["z"].at, imx["x"].at, imx["x"].factor, imx["y"].at)
    return label, header, blocks


def kotlin(derived):
    """LdrpidW4Literals.kt: one value per distinct block, shared by the pairs that have it."""
    values, names, entries = [], {}, []
    for label, header, blocks in derived:
        arguments = []
        for field, lines in blocks:
            text = "\n".join(lines)
            if (field, text) not in names:
                count = sum(1 for f, _ in names if f == field)
                names[field, text] = "%s%d" % (field, count + 1)
                typed = ": Int?" if field == "lineStartBelowHpa" else ""
                values.append("    private val %s%s =\n%s" % (
                    names[field, text], typed, "\n".join("        " + line for line in lines)))
            arguments.append("            %s = %s," % (field, names[field, text]))
        entries.append("        // %s\n        LdrpidW4.Literals(\n            label = \"%s\",\n%s\n        )," % (
            header, label, "\n".join(arguments)))
    return "\n".join([
        "package replay",
        "",
        "import replay.LdrpidW4.Edit",
        "import replay.LdrpidW4.Measured",
        "import replay.LdrpidW4.Word",
        "import replay.LdrpidW4.row",
        "import replay.LdrpidW4.words",
        "",
        "/**",
        " * Generated by `python3 src/test/resources/ldrpid/derive_ldrpid_w4.py --kotlin` from the raw log rows,",
        " * the XDF text and the BIN bytes; do not edit by hand. Comments name each cell's mean in hPa, its",
        " * sample count and the log line of its first sample.",
        " */",
        "object LdrpidW4Literals {",
        "",
        "\n\n".join(values),
        "",
        "    val all: List<LdrpidW4.Literals> = listOf(",
        "\n".join(entries),
        "    )",
        "}",
        "",
    ])


def pairs():
    """Every pair of the full scope (push to master); LdrpidW4.kt picks the pull-request ones."""
    me7 = [("551M stock", "8D0907551M-0002.bin"),
           ("551M nyet 5120", "8D0907551M-002_5120-stock_map-nyet.bin"),
           ("551M stock MAP 5120", "8D0907551M-0002 (stock MAP 5120).bin")]
    # The native words of a detected 5120 BIN cover twice the pressure because the ECU had halved the units.
    me7 = [(label, "ME7", ME7_XDF, "example/me7/bin/" + name, [(12, 8, "31.62")], 0.078126)
           if "5120" in label else (label, "ME7", ME7_XDF, "example/me7/bin/" + name, [(12, 8, "31.62")])
           for label, name in me7]
    ots = ["ots-stage-1"] + sorted(
        path.stem for path in (ROOT / "example/med17/404E/ots").glob("ots-stage-*.bin") if path.stem != "ots-stage-1")
    med17 = [("404E stock", "example/med17/404E/MED17_1_62_STOCK.bin")] + [
        ("404E OTS " + stem[4:], "example/med17/404E/ots/%s.bin" % stem) for stem in ots]
    # Appended last so the numbering of every other generated block stays as it is.
    # #173: the 5120 BIN's x words mean 250..1000 hPa to its ECU: SPL08LDUW's scale, 0.078126 * X, not KFLDIMX's own.
    at_spl08lduw = ("551M stock MAP 5120 at SPL08LDUW scale", "ME7", ME7_XDF,
                    "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin", [(12, 8, "31.62")], 0.078126)
    return me7 + [(label, "MED17", MED17_XDF, name, [(10, 4, "7.25"), (10, 5, "8.7")]) for label, name in med17] + [
        at_spl08lduw]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--kotlin", action="store_true", help="print LdrpidW4Literals.kt (every pair)")
    args = parser.parse_args()
    derived = [derive(pair, lambda name: ROOT / name) for pair in pairs()]
    if args.kotlin:
        print(kotlin(derived), end="")
        return
    for _, header, blocks in derived:
        print("// ---- %s ----" % header)
        for field, lines in blocks:
            print("%s = %s" % (field, "\n".join(lines)))


if __name__ == "__main__":
    main()
