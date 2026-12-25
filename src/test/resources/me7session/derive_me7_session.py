#!/usr/bin/env python3
"""Offline derivation of every literal Me7SessionW5ReplayTest asserts: a 3-bar MAP
sensor session on ME7 8D0907551M (KFMIOP rescale -> KFMIRL -> KFZW).

Independent of MxT: reads the XDF text and the BIN bytes itself and applies the
documented relations. No MxT code is executed.

Layout: the Bosch DAMOS me7/C22mb31g.dam of this software (flash base 0x800000):
  KFMIOP  z $816186, axes SRL11OPUW (data 0x162E8, 11 x u16) / SNM16OPUW (data 0x12B04, 16 x u16)
  KFMIRL  z $814BB2 = counts "10 00 0c 00", rpm 0x14BB6, torque 0x14BD6, z 0x14BEE
  KFZWOP  z $81140E, KFZWOP2 $8114BE: KFMIOP's axes
  KFZW    z $811C72, KFZW2 $811D32, KFZWMS $811BB0: axes SRL12ZUUB (data 0x100FF, 12 x u8)
          / SNM16ZUUB (data 0x100C2, 16 x u8)
  KFMDS   z $81E302 (16 x 11 u16, 100/65536): KFMIOP's axes. KFDZK $81A1B3 (s8, 0.75) and KFSWKFZK
          $81A273 (u8, -0.75), both 16 x 12: KFZW's 8-bit axes. #184: the bundled XDFs define all three
          (the private S4 XDFs do not).
  The 16-bit KFZW load axis (count word 0x10030, 12 x u16 at 0x10032) is a tuner's code
  patch; it is not in the DAMOS. Its layout is the XDF's.
Equations are the ones each definition file carries (asserted below).

Session typed on screen: MAP sensor max 3000 mbar, boost max 2500 mbar (K04-0025 on a
3-bar sensor, documentation/me7-calibration-guide.md "K04-0025"); KFMIOP rpm[15] 6520
-> 7000; then KFZW takes KFMIOP's new top load and the 7000 rpm breakpoint.

Relations:
  pressure -> load, rlsol (BGSRM, the Funktionsrahmen; documentation/me7-calibration-guide.md),
  pu = 1030, tans = 0, tmot = 96, KFURL = 0.106, KFPRG = 70, FPBRKDS = 1.016, VPSSPLS = 1 (KFVPDKSD/E with the throttle open, #299),
  KFFWTBR = 0.02, no external EGR (psagr = 0), me7-raw.txt l.54322, l.130334-130337, l.130343:
      plsol = (rl/fupsrl + pirg)/FPBRKDS/VPSSPLS, so rl = (ps*VPSSPLS*FPBRKDS - pirg)*fupsrl
  load -> pressure: the same relation solved for ps by bisection.

  KFMIOP rescale (calibration guide, "KFMIOP (Load/Fill to Torque)"):
      ceiling_old = x_old[last] / max(z) * 100
      x_new       = x_old stretched linearly, first point kept, last = rl(boost)
      z_new[i][j] = z[i][j] * ceiling_old / rl(MAP) * x_new[j] / x_old[j]
  KFMDS (drag torque, % of MDNORM) and MDNORM (the Nm of 100 %, u8 x 10 Nm at 0x101A3) keep their Nm on the new
  torque scale s = ceiling_old / rl(MAP): KFMDS is the resampled map * s, MDNORM is 600 / s to the nearest 10 Nm.
  KFMRES, KFMRESK (idle reserve), KFDMDARO and KFDMDADP (anti-jerk) are * s as well, each to the nearest count.
  RPM breakpoint [15] -> 7000 is past the old end: the row is held.

  A map that only shares a moved axis (KFZWOP, KFZWOP2, KFZWMS) holds what the
  ECU's own lookup of the old map gives at the new breakpoint: linear inside the old
  range, the edge value outside it. (x resampled onto the unquantized new axis, as
  ui/screens/me7/replay/Me7SharedAxisReplayTest derives it.)

  KFZW, and KFZW2 for the switched cam: load axis stretched linearly to KFMIOP's new top, rl(2500) as the file holds it, first point kept;
  values linear along load, extrapolated from the last two points past the old end and
  floored at -13.5 deg, or at the row's own lowest value where that is below it (KFZW2 stock reaches -18); rpm past the old end held.

  Storing a value: a value between two counts keeps the count toward zero
  (BinWriterRoundTripRulesTest "values between two steps still truncate"). A value
  within 1e-6 count of a whole count is that count.

Usage: python3 derive_me7_session.py [repo root] [--kotlin]
"""
import re
import sys

ARGS = [a for a in sys.argv[1:] if not a.startswith("--")]
ROOT = ARGS[0] if ARGS else "."
KOTLIN = "--kotlin" in sys.argv

# DAMOS addresses (file offsets).
IOP_X, IOP_Y, IOP_Z = 0x162E8, 0x12B04, 0x16186
IRL_Y, IRL_X, IRL_Z = 0x14BB6, 0x14BD6, 0x14BEE
ZWOP_Z, ZWOP2_Z = 0x1140E, 0x114BE
ZW_Z, ZW2_Z, ZWMS_Z = 0x11C72, 0x11D32, 0x11BB0
ZW_X8, ZW_Y = 0x100FF, 0x100C2
MDS_Z, DZK_Z, SWKFZK_Z = 0x1E302, 0x1A1B3, 0x1A273
MDS_SCALE = 100.0 / 65536
MDNORM = 0x101A3
# Idle reserve (0.097647 %, u8) and what the anti-jerk control may add (0.001526 %, u16): name -> (at, values, bytes, %).
IN_PERCENT = {"KFMRES": (0x112AB, 24, 1, 0.097647), "KFMRESK": (0x112C3, 24, 1, 0.097647),
              "KFDMDARO": (0x1DE7C, 48, 2, 0.001526), "KFDMDADP": (0x1DE1C, 48, 2, 0.001526)}
ZW_X16 = 0x10032

LOAD_XDF, TORQUE_XDF, RPM16, DEG, RPM8, LOAD8 = 0.023438, 0.001526, 0.25, 0.75, 40.0, 0.75

BINS = {
    "stock": f"{ROOT}/example/me7/bin/8D0907551M-0002.bin",
    "stock MAP 5120": f"{ROOT}/example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin",
    "nyet 5120": f"{ROOT}/example/me7/bin/8D0907551M-002_5120-stock_map-nyet.bin",
    "16-bit KFZW": f"{ROOT}/example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin",
    "16-bit KFZW MAP 5120": f"{ROOT}/example/me7/xdf/8D0907551M-0002 (stock MAP 5120 16Bit KFZW).bin",
    "16-bit KFZW and KFLDHBN": f"{ROOT}/example/me7/s4/8D0907551M-0002 (16Bit KFZW-KFLDHBN).bin",
}

XDFS = [
    f"{ROOT}/example/me7/xdf/8D0907551M-20190711.xdf",
    f"{ROOT}/example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf",
    f"{ROOT}/example/me7/s4/8D0907551M-20170411.xdf",
    f"{ROOT}/example/me7/s4/8D0907551M-20190711-kfldhbn16.xdf",
]


def rlsol(ps, pu=1030.0, tans=0.0, tmot=96.0, kfurl=0.106, kfprg=70.0, fpbrkds=1.016):
    # Independent of MxT: this is the ME7 Funktionsrahmen (me7-internal me7/me7-raw.txt), not Plsol/Rlsol.kt.
    #   l.54322        rl and ps are linearly related: offset KFPIRG (pirg), slope KFPSURL (fupsrl)
    #   l.54326-54327  pirg is corrected by the altitude factor fho = pu/1013; fupsrl by the combustion chamber
    #                  temperature factor ftbr (l.54878-54886: normalised to 273 K, corrected by FWFTBRTA; the
    #                  address is tans or evtmod, l.54529-54530; evtmod blends tans and tmot with KFFWTBR)
    #   l.54329-54330  rfagr = psagr/ps, psagr is EXTERNAL EGR; psagr = 0 on every supported platform
    #                  (SY_AGR 0 in the ME7 1.8T, MED9 and MED17 RS3 A2Ls, no psagr in the 8D0907551M DAMOS)
    #   l.130334-130337 pssol = ((rlsol + rfagr)/fupsrl + pirg) / fpbrkds (internal residual gas correction pirg)
    #   l.130343       plsol = pssol/vpsspls
    # so plsol = (rl/fupsrl + pirg)/fpbrkds/vpsspls and, solved for rl, rl = (plsol*vpsspls*fpbrkds - pirg)*fupsrl.
    # The calibration constants (KFFWTBR 0.02, FWFTBRTA (tans + 673.425)/731.334, KFPRG 70, FPBRKDS 1.016) are
    # the stock values the screens use, not FR text. vpsspls is KFVPDKSD/E's ratio, 1 with the throttle open (#299).
    vpsspls, kffwtbr = 1.0, 0.02
    evtmod = tans + (tmot - tans) * kffwtbr                       # l.54878-54886, KFFWTBR blend
    ftbr = 273.0 / (evtmod + 273.0) * (tans + 673.425) / 731.334  # l.54878-54886
    fupsrl = kfurl * ftbr                                         # l.54327
    pirg = pu / 1013.0 * kfprg                                    # l.54326-54327
    return (ps * vpsspls * fpbrkds - pirg) * fupsrl               # l.54322, l.130334-130343, psagr = 0 (l.54329-54330)


def pressure(load):
    """ps with rlsol(ps) = load (rlsol rises with ps over this range)."""
    lo, hi = 100.0, 20000.0
    for _ in range(200):
        mid = (lo + hi) / 2
        lo, hi = (mid, hi) if rlsol(mid) < load else (lo, mid)
    return lo


# ── bytes ────────────────────────────────────────────────────────────────

def u16(b, at, n):
    return [b[at + 2 * i] | b[at + 2 * i + 1] << 8 for i in range(n)]


def u8(b, at, n):
    return list(b[at:at + n])


def s8(b, at, n):
    return [v - 256 if v > 127 else v for v in b[at:at + n]]


def rows(flat, cols):
    return [flat[i:i + cols] for i in range(0, len(flat), cols)]


def put16(b, at, values):
    for i, v in enumerate(values):
        b[at + 2 * i] = v & 0xFF
        b[at + 2 * i + 1] = v >> 8 & 0xFF


def put8(b, at, values):
    for i, v in enumerate(values):
        b[at + i] = v & 0xFF


BOUNDARY = []


def store(value, scale, what):
    raw = value / scale
    near = round(raw)
    if abs(raw - near) <= 1e-6:
        if raw != near:
            BOUNDARY.append((what, raw))
        return int(near)
    return int(raw)  # toward zero


# ── the ECU's lookup ──────────────────────────────────────────────────────

def lookup(axis, values, point):
    """Linear between breakpoints, the edge value outside them."""
    if point <= axis[0]:
        return values[0]
    if point >= axis[-1]:
        return values[-1]
    i = next(k for k in range(len(axis) - 1) if point <= axis[k + 1])
    return values[i] + (values[i + 1] - values[i]) * (point - axis[i]) / (axis[i + 1] - axis[i])


def resample(z, old_x, old_y, new_x, new_y):
    along_x = [[lookup(old_x, row, x) for x in new_x] for row in z]
    cols = list(zip(*along_x))
    return [[lookup(old_y, list(cols[c]), y) for c in range(len(new_x))] for y in new_y]


# ── definitions ───────────────────────────────────────────────────────────

MAPS = ("KFMIOP", "KFMIRL", "KFZWOP", "KFZWOP2", "KFZW", "KFZW2", "KFZWMS")


def xdf_tables(path):
    text = open(path, encoding="latin-1").read()
    base = re.search(r'<BASEOFFSET offset="(\d+)"', text)
    assert base is None or base.group(1) == "0", path
    tables = re.findall(r"<XDFTABLE.*?</XDFTABLE>", text, re.S)
    out = []
    for t in tables:
        title = re.search(r"<title>(.*?)</title>", t, re.S).group(1)
        if title.split(" ")[0] not in MAPS:
            continue
        axes = {}
        for a in "xyz":
            block = re.search(rf'<XDFAXIS id="{a}".*?</XDFAXIS>', t, re.S).group(0)
            data = dict(re.findall(r'(mmed\w+)="([^"]*)"', re.search(r"<EMBEDDEDDATA[^>]*>", block).group(0)))
            if "mmedaddress" in data:
                eq = re.search(r'equation="([^"]*)"', block).group(1)
                factor = re.fullmatch(r"\s*([0-9.]+)\s*\*\s*X\s*", eq).group(1)
                axes[a] = (int(data["mmedaddress"], 16), int(data["mmedelementsizebits"]), float(factor))
        out.append((title, axes))
    return out


def check_damos_only_definitions():
    """#184: the bundled XDFs (the first two) define KFMDS, KFDZK and KFSWKFZK at the DAMOS addresses with the
    DAMOS equations on the sharing axes; the private S4 XDFs define none of them."""
    want = {"KFMDS": (MDS_Z, 16, "0.00152587890625", (IOP_X, 16), (IOP_Y, 16)),
            "KFDZK": (DZK_Z, 8, "0.75", (ZW_X8, 8), (ZW_Y, 8)),
            "KFSWKFZK": (SWKFZK_Z, 8, "-0.75", (ZW_X8, 8), (ZW_Y, 8))}
    for i, path in enumerate(XDFS):
        text = open(path, encoding="latin-1").read()
        found = {}
        for t in re.findall(r"<XDFTABLE.*?</XDFTABLE>", text, re.S):
            title = re.search(r"<title>(.*?)</title>", t, re.S).group(1)
            if title not in want:
                continue
            ax = {}
            for a in "xyz":
                block = re.search(rf'<XDFAXIS id="{a}".*?</XDFAXIS>', t, re.S).group(0)
                emb = dict(re.findall(r'(mmed\w+)="([^"]*)"', re.search(r"<EMBEDDEDDATA[^>]*>", block).group(0)))
                eq = re.search(r'equation="([^"]*)"', block).group(1).replace(" ", "")
                ax[a] = (int(emb["mmedaddress"], 16), int(emb["mmedelementsizebits"]), eq)
            found[title] = ax
        if i >= 2:
            assert not found, (path, list(found))
            continue
        assert set(found) == set(want), (path, list(found))
        for name, (z, bits, factor, x, y) in want.items():
            ax = found[name]
            assert ax["z"][:2] == (z, bits) and ax["z"][2].startswith(factor.split(".")[0]) and ax["z"][2].endswith("*X"), (path, name, ax["z"])
            assert float(ax["z"][2][:-2]) == float(factor), (path, name, ax["z"])
            assert ax["x"][:2] == x and ax["y"][:2] == y, (path, name, ax)


def check_in_percent_definitions():
    """Every XDF in scope defines the four maps at these addresses with these factors."""
    for path in XDFS:
        found = {}
        for t in re.findall(r"<XDFTABLE.*?</XDFTABLE>", open(path, encoding="latin-1").read(), re.S):
            title = re.search(r"<title>(.*?)</title>", t, re.S).group(1)
            if title in IN_PERCENT:
                z = re.search(r'<XDFAXIS id="z".*?</XDFAXIS>', t, re.S).group(0)
                at, bits = (re.search(rf'{key}="([^"]*)"', z).group(1) for key in ("mmedaddress", "mmedelementsizebits"))
                found[title] = (int(at, 16), int(bits), float(re.search(r'equation="([0-9.]+) \* X"', z).group(1)))
        assert found == {name: (at, size * 8, factor) for name, (at, _, size, factor) in IN_PERCENT.items()}, (path, found)


def check_definitions():
    """Every XDF in scope puts the maps at the DAMOS addresses and encodes them with these factors."""
    check_damos_only_definitions()
    check_in_percent_definitions()
    for path in XDFS:
        tables = xdf_tables(path)
        seen = set()
        for title, axes in tables:
            name = title.split(" ")[0]
            if "z" not in axes:
                continue
            z = axes["z"]
            if name == "KFMIOP":
                assert axes["x"] == (IOP_X, 16, LOAD_XDF) and axes["y"] == (IOP_Y, 16, RPM16) and z == (IOP_Z, 16, TORQUE_XDF), (path, axes)
            elif name == "KFMIRL":
                assert axes["x"] == (IRL_X, 16, TORQUE_XDF) and axes["y"] == (IRL_Y, 16, RPM16) and z == (IRL_Z, 16, LOAD_XDF), (path, axes)
            elif name in ("KFZWOP", "KFZWOP2"):
                assert axes["x"] == (IOP_X, 16, LOAD_XDF) and axes["y"] == (IOP_Y, 16, RPM16), (path, axes)
                assert z == (ZWOP_Z if name == "KFZWOP" else ZWOP2_Z, 8, DEG), (path, axes)
            elif name in ("KFZW", "KFZW2", "KFZWMS"):
                assert axes["x"] in ((ZW_X8, 8, LOAD8), (ZW_X16, 16, LOAD_XDF)) and axes["y"] == (ZW_Y, 8, RPM8), (path, axes)
                assert z == ({"KFZW": ZW_Z, "KFZW2": ZW2_Z, "KFZWMS": ZWMS_Z}[name], 8, DEG), (path, axes)
            seen.add(name)
        assert seen == set(MAPS), (path, seen)


# ── the session ───────────────────────────────────────────────────────────

def has_16bit_load(b):
    """The tuner's patch: count word 12 at 0x10030 followed by a rising axis."""
    axis = u16(b, ZW_X16, 12)
    return u16(b, 0x10030, 1) == [12] and all(a < c for a, c in zip(axis, axis[1:]))


def kfmiop(b):
    x = [r * LOAD_XDF for r in u16(b, IOP_X, 11)]
    y = [r * RPM16 for r in u16(b, IOP_Y, 16)]
    z = rows([r * TORQUE_XDF for r in u16(b, IOP_Z, 176)], 11)
    rl_map, rl_boost = rlsol(3000.0), rlsol(2500.0)
    ceiling = x[-1] / max(map(max, z)) * 100.0
    x_new = [x[0] + (v - x[0]) / (x[-1] - x[0]) * (rl_boost - x[0]) for v in x]
    z_new = [[z[r][c] * ceiling / rl_map * x_new[c] / x[c] for c in range(11)] for r in range(16)]
    assert y[15] == 6520.0
    y_new = y[:15] + [7000.0]
    z_new[15] = list(z_new[15])  # 7000 rpm is past the old end: the 6520 row is held
    return x, y, z, x_new, y_new, z_new


def session(b):
    out = bytearray(b)
    x, y, _, x_new, y_new, z_new = kfmiop(b)

    put16(out, IOP_X, [store(v, LOAD_XDF, "KFMIOP x") for v in x_new])
    put16(out, IOP_Y + 30, [store(7000.0, RPM16, "KFMIOP y")])
    put16(out, IOP_Z, [store(v, TORQUE_XDF, "KFMIOP z") for row in z_new for v in row])
    for at in (ZWOP_Z, ZWOP2_Z):
        old = rows([r * DEG for r in s8(b, at, 176)], 11)
        new = resample(old, x, y, x_new, y_new)
        put8(out, at, [store(v, DEG, f"z 0x{at:x}") for row in new for v in row])
    # #184: KFMDS stands on KFMIOP's axes, so it is resampled the same way (u16, 100/65536), then put on the new scale.
    scale = x[-1] / (max(u16(b, IOP_Z, 176)) * TORQUE_XDF) * 100.0 / rlsol(3000.0)
    old = rows([r * MDS_SCALE for r in u16(b, MDS_Z, 176)], 11)
    put16(out, MDS_Z, [int(v * scale / MDS_SCALE + 0.5) for row in resample(old, x, y, x_new, y_new) for v in row])
    # The other torques in % of MDNORM keep their Nm too. They stand on axes of their own, and a count goes to the nearest.
    for at, n, size, _ in IN_PERCENT.values():
        read, put = (u8, put8) if size == 1 else (u16, put16)
        put(out, at, [int(v * scale + 0.5) for v in read(b, at, n)])
    assert b[MDNORM] == 60
    out[MDNORM] = int(60 / scale + 0.5)
    return out


def kfzw_axis(b):
    if has_16bit_load(b):
        return [r * LOAD_XDF for r in u16(b, ZW_X16, 12)]
    return [r * LOAD8 for r in u8(b, ZW_X8, 12)]


def kfzw_stretched(b):
    old = kfzw_axis(b)
    top = store(rlsol(2500.0), LOAD_XDF, "KFMIOP x") * LOAD_XDF
    return old, [old[0] + (v - old[0]) / (old[-1] - old[0]) * (top - old[0]) for v in old]


def kfzw_write(b):
    """The 16-bit-load KFZW write: both KFMIOP axes taken over."""
    assert has_16bit_load(b)
    out = bytearray(b)
    old_x, new_x = kfzw_stretched(b)
    y = [r * RPM8 for r in u8(b, ZW_Y, 16)]
    assert y[15] == 6520.0
    new_y = y[:15] + [7000.0]
    z = rows([r * DEG for r in s8(b, ZW_Z, 192)], 12)

    def calculated(row, point):
        i = 0 if point <= old_x[0] else next((k for k in range(11) if point <= old_x[k + 1]), 10)
        v = row[i] + (row[i + 1] - row[i]) * (point - old_x[i]) / (old_x[i + 1] - old_x[i])
        return max(v, min(-13.5, min(row)))

    along_x = [[calculated(row, p) for p in new_x] for row in z]
    along_x[15] = list(along_x[15])  # 7000 rpm is past the old end: the 6520 row is held
    put16(out, ZW_X16, [store(v, LOAD_XDF, "KFZW x") for v in new_x])
    put8(out, ZW_Y + 15, [store(7000.0, RPM8, "KFZW y")])
    put8(out, ZW_Z, [store(v, DEG, "KFZW z") for row in along_x for v in row])
    # KFZW2 reads the 16-bit axis and the rpm axis, and is calculated as KFZW is; its 6520 row is held at 7000 too.
    old2 = rows([r * DEG for r in s8(b, ZW2_Z, 192)], 12)
    put8(out, ZW2_Z, [store(calculated(row, p), DEG, "KFZW2 z") for row in old2 for p in new_x])
    # KFZWMS reads the 8-bit load axis (untouched) and the rpm axis: its last row is held.
    x8 = [r * LOAD8 for r in u8(b, ZW_X8, 12)]
    ms = rows([r * DEG for r in s8(b, ZWMS_Z, 192)], 12)
    put8(out, ZWMS_Z, [store(v, DEG, "KFZWMS z") for row in resample(ms, x8, y, x8, new_y) for v in row])
    return out


def past_axis_cells(b):
    old_x, new_x = kfzw_stretched(b)
    past_cols = sum(1 for v in new_x if v > old_x[-1] or v < old_x[0])
    past_rows = 1  # 7000 rpm
    return 16 * 12 - (16 - past_rows) * (12 - past_cols), past_cols


def kfmirl_checked_cells(after):
    """KFMIRL cells (rpm n, torque t) with t reachable on the written KFMIOP at n."""
    z = rows([r * TORQUE_XDF for r in u16(after, IOP_Z, 176)], 11)
    rpm = [r * RPM16 for r in u16(after, IOP_Y, 16)]
    irl_rpm = [r * RPM16 for r in u16(after, IRL_Y, 16)]
    torques = [r * TORQUE_XDF for r in u16(after, IRL_X, 12)]
    assert rpm == irl_rpm, "after the KFMIOP write the two rpm axes are equal"
    assert all(a <= c for row in z for a, c in zip(row, row[1:])), "KFMIOP rows rise with load"
    return sum(1 for row in z for t in torques[1:] if t <= max(row))


def hexs(b, at, n):
    return bytes(b[at:at + n]).hex()


def kotlin_hex(name, text, width=88):
    parts = [text[i:i + width] for i in range(0, len(text), width)]
    body = " +\n".join(f'        "{p}"' for p in parts)
    print(f"    val {name} =\n{body}\n")


def main():
    check_definitions()
    images = {}
    for label, path in BINS.items():
        images[label] = open(path, "rb").read()
    stock = images["stock"]
    shared = [(IOP_X, 22), (IOP_Y, 32), (IOP_Z, 352), (IRL_Y - 4, 4 + 32 + 24 + 384), (ZWOP_Z, 176),
              (ZWOP2_Z, 176), (ZW_Z, 192), (ZW2_Z, 192), (ZWMS_Z, 192), (ZW_X8 - 1, 13), (ZW_Y - 1, 17),
              (MDS_Z, 352), (DZK_Z, 192), (SWKFZK_Z, 192), *((at, n * size) for at, n, size, _ in IN_PERCENT.values())]
    for label, b in images.items():
        for at, n in shared:
            assert b[at:at + n] == stock[at:at + n], (label, hex(at))
        assert has_16bit_load(b) == label.startswith("16-bit"), label
        if has_16bit_load(b):
            assert b[0x10030:0x1004A] == images["16-bit KFZW"][0x10030:0x1004A], label

    tuned = images["16-bit KFZW"]
    after_iop = session(stock)
    assert session(tuned)[IOP_X:IOP_X + 22] == after_iop[IOP_X:IOP_X + 22]
    zw = kfzw_write(session(tuned))
    x, y, z, x_new, y_new, z_new = kfmiop(stock)

    # the screen after the KFMIOP write, from the counts on disk
    x_disk = [r * LOAD_XDF for r in u16(after_iop, IOP_X, 11)]
    z_disk = [r * TORQUE_XDF for r in u16(after_iop, IOP_Z, 176)]
    ceiling = x_disk[-1] / max(z_disk) * 100.0

    if not KOTLIN:
        print(f"rl(3000) = {rlsol(3000):.8f}  rl(2500) = {rlsol(2500):.14f}")
        print("KFMIOP x raw before", u16(stock, IOP_X, 11))
        print("KFMIOP x raw after ", u16(after_iop, IOP_X, 11))
        print("KFMIOP y raw after ", u16(after_iop, IOP_Y, 16))
        print(f"KFMIOP z max written {max(z_disk):.6f} %  ceiling {ceiling:.5f} %")
        print(f"analyzed MAP sensor max {pressure(ceiling):.3f} mbar (rl = ceiling)")
        print(f"analyzed boost max      {pressure(x_disk[-1]):.3f} mbar (rl = top load breakpoint)")
        print("KFZWOP row 0", [v * DEG for v in s8(after_iop, ZWOP_Z, 11)])
        print("KFZWOP row 15", [v * DEG for v in s8(after_iop, ZWOP_Z + 165, 11)])
        print("KFZWOP2 row 0", [v * DEG for v in s8(after_iop, ZWOP2_Z, 11)])
        print("KFMDS row 0 before", [round(v * MDS_SCALE, 5) for v in u16(stock, MDS_Z, 11)])
        print("KFMDS row 0 after ", [round(v * MDS_SCALE, 5) for v in u16(after_iop, MDS_Z, 11)])
        print("KFMIRL cells reachable on the written KFMIOP:", kfmirl_checked_cells(after_iop))
        for label in ("stock", "16-bit KFZW"):
            old, new = kfzw_stretched(images[label])
            cells, cols = past_axis_cells(images[label])
            print(f"KFZW on {label}: new load {[round(v, 4) for v in new]}")
            print(f"  {cols} columns past {old[-1]:.6f}; {cells} of 192 cells past the axes")
        old, new = kfzw_stretched(stock)
        first = next((i, v) for i, v in enumerate(new) if v / LOAD8 > 255)
        print(f"8-bit refusal: first unencodable breakpoint [{first[0]}] = {first[1]!r}, "
              f"raw {first[1] / LOAD8!r}, maximum {255 * LOAD8}")
        print("KFZW x raw 16-bit after", u16(zw, ZW_X16, 12))
        print("KFZW row 0 after", [v * DEG for v in s8(zw, ZW_Z, 12)])
        print("KFZW row 15 after", [v * DEG for v in s8(zw, ZW_Z + 180, 12)])
        print("KFZW2 row 0 after", [v * DEG for v in s8(zw, ZW2_Z, 12)])
        assert zw[ZWMS_Z:ZWMS_Z + 192] == tuned[ZWMS_Z:ZWMS_Z + 192]
        for at in (DZK_Z, SWKFZK_Z):  # #184: on KFZW's 8-bit axes with a new rpm[15] past the old end: held
            assert zw[at:at + 192] == tuned[at:at + 192], hex(at)
        before = session(tuned)
        changed = [i for i in range(len(stock)) if zw[i] != before[i]]
        print(f"KFZW write changes {len(changed)} bytes; y byte 0x{ZW_Y + 15:x}: "
              f"{tuned[ZW_Y + 15]:02x} -> {zw[ZW_Y + 15]:02x}")
        moved = [i for i in range(ZW_X16 - 2, ZW_X16 + 24) if zw[i] != tuned[i]]
        print(f"16-bit KFZW load axis bytes that change: 0x{moved[0]:x}..0x{moved[-1]:x}")
        print("values on a count boundary:", BOUNDARY)
        return

    for label, name, at, n in (
        ("KFMIOP load axis", "IOP_X", IOP_X, 22), ("KFMIOP rpm axis", "IOP_Y", IOP_Y, 32),
        ("KFMIOP z", "IOP_Z", IOP_Z, 352), ("KFZWOP z", "ZWOP_Z", ZWOP_Z, 176),
        ("KFZWOP2 z", "ZWOP2_Z", ZWOP2_Z, 176), ("KFMDS z", "MDS_Z", MDS_Z, 352),
        ("MDNORM", "MDNORM", MDNORM, 1),
        *((name, name, at, n * size) for name, (at, n, size, _) in IN_PERCENT.items()),
    ):
        print(f"    // {label}, stock")
        kotlin_hex(f"{name}_STOCK", hexs(stock, at, n))
        print(f"    // {label}, after the KFMIOP write")
        kotlin_hex(f"{name}_WRITTEN", hexs(after_iop, at, n))
    for label, name, at, n in (
        ("KFMIRL counts, rpm and torque axes", "IRL_HEAD", IRL_Y - 4, 60), ("KFMIRL z, stock", "IRL_Z_STOCK", IRL_Z, 384),
        ("KFZW z, stock", "ZW_Z_STOCK", ZW_Z, 192), ("KFZW2 z, stock", "ZW2_Z_STOCK", ZW2_Z, 192),
        ("KFZWMS z, stock", "ZWMS_Z_STOCK", ZWMS_Z, 192), ("KFDZK z, stock", "DZK_Z_STOCK", DZK_Z, 192),
        ("KFSWKFZK z, stock", "SWKFZK_Z_STOCK", SWKFZK_Z, 192), ("8-bit KFZW load axis behind its count", "ZW_X8_STOCK", ZW_X8 - 1, 13),
        ("KFZW rpm axis behind its count, stock", "ZW_Y_STOCK", ZW_Y - 1, 17),
    ):
        print(f"    // {label}")
        kotlin_hex(name, hexs(stock, at, n))
    for label, name, at, n in (
        ("16-bit KFZW load axis behind its count word, tuned", "ZW_X16_STOCK", ZW_X16 - 2, 26),
    ):
        print(f"    // {label}")
        kotlin_hex(name, hexs(tuned, at, n))
    for label, name, image in (("8-bit", "ZW_X8_STRETCHED", stock), ("16-bit", "ZW_X16_STRETCHED", tuned)):
        print(f"    // the {label} KFZW load axis stretched to KFMIOP's top in the file (before storage)")
        print(f"    val {name} = doubleArrayOf({', '.join(f'{v:.6f}' for v in kfzw_stretched(image)[1])})\n")
    for label, name, at, n in (
        ("16-bit KFZW load axis after the KFZW write", "ZW_X16_WRITTEN", ZW_X16 - 2, 26),
        ("KFZW z after the 16-bit KFZW write", "ZW_Z_WRITTEN", ZW_Z, 192),
        ("KFZW2 z after the 16-bit KFZW write", "ZW2_Z_WRITTEN", ZW2_Z, 192),
    ):
        print(f"    // {label}")
        kotlin_hex(name, hexs(zw, at, n))


if __name__ == "__main__":
    main()
