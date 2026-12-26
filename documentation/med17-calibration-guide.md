# MED17 Calibration Guide

This guide covers calibration workflows for Bosch MED17 ECUs — Audi RS3/TTRS 2.5T TFSI (EA855 EVO), 4.0T TFSI, 5.2 V10, and related platforms. For ME7 (B5 S4 2.7T, 1.8T), see the [ME7 Calibration Guide](me7-calibration-guide.md). For Motronic or MED9, see the [Motronic](../technical/motronic/motronic-tuning-workflow.md) and [MED9](../technical/med9/med9-tuning-workflow.md) tuning workflows.

Calibration order matters. Start with fueling (both port and direct injectors), then torque/load tables, then boost PID. MED17's adaptive VE model eliminates the need for manual MAF scaling, and the throttle control architecture is handled internally — so the tools that apply to ME7 (MLHFM, KFVPDKSD, WDKUGDN, Alpha-N) are not covered here. One less thing to calibrate, one less thing to get wrong.

This guide is the companion to the [README](../README.md#tool-catalog). Where the README tells you *what* each tool does and *whether* you need it, this guide tells you *how* — step by step, with screenshots, algorithms, and the kind of detail that only matters when you're actually doing the work.

---

## Before You Start: The Car, the Draft and the Logs

The calibration tools in this guide are tabs of **Calibration** on a MED17 car's rail. If you have not made the car yet, the [README](../README.md#the-workflow-step-by-step) walks through it: add a customer, create the car from its stock BIN, and import your DS1 logs.

The tools share the same car, draft and logs:

* **Setup holds the car.** Its name, customer, BIN, calibration strategy and definitions are on **Setup**. **In use** marks the definition the tools read, **Use** switches, and **Add definition** registers another and puts it in use. The choice stays with what is open, the draft or the revision being viewed, and changes no other one. The map each tool reads and writes is assigned under **Maps in the definition** (**Choose** where it says **Not found**, **Change** otherwise). A profile under **Profiles** applies its assignments. DS1 logs need no log header setup.
* **Tools write only into a draft.** The stock BIN is Rev. 0 and stays locked. Choose **Create draft from Rev. 0**, and write buttons name the draft, for example **Write KFLMIOP to Rev. 1**. Without a draft the tool disables writes and tells you to create one. MxT does not update MED17 checksums: your flashing tool has to.
* **Tools read the revision's logs (and pool agreeing revisions).** Logs are filed on the revision that was on the car when they were recorded. Boost Control and Intake Temp pool every revision whose measured WOT boost agrees with the revision on the car; PFI Share, Fuel Trim and Boost Request pool revisions since the last fueling map change in the BIN. A tool's logs bar reads for example *3 logs from Rev. 0* or *55 logs · 8 revisions*, alongside inline notices for excluded revisions or logs missing a needed channel. Clicking the summary or **Change logs** opens the revision-level picker, **Import logs into Rev. 0…** adds more, and **Open Logger** takes you to the Logger when no logs are selected.

When the draft is ready, choose **Finish Rev. 1**, then **Export Rev. 1…** in its row on **Revisions** to flash. **New car** takes a BIN, which decides the workflow and finds the definition beside it; a car can also be made without one and given a BIN later with **Import BIN**. If a draft's BIN is deleted or damaged outside MxT, the draft bar offers **Discard draft…**, which removes that draft only; finished revisions stay.

To record with MxT instead of DS1, open the car's **Logger**. On **Standard UDS 0x22** it needs no `.ecu` file: **Edit signals** lists the channels it reads by identifier.

---

## MED17 vs ME7: What's Different

MED17 follows the same torque-based architecture as ME7 — torque request, load request, pressure target, boost control. The driver model, torque monitoring, and intervention logic are conceptually identical. The differences are in the details.

| Feature | ME7 | MED17 |
|---------|-----|-------|
| Injection | Single bank | Dual (port + direct) |
| MAF Scaling | MLHFM linearization curve | Not applicable (adaptive VE model via `fupsrls_w`) |
| VE Model | KFURL/KFPBRK (static maps) | Adaptive (`fupsrls_w` / `pbrints_w`) |
| Throttle Model | KFVPDKSD + WDKUGDN | Different architecture (not calibratable here) |
| Alpha-N | msdk_w vs mshfm_w diagnostic | Not applicable |
| Torque Tables | KFMIOP / KFMIRL | KFLMIOP / KFLMIRL (same math, different names) |
| Fuel Trim | Closed/Open Loop (MAF correction via O2) | rk_w STFT/LTFT analysis (Fuel Trim tab) |
| Boost PID | KFLDRL / KFLDIMX | Same maps, same PID — but non-linear response with aftermarket hardware |
| Log Format | ME7Logger CSV | DS1 CSV |

The most significant architectural difference is the adaptive VE model. ME7 uses static maps (KFURL, KFPBRK) to convert between pressure and load — if you change hardware, you have to recalibrate those maps manually. MED17 replaces this with an adaptive volumetric efficiency value (`fupsrls_w`, typically around 0.104 %/hPa on the 2.5T at standard conditions, auto-extracted from WOT logs) that the ECU adjusts continuously alongside residual-gas partial pressure (`pbrints_w`). This means you never have to manually scale the MAF or fiddle with VE correction factors. The ECU handles it. When the adaptive model drifts (hardware changes, altitude, aging), the ECU compensates through fuel trims — and the Fuel Trim tool corrects those.

## Choosing a calibration strategy

Select MED17 in **New car**. You can review or change the strategy later in **Setup**.

<img src="/documentation/images/med17/strategy_med17.png" alt="New car on MED17: choosing between the Dyno Spectrum DS1 and OEM Bosch strategies" width="800">

- **Dyno Spectrum DS1** is the supported MED17 workflow. MxT looks for switch maps separately for injector scaling, port injection share, fuel trim and main ignition. A car can have switched ignition and native fuel trim. Check the slot and fuel bank before writing.
- **Automatic** suggests a strategy from the selected definitions. A definition lists available maps and cannot confirm which firmware is installed. **Create** saves the displayed choice for a new car. In Setup, the apply button names the strategy it saves. When the evidence is inconclusive, select a strategy manually. You can defer this step if you start with logging only.
- **OEM Bosch (experimental)** is available for native definitions. Assign native maps manually. DS1 profiles and switch maps are hidden. Definitions with DS1 switch maps are read-only in this mode. Load native definitions to edit.

Changing profiles or definitions leaves the confirmed strategy in place. Existing cars retain their previous DS1-aware map discovery until you confirm a choice. Switching strategies preserves stored map assignments. Review them before editing a different definition set.

---

## Do I Need Calibration? (MED17 Hardware Reference)

The 2.5T cars make insane power very easily and get into high load territory fast. The EA855 EVO responds aggressively to bolt-on modifications — a downpipe and tune can push you well past the stock load range. It's the kind of engine that rewards bolt-ons so generously that people forget to recalibrate the ECU until something stops adding up. Once you're running aftermarket turbos, you'll need to rescale KFLMIOP/KFLMIRL and redo the entire PID setup (KFLDRL + every table in the PID chain) because the stock PID was linearized for a turbo that doesn't exist on your car anymore.

**When you need the Optimizer only (no calibration):**
- Stock or lightly modified turbo (stock frame turbo with tune)
- Stock MAP sensor range is adequate
- Boost and load are within the stock table axes

**When you need full calibration:**
- Aftermarket turbo that exceeds the stock MAP sensor range
- Load exceeds the KFLMIOP axis ceiling
- LDRPID pre-control is completely wrong for the new turbo response
- You've changed injectors on either bank (port or direct or both)

---

## Table of Contents

1. [Fueling (KRKATE & Injector Scaling)](#fueling-krkate--injector-scaling)
2. [Dual Injection (KRKATE_PFI & KRKATE_GDI)](#fueling-dual-injection--krkte_pfi--krkte_gdi)
3. [Fuel Trim (rk_w Correction)](#fuel-trim-rk_w-correction)
4. [PLSOL (Pressure to Load Conversion)](#plsol-pressure-to-load-conversion)
5. [KFLMIOP (Load/Fill to Torque)](#kflmiop-loadfill-to-torque)
6. [KFLMIRL (Torque to Load/Fill)](#kflmirl-torque-to-loadfill)
7. [KFZWOP (Optimal Ignition Timing)](#kfzwop-optimal-ignition-timing)
8. [KFZW/2 (Ignition Timing)](#kfzw2-ignition-timing)
9. [LDRPID (Feed-Forward PID)](#ldrpid-feed-forward-pid)
10. [Optimizer (MED17)](#optimizer-med17)

---

## Fueling (KRKATE & Injector Scaling)

The **Injectors** step calculates the injector constants from the engine, the fuel and the injector's size. It has
a view for the port injectors (`KRKATE_PFI`), one for the direct injectors (`KRKATE_GDI`) and one for the port
injectors' dead time (`TVUB_PFI`). A file without port injection shows the direct view only. To change the
injectors, enter the new size; the old constant is not needed.

```
KRKATE = (air density × cylinder volume) / (100 × (1/60000) × AFR × injector flow × fuel density)
```

with air density in g/dm³, cylinder volume in dm³, injector flow in cc/min and fuel density in g/cc. The result
is in ms/%.

### Flow and pressure

The flow must be the one the injector has at the pressure the ECU's constant is calibrated at: **3 bar**
differential for the port injectors and **100 bar** for the direct injectors. If the data sheet rates the
injector at another pressure, enter that pressure as **Rated Pressure** and MxT converts the flow:

```
flow at reference = rated flow × sqrt(reference pressure / rated pressure)
```

The reference pressure belongs to the ECU and is not an input. The stock direct injectors flow 1077 cc/min
(DAZA) and 1333 cc/min (DNWA) at 100 bar, which gives the `KRKATE_GDI` the stock files hold.

The DNWA port constant in the stock file is about 4 % above what 145 cc/min gives, so a port injector swap calculated from the injector size starts about 4 % leaner than scaling the stock value would, and Fuel Trim or the offset corrects it.

### Two fuels

The band holds two values, for E0 and for E100. On a DS1 file **Map switch** picks the gasoline and ethanol slot
pair the write fills; **All map switches** fills every slot and the native constant in one write. A file without
map-switch slots has one constant, for the fuel entered on the page.

**Blend & offset...** holds an offset of up to ±25 % on every constant and, on a file without map-switch slots,
an ethanol blend that sets the fuel's density and AFR. The button shows whatever is not neutral. The offset is
not saved; the fuel is.

### Dead time

Port injectors have an opening delay that depends on battery voltage. Enter the voltage and dead time pairs from
the data sheet, or the value at 14 V alone and MxT estimates the curve with 1/V scaling. The calculated
`TVUB_PFI` stands beside the file's and can be edited or pasted over before writing. Direct injector dead time is
handled by the MED17 firmware and has no table to tune.

<img src="/documentation/images/med17/fueling_med17.png" alt="MED17 Injectors: the port injector view with the E0 and E100 constants in the write band" width="800">

<a id="fueling-dual-injection--krkte_pfi--krkte_gdi"></a>

## Dual Injection (KRKATE_PFI & KRKATE_GDI)

The 2.5T TFSI (and other MED17 dual-fuel platforms) fire both port injectors and direct injectors at once, each
bank with its own constant. The ECU works out each bank's injection time from the same fuel mass:

```
te_pfi = rk_w × KRKATE_PFI × portShare + TVUB_PFI(ubat)
te_gdi = rk_w × KRKATE_GDI × (1 − portShare)
```

The share between the banks is what the **PFI Share** step sets. The direct injectors have the shorter time to
inject in, so the input is the longest DI on-time you allow at full load: about 6 ms for a DAZA high-pressure
pump and 5 ms for a DNWA.

### PFI Share

1. Open a draft, then the **PFI Share** step
2. Choose the logs; the measured DI on-time and port share are read from them
3. Enter **Target DI on-time**
4. Compare **Suggested** with **In Rev. n** and **Change**, and edit or paste over the suggested cells if needed
5. Pick the map switch (or all of them) and write

A write fills the warm gasoline and ethanol table of each picked switch. With all switches picked, tick
**Average-temperature tables too** to fill the average-temperature tables with the same share; the band says how many
tables are written.

The chart shows the logged and the suggested DI on-time at full load against the target.

### On-time...

The **On-time...** button holds what the suggestion is calculated with, and the calculators:

- the two constants, the rail and manifold pressures, gauge or absolute, or a tick when the constants already
  include the pressure correction
- target lambda, port dead time, the DI crank-angle window and the extended load range
- **Calculate at RPM**: port and direct on-time, duty and injection window at one operating point
- **RPM sweep**: the same over the rev range
- the reverse calculation: the port share each cell needs to hold the target DI on-time

The settings in the dialog drive the suggested table. The pressure correction applied to a constant entered at
another pressure is `× sqrt(reference / operating)`.

<img src="/documentation/images/med17/dual_injection_port.png" alt="MED17 Injectors: the direct injector view with the stock injector picked" width="800">

<img src="/documentation/images/med17/dual_injection.png" alt="MED17 PFI Share: suggested share and DI on-time at full load" width="800">

---

## Fuel Trim (rk_w Correction)

ME7 relies on MAF linearization (MLHFM) to get air metering right — if the MAF drifts, you correct the linearization curve. MED17 doesn't work this way. The adaptive VE model (`fupsrls_w`) handles air metering internally, and when it drifts, the ECU compensates through short-term and long-term fuel trims (STFT/LTFT). Persistent trim offsets indicate that the base `rk_w` (relative fuel mass factor) map is wrong for the current hardware.

The Fuel Trim tab is the MED17 equivalent of the ME7 Closed Loop MLHFM workflow. Instead of correcting a MAF linearization curve, it corrects the `rk_w` multiplicative fuel correction map.

### Algorithm

The FuelTrimAnalyzer works as follows:

1. **Parse logs:** Load one or more DS1 CSV files containing fuel trim data
2. **Bin samples:** Steady-state closed-loop samples' RPM (`nmot_w`) and load (`rl_w`) are mapped onto the `rk_w` grid using bilinear inverse-distance weights. The combined multiplicative trim (`STFT * LTFT - 1.0`) plus additive low-load trim (`rka_w` converted to equivalent `%` at each sample's load when logged) is accumulated per cell
3. **Robust aggregation:** Cells meeting the minimum sample threshold (default 3 samples) use a Huber-weighted median estimator (default `outlierTolerancePercent = 5%`) that downweights transient spikes without arbitrarily capping genuine large steady-state hardware offsets
4. **Apply:** The corrected `rk_w` value adds the learned percentage delta onto the base `rk_w` (or DS1 `rkw` trim) cell — positive correction adds fuel, negative removes it, with optional **Smooth Neighbors** blending for sparse adjacent cells
5. **Flag warnings:** Cells where the trim correction exceeds +/-3% (and cells hitting binary encoding limits or unlogged neighbors) are flagged with diagnostic warnings and sample counts

Every written table is corrected from its own words in the base revision, not from the configured table's. The base is the revision the draft starts from. The logs must come from that revision or from one with the same fueling maps.

### What to Log (DS1)

| Signal | Purpose |
|--------|---------|
| `nmot_w` | RPM axis for binning |
| `rl_w` | Load axis for binning |
| `fr_w` (or `frm_w`) | Short-term fuel trim |
| `fra_w` | Long-term fuel trim |

Log at a variety of RPM and load conditions — idle, cruise, part-throttle, light boost. The more operating points covered, the more complete the correction. Multiple log files can be loaded simultaneously.

### Usage

1. Select the `rk_w` map definition in **Setup** under Maps in the definition
2. Open the **Fuel Trim** tab (shown on MED17 cars)
3. The tab reads the DS1 logs of every revision since the last change to the fueling maps, and the logs bar names a revision that is left out; use **Import logs into Rev. 0…** or **Change logs** in the logs bar to choose them
4. Look through the views. **Proposed** is the corrected map, **In Rev. n** is what the draft holds now, **Change** is the proposal against the base revision. **Samples** shows the sample count of each cell and whether it was corrected, stayed within the threshold (3% by default) or had too few samples
5. Select a cell to see its old and new value and the reason. **Keep Rev. n** leaves that cell at the base value in every table that is written
6. Set the filters with **Filter…** in the Samples view
7. In the write band pick the map switch (its HO1 to HO3 gasoline and ethanol tables are written together; the picker starts on the switch the log ran on), or tick **All n tables**. A BIN without switch copies has no picker and all its `rk_w` tables are written
8. Press **Write n tables to Rev. n**. The write goes into the draft at once, as one batch: if any table cannot take its values, nothing is written. Erased tables (0xFFFF) are skipped and named

<img src="/documentation/images/med17/fuel_trim_med17.png" alt="Fuel Trim: corrections from DS1 logs on the rk_w grid, ready to write to the draft" width="800">

### When to Use

- **After hardware changes** that affect volumetric efficiency: turbo upgrade, intercooler swap, intake modifications, cam changes
- **When trims are persistently off-center** across the operating range — if the ECU is always adding or removing 5%+ fuel in certain cells, bake that correction into the base map
- **Iteratively** — like Closed Loop MLHFM on ME7, this is a log-correct-flash-repeat process. One round gets you close; two or three rounds get you tight

---

## PLSOL (Pressure to Load Conversion)

PLSOL is your reality-check calculator. It answers the question every tuner eventually asks: "how much boost do I actually need to hit X% load?" — and, by extension, "can my hardware even do that?"

The model is deliberately simple. The *only* parameter that affects load is pressure. Barometric pressure, intake air temperature, and the pressure-to-load conversion factor are all treated as constants. This means the model says 16 psi is 16 psi no matter what turbo produces it — a stock turbo making 16 psi and a GT35R making 16 psi produce the same load at the same RPM.

Despite the simplicity, this model is remarkably consistent with real-world results. The reason it works is that the ECU *itself* uses this simplified model — so even if the physics are more complex, the ECU's behavior follows this math.

You can edit barometric pressure, intake air temperature, and the pressure-to-load conversion to see how the ECU would respond to these parameters changing in the real world.

MED17's **Boost Request** page displays **mbar absolute** only (pills **Request**, **Airflow**, and **Horsepower**). It keeps **Boost for the load** (`psrs_w = rlsol / fupsrls_w + pbrints_w`) with a **Target Load (%)** calculator underneath. `fupsrls_w` defaults to **0.1037 %/hPa** when no log is loaded and is automatically extracted from WOT DS1 logs; `pbrints_w` defaults to **0.0 hPa** with a warning that the curve reads low until logged or entered by hand.

### Log Overlay

Boost Request overlays the WOT data points of the revision's DS1 logs on the **Boost for the load** chart (`mbar absolute` over `% load`); its logs bar names the logs it read, and **Change logs** picks others. On MED17, the overlay extracts the mean `fupsrls_w` and `pbrints_w` directly from the logs and auto-fills them into the calculator.

<img src="/documentation/images/med17/plsol_med17.png" alt="MED17 PLSOL, Load: requested pressure over load with the logged WOT points" width="800">

### PLSOL -> Airflow (Pressure to Airflow)

The **Airflow** pill estimates mass airflow (`g/s`) for a given relative load based on engine displacement and RPM.

<img src="/documentation/images/med17/plsol_airflow_med17.png" alt="MED17 PLSOL, Airflow: estimated airflow over load for the 2.5 L engine" width="800">

### PLSOL -> Power (Pressure to Horsepower)

The **Horsepower** pill estimates brake horsepower (`bhp`) from airflow over relative load.

<img src="/documentation/images/med17/plsol_power_med17.png" alt="MED17 PLSOL, Power: estimated horsepower over load for the 2.5 L engine" width="800">

---

## KFLMIOP (Load/Fill to Torque)

KFLMIOP is the optimum torque table — and it's the map that confuses more people than any other. Most of that confusion comes from the word "torque," because KFLMIOP doesn't contain torque values in any physical unit. It contains *normalized* torque — a value between 0% and 100% that represents the ratio of current load to the maximum load the MAP sensor can see.

### DS1 Scalar Mode

On MED17 with DS1 aftermarket calibrations, KFLMIOP is often reduced to a **scalar constant** (a 1x1 map with no axes). DS1 bypasses the native torque-demand architecture entirely — it uses only the boost pressure target as the output regulator, so the full torque normalization table is unnecessary. MxT auto-detects this condition and switches to scalar rescaling mode. Instead of the full table rescale workflow, you just enter a target max load percentage and MxT handles the rest. The KFLMIOP scalar is typically set to 400% on stock DS1 setups.

Understanding this normalization is the key to everything that follows. Get it right and the rest of the calibration tables fall into place. Get it wrong and you'll spend weeks chasing torque monitoring interventions that make no sense.

Note that KFLMIRL is the inverse of KFLMIOP, not the other way around.

### MDNORM (2D table)

Where KFLMIOP is a full table, its values are normalised to MDNORM (Nm). Raise MDNORM when you extend load past about 400 %, or the top cells run out of range at 99.998 %.

### Tuning Philosophy

KFLMIOP describes the optimum engine torque at each load/RPM point, but it does so as a normalization relative to the MAP sensor's maximum measurement capability.

"Torque" here is a value between 0 and 1 (or 0% and 100%). Each cell in KFLMIOP represents: *at this load and RPM, what fraction of the MAP sensor's maximum theoretical load does optimum torque represent?*

This is the part that breaks when you change hardware. If you upgrade to bigger turbos that can produce more pressure than the MAP sensor can measure, you need a bigger MAP sensor — and the moment you change the MAP sensor limit, *the denominator changes for every cell in the table*. KFLMIOP needs to be rescaled, not extrapolated.

MxT handles this by taking your new maximum MAP pressure, rescaling the load axis via PLSOL, and then renormalizing the torque values. KFLMIOP can also be converted to a boost table via the PLSOL calculation after you've derived peak load. Unless you have access to a dyno, there's no way to derive OEM-quality KFLMIOP for your specific hardware. MxT's rescaling is a principled approximation — better than extrapolating or just widening the axis and hoping for the best.

Additional empirical tuning points:

* Any part of KFLMIOP (load/RPM range) that can only be reached above ~60% wped_w is unrestricted and can be raised to keep mimax high such that requested load does not get capped.
* Ensure that mibas remains below miszul to avoid intervention (which you will see in mizsolv) by lowering KFLMIOP in areas reachable by actual measured load. This mainly becomes a concern in the middle of KFLMIOP.

### Usage

All MED17 torque and timing maps share the unified **Torque & Timing** page (`KFLMIOP`, `KFLMIRL`, `KFZWOP`, `KFZW`, `Knock`) with **MDNORM** beside the target rows and one pinned write band.

* On opening, **Target (Desired)** starts at **Current (Analyzed)** so zero maps are queued until you change a target, `MDNORM`, max load, axis, or cell.
* On a DS1 definition (`404E_normal.xdf`), changing the target and `MDNORM` writes all **27 logical maps** in one atomic batch: `KFLMIOP` (1), `KFLMIRL` (1), `MDNORM` (1 logical entry updating all 3 synchronized `MDNORM` / `MoF_trqNorm_C` / `MoX_trqNorm_C` scalar addresses), all 4 `KFZWOP` mode maps (`Native`, `GDI`, `PFI`, `GDI+PFI`), and all 20 DS1 `KFZW` switch slots (`Gasoline 0..9` and `Ethanol 0..9`).
* Use the **Charts** toggle inside the **KFLMIOP** pill for boost curves and deltas (`PSI` / `mbar abs`), and the **Gasoline** / **Ethanol** + `0..9` controls inside the **KFZW** pill to inspect or edit individual slots.
* On **Knock**, the write band picker targets the logged DS1 `mapSwitch` slots (and fuel bank by logged `ethanolPct`), or **All 10 map switches**.

<img src="/documentation/images/workflow/med17-calibration.png" alt="KFLMIOP on a DS1 car: the max load ceiling and the rescaled table" width="800">

Note that KFLMIOP also produces axes for KFLMIOP, KFZWOP, and KFZW so you can scale your ignition timing correctly.

---

## KFLMIRL (Torque to Load/Fill)

KFLMIRL is the inverse of KFLMIOP. It exists entirely as a lookup optimization — so the ECU doesn't have to search KFLMIOP every time it wants to convert a torque request into a load request. If KFLMIOP says "at this load and RPM, optimum torque is X%," then KFLMIRL says "for X% torque at this RPM, the required load is Y%."

This means KFLMIRL is mechanically derived from KFLMIOP. If you change KFLMIOP, you must regenerate KFLMIRL or the ECU's torque-to-load conversion won't match its load-to-torque conversion. The ECU will notice this inconsistency and it will not be subtle about letting you know. That is why both maps share the **KFLMIOP / KFLMIRL** page and its one write button.

### DS1 Scalar Mode

When KFLMIOP is a DS1 scalar, KFLMIRL is rescaled along its own load axis to the target max load ceiling. MxT detects the scalar condition automatically and shows KFLMIRL under the max load ceiling — enter the target max load and the rescaled KFLMIRL is generated. No table inversion needed when the input is a single number. Until you change something on it, KFLMIRL stays as it is in the file and only the ceiling is written.

<img src="/documentation/images/med17/kfmirl_med17.png" alt="KFLMIRL on a DS1 car: the load axis rescaled to the new ceiling" width="800">

### Algorithm

Inverts the input for the output. That's it. It's a matrix inversion, not a personality test.

### Usage

* Open the **KFLMIRL** view of the **KFLMIOP / KFLMIRL** page. **KFLMIRL (Calculated)** is the inverse of the KFLMIOP on the page; check it against **KFLMIRL (Original)**
* To ask for another load at a torque request, type it into **KFLMIRL (Calculated)**. **Reset** goes back to the inverse. A later KFLMIOP write works KFLMIRL out afresh, so do this last
* The RPM axis follows KFLMIOP's. Type a breakpoint to change it
* **Write KFLMIOP + KFLMIRL to Rev. 1**. Tick **Keep KFLMIOP as it is** to write KFLMIRL alone

---

## KFZWOP (Optimal Ignition Timing)

If you modified KFLMIRL/KFLMIOP, you need to extend the KFZWOP axis to cover the new load range. KFZWOP defines the ignition advance at which the engine produces maximum torque (MBT) for each load/RPM point. If your load axis doesn't reach your actual operating range, the ECU is flying blind on timing.

<img src="/documentation/images/med17/kfzwop_med17.png" alt="MED17 KFZWOP: the original map beside the rescaled one" width="800">

### Algorithm

The input KFZWOP is taken to the new load axis (engine load from the generated KFLMIOP) in one of two ways:

* **The edge is held** for a map that reads the same axis storage as KFLMIOP (KFZWOP modes on that axis) when KFLMIOP moves that axis. Each row is interpolated inside the old range and repeats its last value past it, which is what writing KFLMIOP leaves in the file.
* **The row is extrapolated** linearly past the old end, never below −13.5°, for a map with a load axis of its own, and for the map whose breakpoints you type on its own page without a new target. KFLMIOP, which then only shares the axis, holds its edge.

The page says which of the two it did.

**Pay very close attention to the output.** Extrapolation works reasonably for linear functions. Ignition timing as a function of load is *not* a linear function — at high loads, optimal timing decreases rapidly to avoid detonation, and a linear extrapolation will happily suggest advancing timing into knock territory. The math doesn't know this. You do. Examine the output and make sure it's physically reasonable before using it. You will almost certainly have to rework the high-load end of the output manually.

If you extrapolate ignition timing and flash it without checking, you deserve whatever happens next.

### The four mode maps

MED17 keeps one KFZWOP per injection mode: native, GDI, PFI and GDI+PFI. DS1 does not replace them with map-switch tables, as it does with KFZW. Maps that share an axis are resampled together when you write.

### Usage

KFZWOP and KFZW are pills of the **Torque & Timing** page. The one write band at the bottom names the maps that would change and writes them together.

* The page reads KFZWOP from the BIN and takes its new load axis from KFLMIOP; edit the load and RPM axes if you need other breakpoints
* **KFZWOP (Original)** is the map in the file and **KFZWOP (Calculated, Editable)** the one that is written. Type or paste into it to change the timing. **Reset** takes back what you typed. **Charts** shows both
* A cell you typed keeps its load and RPM when you move an axis afterwards. MxT says how many cells are past the original axis range, and whether they were extrapolated or hold the edge value
* **Write KFZWOP to Rev. 1**. Write KFLMIOP first: KFZWOP shares its load axis

---

## KFZW/2 (Ignition Timing)

Same story as KFZWOP — if you modified KFLMIRL/KFLMIOP, you need to extend KFZW/2 to cover the new load range. KFZW defines the *actual* ignition timing map (as opposed to KFZWOP's *optimal* timing), so the same warnings about extrapolation apply — arguably more so, since KFZW is what the ECU actually fires the spark plugs with.

<img src="/documentation/images/med17/kfzw_med17.png" alt="MED17 KFZW in Multi-Switch mode with the DS1 fuel-blend maps" width="800">

### Algorithm

The input KFZW/2 is extrapolated to the input KFZW/2 x-axis range (engine load from generated KFLMIOP). A KFZW that reads the same axis storage as KFLMIOP holds its edge instead, as KFZWOP does.

**Pay very close attention to the output.** Same warning as KFZWOP — extrapolation of a non-linear function will produce garbage at the extremes. Optimal ignition advance does not increase linearly with load. At high loads, it decreases. A linear extrapolation doesn't know this and will suggest timing values that will detonate your engine. Check the output. Rework the high-load cells manually. This is not optional.

### Multi-Switch Mode (DS1 Fuel Blend Maps)

On MED17 with DS1 aftermarket calibrations, KFZW uses a 20-slot map-switch architecture across two fuel banks (`Gasoline 0..9` and `Ethanol 0..9` — 10 map-switch slots × 2 fuel banks):

| Switch Slot (`mapswitch`) | Gasoline Bank | Ethanol Bank |
|--------------------------|---------------|--------------|
| Slot `0`..`9` | `Gasoline 0` .. `Gasoline 9` | `Ethanol 0` .. `Ethanol 9` |

On a DS1 car, you can open the Multi-Switch control to edit all ignition switch slots together. You can add individual switch maps from your XDF or load all discovered DS1 switch maps at once, rescale them to a new max load ceiling simultaneously, compare them side-by-side in tabs, and write them into the draft in one operation.

This matters because when you rescale the load axis, *every* active ignition switch map needs to match — not just the one you're looking at. Having all Gasoline and Ethanol switch slots visible and rescalable together prevents the "I rescaled Gasoline 0 but forgot about Ethanol 2" class of mistakes. Those mistakes end with knock.

### Usage

* Pick the **KFZW** pill on the **Torque & Timing** page. It takes its new load axis from KFLMIOP; edit the load and RPM axes if you need other breakpoints
* **KFZW (Original)** is the map in the file and **KFZW (Calculated, Editable)** the one that is written. Type or paste into it to change the timing. **Reset** takes back what you typed. **Charts** shows both
* A cell you typed keeps its load and RPM when you move an axis afterwards. MxT says how many cells are past the original axis range, and whether they were extrapolated or hold the edge value
* **Write KFZW to Rev. 1** writes it
* **DS1 multi-switch:** Open **Multi-Switch**, add each fuel-blend map from your XDF with **+ Add Switch Map** (or take them all with **Load All DS1 Switch Maps**), enter the new max load ceiling, and write them all to the draft at once

---

## LDRPID (Feed-Forward PID)

The stock boost controller is a PID loop that fights the wastegate. It works, but it's reactive — it waits for boost error and then corrects. A feed-forward (pre-control) factor tells the PID *approximately* what duty cycle to start with at each RPM and boost level, so the PID only has to handle small corrections instead of doing all the work from scratch. The result is faster spool, less overshoot, and more consistent boost curves.

This is one of the highest-value calibrations you can do. Highly recommended for any setup — stock or modified.

The linearization process is tedious to do by hand — you need WOT pulls at various fixed duty cycles, manual duty cycle vs. boost pressure plotting, and careful interpolation. MxT automates most of this. You provide the logs; it provides the linearization table.

<img src="/documentation/images/med17/ldrpid_med17.png" alt="MED17 Boost Control, Measured: WOT rows by duty over rpm, and boost over duty for the picked rpm" width="800">

### Algorithm

The algorithm fits a one-dimensional polynomial to the duty cycle vs. boost relationship from logged data. This produces a smoother result from far more data — MxT can parse millions of data points across dozens of log files, versus the handful of points you'd get from doing it manually.

### What to Log (DS1)

| Signal | Description |
|--------|-------------|
| `nmot_w` | Engine speed (RPM) |
| `psrg_w` (or `pvdg1_w` / `pvdkds_w`) | Actual manifold / pre-throttle pressure (mbar) |
| `pu_w` | Barometric pressure (mbar) |
| `wdkba` | Throttle plate angle (%) |
| `tvldste_w` (or `ldtvm_w`) | Final wastegate duty cycle (%) |
| `gangi` | Selected gear |
| `tans` | Intake air temperature (°C), optional, for **At 20 °C** |
| `plsolr_w` | Relative boost request (mbar), optional |

MxT's adapter layer handles the translation from DS1 signal names to the internal equivalents automatically. DS1 logs are detected by themselves and need no log header setup.

### Usage

Do as many WOT pulls as possible, starting from the lowest RPM you can manage to the highest. You want a mix of pulls at fixed N75 duty cycles (for building the base linearization curve) and "real world" duty cycles (for validating the result). Different gears, different conditions — more data, better fit.

Import all of your logs into the revision they were recorded on with **Import logs into Rev. 0…**. **Boost Control** (under Boost) reads the revision's WOT logs.

Then wait. Parsing thousands of WOT data points and fitting the polynomial takes time — especially if you've been thorough about logging.

**Measured** counts the full-throttle rows by duty and rpm. Pick an rpm to see its boost over duty against the request, in mbar absolute. Under the chart are the measured table (**Non-Linear Boost**, which you can edit) and the **Linear Boost** table derived from it, both in psi over ambient.

**At 20 °C** (under **Options**, on by default) corrects each logged boost to a 20 °C intake with the logged `tans` before the rows are pooled. Only the boost over ambient is corrected. If no log has `tans`, the rows are used as logged. If only some have it, the rows without it are left out and counted.

The linearized duty cycle is proposed in **KFLDRL**, beside the table in the file. It may not be perfect out of the box — boost control linearization is sensitive to exhaust housing characteristics, wastegate spring rates, and turbo-to-turbo variation. Some manual adjustment is usually needed to get the final result dialed in.

For feed-forward pre-control, MxT also proposes a new **KFLDIMX** and x-axis based on estimations from the linearized boost table. This is a ballpark — a starting point for the feed-forward map, not a finished product. Expect to iterate.

**KFLDIMX from steady duty** (in the write band, off by default, for a car that runs the Bosch PID) takes KFLDIMX from the duty your logs held while they were on the boost request, with 8 % over it, and leaves KFLDRL as the file has it. It needs at least ten full-throttle rows within 50 mbar of the request. **Invert through KFLDRL** also starts from that duty, taken back through the file's KFLDRL, so the steady-duty choice is off while it is ticked.

Both maps are written into the draft together from the band: **Write 2 maps to Rev. 1**. Untick a map to leave it as it is.

**Tracking** shows requested and logged boost by rpm with the signed error. **PID gains** suggests new KFLDRQ0, KFLDRQ1 and KFLDRQ2 values where the file has those maps.

One practical tip: at RPM ranges where the turbo can't produce enough boost to crack the wastegates, request 95% duty cycle. There's no reason to be conservative when you're below the wastegate cracking pressure — you want the turbo spooling as hard as possible.

### Why LDRPID Matters on the 2.5T

The 2.5T with aftermarket turbos is where LDRPID really earns its keep. The stock PID was linearized for a turbo that doesn't exist on your car anymore — the boost response is completely non-linear, the PID hunts and overshoots, and you're left chasing boost control issues across the entire RPM range. LDRPID rewrites the pre-control table from your actual logged data, giving the PID a known-good starting point at every RPM breakpoint. This alone can save you dozens of log-and-reflash iterations.

---

## Optimizer (MED17)

The Optimizer is where MxT goes from "useful calculator" to "how did we live without this."

It's a suggestion engine that analyzes WOT (Wide Open Throttle) logs and recommends corrections to the boost control maps so that **actual pressure tracks requested pressure** and **actual load tracks the maximum specified load target**.

The core philosophy is that the ECU's internal physical model — converting between pressure and load — is mathematically sound. If the base maps are calibrated correctly, the ECU's requested values should match reality (barring mechanical limitations such as turbo overspooling, knock limiting, boost leaks, etc.). When there is a discrepancy, the Optimizer identifies exactly *where* the error is and suggests specific map changes to fix it.

### Prerequisites

Before using the Optimizer, you should have already:

1. **Calibrated KRKATE_PFI and KRKATE_GDI** (Dual Injection tab) for both injector banks
2. **Defined KFLMIOP/KFLMIRL** (torque and load tables) scaled for your hardware
3. **Rough KFLDRL baseline** from the LDRPID tool or manual tuning

MED17's adaptive VE model (`fupsrls_w`) eliminates the need for manual MAF scaling — one less thing to worry about.

### How It Works

The Optimizer evaluates MED17's **2-link calibratable signal chain** (`TORQUE` → `BOOST`, since MED17 uses an adaptive VE model rather than a static `KFPBRK` map) alongside adaptive VE convergence and WOT fueling/HPFP health checks. Each phase builds on the last — don't skip ahead.

#### Phase 1: Boost Control (requested pressure vs. actual pressure -> KFLDRL / KFLDIMX)

Before load can be accurate, the turbo must hit the pressure the ECU is requesting. If `psrg_w` (actual pressure) does not equal `pvds_w` (requested pressure), the wastegate pre-control (KFLDRL / KFLDIMX) needs adjustment.

**Algorithm:**

1. Filter WOT data (throttle angle >= minimum threshold, default 80 degrees)
2. For each RPM breakpoint in KFLDRL, find log rows where the PID successfully matched actual boost to requested boost (within the MAP tolerance, default +/-30 mbar)
3. At those stable-boost data points, capture the average WGDC (`tvldste_w`) the ECU was actually outputting
4. Suggest replacing each KFLDRL cell with that observed WGDC
5. Derive KFLDIMX by multiplying the suggested KFLDRL values by (1 + overhead%), default 108%, giving the PID room to operate

**Interpretation:** "At 4000 RPM, you requested 2200 mbar. To hit that, the ECU ultimately used 65% WGDC. The suggested KFLDRL at 4000 RPM is 65%."

#### Phase 2: VE Model (actual load vs. requested load)

Once Phase 1 is complete (actual pressure tracks requested pressure), the Optimizer evaluates whether the load is correct. If actual load (`rl_w`) consistently misses requested load (`rlsol_w`), there may be a calibration or mechanical issue.

**Algorithm:**

1. Prerequisite: Only analyze data points where boost is on-target (`|psrg_w - pvds_w| <= tolerance`)
2. At each RPM breakpoint, compute the load ratio: `requestedLoad / actualLoad`

MED17 does not use a static KFPBRK VE model — the adaptive `fupsrls_w` replaces it. Phase 2 on MED17 still analyzes the load ratio but focuses on validating that the adaptive model is converging correctly. If the load ratio is persistently off, it may indicate a mechanical issue rather than a calibration problem.

#### Phase 3: Intervention Check (Torque Limiters)

Sometimes the maximum load target won't be reached because a torque monitor or intervention is secretly capping the request before it ever reaches the boost controller. These are the invisible walls that make you think your boost control is broken when it's actually working perfectly — it's just being told to target less than you think.

**Algorithm:**

1. Compare `rlsol_w` (the final load request) against the configured LDRXN target
2. If `rlsol_w < LDRXN * 0.95` during WOT, flag **Torque Intervention Detected**
3. If `psrg_w` consistently falls more than 50 mbar below `pvds_w`, flag a **Boost Target Not Reached** warning

### What to Log (DS1)

| Signal | Description |
|--------|-------------|
| `nmot_w` | Engine speed (RPM) |
| `wdkba` | Throttle plate angle (%) |
| `tvldste_w` (or `ldtvm_w`) | Final wastegate duty cycle (%) |
| `pu_w` | Barometric pressure (mbar) |
| `psrg_w` (or `pvdg1_w` / `pvdkds_w`) | Actual manifold / pre-throttle pressure (mbar) |
| `pvds_w` | Requested pressure before throttle (mbar) |
| `rlsol_w` (or `rlmds_w`) | Requested load (%) |
| `rl_w` | Actual engine load (%) |
| `fupsrls_w` / `pbrints_w` | Live adaptive VE factor and residual-gas partial pressure |
| `ti_l` / `InjSys_facPrtnPfiTar` / `mapswitch` / `ethanolpercent` | Optional WOT DI on-time, PFI split, and DS1 fuel/slot diagnostics |

Get WOT pulls across the full RPM range. More data points produce better suggestions. DS1 logs work identically to ME7Logger logs — load a single file or a directory.

### Usage

#### Step 1: Configure Maps and Parameters

1. Open **Setup**
2. Select map definitions for KFLDRL and KFLDIMX
3. DS1 logs need no log header setup: MxT matches the signal names from the CSV
4. Under **Optimizer Parameters**, adjust if needed (each car keeps its own values):
   * **MAP Tolerance (mbar):** How close actual boost must be to requested boost for a data point to count as "on-target" (default: 30 mbar)
   * **KFLDIMX Overhead (%):** How much headroom above KFLDRL to give the PID I-limiter (default: 8%)
   * **Min Throttle Angle:** Minimum throttle angle to qualify as WOT data (default: 80 degrees)

#### Step 2: Collect WOT Logs

Log the signals listed above during WOT pulls with DS1. Get pulls across the full RPM range — more data points produce better suggestions.

#### Step 3: Load and Analyze

1. Open **Optimizer** on the car's rail
2. Open **Settings** and adjust the parameters if needed:
   * **Target Load (%):** Your maximum specified load target for the intervention check
   * MAP Tolerance, KFLDIMX Overhead and Min Throttle Angle are on **Setup**, under **Optimizer Parameters**
3. The Optimizer reads the revision's WOT logs by itself. The logs bar names them; use **Import logs into Rev. 0…** or **Change logs** to choose others

The Optimizer automatically detects the platform and uses the MED17 analyzer, which adapts the three-phase algorithm for MED17's signal names and adaptive VE model.

#### Step 4: Review Results

**Signal chain:** Draws the chain the ECU follows from load request to boost, with the maps behind each link. Each link says how many WOT rows were on target, and the link to work on is marked **Fix first**.

**Details:** The diagnosis in words, mechanical limits, sensor saturation, environmental conditions, transient and safety-mode events, and MED17 fueling, PFI and rail health.

**Boost Control:** Shows the current KFLDRL and KFLDIMX maps side-by-side with the suggested corrections. If the suggestions look reasonable, write them into the draft with **Write KFLDRL to Rev. 1** and **Write KFLDIMX to Rev. 1**.

There is no VE Model tab on MED17: the adaptive `fupsrls_w` handles VE correction internally, so persistent load ratio errors at this stage typically point to a mechanical issue (boost leak, wastegate issue, turbo limitation) rather than a map that needs editing.

**Calibration:** Every suggested map with the link of the chain it belongs to, how many cells it changes, its coverage, and the current, suggested and delta tables.

**Prediction:** What the corrections are expected to do: predicted boost pressure and load against their targets.

**Pulls:** Every WOT pull found in the logs, judged Good, Noisy, Short or Incomplete.

**Export:** **Export XDF Patch** saves the corrections as an XDF; **Export HTML Report** saves the analysis.

The Optimizer lists warnings with the results:

* **Torque Intervention Detected:** `rlsol_w` is significantly below the LDRXN target, meaning a torque limiter (KFLMIOP, etc.) is capping the load request before it reaches the boost controller. You need to scale your torque maps higher.
* **Boost Target Not Reached:** Actual pressure is consistently below requested pressure. This may indicate a mechanical limitation (turbo spool, wastegate, boost leak) or an incorrect KFLDRL base duty cycle.

<img src="/documentation/images/med17/optimizer_med17.png" alt="MED17 Optimizer, Signal chain" width="800">

<img src="/documentation/images/med17/optimizer_med17_boost.png" alt="MED17 Optimizer, Boost Control, with Import from LDRPID" width="800">

#### Step 5: Iterate

The Optimizer is designed for iterative use. Rome wasn't built in one WOT pull.

1. **First pass:** Fix boost control (Phase 1). Write the suggested KFLDRL and KFLDIMX, then take new logs.
2. **Second pass:** With boost on-target, verify the load ratio (Phase 2). If the adaptive VE model is converging, you're done. If not, investigate mechanical causes — persistent load ratio errors on MED17 point to hardware problems, not map problems. The adaptive model is doing its job; something in the real world isn't.
3. **Verify:** On the final pass, both pressure and load charts should show tight tracking between requested and actual values. Warnings should be clear.

If the maps are calibrated correctly, requested pressure should match actual pressure and requested load should match actual load — the ECU's physical model just works. That's the whole point. The ECU was right all along — you just had to give it the right numbers.

---

*MxT is free software. It comes with no warranty. If you send 25 psi into a motor that can handle 15 psi because you didn't read the output, that's between you and your engine builder.*

*Built with mass quantities of coffee by [TracQi Technology](https://github.com/TracqiTechnology).*
