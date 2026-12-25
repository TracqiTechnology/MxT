#!/usr/bin/env python3
"""Offline derivation of every literal TunerSession404eTest asserts: the tuner's
KFLMIOP -> KFLMIRL -> KFZW session on MED17 404x.

Independent of MxT: reads the XDF text and the BIN bytes itself and applies the
documented relations. No MxT code is executed.

Inputs (private 404x data, installed by `./gradlew installPrivateTestData`):
  BASEOFFSET 9961472 subtract: file offset = address - 0x980000.
  KFLMIOP "Opt eng tq", KFLMIRL "Tgt filling", KFZW "Ignition GDI ex cam
  control/std valve lift (MAIN) Gasoline 0" (404H/404L carry no "(MAIN)
  Gasoline 0" title: "Ignition GDI ex cam control/std valve lift",
  IgCtl_agGDIout_GM[0]). Addresses and equations are read from each XDF below
  and asserted against the literals the test carries.

Session typed on screen: MAP sensor max = boost max = 5200 mbar; KFLMIOP rpm
breakpoint [15] -> 9000; KFZW load breakpoint [15] -> 475, rpm [19] -> 9000.

Relations:
  pressure -> load, rlsol (BGSRM, documentation/me7-calibration-guide.md and the
  Funktionsrahmen), pu = 1030 mbar, tans = 0, tmot = 96, KFURL = 0.106,
  KFPRG = 70, FPBRKDS = 1.016, VPSSPLS = 1 (KFVPDKSD/E with the throttle open, #299), KFFWTBR = 0.02, no external EGR (psagr = 0), me7-raw.txt l.54322, l.130334-130337, l.130343:
      plsol = (rl/fupsrl + pirg)/FPBRKDS/VPSSPLS, so rl = (ps*VPSSPLS*FPBRKDS - pirg)*fupsrl
  load -> pressure: the same relation solved for ps by bisection.

  KFLMIOP rescale (calibration guide, "KFMIOP (Load/Fill to Torque)"):
      ceiling_old = x_old[last] / max(z) * 100
      x_new       = x_old stretched linearly, first point kept, last = rl(boost)
      z_new[i][j] = z[i][j] * ceiling_old / rl(MAP) * x_new[j] / x_old[j]
  RPM breakpoint [15] -> 9000 is past the old end: the row is held (clamp).

  Encodable maximum of a 16-bit unsigned torque cell: 65535 * 100 / 65536 =
  99.998474 %. A cell at most one count (100/65536) above it is written as the
  maximum, raw 0xFFFF; a cell further above it makes the write refused.

  Storing a value: a value between two counts keeps the count toward zero
  (BinWriterRoundTripRulesTest "values between two steps still truncate"; for
  negative signed values the same truncation toward zero, as
  support/SharedAxisResampleOracle records). A value within 1e-6 count of a
  whole count is that count; such cells are flagged and the test allows +-1.

  KFZW (D2): load direction = linear from the last two stock columns, floored at
  -13.5 deg (the KFZW screen's rule); rpm direction = the edge row held.

Usage: python3 derive_tuner_session.py [repo root] [--kotlin | --pairs]
"""
import hashlib
import math
import re
import struct
import sys

ROOT = next((a for a in sys.argv[1:] if not a.startswith("--")), ".")
Z_LSB = 100.0 / 65536.0
Z_MAX = 65535 * Z_LSB
LOAD_CNT = 0.0234375
MAIN = "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0"
PLAIN = "Ignition GDI ex cam control/std valve lift"

VARIANTS = {
    "404A": MAIN, "404E": MAIN, "404G": MAIN, "404H": PLAIN, "404J": MAIN, "404L": PLAIN,
}
TUNES = {
    "404A": ["stage-2-850cc", "stage-2-980cc", "stage-2x-980cc"],
    "404E": ["stage-1", "stage-2", "stage-2-850cc", "stage-2-980cc", "stage-2x-850cc",
             "stage-2x-980cc", "stage-3-alpha", "stage-4-alpha"],
    "404G": [],
    "404H": ["stage-2x-980cc"],
    "404J": ["stage-2-980cc", "stage-2x-980cc"],
    "404L": ["stage-2", "stage-2x-980cc"],
}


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


class Xdf:
    def __init__(self, variant):
        self.text = open(f"{ROOT}/example/med17/{variant}/{variant}_normal.xdf", encoding="latin-1").read()
        assert re.search(r'<BASEOFFSET offset="9961472" subtract="1"', self.text)
        self.base = 9961472
        self.tables = re.findall(r"<XDFTABLE.*?</XDFTABLE>", self.text, re.S)
        self.by_uid = {re.search(r'uniqueid="(0x[0-9A-Fa-f]+)"', t).group(1): t for t in self.tables}

    @staticmethod
    def title(t):
        return re.search(r"<title>(.*?)</title>", t, re.S).group(1)

    def table(self, title):
        found = [t for t in self.tables if self.title(t) == title]
        assert len(found) == 1, (title, len(found))
        return found[0]

    def axis(self, table, axis_id):
        """(address, rows, cols, bits, signed, equation) of an axis, following a link to its view table."""
        block = re.search(rf'<XDFAXIS id="{axis_id}".*?</XDFAXIS>', table, re.S).group(0)
        link = re.search(r'linkobjid="(0x[0-9A-Fa-f]+)"', block)
        if link:
            block = re.search(r'<XDFAXIS id="z".*?</XDFAXIS>', self.by_uid[link.group(1)], re.S).group(0)
        data = dict(re.findall(r'(mmed\w+)="([^"]*)"', re.search(r"<EMBEDDEDDATA[^>]*>", block).group(0)))
        flags = int(data["mmedtypeflags"], 16)
        bits = int(data["mmedelementsizebits"])
        assert bits == 8 or flags & 0x02, "16-bit data is LSB first here"
        eq = re.search(r'equation="X\*([0-9.]+)-0\.0"', block) or re.search(r'equation="X\*([0-9.]+)"', block)
        return (int(data["mmedaddress"], 16), int(data.get("mmedrowcount", 1)), int(data.get("mmedcolcount", 1)),
                bits, bool(flags & 0x01), float(eq.group(1)))


class Region:
    """One contiguous run of raw numbers in the BIN."""

    def __init__(self, xdf, axis, count):
        address, _, _, self.bits, self.signed, self.scale = axis
        self.address, self.at, self.count = address, address - xdf.base, count
        self.code = {(8, False): "B", (8, True): "b", (16, False): "H", (16, True): "h"}[(self.bits, self.signed)]

    def raw(self, image):
        return list(struct.unpack_from(f"<{self.count}{self.code}", image, self.at))

    def values(self, image):
        return [r * self.scale for r in self.raw(image)]

    def pack(self, image, raws):
        struct.pack_into(f"<{self.count}{self.code}", image, self.at, *raws)


def store(value, scale):
    """(count the BIN keeps, whether the value sits within 1e-6 count of a whole count)."""
    u = value / scale
    near = round(u)
    if abs(u - near) <= 1e-6:
        return near, True
    return math.trunc(u), False


class Layout:
    def __init__(self, variant):
        xdf = Xdf(variant)
        self.xdf, self.variant = xdf, variant

        def grid(title, rows, cols):
            t = xdf.table(title)
            z, x, y = xdf.axis(t, "z"), xdf.axis(t, "x"), xdf.axis(t, "y")
            assert (z[1], z[2]) == (rows, cols), (title, z)
            return Region(xdf, z, rows * cols), Region(xdf, x, cols), Region(xdf, y, rows)

        self.iop = grid("Opt eng tq", 16, 14)
        self.irl = grid("Tgt filling", 16, 14)
        self.zw_title = VARIANTS[variant]
        self.zw = grid(self.zw_title, 20, 16)
        assert self.iop[0].scale == 0.00152587890625 and self.irl[1].scale == 0.00152587890625
        assert self.zw[0].scale == 0.75 and self.zw[0].signed

    def sharers(self, axis):
        """Titles + z addresses of the tables (other than views of the storage itself) with an axis there."""
        found = []
        for t in self.xdf.tables:
            z = self.xdf_z_address(t)
            if z == axis.address:
                continue
            for i in "xy":
                block = re.search(rf'<XDFAXIS id="{i}".*?</XDFAXIS>', t, re.S).group(0)
                link = re.search(r'linkobjid="(0x[0-9A-Fa-f]+)"', block)
                if link:
                    block = re.search(r'<XDFAXIS id="z".*?</XDFAXIS>', self.xdf.by_uid[link.group(1)], re.S).group(0)
                data = re.search(r'mmedaddress="(0x[0-9A-Fa-f]+)"', block)
                if data and int(data.group(1), 16) == axis.address:
                    found.append((self.xdf.title(t), z))
                    break
        return found

    @staticmethod
    def xdf_z_address(t):
        block = re.search(r'<XDFAXIS id="z".*?</XDFAXIS>', t, re.S).group(0)
        data = re.search(r'mmedaddress="(0x[0-9A-Fa-f]+)"', block)
        return int(data.group(1), 16) if data else None


def rows_of(flat, cols):
    return [flat[r:r + cols] for r in range(0, len(flat), cols)]


def kfmiop(layout, image, map_mbar=5200.0, boost_mbar=5200.0):
    z_r, x_r, y_r = layout.iop
    z, x, y = rows_of(z_r.values(image), 14), x_r.values(image), y_r.values(image)
    rl_map, rl_boost = rlsol(map_mbar), rlsol(boost_mbar)
    ceiling = x[-1] / max(max(row) for row in z) * 100.0
    x_new = [x[0] + (v - x[0]) / (x[-1] - x[0]) * (rl_boost - x[0]) for v in x]
    z_new = [[z[r][c] * ceiling / rl_map * (1.0 if x[c] == 0 else x_new[c] / x[c]) for c in range(14)]
             for r in range(16)]
    one_over = [(r, c) for r in range(16) for c in range(14) if Z_MAX < z_new[r][c] <= Z_MAX + Z_LSB + 1e-9]
    far_over = [(r, c) for r in range(16) for c in range(14) if z_new[r][c] > Z_MAX + Z_LSB + 1e-9]
    y_new = y[:15] + [9000.0]
    return dict(x=x_new, y=y_new, z=z_new, one_over=one_over, far_over=far_over, rl_boost=rl_boost)


def written_kfmiop(layout, image):
    """The BIN after the KFLMIOP write, and the raw offsets the derivation cannot pin (+-1 count)."""
    z_r, x_r, y_r = layout.iop
    k = kfmiop(layout, image)
    assert not k["far_over"]
    out = bytearray(image)
    loose = []
    x_raw = [store(v, x_r.scale) for v in k["x"]]
    x_r.pack(out, [v for v, _ in x_raw])
    loose += [x_r.at + 2 * i for i, (_, edge) in enumerate(x_raw) if edge and k["x"][i] != 0 and i != 0]
    y_r.pack(out, [store(v, y_r.scale)[0] for v in k["y"]])
    raws = []
    for r in range(16):
        for c in range(14):
            if (r, c) in k["one_over"]:
                raws.append(0xFFFF)
                continue
            count, edge = store(k["z"][r][c], z_r.scale)
            if edge and k["z"][r][c] != 0:
                loose.append(z_r.at + 2 * (14 * r + c))
            raws.append(count)
    z_r.pack(out, raws)
    return bytes(out), loose, k


def written_kfzw(layout, image):
    z_r, x_r, y_r = layout.zw
    z, x, y = rows_of(z_r.values(image), 16), x_r.values(image), y_r.values(image)
    assert y[19] < 9000 and x[15] < 475
    floored = [(r, c) for r in range(20) for c in range(15) if z[r][c] < -13.5]
    out = bytearray(image)
    x_raw = x_r.raw(image)
    x_raw[15] = store(475.0, x_r.scale)[0]
    x_r.pack(out, x_raw)
    y_raw = y_r.raw(image)
    y_raw[19] = store(9000.0, y_r.scale)[0]
    y_r.pack(out, y_raw)
    z_raw = z_r.raw(image)
    column = []
    for r in range(20):
        value = z[r][15] + (z[r][15] - z[r][14]) * (475.0 - x[15]) / (x[15] - x[14])
        count, edge = store(max(value, -13.5), z_r.scale)
        z_raw[16 * r + 15] = count
        column.append((value, count, edge))
    for r, c in floored:
        z_raw[16 * r + c] = -18
    z_r.pack(out, z_raw)
    return bytes(out), column, floored


def diff(a, b):
    return [i for i in range(len(a)) if a[i] != b[i]]


def bins():
    for variant in VARIANTS:
        stock = "MED17_1_62_8S0907404L__0001_STOCK.bin" if variant == "404L" else "MED17_1_62_STOCK.bin"
        yield variant, "stock", f"{ROOT}/example/med17/{variant}/{stock}"
        for tune in TUNES[variant]:
            yield variant, tune, f"{ROOT}/example/med17/{variant}/ots/ots-{tune}.bin"


def num(v):
    return f"{v:g}"


def report():
    print(f"rl(5200) = {rlsol(5200):.6f} %   rl(5300) = {rlsol(5300):.6f} %   "
          f"top cell at 5200/5300 = {100 * rlsol(5300) / rlsol(5200):.3f} %   encodable max = {Z_MAX:.9f} %")
    layouts = {v: Layout(v) for v in VARIANTS}
    for v, l in layouts.items():
        print(f"\n== {v}  KFZW '{l.zw_title}'")
        for name, grid in (("KFLMIOP", l.iop), ("KFLMIRL", l.irl), ("KFZW", l.zw)):
            print(f"  {name}: " + "  ".join(f"{n} 0x{r.address:X} (file 0x{r.at:X})" for n, r in zip("zxy", grid)))
        own = {grid[0].address for grid in (l.iop, l.irl, l.zw)}
        for name, grid in (("KFLMIOP", l.iop), ("KFLMIRL", l.irl), ("KFZW", l.zw)):
            for axis_name, axis in (("x", grid[1]), ("y", grid[2])):
                found = l.sharers(axis)
                others = [f for f in found if f[1] != grid[0].address]
                print(f"  sharers of {name} {axis_name} 0x{axis.address:X}: {len(found)} tables incl. itself, "
                      f"{len(others)} others")
    for variant, label, path in bins():
        image = open(path, "rb").read()
        l = layouts[variant]
        k = kfmiop(l, image)
        over = kfmiop(l, image, boost_mbar=5300.0)
        z_r, x_r, y_r = l.iop
        print(f"\n== {variant} {label}")
        print(f"  KFLMIOP x raw {x_r.raw(image)}")
        print(f"  KFLMIOP y raw {y_r.raw(image)}")
        print(f"  5200/5200: one-count-over cells {len(k['one_over'])} {k['one_over'][:20]}  "
              f"further over {len(k['far_over'])}")
        print(f"  5200/5300: further over {len(over['far_over'])}  one-count-over {len(over['one_over'])}")
        print(f"  5200/5300: cells over (rpm, load %, torque %) "
              f"{[(num(y_r.values(image)[r]), round(over['x'][c], 1), round(over['z'][r][c], 3)) for r, c in over['far_over']]}")
        irl_y = l.irl[2].values(image)
        zx, zy = l.zw[1].raw(image), l.zw[2].raw(image)
        print(f"  KFLMIRL y {[num(v) for v in irl_y]}")
        print(f"  KFLMIRL x {[round(v, 3) for v in l.irl[1].values(image)]}")
        print(f"  KFZW x raw {zx}")
        print(f"  KFZW y raw {zy}")
        _, column, floored = written_kfzw(l, image)
        print(f"  KFZW col15 counts {[c for _, c, _ in column]}")
        print(f"  KFZW col15 values {[round(v, 4) for v, _, _ in column]}")
        print(f"  KFZW col15 on a count boundary {[r for r, (_, _, e) in enumerate(column) if e]}")
        print(f"  KFZW stock cells below -13.5 in columns 0..14: {floored}")


def sharer_entries(layout):
    """The KFZW write dialog's list: every other map with an axis on KFZW's x or y storage, one entry per
    map; a title that names more than one such map is listed per map with the file offset of its z."""
    entries = {}
    for axis in (layout.zw[1], layout.zw[2]):
        for title, z in layout.sharers(axis):
            if z != layout.zw[0].address:
                entries.setdefault(title, set()).add(z)
    listed = []
    for title, zs in entries.items():
        listed += [f"{title} (z 0x{z - layout.xdf.base:x})" for z in sorted(zs)] if len(zs) > 1 else [title]
    return sorted(listed)


def regions_sha(grid, image):
    z, x, y = grid
    blob = b"".join(bytes(image[r.at:r.at + r.count * r.bits // 8]) for r in (x, y, z))
    return hashlib.sha256(blob).hexdigest()


def pairs():
    """Per BIN pair: what the full-scope session asserts."""
    layouts = {v: Layout(v) for v in VARIANTS}
    for v, l in layouts.items():
        entries = sharer_entries(l)
        print(f"sharers {v}: {len(entries)} entries sha256 "
              f"{hashlib.sha256(chr(10).join(entries).encode()).hexdigest()}")
    for variant, label, path in bins():
        l = layouts[variant]
        image = open(path, "rb").read()
        after, loose, k = written_kfmiop(l, image)
        assert not loose
        _, column, floored = written_kfzw(l, image)
        assert not floored
        rows = [r for r, _ in k["one_over"]]
        assert all(c == 13 for _, c in k["one_over"])
        print(f'{variant} {label}: rows {rows}')
        print(f'    iopBefore {regions_sha(l.iop, image)}')
        print(f'    iopAfter  {regions_sha(l.iop, after)}')
        print(f'    zwCol15   {[c for _, c, _ in column]}')


def kotlin():
    """The literals TunerSession404e.kt carries."""
    def ints(values, per=14, indent="            "):
        return ",\n".join(indent + ", ".join(str(v) for v in values[i:i + per]) for i in range(0, len(values), per))

    for label, rel in (("stock", "MED17_1_62_STOCK.bin"), ("stage-1", "ots/ots-stage-1.bin")):
        l = Layout("404E")
        image = open(f"{ROOT}/example/med17/404E/{rel}", "rb").read()
        after, loose, k = written_kfmiop(l, image)
        z_r, x_r, y_r = l.iop
        print(f"// 404E {label}")
        print(f"iopXBefore = {x_r.raw(image)}")
        print(f"iopYBefore = {y_r.raw(image)}")
        print(f"iopZBefore =\n{ints(z_r.raw(image))}")
        print(f"iopXAfter = {x_r.raw(after)}")
        print(f"iopYAfter = {y_r.raw(after)}")
        print(f"iopZAfter =\n{ints(z_r.raw(after))}")
        print(f"loose = {[hex(a) for a in loose]}")
        print(f"oneOver = {k['one_over']}")
        print(f"changed bytes by KFLMIOP write: {len(diff(image, after))}")
        zw_z, zw_x, zw_y = l.zw
        zw_after, column, floored = written_kfzw(l, image)
        print(f"zwXBefore = {zw_x.raw(image)}")
        print(f"zwYBefore = {zw_y.raw(image)}")
        print(f"zwZ14 = {[zw_z.raw(image)[16 * r + 14] for r in range(20)]}")
        print(f"zwZ15 = {[zw_z.raw(image)[16 * r + 15] for r in range(20)]}")
        print(f"zwZ15After = {[c for _, c, _ in column]}")
        print(f"zw row 19 = {zw_z.raw(image)[16 * 19:16 * 20]}")
        # Analyzed fields and the boost table, from the raws on disk after the write.
        x = x_r.values(after)
        z = z_r.values(after)
        ceiling = x[-1] / max(z) * 100.0
        peak = max(pressure(v / 100.0 * ceiling) for v in z)
        print(f"on disk: x top {x[-1]:.7f}  z max {max(z):.7f}  ceiling {ceiling:.5f}  "
              f"analyzed {pressure(ceiling):.3f} mbar  boost peak {peak:.3f} mbar")
    # KFZW sharer list: titles, with the z address only where a title names more than one map.
    listed = sharer_entries(Layout("404E"))
    print(f"{len(listed)} entries")
    for e in listed:
        print(f'            "{e}",')


if __name__ == "__main__":
    if "--pairs" in sys.argv:
        pairs()
    elif "--kotlin" in sys.argv:
        kotlin()
    else:
        report()
