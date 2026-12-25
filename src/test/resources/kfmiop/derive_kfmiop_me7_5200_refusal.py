#!/usr/bin/env python3
"""Offline derivation of the ME7 551M KFMIOP cells that a 5200 mbar target
boost pushes above the encodable maximum (bug #15 follow-up: refuse, do not
clamp).

Independent of MxT: it reads the XDF text and the stock BIN bytes itself and
applies the same documented relations as derive_kfmiop_5200_refusal.py (rlsol
and the KFMIOP rescale; see that file for the constants).

Inputs (committed example data):
  8D0907551M-20190711.xdf (no BASEOFFSET), all 16-bit LSB first:
    x (load)   0x162E8, 11 points, 0.023438 * X
    y (rpm)    0x12B04, 16 points, 0.25 * X
    z (torque) 0x16186, 16 x 11,   0.001526 * X
  8D0907551M-0002.bin
  Screen inputs: MAP sensor max 2550 mbar (the value the MBox profile fills
  in), and for comparison 5200 mbar; boost pressure max 5200 mbar (typed).

Encodable maximum of a 16-bit unsigned cell: 65535 * 0.001526 = 100.006410 %.

Usage: python3 derive_kfmiop_me7_5200_refusal.py [repo root]
"""
import re
import struct
import sys

ROOT = sys.argv[1] if len(sys.argv) > 1 else "."
XDF = f"{ROOT}/example/me7/xdf/8D0907551M-20190711.xdf"
BIN = f"{ROOT}/example/me7/bin/8D0907551M-0002.bin"
BOOST_MAX_MBAR = 5200.0
Z_MAX = 65535 * 0.001526

xdf = open(XDF, encoding="latin-1").read()
assert "<BASEOFFSET" not in xdf
tables = re.findall(r"<XDFTABLE.*?</XDFTABLE>", xdf, re.S)
kfmiop = next(t for t in tables if "<title>KFMIOP</title>" in t)
data = open(BIN, "rb").read()


def read(axis_id, count):
    block = re.search(rf'<XDFAXIS id="{axis_id}".*?</XDFAXIS>', kfmiop, re.S).group(0)
    address = int(re.search(r'mmedaddress="(0x[0-9A-Fa-f]+)"', block).group(1), 16)
    assert 'mmedelementsizebits="16"' in block and 'mmedtypeflags="0x02"' in block
    lsb = float(re.search(r'equation="([0-9.]+) \* X"', block).group(1))
    return address, [w * lsb for w in struct.unpack_from(f"<{count}H", data, address)]


x_address, x = read("x", 11)
y_address, y = read("y", 16)
z_address, flat = read("z", 16 * 11)
assert (x_address, y_address, z_address) == (0x162E8, 0x12B04, 0x16186)
z = [flat[r * 11:(r + 1) * 11] for r in range(16)]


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


for map_max in (2550.0, 5200.0):
    map_load, boost_load = rlsol(map_max), rlsol(BOOST_MAX_MBAR)
    ceiling_old = x[-1] / max(max(row) for row in z) * 100.0
    x_new = [x[0] + (v - x[0]) / (x[-1] - x[0]) * (boost_load - x[0]) for v in x]
    z_new = [[z[r][c] * ceiling_old / map_load * (1.0 if x[c] == 0 else x_new[c] / x[c])
              for c in range(11)] for r in range(16)]
    over = [(y[r], x_new[c], z_new[r][c]) for r in range(16) for c in range(11) if z_new[r][c] > Z_MAX]
    print(f"MAP {map_max:.0f} / boost {BOOST_MAX_MBAR:.0f}: rl = {map_load:.4f} / {boost_load:.4f} %")
    print(f"  encodable maximum = {Z_MAX:.6f} %, peak = {max(max(row) for row in z_new):.6f} %")
    print(f"  {len(over)} cell(s) above the maximum:")
    for rpm, load, value in over:
        print(f"    rpm {rpm:g}  load {load:.4f} %  torque {value:.6f} %")
