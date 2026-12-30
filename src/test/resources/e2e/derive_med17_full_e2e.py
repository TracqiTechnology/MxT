#!/usr/bin/env python3
"""Independent offline Funktionsrahmen derivation for the chained MED17.1.62 404E
end-to-end calibration + optimizer workflow.

Reads ONLY raw BIN bytes, raw XDF equations, and raw DS1 CSV logs from the
private test data installed by `./gradlew installPrivateTestData`. Zero MxT
code is imported or called.
"""
import csv
import math
import re
import struct
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
STOCK_BIN = ROOT / "example/med17/404E/MED17_1_62_STOCK.bin"
STAGE1_BIN = ROOT / "example/med17/404E/ots/ots-stage-1.bin"
WOT_LOGS = [
    ROOT / "example/med17/logs/2023-05-19_21.31.12_log.csv",
    ROOT / "example/med17/logs/2024-10-25_17.50.39_log.csv",
]
PFI_LOG = ROOT / "example/med17/logs/2023-05-19_21.31.12_log.csv"


def u16(b, at): return struct.unpack_from("<H", b, at)[0]


def insert_index(axis, value):
    best = 0
    best_dist = abs(axis[0] - value)
    for i in range(1, len(axis)):
        d = abs(axis[i] - value)
        if d <= best_dist:
            best_dist = d
            best = i
    return best


def extract_sig(h):
    groups = re.findall(r"\(([^)]+)\)", h)
    if len(groups) >= 2: return groups[-2]
    if len(groups) == 1: return groups[0]
    return h.strip()


def read_ds1(path):
    with path.open(encoding="latin-1", newline="") as f:
        rows = list(csv.reader(f))
    sigs = {extract_sig(c.strip()): i for i, c in enumerate(rows[1])}
    return sigs, rows[2:]


def main():
    # ── Step 1 -> Step 2: KRKATE_PFI chained Fueling -> Dual Injection ────
    # MED17 FR RKTE 6.8.0 (Formel 158):
    #   KRKATE = (rho0Luft * Vhzyl) / (100 * Lst * Normmk * 1.05 * Qstat)
    # 440 cc/min @ 0.755 g/cc, Vhzyl = 2.48 / 5 = 0.496 dm^3, Lst = 14.7
    krk_fr_440 = (1.293 * 0.496) / (100.0 * (1.0 / 60000.0) * 14.7 * 440.0 * 0.755)
    krk_app_440 = (1.2929 * 0.496) / (100.0 * 1.6667e-5 * 14.7 * 440.0 * 0.755)
    pfi_440_raw = round(krk_app_440 * 96000.0)
    pfi_440_decoded = pfi_440_raw / 96000.0
    # Dual Injection Port tab: scale 440 -> 880 cc/min (factor = 0.5) on top of written pfi_440_decoded!
    pfi_880_val = pfi_440_decoded * 0.5
    pfi_880_raw = round(pfi_880_val * 96000.0)
    # Dual Injection Direct tab: scale stock 380 -> 570 cc/min (factor = 2/3)
    stock = STOCK_BIN.read_bytes()
    gdi_stock_raw = u16(stock, 0x51A7A)
    gdi_570_raw = round((gdi_stock_raw / 96000.0) * (380.0 / 570.0) * 96000.0)
    print(f"[Step 1] KRKATE_PFI 440cc: FR={krk_fr_440:.6f}, raw={pfi_440_raw} (0x{pfi_440_raw:04X}) = {pfi_440_decoded:.6f}")
    print(f"[Step 2a] KRKTE_PFI 440->880cc: val={pfi_880_val:.6f}, raw={pfi_880_raw} (0x{pfi_880_raw:04X}) = {pfi_880_raw/96000.0:.6f}")
    print(f"[Step 2b] KRKTE_GDI 380->570cc: stock={gdi_stock_raw} -> raw={gdi_570_raw} (0x{gdi_570_raw:04X}) = {gdi_570_raw/96000.0:.6f}")

    # ── Step 2c: Split Calculator on real DS1 PFI log + FRLFSDP pressure comp ──
    sigs, rows = read_ds1(PFI_LOG)
    i_rpm, i_pfi, i_load = sigs["nmot_w"], sigs["InjSys_facPrtnPfiTar"], sigs["rl_w"]
    buckets = {}
    for row in rows:
        try:
            rpm = float(row[i_rpm])
            pfi = float(row[i_pfi])
        except (ValueError, IndexError):
            continue
        if rpm > 0.0 and 0.0 <= pfi <= 1.0:
            key = int(rpm // 500) * 500
            s, c = buckets.get(key, (0.0, 0))
            buckets[key] = (s + pfi, c + 1)
    print(f"\n[Step 2c] PFI 1D buckets in {PFI_LOG.name}: {len(buckets)} RPM bins")
    for k in sorted(buckets):
        s, c = buckets[k]
        print(f"  {k:4d} rpm: {s/c*100:5.1f}% (n={c})")

    # Hand FRLFSDP on-time check at 5000 RPM, 150% load, manual 50% share,
    # PFI ref dP=4.0 bar, op rail=4.0 bar, manifold boost=1.5 bar -> op dP = 2.5 bar
    # effectivePortKrkte = pfi_krkte * sqrt(4.0 / 2.5)
    # effectiveDirectKrkte = gdi_krkte * sqrt(240.0 / 240.0)
    pfi_k = pfi_880_raw / 96000.0
    gdi_k = gdi_570_raw / 96000.0
    eff_pfi = pfi_k * math.sqrt(4.0 / (4.0 - 1.5))
    eff_gdi = gdi_k
    port_ms = 150.0 * 0.50 * eff_pfi
    gdi_ms = 150.0 * 0.50 * eff_gdi
    window_ms = 120000.0 / 5000.0
    print(f"  FRLFSDP @ 5000 rpm, 150% load, 50% PFI, 1.5 bar boost:")
    print(f"    effPfi={eff_pfi:.5f}, effGdi={eff_gdi:.5f}, port={port_ms:.4f} ms, gdi={gdi_ms:.4f} ms, total={port_ms+gdi_ms:.4f} ms, window={window_ms:.2f} ms")

    # ── Step 10: Optimizer KFLDIMX chained AFTER LDRPID writes KFLDIMX x-axis ──
    # Derive LDRPID's new KFLDIMX x-axis (1c rule: flat-prefix start, loggedLow..loggedHigh,
    # and file's highest boost request top) and the chained Optimizer KFLDIMX cells (8% overhead
    # after subtracting MED17 I-limit terms) directly from the raw XDF, BINs, and WOT logs.
    import sys
    sys.path.insert(0, str(ROOT / "src/test/resources/ldrpid"))
    import derive_ldrpid_w4 as w4

    doc = w4.XdfDocument(ROOT / "example/med17/404E/404E_normal.xdf")
    step10_pairs = [
        ("404E stock", STOCK_BIN),
        ("404E OTS stage-1", STAGE1_BIN),
    ]
    print("\n[Step 10] MED17 Optimizer on LDRPID's new KFLDIMX x-axis (overhead 8%, I-limit subtracted):")
    for label, bin_path in step10_pairs:
        image = bin_path.read_bytes()
        drl = doc.table_by_title("KF to linearize boost pressure = fTV")
        imx = doc.table_by_title("LDR I controller limitation map")
        rpm_axis = [w * imx["y"].factor for w in imx["y"].words(image, 16)]
        tv = [w * drl["x"].factor for w in drl["x"].words(image, 10)]
        stock_imx_x_words = imx["x"].words(image, 8)
        stock_imx_x = [w * imx["x"].factor for w in stock_imx_x_words]
        imx_z_words = [imx["z"].words(image, 128)[r * 8:(r + 1) * 8] for r in range(16)]
        stock_imx_z = [[w * imx["z"].factor for w in row] for row in imx_z_words]

        # I-limit terms for Step 9 & Step 10 (logged ldimxr_w - R0 KFLDIMX on CWLDIMX=0 stock;
        # map fallback KFLDIOPU + KFLDIWL + LDIATA + KFLDIBS on CWLDIMX=1 stage-1 without plsolr_w/plgru_w).
        kfldiopu = w4.read_table_2d(doc.find_symbol_table("KFLDIOPU", 2), image, orient_rpm_on_y=True)
        ldiata = w4.read_table_1d(doc.find_symbol_table("LDIATA", 1), image)
        kfldiwl = w4.read_table_2d(doc.find_symbol_table("KFLDIWL", 2), image, orient_rpm_on_y=False)
        kfldibs = w4.read_table_2d(doc.find_symbol_table("KFLDIBS", 2), image, orient_rpm_on_y=True)
        cwldimx_c = doc.find_constant("CWLDIMX")
        cwldimx_above_zero = (cwldimx_c.values(image, 1)[0] > 0.0) if cwldimx_c else False
        kfldiopu_half = max(kfldiopu[0]) < 650.0
        wxs, wys, wgrid = kfldiwl
        kfldiwl_warm = wgrid[wys.index(max(wys))][wxs.index(max(wxs))]
        kfldiwl_warm_thresh = max(wys)
        kfldibs_mv = max(kfldibs[0]) > 100.0

        # Per-RPM mean I-limit offset over all WOT rows (for Step 9 linearized KFLDIMX rule 1b).
        ilimit_sums = [0.0] * 16
        ilimit_counts = [0] * 16
        cells = {}
        for lp in WOT_LOGS:
            for tup in w4.med17_samples(lp):
                wdk, nmot, pvd, pu, duty, req, plsolr, plgru, tans, tmot, ub, ldimxr, ldimxrk = tup[1:]
                if wdk < 80.0:
                    continue
                ri = w4.nearest(rpm_axis, nmot)
                if pvd - pu > 0.0:
                    cells.setdefault((ri, w4.nearest(tv, duty)), []).append(pvd - pu)
                if math.isfinite(plsolr):
                    rel_req_il = plsolr
                elif cwldimx_above_zero:
                    rel_req_il = (req - plgru) if (math.isfinite(req) and math.isfinite(plgru)) else float("nan")
                else:
                    rel_req_il = (req - pu) if math.isfinite(req) else float("nan")
                adapt = (ldimxrk - ldimxr) if (math.isfinite(ldimxr) and math.isfinite(ldimxrk)) else 0.0
                if math.isfinite(ldimxr) and math.isfinite(rel_req_il):
                    stat = ldimxr - w4.lookup_2d(stock_imx_x, rpm_axis, stock_imx_z, rel_req_il, nmot)
                else:
                    if math.isfinite(tmot) and (tmot >= w4.WARM_COOLANT_MIN_C or tmot >= kfldiwl_warm_thresh):
                        p_baro = pu * 0.5 if kfldiopu_half else pu
                        pu_term = w4.lookup_2d(kfldiopu[0], kfldiopu[1], kfldiopu[2], p_baro, nmot) + kfldiwl_warm
                    else:
                        pu_term = 0.0
                    iat_term = w4.lookup_1d(ldiata[0], ldiata[1], tans) if math.isfinite(tans) else 0.0
                    if math.isfinite(ub):
                        v = ub * 1000.0 if (kfldibs_mv and ub < 100.0) else (ub / 1000.0 if (not kfldibs_mv and ub > 100.0) else ub)
                        batt_term = w4.lookup_2d(kfldibs[0], kfldibs[1], kfldibs[2], v, nmot)
                    else:
                        batt_term = 0.0
                    stat = pu_term + iat_term + batt_term
                ilimit_sums[ri] += stat + adapt
                ilimit_counts[ri] += 1
        row10_offset = ilimit_sums[10] / ilimit_counts[10] if ilimit_counts[10] > 0 else 0.0

        # LDRPID Step 9 edits (10,4)="7.25", (10,5)="8.7" make row 10 the computed row.
        edited = {k: (sum(v) / len(v) * w4.PSI) * w4.HPA_PER_PSI for k, v in cells.items()}
        edited[10, 4] = 7.25 * w4.HPA_PER_PSI
        edited[10, 5] = 8.7 * w4.HPA_PER_PSI
        row10_cols = sorted(c for r, c in edited if r == 10)
        r10_lp, r10_hp = edited[10, row10_cols[0]], edited[10, row10_cols[-1]]
        r10_lt, r10_ht = tv[row10_cols[0]], tv[row10_cols[-1]]
        r10_line_start = min(max(r10_lt - row10_offset, 0.0), 100.0)

        obs_min = math.floor(r10_lp / 100.0) * 100.0
        obs_max = math.ceil(r10_hp / 100.0) * 100.0
        req_top = float(w4.med17_request_top_hpa(doc, image))
        last_flat = 0
        for c in range(1, 8):
            if all(row[c] == row[0] for row in imx_z_words):
                last_flat = c
            else:
                break
        flat_end = stock_imx_x[last_flat]
        logged_low = max(obs_min, stock_imx_x[0])
        top = req_top if req_top > stock_imx_x[-1] else max(min(obs_max, stock_imx_x[-1]), min(req_top, stock_imx_x[-1]))
        logged_high = min(max(obs_max, logged_low), top)
        xf = imx["x"].factor
        zf = imx["z"].factor
        low_w = w4.word_of(logged_low / xf)
        top_w = w4.word_of(top / xf)
        high_w = min(max(w4.word_of(logged_high / xf), low_w), top_w)
        start_w = w4.word_of(flat_end / xf) if flat_end < logged_low and w4.word_of(flat_end / xf) < low_w else None
        axis_w = ([start_w] if start_w is not None else []) + [low_w]
        if high_w > low_w:
            axis_w.append(high_w)
        if top_w > high_w:
            axis_w.append(top_w)

        def eval_pwl(xs, ys, x):
            if x <= xs[0]:
                return ys[0]
            if x >= xs[-1]:
                return ys[-1]
            for i in range(1, len(xs)):
                if xs[i] > x:
                    return ys[i - 1] + (x - xs[i - 1]) / (xs[i] - xs[i - 1]) * (ys[i] - ys[i - 1])
            return ys[-1]

        def desired_step9(r, fx):
            file_v = eval_pwl(stock_imx_x, stock_imx_z[r], fx)
            if r != 10:
                return file_v
            if fx < r10_lp - 1e-2:
                return min(max(min(file_v, r10_line_start), 0.0), 100.0)
            raw_d = r10_lt if fx <= r10_lp else (r10_ht if fx >= r10_hp else r10_lt + (r10_ht - r10_lt) * (fx - r10_lp) / (r10_hp - r10_lp))
            return min(max(raw_d - row10_offset, 0.0), 100.0)

        cand_words = sorted({
            w for w in stock_imx_x_words + [w4.word_of(r10_lp / xf), w4.word_of(r10_hp / xf)]
            if axis_w[0] < w < axis_w[-1]
        })
        while len(axis_w) < 8:
            axis_f = [w * xf for w in axis_w]
            axis_vals = [[desired_step9(r, ax) for ax in axis_f] for r in range(16)]
            best_w, best_err = None, -1.0
            for cw in cand_words:
                if cw in axis_w:
                    continue
                cx = cw * xf
                me = max(abs(desired_step9(r, cx) - eval_pwl(axis_f, axis_vals[r], cx)) for r in range(16))
                if me > best_err + 1e-9:
                    best_err = me
                    best_w = cw
            if best_w is not None and best_err >= zf - 1e-9:
                axis_w = sorted(axis_w + [best_w])
            else:
                best_gap, best_mid = -1.0, None
                for i in range(len(axis_w) - 1):
                    mid_w = w4.word_of((axis_w[i] + axis_w[i + 1]) / 2.0)
                    if axis_w[i] < mid_w < axis_w[i + 1]:
                        g = (axis_w[i + 1] - axis_w[i]) * xf
                        if g > best_gap + 1e-12:
                            best_gap, best_mid = g, mid_w
                if best_mid is None:
                    while len(axis_w) < 8:
                        axis_w.append(top_w)
                    break
                axis_w = sorted(axis_w + [best_mid])
        ldrpid_imx_x_words = axis_w
        ldrpid_imx_x = [w * xf for w in ldrpid_imx_x_words]

        cell_duties = {}
        tracking_count = 0
        for lp in WOT_LOGS:
            for (number, wdk, nmot, pvd, pu, duty, req, plsolr, plgru, tans, tmot, ub, ldimxr, ldimxrk) in w4.med17_samples(lp):
                if wdk < 80.0 or not math.isfinite(req) or abs(req - pvd) > 50.0 or pvd <= pu:
                    continue
                tracking_count += 1
                rel_req_bin = plsolr if math.isfinite(plsolr) else (req - pu)
                if math.isfinite(plsolr):
                    rel_req_il = plsolr
                elif cwldimx_above_zero:
                    rel_req_il = (req - plgru) if math.isfinite(plgru) else float("nan")
                else:
                    rel_req_il = req - pu
                adapt = (ldimxrk - ldimxr) if (math.isfinite(ldimxr) and math.isfinite(ldimxrk)) else 0.0
                if math.isfinite(ldimxr) and math.isfinite(rel_req_il):
                    stat = ldimxr - w4.lookup_2d(stock_imx_x, rpm_axis, stock_imx_z, rel_req_il, nmot)
                else:
                    if math.isfinite(tmot) and (tmot >= w4.WARM_COOLANT_MIN_C or tmot >= kfldiwl_warm_thresh):
                        p_baro = pu * 0.5 if kfldiopu_half else pu
                        pu_term = w4.lookup_2d(kfldiopu[0], kfldiopu[1], kfldiopu[2], p_baro, nmot) + kfldiwl_warm
                    else:
                        pu_term = 0.0
                    iat_term = w4.lookup_1d(ldiata[0], ldiata[1], tans) if math.isfinite(tans) else 0.0
                    if math.isfinite(ub):
                        v = ub * 1000.0 if (kfldibs_mv and ub < 100.0) else (ub / 1000.0 if (not kfldibs_mv and ub > 100.0) else ub)
                        batt_term = w4.lookup_2d(kfldibs[0], kfldibs[1], kfldibs[2], v, nmot)
                    else:
                        batt_term = 0.0
                    stat = pu_term + iat_term + batt_term
                adj = min(max(duty - (stat + adapt), 0.0), 100.0)
                ri = insert_index(rpm_axis, nmot)
                ci = insert_index(ldrpid_imx_x, rel_req_bin)
                cell_duties.setdefault((ri, ci), []).append(adj)

        print(f"  {label}: tracking={tracking_count}")
        print(f"    LDRPID_NEW_IMX_X = {ldrpid_imx_x_words}")
        print(f"    CHAINED_OPT_IMX_CELLS ({len(cell_duties)} cells):")
        for (ri, ci), duties in sorted(cell_duties.items()):
            mx = max(duties)
            w8 = round(min(100.0, mx * 1.08) / 0.005)
            print(f"      ({ri} to {ci}) to {w8}, // rpm={rpm_axis[ri]:.0f} x={ldrpid_imx_x[ci]:.2f} hPa n={len(duties)} max={mx:.3f}")


if __name__ == "__main__":
    main()
