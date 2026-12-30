#!/usr/bin/env python3
"""Hand oracle of the LDRPID real-app workflow (W4).

Reads only the raw CSV rows, the XDF text and the BIN bytes, and prints the literals of
src/test/kotlin/replay/LdrpidW4Literals.kt. It neither imports nor ports MxT code. The 404E files and
The tuner's logs are the private ones `./gradlew installPrivateTestData` puts in example/med17.

    python3 src/test/resources/ldrpid/derive_ldrpid_w4.py [--kotlin]

Rules, from the Funktionsrahmen (ME7 LDRPID 25.10, APP 1., me7-raw.txt:144436-144440; MED17.1.62 EA855 EVO):
  * KFLDRL is calibrated from pvd = f(ldtvm): pvd the pressure before the throttle (ME7 pvdks_w,
    MED17 pvdg1_w), relative to ambient (pus_w, pu_w); ldtvm the controller duty (ME7 ldtvm,
    MED17 ldtvm_w). A WOT sample is wdkba >= 80 % with positive relative boost. Each sample goes to
    the nearest rpm row and the nearest duty column of KFLDRL's own axes (a tie goes up). The Boost
    Tables show a cell's mean in psi (1 hPa = 0.0145038 psi), at most two decimals.
  * A row can be linearized only where boost rises with duty: two or more measured duty cells, each
    mean above the one before. Every other row keeps the BIN's. Boost outside each row's logged
    duty span is empty (never extrapolated), and KFLDRL passes controller duty through outside the
    span (cell = duty breakpoint), joining at both ends and never falling.
  * KFLDIMX's load axis has fixed anchors at the last file breakpoint up to which every row still
    holds its first value (when logs start above it: 404E 0 hPa, stock 551M 250 hPa), the lowest
    and highest logged boost (rounded out to 100 hPa), and the file's highest boost request
    (KFVNTUXS capped by PVDSRXABS on MED17). Each remaining column is placed one at a time at the
    candidate point (file breakpoints between start and top, plus each computed row's line start
    and end) where all rows' desired values differ most from linear interpolation over the chosen
    axis (lower pressure wins ties; when no candidate differs by a stored duty count or more, the
    widest gap is halved); a stored word rounds to the nearest count (#452). A kept row is the
    BIN's row read at the new breakpoints the way the ECU looks it up (linear between breakpoints,
    held at the ends).
  * A computed KFLDIMX cell below the row's lowest logged boost takes the file's value read at the
    new breakpoint, capped at the line's post-offset start (I-limit corrections come off the line
    only, never off a file cell). At and above the row's lowest logged boost, it is the row's line
    over its logged duty span read backwards (held above the line's end), less the row's mean ECU
    integrator-limit correction offset (KFLDIOPU + LDIATA + KFLDIWL + KFLDIBS, or ldimxr_w - stock
    KFLDIMX plus ldimxrk_w - ldimxr_w when logged and CWLDIMX == 0), clamped to 0..100 % and
    rounded to the nearest 0.005 % count.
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
HPA_PER_PSI = 68.9476
STD_BARO_HPA = 1013.25
WARM_COOLANT_MIN_C = 70.0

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


_NUM = r"[0-9]+(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?"


def parse_linear_equation(raw):
    eq = html.unescape(raw).strip()
    if eq == "X":
        return 1.0, 0.0
    m = re.fullmatch(r"X\s*\*\s*(%s)(?:\s*([+-])\s*([+-]?%s))?" % (_NUM, _NUM), eq)
    if m:
        scale = float(m.group(1))
        offset = float(m.group(3)) * (-1.0 if m.group(2) == "-" else 1.0) if m.group(2) else 0.0
        return scale, offset
    m = re.fullmatch(r"(%s)\s*\*\s*X(?:\s*([+-])\s*([+-]?%s))?" % (_NUM, _NUM), eq)
    if m:
        scale = float(m.group(1))
        offset = float(m.group(3)) * (-1.0 if m.group(2) == "-" else 1.0) if m.group(2) else 0.0
        return scale, offset
    raise ValueError("Unsupported equation: %r" % eq)


class Axis:
    def __init__(self, block, base):
        self.at = int(re.search(r'mmedaddress="(0x[0-9A-Fa-f]+)"', block).group(1), 16) - base
        flags_m = re.search(r'mmedtypeflags="(0x[0-9A-Fa-f]+)"', block)
        flags = int(flags_m.group(1), 16) if flags_m else 0x02
        self.signed = bool(flags & 0x01)
        bits_m = re.search(r'mmedelementsizebits="(\d+)"', block)
        self.bits = int(bits_m.group(1)) if bits_m else 16
        assert self.bits in (8, 16), "8- or 16-bit expected, got %d" % self.bits
        if self.bits == 16:
            assert flags & 0x02, "LSB first expected for 16-bit"
        eq_m = re.search(r'equation="(.*?)"', block)
        self.factor, self.offset = parse_linear_equation(eq_m.group(1)) if eq_m else (1.0, 0.0)
        units_m = re.search(r"<units>(.*?)</units>", block)
        self.units = html.unescape(units_m.group(1)).strip() if units_m else ""
        rows_m = re.search(r'mmedrowcount="(\d+)"', block)
        cols_m = re.search(r'mmedcolcount="(\d+)"', block)
        ic_m = re.search(r"<indexcount>(\d+)</indexcount>", block)
        self.rows = int(rows_m.group(1)) if rows_m else None
        self.cols = int(cols_m.group(1)) if cols_m else None
        self.index_count = int(ic_m.group(1)) if ic_m else None

    def words(self, image, count):
        fmt = ("b" if self.signed else "B") if self.bits == 8 else ("h" if self.signed else "H")
        return list(struct.unpack_from("<%d%s" % (count, fmt), image, self.at))

    def values(self, image, count):
        return [w * self.factor + self.offset for w in self.words(image, count)]


class XdfDocument:
    def __init__(self, path):
        text = path.read_text(encoding="utf-8", errors="replace")
        offset = re.search(r'<BASEOFFSET offset="(\d+)" subtract="(\d)"', text)
        self.base = int(offset.group(1)) if offset else 0
        self.tables = re.findall(r"<XDFTABLE .*?</XDFTABLE>", text, re.S)
        self.constants = re.findall(r"<XDFCONSTANT .*?</XDFCONSTANT>", text, re.S)

    @staticmethod
    def _axis_blocks(table):
        return {m.group(1): m.group(0) for m in re.finditer(r'<XDFAXIS id="(\w)".*?</XDFAXIS>', table, re.S)}

    @staticmethod
    def _title(block):
        return html.unescape(re.search(r"<title>(.*?)</title>", block, re.S).group(1)).strip()

    @staticmethod
    def _desc(block):
        m = re.search(r"<description>(.*?)</description>", block, re.S)
        return html.unescape(m.group(1)).strip() if m else ""

    def _parse_table(self, block):
        blocks = self._axis_blocks(block)
        result = {"z": Axis(blocks["z"], self.base), "title": self._title(block), "desc": self._desc(block)}
        for axis in "xy":
            if axis not in blocks:
                result[axis] = None
                continue
            ab = blocks[axis]
            ic_m = re.search(r"<indexcount>(\d+)</indexcount>", ab)
            ic = int(ic_m.group(1)) if ic_m else None
            link = re.search(r'linkobjid="(0x[0-9A-Fa-f]+)"', ab)
            if link:
                target = [t for t in self.tables if 'uniqueid="%s"' % link.group(1) in t]
                assert len(target) == 1
                parsed = Axis(self._axis_blocks(target[0])["z"], self.base)
                parsed.index_count = ic or parsed.index_count or parsed.cols or parsed.rows
                result[axis] = parsed
            elif re.search(r'mmedaddress="', ab):
                parsed = Axis(ab, self.base)
                parsed.index_count = ic or parsed.index_count
                result[axis] = parsed
            else:
                result[axis] = None
        return result

    def table_by_title(self, title):
        wanted = [t for t in self.tables if self._title(t) == title]
        assert len(wanted) == 1, (title, len(wanted))
        return self._parse_table(wanted[0])

    def tables_by_symbol_prefix(self, symbol):
        pat = re.compile(r"^\s*%s\b" % re.escape(symbol), re.I)
        out = []
        for t in self.tables:
            title, desc = self._title(t), self._desc(t)
            if pat.match(title) or pat.match(desc):
                out.append(self._parse_table(t))
        return out

    def find_symbol_table(self, symbol, dim):
        sym = symbol.upper()
        for t in self.tables:
            title = self._title(t).upper()
            desc = self._desc(t)
            first_word = desc.split()[0].upper() if desc else ""
            if not (title == sym or title.startswith(sym + "_") or title.startswith(sym + " ")
                    or title.startswith("[%s]" % sym) or first_word == sym):
                continue
            parsed = self._parse_table(t)
            z = parsed["z"]
            if dim == 2 and parsed["x"] is not None and parsed["y"] is not None:
                if (z.rows or 1) > 1 and (z.cols or 1) > 1:
                    return parsed
            elif dim == 1:
                if (parsed["x"] is not None and (parsed["x"].index_count or 0) >= 2) or (
                    parsed["y"] is not None and (parsed["y"].index_count or 0) >= 2
                ):
                    return parsed
        return None

    def find_constant(self, symbol):
        pat = re.compile(r"^\s*%s\b" % re.escape(symbol), re.I)
        for c in self.constants:
            if pat.match(self._title(c)) or pat.match(self._desc(c)):
                return Axis(c, self.base)
        return None


def xdf_table(path, title):
    """z, x and y of the table called [title], following the XDF's axis links."""
    return XdfDocument(path).table_by_title(title)


def _float_or_nan(fields, idx):
    if idx < 0 or idx >= len(fields):
        return float("nan")
    try:
        return float(fields[idx])
    except ValueError:
        return float("nan")


def _col_idx(header, *tokens):
    for i, cell in enumerate(header):
        low = cell.strip().lower()
        for tok in tokens:
            t = tok.lower()
            if low == t or ("(%s)" % t) in low:
                return i
    return -1


def me7_samples(path):
    lines = path.read_text(encoding="latin-1").split("\n")
    start = next(i for i, line in enumerate(lines) if line.lstrip().startswith("TimeStamp"))
    header = [h.strip() for h in lines[start].split(",")]
    c_wdk = _col_idx(header, "wdkba")
    c_rpm = _col_idx(header, "nmot")
    c_pvd = _col_idx(header, "pvdks_w")
    c_pus = _col_idx(header, "pus_w")
    c_duty = _col_idx(header, "ldtvm")
    c_req = _col_idx(header, "plsol_w", "plsol")
    c_plsolr = _col_idx(header, "plsolr_w", "plsolr")
    c_plgru = _col_idx(header, "plgru_w", "plgru")
    c_tans = _col_idx(header, "tans")
    c_tmot = _col_idx(header, "tmot")
    c_ub = _col_idx(header, "ubsq", "wub", "ub")
    c_ref = _col_idx(header, "ldimxr_w")
    c_corr = _col_idx(header, "ldimxrk_w")
    for number, line in enumerate(lines[start + 1:], start + 2):
        fields = line.split(",")
        try:
            wdkba = float(fields[c_wdk])
            nmot = float(fields[c_rpm])
            pvd = float(fields[c_pvd])
            pus = float(fields[c_pus])
            duty = float(fields[c_duty])
        except (ValueError, IndexError):
            continue
        yield (
            number, wdkba, nmot, pvd, pus, duty,
            _float_or_nan(fields, c_req),
            _float_or_nan(fields, c_plsolr),
            _float_or_nan(fields, c_plgru),
            _float_or_nan(fields, c_tans),
            _float_or_nan(fields, c_tmot),
            _float_or_nan(fields, c_ub),
            _float_or_nan(fields, c_ref),
            _float_or_nan(fields, c_corr),
        )


def med17_samples(path):
    with path.open(encoding="latin-1", newline="") as handle:
        records = list(csv.reader(handle))
    header = records[1]
    c_wdk = _col_idx(header, "wdkba")
    c_rpm = _col_idx(header, "nmot_w", "nmot")
    c_pvd = _col_idx(header, "pvdg1_w", "pvd_w")
    c_pus = _col_idx(header, "pu_w", "pus_w")
    c_duty = _col_idx(header, "ldtvm_w")
    c_req = _col_idx(header, "pvds_w")
    c_plsolr = _col_idx(header, "plsolr_w", "plsolr")
    c_plgru = _col_idx(header, "plgru_w", "plgru")
    c_tans = _col_idx(header, "tans")
    c_tmot = _col_idx(header, "tmot")
    c_ub = _col_idx(header, "ubsq", "wub", "ub")
    c_ref = _col_idx(header, "ldimxr_w")
    c_corr = _col_idx(header, "ldimxrk_w")
    for number, record in enumerate(records[2:], 3):
        try:
            wdkba = float(record[c_wdk])
            nmot = float(record[c_rpm])
            pvd = float(record[c_pvd])
            pus = float(record[c_pus])
            duty = float(record[c_duty])
        except (ValueError, IndexError):
            continue
        yield (
            number, wdkba, nmot, pvd, pus, duty,
            _float_or_nan(record, c_req),
            _float_or_nan(record, c_plsolr),
            _float_or_nan(record, c_plgru),
            _float_or_nan(record, c_tans),
            _float_or_nan(record, c_tmot),
            _float_or_nan(record, c_ub),
            _float_or_nan(record, c_ref),
            _float_or_nan(record, c_corr),
        )


def nearest(axis, value):
    """Index of the breakpoint nearest to [value]; a tie goes to the upper one."""
    return min(range(len(axis)), key=lambda i: (abs(axis[i] - value), -i))


def shown(value):
    text = "%.2f" % value
    return text.rstrip("0").rstrip(".") if "." in text else text


def word_of(value_in_words):
    """The stored word of an exact value counted in words: rounded to nearest (#452)."""
    return int(round(value_in_words))


def lookup_1d(xs, ys, x):
    lo_x, hi_x = min(xs[0], xs[-1]), max(xs[0], xs[-1])
    xc = min(max(x, lo_x), hi_x)
    idx = len(xs) - 2
    for i in range(len(xs) - 1):
        a, b = min(xs[i], xs[i + 1]), max(xs[i], xs[i + 1])
        if a <= xc <= b:
            idx = i
            break
    span = xs[idx + 1] - xs[idx]
    f = 0.0 if span == 0.0 else (xc - xs[idx]) / span
    return ys[idx] + f * (ys[idx + 1] - ys[idx])


def lookup_2d(xs, ys, grid, x, y):
    """Bilinear interpolation on grid[row][col] with X=xs (cols), Y=ys (rows), held at edges."""
    def bracket(axis, v):
        if v <= axis[0]:
            return 0, 0, 0.0
        if v >= axis[-1]:
            last = len(axis) - 1
            return last, last, 0.0
        hi = next(i for i, b in enumerate(axis) if b >= v)
        lo = hi - 1
        span = axis[hi] - axis[lo]
        return lo, hi, 0.0 if span == 0.0 else (v - axis[lo]) / span

    x0, x1, fx = bracket(xs, x)
    y0, y1, fy = bracket(ys, y)
    v00, v01 = grid[y0][x0], grid[y0][x1]
    v10, v11 = grid[y1][x0], grid[y1][x1]
    v0 = v00 + fx * (v01 - v00)
    v1 = v10 + fx * (v11 - v10)
    return v0 + fy * (v1 - v0)


def read_table_2d(table, image, orient_rpm_on_y=False):
    z = table["z"]
    rows, cols = z.rows, z.cols
    xs = table["x"].values(image, cols)
    ys = table["y"].values(image, rows)
    flat = z.values(image, rows * cols)
    grid = [flat[r * cols:(r + 1) * cols] for r in range(rows)]
    if orient_rpm_on_y:
        def is_rpm(axis_obj, vals):
            u = axis_obj.units.lower()
            if u in ("rpm", "1/min", "upm", "u/min"):
                return True
            if any(k in u for k in ("hpa", "mbar", "mv")) or u == "v":
                return False
            return 2500.0 <= max(vals) <= 10000.0 and min(vals) >= 400.0
        if is_rpm(table["x"], xs) and not is_rpm(table["y"], ys):
            grid = [[grid[r][c] for r in range(rows)] for c in range(cols)]
            xs, ys = ys, xs
    return xs, ys, grid


def read_table_1d(table, image):
    if table["x"] is not None and (table["x"].index_count or 0) >= 2:
        n = table["x"].index_count
        return table["x"].values(image, n), table["z"].values(image, n)
    n = table["y"].index_count
    return table["y"].values(image, n), table["z"].values(image, n)


def med17_request_top_hpa(doc, image):
    ceiling_axis = doc.find_constant("PVDSRXABS")
    ceiling_abs = ceiling_axis.values(image, 1)[0] if ceiling_axis else None
    max_abs = float("-inf")
    tables = doc.tables_by_symbol_prefix("KFVNTUXS")
    # A file with map switches runs the KFVNTUXS of a switch and a fuel ("KFVNTUXS Gasoline 0 ..."), never the one
    # without: in stage 4 that one still holds a higher ratio than any switch.
    switched = [t for t in tables if re.match(r"KFVNTUXS\s+(Gasoline|Ethanol)\s+\d", t["desc"].strip())]
    for table in switched or tables:
        xs, ys, grid = read_table_2d(table, image, orient_rpm_on_y=True)
        for rpm_val in ys:
            ratio = lookup_2d(xs, ys, grid, STD_BARO_HPA, rpm_val)
            raw_abs = ratio * STD_BARO_HPA
            capped = min(raw_abs, ceiling_abs) if (ceiling_abs is not None and ceiling_abs > STD_BARO_HPA) else raw_abs
            if capped > max_abs:
                max_abs = capped
    if not math.isfinite(max_abs) or max_abs <= STD_BARO_HPA:
        return None
    return Fraction(math.ceil((max_abs - STD_BARO_HPA) / 100.0) * 100)


def derive(pair, files):
    label, platform, xdf_name, bin_name, edits = pair[:5]
    x_scale = pair[5] if len(pair) > 5 else None
    image = files(bin_name).read_bytes()
    doc = XdfDocument(files(xdf_name))
    if platform == "ME7":
        drl, imx = doc.table_by_title("KFLDRL"), doc.table_by_title("KFLDIMX")
        logs, reader = ME7_LOGS, me7_samples
    else:
        drl = doc.table_by_title("KF to linearize boost pressure = fTV")
        imx = doc.table_by_title("LDR I controller limitation map")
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

    # Resolve ECU integrator-limit correction maps directly from XDF + BIN.
    kfldiopu_t = doc.find_symbol_table("KFLDIOPU", 2)
    ldiata_t = doc.find_symbol_table("LDIATA", 1)
    kfldiwl_t = doc.find_symbol_table("KFLDIWL", 2)
    kfldibs_t = doc.find_symbol_table("KFLDIBS", 2)
    cwldimx_c = doc.find_constant("CWLDIMX")
    cwldimx_above_zero = (cwldimx_c.values(image, 1)[0] > 0.0) if cwldimx_c else False

    kfldiopu = read_table_2d(kfldiopu_t, image, orient_rpm_on_y=True) if kfldiopu_t else None
    ldiata = read_table_1d(ldiata_t, image) if ldiata_t else None
    kfldiwl = read_table_2d(kfldiwl_t, image, orient_rpm_on_y=False) if kfldiwl_t else None
    kfldibs = read_table_2d(kfldibs_t, image, orient_rpm_on_y=True) if kfldibs_t else None

    kfldiopu_half = kfldiopu is not None and max(kfldiopu[0]) < 650.0
    kfldiwl_warm = 0.0
    kfldiwl_warm_thresh = WARM_COOLANT_MIN_C
    if kfldiwl is not None:
        wxs, wys, wgrid = kfldiwl
        kfldiwl_warm = wgrid[wys.index(max(wys))][wxs.index(max(wxs))]
        kfldiwl_warm_thresh = max(wys)
    kfldiopu_standalone = False
    if kfldiopu is not None and kfldiwl is None:
        pxs, _, pgrid = kfldiopu
        max_col = pxs.index(max(pxs))
        kfldiopu_standalone = all(abs(row[max_col]) <= 0.5 for row in pgrid)
    kfldibs_mv = kfldibs is not None and max(kfldibs[0]) > 100.0

    # Stock KFLDIMX in physical hPa (since imx["x"].factor already reflects x_scale when set).
    stock_imx_x = [w * imx["x"].factor for w in imx_x_words]
    stock_imx_z = [[w * imx["z"].factor for w in row] for row in imx_words]

    cells = {}
    ilimit_sums = [0.0] * 16
    ilimit_counts = [0] * 16
    wot = 0
    for name in logs:
        for (number, wdkba, nmot, pressure, ambient, duty,
             req, plsolr, plgru, tans, tmot, ub, ldimxr, ldimxrk) in reader(files(name)):
            if wdkba < 80.0:
                continue
            wot += 1
            if pressure - ambient > 0:
                r_idx = nearest(rpm, nmot)
                key = (r_idx, nearest(tv, duty))
                cells.setdefault(key, []).append((pressure - ambient, "%s:%d" % (Path(name).name[:19], number)))

                if math.isfinite(plsolr):
                    rel_req = plsolr
                elif cwldimx_above_zero:
                    rel_req = (req - plgru) if (math.isfinite(req) and math.isfinite(plgru)) else float("nan")
                else:
                    rel_req = (req - ambient) if math.isfinite(req) else float("nan")

                adapt = (ldimxrk - ldimxr) if (math.isfinite(ldimxr) and math.isfinite(ldimxrk)) else 0.0
                if math.isfinite(ldimxr) and math.isfinite(rel_req):
                    stat = ldimxr - lookup_2d(stock_imx_x, rpm, stock_imx_z, rel_req, nmot)
                else:
                    if kfldiopu is not None and kfldiwl is not None:
                        if math.isfinite(tmot) and (tmot >= WARM_COOLANT_MIN_C or tmot >= kfldiwl_warm_thresh):
                            p_baro = ambient * 0.5 if kfldiopu_half else ambient
                            pu_term = lookup_2d(kfldiopu[0], kfldiopu[1], kfldiopu[2], p_baro, nmot) + kfldiwl_warm
                        else:
                            pu_term = 0.0
                    elif kfldiopu is not None and kfldiopu_standalone:
                        p_baro = ambient * 0.5 if kfldiopu_half else ambient
                        pu_term = lookup_2d(kfldiopu[0], kfldiopu[1], kfldiopu[2], p_baro, nmot)
                    else:
                        pu_term = 0.0
                    iat_term = lookup_1d(ldiata[0], ldiata[1], tans) if (ldiata is not None and math.isfinite(tans)) else 0.0
                    if kfldibs is not None and math.isfinite(ub):
                        v = ub * 1000.0 if (kfldibs_mv and ub < 100.0) else (ub / 1000.0 if (not kfldibs_mv and ub > 100.0) else ub)
                        batt_term = lookup_2d(kfldibs[0], kfldibs[1], kfldibs[2], v, nmot)
                    else:
                        batt_term = 0.0
                    stat = pu_term + iat_term + batt_term

                ilimit_sums[r_idx] += stat + adapt
                ilimit_counts[r_idx] += 1

    measured_ilimit = [i for i in range(16) if ilimit_counts[i] > 0]
    ilimit_means = [ilimit_sums[i] / ilimit_counts[i] if ilimit_counts[i] > 0 else float("nan") for i in range(16)]
    ilimit_offsets = []
    for i in range(16):
        if ilimit_counts[i] > 0:
            ilimit_offsets.append(ilimit_means[i])
        else:
            lo_r = max((m for m in measured_ilimit if m < i), default=None)
            hi_r = min((m for m in measured_ilimit if m > i), default=None)
            if lo_r is not None and hi_r is not None:
                frac = (rpm[i] - rpm[lo_r]) / (rpm[hi_r] - rpm[lo_r])
                ilimit_offsets.append(ilimit_means[lo_r] + frac * (ilimit_means[hi_r] - ilimit_means[lo_r]))
            elif lo_r is not None:
                ilimit_offsets.append(ilimit_means[lo_r])
            elif hi_r is not None:
                ilimit_offsets.append(ilimit_means[hi_r])
            else:
                ilimit_offsets.append(0.0)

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

    mean_hpa_rt = {key: (v * PSI) * HPA_PER_PSI for key, v in mean.items()}
    edited = dict(mean_hpa_rt)
    for row, column, text in edits:
        assert (row, column) in mean, "only a measured cell is edited"
        edited[row, column] = float(text) * HPA_PER_PSI
    edited_rows = sorted({r for r, _, _ in edits})
    assert all(r not in computed and rising(r, edited) for r in edited_rows), "each edit makes its row rise"
    after = sorted(computed + edited_rows)

    # KFLDIMX load axis: fixed anchors at flat-prefix end (when logs start above it), lowest and
    # highest logged boost (rounded out to 100 hPa), and the file's highest boost request. Each
    # remaining column goes one at a time where the rows' desired values differ most from linear
    # interpolation over the breakpoints chosen so far (candidates: file breakpoints between start
    # and top plus each computed row's line start and end; lower pressure wins ties; when no
    # candidate differs by a stored duty count or more, the widest gap is halved).
    factor = Fraction(str(imx["x"].factor))
    xf = float(factor)
    native = (imx_x_words[0] * factor, imx_x_words[-1] * factor)
    request_top = med17_request_top_hpa(doc, image) if platform == "MED17" else None
    stored_x = [w * factor for w in imx_x_words]
    file_xs = [float(v) for v in stored_x]
    zf = imx["z"].factor

    def lookup_ieee_float(row, x):
        fx = float(x)
        if fx <= file_xs[0]:
            return row[0] * zf
        if fx >= file_xs[-1]:
            return row[-1] * zf
        upper = next(i for i, b in enumerate(file_xs) if b > fx)
        lower = upper - 1
        z0, z1 = row[lower] * zf, row[upper] * zf
        return z0 + (fx - file_xs[lower]) / (file_xs[upper] - file_xs[lower]) * (z1 - z0)

    def eval_pwl(xs, ys, x):
        if x <= xs[0]:
            return ys[0]
        if x >= xs[-1]:
            return ys[-1]
        upper = next(i for i, b in enumerate(xs) if b > x)
        lower = upper - 1
        return ys[lower] + (x - xs[lower]) / (xs[upper] - xs[lower]) * (ys[upper] - ys[lower])

    last_flat_col = 0
    for c in range(1, 8):
        if all(row[c] == row[0] for row in imx_words):
            last_flat_col = c
        else:
            break
    flat_prefix_end = imx_x_words[last_flat_col] * factor

    def axis_for(rows, values):
        starts = [Fraction(values[r, min(c for rr, c in values if rr == r)]) for r in rows]
        ends = [Fraction(values[r, max(c for rr, c in values if rr == r)]) for r in rows]
        observed_min = Fraction(math.floor(min(starts) / 100) * 100)
        observed_max = Fraction(math.ceil(max(ends) / 100) * 100)
        logged_low = max(observed_min, native[0])
        if request_top is not None and request_top > native[1]:
            top = request_top
        else:
            top = min(observed_max, native[1])
            if request_top is not None:
                top = max(top, min(request_top, native[1]))
        logged_high = min(max(observed_max, logged_low), top)

        low_word = word_of(logged_low / factor)
        top_word = word_of(top / factor)
        high_word = min(max(word_of(logged_high / factor), low_word), top_word)
        start_word = None
        if flat_prefix_end < logged_low:
            cand = word_of(flat_prefix_end / factor)
            if cand < low_word:
                start_word = cand

        axis_w = []
        if start_word is not None:
            axis_w.append(start_word)
        axis_w.append(low_word)
        if high_word > low_word:
            axis_w.append(high_word)
        if top_word > high_word:
            axis_w.append(top_word)

        row_lines = {}
        for r in rows:
            cols = sorted(c for rr, c in values if rr == r)
            lo_c, hi_c = cols[0], cols[-1]
            lp, hp = values[r, lo_c], values[r, hi_c]
            lo_tv, hi_tv = tv[lo_c], tv[hi_c]
            offset = ilimit_offsets[r]
            line_start = min(max(lo_tv - offset, 0.0), 100.0)
            row_lines[r] = (lp, hp, lo_tv, hi_tv, offset, line_start)

        def desired(r, fx):
            if r not in row_lines:
                return lookup_ieee_float(imx_words[r], fx)
            lp, hp, lo_tv, hi_tv, offset, line_start = row_lines[r]
            if fx < lp - 1e-2:
                return min(max(min(lookup_ieee_float(imx_words[r], fx), line_start), 0.0), 100.0)
            if fx <= lp:
                raw_duty = lo_tv
            elif fx >= hp:
                raw_duty = hi_tv
            else:
                raw_duty = lo_tv + (hi_tv - lo_tv) * (fx - lp) / (hp - lp)
            return min(max(raw_duty - offset, 0.0), 100.0)

        raw_cand_words = list(imx_x_words)
        for lp, hp, _, _, _, _ in row_lines.values():
            raw_cand_words.append(word_of(Fraction(lp) / factor))
            raw_cand_words.append(word_of(Fraction(hp) / factor))
        lo_w, hi_w = axis_w[0], axis_w[-1]
        cand_words = sorted({w for w in raw_cand_words if lo_w < w < hi_w})

        while len(axis_w) < 8:
            axis_f = [w * xf for w in axis_w]
            axis_vals = [[desired(r, x) for x in axis_f] for r in range(16)]
            best_w = None
            best_err = -1.0
            for cw in cand_words:
                if cw in axis_w:
                    continue
                cx = cw * xf
                max_err = 0.0
                for r in range(16):
                    err = abs(desired(r, cx) - eval_pwl(axis_f, axis_vals[r], cx))
                    if err > max_err:
                        max_err = err
                if max_err > best_err + 1e-9:
                    best_err = max_err
                    best_w = cw
            if best_w is not None and best_err >= zf - 1e-9:
                axis_w = sorted(axis_w + [best_w])
            else:
                best_gap = -1.0
                best_mid = None
                for i in range(len(axis_w) - 1):
                    mid_w = word_of((axis_w[i] * factor + axis_w[i + 1] * factor) / 2 / factor)
                    if axis_w[i] < mid_w < axis_w[i + 1]:
                        gap = (axis_w[i + 1] - axis_w[i]) * xf
                        if gap > best_gap + 1e-12:
                            best_gap = gap
                            best_mid = mid_w
                if best_mid is None:
                    while len(axis_w) < 8:
                        axis_w.append(top_word)
                    break
                axis_w = sorted(axis_w + [best_mid])
        return axis_w, None

    axis_words, below = axis_for(after, edited)
    if computed:
        assert axis_for(computed, mean_hpa_rt)[0] == axis_words, "the edit does not move the axis"
    # The ECU sees the breakpoints as stored: a map value belongs to the stored word.
    axis = [w * factor for w in axis_words]

    def lookup_exact(row_words, x_word):
        """Exact rational count when interpolating stored u16 words at stored breakpoint [x_word]."""
        if x_word <= imx_x_words[0]:
            return Fraction(row_words[0])
        if x_word >= imx_x_words[-1]:
            return Fraction(row_words[-1])
        upper = next(i for i, b in enumerate(imx_x_words) if b > x_word)
        lower = upper - 1
        return Fraction(row_words[lower]) + Fraction(
            x_word - imx_x_words[lower], imx_x_words[upper] - imx_x_words[lower]
        ) * (row_words[upper] - row_words[lower])

    kept_imx = {}
    kept_imx_halves = []
    for r in range(16):
        if r in after:
            continue
        row_out = []
        for c, xw in enumerate(axis_words):
            exact = lookup_exact(imx_words[r], xw)
            if exact.denominator == 2:
                low = exact.numerator // 2
                row_out.append(low)
                kept_imx_halves.append((r, c, low))
            else:
                row_out.append(int(exact + Fraction(1, 2)))
        kept_imx[r] = row_out

    # KFLDIMX cells of every computed row: below the lowest logged boost take the file's value at
    # the new breakpoint capped at the line's post-offset start (I-limit offset applies to the line
    # only, never a file cell); on and above the line subtract the row's mean ECU I-limit offset
    # and hold above the line's end, clamped to 0..100 % and rounded to nearest 0.005 % word.
    literal_imx = []
    for r in after:
        cols = sorted(c for rr, c in edited if rr == r)
        lo_c, hi_c = cols[0], cols[-1]
        low_p, high_p = edited[r, lo_c], edited[r, hi_c]
        lo_tv, hi_tv = tv[lo_c], tv[hi_c]
        offset = ilimit_offsets[r]
        line_start = min(max(lo_tv - offset, 0.0), 100.0)
        for c, x in enumerate(axis):
            fx = float(x)
            if fx < low_p - 1e-2:
                file_duty = lookup_ieee_float(imx_words[r], x)
                net_duty = min(max(min(file_duty, line_start), 0.0), 100.0)
            else:
                if fx <= low_p:
                    raw_duty = lo_tv
                elif fx >= high_p:
                    raw_duty = hi_tv
                else:
                    raw_duty = lo_tv + (hi_tv - lo_tv) * (fx - low_p) / (high_p - low_p)
                net_duty = min(max(raw_duty - offset, 0.0), 100.0)
            literal_imx.append((r, c, word_of(net_duty / 0.005)))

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
        ("keptImxHalves", ["listOf(%s)" % ", ".join("HalfCount(%d, %d, %d)" % h for h in kept_imx_halves)]
         if kept_imx_halves else ["emptyList<HalfCount>()"]),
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
        "import replay.LdrpidW4.HalfCount",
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
