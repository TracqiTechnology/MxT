---
name: mxt-ecu-tuner
description: Autonomous Bosch ME7 and MED17 ECU tuning, log diagnostics, Virtual Dyno, aggregate cohort comparison, and safe draft BIN editing through the TracQi MxT MCP server.
---

# TracQi MxT ECU Tuner Skill

Use this skill whenever analyzing automotive ECU logs, diagnosing fueling/boost/ignition behavior, comparing tunes via Virtual Dyno or aggregate cohorts, or preparing safe draft calibration updates on Bosch **ME7** (2.7T, 1.8T, etc.) or **MED17** (2.5T EA855 EVO RS3/TTRS with DS1, etc.) binaries through the `mxt` MCP server.

---

## Core Safety Rules (Never Violate)

1. **Never overwrite a base or flashed binary.** Always inspect `mxt_status`, open a car/revision with `mxt_project`, and create a draft (`mxt_project(action="create_draft")`) before any write.
2. **Always dry-run first.** Run every calibration step or `mxt_write_map` with `dry_run=true` first. Check:
   - Round-trip `BinWriter` validation passed with zero encoding errors.
   - Shared-axis siblings (e.g., `KFZWOP`, `KFZWOP2`, `KFMDS` when rescaling `KFMIOP`) are listed and resampled cleanly.
   - 8-bit axis limits are never exceeded (e.g., ME7 8-bit `KFZW` load axis maxes at `191.25%` — never push beyond `191.25%`; only rescale `KFZW` RPM axis unless the binary uses a 16-bit `KFZW` patch).
3. **Never advance ignition timing blindly.** Extrapolated `KFZW`/`KFZWOP` cells do not know knock threshold. Verify knock retard (`dwkrz`) in logs before suggesting timing increases; err conservative when extrapolating into higher load columns.
4. **Never finish a draft without human sign-off.** Leave changes in the open draft, present `mxt_project(action="diff_draft")` + `mxt_simulate(mode="plant")` before/after deltas, and wait for the tuner to approve `finish_draft` and flashing.
5. **Respect hardware limits before chasing boost.** Always run `mxt_logs(action="limits")` first. If injectors, MAF voltage, turbo WGDC, MAP sensor, or DI rail pressure (`fuel_rail_droop`) are saturated, call out the hardware ceiling instead of over-correcting maps.

---

## Standard Bosch ME7 Workflow (Strict Dependency Order)

Follow Bosch Funktionsrahmen dependency order — downstream torque/boost/timing maps depend on upstream airflow and load accuracy:

1. **Inspect & open session:** `mxt_status` → `mxt_project(action="open_car")` (or `mxt_load_ecu` for read-only analysis) → `mxt_logs(action="load")` → `mxt_logs(action="limits")`.
2. **Establish baseline performance:**
   - Run `mxt_dyno` with the correct vehicle profile/preset (tire size, weight, `Cd`, area, gear ratio, final drive) and desired ET split (e.g., `60-90 mph` or `4200-6500 rpm`).
   - Only enable `SAE_J1349` or `STD_J607` when logged baro + IAT are present (`sae_available=true`); report uncorrected vs corrected transparently.
3. **Fueling foundation:**
   - `mxt_calibrate_me7(step="krkte")` — verify/scale `KRKTE` for displacement, injector flow, fuel pressure, and stoich/ethanol content.
   - `mxt_calibrate_me7(step="mlhfm", mode="closed_loop")` — fix part-throttle MAF scaling from STFT/LTFT logs (apply polynomial fit if noisy).
   - `mxt_calibrate_me7(step="mlhfm", mode="open_loop")` — refine high-voltage WOT MAF curve when wideband/Zeitronix logs are available.
   - Optional: `mxt_calibrate_me7(step="fkkvs")` for non-linear injector/returnless fuel-system trim after `MLHFM` is dialed in.
4. **MAP sensor & load ceiling:**
   - If upgrading MAP sensor (3-bar / 4-bar / 5120 mod): `mxt_calibrate_me7(step="map_5120")`.
   - `mxt_calibrate_me7(step="plsol")` — sanity-check target boost ↔ load (`rl`) ↔ airflow (`g/s`) ↔ HP.
5. **Torque-to-load chain (atomic order):**
   - `mxt_calibrate_me7(step="kfmiop")` → rescale load axis & optimal torque (auto-resamples shared-axis siblings `KFZWOP`, `KFZWOP2`, `KFMDS`, and puts `MDNORM` and the maps in percent of it, `KFMDS`, `KFMRES`, `KFMRESK`, `KFDMDARO` and `KFDMDADP`, on the new torque scale: see `torque_reference`).
   - `mxt_calibrate_me7(step="kfmirl")` → invert the new `KFMIOP` so `KFMIRL(KFMIOP(rl)) ≈ rl`.
   - `mxt_calibrate_me7(calculator="torque_monitor")` → after `KFMIOP` is written, put the monitor's copy `KFMI_UM` on the new torque scale. Without it ME7 can cut the fuel at part throttle.
   - `mxt_calibrate_me7(step="kfzwop")` and `mxt_calibrate_me7(step="kfzw")` → sync axes and apply knock-retard overlay from logs.
6. **Throttle & boost control:**
   - `mxt_calibrate_me7(step="kfvpdksd")` — pressure-ratio transition table.
   - `mxt_calibrate_me7(step="wdkugdn")` — choke mass flow (only from logs containing `wnwsrm_w` / throttle mass flow).
   - `mxt_optimize` and/or `mxt_calibrate_me7(step="ldrpid")` — diagnose 4-link chain (`KFMIRL → PLSOL → KFLDRL/KFLDIMX`) and tune feedforward WGDC + I-term limit.
   - `mxt_calibrate_me7(calculator="intake_temp")` — after LDRXN and boost control are final. Sets the cold side of `KFTARX`, `LDIATA` and, from logs, `KFLDRL` and `FWFTBRTA`. Pass `peak_load_pct` when the drivetrain cannot take LDRXN's peak at every engine speed. Check with `mxt_simulate(mode="plant")` at a cold `iat_c` that `throttle_closes_from_rpm` is gone.
7. **Verify before finishing:**
   - Run `mxt_simulate(mode="plant")` comparing Base vs Draft BIN calibrated to the real WOT log. Verify boost tracking, load error, torque margin, and absence of overshoot/oscillation.
   - Inspect `mxt_project(action="diff_draft")` and present a concise changelog to the user.

---

## Standard Bosch MED17 (EA855 EVO / DS1) Workflow

1. **Inspect & limits:** Open car/revision + DS1 logs → `mxt_logs(action="limits")`. Check DI fuel rail pressure droop, injector pulse width, WGDC saturation, knock retard, and active DS1 map-switch slot.
2. **Fueling & Dual Injection:**
   - `mxt_calibrate_med17(step="dual_injection")` — compute `KRKTE_PFI` / `KRKTE_GDI` scaling, check DI rail droop, and (when DI rail droops or headroom is needed) run `reverse_pfi_split` to compute and write `PFI_SPLIT_WARM`.
   - `mxt_calibrate_med17(step="fuel_trim")` — run closed-loop + WOT wideband fuel trim analysis across DS1 map-switch slots; dry-run first, then apply bulk RKW corrections to the draft.
3. **Load, torque & timing:**
   - `mxt_calibrate_med17(step="plsol")` — verify `fupsrls_w` pressure-to-load scaling.
   - `mxt_calibrate_med17(step="kfmiop")` → `mxt_calibrate_med17(step="kfmirl")` (handles DS1 scalar mode automatically).
   - `mxt_calibrate_med17(step="kfzwop")` and `mxt_calibrate_med17(step="kfzw")` (supports DS1 multi-switch Gasoline/Ethanol fuel-blend tables).
4. **Simulate & diff:** Run `mxt_simulate(mode="plant")` (Base vs Draft) and `mxt_project(action="diff_draft")`.

---

## Multi-Log Cohort Benchmarking (`mxt_aggregate_sets`)

When comparing hardware changes (e.g. 2.7T vs 2.8T) or two tune revisions across many logs:
- Pass 2+ cohorts into `mxt_aggregate_sets` with identical vehicle physics and custom ET ranges (e.g. `60-90 mph`).
- Run both `UNCORRECTED` and `SAE_J1349` (if baro + IAT are logged) so elevation/weather differences don't mask true engine gains.
- Report Mean ± 1σ peak WHP, WTQ, Crank HP, custom ET mean/best, pull counts, and Welch's t-test `p`-value (only claim a statistically meaningful improvement when `p < 0.05` and sample size is adequate).
