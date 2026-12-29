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
    pfi_440_raw = math.trunc(krk_app_440 * 96000.0)
    pfi_440_decoded = pfi_440_raw / 96000.0
    # Dual Injection Port tab: scale 440 -> 880 cc/min (factor = 0.5) on top of written pfi_440_decoded!
    pfi_880_val = pfi_440_decoded * 0.5
    pfi_880_raw = math.trunc(pfi_880_val * 96000.0)
    # Dual Injection Direct tab: scale stock 380 -> 570 cc/min (factor = 2/3)
    stock = STOCK_BIN.read_bytes()
    gdi_stock_raw = u16(stock, 0x51A7A)
    gdi_570_raw = math.trunc((gdi_stock_raw / 96000.0) * (380.0 / 570.0) * 96000.0)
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
    # effectiveDirectKrkte = gdi_krkte * sqrt(100.0 / 240.0) (#414: 100 bar Bosch GDI reference)
    pfi_k = pfi_880_raw / 96000.0
    gdi_k = gdi_570_raw / 96000.0
    eff_pfi = pfi_k * math.sqrt(4.0 / (4.0 - 1.5))
    eff_gdi = gdi_k * math.sqrt(100.0 / 240.0)
    port_ms = 150.0 * 0.50 * eff_pfi
    gdi_ms = 150.0 * 0.50 * eff_gdi
    window_ms = 120000.0 / 5000.0
    print(f"  FRLFSDP @ 5000 rpm, 150% load, 50% PFI, 1.5 bar boost:")
    print(f"    effPfi={eff_pfi:.5f}, effGdi={eff_gdi:.5f}, port={port_ms:.4f} ms, gdi={gdi_ms:.4f} ms, total={port_ms+gdi_ms:.4f} ms, window={window_ms:.2f} ms")

    # ── Step 10: Optimizer KFLDIMX chained AFTER LDRPID writes KFLDIMX x-axis ──
    # After LDRPID writes KFLDIMX (with edits (10,4)="7.25", (10,5)="8.7"), 404E KFLDIMX x-axis @ 0x4EBBC holds:
    #   [0, 3291, 6582, 9874, 13165, 16457, 19748, 23040] * 0.0390625 hPa
    imx_y = [u16(stock, 0x520F0 + 2 * i) * 0.25 for i in range(16)]
    ldrpid_imx_x_words = [0, 3291, 6582, 9874, 13165, 16457, 19748, 23040]
    ldrpid_imx_x = [w * 0.0390625 for w in ldrpid_imx_x_words]

    wot_rows = []
    for lp in WOT_LOGS:
        sigs, rows = read_ds1(lp)
        i_rpm = sigs["nmot_w"]
        i_wdk = sigs["wdkba"]
        i_pvds = sigs["pvds_w"]
        i_pvdg1 = sigs["pvdg1_w"]
        i_pu = sigs["pu_w"]
        # The controller duty is ldtvm_w; tvldste_w, one sample later, only for a log without that column.
        i_wgdc = sigs["ldtvm_w"] if "ldtvm_w" in sigs else sigs["tvldste_w"]
        i_plsolr = sigs.get("plsolr_w")
        for row in rows:
            try:
                rpm = float(row[i_rpm])
                wdk = float(row[i_wdk])
                pvds = float(row[i_pvds])
                pvdg1 = float(row[i_pvdg1])
                pu = float(row[i_pu])
                wgdc = float(row[i_wgdc])
                plsolr = float(row[i_plsolr]) if (i_plsolr is not None and row[i_plsolr].strip()) else (pvds - pu)
            except (ValueError, IndexError):
                continue
            if wdk >= 80.0:
                wot_rows.append((rpm, pvds, pvdg1, pu, wgdc, plsolr))

    tracking = [r for r in wot_rows if abs(r[1] - r[2]) <= 50.0 and r[2] > r[3]]
    print(f"\n[Step 10] MED17 Optimizer on LDRPID's new KFLDIMX x-axis (overhead 8%):")
    print(f"  WOT rows={len(wot_rows)}, tracking rows={len(tracking)}")
    cell_duties = {}
    for rpm, pvds, pvdg1, pu, wgdc, plsolr in tracking:
        ri = insert_index(imx_y, rpm)
        ci = insert_index(ldrpid_imx_x, plsolr)
        cell_duties.setdefault((ri, ci), []).append(wgdc)
    for (ri, ci), duties in sorted(cell_duties.items()):
        mx = max(duties)
        mn = sum(duties) / len(duties)
        w8 = math.trunc(min(100.0, mx * 1.08) / 0.005)
        print(f"  ({ri:2d},{ci}) rpm={imx_y[ri]:4.0f} x={ldrpid_imx_x[ci]:6.2f} hPa n={len(duties):2d} max={mx:6.2f} mean={mn:6.2f} raw8={w8}")


if __name__ == "__main__":
    main()
