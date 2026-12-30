# MED17 Calibration Guide

This guide covers calibration workflows for Bosch MED17 ECUs — Audi RS3/TTRS 2.5T TFSI (EA855 EVO), 4.0T TFSI, 5.2 V10, and related platforms. For ME7 (B5 S4 2.7T, 1.8T), see the [ME7 Calibration Guide](me7-calibration-guide.md). For Motronic or MED9, see the [Motronic](../technical/motronic/motronic-tuning-workflow.md) and [MED9](../technical/med9/med9-tuning-workflow.md) tuning workflows.

Calibration order matters. Start with fueling (both port and direct injectors), then torque/load tables, then boost PID. MED17's adaptive VE model eliminates the need for manual MAF scaling, and the throttle control architecture is handled internally — so the tools that apply to ME7 (MLHFM, KFVPDKSD, WDKUGDN, Alpha-N) are not covered here. One less thing to calibrate, one less thing to get wrong.

This guide is the companion to the [README](../README.md#tool-catalog). Where the README tells you *what* each tool does and *whether* you need it, this guide tells you *how* — step by step, with screenshots, algorithms, and the kind of detail that only matters when you're actually doing the work.

---

## Before You Start: The Car, the Draft and the Logs

The calibration tools in this guide are tabs of **Calibration** on a MED17 car's rail. If you have not made the car yet, the [README](../README.md#the-workflow-step-by-step) walks through it: add a customer, create the car from its stock BIN, and import your DS1 logs.

The tools share the same car, draft and logs:

* **Setup holds the car.** Its name, customer, BIN and definitions are on **Setup**. **In use** marks the definition the tools read, **Use** switches, and **Add definition** registers another and puts it in use. The choice stays with what is open, the draft or the revision being viewed, and changes no other one. The map each tool reads and writes is assigned under **Maps in the definition** (**Choose** for an empty picker slot and **Change** for an assigned slot). A profile under **Profiles** applies its assignments. DS1 logs need no log header setup.
* **Maps in the definition** counts the maps MxT read and wrote back unchanged in a temporary BIN copy. The total includes rows marked **Not found** and maps with a writer refusal. If any map passes the check, the rail leaves out steps whose maps are all missing or fail. When every checked map fails, Setup shows the reasons and the rail keeps the steps available.
* **Tools write only into a draft.** The stock BIN is Rev. 0 and stays locked. The first write starts a draft from the revision on screen. The changes picker in the bar lists changed maps and lets you discard the draft. MxT does not update MED17 checksums: your flashing tool has to.
* **Logs are filed on the revision they were recorded or imported for.** New logs go to the newest finished revision while it has no logs, otherwise to the one marked **On the car**, and mark it. Choose **Mark on the car** on **Revisions** after flashing an older file back. The correction tools VE Model, Closed Loop, Open Loop MAF, Knock and PID gains start with that revision's logs where the step is available. Boost Control and Intake Temp pool logs from revisions whose measured full-throttle boost agrees with the revision on the car. Fuel Trim, PFI Share and Boost Request pool revisions whose fueling agrees.

When no revision is marked **On the car**, the correction tools start with the open revision. If it has no compatible logs, VE Model and PID gains can use the newest revision with compatible logs unless the recorded boost shows a disagreement. The import button files new logs under the newest finished revision.

Closed Loop, Open Loop MAF, Knock and VE Model start with the source revision’s logs unchecked when the relevant fueling, ignition or VE maps differ from the open revision. Tick a log in **Change logs** to use it. A selection stays with the revision you made it on: once you open one whose maps differ, these tools go back to their automatic logs.

PID gains uses the logs from the revision on the car even when they fall outside the Boost Control pool’s dates. A selection applied in **Change logs** is shared by both views. Reset the selection in the picker to restore each view’s automatic logs. If the on-car revision has different dynamic gain maps from the open revision, PID gains keeps the logs for tracking and shows **Gains differ**. Pick logs by hand to use them in the optimizer.

Open **Change logs** to set the inclusive **From** and **To** dates. The range starts at the latest definition change, or the oldest log if the definition has never changed, and ends at the newest log. You can move either date. MxT saves the range with the car. Log ticks last for the session. The picker starts with disagreeing revisions unchecked, and you can tick them in.

The first day with learned trim after a fueling change starts unchecked until a run accumulates 60 seconds with each learned trim staying within two percentage points. Flat logs add no time. When the run qualifies, MxT includes its logs from the start of the run. Logs without learned trim and logs on later days are eligible as usual.

An amber dot on a rail item, step or view marks a result ready to write. A lime dot marks a map changed in the open draft. When all pending writes are complete, an idle write band offers **Finish Rev. 1**. Then choose **Export Rev. 1…** in its row on **Revisions** to flash. An idle band offers **Import logs into Rev. 1…** once the finished revision is ready for its first log, which marks it on the car. **New car** takes a BIN, which decides the workflow and finds the definition beside it; a car can also be made without one and given a BIN later with **Import BIN**. If a draft's BIN is deleted or damaged outside MxT, the draft bar offers **Discard draft…**, which removes that draft only; finished revisions stay.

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
| Torque Tables | KFMIOP / KFMIRL | KFMIOP / KFMIRL, with MDNORM and pedal maps following Max Load |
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

A new MED17 car without a profile starts with gasoline density of 0.7135 g/cc and a stoichiometric AFR of 14.7. The 2.5 TFSI engine and injector defaults apply when the BIN contains an ECU part number with three uppercase letters or digits followed by `907404`. Cars without that evidence use the generic engine defaults. Each revision keeps its definition. Existing projects use saved strategy values when the binary evidence is inconclusive. A car made with a profile of your own starts with the densities in that profile. An engine size or cylinder count that was not set on the car the profile was saved from is not in it: on a new car it stays blank, and on a car that has one it is left alone.

---

## Do I Need Calibration? (MED17 Hardware Reference)

The 2.5T cars make insane power very easily and get into high load territory fast. The EA855 EVO responds aggressively to bolt-on modifications — a downpipe and tune can push you well past the stock load range. It's the kind of engine that rewards bolt-ons so generously that people forget to recalibrate the ECU until something stops adding up. Once you're running aftermarket turbos, you'll need to rescale KFMIOP/KFMIRL and redo the entire PID setup (KFLDRL + every table in the PID chain) because the stock PID was linearized for a turbo that doesn't exist on your car anymore.

**When log-driven corrections are enough (no calibration):**
- Stock or lightly modified turbo (stock frame turbo with tune)
- Stock MAP sensor range is adequate
- Boost and load are within the stock table axes

**When you need full calibration:**
- Aftermarket turbo that exceeds the stock MAP sensor range
- Load exceeds the KFMIOP axis ceiling
- LDRPID pre-control is completely wrong for the new turbo response
- You've changed injectors on either bank (port or direct or both)

---

## Table of Contents

By the groups and steps of the car's rail.

**Fueling**

1. Injectors: [Fueling (KRKATE & Injector Scaling)](#fueling-krkate--injector-scaling)
2. PFI Share: [Dual Injection (KRKATE_PFI & KRKATE_GDI)](#dual-injection-krkate_pfi--krkate_gdi)
3. Fuel Trim: [Fuel Trim (rk_w Correction)](#fuel-trim-rk_w-correction)

**Air Model**

4. [Pressure Sensors](#pressure-sensors)

**Torque & Timing**

5. [KFMIOP (Load/Fill to Torque)](#kfmiop-loadfill-to-torque)
6. [KFMIRL (Torque to Load/Fill)](#kfmirl-torque-to-loadfill)
7. [KFZW Ignition](#kfzw-ignition)

**Boost**

8. [Corrections from WOT logs](#corrections-from-wot-logs-med17)
9. Boost Request: [PLSOL (Pressure to Load Conversion)](#plsol-pressure-to-load-conversion)
10. Boost Control: [LDRPID (Feed-Forward PID)](#ldrpid-feed-forward-pid)
11. [Intake Temp](#intake-temp)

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

Fuel Trim corrects Bosch's three direct homogeneous fuel-mass tables. On DAZA with DS1, **All map switches** also
writes each of the 60 gasoline and ethanol copies, for 63 in total. Pick a set of switches to write six tables per
switch. Fuel Trim and PFI Share use the same selection. A stock definition writes the three Bosch tables.

#### Load and RPM axes

The load row opens on a stretch when Max Load in the file or the highest logged load is past the last breakpoint.
The RPM row follows the highest logged engine speed. Type over any breakpoint or use **Reset** to restore the
proposal. To keep an axis, enter its current breakpoints. The proposal keeps the old top as a breakpoint and
preserves the lower breakpoints. Past the old load top each map follows its own slope. Past the old RPM top it
holds its last value. Dashed cells extend past the stored axis without a trim correction.

You can write the axes before recording a log. Every map on a moved axis is resampled, including maps on switches
outside the picked set and maps in other definitions attached to the car. When you have logs, Fuel Trim bins them on
the proposed breakpoints and writes the new axes and corrections together.

A cell that only moves with an axis may reach its storage limit. Fuel Trim holds it there and counts it in the
write band. A corrected value that cannot be stored stops the write.

<img src="/documentation/images/med17/fuel_trim_axes_no_logs.png" alt="Fuel Trim load and RPM breakpoint rows before recording a log" width="800">

#### Logs and corrections

Record RPM, engine load and short- and long-term trims. The MxT Logger's percent trims and DS1's factor trims both
work. Drive through the operating points you want to correct. MxT filters each row for operating conditions, then
splits its evidence between neighbouring cells. The **Samples** view shows which cells had enough evidence and
lets you adjust the filters.

On DS1 the logged fuel blend weights each row between gasoline and ethanol. At 30% blend it counts as 0.7 gasoline
and 0.3 ethanol. If the blend channel is missing, MxT uses the file's fuel blend curve and logged ethanol content.
Without a usable blend, 0% ethanol counts only for gasoline and 100% counts only for ethanol. Other rows with
unknown blend count in full for both. Fuel Trim flags mixed rows when it cannot read a blend for them. On DAZA,
logs from the picked switches are pooled for each fuel and that fuel's correction goes to the picked switches.

On DNWA with DS1, the fuel with the larger total weight corrects the three shared tables. The other fuel's average
residual after the table correction scales its direct and port injector constants on the picked switches. This
requires enough second-fuel evidence and a residual beyond the configured trim threshold. Injectors shows the
active multiplier after the write.

#### Write to the draft

Use **Proposed**, **In Rev. n**, **Change** and **Samples** to check the correction. Select a cell and use
**Keep Rev. n** to hold its value from the base revision. Fuel Trim corrects each table from its own base values
and carries them onto the new axes. The logs must come from the draft's parent revision or a revision with the same
fueling maps.

**View tables** lists the actual writes. Erased slots are skipped and named. **Write n tables to Rev. n** applies the
batch to the draft. If any corrected value cannot be stored, the batch is refused.

<img src="/documentation/images/med17/fuel_trim_med17.png" alt="Fuel Trim with weighted corrections, editable axes and the View tables control" width="800">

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

Open **Torque & Timing** and enter **Max Load** in percent. The field starts at the top of the active file's KFMIOP. No logs are required. Review the map previews and the pinned write band, which shows the affected maps, full-pedal demand and any raised torque limit. The write applies the changed tables and axes together in one draft.

### KFMIOP (Load/Fill to Torque)

KFMIOP maps relative load and RPM to optimum torque as a percentage of `MDNORM`. When Max Load changes, MxT scales `MDNORM` by new Max Load divided by the file's Max Load and rounds it to a value the definitions can store. The same value goes into `MDNORM`, `MoF_trqNorm_C` and `MoX_trqNorm_C` where present. Driver pedal maps in the active definition scale by the stored MDNORM change to preserve their share of normalized torque. The band shows their count and the highest full-pedal demand before and after the change.

On a definition that exposes KFMIOP as a single ceiling value, **Max Load** writes that ceiling and the applicable followers. A torque map that cannot store the requested value stops the batch. The band names missing tables and shows which available changes can still be written.

<img src="/documentation/images/workflow/med17-calibration.png" alt="MED17 KFMIOP preview and write band after setting Max Load" width="800">

#### Torque monitor

The **Torque monitor** tick starts on whenever the stored MDNORM changes, including when it decreases. The batch scales the monitor pedal maps, both full-pedal maxima and `MoX_trqOfs_MAP` in Nm. If the offset exceeds its storage limit, the band counts the cells held at that limit. `KFMIW_UM` moves to the new load ceiling and reads from the new KFMIOP surface. Shared readers such as `KFZWW_UM` move with it and hold the last stored column past the old top. Percentage tolerances and the offset-reduction curve keep their stored values.

If the monitor pedal map still reflects an earlier, lower MDNORM, the tick is offered off when the draft is reopened. The band compares full-pedal demand with the file's monitor maximum while it is off. Tick it to bring the available monitor tables into line with the current calibration.

### KFMIRL (Torque to Load/Fill)

KFMIRL converts requested torque at each RPM back to load. It follows the KFMIOP preview on table-based definitions and keeps generated requests within a changed Max Load. Editing an individual cell in either table updates the corresponding RPM row of the other table. Review both previews before writing.

MxT raises the held torque-limit cells that sit below the top of the KFMIRL torque axis. Cells already at or above the top keep their stored values. The band names and counts the limits that change. A slightly lower Max Load can increase boost on a stock file when those limits previously held the request below the new setting.

Simulate takes the lower of the torque limit and what full pedal asks for: the full-pedal cell of `AccPed_trqEng1_MAP` over `MDNORM`.

<img src="/documentation/images/med17/kfmirl_med17.png" alt="MED17 KFMIRL preview on the new torque-to-load calibration" width="800">

### KFZW Ignition

The **Ignition** tick starts on for a changed Max Load if the file's ignition axes reach its current Max Load. If an ignition load axis already stops short, review the proposal and tick it to move the family. A typed KFZW load or RPM breakpoint turns on the tick and keeps the other breakpoints as entered or stored. Turning off the tick restores the file's breakpoints. The **Lambda target** tick starts off.

For an extended load axis, the proposal retains the old top and lower breakpoints, then finds room for new points above the old top. It reads the maps at the proposed breakpoints and follows the old edge slope past the top. Ignition goes no lower than its supported floor, and past the old RPM edge it holds the last row. The KFZW preview marks cells outside the old range with a dashed border. Review them before writing.

The ticks count the maps on the shared axis, including verified ignition copies and any compatible DS1 switch tables found in the car's definition library. When a DS1 binary is open with a stock definition, these switch tables can move with the native maps. The band reports any switch slots it cannot verify. The lambda group includes the knock-enrichment multiplier and gear-dependent enrichment on definitions that provide them. Some DS1 definitions omit those helpers.

Use **KFZW** to review or edit the selected ignition map. On a DS1 definition, the fuel and switch controls select the Gasoline or Ethanol slot. Use **Tools → Axis Rescaler** for KFZWOP. **Knock** remains the view for log-based timing corrections.

<img src="/documentation/images/med17/kfzw_med17.png" alt="MED17 KFZW preview with the ignition load-axis family selected" width="800">

#### Knock

**Knock** lowers timing only in the cells the logs show knock in (0.75° or more), at the nearest rpm and load breakpoint, by no more than the largest retard logged there (times 1.25 if picked). Where a map cannot store that exactly, the cell keeps the next value with less retard.

On a stock file the maps are found by name, without assigning them: the base ignition maps for both cam positions, the charge-motion flap open and closed, and both exhaust valve lifts. A row counts in full for every map the ECU was reading, from `fwnwe`, `fwnwa`, `flb_w` and `Ign_bVlvLExNxtIAs`. For the valve lift, a set `Ign_bVlvLExNxtIAs` means the default maps (`Out`, `Basc`, `KFZW2`, `KFZWOUT`) and a clear one the others (`Out2`, `Bas2`, `KFZW210`, `KFZWOUT10`). Where a log lacks one of these, it counts for both sides, and the band says which was missing.

* Maps with both cams at reference or both at target exist once for each injection mode, and each copy of an active state takes the same change.
* With both cams at target and the flap open there are also three market maps. A market copy the definition does not list is written only if the file holds it byte for byte like the listed map; otherwise it is left alone and counted.

On a DS1 file, Knock uses the logged ignition blend or the file's ignition blend curve at the logged ethanol content.
Without either, 0% goes to Gasoline and 100% to Ethanol. Other rows with unknown blend count for both, with a warning
for mixed ethanol content. Any positive share counts in full.

### Pedal maps

The **Pedal** tab lists every driver pedal map the definition holds, in Nm, with engine speed down and pedal position across. Type over any cell, or use the knobs:

- **Boost from** sets, per engine speed, the pedal position at which the maps first ask for as much torque as the engine makes without boost.
- **Response** bends the curve below that line: above 0 brings torque in earlier, below 0 later.
- **Full pedal** sets the top of each curve as a percentage of `MDNORM`, stretching only what is above the line.

**Applies to** chooses the maps the knobs move. Engine speeds below 1250 rpm stay as they are. Boost from moves every map's line by the same ratio; where that would put a line past the end of the pedal, the map keeps its line and the band counts the point. Each table counts the cells typed by hand and can reset them; maps that share a title carry their Bosch name.

The **Torque Monitor** tick comes on when a change asks for more torque than before. It raises `MoX_trqEngAPP_MAP` and every `MoF_trqEngAPP` variant the definition holds to at least what the driver maps ask, and both full-pedal maxima when the raise passes them. Nothing is lowered. The monitor's last pedal point, just short of 100 %, is compared with what the driver maps ask at 100 %, so a change under full pedal leaves the maxima alone. The band also counts points where sport mode, by its factor or the full-pedal maximum, still holds the monitor below the new request.

<img src="/documentation/images/med17/pedal_med17.png" alt="The Pedal tab on MED17 with its knobs, Applies to and the write band" width="800">

---

## Boost

### Corrections from WOT logs (MED17)

[LDRPID](#ldrpid-feed-forward-pid) reads the revision's full-throttle pulls and writes KFLDRL or KFLDIMX into the
draft. MED17 has no VE Model page: the adaptive `fupsrls_w` handles filling, so a load that stays off with boost on
target points to hardware (boost leak, wastegate, turbo) rather than to a map.

#### Prerequisites

Before using it, you should have already:

1. **Calibrated KRKATE_PFI and KRKATE_GDI** (Fueling → Injectors) for both injector banks
2. **Defined KFMIOP/KFMIRL** (torque and load tables) scaled for your hardware
3. **Rough KFLDRL baseline** from Boost Control or manual tuning

MED17's adaptive VE model (`fupsrls_w`) eliminates the need for manual MAF scaling.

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

1. Open **Boost Control** under **Boost**
2. Import the logs or pick them with **Change logs**
3. MAP Tolerance, KFLDIMX Overhead and Min Throttle Angle are on **Setup**, under **Boost Control Parameters**
4. Press the page's **Write**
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
6. Flash, log again, and take the next correction

`mxt-cli optimize` and the MCP tool `mxt_optimize` analyse the same logs headless.

---

### PLSOL (Pressure to Load Conversion)

PLSOL is your reality-check calculator. It answers the question every tuner eventually asks: "how much boost do I actually need to hit X% load?" — and, by extension, "can my hardware even do that?"

The model is deliberately simple. The *only* parameter that affects load is pressure. Barometric pressure, intake air temperature, and the pressure-to-load conversion factor are all treated as constants. This means the model says 16 psi is 16 psi no matter what turbo produces it — a stock turbo making 16 psi and a GT35R making 16 psi produce the same load at the same RPM.

Despite the simplicity, this model is remarkably consistent with real-world results. The reason it works is that the ECU *itself* uses this simplified model — so even if the physics are more complex, the ECU's behavior follows this math.

You can edit barometric pressure, intake air temperature, and the pressure-to-load conversion to see how the ECU would respond to these parameters changing in the real world.

#### Writing the boost limits

**Boost Request** writes `KFVNTUXS`, the turbo's speed limit as a pressure ratio over engine speed and ambient
pressure, and lifts what would cap it. On a DS1 file pick the **Map switch** first; a stock file has one table of
each and no picker.

- **Boost** (mbar absolute, at least 1100): one number for the whole limit. The table is scaled by one factor so its
  highest value at sea level (1013 mbar) is that boost, so its shape over engine speed and ambient pressure stays. A
  cell you type in the ratio table afterwards stays as typed; the next boost scales it with the rest. Both fuels are
  written. Where Ethanol would hold something else it is shown under Gasoline.
- **Load limit** (`KFRLXTSRN`, % load over engine speed and intake temperature): where the logs' `pbrints_w` and
  `fupsrls_w` say a changed engine speed needs more load than any temperature of that column allows, the table is
  scaled up to that load plus 5 %. Without `pbrints_w` the limit is not checked, and the page says so.
- **Compressor-outlet limit** (`KFVVTVATU`, a pressure ratio): where a changed engine speed needs a higher ratio
  than its column holds, the table is scaled up to the requested ratio plus 0.2.
- **Ceiling** (`PVDSRXABS`, mbar absolute): raised to the first value it can store when the boost is above it; a value
  you type stays.

A limit is only raised, never lowered, and a lift the table cannot store is refused. The band names each lift with
its value before and after, by fuel where the fuels' tables are lifted differently. The boost limit and the ceiling each
count what was typed and have their own **Reset**.

The sensor limit is 100 mbar below the highest pressure the file's pressure sensors read. When a boost you change is
above it, the band says so; you can still write. A file that does not say what its sensors read has no limit.

On a stock file the boost limit only caps what full pedal asks for, so that is what is compared: the pedal map's torque
at the top of the pedal over `MDNORM`, held to the torque limits of the gear that asks most, turned into load by
`KFMIRL` and into pressure with `fupsrls_w` and `pbrints_w`. Without a full-pedal map, `KFMIRL` or `pbrints_w` the
boost you typed is compared.

**All 10 map switches** puts the picked switch's changes on every switch. It is refused unless all the tables are
there on the same axes. The band writes one batch to the draft.

MED17's **Boost Request** page displays **mbar absolute** only (pills **Request**, **Airflow**, and **Horsepower**). Its chart depends on the file:

- **With a boost limit** (`KFVNTUXS`), the chart over engine speed shows the sea-level request beside what the file asks for. **Airflow** and **Horsepower** read both.
- **Without one**, the chart shows **Boost for the load** (`psrs_w = rlsol / fupsrls_w + pbrints_w`) over `% load`.

The **Target Load (%)** calculator underneath gives the boost for one load. `fupsrls_w` defaults to **0.1037 %/hPa** when no log is loaded and is automatically extracted from WOT DS1 logs; `pbrints_w` defaults to **0.0 hPa** with a warning that the calculator and the load chart read low until it is logged or entered by hand.

#### Log Overlay

Boost Request draws the full-throttle points of the revision's DS1 logs as **Logged (WOT)**; its logs bar names the logs it read, and **Change logs** picks others. On MED17, it also takes the mean `fupsrls_w` and `pbrints_w` from the logs and fills them into the calculator.

- On the engine-speed chart, a point is the logged pressure before the throttle (`pvdg1_w`, or `psrg_w` in a log without it) at its engine speed, at full pedal from 1800 rpm. It reads through **Airflow** and **Horsepower** the same way as the request, so a point on the request lies on its line. On a DS1 file only rows of the picked **Map switch** are drawn; a log without `mapswitch` counts for every switch.
- On the load chart, a point is the logged pressure over the logged load.

The pictures below are of a file without a boost limit.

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

<img src="/documentation/images/med17/ldrpid_med17.png" alt="MED17 Boost Control, Linearization: measured boost over duty, KFLDRL and KFLDIMX" width="800">

#### Algorithm

For each RPM row with at least two rising logged duty columns, MxT fits a straight line between the lowest and highest logged duties; rows without two duties keep the file's cells. Outside a row's logged duty span, boost is not extrapolated: **Non-Linear Boost** and **Linear Boost** stay empty with no chart line, **KFLDRL** passes the controller duty straight through (`out = in`, joining the line at both ends without falling), and **KFLDIMX** keeps the file's value read at the new pressure breakpoint below the line (capped at the line's start, with I-limit corrections taken off the line only) and holds the line's end above it. When the logs start above the file's first breakpoint, the new **KFLDIMX** pressure axis fixes its anchors at the last file breakpoint up to which every row still holds its first value, the lowest and highest logged boost, and the file's highest boost request, then places each remaining column where the rows (kept or computed) differ most from linear interpolation over the breakpoints chosen so far.

#### What to Log (DS1)

| Signal | Description |
|--------|-------------|
| `nmot_w` | Engine speed (RPM) |
| `psrg_w` (or `pvdg1_w` / `pvdkds_w`) | Actual manifold / pre-throttle pressure (mbar) |
| `pu_w` | Barometric pressure (mbar) |
| `wdkba` | Throttle plate angle (%) |
| `ldtvm_w` (or `tvldste_w` in a log without it) | Wastegate duty cycle (%) |
| `gangi` | Selected gear |
| `tans` | Intake air temperature (°C), optional, for **At 20 °C** and `LDIATA` offset |
| `plsolr_w` | Relative boost request (mbar), optional |
| `tmot`, `ubsq` / `wub` | Coolant temperature & battery voltage, optional, for `KFLDIWL` / `KFLDIBS` I-limit offsets |

MxT's adapter layer handles the translation from DS1 signal names to the internal equivalents automatically. DS1 logs are detected by themselves and need no log header setup.

#### Usage

Boost Control has two views on MED17: **Linearization** and **PID gains**.

**Linearization** puts the measured boost-over-duty chart (with **Non-Linear Boost**, where cells outside a row's logged span stay empty and typing a value into an empty cell extends the line to that duty, and **Linear Boost** derived from it) together with the proposed **KFLDRL** (plus low-lift **KFLDRLAVS** where defined) and **KFLDIMX** (plus its low-lift twin where defined) beside the tables in the file. For feed-forward pre-control, the proposed **KFLDRL** uses the duty of pulls on target and steps it away from the target within the logged range.

Open **Options** in the header to configure:
* **At 20 °C** (on by default): corrects boost above ambient using logged `tans` before rows are pooled. If no log has `tans`, rows are used as logged; if only some have it, rows without it are left out and counted.
* **KFLDIMX from steady duty** (off by default, for a car that runs the Bosch PID): takes `KFLDIMX` from the duty your logs held within the configured MAP tolerance (Setup, default 30 mbar) of the boost request, subtracts the ECU's additive I-limit offsets (`KFLDIOPU`, `LDIATA`, `KFLDIWL`, and `KFLDIBS` when present, or logged I-limit channels), adds the configured overhead (default 8 %), and checks whether the `KFLDIMX` pressure axis reaches the file's boost request. **Invert through KFLDRL** takes that duty back through the file's `KFLDRL`.
* Log filter thresholds (minimum throttle angle, minimum RPM, minimum sample count).

**Fixed-duty run** (opt-in tick in the write band, off by default): leave it unticked to calculate and write your linearization directly from existing logs. Tick it when you want MxT to guide a fixed-duty sweep starting from the 0 % baseline. Each step advances by at most 10 percentage points and stops within 10 points of older logged duties or at 50 %. A run flattens `KFLDRL` and `KFLDRLAVS` (where defined) at the chosen duty and, above 0 %, can raise `KLDLUL` to leave 150 hPa above predicted boost relative to the request. Use **Use these logs** to finish from the selected logs at any time: the finishing write writes the calculated boost maps, `KLDLUL`, and `KFDPVDPU` (where logged ambient pressure supports it) in one atomic draft batch, restoring `KFLDRLAVS` to its pre-sweep values unless edited. MxT never writes `KFTVLDREW`, the fault fallback duty map. Untick any optional map in the band to leave it as it is.

**PID gains** shows the boost-over-RPM chart with the signed tracking error strip directly underneath, plus all dynamic gain maps (**KFLDRQ0**, **KFLDRQ1**, and **KFLDRQ2**) at once (side by side on wide screens). When logged rows sit at the ECU's effective I-limit in the controller domain, the metrics strip reports the **at I-limit** count and the optimizer refuses to raise `KFLDRQ1` into windup.

<img src="/documentation/images/med17/ldrpid_pid_gains_med17.png" alt="MED17 Boost Control, PID gains: boost tracking over RPM with error strip and KFLDRQ0, KFLDRQ1, KFLDRQ2" width="800">

Every cell in every gain map is typeable; hand edits turn amber with a per-map count, **Reset** restores the suggestion, and unmoved maps stay out of writes.

- On MED17, the boost controller scales the gains by gear and altitude factor maps (`F0 = KLLDRQ0GANG × KFLDRQ0H`, `F1 = KLLDRQ1GANG × KFLDRQ1H`, `F2 = KLLDRQ2GANG × KFLDRQ2H`, with `fho = pu_w / 1013 hPa`).
- With a **0 % baseline** run, gear (`gangi`), ambient pressure (`pu_w`), and all six factor maps present, **KFLDRQ0** is `100 % / emax / F0` (using the largest `F0` across logged gears) and **KFLDRQ2** is capped at `0.6 × KFLDRQ0 × (F0 / F2)` (using the smallest `F0 / F2` across logged gears), `0` below 2500 rpm and outside 100–500 hPa of deviation; neither raises a cell above the file's value. **KFLDRQ1** keeps the log-based optimizer suggestion.
- Without a 0 % baseline, or when gear, ambient pressure, or any factor map is missing, the **PidGainOptimizer** suggestions are kept for **KFLDRQ0**, **KFLDRQ1**, and **KFLDRQ2** (MxT never assumes factor = 1).
- **Steady-state gains** (tick in the write band, available when the definition holds `LDRQ0ST`, `LDRQ1ST`, and **both** `KLUMDYLDRL` and `KLUMDYLDRR`) writes `LDRQ1ST = 0`, `LDRQ0ST` to the gain you enter, and both limiter curves to their largest encodable value in one atomic draft batch. If only one of `KLUMDYLDRL` / `KLUMDYLDRR` is defined, no run is offered.
- After logging the oscillation run, `LDRQ0ST = 0.4 × Kkrit` (`F0` cancels) and `LDRQ1ST = 0.5 × Kkrit × (F0 / F1) × 0.05 s / Tkrit`. If gear or ambient pressure is missing, gear changes inside the oscillation, or a factor map is absent, only `LDRQ0ST` is suggested and `LDRQ1ST` restores to the base revision's value. The next write leaving the run restores both `KLUMDYLDRL` and `KLUMDYLDRR` to the base revision's values. Logs driven on an oscillation run never feed `KFLDRL`, `KFLDIMX`, or dynamic gain suggestions.

One practical tip: at RPM ranges where the turbo can't produce enough boost to crack the wastegates, request 95% duty cycle. There's no reason to be conservative when you're below the wastegate cracking pressure — you want the turbo spooling as hard as possible.

#### Why LDRPID Matters on the 2.5T

The 2.5T with aftermarket turbos is where LDRPID really earns its keep. The stock PID was linearized for a turbo that doesn't exist on your car anymore — the boost response is completely non-linear, the PID hunts and overshoots, and you're left chasing boost control issues across the entire RPM range. LDRPID rewrites the pre-control table from your actual logged data, giving the PID a known-good starting point at every RPM breakpoint. This alone can save you dozens of log-and-reflash iterations.

---

### Intake Temp

**Boost → Intake Temp** holds what the engine does about intake air temperature. The chart shows the logged boost at
full pedal against intake temperature. Below it, three tables, written together by one button that takes only the
ones that changed:

- **LDIATA** (% duty over intake temperature): worked out from the logs. Cold air makes more boost for the same duty,
  in proportion to `sqrt(293.15 K / T)`. MxT takes the duty your logs held within 100 mbar of the request at full
  pedal above 2500 rpm, as it would be at 20 °C, and takes that share off the cells below 20 °C, by at most 15 % duty.
  Cells at 20 °C and above keep the file's values. Without such a log `LDIATA` stays. Every cell can be typed.
- **I-limit by outside air** (`BstCtl_rIntglLimAmbT_M`, % duty over engine speed and outside temperature): the
  file's, open to typing. MxT does not work it out from logs.
- **Load limit** (`KFRLXTSRN`, % load over engine speed and manifold temperature): the file's, open to typing. It is
  the only one of the three kept per map switch, so the **Map switch** picker sits on it. A typed cell goes to both
  fuels; **All 10 map switches** puts it on every switch.

A table the definition lacks is named and the others still work. Logs are pooled over revisions whose measured
full-throttle boost agrees with the revision on the car.

<img src="/documentation/images/med17/intake_temp_med17.png" alt="MED17 Intake Temp: logged boost over intake temperature" width="800">

---

*MxT is free software. It comes with no warranty. If you send 25 psi into a motor that can handle 15 psi because you didn't read the output, that's between you and your engine builder.*

*Built with mass quantities of coffee by [TracQi Technology](https://github.com/TracqiTechnology).*
