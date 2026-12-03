#!/usr/bin/env python3
"""Offline derivation of the expected values in replay/ClosedOpenLoopW8 (Motronic M3.8.3).

No MxT code is executed. Inputs:

  curve    example/motronic/06A906018CG.bin, MLHFM: 256 x u16 little endian at 0x7554.
           WinOLS KP me7-internal/m_3_5/06A906018CG.kp (zip member `intern`, the "MLHFM" record whose
           name is at byte 334389): factor double 0.125 at byte 334536, offset double -200.0 at 334544,
           address u32 0x7554 at 334552, label "Luftmassen-Durchsatzes, 16 Bit, mit Offset", kg/h.
           (The KP's other MLHFM record, byte 1197, gives 0x7560: 256 words from there run into the
           8-bit table that starts at 0x7754, so it is not this binary's curve.)
           The bytes agree: ten zero words at 0x7540-0x7553, `40 06` (1600 x 0.125 - 200 = 0 kg/h) at
           0x7554, `4b 1b` (6987 -> 673.375 kg/h) at 0x7752, 8-bit data from 0x7754.
  voltage  M38x: 0.01953125 V per row (me7-internal motronic/Motronic-3.8.x-5.9.x.md, uhfm_w note).
  logs     public ME7 logs (no Motronic log exists). Closed loop: log_typical_20190120_150427.csv,
           whose closed-loop samples reach 1.7 V, into the range the pulls cover, so the open-loop step
           works on cells the closed-loop write changed. Open loop: log_typical_20190105_094614.csv
           and ziet/zeitronix.csv.
  filters  the Motronic_18T_AGU profile: closed loop TPS > 0, rpm > 0, dMAFv/dt < 50;
           open loop TPS 80, rpm 2000, 75 ME7 points, 150 AFR points, AFR < 16.
  trims    fr_w x fra_w (a product): the M38x/M592 Function Datasheet lists a multiplicative LR
           adaptation on the lambda controller, and the ME7 FR (me7-raw.txt 158173-158191) names the
           same channels fr_w / fra_w as factors on the fuel mass. These logs carry no rk_w / rka_w.

The aggregation (bins, mean/mode, smoothing, pull matching) is the documented algorithm as already
reimplemented for ME7 in derive_closedloop_expected.py, imported from there.

Raw words: kg/h = 0.125 w - 200, so w = (kg/h + 200) x 8. Only bins whose fractional word is between
0.05 and 0.45 are used, so truncating and rounding store the same word.

Usage: derive_w8_motronic_expected.py <repo root>
"""
import contextlib
import importlib.util
import io
import os
import struct
import sys

ROOT = sys.argv[1] if len(sys.argv) > 1 else "."
HERE = os.path.dirname(os.path.abspath(__file__))
BIN = f"{ROOT}/example/motronic/06A906018CG.bin"
CL_LOG = f"{ROOT}/example/me7/logs/me7/log_typical_20190120_150427.csv"
OL_LOG = f"{ROOT}/example/me7/logs/me7/log_typical_20190105_094614.csv"
AFR_LOG = f"{ROOT}/example/me7/logs/ziet/zeitronix.csv"
ADDRESS, ROWS, FACTOR, OFFSET, VOLTS = 0x7554, 256, 0.125, -200.0, 0.01953125


def load_me7_derivation():
    spec = importlib.util.spec_from_file_location("me7", os.path.join(HERE, "derive_closedloop_expected.py"))
    module = importlib.util.module_from_spec(spec)
    argv, sys.argv = sys.argv, ["derive_closedloop_expected.py", ROOT]
    try:
        with contextlib.redirect_stdout(io.StringIO()):
            spec.loader.exec_module(module)
    finally:
        sys.argv = argv
    return module


me7 = load_me7_derivation()
binary = open(BIN, "rb").read()
stock_words = list(struct.unpack_from(f"<{ROWS}H", binary, ADDRESS))
labels = [i * VOLTS for i in range(ROWS)]


def kgh(word):
    return word * FACTOR + OFFSET


def word(value):
    return int((value - OFFSET) / FACTOR)


def safe_word(value):
    return 0.05 < ((value - OFFSET) / FACTOR) % 1 < 0.45


def safe_display(value):
    return abs((value * 100) % 1 - 0.5) > 0.05


stock = [kgh(w) for w in stock_words]

# ---- closed loop on the stock curve ----
me7.labels, me7.stock = labels, stock
me7.MIN_TPS, me7.MIN_RPM, me7.MAX_DT = 0.0, 0.0, 50.0
rows = me7.parse_log(CL_LOG)
cl, cl_counts, cl_corr = me7.pipeline(rows, True)
cl_sum, _, _ = me7.pipeline(rows, False)
cl_words = [word(v) for v in cl]
cl_written = [kgh(w) for w in cl_words]
# what the screen recomputes once it has re-read the written curve: the same logs on the new curve
cl_again = [max(0.0, cl_written[k] * (1 + cl_corr[k])) for k in range(ROWS)]

# ---- open loop on the closed-loop-written curve ----
ol, ol_counts, pulls = me7.open_loop_pipeline(OL_LOG, AFR_LOG, labels, cl_written, True)
ol_words = [word(v) for v in ol]
ol_written = [kgh(w) for w in ol_words]
ol_on_stock, _, _ = me7.open_loop_pipeline(OL_LOG, AFR_LOG, labels, stock, True)
ol_again, _, _ = me7.open_loop_pipeline(OL_LOG, AFR_LOG, labels, ol_written, True)
# the reopened session: the closed-loop log loaded once more, on the curve both writes left in the BIN
cl_reopened = [max(0.0, ol_written[k] * (1 + cl_corr[k])) for k in range(ROWS)]


def report(k):
    print(f"bin {k}: {labels[k]} V, offset 0x{ADDRESS + 2 * k:X}")
    print(f"   stock word {stock_words[k]} = {stock[k]} kg/h")
    print(f"   CL n={cl_counts[k]} corrected {cl[k]!r} shows '{me7.disp(cl[k])}' word {cl_words[k]} "
          f"= {cl_written[k]} kg/h (sum formula: word {word(cl_sum[k])})")
    print(f"   CL screen after re-read shows '{me7.disp(cl_again[k])}'")
    print(f"   OL n={ol_counts[k]} corrected {ol[k]!r} shows '{me7.disp(ol[k])}' word {ol_words[k]} "
          f"= {ol_written[k]} kg/h (computed on the stock curve it would show '{me7.disp(ol_on_stock[k])}')")
    print(f"   OL screen after re-read shows '{me7.disp(ol_again[k])}'")
    # an uncorrected bin is the stored multiple of 0.125, exact in binary, so half-even is unambiguous
    assert cl_corr[k] == 0 or safe_display(cl_reopened[k]), k
    print(f"   reopened BIN {ol_written[k]} kg/h, CL screen on it shows '{me7.disp(cl_reopened[k])}'")


# The bins the test names: three the closed loop is checked on (low, mid, high of its samples) and three
# the open loop is checked on (two that the closed-loop write changed first, one above its range).
CL_BINS = [42, 68, 81]
OL_BINS = [95, 100, 189]

changed = [k for k in range(ROWS) if cl_words[k] != stock_words[k]]
ol_changed = [k for k in range(ROWS) if ol_words[k] != cl_words[k]]
print(f"{len(rows)} closed-loop log rows, open-loop pulls me7/afr {pulls}")
print(f"CL changes {len(changed)} words (bins {changed[0]}..{changed[-1]}), "
      f"OL changes {len(ol_changed)} words (bins {ol_changed[0]}..{ol_changed[-1]})")
for k in CL_BINS:
    assert cl_counts[k] >= 40 and abs(cl_words[k] - stock_words[k]) >= 3, k
    assert safe_word(cl[k]) and safe_display(cl[k]) and safe_display(cl_again[k]), k
for k in OL_BINS:
    assert ol_counts[k] >= 8 and abs(ol_words[k] - cl_words[k]) >= 3, k
    assert safe_word(ol[k]) and safe_display(ol[k]) and safe_display(ol_again[k]), k
    # the chosen bins are only evidence of the chain if the closed-loop write moved the first two
    assert k == OL_BINS[-1] or (cl_words[k] != stock_words[k] and safe_word(cl[k])
                                and me7.disp(ol[k]) != me7.disp(ol_on_stock[k])), k
for k in CL_BINS + OL_BINS:
    report(k)
high = [k for k in range(120, ROWS) if ol_counts[k] >= 8 and abs(ol_words[k] - cl_words[k]) >= 3
        and safe_word(ol[k]) and safe_display(ol[k]) and safe_display(ol_again[k])]
print("open-loop candidates above bin 120:", high)
print("zero-airflow rows the corrections must leave at 1600:",
      [k for k in range(ROWS) if stock_words[k] == 1600])
