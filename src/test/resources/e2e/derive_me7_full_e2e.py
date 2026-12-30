#!/usr/bin/env python3
"""Independent offline Funktionsrahmen derivation for the chained ME7 8D0907551M
end-to-end calibration + optimizer workflow.

Reads ONLY raw BIN bytes, raw XDF equations, and raw CSV logs. Zero MxT code is
imported or called.

Files (all public, committed in example/me7/):
  BIN: example/me7/bin/8D0907551M-0002.bin
  XDF: example/me7/xdf/8D0907551M-20190711.xdf
  Logs:
    - example/me7/logs/me7/me7logger.csv                    (Closed Loop)
    - example/me7/logs/me7/log_typical_20181230_101420.csv  (Open Loop)
    - example/me7/logs/ziet/zeitronix.csv                   (Open Loop wideband AFR, recorded with it)

Which AFR belongs to which ME7 sample: ../openloop/open_loop_pairing.py.
    - example/me7/logs/me7/log_typical_20180722_131032.csv  (WOT: KFVPDKSD, LDRPID, Optimizer)
    - example/me7/logs/me7/log_typical_20200922_105012.csv  (WOT: KFVPDKSD, LDRPID, Optimizer)
"""
import bisect
import hashlib
import math
import re
import struct
import sys
from collections import Counter
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "openloop"))
sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "ldrpid"))
from open_loop_pairing import measured_pulls

ROOT = Path(__file__).resolve().parents[4]
BIN_PATH = ROOT / "example/me7/bin/8D0907551M-0002.bin"
XDF_PATH = ROOT / "example/me7/xdf/8D0907551M-20190711.xdf"
CL_LOG = ROOT / "example/me7/logs/me7/me7logger.csv"
OL_LOG = ROOT / "example/me7/logs/me7/log_typical_20181230_101420.csv"
AFR_LOG = ROOT / "example/me7/logs/ziet/zeitronix.csv"
WOT_LOGS = [
    ROOT / "example/me7/logs/me7/log_typical_20180722_131032.csv",
    ROOT / "example/me7/logs/me7/log_typical_20200922_105012.csv",
]


def u16(b, at): return struct.unpack_from("<H", b, at)[0]
def put_u16(b, at, val): struct.pack_into("<H", b, at, val)
def sha256(data): return hashlib.sha256(data).hexdigest()


def parse_me7_csv(path):
    lines = path.read_text(encoding="latin-1").splitlines()
    hdr_idx = next(i for i, l in enumerate(lines) if l.lstrip().startswith("TimeStamp"))
    hdr = [h.strip() for h in lines[hdr_idx].split(",")]
    cols = {name: [] for name in hdr}
    for line in lines[hdr_idx + 1:]:
        if not line.strip():
            continue
        parts = line.split(",")
        if len(parts) < len(hdr):
            continue
        try:
            vals = [float(parts[i]) for i in range(len(hdr))]
        except ValueError:
            continue
        for i, name in enumerate(hdr):
            cols[name].append(vals[i])
    return cols


def insert_index(axis, value):
    """Nearest breakpoint index: binary search tie-up when sorted, strict-< linear scan when unsorted."""
    if all(axis[i] >= axis[i - 1] for i in range(1, len(axis))):
        idx = bisect.bisect_left(axis, value)
        if idx < len(axis) and axis[idx] == value:
            return idx
        idx = min(idx, len(axis) - 1)
        if idx > 0 and (value - axis[idx - 1]) / (axis[idx] - axis[idx - 1]) < 0.50:
            idx -= 1
        return idx
    best, best_dist = 0, abs(axis[0] - value)
    for i in range(1, len(axis)):
        d = abs(axis[i] - value)
        if d < best_dist:
            best_dist = d
            best = i
    return best


def mode_apache(values):
    counts = Counter(values)
    max_c = max(counts.values())
    return sorted(k for k, v in counts.items() if v == max_c)


def main():
    img = bytearray(BIN_PATH.read_bytes())
    print(f"Stock BIN sha256: {sha256(img)}")

    # ── Step 1: KRKTE (ME7 FR me7-raw.txt l.222693-222704) ────────────────
    krkte_stock_raw = u16(img, 0x1C2BC)
    vh_zyl = 2.7 / 6.0
    krkte_fr = (1.293 * vh_zyl) / (100.0 * (1.0 / 60000.0) * 14.7 * 550.0 * 0.70)
    krkte_app = (1.2929 * vh_zyl) / (100.0 * 1.6667e-5 * 14.7 * 550.0 * 0.70)
    krkte_new_raw = round(krkte_app / 0.000111)
    put_u16(img, 0x1C2BC, krkte_new_raw)
    print(f"[Step 1] KRKTE: stock={krkte_stock_raw} (0x{krkte_stock_raw:04X}) -> 550cc={krkte_new_raw} (0x{krkte_new_raw:04X}), FR={krkte_fr:.6f}")

    # ── Step 2: Closed Loop MLHFM on me7logger.csv ────────────────────────
    xdf_txt = XDF_PATH.read_text(encoding="latin-1")
    mlhfm_tbl = next(t for t in re.findall(r"<XDFTABLE.*?</XDFTABLE>", xdf_txt, re.S)
                     if "<title>MLHFM</title>" in t and "g/sec" not in t)
    y_blk = re.search(r'<XDFAXIS id="y".*?</XDFAXIS>', mlhfm_tbl, re.S).group(0)
    voltages = [float(m.group(1)) for m in re.finditer(r'<LABEL[^>]*value="([^"]+)"', y_blk)]
    mlhfm_stock_raw = [u16(img, 0x14254 + 2 * i) for i in range(512)]
    mlhfm_stock = [r * 0.1 for r in mlhfm_stock_raw]

    me7_cl = parse_me7_csv(CL_LOG)
    u_log, t_log = me7_cl["uhfm_w"], me7_cl["TimeStamp"]
    fr_log, fra_log = me7_cl["fr_w"], me7_cl["fra_w"]
    blr_log, wdk_log, rpm_log = me7_cl["B_lr"], me7_cl["wdkba"], me7_cl["nmot"]

    cl_bins = {v: [] for v in voltages}
    for i in range(len(u_log) - 1):
        dt = t_log[i + 1] - t_log[i]
        du_dt = abs((u_log[i + 1] - u_log[i]) / dt) if dt != 0 else 0.0
        idx = i + 1
        if blr_log[idx] == 1.0 and wdk_log[idx] > 0.0 and rpm_log[idx] > 0.0 and du_dt < 50.0:
            v_key = voltages[insert_index(voltages, u_log[idx])]
            cl_bins[v_key].append((fr_log[idx] * fra_log[idx] - 1.0) * (u_log[idx] / v_key))

    cl_err = []
    for v in voltages:
        vals = cl_bins[v]
        if len(vals) > 5:
            m = sum(vals) / len(vals)
            md = mode_apache(vals)
            cl_err.append((m + sum(md)) / (1 + len(md)))
        else:
            cl_err.append(0.0)
    cl_tmp = list(cl_err)
    for i in range(3, len(cl_tmp) - 2):
        cl_err[i] = sum(cl_tmp[i - 2:i + 3]) / 5.0
    mlhfm_cl_raw = [round(max(0.0, mlhfm_stock[i] * (cl_err[i] + 1.0)) / 0.1) for i in range(512)]
    for i, r in enumerate(mlhfm_cl_raw):
        put_u16(img, 0x14254 + 2 * i, r)
    print(f"[Step 2] CL MLHFM sha256={sha256(bytes(img[0x14254:0x14254 + 1024]))}")
    print(f"         CL spots (100,110,120): {[(i, mlhfm_stock_raw[i], mlhfm_cl_raw[i]) for i in (100,110,120)]}")

    # ── Step 3: Open Loop MLHFM on the draft parent's (stock) curve ───────
    # One MAF write calculates from the parent's curve, so this replaces Step 2's words rather than building on them.
    ol = parse_me7_csv(OL_LOG)
    pulls, pairing = measured_pulls(OL_LOG, AFR_LOG, ol["TimeStamp"], ol["nmot"], ol["wdkba"], ol["B_lr"])
    print(f"[Step 3] pairing: {pairing}")

    ol_bins = {v: [] for v in voltages}
    for start, end, afr in pulls:
        for j, v in enumerate(voltages):
            lo = voltages[j - 1] if j > 0 else v - 0.0001
            hi = voltages[j + 1] if j < len(voltages) - 1 else v + 0.0001
            for i in range(start, end):
                if not lo < ol["uhfm_w"][i] <= hi:
                    continue
                if i == start or i == end - 1:
                    ol_bins[v].append(float("nan"))
                elif afr[i - start] is not None:
                    raw = afr[i - start] / 14.7 * (ol["fr_w"][i] * ol["fra_w"][i])
                    ol_bins[v].append(raw / ol["lamsbg_w"][i] - 1.0)

    ol_err = []
    for v in voltages:
        vals = ol_bins[v]
        if not vals or any(math.isnan(x) for x in vals):
            ol_err.append(float("nan"))
        else:
            m = sum(vals) / len(vals)
            md = mode_apache(vals)
            ol_err.append((m + sum(md)) / (1 + len(md)))
    found_start, last_valid = False, -1
    for i, val in enumerate(ol_err):
        if math.isnan(val) and not found_start: ol_err[i] = 0.0
        elif not math.isnan(val) and not found_start: found_start, last_valid = True, i
        elif math.isnan(val): ol_err[i] = ol_err[last_valid]
        else: last_valid = i
    ol_tmp = list(ol_err)
    for i in range(3, len(ol_tmp) - 2):
        ol_err[i] = sum(ol_tmp[i - 2:i + 3]) / 5.0

    mlhfm_ol_raw = [round(max(0.0, mlhfm_stock[i] * (ol_err[i] + 1.0)) / 0.1) for i in range(512)]
    for i, r in enumerate(mlhfm_ol_raw):
        put_u16(img, 0x14254 + 2 * i, r)
    print(f"[Step 3] OL MLHFM sha256={sha256(bytes(img[0x14254:0x14254 + 1024]))}")
    print(f"         OL spots (100,250,300,350,400,450): {[(i, mlhfm_stock_raw[i], mlhfm_ol_raw[i]) for i in (100,250,300,350,400,450)]}")

    # ── Step 11: the KFLDIMX x-axis LDRPID writes, with boost at 20 C (the page's default) ──
    # derive_ldrpid_w4.py holds the axis rule. Here each row's boost over ambient is brought to 20 C by the
    # Kelvin ratio of ME7's mass-flow law, sqrt(tnorm / tans), and LDIATA is read at 20 C to match.
    import derive_ldrpid_w4 as w4
    as_logged = w4.me7_samples

    def at_20c(path):
        for number, wdkba, nmot, pvd, pus, duty, req, plsolr, plgru, tans, *rest in as_logged(path):
            boost = (pvd - pus) / math.sqrt(293.15 / (tans + 273.15))
            yield (number, wdkba, nmot, pus + boost, pus, duty, req, plsolr, plgru, 20.0, *rest)

    w4.me7_samples = at_20c
    # The session types 31.62 psi at 5000 rpm and 80 %. At 20 C that row holds 31.92 and 31.94 psi at less duty, so it still
    # does not rise and keeps the BIN's values: the edit moves nothing here.
    stock_pair = (*next(p for p in w4.pairs() if p[0] == "551M stock")[:4], [])
    _, _, blocks = w4.derive(stock_pair, lambda name: w4.ROOT / name)
    w4.me7_samples = as_logged
    ldrpid_imx_x_words = [int(w) for w in re.findall(r"\d+", dict(blocks)["newImxX"][-1])]
    print(f"\n[Step 11] LDRPID's new KFLDIMX x-axis, boost at 20 C: {ldrpid_imx_x_words}")

    # ── Step 12: Optimizer KFLDIMX chained AFTER LDRPID writes KFLDIMX x-axis ──
    imx_y = [u16(img, 0x12AE2 + 2 * i) * 0.25 for i in range(16)]
    ldrpid_imx_x = [w * 0.039063 for w in ldrpid_imx_x_words]
    # What the ECU adds to KFLDIMX itself comes off each logged duty: KFLDIOPU at pus_w and LDIATA at tans (no KFLDIWL
    # or KFLDIBS in this definition, and these logs hold no ldimxr_w). The steady duty is read as logged, not at 20 C.
    doc = w4.XdfDocument(XDF_PATH)
    kfldiopu = w4.read_table_2d(doc.find_symbol_table("KFLDIOPU", 2), bytes(img), orient_rpm_on_y=True)
    ldiata = w4.read_table_1d(doc.find_symbol_table("LDIATA", 1), bytes(img))
    half = max(kfldiopu[0]) < 650.0
    assert doc.find_symbol_table("KFLDIWL", 2) is None and doc.find_symbol_table("KFLDIBS", 2) is None

    wot_rows = []
    for lp in WOT_LOGS:
        c = parse_me7_csv(lp)
        assert "ldimxr_w" not in c
        has_plsolr = "plsolr_w" in c
        for i in range(len(c["nmot"])):
            if c["wdkba"][i] >= 80.0:
                plsolr = c["plsolr_w"][i] if has_plsolr else (c["pssol_w"][i] - c["pus_w"][i])
                added = (w4.lookup_2d(*kfldiopu, c["pus_w"][i] * (0.5 if half else 1.0), c["nmot"][i])
                         + w4.lookup_1d(*ldiata, c["tans"][i]))
                net = min(max(c["ldtvm"][i] - added, 0.0), 100.0)
                wot_rows.append((c["nmot"][i], c["pssol_w"][i], c["pvdks_w"][i], c["pus_w"][i], net, plsolr))
    tracking = [r for r in wot_rows if abs(r[1] - r[2]) <= 50.0 and r[2] > r[3]]

    cell_duties = {}
    for rpm, pssol, pvdks, pus, net, plsolr in tracking:
        ri = insert_index(imx_y, rpm)
        ci = insert_index(ldrpid_imx_x, plsolr)
        cell_duties.setdefault((ri, ci), []).append(net)

    print("\n[Step 12] ME7 Optimizer KFLDIMX cells ON LDRPID's new x-axis (overhead 8%, the ECU's corrections off):")
    for (ri, ci), duties in sorted(cell_duties.items()):
        mx = max(duties)
        mn = sum(duties) / len(duties)
        w8 = round(min(100.0, mx * 1.08) / 0.005)
        print(f"  ({ri:2d},{ci}) rpm={imx_y[ri]:4.0f} x={ldrpid_imx_x[ci]:7.2f} hPa n={len(duties):2d} max={mx:6.2f} mean={mn:6.2f} raw8={w8}")


if __name__ == "__main__":
    main()
