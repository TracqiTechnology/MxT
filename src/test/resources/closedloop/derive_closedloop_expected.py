#!/usr/bin/env python3
"""Offline derivation of expected closed-loop MLHFM corrections.

Independent reimplementation of the documented closed-loop algorithm
(documentation/me7-calibration-guide.md "Closed Loop MLHFM"), with the
correction error computed as the PRODUCT deviation (stft*ltft - 1) per the
MED17 Funktionsrahmen (fr_w and fra_w are multiplicative factors on fuel
mass, FR lines 1385814-1385815 and 1385868-1385869 at commit 40cf885).
Also computes the sum variant ((stft-1)+(ltft-1)) that MxT used before the
fix, to document the red/green delta. No MxT code is executed.

Documented algorithm:
  error = (combined trim deviation) * logged_voltage / nearest_MLHFM_voltage
  bins with <= 5 samples: no correction
  total correction per bin = average of mean and mode(s) of the errors
  5-point moving average smoothing (interior points only)
  corrected_kg/h = stock_kg/h * (1 + total_correction), floored at 0
"""
import csv, math, os, re, struct, sys
from collections import Counter

ROOT = sys.argv[1] if len(sys.argv) > 1 else "."
XDF = f"{ROOT}/example/me7/xdf/8D0907551M-20190711.xdf"
BIN = f"{ROOT}/example/me7/bin/8D0907551M-0002.bin"
LOGS = [f"{ROOT}/example/me7/logs/me7/log_typical_20190105_094614.csv",
        f"{ROOT}/example/me7/logs/me7/log_typical_20190120_150427.csv"]

MIN_TPS, MIN_RPM, MAX_DT = 0.0, 0.0, 1000.0  # values typed into the filter dialog

# ---- decode stock MLHFM (kg/h table) straight from XDF text + BIN bytes ----
xdf = open(XDF, encoding="iso-8859-1").read()
# kg/h table: title MLHFM, description without "(g/sec)"
# The real wiring (BinParser.mergeDefinitions) dedupes same-named tables and keeps
# the first after XdfParser's sort — the g/sec MLHFM. Same bytes at 0x14254,
# equation 0.027778 * X g/s.
m = re.search(r"<title>MLHFM</title>\s*<description>Linearization of MAF voltage \(g/sec\)</description>(.*?)</XDFTABLE>", xdf, re.S)
blk = m.group(1)
yblk = re.search(r'<XDFAXIS id="y".*?</XDFAXIS>', blk, re.S).group(0)
labels = [float(v) for _, v in sorted(
    ((int(i), v) for i, v in re.findall(r'<LABEL index="(\d+)" value="([^"]+)"', yblk)))]
zblk = re.search(r'<XDFAXIS id="z">.*', blk, re.S).group(0)
zaddr = int(re.search(r'mmedaddress="0x([0-9A-Fa-f]+)"', zblk).group(1), 16)
assert 'mmedelementsizebits="16"' in zblk and "0.027778 * X" in zblk
binb = open(BIN, "rb").read()
words = struct.unpack_from(f"<{len(labels)}H", binb, zaddr)
LSB = 0.027778
stock = [w * LSB for w in words]
print(f"MLHFM kg/h: z addr=0x{zaddr:X}, {len(labels)} bins, LSB=0.027778 g/s")
print(f"stock[200..203] = {stock[200:204]}")

def parse_log(path):
    rows = []
    with open(path, newline="", encoding="latin-1") as f:
        rdr = csv.reader(f)
        idx = {}
        names = ["nmot", "fr_w", "fra_w", "uhfm_w", "wdkba", "B_lr", "rl_w", "TIME"]
        found = False
        for rec in rdr:
            if not found:
                for i, cell in enumerate(rec):
                    t = cell.strip()
                    if t in names:
                        idx[t] = i
                if len(idx) == len(names):
                    found = True
                continue
            try:
                rows.append(tuple(float(rec[idx[n]]) for n in
                                  ("TIME", "nmot", "fr_w", "fra_w", "uhfm_w", "wdkba", "B_lr")))
            except (ValueError, IndexError):
                pass
    return rows

def insert_index(sorted_vals, v):
    import bisect
    i = bisect.bisect_left(sorted_vals, v)
    i = min(i, len(sorted_vals) - 1)
    if i > 0:
        a, b = sorted_vals[i - 1], sorted_vals[i]
        p = a if a == b else (v - a) / (b - a)
        if p < 0.50:
            i -= 1
    return i

def pipeline(rows, product):
    n = len(labels)
    per_bin = [[] for _ in range(n)]
    t = [r[0] for r in rows]; v = [r[4] for r in rows]
    for i in range(len(rows) - 1):
        dt = abs((v[i + 1] - v[i]) / (t[i + 1] - t[i]))
        _, rpm, fr, fra, volt, tps, blr = rows[i + 1]
        if blr == 1.0 and tps > MIN_TPS and rpm > MIN_RPM and dt < MAX_DT:
            k = insert_index(labels, volt)
            scale = volt / labels[k]
            err = (fr * fra - 1.0) * scale if product else ((fr - 1.0) + (fra - 1.0)) * scale
            per_bin[k].append(err)
    corr = []
    counts = []
    for k in range(n):
        vals = per_bin[k]
        counts.append(len(vals))
        if len(vals) > 5:
            mean = math.fsum(vals) / len(vals)
            c = Counter(vals)
            mx = max(c.values())
            modes = [x for x in c if c[x] == mx]
            corr.append((mean + math.fsum(modes)) / (1 + len(modes)))
        else:
            corr.append(0.0)
    pre = corr[:]
    for i in range(len(pre)):
        if 2 < i < len(pre) - 2:
            corr[i] = math.fsum(pre[i - 2:i + 3]) / 5.0
    corrected = [max(0.0, stock[k] * (1 + corr[k])) for k in range(n)]
    return corrected, counts, corr

def disp(x):  # DecimalFormat("#.##"): HALF_EVEN, strip trailing zeros
    from decimal import Decimal, ROUND_HALF_EVEN
    d = Decimal(repr(x)).quantize(Decimal("0.01"), rounding=ROUND_HALF_EVEN)
    s = format(d.normalize(), "f")
    return s

def closed_loop_report():
  for log in LOGS:
    rows = parse_log(log)
    cl = [(r[2], r[3]) for i, r in enumerate(rows) if r[6] == 1.0]
    frs = [a for a, _ in cl]; fras = [b for _, b in cl]
    print(f"\n== {log.split('/')[-1]}: {len(rows)} rows, {len(cl)} closed-loop")
    print(f"fr_w avg {sum(frs)/len(frs):.4f} [{min(frs):.3f}..{max(frs):.3f}]  "
          f"fra_w avg {sum(fras)/len(fras):.4f} [{min(fras):.4f}..{max(fras):.4f}]")
    prod, counts, pcorr = pipeline(rows, True)
    summ, _, scorr = pipeline(rows, False)
    deltas = [(abs(prod[k] - summ[k]) / stock[k] * 100 if stock[k] > 0 else 0, k)
              for k in range(len(labels))]
    dmax = max(deltas); nz = [d for d, _ in deltas if d > 0]
    print(f"sum-vs-product: max |delta| {dmax[0]:.3f}% at bin {dmax[1]}, "
          f"mean over affected bins {sum(nz)/len(nz):.3f}% ({len(nz)} bins)")
    if "20190105" in log:
        # candidate bins: >=100 samples, word delta >= 2 LSB, display not near rounding edge
        cands = []
        for k in range(len(labels)):
            if counts[k] < 20: continue
            wp, ws = prod[k] / LSB, summ[k] / LSB
            if abs(int(wp) - int(ws)) < 2: continue
            frac = abs((prod[k] * 100) % 1 - 0.5)  # distance from .5 boundary at 2dp
            if frac < 0.05: continue
            cands.append((k, counts[k], labels[k], stock[k], prod[k], summ[k]))
        print(f"{len(cands)} candidate bins (>=100 samples, >=2 LSB apart, safe rounding)")
        import json
        print(json.dumps(cands[:3]))
        lo = cands[0]; mid = cands[len(cands)//2]; hi = cands[-1]
        for k, cnt, vlt, st, p, s in (lo, mid, hi):
            print(f"bin {k}: {vlt:.4f} V, n={cnt}, stock={st:.1f} "
                  f"product={p!r} (disp '{disp(p)}', word {int(p/LSB)}) "
                  f"sum={s!r} (disp '{disp(s)}', word {int(s/LSB)})")


# ───────────────────────────────────────────────────────────────────────────────
# Derived fixture (src/test/resources/closedloop/log_derived_rka_filters.csv):
# a real log (log_typical_20190623_172212.csv) with hand-added columns
# rk_w, rka_w = 1.5 and filter windows (by data row): B_te 700..779,
# B_vl 800..839, B_kh 840..879, rkukg_w = 0.75 880..919, B_sa 1500..1539.
#
# rk_w is generated by the FORWARD ME7 fuel chain (ME7 FR, private
# me7-internal/me7/me7-raw.txt 158173-158191; rka_w 158180-158181, lamsbg_w
# 158182-158184, fr_w 158184-158185, rkukg_w 158187, fra_w 158188-158189, purge
# 158190-158191), with rkukg_w and purge at zero and the base pilot fuel mass
# rlp·fvst taken as the row's logged rl_w (warm engine, fvst = 1):
#
#   rk_w = (rl_w + rka_w) / lamsbg_w · fr_w · fra_w
#
# (regenerate with: derive_closedloop_expected.py <repo> --regenerate-fixture).
# The expected per-sample factor inverts the logged rk_w (Captain ruling):
#
#   rk_pre = rk_w · lamsbg_w / (fr_w · fra_w) − rka_w
#   factor = fr_w · fra_w · (rk_pre + rka_w) / rk_pre
#
# valid on samples with rkukg_w = 0 and purge shut (the B_te / rkukg_w filters
# run first). Every accepted sample is cross-checked against the forward
# construction, where rk_pre is the row's rl_w by definition:
#
#   factor = (rl_w + rka_w) / rl_w · fr_w · fra_w
#
# Expected values for ClosedLoopDerivedFixtureTest: coarse 32-bin MLHFM grid
# taken from every 16th breakpoint of the real g/s curve.
# ───────────────────────────────────────────────────────────────────────────────
DERIVED_FX = f"{ROOT}/src/test/resources/closedloop/log_derived_rka_filters.csv"
DERIVED_RKA = 1.5
DERIVED_HEADER_LINE = 21      # 0-based line of the ME7Logger channel-name row
DERIVED_FIRST_DATA_LINE = 24  # 0-based line of the first data row

def regenerate_derived_fixture_rk():
    """Rewrite the fixture's rk_w column from the forward chain (see above)."""
    with open(DERIVED_FX, encoding="latin-1", newline="") as f:
        lines = f.read().split("\n")
    hdr = [c.strip() for c in lines[DERIVED_HEADER_LINE].split(",")]
    ix = {n: hdr.index(n) for n in ("rl_w", "lamsbg_w", "fr_w", "fra_w", "rk_w", "rka_w")}
    rewritten = 0
    for li in range(DERIVED_FIRST_DATA_LINE, len(lines)):
        cells = lines[li].split(",")
        try:
            rl = float(cells[ix["rl_w"]]); lam = float(cells[ix["lamsbg_w"]])
            fr = float(cells[ix["fr_w"]]); fra = float(cells[ix["fra_w"]])
            rka = float(cells[ix["rka_w"]])
        except (ValueError, IndexError):
            continue
        assert rka == DERIVED_RKA
        cells[ix["rk_w"]] = "%.10f" % ((rl + rka) / lam * fr * fra)
        lines[li] = ",".join(cells)
        rewritten += 1
    with open(DERIVED_FX, "w", encoding="latin-1", newline="") as f:
        f.write("\n".join(lines))
    print(f"regenerated rk_w in {rewritten} rows")

def derived_fixture():
    import math
    from collections import Counter
    rows = []
    with open(DERIVED_FX, newline="", encoding="latin-1") as f:
        rdr = csv.reader(f)
        idx = {}
        names = ["nmot","fr_w","fra_w","uhfm_w","wdkba","B_lr","rl_w","TIME",
                 "rk_w","rka_w","lamsbg_w","B_te","B_vl","B_kh","rkukg_w","B_sa"]
        found = False
        for rec in rdr:
            if not found:
                for i,c in enumerate(rec):
                    if c.strip() in names: idx[c.strip()] = i
                if len(idx) == len(names): found = True
                continue
            try:
                rows.append({n: float(rec[idx[n]]) for n in names})
            except (ValueError, IndexError):
                pass
    # The committed rk_w column must be the forward chain's output (to the
    # written precision); the expectation below never reads rk_w.
    for r in rows:
        fwd = (r["rl_w"] + r["rka_w"]) / r["lamsbg_w"] * r["fr_w"] * r["fra_w"]
        assert abs(r["rk_w"] - fwd) <= 1e-9, (r["rk_w"], fwd)
    grid = [labels[k] for k in range(0, 512, 16)]
    gstock = [stock[k] for k in range(0, 512, 16)]
    print("GRID_V =", [round(v,4) for v in grid])
    print("GRID_GS =", [round(v,6) for v in gstock])
    per = [[] for _ in grid]
    removed = dict(B_te=0, B_vl=0, B_kh=0, rkukg_w=0, B_sa=0)
    last_cut_end = float("-inf")
    SETTLE = 2.0
    t = [r["TIME"] for r in rows]; v = [r["uhfm_w"] for r in rows]
    min_base = float("inf")
    for i in range(len(rows)-1):
        k = i + 1
        r = rows[k]
        if r["B_sa"] == 0.0 and rows[k-1]["B_sa"] != 0.0:
            last_cut_end = t[k]
        dt = abs((v[k]-v[k-1])/(t[k]-t[k-1]))
        if not (r["B_lr"] == 1.0 and r["wdkba"] > MIN_TPS and r["nmot"] > MIN_RPM and dt < MAX_DT):
            continue
        if r["B_te"] != 0.0: removed["B_te"] += 1; continue
        if r["B_vl"] != 0.0: removed["B_vl"] += 1; continue
        if r["B_kh"] != 0.0: removed["B_kh"] += 1; continue
        if r["rkukg_w"] != 0.0: removed["rkukg_w"] += 1; continue
        if r["B_sa"] != 0.0 or t[k] - last_cut_end < SETTLE: removed["B_sa"] += 1; continue
        b = insert_index(grid, r["uhfm_w"])
        trims = r["fr_w"] * r["fra_w"]
        rk_pre = r["rk_w"] * r["lamsbg_w"] / trims - r["rka_w"]
        factor = trims * (rk_pre + r["rka_w"]) / rk_pre
        forward = (r["rl_w"] + r["rka_w"]) / r["rl_w"] * trims
        assert abs(factor - forward) <= 1e-9, (factor, forward)
        min_base = min(min_base, rk_pre)
        per[b].append((factor - 1.0) * r["uhfm_w"] / grid[b])
    corr = []
    counts = [len(x) for x in per]
    for vals in per:
        if len(vals) > 5:
            mean = math.fsum(vals)/len(vals)
            c = Counter(vals); mx = max(c.values())
            modes = [x for x in c if c[x] == mx]
            corr.append((mean + math.fsum(modes)) / (1 + len(modes)))
        else:
            corr.append(0.0)
    pre = corr[:]
    for i in range(len(pre)):
        if 2 < i < len(pre)-2:
            corr[i] = math.fsum(pre[i-2:i+3]) / 5.0
    out = [max(0.0, gstock[i]*(1+corr[i])) for i in range(len(grid))]
    print("removed:", removed, "min accepted rk_pre:", min_base)
    best = sorted(range(len(grid)), key=lambda i: -counts[i])[:3]
    for i in sorted(best):
        print(f"bin {i}: {grid[i]} V n={counts[i]} stock={gstock[i]!r} corrected={out[i]!r}")



# ───────────────────────────────────────────────────────────────────────────────
# Open-loop correction derivation (OpenLoopReplayE2ETest):
# ME7 log example/me7/logs/me7/log_typical_20181230_101420.csv (5 WOT pulls) and the Zeitronix export recorded with
# it, example/me7/logs/ziet/zeitronix.csv, filter values typed in the dialog:
# minTps 80, minRpm 2000, minMe7Points 75, minAfrPoints 150, maxAfr 16.
# Which AFR belongs to which ME7 sample: ../openloop/open_loop_pairing.py.
# rawAfr = afr · fr · fra (trims are multiplicative factors on the fuel mass);
# the sum variant (afr / (1 − ((fr−1)+(fra−1)))) is what the code used to compute.
# In the real pulls the trims are 1.0 and 1.006..1.013, where sum and product agree, so the test's copy of the log holds
# fr_w = 1.02 and fra_w = 1.05 in every row (OL_TRIMS).
# A sample with rkukg_w != 0 (tip-in transient compensation), where the log has it, is dropped.
# ───────────────────────────────────────────────────────────────────────────────
def open_loop_pipeline(me7_path, afr_path, labels, stock, product, transient=False, trims=None):
    import math
    from collections import Counter
    sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "openloop"))
    from open_loop_pairing import measured_pulls
    names = ["TIME","nmot","fr_w","fra_w","uhfm_w","wdkba","B_lr","rl_w",
             "mshfm_w","lamsbg_w","ti_b1"] + (["rkukg_w"] if transient else [])
    me7 = []
    with open(me7_path, newline="", encoding="latin-1") as f:
        rdr = csv.reader(f); idx = {}
        found = False
        for rec in rdr:
            if not found:
                for i,c in enumerate(rec):
                    if c.strip() in names: idx[c.strip()] = i
                if len(idx) == len(names): found = True
                continue
            try:
                me7.append({n: float(rec[idx[n]]) for n in names})
            except (ValueError, IndexError):
                pass
    if trims:
        for r in me7: r["fr_w"], r["fra_w"] = trims
    pulls, pairing = measured_pulls(me7_path, afr_path, *([r[n] for r in me7] for n in ("TIME", "nmot", "wdkba", "B_lr")))

    TINY = 4.9406564584124654e-324  # Double.MIN_VALUE
    per = [[] for _ in labels]
    removed = 0
    for m0, m1, aafr in pulls:
        mv = [me7[i]["uhfm_w"] for i in range(m0, m1)]
        dropped = [transient and me7[i]["rkukg_w"] != 0.0 for i in range(m0, m1)]
        removed += sum(dropped[1:-1])
        for j, vbin in enumerate(labels):
            low = labels[j-1] if j > 0 else vbin - 0.0001
            high = labels[j+1] if j+1 < len(labels) else vbin + 0.0001
            for mi in range(len(mv)):
                if not (low + TINY <= mv[mi] <= high) or dropped[mi]: continue
                if mi == 0 or mi == len(mv) - 1:
                    per[j].append(float("nan")); continue
                if aafr[mi] is None: continue
                r = me7[m0 + mi]
                a = aafr[mi] / 14.7
                if product:
                    raw = a * (r["fr_w"] * r["fra_w"])
                else:
                    raw = a / (1 - ((r["fr_w"]-1) + (r["fra_w"]-1)))
                per[j].append(raw / r["lamsbg_w"] - 1)
    corr = []
    counts = []
    for vals in per:
        counts.append(len(vals))
        if not vals or any(math.isnan(x) for x in vals):
            corr.append(float("nan")); continue
        mean = math.fsum(vals)/len(vals)
        c = Counter(vals); mx = max(c.values())
        modes = [x for x in c if c[x] == mx]
        corr.append((mean + math.fsum(modes)) / (1 + len(modes)))
    # post-process: zeros before first valid, carry last valid forward
    found = False; lastv = 0.0
    for i in range(len(corr)):
        if math.isnan(corr[i]):
            corr[i] = lastv if found else 0.0
        else:
            found = True; lastv = corr[i]
    pre = corr[:]
    for i in range(len(pre)):
        if 2 < i < len(pre)-2:
            corr[i] = math.fsum(pre[i-2:i+3]) / 5.0
    out = [max(0.0, stock[i]*(1+corr[i])) for i in range(len(labels))]
    pairing["removed"] = removed
    return out, counts, pairing

OL_TRIMS = (1.02, 1.05)

def open_loop():
    me7 = f"{ROOT}/example/me7/logs/me7/log_typical_20181230_101420.csv"
    afr = f"{ROOT}/example/me7/logs/ziet/zeitronix.csv"
    prod, counts, pulls = open_loop_pipeline(me7, afr, labels, stock, True, trims=OL_TRIMS)
    print(f"pairing: {pulls}")
    summ, _, _ = open_loop_pipeline(me7, afr, labels, stock, False, trims=OL_TRIMS)
    deltas = [(abs(prod[k]-summ[k])/stock[k]*100 if stock[k] > 0 else 0, k) for k in range(len(labels))]
    dmax = max(deltas); nz = [d for d,_ in deltas if d > 0]
    print(f"open loop sum-vs-product: max |delta| {dmax[0]:.3f}% at bin {dmax[1]}, "
          f"mean over affected bins {sum(nz)/len(nz):.3f}% ({len(nz)} bins)")
    cands = []
    for k in range(len(labels)):
        if counts[k] < 8: continue
        wp, ws = prod[k]/LSB, summ[k]/LSB
        if abs(int(wp)-int(ws)) < 12: continue
        if abs((prod[k]*100) % 1 - 0.5) < 0.05: continue
        if abs(wp - round(wp)) < 0.05: continue
        # the car can resolve the kg/h definition instead: same word there, and a display that rounds safely
        kgh = prod[k] / LSB * 0.1
        if int(kgh / 0.1) != int(wp) or abs((kgh*100) % 1 - 0.5) < 0.05: continue
        cands.append(k)
    print(f"{len(cands)} open-loop candidate bins")
    pick = [cands[0], cands[len(cands)//2], cands[-1]] if cands else []
    for k in pick:
        print(f"bin {k}: {labels[k]} V n={counts[k]} stock={stock[k]!r} "
              f"product={prod[k]!r} (disp '{disp(prod[k])}', word {int(prod[k]/LSB)}; "
              f"{prod[k]/LSB*0.1!r} kg/h, disp '{disp(prod[k]/LSB*0.1)}') "
              f"sum={summ[k]!r} (disp '{disp(summ[k])}', word {int(summ[k]/LSB)})")
    # the pair as it was recorded, on the kg/h curve (OpenLoopCorrectionGoldenTest, ZeitronixOpenLoopReplayTest)
    kgh = [w * 0.1 for w in words]
    real, counts, _ = open_loop_pipeline(me7, afr, labels, kgh, True)
    for k in (180, 200, 300, 375, 400):
        print(f"as recorded, bin {k}: n={counts[k]} stock={kgh[k]:.1f} kg/h corrected={real[k]!r} kg/h word {int(real[k]/0.1)}")



# ───────────────────────────────────────────────────────────────────────────────
# Derived open-loop fixture (src/test/resources/openloop/log_derived_openloop_rkukg.csv): the header and 401 data rows
# of log_typical_20181230_101420.csv around its second WOT pull, with a hand-added rkukg_w column = 0.75 for the
# pull's first 20 samples, else 0. The open-loop transient filter must drop the 19 interior flagged samples (pull
# index 0 is already edge-excluded).
# ───────────────────────────────────────────────────────────────────────────────
OL_FX = f"{ROOT}/src/test/resources/openloop/log_derived_openloop_rkukg.csv"

def regenerate_derived_open_loop():
    with open(f"{ROOT}/example/me7/logs/me7/log_typical_20181230_101420.csv", encoding="latin-1", newline="") as f:
        lines = f.read().replace("\r\n", "\n").split("\n")
    names = next(i for i, l in enumerate(lines) if l.startswith("TimeStamp"))
    col = {c.strip(): i for i, c in enumerate(lines[names].split(","))}
    data = next(i for i in range(names + 1, len(lines)) if re.match(r"\s*\d+\.\d+,", lines[i]))
    def value(line, name): return float(line.split(",")[col[name]])
    starts = [i for i in range(data + 1, len(lines) - 1) if lines[i]
              and value(lines[i], "wdkba") >= 80 and value(lines[i], "nmot") >= 2000 and value(lines[i], "B_lr") == 0
              and value(lines[i - 1], "wdkba") < 80
              and all(value(l, "wdkba") > 80 for l in lines[i:i + 76])]
    pull = starts[1]
    out = [l.rstrip().rstrip(",") + "," + tail for l, tail in zip(lines[names:data], ("rkukg_w", "%", '"TransientCompensation"'))]
    assert len(out) == data - names
    rows = [lines[i].rstrip().rstrip(",") + (",0.75" if pull <= i < pull + 20 else ",0") for i in range(pull - 150, pull + 251)]
    with open(OL_FX, "w", encoding="latin-1", newline="") as f:
        f.write("\n".join(lines[:names] + out + rows) + "\n")
    print(f"regenerated {OL_FX}: pull at data row 150")

def derived_open_loop():
    out, counts, pairing = open_loop_pipeline(OL_FX, f"{ROOT}/example/me7/logs/ziet/zeitronix.csv", labels, stock, True, transient=True)
    kept, _, _ = open_loop_pipeline(OL_FX, f"{ROOT}/example/me7/logs/ziet/zeitronix.csv", labels, stock, True)
    print(f"derived open loop: {pairing}")
    # the bins that tell the filter apart: they hold samples, and the flagged ones would move them most
    best = sorted((i for i in range(len(labels)) if counts[i]), key=lambda i: -abs(out[i] - kept[i]) / stock[i])[:3]
    for i in sorted(best) + [max(range(len(labels)), key=lambda i: counts[i])]:
        print(f"bin {i}: {labels[i]} V n={counts[i]} stock={stock[i]!r} corrected={out[i]!r} (flagged samples kept: {kept[i]!r})")


if __name__ == "__main__":
    closed_loop_report()
    if "--regenerate-fixture" in sys.argv:
        regenerate_derived_fixture_rk()
    if "--regenerate-open-loop-fixture" in sys.argv:
        regenerate_derived_open_loop()
    derived_fixture()
    open_loop()
    derived_open_loop()
