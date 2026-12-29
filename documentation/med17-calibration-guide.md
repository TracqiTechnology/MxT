# MED17 Calibration Guide

This guide covers calibration workflows for Bosch MED17 ECUs — Audi RS3/TTRS 2.5T TFSI (EA855 EVO), 4.0T TFSI, 5.2 V10, and related platforms. For ME7 (B5 S4 2.7T, 1.8T), see the [ME7 Calibration Guide](me7-calibration-guide.md). For Motronic or MED9, see the [Motronic](../technical/motronic/motronic-tuning-workflow.md) and [MED9](../technical/med9/med9-tuning-workflow.md) tuning workflows.

Calibration order matters. Start with fueling (both port and direct injectors), then torque/load tables, then boost PID. MED17's adaptive VE model eliminates the need for manual MAF scaling, and the throttle control architecture is handled internally — so the tools that apply to ME7 (MLHFM, KFVPDKSD, WDKUGDN, Alpha-N) are not covered here. One less thing to calibrate, one less thing to get wrong.

This guide is the companion to the [README](../README.md#tool-catalog). Where the README tells you *what* each tool does and *whether* you need it, this guide tells you *how* — step by step, with screenshots, algorithms, and the kind of detail that only matters when you're actually doing the work.

---

## Before You Start: The Car, the Draft and the Logs

The calibration tools in this guide are tabs of **Calibration** on a MED17 car's rail. If you have not made the car yet, the [README](../README.md#the-workflow-step-by-step) walks through it: add a customer, create the car from its stock BIN, and import your DS1 logs.

The tools share the same car, draft and logs:

* **Setup holds the car.** Its name, customer, BIN and definitions are on **Setup**. **In use** marks the definition the tools read, **Use** switches, and **Add definition** registers another and puts it in use. The choice stays with what is open, the draft or the revision being viewed, and changes no other one. The map each tool reads and writes is assigned under **Maps in the definition** (**Choose** where it says **Not found**, **Change** otherwise). A profile under **Profiles** applies its assignments. DS1 logs need no log header setup.
* **Tools write only into a draft.** The stock BIN is Rev. 0 and stays locked. The first write starts a draft from the revision on screen. From stock, the button reads **Write KFLMIOP to Rev. 1**. The changes picker in the bar lists changed maps and lets you discard the draft. MxT does not update MED17 checksums: your flashing tool has to.
* **Logs are filed on the revision that was on the car when they were recorded.** The correction tools VE Model, Closed Loop, Open Loop MAF, Knock and PID gains start with that revision's logs where the step is available. Boost Control and Intake Temp pool logs from revisions whose measured full-throttle boost agrees with the revision on the car. Fuel Trim, PFI Share and Boost Request pool revisions whose fueling agrees.

When no revision is marked **On the car**, the correction tools start with the open revision. If it has no compatible logs, VE Model and PID gains can use the newest revision with compatible logs unless the recorded boost shows a disagreement. The import button files new logs under the open revision.

Closed Loop, Open Loop MAF, Knock and VE Model start with the source revision’s logs unchecked when the relevant fueling, ignition or VE maps differ from the open revision. Tick a log in **Change logs** to use it.

PID gains uses the logs from the revision on the car even when they fall outside the Boost Control pool’s dates. A selection applied in **Change logs** is shared by both views. Reset the selection in the picker to restore each view’s automatic logs. If the on-car revision has different dynamic gain maps from the open revision, PID gains keeps the logs for tracking and shows **Gains differ**. Pick logs by hand to use them in the optimizer.

Open **Change logs** to set the inclusive **From** and **To** dates. The range starts at the latest definition change, or the oldest log if the definition has never changed, and ends at the newest log. You can move either date. MxT saves the range with the car. Log ticks last for the session. The picker starts with disagreeing revisions unchecked, and you can tick them in.

The first day with learned trim after a fueling change starts unchecked until a run accumulates 60 seconds with each learned trim staying within two percentage points. Flat logs add no time. When the run qualifies, MxT includes its logs from the start of the run. Logs without learned trim and logs on later days are eligible as usual.

An amber dot on a rail item, step or view marks a result ready to write. A lime dot marks a map changed in the open draft. When all pending writes are complete, an idle write band offers **Finish Rev. 1**. Then choose **Export Rev. 1…** in its row on **Revisions** to flash. An idle band offers **Import logs into Rev. 1…** once the finished revision is ready for its first log. **New car** takes a BIN, which decides the workflow and finds the definition beside it; a car can also be made without one and given a BIN later with **Import BIN**. If a draft's BIN is deleted or damaged outside MxT, the draft bar offers **Discard draft…**, which removes that draft only; finished revisions stay.

To record with MxT, open the car's **Logger**. **Edit signals** selects available channels used by the car's calibration steps and lists missing channels under the relevant step. **Standard UDS 0x22** reads by identifier without an `.ecu` and can record the percent trims `stft_pct` and `ltft_pct`. With a matching `.ecu`, **.ecu RAM (0x2C)** can record the trim factors `frm_w` and `longft1_w`. For Knock on a stock file, the `.ecu` also supplies the two cam factors (`fwnwe`, `fwnwa`), the charge-motion flap factor (`flb_w`) and the exhaust valve-lift state (`Ign_bVlvLExNxtIAs`). These identify the base ignition maps for each row. Steps that need DS1-only channels still require a DS1 recording.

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

---

## Stock and DS1 calibration

Select MED17 in **New car** and load its definition. The file lists identify **Stock** and **DS1** definitions where MxT can tell.

<img src="/documentation/images/med17/new_car_med17.png" alt="New car on MED17 with the definition and matching profiles" width="800">

- With a stock definition, the pages find the native Bosch tables by name and keep the available maps writable in the draft.
- With a DS1 definition and a DS1 binary, the pages use switch tables where they exist. A car can have switched ignition and native fuel trim.
- When the definition and binary differ, the car bar shows the mismatch beside the definition. The native tables remain available. DS1 switch writes require a binary that supports those targets. Moving a shared axis on a DS1 binary also includes the switch tables from the car's DS1 definition where they share that axis.

A new MED17 car without a profile starts with gasoline density of 0.7135 g/cc and a stoichiometric AFR of 14.7. The 2.5 TFSI engine and injector defaults apply when the BIN contains an ECU part number with three uppercase letters or digits followed by `907404`. Cars without that evidence use the generic engine defaults. Each revision keeps its definition. Existing projects use saved strategy values when the binary evidence is inconclusive.

---

## Do I Need Calibration? (MED17 Hardware Reference)

The 2.5T cars make insane power very easily and get into high load territory fast. The EA855 EVO responds aggressively to bolt-on modifications — a downpipe and tune can push you well past the stock load range. It's the kind of engine that rewards bolt-ons so generously that people forget to recalibrate the ECU until something stops adding up. Once you're running aftermarket turbos, you'll need to rescale KFLMIOP/KFLMIRL and redo the entire PID setup (KFLDRL + every table in the PID chain) because the stock PID was linearized for a turbo that doesn't exist on your car anymore.

**When you need Signal Chain only (no calibration):**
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

By the groups and steps of the car's rail.

**Range**

1. [Range (Stretch the Axes the Logs Run Past)](#range-stretch-the-axes-the-logs-run-past)

**Fueling**

2. Injectors: [Fueling (KRKATE & Injector Scaling)](#fueling-krkate--injector-scaling)
3. PFI Share: [Dual Injection (KRKATE_PFI & KRKATE_GDI)](#dual-injection-krkate_pfi--krkate_gdi)
4. Fuel Trim: [Fuel Trim (rk_w Correction)](#fuel-trim-rk_w-correction)

**Air Model**

5. [Pressure Sensors](#pressure-sensors)

**Torque & Timing**

6. [KFLMIOP (Load/Fill to Torque)](#kflmiop-loadfill-to-torque)
7. [KFLMIRL (Torque to Load/Fill)](#kflmirl-torque-to-loadfill)
8. [KFZWOP (Optimal Ignition Timing)](#kfzwop-optimal-ignition-timing)
9. [KFZW/2 (Ignition Timing)](#kfzw2-ignition-timing)

**Boost**

10. [Signal Chain](#optimizer-med17)
11. Boost Request: [PLSOL (Pressure to Load Conversion)](#plsol-pressure-to-load-conversion)
12. Boost Control: [LDRPID (Feed-Forward PID)](#ldrpid-feed-forward-pid)

---

## Range

### Range (Stretch the Axes the Logs Run Past)

A car that makes more than the file was built for runs off the end of its load or rpm axes. Past the last breakpoint
the ECU holds the last column or row, and no calculator can correct what the axis does not reach. **Range** is the
first step: it stretches those axes, and every map on them, before anything else is tuned.

The **Axes** table has a row for each axis MxT stretches: load for the fuel mass factor, ignition and lambda target
maps, and rpm for the fuel mass factor maps. It shows the maps on the axis, the top in the file, the highest value in
the logs and the new top. An axis the logs run past is ticked, with the next value the axis can store at or above the
logged one. Type another top to change it. The highest logged load and rpm are taken from the pulls in the logs of
every revision.

**What happens to the breakpoints.** The number of breakpoints stays the same. The lower half stays where it was, the
old top stays a breakpoint and the new top is the last one. MxT puts at least one breakpoint between the two tops and
keeps old breakpoints in the other places. Of the ways to choose them, it proposes the one that changes the maps least
at or below the old top: least added ignition advance, least change of a lambda target toward lean and least change of
a fuel mass factor, each compared with a plain stretch of the upper half. Edit or paste the **Rescaled** row to use your
own breakpoints.

**What changes.** Every map on a moved axis is read off at the new breakpoints, linear between the old ones. So a map
keeps its value at each new breakpoint up to the old top, but between the last kept breakpoint and the old top a value
can change, because a breakpoint there may be gone. **Largest change** shows how much, per kind of map; check it before
you write. Past the old top the last value is held until you tune it. Only maps the definition names are moved: a map
on the same axis that no definition names keeps its old cells and reads them on the new breakpoints.

**Writing.** The button names the number of axes and maps. The write moves every ticked axis and all of its maps into
the draft in one step, or writes nothing. MxT refuses it when another table overlaps an axis, or when a map cannot be
resampled or stored. After the write the other steps read the new axes. Fuel Trim's **Load axis ends at** note links
here while its logs run past the fuel mass load axis.

---

## Fueling

### Fueling (KRKATE & Injector Scaling)

The **Injectors** step calculates the injector constants from the engine, the fuel and the injector's size. It has
a view for the direct injectors (`KRKATE`), one for the port injectors (`KRKATE_PFI`) and one for the port
injectors' dead time (`TVUB_PFI`), in that order. A file without port injection shows the direct view only.
Sizes, rated pressures, fuel values, displacement and cylinder count are typed directly, starting from the
engine's own values (gasoline density starts at 0.7135 g/cc; existing cars keep what they stored). To change
the injectors, enter the new size; the old constant is not needed.

```
KRKATE = (air density × cylinder volume) / (100 × (1/60000) × AFR × injector flow × fuel density)
```

with air density in g/dm³, cylinder volume in dm³, injector flow in cc/min and fuel density in g/cc. The result
is in ms/%.

#### Flow and pressure

The flow must be the one the injector has at the pressure the ECU's constant is calibrated at: **3 bar**
differential for the port injectors and **100 bar** for the direct injectors. If the data sheet rates the
injector at another pressure, enter that pressure as **Rated Pressure** and MxT converts the flow:

```
flow at reference = rated flow × sqrt(reference pressure / rated pressure)
```

The reference pressure belongs to the ECU and is not an input. The stock direct injectors flow 1077 cc/min
(DAZA) and 1333 cc/min (DNWA) at 100 bar, which gives the `KRKATE_GDI` the stock files hold.

Setup's *On the car* holds the same two sizes: **Port injectors** at 3 bar (files with port injection) and
**Direct injectors**. A size changed in Setup or on the Injectors page is the same value, stored at 3 and 100 bar.
*New car* asks for the port injectors. Changing a size never writes to the BIN.

The DNWA port constant in the stock file is about 4 % above what 145 cc/min gives, so a port injector swap calculated from the injector size starts about 4 % leaner than scaling the stock value would, and Fuel Trim corrects it.

#### Two fuels

The band holds two values, for E0 and for E100. On a DS1 file, a write fills all ten map switches for both
fuels (20 constants in one batch) and never writes the native Bosch scalar DS1 does not read. On a stock
definition, a write fills the single native constant for the fuel entered on the page.

When Fuel Trim on DNWA scales the non-reference fuel's `KRKATE` and `KRKATE_PFI`, that multiplicative trim
factor is kept with the car and shown on the Fuel card. Subsequent injector writes apply the active trim factor
to the size-derived constant so an injector change does not undo Fuel Trim.

#### Dead time

Port injectors have an opening delay that depends on battery voltage. Enter the voltage and dead time pairs from
the data sheet, or the value at 14 V alone and MxT estimates the curve with 1/V scaling. The calculated
`TVUB_PFI` stands beside the file's and can be edited or pasted over before writing. Direct injector dead time is
handled by the MED17 firmware and has no table to tune.

<img src="/documentation/images/med17/fueling_med17.png" alt="MED17 Injectors: the direct injector view with the E0 and E100 constants in the write band" width="800">

<a id="fueling-dual-injection--krkte_pfi--krkte_gdi"></a>

---

### Dual Injection (KRKATE_PFI & KRKATE_GDI)

The 2.5T TFSI (and other MED17 dual-fuel platforms) fire both port injectors and direct injectors at once, each
bank with its own constant. The ECU works out each bank's injection time from the same fuel mass:

```
te_pfi = rk_w × KRKATE_PFI × portShare + TVUB_PFI(ubat)
te_gdi = rk_w × KRKATE_GDI × (1 − portShare)
```

The share between the banks is what the **PFI Share** step sets. The direct injectors have the shorter time to
inject in, so the input is the longest DI on-time you allow at full load: about 6 ms for a DAZA high-pressure
pump and 5 ms for a DNWA.

#### PFI Share

1. Open **PFI Share** from the revision you want to tune
2. Choose the logs; the measured DI on-time and port share are read from them, weighted per map switch and fuel blend
3. Enter **Target DI on-time**
4. Compare **Suggested** with **In Rev. n** and **Change**, and edit or paste over the suggested cells if needed
5. Pick the map switches (all 10 by default, or any non-empty subset — shared with Fuel Trim and kept with the car) and write

On DAZA, a write updates both the warm and average-temperature sets (40 tables across all 10 switches on DS1,
or 2 tables on a stock definition). On DNWA, a write updates the warm set (20 tables on DS1, or 1 on stock).
Warm tables are solved to the DI on-time limit both ways; average-temperature tables are raised only, keeping
any higher existing cell untouched. The band names how many tables change, and only changed tables are written.

The chart shows the logged and the suggested DI on-time at full load against the target.

#### On-time...

The **On-time...** button holds what the suggestion is calculated with, and the calculators:

- the two constants, the rail and manifold pressures (default ECU reference pressures: 100 bar GDI and 3 bar PFI),
  gauge or absolute, or a tick when the constants already include the pressure correction
- target lambda, port dead time, the DI crank-angle window and the extended load range
- **Calculate at RPM**: port and direct on-time, duty and injection window at one operating point
- **RPM sweep**: the same over the rev range
- the reverse calculation: the port share each cell needs to hold the target DI on-time

The settings in the dialog drive the suggested table. The pressure correction applied to a constant entered at
another pressure is `× sqrt(reference / operating)`.

<img src="/documentation/images/med17/dual_injection_port.png" alt="MED17 Injectors: the port injector view with the E0 and E100 constants in the write band" width="800">

<img src="/documentation/images/med17/dual_injection.png" alt="MED17 PFI Share: suggested share and DI on-time at full load" width="800">

---

### Fuel Trim (rk_w Correction)

ME7 relies on MAF linearization (MLHFM) to get air metering right — if the MAF drifts, you correct the linearization curve. MED17 doesn't work this way. The adaptive VE model (`fupsrls_w`) handles air metering internally, and when it drifts, the ECU compensates through short-term and long-term fuel trims (STFT/LTFT). Persistent trim offsets indicate that the base `rk_w` (relative fuel mass factor) map is wrong for the current hardware.

The Fuel Trim tab is the MED17 equivalent of the ME7 Closed Loop MLHFM workflow. Instead of correcting a MAF linearization curve, it corrects the `rk_w` multiplicative fuel correction map.

#### Algorithm

The FuelTrimAnalyzer works as follows:

1. **Parse logs:** Load one or more DS1 CSV files containing fuel trim data
2. **Bin samples:** Steady-state closed-loop samples' RPM (`nmot_w`) and load (`rl_w`) are mapped onto the `rk_w` grid using bilinear inverse-distance weights. The combined multiplicative trim (`STFT * LTFT - 1.0`) plus additive low-load trim (`rka_w` converted to equivalent `%` at each sample's load when logged) is accumulated per cell
3. **Robust aggregation:** Cells meeting the minimum sample threshold (default 3 samples) use a Huber-weighted median estimator (default `outlierTolerancePercent = 5%`) that downweights transient spikes without arbitrarily capping genuine large steady-state hardware offsets
4. **Apply:** The corrected `rk_w` value adds the learned percentage delta onto the base `rk_w` (or DS1 `rkw` trim) cell — positive correction adds fuel, negative removes it, with optional **Smooth Neighbors** blending for sparse adjacent cells
5. **Flag warnings:** Cells where the trim correction exceeds +/-3% (and cells hitting binary encoding limits or unlogged neighbors) are flagged with diagnostic warnings and sample counts

Every written table is corrected from its own words in the base revision, not from the configured table's. The base is the revision the draft starts from. The logs must come from that revision or from one with the same fueling maps.

When the draft has another load or rpm axis than the base revision, with the same number of breakpoints, as after
[Range](#range-stretch-the-axes-the-logs-run-past), Fuel Trim first reads each base table at the draft's breakpoints,
with Range's resampling and rounding, and sorts the log samples into them. A cell the logs do not correct then holds
what Range wrote. With another number of breakpoints MxT refuses the write.

#### What to Log (DS1)

| Signal | Purpose |
|--------|---------|
| `nmot_w` | RPM axis for binning |
| `rl_w` | Load axis for binning |
| `fr_w` (or `frm_w`) | Short-term fuel trim |
| `fra_w` | Long-term fuel trim |

MxT's log reader also takes, row by row, the map switch (`mapswitch`), the ethanol content (`ethanolpercent`) and the fuel, ignition and load blends (`blendfuel`, `blendignition`, `blendload`). A DS1 log samples them on some rows only, so each row takes the last value up to it; a cell that is not a number leaves the value unknown until the next one. No page weighs samples by the blends or by the stock file's factors yet. A time column logged in milliseconds under `Time(s)` is read in seconds.

Log at a variety of RPM and load conditions — idle, cruise, part-throttle, light boost. The more operating points covered, the more complete the correction. Multiple log files can be loaded simultaneously.

#### Usage

1. Select the `rk_w` map definition in **Setup** under Maps in the definition
2. Open the **Fuel Trim** tab (shown on MED17 cars)
3. The tab reads the DS1 logs of every revision since the last change to the fueling maps, and the logs bar names a revision that is left out; use **Import logs into Rev. 0…** or **Change logs** in the logs bar to choose them
4. Look through the views. **Proposed** is the corrected map, **In Rev. n** is what the draft holds now, **Change** is the proposal against the base revision. **Samples** shows the sample count of each cell and whether it was corrected, stayed within the threshold (3% by default) or had too few samples
5. Select a cell to see its old and new value and the reason. **Keep Rev. n** leaves that cell at the base value in every table that is written
6. Set the filters with **Filter…** in the Samples view
7. In the write band pick the map switch (its HO1 to HO3 gasoline and ethanol tables are written together; the picker starts on the switch the log ran on), or tick **All n tables**. A BIN without switch copies has no picker and all its `rk_w` tables are written
8. Press **Write n tables to Rev. n**. The write goes into the draft at once, as one batch: if any table cannot take its values, nothing is written. Erased tables (0xFFFF) are skipped and named

<img src="/documentation/images/med17/fuel_trim_med17.png" alt="Fuel Trim: corrections from DS1 logs on the rk_w grid, ready to write to the draft" width="800">

#### When to Use

- **After hardware changes** that affect volumetric efficiency: turbo upgrade, intercooler swap, intake modifications, cam changes
- **When trims are persistently off-center** across the operating range — if the ECU is always adding or removing 5%+ fuel in certain cells, bake that correction into the base map
- **Iteratively** — like Closed Loop MLHFM on ME7, this is a log-correct-flash-repeat process. One round gets you close; two or three rounds get you tight

<a id="lambda-target"></a>

### Lambda Target

**Fueling → Lambda Target** edits the component-protection lambda target maps (`KFLBTS`) from a full-load lambda target while preserving low-load cruise cells.

- **Load ramp**: Cells at or below `100 %` relative load keep zero weight and stay byte-identical to the file; cells ramp linearly between `100 %` and `150 %` load from each RPM row's last zero-weight cell toward the target. RPM rows that are entirely `1.0` in a mixed table remain untouched, while an all-`1.0` table follows the target across every row.
- **DS1 map switches**: On DS1 binaries with DS1 definitions, choose **Fuel** (`Gasoline` / `Ethanol`) and **Map switch** (`0`–`9`), or enable **All 10 map switches** (off by default) to propagate each changed fuel's target across all ten switches using every table's own grid and low-load edges.
- **Stock definitions**: When a stock definition is open, MxT stays on the native flap / valve-lift state maps (`KFLBTS`, `KFLBTSLBKO`/`KFLBTSL`, `KFLBTSSP`/`KFLBTSVS`, `KFLBTSLBSP`/`KFLBTSLVS`), each with its own cell edits and **Reset**.
- **Activation threshold (`KLTAIKRBTS`)**: When `KLTAIKRBTS` is present and any point sits above `300 °C`, MxT shows the threshold field and offers `300 °C` alongside changed lambda maps (or by itself when typed). Once every point is at or below `300 °C`, the field hides. The component-protection activation delay (`KFZLBTS`) is left untouched, and on definitions without `KLTAIKRBTS` (such as DNWA / TT RS files with `ExhMgT_tWallMnfldCptProtn_T`), the unverified threshold is omitted and left untouched.
- **Rich-limit advisory**: If any proposed cell sits richer than `CoEng_ratLamHomMin_Crv` or `KFLBTSBG`, MxT shows an advisory noting the active rich floor without blocking the write or modifying the limit maps.
- **Full-throttle trace**: Plots the file's highest-load trace (dashed) against the proposed trace (solid), with optional full-throttle wideband samples (`lamsoni_w`) filtered to the selected DS1 fuel and switch. Logs are never required.

---

## Pressure Sensors

Open **Air Model → Pressure Sensors**. There is one card for each sensor, **Manifold** and **Before the throttle**, with the constants the file holds: factor and offset, then the sensor type on a digital (SENT) sensor or the upper and lower voltage limits on an analog one. Type the fitted sensor's values over them. A digital manifold sensor's factor and offset are stored twice, and one field sets both. **Reset** takes a card's typed values back.

**Highest reading** is the absolute pressure the constants reach at the largest signal, or the stored limit (`PVDMX` before the throttle, `PSRMX` in the manifold) if that is lower. On a digital sensor the largest signal is taken to be 3896 counts, from the Infineon KP276A1201 data sheet. MxT does not write the limits. When one lies below the sensor's new top, the card and the write band say so, and the write stays available.

The write puts the constants that changed into the draft in one batch, eight at most. A constant the definition lacks is named and the others can still be written. A value the definition cannot store greys the button and says why.

## Torque & Timing

### KFLMIOP (Load/Fill to Torque)

KFLMIOP is the optimum torque table — and it's the map that confuses more people than any other. Most of that confusion comes from the word "torque," because KFLMIOP doesn't contain torque values in any physical unit. It contains *normalized* torque — a value between 0% and 100% that represents the ratio of current load to the maximum load the MAP sensor can see.

#### DS1 Scalar Mode

On MED17 with DS1 aftermarket calibrations, KFLMIOP is often reduced to a **scalar constant** (a 1x1 map with no axes). DS1 bypasses the native torque-demand architecture entirely — it uses only the boost pressure target as the output regulator, so the full torque normalization table is unnecessary. MxT auto-detects this condition and switches to scalar rescaling mode. Instead of the full table rescale workflow, you just enter a target max load percentage and MxT handles the rest. The KFLMIOP scalar is typically set to 400% on stock DS1 setups.

Understanding this normalization is the key to everything that follows. Get it right and the rest of the calibration tables fall into place. Get it wrong and you'll spend weeks chasing torque monitoring interventions that make no sense.

Note that KFLMIRL is the inverse of KFLMIOP, not the other way around.

#### MDNORM (2D table)

Where KFLMIOP is a full table, its values are normalised to MDNORM (Nm). Raise MDNORM when you extend load past about 400 %, or the top cells run out of range at 99.998 %.

#### Tuning Philosophy

KFLMIOP describes the optimum engine torque at each load/RPM point, but it does so as a normalization relative to the MAP sensor's maximum measurement capability.

"Torque" here is a value between 0 and 1 (or 0% and 100%). Each cell in KFLMIOP represents: *at this load and RPM, what fraction of the MAP sensor's maximum theoretical load does optimum torque represent?*

This is the part that breaks when you change hardware. If you upgrade to bigger turbos that can produce more pressure than the MAP sensor can measure, you need a bigger MAP sensor — and the moment you change the MAP sensor limit, *the denominator changes for every cell in the table*. KFLMIOP needs to be rescaled, not extrapolated.

MxT handles this by taking your new maximum MAP pressure, rescaling the load axis via PLSOL, and then renormalizing the torque values. KFLMIOP can also be converted to a boost table via the PLSOL calculation after you've derived peak load. Unless you have access to a dyno, there's no way to derive OEM-quality KFLMIOP for your specific hardware. MxT's rescaling is a principled approximation — better than extrapolating or just widening the axis and hoping for the best.

Additional empirical tuning points:

* Any part of KFLMIOP (load/RPM range) that can only be reached above ~60% wped_w is unrestricted and can be raised to keep mimax high such that requested load does not get capped.
* Ensure that mibas remains below miszul to avoid intervention (which you will see in mizsolv) by lowering KFLMIOP in areas reachable by actual measured load. This mainly becomes a concern in the middle of KFLMIOP.

#### Usage

All MED17 torque and timing maps share the unified **Torque & Timing** page (`KFLMIOP`, `KFLMIRL`, `KFZWOP`, `KFZW`, `Knock`) with **MDNORM** beside the target rows and one pinned write band.

* On opening, **Target (Desired)** starts at **Current (Analyzed)** so zero maps are queued until you change a target, `MDNORM`, max load, axis, or cell.
* On a DS1 definition (`404E_normal.xdf`), changing the target and `MDNORM` writes all **27 logical maps** in one atomic batch: `KFLMIOP` (1), `KFLMIRL` (1), `MDNORM` (1 logical entry updating all 3 synchronized `MDNORM` / `MoF_trqNorm_C` / `MoX_trqNorm_C` scalar addresses), all 4 `KFZWOP` mode maps (`Native`, `GDI`, `PFI`, `GDI+PFI`), and all 20 DS1 `KFZW` switch slots (`Gasoline 0..9` and `Ethanol 0..9`).
* Use the **Charts** toggle inside the **KFLMIOP** pill for boost curves and deltas (`PSI` / `mbar abs`), and the **Gasoline** / **Ethanol** + `0..9` controls inside the **KFZW** pill to inspect or edit individual slots.
* On **Knock**, the write band picker targets the logged DS1 `mapSwitch` slots (and fuel bank by logged `ethanolPct`), or **All 10 map switches**.

<img src="/documentation/images/workflow/med17-calibration.png" alt="KFLMIOP on a DS1 car: the max load ceiling and the rescaled table" width="800">

Note that KFLMIOP also produces axes for KFLMIOP, KFZWOP, and KFZW so you can scale your ignition timing correctly.

---

### KFLMIRL (Torque to Load/Fill)

KFLMIRL is the inverse of KFLMIOP. It exists entirely as a lookup optimization — so the ECU doesn't have to search KFLMIOP every time it wants to convert a torque request into a load request. If KFLMIOP says "at this load and RPM, optimum torque is X%," then KFLMIRL says "for X% torque at this RPM, the required load is Y%."

This means KFLMIRL is mechanically derived from KFLMIOP. If you change KFLMIOP, you must regenerate KFLMIRL or the ECU's torque-to-load conversion won't match its load-to-torque conversion. The ECU will notice this inconsistency and it will not be subtle about letting you know. That is why both maps share the **KFLMIOP / KFLMIRL** page and its one write button.

#### DS1 Scalar Mode

When KFLMIOP is a DS1 scalar, KFLMIRL is rescaled along its own load axis to the target max load ceiling. MxT detects the scalar condition automatically and shows KFLMIRL under the max load ceiling — enter the target max load and the rescaled KFLMIRL is generated. No table inversion needed when the input is a single number. Until you change something on it, KFLMIRL stays as it is in the file and only the ceiling is written.

<img src="/documentation/images/med17/kfmirl_med17.png" alt="KFLMIRL on a DS1 car: the load axis rescaled to the new ceiling" width="800">

#### Algorithm

Inverts the input for the output. That's it. It's a matrix inversion, not a personality test.

#### Usage

* Open the **KFLMIRL** view of the **KFLMIOP / KFLMIRL** page. **KFLMIRL (Calculated)** is the inverse of the KFLMIOP on the page; check it against **KFLMIRL (Original)**
* To ask for another load at a torque request, type it into **KFLMIRL (Calculated)**. **Reset** goes back to the inverse. A later KFLMIOP write works KFLMIRL out afresh, so do this last
* The RPM axis follows KFLMIOP's. Type a breakpoint to change it
* **Write KFLMIOP + KFLMIRL to Rev. 1**. Tick **Keep KFLMIOP as it is** to write KFLMIRL alone

---

### KFZWOP (Optimal Ignition Timing)

If you modified KFLMIRL/KFLMIOP, you need to extend the KFZWOP axis to cover the new load range. KFZWOP defines the ignition advance at which the engine produces maximum torque (MBT) for each load/RPM point. If your load axis doesn't reach your actual operating range, the ECU is flying blind on timing.

<img src="/documentation/images/med17/kfzwop_med17.png" alt="MED17 KFZWOP: the original map beside the rescaled one" width="800">

#### Algorithm

The input KFZWOP is taken to the new load axis (engine load from the generated KFLMIOP) in one of two ways:

* **The edge is held** for a map that reads the same axis storage as KFLMIOP (KFZWOP modes on that axis) when KFLMIOP moves that axis. Each row is interpolated inside the old range and repeats its last value past it, which is what writing KFLMIOP leaves in the file.
* **The row is extrapolated** linearly past the old end, never below −13.5°, for a map with a load axis of its own, and for the map whose breakpoints you type on its own page without a new target. KFLMIOP, which then only shares the axis, holds its edge.

The page says which of the two it did.

**Pay very close attention to the output.** Extrapolation works reasonably for linear functions. Ignition timing as a function of load is *not* a linear function — at high loads, optimal timing decreases rapidly to avoid detonation, and a linear extrapolation will happily suggest advancing timing into knock territory. The math doesn't know this. You do. Examine the output and make sure it's physically reasonable before using it. You will almost certainly have to rework the high-load end of the output manually.

If you extrapolate ignition timing and flash it without checking, you deserve whatever happens next.

#### The four mode maps

MED17 keeps one KFZWOP per injection mode: native, GDI, PFI and GDI+PFI. DS1 does not replace them with map-switch tables, as it does with KFZW. Maps that share an axis are resampled together when you write.

#### Usage

KFZWOP and KFZW are pills of the **Torque & Timing** page. The one write band at the bottom names the maps that would change and writes them together.

* The page reads KFZWOP from the BIN and takes its new load axis from KFLMIOP; edit the load and RPM axes if you need other breakpoints
* **KFZWOP (Original)** is the map in the file and **KFZWOP (Calculated, Editable)** the one that is written. Type or paste into it to change the timing. **Reset** takes back what you typed. **Charts** shows both
* A cell you typed keeps its load and RPM when you move an axis afterwards. MxT says how many cells are past the original axis range, and whether they were extrapolated or hold the edge value
* **Write KFZWOP to Rev. 1**. Write KFLMIOP first: KFZWOP shares its load axis

---

### KFZW/2 (Ignition Timing)

Same story as KFZWOP — if you modified KFLMIRL/KFLMIOP, you need to extend KFZW/2 to cover the new load range. KFZW defines the *actual* ignition timing map (as opposed to KFZWOP's *optimal* timing), so the same warnings about extrapolation apply — arguably more so, since KFZW is what the ECU actually fires the spark plugs with.

<img src="/documentation/images/med17/kfzw_med17.png" alt="MED17 KFZW in Multi-Switch mode with the DS1 fuel-blend maps" width="800">

#### Algorithm

The input KFZW/2 is extrapolated to the input KFZW/2 x-axis range (engine load from generated KFLMIOP). A KFZW that reads the same axis storage as KFLMIOP holds its edge instead, as KFZWOP does.

**Pay very close attention to the output.** Same warning as KFZWOP — extrapolation of a non-linear function will produce garbage at the extremes. Optimal ignition advance does not increase linearly with load. At high loads, it decreases. A linear extrapolation doesn't know this and will suggest timing values that will detonate your engine. Check the output. Rework the high-load cells manually. This is not optional.

#### Multi-Switch Mode (DS1 Fuel Blend Maps)

On MED17 with DS1 aftermarket calibrations, KFZW uses a 20-slot map-switch architecture across two fuel banks (`Gasoline 0..9` and `Ethanol 0..9` — 10 map-switch slots × 2 fuel banks):

| Switch Slot (`mapswitch`) | Gasoline Bank | Ethanol Bank |
|--------------------------|---------------|--------------|
| Slot `0`..`9` | `Gasoline 0` .. `Gasoline 9` | `Ethanol 0` .. `Ethanol 9` |

On a DS1 car, you can open the Multi-Switch control to edit all ignition switch slots together. You can add individual switch maps from your XDF or load all discovered DS1 switch maps at once, rescale them to a new max load ceiling simultaneously, compare them side-by-side in tabs, and write them into the draft in one operation.

This matters because when you rescale the load axis, *every* active ignition switch map needs to match — not just the one you're looking at. Having all Gasoline and Ethanol switch slots visible and rescalable together prevents the "I rescaled Gasoline 0 but forgot about Ethanol 2" class of mistakes. Those mistakes end with knock.

#### Usage

* Pick the **KFZW** pill on the **Torque & Timing** page. It takes its new load axis from KFLMIOP; edit the load and RPM axes if you need other breakpoints
* **KFZW (Original)** is the map in the file and **KFZW (Calculated, Editable)** the one that is written. Type or paste into it to change the timing. **Reset** takes back what you typed. **Charts** shows both
* A cell you typed keeps its load and RPM when you move an axis afterwards. MxT says how many cells are past the original axis range, and whether they were extrapolated or hold the edge value
* **Write KFZW to Rev. 1** writes it
* **DS1 multi-switch:** Open **Multi-Switch**, add each fuel-blend map from your XDF with **+ Add Switch Map** (or take them all with **Load All DS1 Switch Maps**), enter the new max load ceiling, and write them all to the draft at once

---

## Boost

### Signal Chain (MED17)

#### Optimizer (MED17)

What the Optimizer screen did is now **Signal Chain**, the first screen of **Boost** on the car's rail. Each map it used to
write belongs to its own step page, and Signal Chain writes what those pages calculate, together.

It reads the revision's WOT logs and shows the chain from load request to boost. MED17 has two checked links, each with a
card for its step, and two steps the ECU adapts itself, drawn dashed:

| Link | Step | Maps |
|------|------|------|
| Torque | **Torque & Timing** | KFLMIOP, KFLMIRL |
| Boost | **Boost Control** | KFLDRL or KFLDIMX |

There is no VE link: the adaptive `fupsrls_w` handles it, so a load that stays off with boost on target points to hardware
(boost leak, wastegate, turbo) rather than to a map.

Each card says how many WOT rows were on target, and the link to work on is marked **Fix first**. **Show rows** draws
requested against actual over engine speed. The load target is the file's at each engine speed; it is not typed. It is
the lower of the torque limit (KLMDMXNMOT and KFMDRLMXNMOT, read as load through KFMIRL) and the temperature limit
KFRLXTSRN, and LDRXN where the file has neither. A row that asks for less than KFRLXTSRN allows, because another limit
holds it, is counted apart.
A warning appears only for what the logs reached, including direct injectors past their window.

#### Prerequisites

Before using Signal Chain, you should have already:

1. **Calibrated KRKATE_PFI and KRKATE_GDI** (Fueling → Injectors) for both injector banks
2. **Defined KFLMIOP/KFLMIRL** (torque and load tables) scaled for your hardware
3. **Rough KFLDRL baseline** from Boost Control or manual tuning

MED17's adaptive VE model (`fupsrls_w`) eliminates the need for manual MAF scaling.

#### How It Works

Each map comes from its step page's own calculation: [KFLMIOP](#kflmiop-loadfill-to-torque),
[KFLMIRL](#kflmirl-torque-to-loadfill) and [LDRPID](#ldrpid-feed-forward-pid). A KFLMIOP row whose new torque the map
cannot store stays as the BIN has it and is named.

#### What to Log (DS1)

| Signal | Description |
|--------|-------------|
| `nmot_w` | Engine speed (RPM) |
| `wdkba` | Throttle plate angle (%) |
| `ldtvm_w` (or `tvldste_w` in a log without it) | Wastegate duty cycle (%) |
| `pu_w` | Barometric pressure (mbar) |
| `psrg_w` (or `pvdg1_w` / `pvdkds_w`) | Actual manifold / pre-throttle pressure (mbar) |
| `pvds_w` | Requested pressure before throttle (mbar) |
| `rlsol_w` (or `rlmds_w`) | Requested load (%) |
| `rl_w` | Actual engine load (%) |
| `fupsrls_w` / `pbrints_w` | Live adaptive VE factor and residual-gas partial pressure |
| `ti_l` / `InjSys_facPrtnPfiTar` / `mapswitch` / `ethanolpercent` | Optional WOT DI on-time, PFI split, and DS1 fuel/slot diagnostics |

Get WOT pulls across the full RPM range. DS1 logs need no log header setup: MxT matches the signal names from the CSV.

#### Usage

1. Open **Signal Chain** under **Boost**
2. Import the logs or pick them with **Change logs**. Each step reads its own page's choice of logs; where it differs, the
   step says which
3. MAP Tolerance, KFLDIMX Overhead and Min Throttle Angle are on **Setup**, under **Signal Chain Parameters**
4. In the write band, tick the steps to write and press **Write**. All of it goes into the draft in one write, or nothing
   does
5. Preview the draft on **Simulate**, which shows the predicted boost and load against their targets. **Simulator inputs**
   counts what it read from each BIN, and **Show list** names each map or constant with its address, or the default used in
   its place, or that it is not modelled. A figure marked **default** rests on such a default in one of the two BINs.

   **Calibration diff** lists the maps that changed between the files. **Checks** runs the draft at four intake
   temperatures and three ambient pressures in each offered gear. Select a result to open its worst case and select
   it again to return to your previous view. The checks leave writes and exports available. The diamond marks
   a condition outside the logs. On charts, the shaded error band comes from past revisions and **Beyond the logs**
   marks the engine speeds outside recorded coverage.

   The DS1 fuel and slot pickers appear when the chosen files have active switch calibration. The simulated target
   lambda follows the selected fuel and slot. A stock definition opens Simulate without these pickers. The example
   DS1 sweep on an Apple M3 Ultra Mac Studio took 0.128 s for 72 cases and 0.136 s with fit, each the median of five
   runs. See the [checks and chart layout in the ME7 guide](me7-calibration-guide.md).

   The run takes from the car's logs:

   | What | From the logs | Without them |
   |------|---------------|--------------|
   | Wastegate | The boost this revision's pulls held at each engine speed and duty; past the duties logged, a straight line carries on | A straight line over duty |
   | Intake temperature | **IAT (°C)** is the start of the pull, and it climbs as in your logged pulls (four or more) | It stays at **IAT (°C)** |
   | Knock | The retard your pulls expect at each point comes off the torque | No retard |

   Exhaust temperature is estimated from load and speed. Injection time is modelled for port injection only, and
   mixture adaptation is the trim your logs show

   The **ECU** and **Engine** error figures under the title, and **Open this run in the Plotter**, work as described in
   the [ME7 guide](me7-calibration-guide.md). Simulated values the DS1 logs have no channel for, such as the parts of
   the boost controller's duty, appear under names that start with `sim_`
6. Flash, log again, and work on the next link

<img src="/documentation/images/med17/optimizer_med17.png" alt="MED17 Signal Chain" width="800">

`mxt-cli optimize` and the MCP tool `mxt_optimize` run the same analysis headless.

---

### PLSOL (Pressure to Load Conversion)

PLSOL is your reality-check calculator. It answers the question every tuner eventually asks: "how much boost do I actually need to hit X% load?" — and, by extension, "can my hardware even do that?"

The model is deliberately simple. The *only* parameter that affects load is pressure. Barometric pressure, intake air temperature, and the pressure-to-load conversion factor are all treated as constants. This means the model says 16 psi is 16 psi no matter what turbo produces it — a stock turbo making 16 psi and a GT35R making 16 psi produce the same load at the same RPM.

Despite the simplicity, this model is remarkably consistent with real-world results. The reason it works is that the ECU *itself* uses this simplified model — so even if the physics are more complex, the ECU's behavior follows this math.

You can edit barometric pressure, intake air temperature, and the pressure-to-load conversion to see how the ECU would respond to these parameters changing in the real world.

#### Writing the boost limits (DS1)

On a DS1 file, **Boost Request** writes the limits of each map switch. Pick the **Map switch**, then:

- **Boost limit** (`KFVNTUXS`): type mbar absolute per engine speed. It is stored as a pressure ratio over every
  ambient pressure column of that speed, for both fuels, from the ambient pressure on the page; a fuel that already
  asks for exactly the typed boost keeps what it holds. The load row beside
  it is `(boost - pbrints_w) * fupsrls_w`; without a `pbrints_w` no load is shown.
- **Load limit** (`KFRLXTSRN`, % over engine speed and intake temperature): a typed cell goes to both fuels. Cells
  below the load the boost takes are marked.
- **Boost ceiling** (`PVDSRXABS`, mbar absolute): raised to the first value it can store when the request is above
  it; a value you type stays.

The sensor limit is 100 mbar below the highest pressure the file's pressure sensors read. When a boost you change is
above it at the ambient pressure on the page, the band says so and links to **Pressure Sensors**; you can still
write. A ceiling you change is not compared. A file that does not say what its sensors read has no limit.

**All 10 map switches** puts the picked switch's changed rows and cells on every switch. It is refused unless all
twenty tables are there on the same axes. The band writes one batch to the draft. The compressor outlet temperature
limit (`KFVVTVATU`) can still hold boost below these; MxT does not write it. A file without DS1 map switches
cannot be written here; it keeps the calculator below.

MED17's **Boost Request** page displays **mbar absolute** only (pills **Request**, **Airflow**, and **Horsepower**). It keeps **Boost for the load** (`psrs_w = rlsol / fupsrls_w + pbrints_w`) with a **Target Load (%)** calculator underneath. `fupsrls_w` defaults to **0.1037 %/hPa** when no log is loaded and is automatically extracted from WOT DS1 logs; `pbrints_w` defaults to **0.0 hPa** with a warning that the curve reads low until logged or entered by hand.

#### Log Overlay

Boost Request overlays the WOT data points of the revision's DS1 logs on the **Boost for the load** chart (`mbar absolute` over `% load`); its logs bar names the logs it read, and **Change logs** picks others. On MED17, the overlay extracts the mean `fupsrls_w` and `pbrints_w` directly from the logs and auto-fills them into the calculator.

<img src="/documentation/images/med17/plsol_med17.png" alt="MED17 PLSOL, Load: requested pressure over load with the logged WOT points" width="800">

#### PLSOL -> Airflow (Pressure to Airflow)

The **Airflow** pill estimates mass airflow (`g/s`) for a given relative load based on engine displacement and RPM.

<img src="/documentation/images/med17/plsol_airflow_med17.png" alt="MED17 PLSOL, Airflow: estimated airflow over load for the 2.5 L engine" width="800">

#### PLSOL -> Power (Pressure to Horsepower)

The **Horsepower** pill estimates brake horsepower (`bhp`) from airflow over relative load.

<img src="/documentation/images/med17/plsol_power_med17.png" alt="MED17 PLSOL, Power: estimated horsepower over load for the 2.5 L engine" width="800">

---

### LDRPID (Feed-Forward PID)

The stock boost controller is a PID loop that fights the wastegate. It works, but it's reactive — it waits for boost error and then corrects. A feed-forward (pre-control) factor tells the PID *approximately* what duty cycle to start with at each RPM and boost level, so the PID only has to handle small corrections instead of doing all the work from scratch. The result is faster spool, less overshoot, and more consistent boost curves.

This is one of the highest-value calibrations you can do. Highly recommended for any setup — stock or modified.

The linearization process is tedious to do by hand — you need WOT pulls at various fixed duty cycles, manual duty cycle vs. boost pressure plotting, and careful interpolation. MxT automates most of this. You provide the logs; it provides the linearization table.

<img src="/documentation/images/med17/ldrpid_med17.png" alt="MED17 Boost Control, Measured: WOT rows by duty over rpm, and boost over duty for the picked rpm" width="800">

#### Algorithm

The algorithm fits a one-dimensional polynomial to the duty cycle vs. boost relationship from logged data. This produces a smoother result from far more data — MxT can parse millions of data points across dozens of log files, versus the handful of points you'd get from doing it manually.

#### What to Log (DS1)

| Signal | Description |
|--------|-------------|
| `nmot_w` | Engine speed (RPM) |
| `psrg_w` (or `pvdg1_w` / `pvdkds_w`) | Actual manifold / pre-throttle pressure (mbar) |
| `pu_w` | Barometric pressure (mbar) |
| `wdkba` | Throttle plate angle (%) |
| `ldtvm_w` (or `tvldste_w` in a log without it) | Wastegate duty cycle (%) |
| `gangi` | Selected gear |
| `tans` | Intake air temperature (°C), optional, for **At 20 °C** |
| `plsolr_w` | Relative boost request (mbar), optional |

MxT's adapter layer handles the translation from DS1 signal names to the internal equivalents automatically. DS1 logs are detected by themselves and need no log header setup.

#### Usage

Use **Next run** in Boost Control to write the 0 % baseline to a draft. The ECU's minimum
duty still applies, so the log can show a small positive duty. Finish the run revision and import
its full-throttle log into that revision. The band offers the next duty once the logs show enough
samples at the duty written. A step is at most 10 percentage points. The sweep stops when it
reaches within 10 points of the lowest positive duty represented by older logs, or at 50 %.

A run makes KFLDRL and KFLDRLAVS where defined flat at the chosen duty. Above 0 %, the write can also
raise KLDLUL to leave 150 hPa above the predicted boost relative to the request. Review the
overboost cut in the band. If boost goes above the request, throttle closure can remove rows
from the full-throttle measurement.

Use **Use these logs** to finish from the selected logs before completing the sweep. The band
identifies any draft carrying a fixed-duty run or its raised cut. The finishing write puts the
calculated boost maps and restored protection into the draft together. The finishing write also offers KFDPVDPU where the logged ambient pressure supports it. MxT does not write KFTVLDREW, the duty the ECU falls back to after a boost fault. KFLDRL low lift returns to its pre-sweep values unless you edit it.

**Measured** counts the full-throttle rows by duty and rpm. Pick an rpm to see its boost over duty against the request, in mbar absolute. Under the chart are the measured table (**Non-Linear Boost**, which you can edit) and the **Linear Boost** table derived from it, both in psi over ambient.

**At 20 °C** (under **Options**, on by default) corrects boost above ambient using the logged `tans` before the rows are pooled. The feed-forward KFLDRL proposal and the agent's LDRPID calculator use the same correction. If no log has `tans`, the rows are used as logged. If only some have it, the rows without it are left out and counted.

The linearized duty cycle is proposed in **KFLDRL**, beside the table in the file. It may not be perfect out of the box — boost control linearization is sensitive to exhaust housing characteristics, wastegate spring rates, and turbo-to-turbo variation. Some manual adjustment is usually needed to get the final result dialed in.

For feed-forward pre-control, the proposed **KFLDRL** uses the duty of pulls on target and steps it away from the target. The file's **KFLDIMX** stays in use.

**KFLDIMX from steady duty** (in the write band, off by default, for a car that runs the Bosch PID) takes KFLDIMX from the duty your logs held while they were on the boost request, with 8 % over it, and leaves KFLDRL as the file has it. It needs at least ten full-throttle rows whose logged boost is within 50 mbar of the request. **Invert through KFLDRL** also starts from that duty, taken back through the file's KFLDRL, so the steady-duty choice is off while it is ticked.

The band lists the maps included in the finishing write. Untick an optional map to leave it as it is.

**Tracking** shows requested and logged boost by rpm with the signed error. **PID gains** shows **KFLDRQ0**, **KFLDRQ1**, and **KFLDRQ2** where the file has those maps.

Hand edits in the selected dynamic gain turn amber. The count above the table tracks that map's edits. **Reset** restores its suggestion, and typing after a write makes the changed gain available to write again.

- On MED17, the boost controller scales the gains by gear and altitude factor maps (`F0 = KLLDRQ0GANG × KFLDRQ0H`, `F1 = KLLDRQ1GANG × KFLDRQ1H`, `F2 = KLLDRQ2GANG × KFLDRQ2H`, with `fho = pu_w / 1013 hPa`).
- With a **0 % baseline** run, gear (`gangi`), ambient pressure (`pu_w`), and all six factor maps present, **KFLDRQ0** is `100 % / emax / F0` (using the largest `F0` across logged gears) and **KFLDRQ2** is capped at `0.6 × KFLDRQ0 × (F0 / F2)` (using the smallest `F0 / F2` across logged gears), `0` below 2500 rpm and outside 100–500 hPa of deviation; neither raises a cell above the file's value. **KFLDRQ1** keeps the log-based optimizer suggestion.
- Without a 0 % baseline, or when gear, ambient pressure, or any factor map is missing, the existing **PidGainOptimizer** suggestions are kept for **KFLDRQ0**, **KFLDRQ1**, and **KFLDRQ2** (MxT never assumes factor = 1).
- **Steady-state gains** (tick in the write band, available when the definition holds `LDRQ0ST`, `LDRQ1ST`, and **both** `KLUMDYLDRL` and `KLUMDYLDRR`) writes `LDRQ1ST = 0`, `LDRQ0ST` to the gain you enter, and both limiter curves to their largest encodable value in one atomic draft batch. If only one of `KLUMDYLDRL` / `KLUMDYLDRR` is defined, no run is offered.
- After logging the oscillation run, `LDRQ0ST = 0.4 × Kkrit` (`F0` cancels) and `LDRQ1ST = 0.5 × Kkrit × (F0 / F1) × 0.05 s / Tkrit`. If gear or ambient pressure is missing, gear changes inside the oscillation, or a factor map is absent, only `LDRQ0ST` is suggested and `LDRQ1ST` restores to the base revision's value. The next write leaving the run restores both `KLUMDYLDRL` and `KLUMDYLDRR` to the base revision's values. Logs driven on an oscillation run never feed `KFLDRL`, `KFLDIMX`, or dynamic gain suggestions.

One practical tip: at RPM ranges where the turbo can't produce enough boost to crack the wastegates, request 95% duty cycle. There's no reason to be conservative when you're below the wastegate cracking pressure — you want the turbo spooling as hard as possible.

#### Why LDRPID Matters on the 2.5T

The 2.5T with aftermarket turbos is where LDRPID really earns its keep. The stock PID was linearized for a turbo that doesn't exist on your car anymore — the boost response is completely non-linear, the PID hunts and overshoots, and you're left chasing boost control issues across the entire RPM range. LDRPID rewrites the pre-control table from your actual logged data, giving the PID a known-good starting point at every RPM breakpoint. This alone can save you dozens of log-and-reflash iterations.

---

*MxT is free software. It comes with no warranty. If you send 25 psi into a motor that can handle 15 psi because you didn't read the output, that's between you and your engine builder.*

*Built with mass quantities of coffee by [TracQi Technology](https://github.com/TracqiTechnology).*
