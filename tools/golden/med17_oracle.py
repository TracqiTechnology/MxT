#!/usr/bin/env python3
"""
Independent MED17 golden-data oracle.

This intentionally does not import or invoke MxT production code.  It reads the
raw DS1 CSV files, applies the documented PFI, fuel-trim, and LDRPID equations,
and writes deterministic JSON fixtures consumed by the Kotlin acceptance tests.

Golden files are review artifacts.  This script is never run by the normal test
task and never overwrites a golden unless --output is supplied explicitly.
"""

from __future__ import annotations

import argparse
import bisect
import csv
import hashlib
import json
import math
import statistics
from pathlib import Path
from typing import Any, Iterable


PFI_RPM = [1000.0, 1500.0, 2000.0, 2500.0, 3000.0, 3500.0,
           4000.0, 4500.0, 5000.0, 5500.0, 6000.0, 6500.0, 7000.0]
PFI_LOAD = [20.0, 40.0, 60.0, 80.0, 100.0, 120.0, 140.0, 160.0, 180.0, 200.0]
DEFAULT_RPM = [1000.0, 2000.0, 3000.0, 4000.0, 4500.0,
               5000.0, 5500.0, 6000.0, 6500.0, 7000.0]
DEFAULT_PFI = [30.0, 40.0, 50.0, 58.0, 60.0, 60.0, 60.0, 55.0, 35.0, 20.0]

FUEL_RPM = [750.0, 1000.0, 1500.0, 2000.0, 2500.0, 3000.0,
            3500.0, 4000.0, 4500.0, 5000.0, 5500.0, 6000.0, 6500.0, 7000.0]
FUEL_LOAD = [10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0,
             80.0, 90.0, 100.0, 120.0, 150.0, 180.0, 200.0]

LDR_RPM = [3000.0, 4000.0, 5000.0, 5500.0, 6000.0, 6500.0, 7000.0, 7500.0]
LDR_DUTY = [10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0, 80.0, 90.0, 95.0]
KFLDIMX_NATIVE_X = [200.0, 400.0, 600.0, 800.0, 1000.0, 1200.0]

SIGNALS = {
    "time": "TIME",
    "rpm": "nmot_w",
    "load": "rl_w",
    "pfi": "InjSys_facPrtnPfiTar",
    "pfi_unlimited": "InjSys_facPrtnPfiSpUnlimModNew",
    "stft": "frm_w",
    "stft_alt": "fr_w",
    "ltft": "fra_w",
    "ltft_alt": "longft1_w",
    "closed_loop": "B_lr",
    "closed_loop_continuous": "B_lrs",
    "lambda_request": "lamsbg_w",
    "coolant": "tmot",
    # Bug #6: additive adaptation, logged fuel mass, map switch, contamination
    "rka": "rka_w",
    "rk": "rk_w",
    "mapswitch": "mapswitch",
    "fuel_cut": "B_sa",
    "purge_active": "B_te",
    "purge_rate": "tateout_w",
    "purge_fuel_share": "ftead_w",
    "full_load": "B_vl",
    "cat_heating": "B_lamkh",
    "transient_active": "B_ukg",
    "transient_mass": "rkukg_w",
    "held_min": "B_lamsmn",
    "held_strategy": "B_lrmsbs",
    "throttle": "wdkba",
    "baro": "pu_w",
    "wgdc": "tvldste_w",
    "wgdc_alt": "ldtvm_w",
    "boost_actual": "psrg_w",
    "boost_pre_throttle": "pvdg1_w",
    "boost_requested": "pvds_w",
    "di_time": "ti_l",
    "di_time_alt": "ti_b1_gdi",
    "di_time_first": "ti1a_l",
    "pfi_time": "te_l",
    "pfi_time_alt": "ti_b1_pfi",
}


def finite(value: float | None) -> bool:
    return value is not None and math.isfinite(value)


def parse_float(value: str | None) -> float | None:
    if value is None or not value.strip():
        return None
    try:
        return float(value.strip())
    except ValueError:
        return None


def signal_name(raw: str) -> str:
    groups: list[str] = []
    start = 0
    while True:
        left = raw.find("(", start)
        if left < 0:
            break
        right = raw.find(")", left + 1)
        if right < 0:
            break
        groups.append(raw[left + 1:right])
        start = right + 1
    if len(groups) >= 2:
        return groups[-2]
    if len(groups) == 1:
        return groups[0]
    return raw.strip()


def read_ds1(path: Path) -> dict[str, list[float]]:
    with path.open(newline="", encoding="utf-8-sig") as handle:
        rows = list(csv.reader(handle))
    if not rows:
        return {}
    header_index = 1 if rows[0] and any(
        marker in rows[0][0] for marker in ("firmware", "DS1", "MED17")
    ) else 0
    headers = rows[header_index]
    indices: dict[str, int] = {}
    for index, raw in enumerate(headers):
        name = signal_name(raw.strip())
        for key, expected in SIGNALS.items():
            if name == expected or raw.strip() == expected:
                indices[key] = index
        if raw.strip().startswith("Time(") or raw.strip() == "Time":
            indices["time"] = index

    result = {key: [] for key in SIGNALS}
    for raw_row in rows[header_index + 1:]:
        for key, index in indices.items():
            result[key].append(
                parse_float(raw_row[index]) if index < len(raw_row) else None
            )
    return in_seconds(result)


def in_seconds(data: dict[str, list[float]]) -> dict[str, list[float]]:
    """Some DS1 logs write milliseconds under Time(s) (issue #463): a sample every
    few to a few tens of milliseconds, so the column steps by 3 to 100 per row."""
    times = [t for t in data.get("time", []) if finite(t)]
    steps = [b - a for a, b in zip(times, times[1:]) if b > a]
    if steps and 3.0 <= statistics.median(steps) <= 100.0:
        data["time"] = [None if t is None else t / 1000.0 for t in data["time"]]
    return data


def rows_for(data: dict[str, list[float]], required: Iterable[str],
             optional: Iterable[str] = ()) -> list[dict[str, float | None]]:
    required = list(required)
    optional = list(optional)
    if any(not data.get(key) for key in required):
        return []
    size = min(len(data[key]) for key in required)
    output = []
    for index in range(size):
        row = {key: data[key][index] for key in required}
        if any(value is None for value in row.values()):
            continue
        for key in optional:
            values = data.get(key, [])
            row[key] = values[index] if index < len(values) else None
        output.append(row)
    return output


def interpolated_weights(value: float, bins: list[float]) -> list[tuple[int, float]]:
    if len(bins) <= 1:
        return [(0, 1.0)]
    if value <= bins[0]:
        return [(0, 1.0)]
    if value >= bins[-1]:
        return [(len(bins) - 1, 1.0)]
    hi = bisect.bisect_left(bins, value)
    lo = hi - 1
    span = bins[hi] - bins[lo]
    if span <= 0.0:
        return [(lo, 1.0)]
    fraction = (value - bins[lo]) / span
    if fraction < 1e-9:
        return [(lo, 1.0)]
    if fraction > 1.0 - 1e-9:
        return [(hi, 1.0)]
    return [(lo, 1.0 - fraction), (hi, fraction)]


def interpolate_clamped(value: float, xs: list[float], ys: list[float]) -> float:
    if value <= xs[0]:
        return ys[0]
    if value >= xs[-1]:
        return ys[-1]
    hi = bisect.bisect_right(xs, value)
    lo = hi - 1
    fraction = (value - xs[lo]) / (xs[hi] - xs[lo])
    return ys[lo] + fraction * (ys[hi] - ys[lo])


def pfi_oracle(data: dict[str, list[float]]) -> dict[str, Any]:
    parsed = []
    source_size = min(len(data.get("time", [])), len(data.get("rpm", [])))
    throttle_col = data.get("throttle", [])
    fuel_cut_col = data.get("fuel_cut", [])
    di_col = data.get("di_time") or data.get("di_time_alt") or data.get("di_time_first") or []
    pfi_t_col = data.get("pfi_time") or data.get("pfi_time_alt") or []
    for index in range(source_size):
        time = data["time"][index]
        rpm = data["rpm"][index]
        primary = data.get("pfi", [])
        fallback = data.get("pfi_unlimited", [])
        pfi = primary[index] if index < len(primary) else None
        if pfi is None and index < len(fallback):
            pfi = fallback[index]
        if time is None or rpm is None or pfi is None:
            continue
        load = data.get("load", [])
        parsed.append({
            "rpm": rpm,
            "pfi": pfi,
            "load": load[index] if index < len(load) else None,
            "throttle": throttle_col[index] if index < len(throttle_col) else None,
            "fuel_cut": fuel_cut_col[index] if index < len(fuel_cut_col) else None,
            "di_time": di_col[index] if index < len(di_col) else None,
            "pfi_time": pfi_t_col[index] if index < len(pfi_t_col) else None,
        })

    def is_fuel_cut(row: dict[str, Any]) -> bool:
        b_sa = row["fuel_cut"]
        if finite(b_sa) and b_sa > 0.5:
            return True
        di_t, pfi_t = row["di_time"], row["pfi_time"]
        if finite(di_t) and finite(pfi_t) and di_t <= 0.05 and pfi_t <= 0.05:
            return True
        return False

    sums = [[0.0 for _ in PFI_LOAD] for _ in PFI_RPM]
    weights = [[0.0 for _ in PFI_LOAD] for _ in PFI_RPM]
    counts = [[0 for _ in PFI_LOAD] for _ in PFI_RPM]
    valid = 0
    for row in parsed:
        rpm, load, pfi = row["rpm"], row["load"], row["pfi"]
        if (not finite(rpm) or not finite(load) or not finite(pfi)
                or rpm <= 0.0 or load <= 0.0 or pfi < 0.0 or pfi > 1.0
                or is_fuel_cut(row)):
            continue
        valid += 1
        for rpm_index, rpm_weight in interpolated_weights(rpm, PFI_RPM):
            for load_index, load_weight in interpolated_weights(load, PFI_LOAD):
                weight = rpm_weight * load_weight
                sums[rpm_index][load_index] += pfi * weight
                weights[rpm_index][load_index] += weight
                counts[rpm_index][load_index] += 1

    values = [[math.nan for _ in PFI_LOAD] for _ in PFI_RPM]
    for row in range(len(PFI_RPM)):
        for column in range(len(PFI_LOAD)):
            if weights[row][column] > 0.0:
                values[row][column] = max(
                    0.0, min(100.0, sums[row][column] / weights[row][column] * 100.0)
                )

    fallback = [interpolate_clamped(rpm, DEFAULT_RPM, DEFAULT_PFI) for rpm in PFI_RPM]
    for row in range(len(PFI_RPM)):
        for column in range(len(PFI_LOAD)):
            if counts[row][column] != 0:
                continue
            neighbours = []
            if row > 0 and counts[row - 1][column] > 0:
                neighbours.append(values[row - 1][column])
            if row + 1 < len(PFI_RPM) and counts[row + 1][column] > 0:
                neighbours.append(values[row + 1][column])
            if column > 0 and counts[row][column - 1] > 0:
                neighbours.append(values[row][column - 1])
            if column + 1 < len(PFI_LOAD) and counts[row][column + 1] > 0:
                neighbours.append(values[row][column + 1])
            values[row][column] = sum(neighbours) / len(neighbours) if neighbours else fallback[row]

    provenance = []
    for row in range(len(PFI_RPM)):
        provenance_row = []
        for column in range(len(PFI_LOAD)):
            measured_neighbour = (
                (row > 0 and counts[row - 1][column] > 0)
                or (row + 1 < len(PFI_RPM) and counts[row + 1][column] > 0)
                or (column > 0 and counts[row][column - 1] > 0)
                or (column + 1 < len(PFI_LOAD) and counts[row][column + 1] > 0)
            )
            provenance_row.append(
                "MEASURED" if counts[row][column] > 0
                else "INTERPOLATED" if measured_neighbour
                else "DEFAULT_CURVE"
            )
        provenance.append(provenance_row)

    has_wot = any(
        finite(row["rpm"]) and finite(row["pfi"]) and row["rpm"] > 0.0 and 0.0 <= row["pfi"] <= 1.0
        and finite(row["throttle"]) and row["throttle"] >= 80.0 and not is_fuel_cut(row)
        for row in parsed
    )
    buckets: dict[int, list[float]] = {}
    for row in parsed:
        rpm, pfi = row["rpm"], row["pfi"]
        if not (finite(rpm) and finite(pfi) and rpm > 0.0 and 0.0 <= pfi <= 1.0):
            continue
        if is_fuel_cut(row):
            continue
        if has_wot and (not finite(row["throttle"]) or row["throttle"] < 80.0):
            continue
        key = int(rpm / 500) * 500
        buckets.setdefault(key, []).append(pfi)

    return {
        "rpmAxis": PFI_RPM,
        "loadAxis": PFI_LOAD,
        "totalSamples": valid,
        "values": values,
        "counts": counts,
        "effectiveWeights": weights,
        "provenance": provenance,
        "loggedRpmAxis": [float(key) for key in sorted(buckets)],
        "loggedPfiPercent": [
            sum(buckets[key]) / len(buckets[key]) * 100.0 for key in sorted(buckets)
        ],
    }


# ── Bug #6 operational constants (mirror FuelTrimAnalyzer) ──────────
SA_SETTLE_SECONDS = 2.0
LAMBDA_SETTLE_SECONDS = 2.0
ORA_MAX_RPM = 1200.0
ORA_MAX_LOAD_PCT = 30.0
RKA_MIN_RK = 1.0
RKUKG_MAX_ABS_PCT = 1.0
FTEAD_MAX = 0.02
# Funktionsrahmen MED17.1.62 (function LRAEB), start values:
ADAPTATION_MIN_COOLANT_C = 65.0          # TMRAA: adaptation needs tmot above it
LAMBDA_MAX_DEVIATION = 0.02              # LAMGAMN 0.98 < setpoint < LAMGAMX 1.02
# KLTONLRALAF / KLTONLRALAM: seconds outside the range -> re-enable delay in s
LAMBDA_DELAY_CURVE = ((1.0, 1.0), (5.0, 3.0), (15.0, 5.0))

FUEL_TRIM_ROW_KEYS = (
    "closed_loop", "closed_loop_continuous", "lambda_request", "coolant",
    "rka", "rk", "fuel_cut", "purge_active", "purge_rate", "purge_fuel_share",
    "full_load", "cat_heating", "transient_active", "transient_mass",
    "held_min", "held_strategy",
)

# Slow DS1 channels: sample-and-held (mirrors FuelTrimAnalyzer.sampleAndHold —
# Admiral ruling 4). Fast channels (nmot_w, rl_w, frm_w/fr_w, lamsoni_w, rk_w)
# stay unheld. The oracle sees one source file, so one hold segment.
FUEL_TRIM_HELD_KEYS = (
    "ltft", "ltft_alt", "rka", "coolant", "lambda_request",
    "closed_loop", "closed_loop_continuous", "fuel_cut",
    "purge_active", "purge_rate", "purge_fuel_share",
    "full_load", "cat_heating", "transient_active", "transient_mass",
    "held_min", "held_strategy",
)


def sample_and_hold(values: list[float]) -> list[float]:
    """Rows between samples take the last known value; rows before the first
    sample stay None (UNKNOWN)."""
    held = []
    last = None
    for value in values:
        if finite(value):
            last = value
        held.append(last)
    return held


def fuel_trim_rows(data: dict[str, list[float]]) -> list[dict[str, float | None]]:
    size = min(len(data.get("time", [])), len(data.get("rpm", [])),
               len(data.get("load", [])))
    rows = []
    for index in range(size):
        time, rpm, load = data["time"][index], data["rpm"][index], data["load"][index]
        if time is None or rpm is None or load is None:
            continue
        stft_values = data.get("stft", [])
        stft_alt_values = data.get("stft_alt", [])
        ltft_values = data.get("ltft", [])
        ltft_alt_values = data.get("ltft_alt", [])
        stft = stft_values[index] if index < len(stft_values) else None
        if stft is None and index < len(stft_alt_values):
            stft = stft_alt_values[index]
        ltft = ltft_values[index] if index < len(ltft_values) else None
        if ltft is None and index < len(ltft_alt_values):
            ltft = ltft_alt_values[index]
        if stft is None and ltft is None:
            continue
        row: dict[str, float | None] = {
            "time": time, "rpm": rpm, "load": load, "stft": stft, "ltft": ltft
        }
        for key in FUEL_TRIM_ROW_KEYS:
            values = data.get(key, [])
            row[key] = values[index] if index < len(values) else None
        rows.append(row)
    return rows


def channel_present(data: dict[str, list[float]], key: str) -> bool:
    return any(finite(value) for value in data.get(key, []))


def weighted_median(contributions: list[tuple[float, float]], total_weight: float) -> float:
    """Mirror FuelTrimAnalyzer.weightedMedian (midpoint on an exact tie)."""
    if not contributions:
        return 0.0
    if len(contributions) == 1:
        return contributions[0][0]
    ordered = sorted(contributions, key=lambda item: item[0])
    half = total_weight / 2.0
    cumulative = 0.0
    for k, (value, weight) in enumerate(ordered):
        cumulative += weight
        if cumulative >= half - 1e-12:
            if abs(cumulative - half) <= 1e-12 and k + 1 < len(ordered):
                return (value + ordered[k + 1][0]) / 2.0
            return value
    return ordered[-1][0]


def reenable_delay(seconds_outside: float) -> float:
    xs = [x for x, _ in LAMBDA_DELAY_CURVE]
    ys = [y for _, y in LAMBDA_DELAY_CURVE]
    if seconds_outside <= xs[0]:
        return ys[0]
    if seconds_outside >= xs[-1]:
        return ys[-1]
    k = bisect.bisect_left(xs, seconds_outside)
    share = (seconds_outside - xs[k - 1]) / (xs[k] - xs[k - 1])
    return ys[k - 1] + share * (ys[k] - ys[k - 1])


def fuel_trim_oracle(data: dict[str, list[float]]) -> dict[str, Any]:
    """Bug #6 rules: product of trims incl. the additive rka term, contamination
    filters (each only when its own channel is logged — no proxies), settle
    windows, and a weighted-median/Huber robust estimator instead of the
    whole-cell std-dev reject. Slow channels are sample-and-held per file
    (Admiral ruling 4) before any row is built."""
    data = dict(data)
    for key in FUEL_TRIM_HELD_KEYS:
        if key in data:
            data[key] = sample_and_hold(data[key])
    rows = fuel_trim_rows(data)

    # LTFT source for the whole file (single-file oracle): fra_w when logged,
    # else the longft1_w fallback, which already contains rka — never double count.
    ltft_from_longft = (not channel_present(data, "ltft")
                        and channel_present(data, "ltft_alt"))

    closed_loop_key = ("closed_loop" if channel_present(data, "closed_loop")
                       else "closed_loop_continuous"
                       if channel_present(data, "closed_loop_continuous") else None)
    purge_key = next((key for key in ("purge_active", "purge_rate", "purge_fuel_share")
                      if channel_present(data, key)), None)
    transient_key = next((key for key in ("transient_active", "transient_mass")
                          if channel_present(data, key)), None)
    held_present = (channel_present(data, "held_min")
                    or channel_present(data, "held_strategy"))
    rka_present = channel_present(data, "rka")

    def stat(label, key_names, present, channel=None):
        return {"label": label, "channelUsed": channel, "channelPresent": present,
                "samplesRemoved": 0, "_keys": key_names}

    closed_loop_channel = SIGNALS[closed_loop_key] if closed_loop_key else None
    held_channel = None
    if channel_present(data, "held_min") and channel_present(data, "held_strategy"):
        held_channel = "B_lamsmn/B_lrmsbs"
    elif channel_present(data, "held_min"):
        held_channel = "B_lamsmn"
    elif channel_present(data, "held_strategy"):
        held_channel = "B_lrmsbs"

    stats = {
        "warm_engine": stat(f"Warm engine (tmot > {ADAPTATION_MIN_COOLANT_C} °C)", None,
                            channel_present(data, "coolant"),
                            "tmot" if channel_present(data, "coolant") else None),
        "closed_loop": stat("Closed loop", None, closed_loop_key is not None, closed_loop_channel),
        "lambda_settle": stat(f"Lambda control settle {LAMBDA_SETTLE_SECONDS} s (stands for TVLRA)", None,
                              closed_loop_key is not None, closed_loop_channel),
        "lambda_request": stat("Lambda request", None,
                               channel_present(data, "lambda_request"),
                               "lamsbg_w" if channel_present(data, "lambda_request") else None),
        "lambda_delay": stat("Lambda re-enable delay (KLTONLRALAF/M)", None,
                             channel_present(data, "lambda_request"),
                             "lamsbg_w" if channel_present(data, "lambda_request") else None),
        "fuel_cut": stat("Fuel cut", None, channel_present(data, "fuel_cut"),
                         "B_sa" if channel_present(data, "fuel_cut") else None),
        "fuel_cut_settle": stat(f"Fuel cut settle {SA_SETTLE_SECONDS} s (stands for IMLSALR)", None,
                                channel_present(data, "fuel_cut"),
                                "B_sa" if channel_present(data, "fuel_cut") else None),
        "purge": stat("Canister purge", None, purge_key is not None,
                      SIGNALS[purge_key] if purge_key else None),
        "full_load": stat("Full-load enrichment", None, channel_present(data, "full_load"),
                          "B_vl" if channel_present(data, "full_load") else None),
        "cat_heating": stat("Catalyst heating", None, channel_present(data, "cat_heating"),
                            "B_lamkh" if channel_present(data, "cat_heating") else None),
        "transient_comp": stat("Transient compensation", None, transient_key is not None,
                               SIGNALS[transient_key] if transient_key else None),
        "controller_held": stat("Controller held", None, held_present, held_channel),
        "rpm_transient": stat("RPM transient", None, True, "nmot_w"),
        "missing_trim": stat("Missing trim value", None, True, None),
    }

    # Settle windows (single source file — one segment)
    sa_settle_excluded = [False] * len(rows)
    lambda_settle_excluded = [False] * len(rows)
    previous_sa = None
    last_sa_fall = None
    previous_cl = None
    cl_rise = None
    for index, row in enumerate(rows):
        t = row["time"] if finite(row["time"]) else None
        if t is None:
            continue
        sa = row["fuel_cut"] if finite(row["fuel_cut"]) else None
        if sa is not None:
            if previous_sa is not None and previous_sa != 0.0 and sa == 0.0:
                last_sa_fall = t
            if sa == 0.0 and last_sa_fall is not None and t - last_sa_fall < SA_SETTLE_SECONDS:
                sa_settle_excluded[index] = True
            previous_sa = sa
        cl = (row[closed_loop_key] if closed_loop_key and finite(row[closed_loop_key])
              else None)
        if cl is not None:
            if cl == 1.0 and previous_cl is not None and previous_cl != 1.0:
                cl_rise = t
            if cl == 1.0 and cl_rise is not None and t - cl_rise < LAMBDA_SETTLE_SECONDS:
                lambda_settle_excluded[index] = True
            previous_cl = cl

    # Rows that follow a lambda-setpoint excursion too closely
    lambda_delay_excluded = [False] * len(rows)
    left_at = None
    enabled_at = -math.inf
    for index, row in enumerate(rows):
        t, setpoint = row["time"], row["lambda_request"]
        if not finite(t) or not finite(setpoint):
            continue
        if abs(setpoint - 1.0) >= LAMBDA_MAX_DEVIATION:
            left_at = t if left_at is None else left_at
            continue
        if left_at is not None:
            enabled_at = t + reenable_delay(t - left_at)
            left_at = None
        lambda_delay_excluded[index] = t < enabled_at

    sums = [[0.0 for _ in FUEL_LOAD] for _ in FUEL_RPM]
    sum_squares = [[0.0 for _ in FUEL_LOAD] for _ in FUEL_RPM]
    weights = [[0.0 for _ in FUEL_LOAD] for _ in FUEL_RPM]
    counts = [[0 for _ in FUEL_LOAD] for _ in FUEL_RPM]
    contributions = [[[] for _ in FUEL_LOAD] for _ in FUEL_RPM]
    additive_suspect = [[False for _ in FUEL_LOAD] for _ in FUEL_RPM]
    additive_unknown = [[False for _ in FUEL_LOAD] for _ in FUEL_RPM]
    additive_known = [[False for _ in FUEL_LOAD] for _ in FUEL_RPM]
    filtered = 0
    transient_filtered = 0

    # In a log with tmot, a row before the first sample is not known warm.
    coolant_logged = channel_present(data, "coolant")
    for index, row in enumerate(rows):
        if coolant_logged and not (finite(row["coolant"])
                                   and row["coolant"] > ADAPTATION_MIN_COOLANT_C):
            stats["warm_engine"]["samplesRemoved"] += 1
            filtered += 1
            continue
        closed_loop = row[closed_loop_key] if closed_loop_key else None
        if finite(closed_loop) and closed_loop != 1.0:
            stats["closed_loop"]["samplesRemoved"] += 1
            filtered += 1
            continue
        if lambda_settle_excluded[index]:
            stats["lambda_settle"]["samplesRemoved"] += 1
            filtered += 1
            continue
        requested_lambda = row["lambda_request"]
        if finite(requested_lambda) and abs(requested_lambda - 1.0) >= LAMBDA_MAX_DEVIATION:
            stats["lambda_request"]["samplesRemoved"] += 1
            filtered += 1
            continue
        if lambda_delay_excluded[index]:
            stats["lambda_delay"]["samplesRemoved"] += 1
            filtered += 1
            continue
        if finite(row["fuel_cut"]) and row["fuel_cut"] != 0.0:
            stats["fuel_cut"]["samplesRemoved"] += 1
            filtered += 1
            continue
        if sa_settle_excluded[index]:
            stats["fuel_cut_settle"]["samplesRemoved"] += 1
            filtered += 1
            continue
        purge_active = False
        if purge_key == "purge_active":
            purge_active = finite(row["purge_active"]) and row["purge_active"] != 0.0
        elif purge_key == "purge_rate":
            purge_active = finite(row["purge_rate"]) and row["purge_rate"] > 0.0
        elif purge_key == "purge_fuel_share":
            purge_active = (finite(row["purge_fuel_share"])
                            and row["purge_fuel_share"] > FTEAD_MAX)
        if purge_active:
            stats["purge"]["samplesRemoved"] += 1
            filtered += 1
            continue
        if finite(row["full_load"]) and row["full_load"] != 0.0:
            stats["full_load"]["samplesRemoved"] += 1
            filtered += 1
            continue
        if finite(row["cat_heating"]) and row["cat_heating"] != 0.0:
            stats["cat_heating"]["samplesRemoved"] += 1
            filtered += 1
            continue
        transient_active = False
        if transient_key == "transient_active":
            transient_active = (finite(row["transient_active"])
                                and row["transient_active"] != 0.0)
        elif transient_key == "transient_mass":
            transient_active = (finite(row["transient_mass"])
                                and abs(row["transient_mass"]) > RKUKG_MAX_ABS_PCT)
        if transient_active:
            stats["transient_comp"]["samplesRemoved"] += 1
            filtered += 1
            continue
        held = ((finite(row["held_min"]) and row["held_min"] != 0.0)
                or (finite(row["held_strategy"]) and row["held_strategy"] != 0.0))
        if held:
            stats["controller_held"]["samplesRemoved"] += 1
            filtered += 1
            continue
        if index > 0:
            previous = rows[index - 1]
            if (finite(previous["time"]) and finite(row["time"])
                    and row["time"] > previous["time"]):
                rate = abs(row["rpm"] - previous["rpm"]) / (row["time"] - previous["time"])
                if rate > 1000.0:
                    stats["rpm_transient"]["samplesRemoved"] += 1
                    transient_filtered += 1
                    continue
        stft = row["stft"] if finite(row["stft"]) else None
        ltft = row["ltft"] if finite(row["ltft"]) else None
        if stft is None and ltft is None:
            stats["missing_trim"]["samplesRemoved"] += 1
            filtered += 1
            continue

        # Bug #6: additive-then-multiplicative product. rka is sample-and-held;
        # None here means UNKNOWN (channel absent, or row precedes its first sample).
        rka = row["rka"] if finite(row["rka"]) else None
        rk = row["rk"] if finite(row["rk"]) else None
        rka_known = rka_present and rka is not None
        # rka == 0 gives a term of exactly 1 whatever rk is.
        if (rka_known and rka != 0.0 and not ltft_from_longft
                and rk is not None and rk >= RKA_MIN_RK):
            rka_term = (rk + rka) / rk
        else:
            rka_term = 1.0
        # Admiral ruling 4: UNKNOWN-rka rows mark a cell only when the cell has
        # no known-rka contribution; a known nonzero rka that cannot be
        # normalised (rk missing / below RKA_MIN_RK) always marks.
        row_unknown = not ltft_from_longft and ltft is not None and not rka_known
        row_uncomputable = (not ltft_from_longft and ltft is not None
                            and rka_known and rka != 0.0
                            and (rk is None or rk < RKA_MIN_RK))
        row_informed = (not ltft_from_longft and ltft is not None
                        and rka_known and not row_uncomputable)
        factor = rka_term * (stft if stft is not None else 1.0) * (
            ltft if ltft is not None else 1.0)
        trim = (factor - 1.0) * 100.0

        for rpm_index, rpm_weight in interpolated_weights(row["rpm"], FUEL_RPM):
            for load_index, load_weight in interpolated_weights(row["load"], FUEL_LOAD):
                weight = rpm_weight * load_weight
                sums[rpm_index][load_index] += trim * weight
                sum_squares[rpm_index][load_index] += trim * trim * weight
                weights[rpm_index][load_index] += weight
                counts[rpm_index][load_index] += 1
                contributions[rpm_index][load_index].append((trim, weight))
                if row_uncomputable:
                    additive_suspect[rpm_index][load_index] = True
                if row_unknown:
                    additive_unknown[rpm_index][load_index] = True
                if row_informed:
                    additive_known[rpm_index][load_index] = True

    corrections = [[0.0 for _ in FUEL_LOAD] for _ in FUEL_RPM]
    diagnostics = []
    bins_with_data = 0
    bins_rejected = 0
    for row in range(len(FUEL_RPM)):
        diagnostic_row = []
        for column in range(len(FUEL_LOAD)):
            count, weight = counts[row][column], weights[row][column]
            if weight > 0.0:
                bins_with_data += 1
            if count == 0 or weight <= 0.0:
                diagnostic_row.append({
                    "sampleCount": 0, "mean": 0.0, "stdDev": 0.0,
                    "correction": 0.0, "effectiveWeight": 0.0,
                    "rejected": True, "reason": "no samples",
                    "outlierDownweighted": 0, "additiveSuspect": False,
                })
                continue
            raw_mean = sums[row][column] / weight
            variance = sum_squares[row][column] / weight - raw_mean * raw_mean
            std_dev = math.sqrt(max(0.0, variance))

            median = weighted_median(contributions[row][column], weight)
            delta = 5.0
            effective_weight = 0.0
            robust_sum = 0.0
            downweighted = 0
            for value, w in contributions[row][column]:
                deviation = abs(value - median)
                robust = 1.0 if deviation <= 1e-12 else min(1.0, delta / deviation)
                if robust < 1.0 - 1e-12:
                    downweighted += 1
                effective_weight += w * robust
                robust_sum += w * robust * value
            mean = robust_sum / effective_weight if effective_weight > 0.0 else 0.0

            if effective_weight + 1e-9 < 3.0:
                rejected, reason = True, "insufficient effective samples"
                bins_rejected += 1
            elif abs(mean) <= 3.0:
                rejected, reason = False, "within threshold"
            else:
                rejected, reason = False, None
            correction = mean if not rejected and abs(mean) > 3.0 else 0.0
            corrections[row][column] = correction
            suspect = ((additive_suspect[row][column]
                        or (additive_unknown[row][column]
                            and not additive_known[row][column]))
                       and FUEL_RPM[row] <= ORA_MAX_RPM
                       and FUEL_LOAD[column] <= ORA_MAX_LOAD_PCT)
            diagnostic_row.append({
                "sampleCount": count, "mean": mean, "stdDev": std_dev,
                "correction": correction, "effectiveWeight": effective_weight,
                "rejected": rejected, "reason": reason,
                "outlierDownweighted": downweighted, "additiveSuspect": suspect,
            })
        diagnostics.append(diagnostic_row)

    missing_channels = []
    if not channel_present(data, "coolant"):
        missing_channels.append("tmot")
    if closed_loop_key is None:
        missing_channels.append("B_lr")
    if not channel_present(data, "fuel_cut"):
        missing_channels.append("B_sa")
    if purge_key is None:
        missing_channels.append("B_te")
    if not channel_present(data, "full_load"):
        missing_channels.append("B_vl")
    if not channel_present(data, "cat_heating"):
        missing_channels.append("B_lamkh")
    if transient_key is None:
        missing_channels.append("B_ukg")
    if not held_present:
        missing_channels.append("B_lamsmn")
    if not rka_present:
        missing_channels.append("rka_w")

    switch_values = [round(value) for value in data.get("mapswitch", []) if finite(value)]
    active_map_switch = None
    if switch_values:
        histogram: dict[int, int] = {}
        for value in switch_values:
            histogram[value] = histogram.get(value, 0) + 1
        active_map_switch = max(histogram.items(), key=lambda item: item[1])[0]

    for entry in stats.values():
        entry.pop("_keys", None)

    return {
        "rpmAxis": FUEL_RPM,
        "loadAxis": FUEL_LOAD,
        "totalSamplesProcessed": len(rows),
        "samplesFilteredOut": filtered,
        "transientFilteredOut": transient_filtered,
        "binsWithData": bins_with_data,
        "binsRejected": bins_rejected,
        "corrections": corrections,
        "diagnostics": diagnostics,
        "filterStats": list(stats.values()),
        "missingChannels": missing_channels,
        "activeMapSwitch": active_map_switch,
    }


def nearest_index(values: list[float], value: float) -> int:
    index = bisect.bisect_left(values, value)
    if index >= len(values):
        return len(values) - 1
    if index > 0:
        fraction = (value - values[index - 1]) / (values[index] - values[index - 1])
        if fraction < 0.5:
            index -= 1
    return index


def ieee_div(numerator: float, denominator: float) -> float:
    """Match JVM floating-point division for zero denominators."""
    if denominator != 0.0:
        return numerator / denominator
    if numerator == 0.0:
        return math.nan
    return math.copysign(math.inf, numerator * math.copysign(1.0, denominator))


def monotone_cubic(xs: list[float], ys: list[float], value: float) -> float:
    count = len(xs)
    if count == 0:
        return 0.0
    if count == 1:
        return ys[0]
    if value <= xs[0]:
        return ys[0]
    if value >= xs[-1]:
        return ys[-1]
    if count == 2:
        fraction = ieee_div(value - xs[0], xs[1] - xs[0])
        return ys[0] + fraction * (ys[1] - ys[0])
    deltas = [ieee_div(ys[index + 1] - ys[index], xs[index + 1] - xs[index])
              for index in range(count - 1)]
    tangents = [0.0] * count
    tangents[0], tangents[-1] = deltas[0], deltas[-1]
    for index in range(1, count - 1):
        if deltas[index - 1] * deltas[index] <= 0.0:
            tangents[index] = 0.0
        else:
            tangents[index] = ieee_div(
                2.0 * deltas[index - 1] * deltas[index],
                deltas[index - 1] + deltas[index],
            )
    for index, delta in enumerate(deltas):
        if abs(delta) < 1e-30:
            tangents[index] = tangents[index + 1] = 0.0
        else:
            alpha = ieee_div(tangents[index], delta)
            beta = ieee_div(tangents[index + 1], delta)
            radius = alpha * alpha + beta * beta
            if radius > 9.0:
                scale = 3.0 / math.sqrt(radius)
                tangents[index] = scale * alpha * delta
                tangents[index + 1] = scale * beta * delta
    interval = bisect.bisect_left(xs, value) - 1
    interval = max(0, min(interval, count - 2))
    x0, x1 = xs[interval], xs[interval + 1]
    y0, y1 = ys[interval], ys[interval + 1]
    m0, m1 = tangents[interval], tangents[interval + 1]
    width = x1 - x0
    t = ieee_div(value - x0, width)
    t2, t3 = t * t, t * t * t
    return ((2 * t3 - 3 * t2 + 1) * y0
            + (t3 - 2 * t2 + t) * width * m0
            + (-2 * t3 + 3 * t2) * y1
            + (t3 - t2) * width * m1)


def ldrpid_rows(data: dict[str, list[float]]) -> list[dict[str, float]]:
    # FR MED17 LDRPID 5.3.0, APP 1.: pvd_w = f(ldtvm), pvd_w being the pressure
    # before the throttle (pvdg1_w) and ldtvm_w the controller duty. psrg_w and
    # tvldste_w only stand in for a log that does not have those columns.
    boost = "boost_pre_throttle" if data.get("boost_pre_throttle") else "boost_actual"
    duty = "wgdc_alt" if data.get("wgdc_alt") else "wgdc"
    required = ["time", "rpm", "throttle", "baro", boost, duty]
    size = min(len(data.get(key, [])) for key in required)
    rows = []
    for index in range(size):
        row = {key: data[key][index] for key in required}
        if any(value is None for value in row.values()):
            continue
        row["boost_actual"] = row[boost]
        row["wgdc"] = row[duty]
        requested_values = data.get("boost_requested", [])
        row["boost_requested"] = (
            requested_values[index] if index < len(requested_values) else None
        )
        rows.append(row)
    return rows


def interpolate_non_linear(table: list[list[float]], counts: list[list[int]]) -> None:
    for row_index, row in enumerate(table):
        filled = [index for index, count in enumerate(counts[row_index]) if count > 0]
        if not filled:
            for index in range(len(row)):
                row[index] = math.nan
            continue
        first, last = filled[0], filled[-1]
        if len(filled) >= 3:
            known_x = [LDR_DUTY[index] for index in filled]
            known_y = [row[index] for index in filled]
            for index in range(first + 1, last):
                if counts[row_index][index] == 0:
                    row[index] = monotone_cubic(known_x, known_y, LDR_DUTY[index])
        else:
            for index in range(first + 1, last):
                if counts[row_index][index] != 0:
                    continue
                left = next((candidate for candidate in reversed(filled) if candidate < index), None)
                right = next((candidate for candidate in filled if candidate > index), None)
                if left is not None and right is not None:
                    fraction = ((LDR_DUTY[index] - LDR_DUTY[left])
                                / (LDR_DUTY[right] - LDR_DUTY[left]))
                    row[index] = row[left] + fraction * (row[right] - row[left])
        # Outside the logged duty span: leave empty (NaN) — never extrapolate.
        for index in range(last + 1, len(row)):
            if counts[row_index][index] == 0:
                row[index] = math.nan
        for index in range(first):
            if counts[row_index][index] == 0:
                row[index] = math.nan
        for index in range(first, last + 1):
            if counts[row_index][index] == 0 and (
                row[index] <= 0.0 or not math.isfinite(row[index])
            ):
                row[index] = 0.1
        for index in range(first + 1, last + 1):
            if (counts[row_index][index] == 0 and math.isfinite(row[index - 1])
                    and row[index] < row[index - 1]):
                row[index] = row[index - 1] + 0.01


def never_falls(row: list[float]) -> bool:
    previous = None
    for value in row:
        if not math.isfinite(value):
            continue
        if previous is not None and value < previous:
            return False
        previous = value
    return True


def _eval_pwl(xs: list[float], ys: list[float], x: float) -> float:
    if x <= xs[0]:
        return ys[0]
    if x >= xs[-1]:
        return ys[-1]
    for i in range(1, len(xs)):
        if xs[i] > x:
            t = (x - xs[i - 1]) / (xs[i] - xs[i - 1])
            return ys[i - 1] + t * (ys[i] - ys[i - 1])
    return ys[-1]


def build_kfldimx_x_axis(
    size: int,
    flat_prefix_end: float | None,
    logged_low: float,
    logged_high: float,
    top: float,
    file_breakpoints: list[float],
    row_lines: dict[int, tuple[list[float], list[float]]],
    num_rows: int,
    duty_step: float = 0.005,
) -> list[float]:
    high = min(max(logged_high, logged_low), top)
    start = flat_prefix_end if (flat_prefix_end is not None and flat_prefix_end < logged_low) else None
    if size <= 1:
        return [start if start is not None else logged_low]
    if size == 2:
        return [start if start is not None else logged_low, top]
    has_start = start is not None
    has_distinct_high = high > logged_low
    has_top_above_high = top > high
    if size == 3 and has_start and has_distinct_high and has_top_above_high:
        return [start, logged_low, top]

    axis: list[float] = []
    if has_start:
        axis.append(start)
    axis.append(logged_low)
    if has_distinct_high:
        axis.append(high)
    if has_top_above_high:
        axis.append(top)

    if len(axis) < 2 or axis[-1] <= axis[0]:
        while len(axis) < size:
            axis.append(top)
        return axis

    def desired(row_idx: int, x: float) -> float:
        line = row_lines.get(row_idx)
        if line is None:
            return 30.0
        xs, ys = line
        low_p = xs[0]
        line_start = ys[0]
        if x < low_p - 1e-2:
            return min(max(min(30.0, line_start), 0.0), 100.0)
        return min(max(monotone_cubic(xs, ys, x), 0.0), 100.0)

    raw_cands = list(file_breakpoints)
    for xs, _ in row_lines.values():
        raw_cands.append(xs[0])
        raw_cands.append(xs[-1])
    lo_bound, hi_bound = axis[0], axis[-1]
    cands: list[float] = []
    for c in sorted(raw_cands):
        if not math.isfinite(c) or c <= lo_bound + 1e-12 or c >= hi_bound - 1e-12:
            continue
        if not cands or c - cands[-1] > 1e-12:
            cands.append(c)

    while len(axis) < size:
        axis_vals = [[desired(r, ax) for ax in axis] for r in range(num_rows)]
        best_c: float | None = None
        best_err = -1.0
        for cx in cands:
            if any(abs(cx - a) <= 1e-12 for a in axis):
                continue
            max_err = 0.0
            for r in range(num_rows):
                err = abs(desired(r, cx) - _eval_pwl(axis, axis_vals[r], cx))
                if err > max_err:
                    max_err = err
            if max_err > best_err + 1e-9:
                best_err = max_err
                best_c = cx
        if best_c is not None and best_err >= duty_step - 1e-9:
            axis = sorted(axis + [best_c])
        else:
            best_gap = -1.0
            best_mid: float | None = None
            for i in range(len(axis) - 1):
                mid = (axis[i] + axis[i + 1]) / 2.0
                if axis[i] + 1e-12 < mid < axis[i + 1] - 1e-12:
                    gap = axis[i + 1] - axis[i]
                    if gap > best_gap + 1e-12:
                        best_gap = gap
                        best_mid = mid
            if best_mid is None:
                while len(axis) < size:
                    axis.append(top)
                break
            axis = sorted(axis + [best_mid])
    return axis


def ldrpid_oracle(data: dict[str, list[float]]) -> dict[str, Any]:
    rows = ldrpid_rows(data)
    pressure = [[0.0 for _ in LDR_DUTY] for _ in LDR_RPM]
    counts = [[0 for _ in LDR_DUTY] for _ in LDR_RPM]
    for row in rows:
        if row["throttle"] < 80.0:
            continue
        relative = row["boost_actual"] - row["baro"]
        if relative <= 0.0:
            continue
        rpm_index = nearest_index(LDR_RPM, row["rpm"])
        duty_index = nearest_index(LDR_DUTY, row["wgdc"])
        pressure[rpm_index][duty_index] += relative
        counts[rpm_index][duty_index] += 1
    non_linear = [
        [
            pressure[row][column] / counts[row][column] * 0.0145038
            if counts[row][column] else math.nan
            for column in range(len(LDR_DUTY))
        ]
        for row in range(len(LDR_RPM))
    ]
    interpolate_non_linear(non_linear, counts)

    # A row is linearized only if pvd_w = f(ldtvm_w) can be inverted: at least two
    # measured duty cells, boost rising from each to the next. A row without data
    # is interpolated only between two such rows with an overlapping span. Every
    # other row keeps the map.
    supported_rows = [index for index, row in enumerate(counts) if sum(row) > 0]
    rising = []
    for row in supported_rows:
        measured = [column for column, count in enumerate(counts[row]) if count > 0]
        values = non_linear[row]
        if (len(measured) >= 2
                and all(math.isfinite(values[c]) and values[c] > 0.0 for c in measured)
                and all(values[b] > values[a] for a, b in zip(measured, measured[1:]))
                and never_falls(values)):
            rising.append(row)
    rising_spans: dict[int, tuple[int, int]] = {}
    for row in rising:
        measured = [col for col, count in enumerate(counts[row]) if count > 0]
        rising_spans[row] = (measured[0], measured[-1])
    computed = list(rising)
    for row in range(len(non_linear)):
        if row in supported_rows:
            continue
        lower = next((item for item in reversed(supported_rows) if item < row), None)
        upper = next((item for item in supported_rows if item > row), None)
        if lower not in rising or upper not in rising:
            continue
        if max(rising_spans[lower][0], rising_spans[upper][0]) >= min(rising_spans[lower][1], rising_spans[upper][1]):
            continue
        fraction = ((LDR_RPM[row] - LDR_RPM[lower])
                    / (LDR_RPM[upper] - LDR_RPM[lower]))
        interpolated_row = [
            non_linear[lower][column]
            + fraction * (non_linear[upper][column] - non_linear[lower][column])
            for column in range(len(LDR_DUTY))
        ]
        non_linear[row] = interpolated_row
        if never_falls(interpolated_row):
            computed.append(row)
    curves = [
        row if index in computed else [math.nan] * len(row)
        for index, row in enumerate(non_linear)
    ]

    spans: list[tuple[int, int] | None] = []
    for row in range(len(non_linear)):
        if row in rising_spans:
            spans.append(rising_spans[row])
        elif row in computed:
            lower = max((r for r in rising if r < row), default=None)
            upper = min((r for r in rising if r > row), default=None)
            if lower is not None and upper is not None:
                lo = max(rising_spans[lower][0], rising_spans[upper][0])
                hi = min(rising_spans[lower][1], rising_spans[upper][1])
                spans.append((lo, hi) if hi > lo else None)
            else:
                spans.append(None)
        else:
            spans.append(None)

    linear = []
    for row_index, row in enumerate(curves):
        span = spans[row_index]
        if span is None or span[1] <= span[0]:
            linear.append([math.nan] * len(row))
        else:
            lo, hi = span
            minimum, maximum = row[lo], row[hi]
            # ME7 LDRPID 25.10, APP 1., me7-raw.txt:144436-144440: the straight line
            # runs from the lowest logged duty to the highest; cells outside are empty.
            linear_row = []
            for col, duty in enumerate(LDR_DUTY):
                if col < lo or col > hi:
                    linear_row.append(math.nan)
                elif col == lo:
                    linear_row.append(minimum)
                elif col == hi:
                    linear_row.append(maximum)
                else:
                    t = (duty - LDR_DUTY[lo]) / (LDR_DUTY[hi] - LDR_DUTY[lo])
                    linear_row.append(minimum + (maximum - minimum) * t)
            linear.append(linear_row)

    kfldrl = []
    for row_index in range(len(curves)):
        span = spans[row_index]
        if span is None or span[1] <= span[0]:
            kfldrl.append([30.0] * len(LDR_DUTY))
            continue
        lo, hi = span
        pairs = sorted(
            (curves[row_index][c], LDR_DUTY[c]) for c in range(lo, hi + 1)
            if curves[row_index][c] > 0.0 and math.isfinite(curves[row_index][c])
        )
        if len(pairs) < 2:
            kfldrl.append([30.0] * len(LDR_DUTY))
        else:
            xs, ys = [p[0] for p in pairs], [p[1] for p in pairs]
            drl_row = []
            for col in range(len(LDR_DUTY)):
                if col <= lo or col >= hi:
                    drl_row.append(LDR_DUTY[col])
                else:
                    value = monotone_cubic(xs, ys, linear[row_index][col])
                    if math.isfinite(value):
                        drl_row.append(min(max(value, LDR_DUTY[lo]), LDR_DUTY[hi]))
                    else:
                        drl_row.append(LDR_DUTY[col])
            for col in range(1, len(drl_row)):
                if drl_row[col] < drl_row[col - 1]:
                    drl_row[col] = drl_row[col - 1]
            kfldrl.append(drl_row)

    supported_boost = [
        value * 68.9476 for row in linear for value in row
        if math.isfinite(value) and value > 0.0
    ]
    if not supported_boost:
        kfldimx_x = KFLDIMX_NATIVE_X.copy()
        kfldimx = [[30.0] * len(kfldimx_x) for _ in LDR_RPM]
    else:
        row_lines: dict[int, tuple[list[float], list[float]]] = {}
        for row_index, row in enumerate(linear):
            span = spans[row_index]
            if span is None or span[1] <= span[0]:
                continue
            lo, hi = span
            pairs = sorted(
                (row[c] * 68.9476, LDR_DUTY[c]) for c in range(lo, hi + 1)
                if math.isfinite(row[c]) and row[c] > 0.0
            )
            if len(pairs) >= 2:
                row_lines[row_index] = ([p[0] for p in pairs], [p[1] for p in pairs])

        observed_min = math.floor(min(supported_boost) / 100.0) * 100.0
        observed_max = math.ceil(max(supported_boost) / 100.0) * 100.0
        native_min, native_max = min(KFLDIMX_NATIVE_X), max(KFLDIMX_NATIVE_X)
        overlaps = observed_max > native_min and observed_min < native_max
        if overlaps:
            logged_low = max(observed_min, native_min)
            top = min(observed_max, native_max)
            logged_high = min(max(observed_max, logged_low), top)
            # Fixture input KFLDIMX is constant 30.0 across all 6 columns -> flat prefix end is native_max.
            flat_prefix_end = KFLDIMX_NATIVE_X[-1]
            kfldimx_x = build_kfldimx_x_axis(
                len(KFLDIMX_NATIVE_X), flat_prefix_end, logged_low, logged_high, top,
                file_breakpoints=KFLDIMX_NATIVE_X,
                row_lines=row_lines,
                num_rows=len(LDR_RPM),
            )
        else:
            kfldimx_x = KFLDIMX_NATIVE_X.copy()
        kfldimx = []
        for row_index in range(len(linear)):
            line = row_lines.get(row_index)
            if line is None:
                kfldimx.append([30.0] * len(kfldimx_x))
            else:
                xs, ys = line
                low_p = xs[0]
                line_start = ys[0]
                kfldimx.append([
                    min(30.0, line_start) if target < low_p - 1e-2
                    else min(max(monotone_cubic(xs, ys, target), 0.0), 100.0)
                    for target in kfldimx_x
                ])

    diagnostics = []
    for rpm_index, rpm in enumerate(LDR_RPM):
        matching = [
            row for row in rows
            if row["throttle"] >= 80.0 and nearest_index(LDR_RPM, row["rpm"]) == rpm_index
        ]
        target_rows = [row for row in matching if finite(row["boost_requested"])]
        errors = [row["boost_actual"] - row["boost_requested"] for row in target_rows]
        diagnostics.append({
            "rpm": rpm,
            "sampleCount": len(matching),
            "measuredDutyCells": sum(1 for count in counts[rpm_index] if count > 0),
            "averageAbsolutePressureErrorMbar": (
                sum(abs(error) for error in errors) / len(errors) if errors else None
            ),
            "maximumOvershootMbar": max(0.0, max(errors)) if errors else None,
            "percentWithinTolerance": (
                sum(1 for error in errors if abs(error) <= 50.0) * 100.0 / len(errors)
                if errors else None
            ),
        })

    return {
        "rpmAxis": LDR_RPM,
        "dutyAxis": LDR_DUTY,
        "nonLinear": non_linear,
        "linear": linear,
        "kfldrl": kfldrl,
        "kfldimxXAxis": kfldimx_x,
        "kfldimx": kfldimx,
        "sampleCounts": counts,
        "diagnostics": diagnostics,
    }


def rounded(value: Any, allow_nan_as_null: bool = False) -> Any:
    if isinstance(value, float):
        if math.isnan(value):
            if allow_nan_as_null:
                return None
            raise ValueError(f"non-finite oracle output: {value}")
        if math.isinf(value):
            raise ValueError(f"non-finite oracle output: {value}")
        return round(value, 12)
    if isinstance(value, list):
        return [rounded(item, allow_nan_as_null=allow_nan_as_null) for item in value]
    if isinstance(value, dict):
        return {
            key: rounded(item, allow_nan_as_null=allow_nan_as_null or key in ("nonLinear", "linear"))
            for key, item in value.items()
        }
    return value


def build_fixture(path: Path) -> dict[str, Any]:
    data = read_ds1(path)
    return rounded({
        "file": path.name,
        "sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
        "pfi": pfi_oracle(data),
        "fuelTrim": fuel_trim_oracle(data),
        "ldrpid": ldrpid_oracle(data),
    })


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--logs", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    # Bug #6: optional fuel-trim axis overrides for deriving E2E expectations on
    # the real rk_w map axes. NEVER pass these when regenerating the golden.
    parser.add_argument("--fuel-rpm-axis", type=str, default=None,
                        help="comma-separated RPM axis override for the fuel-trim oracle")
    parser.add_argument("--fuel-load-axis", type=str, default=None,
                        help="comma-separated load axis override for the fuel-trim oracle")
    args = parser.parse_args()
    if args.fuel_rpm_axis:
        FUEL_RPM[:] = [float(v) for v in args.fuel_rpm_axis.split(",")]
    if args.fuel_load_axis:
        FUEL_LOAD[:] = [float(v) for v in args.fuel_load_axis.split(",")]
    paths = sorted(args.logs.glob("*.csv"))
    if not paths:
        raise SystemExit(f"No CSV files found under {args.logs}")
    document = {
        "schemaVersion": 3,
        "oracle": "tools/golden/med17_oracle.py:v3",
        "fixtures": [build_fixture(path) for path in paths],
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(document, indent=2, sort_keys=True) + "\n")


if __name__ == "__main__":
    main()
