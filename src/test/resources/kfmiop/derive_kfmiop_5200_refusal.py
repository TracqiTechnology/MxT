#!/usr/bin/env python3
"""Offline derivation of the 404E KFMIOP cells that a 5200 mbar target boost
pushes above the encodable maximum (bug #15 follow-up: refuse, do not clamp).

Independent of MxT: it reads the XDF text and the stock BIN bytes itself and
applies the documented relations. No MxT code is executed.

Inputs (private 404E data, installed by `./gradlew installPrivateTestData`):
  KFMIOP "Opt eng tq", BASEOFFSET 0x980000 subtract, all 16-bit LSB first:
    x (load)   raw 0x9CFCDE, 14 points, X*0.0234375
    y (rpm)    raw 0x9CFCBE, 16 points, X*0.25
    z (torque) raw 0x9CFCFA, 16 x 14,   X*0.00152587890625
  Screen inputs: desired MAP sensor max 3500 mbar (the value the MED17 RS3
  profile fills in) and desired boost pressure max 5200 mbar (typed).

Relations:
  pressure -> load, rlsol (BGSRM, documented in documentation/me7-calibration-guide.md
  and the Funktionsrahmen):
      plsol = (rl/fupsrl + pirg) / FPBRKDS / VPSSPLS   (me7-raw.txt l.54322,
      l.130334-130337, l.130343; rfagr = psagr/ps is external EGR, 0 here), so
      rl = (ps*VPSSPLS*FPBRKDS - pirg) * fupsrl
      pirg = pu/1013 * KFPRG,  fupsrl = KFURL * ftbr,
      ftbr = 273/(evtmod+273) * (tans+673.425)/731.334,
      evtmod = tans + (tmot-tans)*KFFWTBR
  with pu = 1030 mbar, tans = 0, tmot = 96, KFURL = 0.106, KFPRG = 70,
  FPBRKDS = 1.016, VPSSPLS = 1 (KFVPDKSD/E with the throttle open, #299), KFFWTBR = 0.02, psagr = 0 (no external EGR).

  KFMIOP rescale (calibration guide, "KFMIOP (Load/Fill to Torque)"): torque is
  load normalised to the maximum load the MAP sensor can see.
      ceiling_old = x_old[last] / max(z) * 100        (the stock denominator)
      x_new       = x_old stretched linearly, first point kept, last = rl(boost max)
      z_new[i][j] = z[i][j] * ceiling_old / rl(MAP max) * x_new[j] / x_old[j]
  (renormalise to the new sensor ceiling; torque scales with the column's load).

  Encodable maximum of a 16-bit unsigned cell: 65535 * 100 / 65536 = 99.998474 %.

Usage: python3 derive_kfmiop_5200_refusal.py [repo root]
"""
import re
import struct
import sys

ROOT = sys.argv[1] if len(sys.argv) > 1 else "."
XDF = f"{ROOT}/example/med17/404E/404E_normal.xdf"
BIN = f"{ROOT}/example/med17/404E/MED17_1_62_STOCK.bin"
MAP_MAX_MBAR, BOOST_MAX_MBAR = 3500.0, 5200.0
Z_LSB = 100.0 / 65536.0
Z_MAX = 65535 * Z_LSB

xdf = open(XDF, encoding="latin-1").read()
base = int(re.search(r'<BASEOFFSET offset="(\d+)" subtract="1"', xdf).group(1))
assert base == 0x980000
tables = re.findall(r"<XDFTABLE.*?</XDFTABLE>", xdf, re.S)
kfmiop = next(t for t in tables if "<title>Opt eng tq</title>" in t)


def axis_block(table, axis_id):
    return re.search(rf'<XDFAXIS id="{axis_id}".*?</XDFAXIS>', table, re.S).group(0)


def linked(table, axis_id):
    uid = re.search(r'linkobjid="(0x[0-9A-Fa-f]+)"', axis_block(table, axis_id)).group(1)
    return next(t for t in tables if t.startswith(f'<XDFTABLE uniqueid="{uid}"'))


def read(block, count):
    address = int(re.search(r'mmedaddress="(0x[0-9A-Fa-f]+)"', block).group(1), 16)
    assert 'mmedelementsizebits="16"' in block and 'mmedtypeflags="0x02"' in block
    lsb = float(re.search(r'equation="X\*([0-9.]+)', block).group(1))
    data = open(BIN, "rb").read()
    return address, [w * lsb for w in struct.unpack_from(f"<{count}H", data, address - base)]


_, x = read(axis_block(linked(kfmiop, "x"), "z"), 14)
_, y = read(axis_block(linked(kfmiop, "y"), "z"), 16)
z_address, flat = read(axis_block(kfmiop, "z"), 16 * 14)
assert z_address == 0x9CFCFA
z = [flat[r * 14:(r + 1) * 14] for r in range(16)]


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


map_load, boost_load = rlsol(MAP_MAX_MBAR), rlsol(BOOST_MAX_MBAR)
ceiling_old = x[-1] / max(max(row) for row in z) * 100.0
x_new = [x[0] + (v - x[0]) / (x[-1] - x[0]) * (boost_load - x[0]) for v in x]
z_new = [[z[r][c] * ceiling_old / map_load * (1.0 if x[c] == 0 else x_new[c] / x[c])
          for c in range(14)] for r in range(16)]

print(f"rl({MAP_MAX_MBAR:.0f}) = {map_load:.4f} %   rl({BOOST_MAX_MBAR:.0f}) = {boost_load:.4f} %")
print(f"stock load ceiling = {ceiling_old:.4f} %   stock x = {x[0]:.3f} .. {x[-1]:.3f} %")
print(f"encodable maximum = {Z_MAX:.6f} %")
over = [(y[r], x_new[c], z_new[r][c]) for r in range(16) for c in range(14) if z_new[r][c] > Z_MAX]
print(f"{len(over)} cell(s) above the maximum:")
for rpm, load, value in over:
    print(f"  rpm {rpm:g}  load {load:.4f} %  torque {value:.6f} %")
print("largest torque below the maximum:",
      f"{max(v for row in z_new for v in row if v <= Z_MAX):.6f}")
