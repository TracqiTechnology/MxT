"""#161: the ME7 Funktionsrahmen's wdkugd from the 8D0907551M 0002 bytes. No MxT code.

Usage: python3 -I derive_wdkugdn_161.py <8D0907551M-0002.bin> [cases|cams <deg> ...]
         (no argument after the BIN: R1/R2/R3 case table; "cams 2 20": every case at those cam angles)

FR (me7-internal me7/me7-raw.txt):
  l.52965-52966  wdkugd = throttle angle at pspvdk = 0.95
  l.52932-52935  KLAF: normalised outflow curve over pspvdk, 1 below 0.528
  l.52943-52944  rl = ms / umsrln_w, umsrln_w = KUMSRL * nmot
  l.52995-53010  MSNWDK = mshfm / (fpvdk * ftvdk * KLAF(pspu)); fpvdk = pvdk / 1013, ftvdk = sqrt(273 / (tans + 273))
  l.130380-130418 (FUEDK)  KLAF at min(psspvdk, PSPVDKUG); up to wdkugd_w the angle comes from KFWDKMSN; PSPVDKUG = 0.95
At the FR reference state (pvdk 1013 hPa, tans 0 degC) fpvdk = ftvdk = 1:
  rl     = KFURL(cam, n) * (0.95 * 1013 - KFPRG(cam, n))
  msdk   = rl * KUMSRL * n
  msndk  = msdk / KLAF(0.95)
  wdkugd = KFWDKMSN(n, msndk)

Layout: the 551M DAMOS C22mb31g.dam (me7-internal me7/8D0907551M 0002 DAMOS.rar, private, not committed);
file offset = DAMOS address - 0x800000. KLAF: DAMOS l.18652-18658, `$814766`, 501 x u16 / 65536, axis 0.5 .. 1.0
(MLFKMSDK follows at 0x14B50 = 0x14766 + 501 * 2).
"""
import bisect, math, struct, sys

B = open(sys.argv[1], 'rb').read()
u16 = lambda a, n: [struct.unpack_from('<H', B, a + 2 * i)[0] for i in range(n)]


def interp(xs, ys, x):
    if x <= xs[0]: return ys[0]
    if x >= xs[-1]: return ys[-1]
    i = bisect.bisect_right(xs, x) - 1
    return ys[i] + (ys[i + 1] - ys[i]) * (x - xs[i]) / (xs[i + 1] - xs[i])


def bilinear(rows_axis, cols_axis, z, r, c):
    col = [interp(cols_axis, row, c) for row in z]
    return interp(rows_axis, col, r)


WDK_RPM = [40 * b for b in B[0x100A4:0x100A4 + 12]]
WDK_RAW = u16(0x14B56, 12)
assert u16(0x1BD0A, 2) == [6, 10] and u16(0x1BDA6, 2) == [6, 10] and u16(0x1BEC6, 2) == [16, 6]
CAM_PRG_RAW = u16(0x1BD0E, 6); RPM_PRG = [v / 4 for v in u16(0x1BD1A, 10)]
CAM_URL_RAW = u16(0x1BDAA, 6); RPM_URL = [v / 4 for v in u16(0x1BDB6, 10)]
PRG_RAW = u16(0x1BD2E, 60); URL_RAW = u16(0x1BDCA, 60)
KY = [v * 0.1 for v in u16(0x1BECA, 16)]; KX = [v / 4 for v in u16(0x1BEEA, 6)]; KZ_RAW = u16(0x1BEF6, 96)
KUMSRL_RAW = B[0x10D6C]
KLAF_RAW = u16(0x14766, 501)

SCALES = {
    # DAMOS /SPW max / (2^bits - 1)
    # (cam angle axes: 1/512 per count; the XDF writes them as 0.001953)
    'DAMOS': dict(cam=1 / 512, url=0.2999954 / 65535, prg=2559.961 / 65535, kum=0.0019921875 / 255, pct=99.99847 / 65535),
    # 2019 XDF (example/me7/xdf/8D0907551M-20190711.xdf): KFURL 0.000005 (not "2x"), KFPRG 0.039063 (3 of 6 rows),
    # KUMSRL 0.000008, % 0.001526
    'XDF': dict(cam=0.001953, url=0.000005, prg=0.039063, kum=0.000008, pct=0.001526, prg_rows=3),
    # the same XDF as MxT reads it: KFURL is back at the 0.3/65536 it was rounded from
    'XDFURL': dict(cam=0.001953, url=0.3 / 65536, prg=0.039063, kum=0.000008, pct=0.001526, prg_rows=3),
    # 2019 XDF after #192 (the bundled definitions as shipped): KFURL 0.3/65536, KUMSRL 1/128000, cam 1/512, % 100/65536,
    # KFPRG 0.039063 (the plain copy, now all 6 rows); KLAF is read from the BIN
    'XDF192': dict(cam=0.001953125, url=0.00000457763671875, prg=0.0390625, kum=0.0000078125, pct=0.00152587890625, prg_rows=6),
    # 2019 WinOLS KP (example/me7/kp/8D0907551M-20190711.csv): KFURL "5.0E-6" (not the "2x value" 2.5E-6), which MxT
    # reads as the 0.3/65536 it was cut from, KFPRG 0.039063
    # (3 rows, not "1/2 value"), KUMSRL 7.8125E-6, KFWDKMSN 0.001526, WDKUGDN 0.00152587890625 (= DAMOS 100/65536)
    'KP': dict(cam=0.001953, url=0.3 / 65536, prg=0.039063, kum=7.8125e-6, pct=0.001526, pct_out=0.00152587890625, prg_rows=3),
}


def isentropic(r, k=1.4):
    rc = (2 / (k + 1)) ** (k / (k - 1))
    f = lambda x: math.sqrt(2 * k / (k - 1) * (x ** (2 / k) - x ** ((k + 1) / k)))
    return 1.0 if r <= rc else f(r) / f(rc)


def run(scale, klaf, cams):
    s = SCALES[scale]; rows = s.get('prg_rows', 6); pct = s['pct']
    kz = [[KZ_RAW[r * 6 + c] * pct for c in range(6)] for r in range(16)]
    url = [[URL_RAW[r * 10 + c] * s['url'] for c in range(10)] for r in range(6)]
    prg = [[PRG_RAW[r * 10 + c] * s['prg'] for c in range(10)] for r in range(rows)]
    kum = KUMSRL_RAW * s['kum']
    cam_url = [v * s['cam'] for v in CAM_URL_RAW]
    cam_prg = [v * s['cam'] for v in CAM_PRG_RAW[:rows]]
    out = []
    for n, cam in zip(WDK_RPM, cams):
        # a no-log breakpoint (cam None) reads the first cam row of each map
        c_url = cam_url[0] if cam is None else cam
        c_prg = cam_prg[0] if cam is None else cam
        rl = bilinear(cam_url, RPM_URL, url, c_url, n) * (0.95 * 1013 - bilinear(cam_prg, RPM_PRG, prg, c_prg, n))
        m = rl * kum * n / klaf
        w = interp(KY, [interp(KX, row, n) for row in kz], m)
        out.append((n, w, round(w / s.get('pct_out', pct))))
    return out


if __name__ == '__main__':
    kb = KLAF_RAW[450] / 65536; ki = isentropic(0.95)
    print("KLAF(0.95): BIN 0x14766[450] = %d -> %.5f ; isentropic k=1.4 -> %.5f" % (KLAF_RAW[450], kb, ki))
    print("stock WDKUGDN words", WDK_RAW, "rpm", WDK_RPM)
    print("KUMSRL raw %d -> XDF(before #192) %.8f, DAMOS = XDF since #192 %.8f" % (KUMSRL_RAW, KUMSRL_RAW * 0.000008, KUMSRL_RAW * SCALES['DAMOS']['kum']))
    cases = {
        'N1 bundled XDF (#192), KLAF BIN, no logs (cam row 0)  [= Wdkugdn161ReplayTest R1]': ('XDF192', kb, [None] * 12),
        'N3 bundled XDF (#192), KLAF BIN, 4000/5000/6000 at cam 20  [= R3]': ('XDF192', kb, [None] * 9 + [20.0] * 3),
        'N5 bundled XDF (#192), KLAF BIN, 4000 at cam 10 alone  [= R5]': ('XDF192', kb, [None] * 9 + [10.0] + [None] * 2),
        'R1 2019 XDF, no logs (cam row 0), KLAF isentropic': ('XDF', ki, [None] * 12),
        'R2 XDF + KLAF definition, KFURL exact, no logs (cam row 0), KLAF BIN': ('XDFURL', kb, [None] * 12),
        'R3 2019 XDF, 4000/5000/6000 at cam 20, rest row 0, KLAF isentropic': ('XDF', ki, [None] * 9 + [20.0] * 3),
        'R4 2019 XDF, cam 20 everywhere, KLAF isentropic': ('XDF', ki, [20.0] * 12),
        'R5 2019 XDF, 4000 at cam 10 alone (rest row 0), KLAF isentropic': ('XDF', ki, [None] * 9 + [10.0] + [None] * 2),
        'K1 2019 KP, no logs (cam row 0), KLAF isentropic': ('KP', ki, [None] * 12),
        'D1 DAMOS scales, KLAF BIN, cam row 0 (the bundled XDF since #192: N1 must equal it)': ('DAMOS', kb, [None] * 12),
        'D2 DAMOS scales, KLAF BIN, cam 20 all (evidence only)': ('DAMOS', kb, [20.0] * 12),
    }
    for name, (sc, k, c) in cases.items():
        r = run(sc, k, c)
        print(name)
        print('  shown', ' '.join(f"{w:.2f}" for _, w, _ in r))
        print('  pct  ', [round(w, 4) for _, w, _ in r])
        print('  words', ' '.join(str(wd) for *_, wd in r))
    print("isentropic psi:", {r: round(isentropic(r), 5) for r in (0.5, 0.528, 0.6, 0.9, 0.95, 0.99)})
