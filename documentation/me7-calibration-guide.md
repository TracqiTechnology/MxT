# ME7 Calibration Guide

Complete calibration reference for Bosch ME7 ECUs (B5 S4 2.7T, 1.8T platforms). For MED17 (RS3/TTRS 2.5T), see the [MED17 Calibration Guide](med17-calibration-guide.md). For Motronic or MED9, see the [Motronic](../technical/motronic/motronic-tuning-workflow.md) and [MED9](../technical/med9/med9-tuning-workflow.md) tuning workflows.

This guide tells you *how* to calibrate — step by step, with screenshots, algorithms, and the kind of detail that only matters when you're actually doing the work. It's organized in calibration order. Start at the top and work down. Skip sections that don't apply to your hardware.

*It is critical that you calibrate primary fueling first.* This is not a suggestion. If you skip this, everything downstream is built on a lie. Once fueling is calibrated, you can take logs and have MxT suggest a MAF scaling. Once both fueling and MAF are calibrated, load request, ignition advance, and pressure (boost) can be calibrated.

---

## Before You Start: The Car, the Draft and the Logs

The calibration tools in this guide are tabs of **Calibration** on a car's rail. If you have not made the car yet, the [README](../README.md#the-workflow-step-by-step) walks through it: add a customer, create the car from its stock BIN, and import your logs.

The tools share the same car, draft and logs:

* **Setup holds the car.** Its name, customer, BIN and definitions are on **Setup**. **In use** marks the definition the tools read, **Use** switches, and **Add definition** registers another and puts it in use. The choice stays with what is open, the draft or the revision being viewed, and changes no other one. MxT reads the definition and BIN separately for stock or 5120 pressure scale. The definition picker names a mismatch beside the file, and a definition with both views uses the scale of the BIN. **Attach KP / A2L / CSV…** adds a file on top of the XDF. The map each tool reads and writes is assigned under **Maps in the definition** (**Choose** where it says **Not found**, **Change** otherwise), and the log column names under **Log Headers**. A profile under **Profiles** applies its assignments; a profile loaded from a file is kept for the next start.
* **Tools write only into a draft.** The stock BIN is Rev. 0 and stays locked. The first write starts a draft from the revision on screen. From stock, the button reads **Write KRKTE to Rev. 1**. The changes picker in the bar lists changed maps and lets you discard the draft. MxT updates supported ME7 checksums on each write. The draft bar at the top of the window shows their state: **Checksums OK**, **2 of 68 checksums to fix · Fix**, or **Checksums not updated · run ME7Sum before flashing**.
* **Logs are filed on the revision they were recorded or imported for.** New logs go to the newest finished revision while it has no logs, otherwise to the one marked **On the car**, and mark it. Choose **Mark on the car** on **Revisions** after flashing an older file back. VE Model, MAF, Knock and PID gains start with the logs from that revision. Boost Control, Boost Request, Throttle Handoff and Intake Temp pool logs from revisions whose measured full-throttle boost agrees with the revision on the car. Fuel Trim starts with revisions whose fueling agrees.

When no revision is marked **On the car**, the correction tools start with the open revision. If it has no compatible logs, VE Model and PID gains can use the newest revision with compatible logs unless the recorded boost shows a disagreement. The import button files new logs under the newest finished revision.

MAF, Knock and VE Model start with the source revision’s logs unchecked when the relevant fueling, ignition or VE maps differ from the open revision. Tick a log in **Change logs** to use it. A selection stays with the revision you made it on: once you open one whose maps differ, these tools go back to their automatic logs.

PID gains uses the logs from the revision on the car even when they fall outside the Boost Control pool’s dates. A selection applied in **Change logs** is shared by both views. Reset the selection in the picker to restore each view’s automatic logs. If the on-car revision has different dynamic gain maps from the open revision, PID gains keeps the logs for tracking and shows **Gains differ**. Pick logs by hand to use them in the optimizer.

Open **Change logs** to edit the pool's **From** and **To** dates. Both dates are inclusive. The default starts on the most recent definition change or, if there is none, the oldest log date, and ends on the newest log date. MxT saves the range with the car and shares it across pooled tools. You can move **From** earlier than the definition change. Individual log selections last for the session.

<img src="/documentation/images/logs/pool_date_picker_1440x900.png" alt="Change logs with From and To dates and one pressure-mismatched log unchecked" width="800">

After a fueling change, logs with learned trim on the first day start unchecked until a run accumulates 60 seconds with each learned trim staying within two percentage points. Flat logs add no time. Once the run qualifies, MxT includes its logs from the start of the run. Logs without learned trim and logs on later days are eligible as usual.

The picker also starts with disagreeing revisions and other-platform logs unchecked. You can tick them in. A pressure warning appears on the log's row, on the affected revision's row, and beside the selected `.ecu` in Logger before recording. **Import logs into Rev. 0…** adds logs to the named revision. **Open Logger** goes to Logger when no logs are selected.

<img src="/documentation/images/logs/platform_revision_1440x900.png" alt="Revisions shows one log of the other pressure platform on Rev. 0" width="800">

Every write asks first and names the map and the revision it will change:

<img src="/documentation/images/dialogs/write_confirmation.png" alt="The confirmation MxT shows before it writes KFMIOP to draft Rev. 1" width="800">

An amber dot on a rail item, step or view marks a result ready to write. A lime dot marks a map changed in the open draft. When all pending writes are complete, an idle write band offers **Finish Rev. 1**. Then choose **Export Rev. 1…** in its row on **Revisions** to flash. An idle band offers **Import logs into Rev. 1…** once the finished revision is ready for its first log, which marks it on the car. You do not need a second editor to apply a result.

**New car** takes a BIN, which decides the workflow and finds the definition beside it; a car can also be made without one and given a BIN later with **Import BIN**. If a draft's BIN is deleted or damaged outside MxT, the draft bar offers **Discard draft…**, which removes that draft only; finished revisions stay.

### ME7Logger files for the 8D0907551M with the 5120-hack

`binaries/me7/` has ME7Logger files to go with `8D0907551M-0002-5120-16bit-kfzw.bin` and its XDF:

* `8D0907551M-0002-5120-16bit-kfzw.ecu` defines the channels. Copy it into ME7Logger's `ecus` folder.
* `8D0907551M-0002-5120-16bit-kfzw.cfg` picks the ones to log. It logs every column the tools in this guide read from this ECU, `wnwsrm_w` for WDKUGDN included. Copy it into ME7Logger's `config` folder. Remove the `;` in front of a channel to log it too.

To record with them in MxT, open the car's **Logger**: choose the `.ecu` under **Edit signals** and the `.cfg` under **Connection**. **Edit signals** then shows which channels are logged.

The `.ecu` doubles the pressure factors, because the 5120-hack stores half the pressure. The logs hold real pressures, and MxT leaves them as they are. Do not use it with a BIN without the hack.

`dwkrz_0` to `dwkrz_5` are cylinders 1, 4, 3, 6, 2 and 5, the firing order. This ECU has no wideband signal, so tools that need a measured lambda, such as the open-loop half of MAF, still need a separate wideband log.

---

## Do I Need Calibration? (ME7 Hardware Reference)

MxT has two major workflows — **Calibration** and **Optimization** — and who needs each is different.

**Signal Chain: yes, you probably need it.** It analyzes WOT logs and corrects your boost control (KFLDRL/KFLDIMX) and volumetric efficiency model (KFPBRK) so that actual pressure tracks requested pressure and actual load tracks requested load. This is useful at **any power level** — even a completely stock K03 car benefits from having an accurate VE model and properly linearized wastegate duty cycle. If your car runs ME7 and you datalog, Signal Chain can improve your tune.

**Calibration: Only if you've changed hardware.** The Calibration tools are for engines where the base maps no longer match reality — typically because you've upgraded turbos, injectors, MAF housings, or increased the MAP sensor limit. For most applications, the stock M-box calibration is sufficient to support K03 and basic K04 configurations without recalibration.

In general you need the Calibration workflow if you need to request more than 191% load on an M-Box. The following hardware reference should give you a good estimate of what you need to hit a given power goal and how much calibration pain is in your future.

##### Stock MAP Limit

The stock MAP limit is the brick wall. A stock M-box has *just* enough overhead to support K04's within their optimal efficiency range, and not a millibar more.

* 2.5bar absolute (~22.45 psi relative)

Read [MAP Sensor](https://s4wiki.com/wiki/Manifold_air_pressure)
Read [5120 Hack](http://nefariousmotorsports.com/forum/index.php?topic=3027.0)

Unless you're planning on making more than 2.5 bar absolute (~22.45 psi relative) of pressure, you don't need the Calibration workflow. You may still benefit from [Signal Chain](#optimizer).

##### Turbo Airflow

<img src="/documentation/images/charts/turbo_airflow.png" alt="Maximum airflow of one turbo in g/s: K03 120, K04 166, RS6 196, 650R 287, 770R 370" width="800">

Note: Remember to multiply by the number of turbos. The 2.7T has two turbos. (Yes, people forget this. No, we won't stop reminding you.)

Unless you are maxing your K04's or running a larger turbo frame, you don't need the Calibration workflow. The [Signal Chain](#optimizer) can still improve your tune at any power level.

##### MAF Airflow

<img src="/documentation/images/charts/maf_airflow.png" alt="Maximum airflow each MAF housing can measure in g/s: 73 mm stock 337, 83 mm RS4 498, 85 mm Hitachi 493, 89 mm HPX 800" width="800">

Read [MAF Sensor](https://s4wiki.com/wiki/Mass_air_flow)

Unless you are maxing the stock MAF or running a larger housing, you don't need MAF recalibration. The [Signal Chain](#optimizer) can still improve your tune at any power level.

##### Fuel for Airflow (10:1 AFR)

<img src="/documentation/images/charts/fuel_demand.png" alt="Total fuel demand at 10:1 AFR for a 2.7 L biturbo in cc/min: K03 1,000, K04 1,400, RS6 1,600, 650R 2,200, 770R 3,024" width="800">

Note: Remember to multiply air by the number of turbos and divide fuel by the number of fuel injectors. The 2.7T has 6 fuel injectors.

##### Theoretical fuel injector size for a V6 bi-turbo configuration

<img src="/documentation/images/charts/injector_size.png" alt="Injector size for a V6 biturbo in cc/min per injector: K03 340, K04 470, RS6 540, 650R 740, 770R 1,000" width="800">

Read [Fuel Injectors](https://s4wiki.com/wiki/Fuel_injectors)

##### Theoretical load for a 2.7l V6 configuration

<img src="/documentation/images/charts/load_hp.png" alt="Theoretical load and horsepower for a 2.7 L V6: K03 155% and 320 hp, K04 210% and 440 hp, RS6 240% and 500 hp, 650R 354% and 740 hp, 770R 460% and 960 hp; the stock M-box limit is 191% load" width="800">

Note that a stock M-box has a maximum load request of 191%, but can be increased with the stock MAP sensor to ~215%.

---

## Table of Contents

By the groups and steps of the car's rail.

**Fueling**

1. Injectors: [Injectors](#injectors)
2. MAF: [MAF (MLHFM)](#maf-mlhfm)
3. [Lambda Target](#lambda-target)

**Air Model**

4. MAP Sensor: [Limits & MAP](#limits--map)
5. [VE Model](#ve-model)
6. Alpha-N: [WDKUGDN (Throttle Body Choke Point)](#wdkugdn-throttle-body-choke-point)
   - [Alpha-N Calibration & Diagnostic Tool](#alpha-n-calibration--diagnostic-tool)
7. [Displacement](#displacement)

**Torque & Timing**

8. [KFMIOP (Load/Fill to Torque)](#kfmiop-loadfill-to-torque)
9. [KFMIRL (Torque Request to Load/Fill Request)](#kfmirl-torque-request-to-loadfill-request)
10. [KFZWOP (Optimal Ignition Timing)](#kfzwop-optimal-ignition-timing)
11. [KFZW/2 (Ignition Timing)](#kfzw2-ignition-timing)

**Boost**

12. [Signal Chain](#optimizer)
13. Boost Request: [PLSOL - Pressure to Load Conversion](#plsol---pressure-to-load-conversion)
14. Throttle Handoff: [KFVPDKSD (Throttle Transition)](#kfvpdksd-throttle-transition)
15. Boost Control: [LDRPID (Feed-Forward PID)](#ldrpid-feed-forward-pid)
16. [Intake Temp](#intake-temp)

**Engine Speed**

17. [Rev Limit](#rev-limit)
18. [Idle](#idle)

**Drivetrain**

19. [Speed Limit](#speed-limit)
20. [Wheels & Gears](#wheels--gears)
21. [Traction](#traction)

---

## Fueling

<a id="fueling-krkte--injector-scaling"></a>

### Injectors

**KRKTE**, **TVUB**, **TEMIN**, and **FKKVS** each have a pinned write band. The available views follow the open definition. The write button stays in place when the table is unchanged. A disabled button shows the reason in the band.

The injector size is shared with *On the car* in Setup. Enter the new flow on **KRKTE** or in Setup, then review the draft write on **KRKTE**.

#### KRKTE (Primary Fueling)

* Read [Primary Fueling](https://s4wiki.com/wiki/Tuning#Primary) first

The first step is to calculate a reasonable value for KRKTE (primary fueling). This is the value that allows the ECU to determine how much fuel is required to achieve a given AFR (air fuel ratio) based on a requested load/cylinder filling. It is critical that KRKTE is close to the calculated value. If your KRKTE deviates significantly from the calculated value, your MAF is likely over/under scaled.

Pay attention to the density of gasoline (Gasoline Grams per Cubic Centimeter). The Funktionsrahmen contains contradictory references:

- **BGKV section** (MED17.1.62 page 8419): explicitly states ρ₀ₖₛ = 755 g/dm³ (0.755 g/cc) with LST = 14.7
- **KRKATE section** (MED17.1.62 page 8765): uses a valve correction factor of 1.05, which was originally derived from 0.7135 g/cc (petrol density at 15°C, per the ME7.5 guide: 0.7135 / 0.6795 ≈ 1.05)
- **ME7.5 guide**: explicitly uses 0.7135 g/cc with the 1.05 correction factor

The default value of 0.755 g/cc matches the FR BGKV section. Using 0.7135 g/cc instead will produce a richer calibration (the ECU injects more fuel per load percent), which is safer for modified injector setups that tend to run lean. The field is editable — enter whichever value matches your fuel or tuning preference. Also consider that ethanol has a density of 0.789 g/cc, so high ethanol blends can be even denser.

Note that the decision to use a fuel density of 0.7135 g/cc (versus 0.755 g/cc) will have the effect of under-scaling the MAF (more fuel will be injected per duty cycle so less airflow will need to be reported from the MAF to compensate). As a result, the measured engine load (rl_w) will be under-scaled which is key to keeping estimated manifold pressure (ps_w) slightly below actual pressure (pvdks_w) without making irrational changes to the VE model (KFURL) which converts pressure to load and load to pressure.

The KRKTE tab will help you calculate a value for KRKTE. Fill in the constants with the appropriate values and let it do the math.

When the definition includes **KVB**, the band shows the consumption display before and after. KVB follows the injector flow at operating pressure, independently of the KRKTE offset. When both constants change, **Write 2 maps to Rev. N** writes them together. If the flow exceeds KVB's storage range, the band shows its limit and the write updates KRKTE alone. FKVA remains the display's conversion factor.

<img src="/documentation/images/krkte.png" alt="KRKTE and KVB write band for a 2.7 L V6 with 585 cc/min injectors" width="800">

#### TVUB (Dead Time)

The 14 V field opens on the file's curve. Enter the injector's **Dead time at 14 V (ms)** to fill the curve with `t(V) = t(14 V) × 14 / V` at the file's voltage breakpoints. The voltage breakpoints must increase and span 14 V for the fill to be available. Type data-sheet values over individual cells. Entering another 14 V value fills the curve again and clears those edits.

<img src="/documentation/images/tvub.png" alt="TVUB with the original dead-time curve and the proposed 14 V fill" width="800">

#### TEMIN (Minimum Pulse Width)

TEMIN is the minimum effective injection time. The view estimates the pulse at idle from idle load and the open file's KRKTE. Review the recommendation and enter the **Target TEMIN**. With **Also update TEMINVA** selected, the write includes TEMINVA when the definition has it and the value differs.

<img src="/documentation/images/temin.png" alt="TEMIN showing the idle pulse estimate and the TEMIN and TEMINVA write" width="800">

#### KFLF clarification

KFLF (Lambdakennfeld bei Teillast — "Lambda map at partial load") is **misnamed**. Despite the name, it is NOT a lambda target map. It is a multiplicative injection correction factor (1.0 = no correction, >1.0 = richer, <1.0 = leaner). The function description says to avoid using KFLF for mixture intervention. Use KFPU for relative charge alignment instead. There is no "KFLFW" injector linearization in ME7. ME7 handles minimum pulse width via the TEMIN constant.

Review closed-loop trims on a fresh drive after flashing and resetting the ECU's adaptations. If the MAF reading shifts, recheck [MAF vs throttle model](#alpha-n-calibration--diagnostic-tool) after the ECU re-learns.

#### FKKVS

FKKVS is the correction factor for the fuel supply system: a 16×16 map over injection time (`ti_b1`) and RPM that multiplies the effective injection time. It absorbs what KRKTE, TVUB and MLHFM cannot: rail pulsation on a returnless system and the non-linear region of an injector at short pulse widths. Come back to this sub-tab after the injector constant, the dead time and the MAF are calibrated, because it corrects whatever trim is left.

The **FKKVS** view bins the closed-loop trims of the selected logs (`fr_w` × `fra_w`) onto the BIN's own FKKVS grid. A combined trim above 1.0 in a cell means the ECU had to add fuel there, so the cell is raised: FKKVS_new = FKKVS_old × trim. Each correction is the median of the cell's samples, damped, and only cells with enough samples and a trim outside the threshold are touched.

1. Import closed-loop logs that carry `nmot`, `ti_b1` and `fr_w` (and `fra_w` when you log it). The logs for [MAF (MLHFM)](#maf-mlhfm) do, as long as injector on-time is logged too
2. Open **Fueling → Injectors → FKKVS**. Automatic selection follows the revision on the car. **Fueling differs** marks logs left out after a change to the fueling tables. You can pick those logs explicitly in **Change logs**.
3. Adjust **Min Samples/Cell**, **Threshold (±%)** and **Damping** if the defaults do not suit your data
4. Compare **FKKVS (Original)** with **FKKVS (Calculated, Editable)**. The calculated table appears once the logs have been read; changing a setting reads them again and drops edits made by hand
5. Write the changed cells with **Write FKKVS to Rev. N**. The write updates Z values on the file's axes.

On a draft, FKKVS calculates from the parent revision's table. Re-reading the same logs after writing FKKVS keeps the same correction. Changes to other fueling tables in the draft also exclude automatic log picks.

Some definitions list the injection-time axis with a rounded 0.004 ms per count. The ECU counts in steps of 1/375 ms, so MxT bins the logs on the times the ECU uses, and the axis on this tab reads a third lower than the definition says.

<img src="/documentation/images/fkkvs.png" alt="FKKVS: the current map beside the proposed one" width="800">

> Review every modified cell before writing, and confirm the closed-loop trims on a fresh log after flashing.

---

### MAF (MLHFM)

Your MAF sensor is a liar. Not intentionally — it's a hot-wire anemometer trying to measure chaotic airflow through a tube, and it has 512 voltage bins to do it with. Over time, contamination, housing changes, and thermal drift all conspire to make the linearization curve (MLHFM) inaccurate.

**Fueling → MAF** corrects it from the fuel trims (closed loop) and from a wideband (open loop), and takes the factor map and the two airflow limits that go with it in the same write:

| Map | What the page does with it |
|---|---|
| `MLHFM` | One corrected curve from both loops |
| `KFKHFM` | What the trims still ask for once the new MLHFM is applied, by load and RPM on the map's own grid |
| `KFMLDMX` | A cell is lifted where logged airflow comes within a tenth of it |
| `MLMAX` | Raised to the highest airflow logged |

A definition that lacks `KFKHFM`, `KFMLDMX` or `MLMAX` still opens the page and writes the others.

#### One curve from two loops

Both corrections are read from the same logs. At a voltage both of them cover, the page takes the average of the two; where only one covers it, that one. Closed loop needs no wideband, so without a Zeitronix log the curve is the closed-loop one.

##### Closed loop

This algorithm is roughly based on [mafscaling](https://github.com/vimsh/mafscaling/wiki/How-To-Use).

The LTFT and STFT corrections at each voltage for MLHFM are calculated and then applied to the transformation.

The Correction Error at each measured voltage is calculated as **(STFT × LTFT) - 1** (the trims are multiplicative factors on the same fuel mass, so they combine as a product), scaled by the ratio of the logged voltage to the nearest MLHFM voltage (**logged_voltage / nearest_MLHFM_voltage**). Voltages with fewer than 5 samples receive no correction.

When the log also carries the relative fuel mass `rk_w` and the additive idle adaptation `rka_w`, the additive part is separated from `rk_w`. The ECU adds `rka_w` to the pilot fuel mass, divides by the lambda target `lamsbg_w`, multiplies by STFT, adds the transient compensation `rkukg_w`, multiplies by LTFT, subtracts the purge share and logs the result as `rk_w`. On samples with no transient compensation and the purge shut, the pre-additive mass is **rk_pre = rk × lamsbg / (STFT × LTFT) − rka** and the total factor is **STFT × LTFT × (rk_pre + rka) / rk_pre**; the correction error is that factor − 1. For example, rk = 15, rka = 1.5 and STFT = LTFT = lamsbg = 1 give rk_pre = 13.5 and a factor of 15 / 13.5 = 1.111. Logs without `rka_w` use STFT × LTFT, unchanged. In closed loop the purge and transient filters below run first; when the log has no `lamsbg_w`, λ = 1 is assumed, which holds only because every closed-loop sample is lambda-controlled (`B_lr` active) at λ 1. Samples whose `rka_w` still cannot be separated are excluded from the correction and counted on the screen. Without `rka_w`, low-load/idle voltage bins are flagged as *uncorrected for additive adaptation* rather than silently used.

Optional sample-quality filters apply when (and only when) the log carries the channel — a missing channel is reported as "not applied": canister purge shut (`B_te` = 0), no full-load enrichment (`B_vl` = 0), no catalyst heating (`B_kh` = 0), no transient fuelling compensation (`rkukg_w` = 0), and a 2 s settle time after a fuel cut (`B_sa`). The screen reports how many samples each filter removed.

The open-loop correction applies one of these filters too: samples with non-zero transient fuelling compensation (`rkukg_w`, tip-in wall-film compensation at the start of a pull) are dropped when the channel is logged, with the removed count shown on the page; a missing channel is reported as not applied. Open loop separates `rka_w` with the same formula, always using the logged `lamsbg_w` (never an assumed 1). A sample with `rka_w` ≠ 0 cannot be inverted while the purge is active (`B_te`) or without a usable `lamsbg_w`; such samples are excluded from the correction (keeping STFT × LTFT would bias the bin by the missing `rka_w` share) and the page reports how many were excluded.

The Total Correction is the average of the mean and mode of the Correction Errors at each measured voltage for MLHFM.

A 5-point moving average is applied to smooth the corrections before the optional polynomial fit.

The corrected kg/hr transformation for MLHFM is calculated as **current_kg/hr * (tot_corr + 1)**.

##### Open loop

Closed loop gets you accurate at part throttle. Open loop gets you accurate at WOT — which is where the MAF error actually matters for power and safety. If your AFR is 12.5:1 when ME7 thinks it's requesting 11.5:1, you have a fueling problem, and the narrowband O2 sensors that closed loop relies on can't see it. You need a wideband, **pre-cat**: a tail sniffer reads the AFR after the catalytic converter and is not sufficient.

The error from estimated airflow based on measured AFR + STFT + LTFT at each voltage for MLHFM are calculated and then applied to the transformation.

The raw AFR is calculated as wideband **AFR / ((100 - (LTFT + STFT)) / 100)**.

The AFR % error is calculated as **(raw AFR - interpolated AFR) / interpolated AFR * 100)**, where interpolated AFR is interpolated from **(raw AFR - ECU Target AFR) / ECU Target AFR * 100)**.

The corrected kg/hr transformation for MLHFM is calculated as current_kg/hr * ((AFRerror% / 100) + 1).

#### KFKHFM

`KFKHFM` is a factor on the MAF reading after MLHFM, by load and RPM, so the trims are learned with both. Once the new curve is known, the page takes what each closed-loop row still asks for, averages it in the map's own cells and multiplies the cell the log was recorded with by it. A cell with fewer than 5 rows keeps the value in the file. Moved cells are ringed and any cell can be typed over. A typed cell, in `MLHFM` or `KFKHFM`, stays once it is written: the page does not offer the calculation over it until the logs, the filters or the draft change. MxT remembers this while the car is open; after a restart the calculated value is offered again, and nothing changes until you write it.

#### KFMLDMX and MLMAX

`KFMLDMX` is the airflow limit by throttle angle and RPM, and `MLMAX` the highest airflow the ECU accepts. Where the logs' airflow comes within a tenth of a `KFMLDMX` cell, the cell is lifted to leave that tenth above it. `MLMAX` goes to the highest airflow logged. Neither is ever lowered. The **MAF limits** card shows both, and the write band names each only when it moves.

`KFMLDMX` is also the source of the substitute airflow the ECU compares the sensor with at idle: a higher idle cell raises the ceiling of that substitute.

#### A new MAF housing

The sensor's voltage follows the speed of the air past it, so at one voltage the mass flow goes with the area of the bore. When the housing on the car differs from the one the file's MLHFM was made for, MxT offers the file's curve times **(on the car / in the file)²** as the starting curve:

```
new kg/h = (kg/h in the file - MLOFS) × (D on car / D in file)² + MLOFS
```

`MLOFS` is the offset set in *Configure Filter* (0 for a definition that already subtracts it); values at or below it are not scaled.

1. Pick the housing on the car in Setup, or under *MAF housing* on the MAF page. For a housing that is not listed, choose **Other** and type its inner diameter in mm.
2. Under *MAF housing*, say which housing the curve **In the file** was made for. MxT asks once for each curve; it cannot read it from the BIN. Until you do, nothing is written from that curve.
3. Check the starting curve beside the file's and write it from the write band.
4. Drive, log, and correct the written curve as usual.

With a housing to scale for, the starting curve is what the page writes. Logs recorded before it drive no correction: their trims were learned with the old housing on a curve that was not made for it, so correcting the starting curve with them would count the housing's error twice. Write the starting curve, then take new logs. A written curve is saved as the car's housing and is never scaled a second time. A curve MxT did not write (another tool, a paste into the BIN) is unknown until you say which housing it is for.

**The area ratio holds only for the same sensor.** It moves one sensor's curve to another bore. A different sensor has its own curve, so take its flow data from its maker instead of scaling the stock one:

* The PMAS HPX has its own flow table and a 6-pin connector ([MS4X sensor data](https://www.ms4x.net/index.php?title=Aftermarket_Upgrade_Sensor_Data)). It is not in the list.
* The listed **85 mm Hitachi** housing takes a Hitachi sensor; 034Motorsport sells a [separate 85 mm housing for the Bosch sensor](https://store.034motorsport.com/maf-housing-b5-audi-s4-rs4-2-7t-with-bosch-sensor-85mm-id.html). Scale to the Hitachi only from a curve made for a Hitachi sensor. For the Bosch one, choose **Other** and type 85.

#### Logs

The closed-loop parser is designed to process multiple log files at once, so you can accumulate logs over days or weeks. The only rule: your tune and hardware cannot change between logs. It also helps to log in consistent weather — temperature and humidity affect air density, and you don't want that showing up as a MAF error. Before correcting the MAF, set KRKTE and the injector dead time.

* Get [ME7Logger](http://nefariousmotorsports.com/forum/index.php/topic,837.0title,.html)

Log the following parameters:

* RPM - 'nmot'
* STFT - 'fr_w'
* LTFT - 'fra_w'
* MAF Voltage - 'uhfm_w'
* Throttle Plate Angle - 'wdkba'
* Lambda Control Active - 'B_lr'
* Engine Load - 'rl_w' (required by parser, not used in correction algorithm)

##### Logging Instructions

75 minutes of driving sounds like a lot. It is. Your MAF has 512 voltage bins and you need meaningful sample counts at every one of them. Here's how to fill those bins:

* **Highway (30+ minutes):** Vary gears and throttle positions constantly. You're trying to sweep as many MAF voltage / RPM combinations as possible without going into open-loop fueling. If you can find a highway with a long, consistent incline — perfect. You can load the engine to higher MAF voltages without triggering WOT enrichment. Roll on and off the throttle *slowly*. Sudden changes create large dMAFv/dt values that get filtered out.

* **City driving (30+ minutes):** Stop lights, slower speeds, lots of gear changes and throttle positions. Same rules — be smooth and vary everything. Every traffic light is an opportunity for low-voltage data points.

* **Parking lot (15+ minutes):** Drive slowly in 1st and 2nd gear. Stop and start often. This fills in the low-voltage bins that highway driving misses. Yes, you will look strange driving in circles around a parking lot for 15 minutes. Your MAF calibration doesn't care about your dignity.

* You don't have to stop and start logging between driving styles — MxT filters the data for you. But you still want as much steady-state data as possible. The more consistent your throttle position at any given moment, the better.

Import the log into the revision it was recorded on (along with other logs from the same tune if desired).

##### Wideband logs for open loop

Open loop reads two logs of the same drive: one from ME7Logger, one from the Zeitronix. Record both on the same computer, so that their clocks agree. MxT finds the open-loop pulls in each ME7 log, finds the Zeitronix log recorded with it, and reads the AFR at the moment of each ME7 sample.

The clocks only have to agree to within a few seconds, and a Zeitronix export may be whole time zones off. The engine speed in the two logs then confirms the pair and sets the exact offset. Without matching clocks, MxT needs at least a minute of driving that fits at only one time.

**A pair that doesn't match is refused**, and no AFR is read from it. Logs of two different drives never correct your MAF curve.

The ME7 log for open loop holds:

* RPM - 'nmot'
* STFT - 'fr_w'
* LTFT - 'fra_w'
* MAF Voltage - 'uhfm_w'
* MAF g/sec - 'mshfm_w'
* Throttle Plate Angle - 'wdkba'
* Lambda Control Active - 'B_lr'
* Engine Load - rl_w'
* Requested Lambda - 'lamsbg_w'
* Fuel Injector On-Time - 'ti_bl'

Start both ME7Logger and the Zeitronix Logger. Do as many WOT pulls as possible — 2nd and 3rd gear from 2000 RPM gives the best RPM sweep. More pulls means more data points across the voltage range, and more data means better corrections. Stop both loggers when finished.

Import both logs into the revision they were recorded on. The Zeitronix logs of every revision are compared, so an export filed on another revision is found too.

#### In MxT

Open **Fueling → MAF**. Its views are **MLHFM** (default), **Correction**, and **Logs**.

The header holds both log bars (ME7 and Zeitronix; pick or import with **Import logs into Rev. 0…** or **Change logs**) and the two filters: **Closed loop filter** (minimum throttle angle, minimum RPM, maximum derivative — start with 1) and **Open loop filter** (minimum throttle angle, minimum RPM, minimum points per pull for ME7Logger and Zeitronix, and maximum AFR). Zeitronix logs at 40Hz while ME7Logger typically runs at 20Hz, so adjust your point thresholds accordingly.

The **MLHFM** view shows the chart (`In Rev. <n>`, corrected and fitted curves), the original table beside the editable, paste-able calculated table, the **Correction** card with what each loop asked for, the polynomial degree stepper, **Monotone** and **Fit MLHFM**, the **MAF limits** card and `KFKHFM`. **Reset** beside the calculated table drops typed points and the fit, also one already written, and goes back to the corrected curve. The pinned write band holds the write, which names the maps that change.

<img src="/documentation/images/maf.png" alt="MAF: the current MLHFM and the corrected one, the two loops' corrections, the airflow limits and KFKHFM" width="800">

<img src="/documentation/images/maf_closed_loop_filter.png" alt="MAF: the closed loop filter dialog" width="800">

<img src="/documentation/images/maf_open_loop_filter.png" alt="MAF: the open loop filter dialog" width="800">

The **Correction** view holds **Closed loop**, **dMAFv/dt** and **Open loop**. The point cloud of Correction Errors carries the mean, mode and final correction. Individual errors are noisy, which is why you need so much data: the averaging does the work. **dMAFv/dt** shows the derivative of the filtered data; smaller is better, because the MAF was changing slowly.

<img src="/documentation/images/maf_correction.png" alt="MAF, Correction: the closed loop correction error per voltage with mean, mode and final correction" width="800">

<img src="/documentation/images/maf_derivative.png" alt="MAF, Correction: the derivative of the filtered samples" width="800">

<img src="/documentation/images/maf_correction_open_loop.png" alt="MAF, Correction: the open loop correction error" width="800">

The **Logs** view lists the loaded logs and, for each ME7 log, how many open-loop pulls it holds and which Zeitronix log measured them, or why none did. Its sub-views are:

- **Fueling**: requested AFR from ME7 against actual AFR from Zeitronix.
- **Airflow**: MAF-measured airflow against airflow estimated from AFR.
- **Alignment**: engine speed of both logs on one time axis, with **ME7 log** / **Zeitronix log** pickers, **Shift Zeitronix by**, and **Automatic**.
- **Derivative**: the `dMAFv/dt` included and excluded samples.

*If the requested AFR doesn't match the actual AFR, the MAF scaling is incorrect.* Measured and estimated airflow should overlap; the gap between them is the error you're correcting.

If MxT refused a pair that belongs together, or a pull looks shifted, move the Zeitronix log with **Shift Zeitronix by** until the two engine speed lines lie on top of each other. A shift of 0 is where the two clocks agree, or where both logs start if the clocks put them apart. **Automatic** goes back to the offset MxT found. A shift that doesn't make the engine speeds agree is refused as well. Shifts are kept until you close the car.

<img src="/documentation/images/maf_fueling.png" alt="MAF, Logs: requested AFR from ME7 against actual AFR from the wideband" width="800">

<img src="/documentation/images/maf_airflow.png" alt="MAF, Airflow: airflow measured by the MAF against airflow estimated from AFR" width="800">

<img src="/documentation/images/maf_alignment.png" alt="MAF, Alignment: the engine speed of the ME7 log and of the Zeitronix log on one time axis" width="800">

##### Iterate

Write into the draft, **Finish** the draft, export it and flash it. Drive another set of logs, which are filed on the new revision and mark it on the car, then write from that revision to open the next draft. Repeat until your trims look clean and your WOT AFR matches what ME7 is requesting. Every proposal starts from the maps the logs were recorded on, so writing twice into one draft adds nothing.

If MLHFM gets "bumpy" after several iterations — peaks and valleys that don't correspond to real airflow non-linearities — that's accumulated noise. **Fit MLHFM** with a reasonable degree (6th degree works well in practice) smooths the curve while preserving its shape.

<img src="/documentation/images/maf_best_fit.png" alt="MAF: the corrected MLHFM after a sixth-degree polynomial fit" width="800">

<a id="lambda-target"></a>

### Lambda Target

**Fueling → Lambda Target** edits `LAMFA` (driver-requested lambda) from a single full-load lambda target while keeping cruise and part-throttle cells intact.

- **Boost-onset ramp**: MxT reads `LDRXN` (using the running maximum across any falling high-RPM tail) to weight each cell from `100 %` to `min(150 %, peak LDRXN)` load and from `70 %` to `90 %` requested torque. Cells with zero weight stay byte-identical to the file; transitional cells interpolate from each RPM row's last zero-weight cell toward the target.
- **Direct cell edits**: Any cell can be edited or pasted directly in the table. Cells changed relative to the open file are ringed; hand overrides are bolded, counted, and can be cleared with **Reset**.
- **Full-throttle trace**: The chart plots the file's highest-request trace (dashed) against the proposed trace (solid), with optional full-throttle wideband samples (`lamsoni_w`) overlaid when logs are selected. Logs are never required.
- **No clamping**: A value `LAMFA` cannot encode is refused before anything is written.

<img src="/documentation/images/me7_lambda_target.png" alt="ME7 Lambda Target: LAMFA full-throttle trace and editable lambda table" width="800">

---

## Air Model

### Limits & MAP

Open **Air Model → MAP Sensor** on an ME7 car. The page shows the sensor at three levels, and each can be typed over:

- the range in mbar. MxT knows the data sheet points of 2500, 3000, 4000 and 5000 mbar sensors
- the two data sheet points, `V1`/`P1` and `V2`/`P2`
- the constants the ECU keeps, `DSLGRAD` and `DSLOFS`

A known range fills the points, and the points give the constants. A change higher up resets what is below it, and **Reset** takes typed constants back. For a range MxT does not know, type the two points. The chart compares the proposed sensor with the open file and the ECU's `5,120 hPa` limit. The write puts the constants that changed into the draft.

The range is the car's, the same value as **Setup → On the car → MAP sensor range**. With nothing saved the page opens on the sensor it reads from the BIN.

<img src="/documentation/images/me7_limits_and_map.png" alt="ME7 MAP Sensor on draft Rev. 1 with a 3000 mbar range typed: its two points, DSLGRAD and DSLOFS, the chart against the file and the write band">

#### Limit Maps

Raw boost/protection and WOT fueling table editors live under **Tools → Limit Maps**:

- **Boost & Protection** exposes `KFDLULS`, `LDRQ0DY`, `LDRQ1DY`, `LDRQ1ST`, `LDRQ0S`, and `KFLDRQ2`.
  `LDRXN`, `LDRXNZK` and `KFLDHBN` are written on **Boost → [Boost Request](#writing-the-boost-request)**.
- **WOT Fueling** exposes `KFLBTS` and `TABGBTS`. `LAMFA` is calibrated on **Fueling → [Lambda Target](#lambda-target)**.
- `DSLGRAD` and `DSLOFS` are calibrated on **Air Model → MAP Sensor**, `KFTARX` on **Boost →
  Intake Temp**, and `KFMIZUFIL` on **Torque & Timing**.

---

### VE Model

**Air Model → VE Model** (ME7 and MED9) fits the BGSRM VE maps to the pressures in your logs. Log Signal Chain's signals, or `nmot`, `pvdks_w`, `pus_w`, `rl_w`, `mshfm_w` and `msdk_w`, ideally with `wdkba` and `tans`, over full-throttle pulls.

- **Measured** counts the samples by RPM and manifold pressure. Pick an RPM to see its measured load against the line of the maps in the file and the fitted one
- **KFURL**, **KFPRG** and **KFPBRK** show the file's map beside the calculated one, which can be edited or pasted over
- One write, **KFURL · KFPRG · KFPBRK**, puts the maps that changed into the draft together
- KFPRG is not offered when the fit ends at the 0–400 hPa limit of its search, over all rows or over some engine speeds with fewer than two others that fit: that is no fit, usually a sign the logs do not cover enough of the pressure range or that KFURL is far from the engine
- KFPRG keeps the file's offsets between cam rows. Where that would put a cell below 0 hPa, KFPRG is not offered. Nothing is clamped: a cell the table cannot hold is refused at the write
- KFURL is always the open file's. Without one there is no fit and no line on the chart
- VE Model keeps its own choice of logs, apart from Signal Chain's
- A selection can mix setpoint logs and Alpha-N-only logs. MxT reads and normalizes each file independently
- KFPRG is fitted to what is left after KFURL's shape over engine speed, and KFPBRK to what is left after the KFURL and KFPRG the write holds, so one write does not correct the same error twice. When boost tracks `pssol_w` within 30 mbar, only the matching samples correct KFPBRK and each map row within 2% of the file stays as it is. With no matching samples or no `pssol_w`, every sample is used and the whole map stays as it is if all corrections are within 2%
- Maps written from a set of logs are not offered again from the same logs. Log the car again for a further correction. Hand edits appear in amber, the table counts them, and **Reset** restores the calculation. Editing a written map makes it available for another write
- Pasting a map's file values over the suggestion leaves it out of the write. After readback it stays out while its suggestion still encodes the same values. Choosing other logs or resetting that map restores its suggestion
- A VE Model write makes Alpha-N ready when the recalculated WDKUGDN differs from the draft
- A fit needs 20 usable samples
- MxT normalizes each log using its barometric pressure and uses the revision's scale when the samples are inconclusive.
- When KFURL has stock and 5120 views at the same address, MxT uses the BIN's corresponding view. For different KFURL maps, choose the map in Setup.

<img src="/documentation/images/ve_model_kfurl.png" alt="VE Model showing the calculated KFURL beside the original and the write band for the changed maps" width="800">

---

### WDKUGDN (Throttle Body Choke Point)

WDKUGDN is a 1D Kennlinie (`RPM → throttle angle °`) that defines the **choked flow point** of the throttle body at each RPM. It tells the ECU at what throttle angle airflow transitions from **throttled** (restricted by the plate) to **unthrottled** (the throttle body is no longer the bottleneck — airflow is limited only by the turbo and engine).

The choke point follows the throttle body's flow characteristic and the engine's load model. Recalculate WDKUGDN after changing the flow maps, writing a new VE fit or scaling the intake constants for a displacement change. Use the [Alpha-N diagnostic](#alpha-n-calibration--diagnostic-tool) to investigate errors between measured and modeled airflow.

#### What WDKUGDN Controls

When the throttle angle exceeds `WDKUGDN(rpm)`:
- The `B_ugds` flag is set (`true` = "unthrottled operation")
- The ECU stops using the throttle for load control and lets the turbo/wastegate control load instead
- Fuel adaptation (FUEREG) is disabled at WOT
- The throttle enters the "Ueberweg" (bypass) range — linear interpolation to 100%

When the throttle angle is below `WDKUGDN(rpm)`:
- The throttle is actively restricting airflow
- Throttle position is set via KFWDKMSN (mass flow → angle inverse map)
- The ECU uses the throttle angle as the primary load control actuator

#### Why Changing WDKUGDN for Alpha-N is Wrong

This keeps coming up, so let's be thorough about *why* it's wrong, not just *that* it's wrong.

WDKUGDN defines *when* the throttle chokes — it does **not** define *how much air flows* at a given angle. The common tuning advice ("compare msdk_w vs mshfm_w, adjust WDKUGDN until they match") conflates two completely different problems. It's like adjusting your speedometer cable because your fuel gauge reads wrong — you're turning the correct knob on the wrong instrument.

| Problem | Correct Solution | **Wrong** Solution |
|---------|------------------|--------------------|
| msdk_w ≠ mshfm_w (alpha-n inaccuracy) | Calibrate BGSRM VE model (KFURL/KFPBRK/KFPRG), KFMSNWDK | Adjusting WDKUGDN |
| Throttle body physically changed | Use its matching flow maps and recalculate WDKUGDN | Reusing the old choke angle |

When you change WDKUGDN to "fix" an msdk_w vs mshfm_w discrepancy, here is exactly what goes wrong:

1. **The B_ugds flag fires at the wrong angle.** The ECU now thinks the throttle is choked when it isn't (or vice versa). Every downstream system that checks B_ugds — throttle control mode, fuel adaptation, boost control handoff — makes the wrong decision.

2. **Fuel adaptation (FUEREG) disables at the wrong throttle angle.** If WDKUGDN is set too low, FUEREG turns off too early and you lose closed-loop fueling in a region where the MAF is still the primary load signal. If it's set too high, FUEREG stays active into boost where it has no business being.

3. **The Ueberweg calculation produces wrong values.** The bypass interpolation between WDKUGDN and 100% throttle is calculated from the WDKUGDN breakpoint. Move the breakpoint and the entire pressure-ratio transition zone (KFVPDKSD region >0.95) is wrong.

4. **The actual problem (msdk_w ≠ mshfm_w) is still there.** You've just masked where it's visible by changing *when* the ECU switches between load calculation modes. The VE model is still wrong, the throttle-to-airflow mapping is still wrong, and the moment conditions change slightly, the error reappears in a new and more confusing way.

The correct fix is always to calibrate the maps that actually model airflow — KFMSNWDK for the throttle body flow curve, and the BGSRM VE maps (KFURL/KFPBRK/KFPRG) for the volumetric efficiency model. See [Alpha-N Calibration](#alpha-n-calibration--diagnostic-tool) below.

<img src="/documentation/images/wdkugdn.png" alt="WDKUGDN: the calculated choke point at each RPM and the sources it was calculated from" width="800">

#### Algorithm

MxT calculates WDKUGDN the way the Funktionsrahmen defines it (#161): `wdkugd` is the throttle angle at the pressure ratio `pspvdk = PSPVDKUG = 0.95` (me7-raw.txt l.52965, l.130412-130418). At that ratio the engine takes a known mass flow (the load model KFURL/KFPRG/KUMSRL), the throttle passes `KLAF(0.95)` of its choked flow, and KFWDKMSN turns the resulting normalised mass flow into an angle. For each WDKUGDN rpm breakpoint `n`, at the FR's reference state (pvdk 1013 hPa, 0 °C, so the pressure and temperature factors are 1):

```
rl     = KFURL(cam, n) × (0.95 × 1013 − KFPRG(cam, n))     [%]        FR l.52943: rl = ms / (KUMSRL × nmot)
msdk   = rl × KUMSRL × n                                    [kg/h]
msndk  = msdk / KLAF(0.95)                                  [kg/h]     FR l.52995-53010
wdkugd = KFWDKMSN(n, msndk)                                 [%]        FR l.130380-130418
```

KFURL, KFPRG and KFWDKMSN are read bilinearly and clamped at their axis ends (the 551M's KFURL starts at 680 rpm, so 240 and 520 rpm read that column). The result depends only on these maps and on WDKUGDN's own rpm axis, never on the values WDKUGDN holds now, so writing it twice changes nothing the second time.

Where each input comes from, and what MxT does when it is missing (**Air Model → Alpha-N** says which source it used):

| Input | Source | When missing or ambiguous |
|-------|--------|---------------------------|
| KFURL, KFPRG | The table the car's setup assigns, or the only one the definitions hold | Two definitions (the 551M XDF and KP hold both twice, scaled differently): the page asks you to choose, and the choice is the car's setup assignment. None: not calculated, the page names it |
| KUMSRL | The BIN, through the definition's kg/h constant (the second, litre view of the same byte is not used) | None, two, or a value of zero or less: not calculated |
| KLAF | The curve of that name in the loaded definitions, read at 0.95 | None in the definitions: the isentropic curve of air (κ = 1.4, 1 below the critical ratio 0.528, 0.4493 at 0.95), named on screen. A curve whose axis does not reach 0.95, or whose value there is outside (0, 1]: not calculated |
| Cam angle | The tool's logs, column *Intake Cam Angle* of Setup → Log Headers (default `wnwsrm_w`, °KW) | No log, or no full-throttle sample at a breakpoint: the first cam row of KFURL/KFPRG, and the page lists the breakpoints. A log without the column: the page refuses, naming the file |

**Cam angle and WOT rule.** KFURL and KFPRG are addressed by the cam angle, which the ECU logs as `wnwsrm_w`. The column names come from Setup → Log Headers like every other log column (*Intake Cam Angle*, default `wnwsrm_w`): if you log `wnwi_w`, the actual angle, set it there; there is no automatic fallback. MxT reads every log picked on the page and keeps the full-throttle samples (`wdkba` at least 80, the same threshold as Signal Chain's default). Each sample belongs to the WDKUGDN breakpoint whose rpm bin holds it (bins end halfway between neighbouring breakpoints; the outer bins reach half a gap beyond the first and last), and a breakpoint's cam angle is the mean angle of its samples across all logs. KFURL and KFPRG are read at that mean angle. The page shows the angle used at each breakpoint and the column it came from, and Write waits until the logs are read. If a loaded log lacks `nmot`, `wdkba` or the cam column, the page does not calculate and names the file, the column and Setup → Log Headers.

The calculation follows whatever the loaded definitions say. The bundled 2019 XDF and KP give KFURL and KUMSRL at Bosch's own scales (0.3/65536 and 1/128000), and the 6000 rpm value is about 58.6 % (58.2 % through the KP, which has no KLAF). The older XDFs and the KP hold KFURL rounded (0.000005, or 0.000003 for a 5120 hPa sensor); MxT puts Bosch's scale back when it reads them. The 2017 XDFs may list KFURL and KFPRG for the 5120 hPa sensor alone; for a file with the stock sensor MxT converts both. The 2017 XDF rounds KUMSRL too (0.000008), and MxT leaves that as it is.

The stock 0002 holds 50.2 % at 6000 rpm: that map was tuned empirically, and MxT does not reproduce it. The earlier choked-flow model (0.528 of the upstream pressure, from the displacement) matched neither the stock BIN nor the Funktionsrahmen, and is gone; the displacement field went with it, because the BIN's own KUMSRL fixes the mass flow (the page shows the displacement it implies).

#### Usage

* Open **Air Model → Alpha-N** with the car's logs imported (full-throttle pulls that carry `nmot`, `wdkba` and the cam angle column set in Setup → Log Headers, `wnwsrm_w` by default)
* If the definitions hold KFURL or KFPRG twice, choose the one this car uses
* Where the definition has no KFURL, KFPRG, KUMSRL or KFWDKMSN, the file's WDKUGDN is shown read-only and nothing is calculated
* The file and calculated WDKUGDN are both read-only. Ringed cells differ from the file
* Read the sources the page names (KLAF, KUMSRL, cam angles), then **Write WDKUGDN to Rev. 1**

**KFMSNWDK and KFWDKMSN stay as the file has them.** The Funktionsrahmen derives normalized throttle flow from measured mass flow divided by `(pvdk / 1013) × sqrt(273 / (tans + 273)) × KLAF(ps / pvdk)` (me7-raw.txt l.52995-53010). To place a steady, throttled sample in KFMSNWDK you need RPM, throttle angle, measured airflow, upstream pressure and temperature, and the outflow factor at the pressure ratio. Below a ratio of 0.528, KLAF is 1 and downstream pressure does not affect the estimate.

The 12 public ME7 logs contain 105,461 rows, including 32,122 steady, throttled rows. They supply at least ten samples for only 21 of the 551M's 96 cells, all at 1,000–4,000 rpm and at or below 27% throttle. Estimates for the 12% throttle cell at 2,000 rpm vary from 32 to 65 kg/h. The table describes the throttle body's own flow characteristic (me7-raw.txt l.53016-53025). MxT shows both flow maps when defined and writes only the calculated WDKUGDN.

On Motronic the first view is named after KFTLWS. A definition that names the map only KFTLWS is shown read-only.

---

### Alpha-N Calibration & Diagnostic Tool

Alpha-N (speed-density) mode is what happens when the MAF gives up — or more precisely, when the ECU determines the MAF has failed (`B_ehfm = true`) and switches from `mshfm_w` (MAF-measured airflow) to `msdk_w` (throttle-model-estimated airflow) as the sole load input. This also happens when you intentionally unplug the MAF, which some people do for racing applications because a broken MAF sensor can't report wrong values if it's not plugged in.

The catch: if `msdk_w` doesn't match reality when the MAF goes away, *everything* goes wrong — fueling, ignition timing, boost targets. The ECU's entire load model is built on an airflow signal that's now coming from a backup system that may never have been calibrated for your hardware.

**MAF vs throttle model**, on **Air Model → Alpha-N**, compares `mshfm_w` against `msdk_w` to assess how well your car will run with the MAF unplugged.

> **Important:** WDKUGDN defines the throttle body choke point — the angle at which airflow becomes unthrottled. **Do NOT adjust WDKUGDN to fix alpha-n accuracy.** WDKUGDN should only be changed if you have physically changed the throttle body diameter. See the [BGSRM VE Model](#bgsrm-ve-model--the-correct-maps-for-alpha-n) section below for the correct maps to modify.

#### Background: Main vs Side Load Signals

ME7 uses two parallel load measurement paths:

| Path | Signal | Source | Role |
|------|--------|--------|------|
| **Main (Haupt)** | `mshfm_w` | HFM (MAF sensor) | Primary load signal — used when MAF is healthy |
| **Side (Neben)** | `msdk_w` | DK model (throttle + pressure model) | Backup load signal — used when MAF fails |

When the MAF is unplugged or fails (`B_ehfm = true`), the ECU switches entirely to `msdk_w`. If `msdk_w` doesn't match `mshfm_w`, the car will run poorly with wrong fueling, timing, and boost targets.

The ECU continuously adapts `msdk_w` to match `mshfm_w` via two learned values:
- **msndko_w** — additive offset compensating throttle body leak air
- **fkmsdk_w** — multiplicative factor compensating proportional errors

These adaptations **freeze when the MAF is unplugged** — they must be learned correctly beforehand.

#### What Actually Needs Calibrating for Alpha-N

If `mshfm_w` and `msdk_w` diverge after hardware changes, here is what to calibrate (in priority order):

| Priority | Map/Parameter | When to Change |
|----------|--------------|----------------|
| 1 | **KFMSNWDK** (throttle body flow map) | Changed throttle body or intake manifold |
| 2 | **KFURL / KFPBRK / KFPRG** (VE model) | Changed cams, head work, or port work |
| 3 | **Adaptation reset** (msndko_w, fkmsdk_w) | After ANY map changes — let the ECU re-learn |
| 4 | **KUMSRL** (mass flow conversion) | Changed engine displacement |

**Fuel injector changes do NOT require alpha-n recalibration.** Injectors affect fueling, not air measurement. However, reset adaptations after injector changes to avoid stale learned values.

#### BGSRM VE Model — The Correct Maps for Alpha-N

The BGSRM (Brennraum-Grundmodell Saugrohr-Modell — combustion chamber base model / intake manifold model) is the ME7 subsystem that converts between manifold pressure and relative load. **These are the maps that need calibrating when alpha-n is inaccurate** — not WDKUGDN.

The BGSRM formula:
```
rl = fupsrl_w × (ps × FPBRKDS - pirg_w)        (ps = plsol × vpsspls_w; no external EGR, so rfagr = 0)
plsol = (rlsol / fupsrl_w + pirg_w) / FPBRKDS / vpsspls_w   (the inverse, me7-raw.txt l.130334-130343)

where:
  fupsrl_w = KFURL(nmot) × fho_w × ftbr    → VE slope corrected for altitude + temp
  pirg_w   = KFPRG(nmot, wnw) × fho_w      → Residual gas partial pressure
  FPBRKDS  = KFPBRK(nmot, wnw)             → Volumetric efficiency correction factor
  ftbr     = f(tans, tmot, FWFTBRTA)        → Combustion chamber temperature correction
  fho_w    = pu / 1013.0                     → Altitude correction (barometric)
  vpsspls_w = KFVPDKSD/E                     → Ratio across the throttle, about 1 with it open under boost; MxT uses 1
```

##### The 6 Calibratable Components

| Component | What It Calibrates | In MxT? | Hardcoded? |
|-----------|-------------------|:------------:|:----------:|
| **KFURL** | VE slope (%/hPa per RPM) — how much load each hPa of pressure produces | Yes | No — read from BIN |
| **KFPBRK** | Combustion chamber correction (RPM × load → factor) — accounts for chamber shape, valve timing, flow losses | Yes | Previously used constant `1.016`, now parameterized |
| **KFPRG** | Residual gas offset (hPa per RPM) — the manifold pressure at which cylinder filling = 0 | Yes | Previously hardcoded `70.0 hPa`, now parameterized |
| **FWFTBRTA** | Weighting of the filling over intake air temperature; KFFWTBR says how far the coolant warms the air | Yes, from logs on [Intake Temp](#intake-temp) | A simplified formula only where the definition has neither map |
| **PSMXN** | Max manifold pressure cap — physical limit on pressure in the VE model | No | N/A |
| **KUMSRL** | Mass flow → load conversion constant — depends on displacement and cylinder count | No | Implicit in KFURL calculation |

##### Which Component to Adjust Based on Error Pattern

| Symptom in Logs | Likely Cause | Map to Fix |
|----------------|-------------|------------|
| Load error proportional to pressure (grows linearly) | VE slope is wrong | **KFURL** |
| Constant load offset at each RPM (independent of pressure) | Residual gas offset is wrong | **KFPRG** |
| Non-linear load error (varies with both RPM and load) | VE correction factor is wrong at specific operating points | **KFPBRK** |
| Error varies with intake air temperature | Temperature weighting is off | **FWFTBRTA** |
| Error varies with altitude / barometric pressure | Barometric correction issue | Check baro sensor calibration |

The BGSRM formula and 6-component table above contain everything you need to diagnose and fix alpha-N accuracy. Match the error pattern to the component, fix the component, and the error goes away. If the error pattern doesn't match any single component cleanly, reset adaptations and re-evaluate — stale learned values from a previous hardware config are the most common source of "mixed" errors.

#### Error Type Classification

The diagnostic classifies the dominant error between `mshfm_w` and `msdk_w`:

| Error Type | Pattern | Root Cause | What to do |
|-----------|---------|------------|------------|
| **Additive** | Constant offset regardless of airflow | msndko_w (learned leak air) or MSLG (static leak air) wrong | Reset adaptations and let msndko_w re-learn with the MAF connected. If it stays, check for vacuum leaks and MSLG |
| **Multiplicative** | Error scales with airflow | fkmsdk_w (learned multiplier) or KFMSNWDK wrong | Reset adaptations and let fkmsdk_w re-learn. If it hits its limit (FKMSDKMX/FKMSDKMN), KFMSNWDK needs re-calibration |
| **RPM-dependent** | Varies with RPM, not consistently with load | KFURL or KFPBRK wrong: cams, head or intake changed the filling at specific RPM | Fit KFURL and KFPBRK on [VE Model](#ve-model) |
| **Mixed** | Combination of the above | Several causes | Reset adaptations first; if it stays, review KFMSNWDK and the VE maps |

#### Usage

##### Step 1: Log with MAF Connected

Log these channels simultaneously across various RPM and load conditions (idle, cruise, part-throttle, WOT):

* `nmot` (RPM) — **required**
* `mshfm_w` (MAF-measured mass flow, kg/h) — **required**
* `msdk_w` (throttle-model-estimated mass flow, kg/h) — **required**
* `wdkba` (throttle angle) — optional but recommended

##### Step 2: Load and Analyze

1. Open **Air Model → Alpha-N**
2. Use **Import logs into Rev. 0…** or **Change logs** in the logs bar to choose the logs
3. **MAF vs throttle model** appears below the map

<img src="/documentation/images/alpha_n.png" alt="Alpha-N: WDKUGDN, and below it MAF vs throttle model with the severity, error type and error at each RPM" width="800">

##### Step 3: Interpret Results

- **Severity:** Good (≤5 %), Warning (5–15 %) or Critical (>15 %) average error. Good means the car should run well with the MAF unplugged once msndko_w and fkmsdk_w are fully learned
- **Error type:** additive, multiplicative, RPM-dependent or mixed (table above)
- **Per-RPM table:** the error in each RPM bin
- **Estimated corrections:** the multiplicative factor or additive offset

---

### Displacement

On ME7, open **Air Model → Displacement** and enter the engine's total swept volume in litres. The same setting drives **Injectors → KRKTE**. MxT scales the open file's KUMSRL and KISRM by the new displacement divided by the file displacement. It uses the KUMSRL load-conversion constant once, even when a definition also shows it in litres. MxT remembers the file displacement against the stored intake constants so reopening an older revision uses its own baseline.

The scaling for KISRM assumes the intake manifold volume and cylinder count are unchanged (me7-raw.txt l.54370-54388). Type a different constant in **Intake model** to override the calculated value, or use **Reset** to restore the calculation. The write band lists the constants whose stored values change and writes them together to the draft. Alpha-N and KRKTE become ready when their new proposals differ from the draft.

<img src="/documentation/images/displacement.png" alt="Displacement showing engine litres, the scaled KUMSRL and KISRM, and their shared draft write" width="800">

---

## Torque & Timing

### KFMIOP (Load/Fill to Torque)

KFMIOP is the optimum torque table — and it's the map that confuses more people than any other in ME7. Most of that confusion comes from the word "torque," because KFMIOP doesn't contain torque values in any physical unit. It contains *normalized* torque — a value between 0% and 100% that represents the ratio of current load to the maximum load the MAP sensor can see.

Understanding this normalization is the key to everything that follows. Get it right and the rest of the calibration tables fall into place. Get it wrong and you'll spend weeks chasing torque monitoring interventions that make no sense.

Note that KFMIRL is the inverse of KFMIOP, not the other way around.

#### Tuning Philosophy

KFMIOP describes the optimum engine torque at each load/RPM point, but it does so as a normalization relative to the MAP sensor's maximum measurement capability.

"Torque" here is a value between 0 and 1 (or 0% and 100%). Each cell in KFMIOP represents: *at this load and RPM, what fraction of the MAP sensor's maximum theoretical load does optimum torque represent?*

When we look at KFMIOP for a B5 S4 (M-box) we see the table is built around a 2.5 bar (36 psi) absolute MAP sensor limit — the stock sensor's ceiling. Running 2.5 bar absolute through the PLSOL calculations yields ~215% load. That's the denominator for every cell in the table.

The maximum pressure a K03 can efficiently produce is about 1.0 bar (15 psi) relative / 2.0 bar absolute, which corresponds to ~191% load via PLSOL. On the stock M-box KFMIOP, the maximum load axis value is 191% and the maximum torque value is 89% — because 191/215 ≈ 0.89. Every column in KFMIOP maps itself to a normalized peak torque value defined by that 215% ceiling.

This is the part that breaks when you change hardware. If you upgrade to bigger turbos that can produce more than 2.5 bar absolute, you need a bigger MAP sensor — and the moment you change the MAP sensor limit, *the denominator changes for every cell in the table*. KFMIOP needs to be rescaled, not extrapolated.

MxT handles this by taking your new maximum MAP pressure, rescaling the load axis via PLSOL, and then renormalizing the torque values. For example, going from ~215% max load (2.5 bar) to ~400% max load (4 bar) means the torque request at the old 9.75% load column gets reduced from ~4% to ~2% — because with the wider MAP range, 9.75% load represents a proportionally smaller fraction of the maximum.

KFMIOP can also be converted to a boost table via the PLSOL calculation after you've derived peak load. Looking at the resulting boost table, the stock values appear to have been created empirically on an engine dyno and tuned specifically for stock hardware (K03 turbos). Unless you have access to a dyno, there's no way to derive OEM-quality KFMIOP for your specific hardware. MxT's rescaling is a principled approximation — better than extrapolating or just widening the axis and hoping for the best.

* Read [Torque Monitoring](https://s4wiki.com/wiki/Tuning#Torque_monitoring)

Additional empirical tuning points:

* Any part of KFMIOP (load/RPM range) that can only be reached above ~60% wped_w is unrestricted and can be raised to keep mimax high such that requested load does not get capped.
* Ensure that mibas remains below miszul to avoid intervention (which you will see in mizsolv) by lowering KFMIOP in areas reachable by actual measured load. This mainly becomes a concern in the middle of KFMIOP.

#### KKK Compressor Map Reference

Every turbo upgrade decision ultimately comes back to one question: *how much boost can this compressor produce efficiently, and what does that mean for the ME7 calibration?*

The compressor maps below are from KKK (Kuhnle, Kopp & Kausch — now BorgWarner) for every turbo commonly found on the 2.7T platform. The Y-axis is the pressure ratio (p2/p1) — outlet pressure divided by inlet pressure. The X-axis is corrected mass flow. The curved lines inside the efficiency island are isentropic efficiency contours (higher is better — 0.70+ is good, 0.73+ is excellent). The leftmost boundary is the surge line (compressor stalls — very bad). The rightmost boundary is the choke line (flow can't increase — the turbo is done).

For the 2.7T twin-turbo V6, each compressor feeds 3 cylinders of 2.7L total displacement, so you're looking at roughly half-engine flow rates on each map. Keep this in mind when reading the maps — the 2.7T operating line sits in a different spot than a single-turbo 4-cylinder using the same compressor.

##### K03 (Stock 2.7T) — KKK K03-1870 EXA

<img src="/documentation/images/compressor_maps/K03-1870_EXA.png" alt="KKK K03-1870 EXA compressor map" width="600">

The turbo that came on every B5 S4. Peak efficiency of ~73% at modest pressure ratios. The efficiency island extends to about PR 2.0 (1.0 bar relative / 2.0 bar absolute) before falling off rapidly. The K03 was designed for the stock power target (~265 hp from the pair) and runs out of breath quickly above 1.0 bar relative. At the 2.7T's flow rates, you can push slightly past PR 2.0, but you're falling off the efficiency cliff — compressor outlet temperatures rise, you lose intercooler margin, and the turbo shaft speed approaches its limit.

**MxT implications:** Stock MAP sensor (2.5 bar) is more than adequate. Maximum efficient load is ~191%, well within the stock KFMIOP range. **Signal Chain alone** is sufficient for this turbo — no KFMIOP/KFMIRL recalibration needed.

##### K04-2078 EYE (Common Upgrade)

<img src="/documentation/images/compressor_maps/K04-2078_EYE.png" alt="KKK K04-2078 EYE compressor map" width="600">

The bolt-on upgrade that launched a thousand forum builds. Same bearing housing and turbine as the K03 with a larger compressor wheel. The efficiency island is wider in both flow and pressure ratio, extending to about PR 2.5 (1.5 bar relative / 2.5 bar absolute) at 2.7T flow rates. Peak efficiency is ~73% over a broader range than the K03.

**MxT implications:** The stock 2.5 bar MAP sensor is *exactly* at the limit — 2.5 bar absolute is the sensor ceiling and the K04-2078's efficient limit simultaneously. This is no coincidence — the K04 was designed as a factory upgrade (RS4 used a variant). At 2.5 bar you're at ~215% load, which is the top of the stock KFMIOP axis. You can get away with **Signal Chain only** for most K04-2078 builds, but if you're pushing maximum boost on warm days, you may want to rescale KFMIOP to give yourself headroom. Borderline — your call.

##### K04-0025

<img src="/documentation/images/compressor_maps/K04-0025.jpg" alt="KKK K04-0025 compressor map" width="600">

A larger variant in the K04 family — same speed lines as the K04-2078 but with the efficiency island extending further. Usable pressure ratios approach PR 2.8 (1.8 bar relative / 2.8 bar absolute) at 2.7T flow rates before efficiency drops below 65%. This is the turbo that forces you past the stock MAP sensor.

**MxT implications:** The stock 2.5 bar MAP sensor **cannot see** what this turbo can produce. You need a 3 bar sensor minimum. Load range extends to ~240%, which means the stock KFMIOP table with its 191% load ceiling is completely inadequate. **Full calibration required** — KFMIOP rescale, KFMIRL inversion, KFZWOP/KFZW axis extension, and probably a MAP sensor upgrade.

##### K14 — KKK 2464

<img src="/documentation/images/compressor_maps/K14-2464.jpg" alt="KKK K14 2464 compressor map" width="600">

Moving into the physically larger turbo frames. The K14 is a genuine step up from the K04 — larger compressor and turbine wheels in a larger housing. The compressor map shows a wider flow range with peak efficiency around 76%. On the 2.7T twin-turbo application, this compressor can produce pressure ratios around 2.5–3.0 (roughly 1.5–2.0 bar relative / 2.5–3.0 bar absolute) while staying within the efficiency island. The turbine side spools slower than a K04, but once it's lit, there's significantly more airflow available.

**MxT implications:** 3 bar MAP sensor minimum — and you'll be using most of that range. Load range around ~270%. **Full calibration required.** At this level you're also running into MAF housing limits on the stock 70mm housing — consider logging mshfm_w to verify you haven't maxed it.

##### K16 — KKK 2467

<img src="/documentation/images/compressor_maps/K16-2467.gif" alt="KKK K16 2467 compressor map" width="600">

The K16 is where "upgrade" becomes "project car." This is a substantially larger compressor than the K14 with efficiency contours extending to pressure ratios above 2.5 on the 2.7T flow range. At the 2.7T's half-engine flow rates, you can push to approximately PR 3.2 (2.2 bar relative / 3.2 bar absolute) before running out of efficiency. The surge line is also further right, meaning you need more flow at low RPM to keep the compressor happy — expect more turbo lag than a K04 or K14.

**MxT implications:** 4 bar MAP sensor required — you'll exceed 3 bar absolute. Load range approaches ~300%. **Full calibration required**, and you're now in territory where injector size, fuel pump capacity, and MAF housing all become limiting factors in addition to the ECU calibration. The MxT Calibration workflow earns its keep at this level.

##### K24 — KKK 2470

<img src="/documentation/images/compressor_maps/K24-70gga.jpg" alt="KKK K24 2470 compressor map" width="600">

The K24 (Verdichterkennfeld 2470) is a large-frame compressor originally used on industrial and commercial vehicle applications. The compressor map shows pressure ratios extending well past 3.0 with peak efficiency around 76%. At 2.7T flow rates, you can push to approximately PR 3.5 (2.5+ bar relative / 3.5 bar absolute) within the efficiency island. This is serious hardware — the turbine spool time is significant and the compressor needs substantial exhaust energy to reach its operating range.

**MxT implications:** 4 bar MAP sensor required. Load range around ~340%. **Full calibration required.** At this power level (~500+ hp from a 2.7T), the ECU calibration is just one piece of a much larger puzzle that includes fuel system, cooling, drivetrain, and the structural limits of the engine block itself. MxT handles the ECU side; the rest is between you and your engine builder.

##### K26 — KKK 2664

<img src="/documentation/images/compressor_maps/K26_map.jpg" alt="KKK K26 2664 compressor map" width="600">

*Compressor map shown with Audi 5-cylinder fullload line for reference.*

The K26 is the turbo that powered the Audi 200 Turbo and the UrS4/UrS6 — a proven design with a wide efficiency island. The compressor map shows pressure ratios up to 3.0 with the fullload line (plotted for the 5-cylinder application) peaking around PR 2.0. On the 2.7T twin-turbo application, each K26 would be feeding 1.35L of displacement — well within the map's flow range — allowing you to push deep into the pressure ratio range.

##### K26 — KKK 2470 (Porsche 924 Turbo variant)

<img src="/documentation/images/compressor_maps/K26_map2.jpg" alt="KKK K26 2470 compressor map, Porsche 924 Turbo variant" width="600">

*Compressor map shown with Porsche 924 Turbo fullload line for reference.*

A different K26 variant (2470 R) used on the Porsche 924 Turbo. Similar overall characteristics to the 2664 — wide efficiency island, pressure ratios up to 3.0+, peak efficiency in the 68–72% range. The fullload line for the Porsche 4-cylinder application peaks around PR 2.2–2.4. The 2.7T twin-turbo application would operate at lower flow rates per turbo, placing the operating line further left on the map.

**MxT implications (both K26 variants):** 4 bar+ MAP sensor required. Load range can exceed ~400%. **Full calibration required.** The K26 on a 2.7T is a big turbo build — expect significant spool time, require supporting mods (fuel system, intercooler, exhaust manifold), and plan for extensive dyno tuning beyond what any calculator can provide. MxT gets you a principled starting point for the ECU calibration.

##### RS2 — KKK 2672

<img src="/documentation/images/compressor_maps/Rs2_2672.jpg" alt="KKK RS2 2672 compressor map" width="600">

The RS2 turbo (Verdichterkennfeld 2672 GGCAA) — the compressor from the legendary Audi RS2 Avant. This is a high-flow, high-pressure-ratio design with the efficiency island extending past PR 3.0. At 2.7T flow rates, you can push to approximately PR 3.5 (2.5+ bar relative / 3.5 bar absolute) before running out of map. The surge line is moderate, meaning reasonable spool for the size, and peak efficiency sits around 71%.

**MxT implications:** 4 bar MAP sensor required. Load range around ~340%. **Full calibration required.** Similar territory to the K24 in terms of calibration complexity, but the RS2's historically available aftermarket support means more reference tunes to compare against.

##### Turbo → Calibration Decision Matrix

This table summarizes what each turbo means for your ME7 calibration. The boost and load values are approximate — read from the compressor maps for the 2.7T twin-turbo application, assuming standard atmospheric conditions and reasonable intercooler efficiency. Your results will vary with exhaust housing, intercooler, altitude, and IAT.

| Turbo | Max Efficient Boost | Max Load (approx) | MAP Sensor | Calibration Needed |
|-------|--------------------:|-------------------:|:----------:|:-------------------|
| **K03** (stock) | ~1.0 bar / 2.0 bar abs | ~191% | Stock 2.5 bar | Signal Chain only |
| **K04-2078** | ~1.5 bar / 2.5 bar abs | ~215% | Stock 2.5 bar (at limit) | Signal Chain + maybe KFMIOP |
| **K04-0025** | ~1.8 bar / 2.8 bar abs | ~240% | 3 bar minimum | Full calibration |
| **K14** | ~2.0 bar / 3.0 bar abs | ~270% | 3 bar+ | Full calibration |
| **K16** | ~2.2 bar / 3.2 bar abs | ~300% | 4 bar | Full calibration |
| **K24** | ~2.5+ bar / 3.5 bar abs | ~340% | 4 bar | Full calibration |
| **K26** | ~3.0+ bar / 4.0 bar abs | ~400%+ | 4 bar+ | Full calibration |
| **RS2** | ~2.5+ bar / 3.5 bar abs | ~340% | 4 bar | Full calibration |

The pattern is clear: once you exceed what the stock 2.5 bar MAP sensor can measure, you need the full Calibration workflow. Below that threshold, Signal Chain handles most of what you need. The K04-2078 is the inflection point — it's exactly at the stock MAP sensor limit, which is why it's such a popular upgrade. It's the most turbo you can bolt on without recalibrating the torque model.

#### Usage

All torque and timing maps share the unified **Torque & Timing** page with one pinned write band at the bottom:

* Set the ME7 sensor range in **Air Model → MAP Sensor**. **MAP Sensor Max** here shows that range. With the existing sensor or an empty range, KFMIOP keeps its file scale.
* A new sensor range marks **Torque & Timing** ready. Writing the MAP transfer line in Air Model leaves the torque maps queued here until you write them. **Boost Pressure Max** starts at the file's value. The load axis ends at whichever pressure is lower, the boost request or the sensor range.
* The write band lists the maps that will change together, including the torque scale, the monitor copy, and any timing maps whose axes move. **Reset Target** takes back edits to the targets and the axes that followed them.
* Type into **KFMIOP** to change an optimum torque value. **KFMIRL** recalculates the load requests at the affected engine speed. Use **Reset** above the grid to clear its hand edits.
* The **Torque Monitor** pill sits after the divider on the right with a red dot whenever `KFMI_UM`, `KFMIZUFIL`, `KFMIZUOF`, or `KFZW_UM` differs from the file.

<img src="/documentation/images/workflow/me7-calibration.png" alt="Torque and Timing with the Air Model sensor range, a boost target, and the proposed KFMIOP grid" width="800">

#### Torque Monitor

ME7 works the engine's torque out twice. The second time it uses `KFMI_UM`, a coarser copy of KFMIOP, and compares the result with what the pedal allows: `KFMPED_UM` plus the tolerance in `KFMDZOF_UM`. When the torque stays above that, the ECU cuts the fuel.

A rescale puts KFMIOP on a new torque scale. If `KFMI_UM` stays on the old one, the monitor reads more torque than the engine is asked for. At full pedal nothing happens, because the monitor allows 99.6 % there. At part throttle the tolerance is mostly 12 %. Worked out from the stock 551M's maps, with LDRXN raised in proportion, a rescale for a 4 bar sensor uses it up around 40 % pedal and 1500 to 2000 rpm; one for 3.5 bar does not.

The **KFMIOP** pill shows the proposed **KFMI_UM** when it needs to catch up. The write band includes it automatically when KFMIOP moves the load axis or the monitor copy is behind. Enable **Torque Monitor** in the write band to review and edit **KFMIZUOF** in the same write.

<img src="/documentation/images/kfmiop_monitor_follower.png" alt="Proposed KFMI_UM and editable KFMIZUOF below KFMIOP with Torque Monitor enabled" width="800">

Open the **Torque Monitor** pill for checks against the file and separate writes:

| Map | What MxT checks |
|---|---|
| `KFMI_UM` | It reads the same torque as KFMIOP, within 1 %. Cells that do not get KFMIOP's value at their own load and RPM |
| `KFMIZUFIL` | The torque request it allows at each pedal position stays within the monitor's limit, and its full-pedal row does not hold torque below KFMIOP |
| `KFMIZUOF` | The offset on top of it, against `KFMDZOF_UM` |

<img src="/documentation/images/kfmiop_torque_monitor.png" alt="KFMIOP, Torque Monitor: KFMI_UM in the file beside the values that follow the rescaled KFMIOP" width="800">

Do not open `KFMIZUFIL` and `KFMIZUOF` to 99.6 % to get rid of a torque limit. They hold the request below the monitor's limit; without them the first thing that reacts is the fuel cut.

#### MDNORM and the Torques Measured in It

`MDNORM` is the Nm that 100 % torque stands for. When a rescale changes what 100 % means, it has to change too, and so does every map that holds a torque in percent of it. MxT writes them together with KFMIOP and names the new values in the write dialog.

- `KFMDS` (drag torque), `KFMRES` and `KFMRESK` (the idle reserve) and `KFDMDARO` and `KFDMDADP` (the anti-jerk limits) are multiplied by the change in scale, for example × 0.74 from the stock 2.5 bar sensor to 3 bar.
- `MDNORM` is divided by it: 600 Nm becomes 810 Nm in the same example. It stops at 1270 Nm, the most the Motor 1 CAN message can carry. Above 630 Nm the ECU sends torque in steps of 20 Nm and sets a flag in Motor 5 that says so. The ABS and gearbox controllers have to read that flag.

If your definition lacks one of these maps, the dialog says by how much to change it yourself. MxT cannot tell from the file whether an older rescale left them behind, so check them when you start from someone else's tune.

---

### KFMIRL (Torque Request to Load/Fill Request)

KFMIRL is the inverse of KFMIOP. It exists entirely as a lookup optimization — so the ECU doesn't have to search KFMIOP every time it wants to convert a torque request into a load request. If KFMIOP says "at this load and RPM, optimum torque is X%," then KFMIRL says "for X% torque at this RPM, the required load is Y%."

This means KFMIRL is mechanically derived from KFMIOP. If you change KFMIOP, you must regenerate KFMIRL or the ECU's torque-to-load conversion won't match its load-to-torque conversion. ME7 will notice this inconsistency and it will not be subtle about letting you know. That is why both maps are pills of the **Torque & Timing** page and share its one write.

<img src="/documentation/images/kfmirl.png" alt="KFMIRL load requests calculated from KFMIOP" width="800">

#### Algorithm

Inverts the input for the output. That's it. It's a matrix inversion, not a personality test.

#### Usage

* Open **KFMIRL** to see load requests calculated from KFMIOP. Type a different load request to update KFMIOP at the affected engine speed.
* The grid marks hand edits and **Reset** clears them. Changing a target or breakpoint clears hand edits on both torque tables.
* The RPM axis follows KFMIOP's. Type a breakpoint to change it.

---

### KFZWOP (Optimal Ignition Timing)

If you modified KFMIRL/KFMIOP, you need to extend the KFZWOP axis to cover the new load range. KFZWOP defines the ignition advance at which the engine produces maximum torque (MBT) for each load/RPM point. If your load axis doesn't reach your actual operating range, the ECU is flying blind on timing.

<img src="/documentation/images/kfzwop.png" alt="KFZWOP optimal timing on the selected load and RPM breakpoints" width="800">

#### Algorithm

The input KFZWOP is taken to the new load axis (engine load from the generated KFMIOP) in one of two ways:

* **The edge is held** for a map that reads the same axis storage as KFMIOP (both KFZWOP maps in the stock file) when KFMIOP moves that axis. Each row is interpolated inside the old range and repeats its last value past it, which is what writing KFMIOP leaves in the file.
* **The row is extrapolated** linearly past the old end, never below −13.5°, for a map with a load axis of its own, and for the map whose breakpoints you type on its own page without a new target. KFMIOP, which then only shares the axis, holds its edge.

The page says which of the two it did.

**Pay very close attention to the output.** Extrapolation works reasonably for linear functions. Ignition timing as a function of load is *not* a linear function — at high loads, optimal timing decreases rapidly to avoid detonation, and a linear extrapolation will happily suggest advancing timing into knock territory. The math doesn't know this. You do. Examine the output and make sure it's physically reasonable before using it. You will almost certainly have to rework the high-load end of the output manually.

If you extrapolate ignition timing and flash it without checking, you deserve whatever happens next.

#### Usage

KFZWOP, KFZWOP2, KFZW, KFZW2, and Knock all live on the unified **Torque & Timing** page with one pinned write band.

* Changing a target moves the timing maps that can follow the new load axis and writes them with `KFMIOP`. Hand-editing an axis shared with `KFMIOP` resamples `KFMIOP` and updates `KFMI_UM` in the same batch.
* Editing only `KFZWOP` cells writes `KFZWOP` (and `KFZW_UM` when it follows) and leaves `KFMIOP` untouched.
* Type or paste into the KFZWOP grid to edit its proposed values. Use **Reset** to clear the hand edits.
* **KFZWOP2** is optimal timing with the intake cam switched. The ECU blends the two maps by the cam factor `fnwue`, so an edit usually belongs in both.

#### Torque Monitor and Optimal Timing

The torque monitor works torque out with an optimal timing map of its own, `KFZW_UM`. If you raise KFZWOP or KFZWOP2 and leave it alone, the monitor reads more torque than the engine makes and can cut the fuel. MxT warns when `KFZW_UM` is more than 0.75° below or 4.5° above the higher of the two maps, which is the range the stock file keeps. The **Torque Monitor** view shows the map in the file beside the one that follows, with its own write button.

---

### KFZW/2 (Ignition Timing)

Same story as KFZWOP — if you modified KFMIRL/KFMIOP, you need to extend KFZW/2 to cover the new load range. KFZW defines the *actual* ignition timing map (as opposed to KFZWOP's *optimal* timing), so the same warnings about extrapolation apply — arguably more so, since KFZW is what the ECU actually fires the spark plugs with.

<img src="/documentation/images/kfzw.png" alt="KFZW proposed timing on the selected load and RPM breakpoints" width="800">

#### Algorithm

The input KFZW/2 is extrapolated to the input KFZW/2 x-axis range (engine load from generated KFMIOP). A KFZW that reads the same axis storage as KFMIOP holds its edge instead, as KFZWOP does.

**Pay very close attention to the output.** Same warning as KFZWOP — extrapolation of a non-linear function will produce garbage at the extremes. Optimal ignition advance does not increase linearly with load. At high loads, it decreases. A linear extrapolation doesn't know this and will suggest timing values that will detonate your engine. Check the output. Rework the high-load cells manually. This is not optional.

#### Usage

* Pick the **KFZW** or **KFZW2** pill on the **Torque & Timing** page. KFZW is used with the intake cam at rest, KFZW2 with it switched, and the ECU blends them by `fnwue`. They share their axes: moving one moves both
* The page reads the map from the BIN and takes its new load axis from KFMIOP; edit the load and RPM axes if you need other breakpoints
* Type or paste into the KFZW grid to change the proposed timing. **Reset** takes back what you typed.
* A cell you typed keeps its load and RPM when you move an axis afterwards. MxT says how many cells are past the original axis range, and whether they were extrapolated or hold the edge value
* **Write KFZW to Rev. 1**

#### Knock overlay

The **Knock** pill on the **Torque & Timing** page projects logged knock retard (`° crank`) over `rpm × load`. It reads `dwkrz_0` to `dwkrz_5` (or `dwkrz_1` to `dwkrz_6`) from the selected revision's logs and counts samples at 40% load or more.

* A sample counts for the map the ECU was reading: `KFZW` with `fnwue` at 0, `KFZW2` with `fnwue > 0`, and both when `fnwue` is absent from the logs.
* Toggle **1.0×** / **1.25×** in the write band, check **Largest change** (`0.00 → -X.XX ° crank`), and commit the retard directly in one atomic write.
* While `KFMIOP` has a new target or load axis that is not written yet, the retard cannot be written: write `KFMIOP` or reset it first.

<img src="/documentation/images/kfzw_knock.png" alt="KFZW, Knock: logged knock retard projected onto the timing map" width="800">

> Verify the affected cells against fuel quality, intake temperature and mechanical noise before writing, and confirm knock-free pulls on a fresh log.

### Pedal (KFPED)

The **Pedal** tab holds KFPED, the pedal map in percent torque by pedal position and engine speed. Type over any cell, or move the line where boost is first asked for:

- **Boost from** sets, per engine speed, the pedal position at which KFPED first asks for as much torque as the engine makes without boost (from KFMIOP, KFMIRL and LDRXN). The curve below and above that point is stretched to meet it.
- **Response** bends the curve below that line: above 0 brings torque in earlier in the pedal travel, below 0 later.

Both ends of every curve stay as they are, and so do the columns below 1250 rpm. A Boost from outside the pedal axis, or an emptied field, leaves that speed at the file's line. The table counts the cells typed by hand and its **Reset** takes them back; the **Reset** beside the knobs takes back everything.

The band counts where the change runs into another map: KFPEDR or KFPEDL no longer below KFPED, KFMIZUFIL capping the new request, and the torque monitor not raised. Counts are measured against the car's first revision. None of them stops the write.

The **Torque Monitor** tick also raises KFMPED_UM, by as much as KFPED was raised at each point and never downwards. KFMPED_UM is read by pedal sensor voltage, so the tick appears only when one of the car's logs holds both `wped_w` and `upwg1_w`, with the pedal held steady at a low and a high position.

<img src="/documentation/images/pedal.png" alt="The Pedal tab with Boost from lowered at three engine speeds" width="800">

---

## Boost

### Signal Chain

#### Optimizer

What the Optimizer screen did is now **Signal Chain**, the first screen of **Boost** on the car's rail. Each map it used to
write belongs to its own step page, and Signal Chain writes what those pages calculate, together.

It reads the revision's WOT logs and shows the chain the ECU follows, LDRXN → rlsol → pssol → pvdks_w → rl_w, with a card
for the step behind each link:

| Link | Step | Maps |
|------|------|------|
| Torque | **Torque & Timing** | KFMIOP, KFMIRL |
| PLSOL | **VE Model** | KFURL |
| Boost | **Boost Control** | KFLDRL or KFLDIMX |
| VE | **VE Model** | KFPBRK |

Each card says how many WOT rows were on target, and the link to work on is marked **Fix first**. **Show rows** draws what
was counted, requested against actual over engine speed. The Torque card opens **Torque & Timing** with that page's own proposal.
Use the Signal Chain write band to write the KFMIOP proposal calculated from the logs.

The load target is the file's **LDRXN** at each engine speed. It is not typed. A warning appears only for what the logs
reached: MAF sensor, MAF voltage, injectors, turbo, MAP sensor, throttle body, boost ceiling or a lean wideband.

The [README](../README.md#how-signal-chain-works) gives the method in short.

#### Prerequisites

Before using Signal Chain, you should have already:

1. **Calibrated KRKTE and TVUB** (Fuel) so the ECU knows the correct injector constant and dead times
2. **Scaled MLHFM** (MAF sensor) on the MAF page so that fuel trims are near 0% and actual AFR matches requested AFR
3. **Defined KFMIRL/KFMIOP** (load and torque tables) scaled for your MAP sensor limits
4. **Calibrated Boost Control** (KFLDRL) with at least a rough baseline

#### Setup

##### Maps in the definition

In **Setup** under Maps in the definition, select:

| Map | Purpose |
|-----|---------|
| **KFMIOP**, **KFMIRL** | Optimal torque and requested load |
| **KFLDRL** | Wastegate pre-control |
| **KFLDIMX** | PID I-limiter |
| **KFPBRK** | Volumetric efficiency multiplier (cams off) |
| **KFURL** | Pressure-to-load slope |

Signal Chain names a map the definition lacks and links to Setup. Where the definition has no KFURL, type its value
beside that warning. Where it lists KFURL twice, assign one: until then PLSOL and VE are not judged and KFPBRK is not offered.

##### Log Headers

In **Setup** under Log Headers, the headers must match the column names in your ME7Logger CSV files:

| Parameter | Default Header | Description |
|-----------|---------------|-------------|
| RPM | `nmot` | Engine RPM |
| Throttle Plate Angle | `wdkba` | Throttle position (degrees) |
| Wastegate Duty Cycle | `ldtvm` | Total wastegate duty cycle (%) |
| Barometric Pressure | `pus_w` | Ambient barometric pressure (mbar) |
| Absolute Pressure | `pvdks_w` | Actual absolute manifold pressure (mbar) |
| Requested Pressure | `pssol_w` | ECU's requested manifold pressure (mbar) |
| Requested Load | `rlsol_w` | ECU's requested load (%) |
| Engine Load | `rl_w` | Actual measured engine load (%) |
| Actual Load | `rl` | Actual load (optional, alternative to rl_w) |

#### How It Works

Each map comes from its step page's own calculation, described in that page's section of this guide:
[KFMIOP](#kfmiop-loadfill-to-torque), [KFMIRL](#kfmirl-torque-request-to-loadfill-request), [VE Model](#ve-model) and
[LDRPID](#ldrpid-feed-forward-pid). A KFMIOP row whose new torque the map cannot store stays as the BIN has it and is named.

#### Usage

1. Open **Signal Chain** under **Boost**
2. Import the logs or pick them with **Change logs**. The logs bar counts the WOT rows and their rpm range. Each step reads
   its own page's choice of logs; where it differs, the step says which
3. MAP Tolerance, KFLDIMX Overhead and Min Throttle Angle are on **Setup**, under **Signal Chain Parameters**
4. In the write band, tick the steps to write and press **Write**. The confirmation names every map and carries the
   warnings of the pages. All of it goes into the draft in one write, or nothing does
5. Preview the draft on **Simulate**, which shows the predicted boost and load against their targets. **Simulator inputs**
   counts what it read from each BIN, and **Show list** names each map or constant with its address, or the default used in
   its place, or that it is not modelled. A figure marked **default** rests on such a default in one of the two BINs.
   Where a run stays over the KFDLULS overboost limit long enough, the pull chart marks those steps and says from which
   speed the cut starts; the run does not react to it. The intake cam angle is read under the column named on
   **Setup → Log Headers**

   **Calibration diff** shows all maps that changed between the two files. **Checks over 60 conditions** runs the
   candidate at the reference intake temperature and at 0, −15 and 45 °C, at the reference pressure and at 850 and
   1040 mbar, in each of the five offered gears. Select a check to open its worst case on the relevant tab. Select it
   again to restore your previous view. The diamond marks a case outside the logged conditions. Writes and exports
   are available regardless of the check results.

   **Torque monitor** checks the candidate's torque margin across the pedal range using the BIN. With logs it also
   checks the load and ignition the simulated pulls reach. Without logs it still checks the steady-pedal margin.
   The candidate trace carries a band for each signal the past-revision check measured. **Beyond the logs** shades
   the engine speeds where a model used inputs outside its recorded coverage.

   The public 551M example on an Apple M3 Ultra Mac Studio took 5.39 s for the 60 cases once fitted and 5.49 s
   including fit, each the median of five runs.

   <img src="/documentation/images/workflow/me7-simulate.png" alt="ME7 Simulate showing 60 conditions with the I-term case open and measured error bands below">

   The run takes from the car's logs:

   | What | From the logs | Without them |
   |------|---------------|--------------|
   | Wastegate | The boost this revision's pulls held at each engine speed and duty; past the duties logged, a straight line carries on | A straight line over duty |
   | Intake temperature | **IAT (°C)** is the start of the pull, and it climbs as in your logged pulls (four or more) | It stays at **IAT (°C)** |
   | Knock | The retard your pulls expect at each point comes off the torque | No retard |
   | Exhaust temperature | KFLBTS switches on the logged `tabgm_w` | An estimate from load and speed |

   **Show list** names what fell back to the right-hand column

   Under the title, **ECU** and **Engine** score each half of the simulator on its own over the same past revisions.
   **ECU** runs each revision's BIN on what its logged sensors read, and compares what the functions ask for with what
   the log says the ECU asked for. **Engine** gives the engine model, fitted on earlier revisions, what the ECU
   commanded, and compares what the engine did. Each figure is the error of the median pull; a signal the logs do not
   carry has none. A large **ECU** figure means the BIN is not the one the log was taken on, or that a function behind
   that signal is not modelled.

   **Open this run in the Plotter** puts the simulated base and candidate beside the car's logged pulls. Their channels
   carry the names your log files use, so the panes, **Channels** and the virtual dyno read them as they read a log.
   Each side has a tick under **Simulated run**. The run is not saved with the car: open **Plotter** again from the
   sidebar and it is gone.

   <img src="/documentation/images/workflow/me7-simulate-plotter.png" alt="ME7 Plotter showing a logged pull with the simulated base and candidate pulls in power, boost and ignition panes">
6. Flash, log again, and work on the next link

**Collect WOT logs** with `nmot`, `wdkba`, `ldtvm`, `pus_w`, `pvdks_w`, `pssol_w`, `rlsol_w` and `rl_w`, across the full
rpm range.

`mxt-cli optimize` and the MCP tool `mxt_optimize` run the same analysis headless.

#### Sensor Voltage Saturation Detection

All ME7 analog sensors output 0–5 V. When a tuned engine pushes a sensor beyond its measurement range, the voltage clips at or near 5 V and the ECU cannot measure the real value. Signal Chain detects this automatically — because garbage in, garbage out, and now the tool tells you about the garbage.

##### Detected Sensors

| Sensor | Log Signal | What Saturates | Stock Max | Upgrade Path |
|--------|-----------|----------------|-----------|--------------|
| **MAF (HFM5)** | `uhfm_w` | Airflow exceeds MLHFM top voltage bin | ~4.96 V (~370 g/s) | Rescale MLHFM for larger MAF housing (e.g., 80mm → 85mm) |
| **MAP (3-bar)** | `pvdks_w` | Boost pressure exceeds sensor ceiling | ~2550 mbar | Upgrade to 4-bar MAP sensor, update KFVPDKSD/KFVPDKSE |
| **MAP (4-bar)** | `pvdks_w` | Boost pressure exceeds sensor ceiling | ~3500 mbar | Upgrade to 5-bar MAP sensor, update KFVPDKSD/KFVPDKSE |
| **MAP (5-bar)** | `pvdks_w` | Boost pressure exceeds sensor ceiling | ~4500 mbar | 6-bar or dual-sensor setup |

##### How It Works

1. **MAF Voltage Clipping:** If `uhfm_w` is logged, the analysis checks whether ≥10% of WOT samples are at or above 4.8 V. When saturated, `mshfm_w` (airflow in g/s) plateaus — any airflow beyond the top MLHFM bin is invisible. This means all downstream calculations (load, fueling, VE model corrections) at high-RPM/high-load are based on incorrect airflow readings.

2. **MAP Sensor Type Auto-Detection:** The analysis classifies the installed MAP sensor type (3-bar, 4-bar, 5-bar, etc.) from the observed maximum `pvdks_w` pressure, then checks whether samples are plateauing near that sensor's ceiling.

3. **Data Reliability Warning:** When any sensor is saturated, the analysis marks solver suggestions at affected operating points as potentially unreliable, and Signal Chain warns that the sensor was at its limit.

##### Recommended Logging

For optimal sensor saturation detection, include `uhfm_w` (MAF voltage) in your ME7Logger configuration alongside the channels above. The MAP sensor saturation is detected from `pvdks_w` which is already a required channel.

---

### PLSOL - Pressure to Load Conversion

PLSOL is your reality-check calculator. It answers the question every tuner eventually asks: "how much boost do I actually need to hit X% load?" — and, by extension, "can my hardware even do that?"

The model is deliberately simple. The *only* parameter that affects load is pressure. Barometric pressure, intake air temperature, and the pressure-to-load conversion factor (KFURL) are all treated as constants. This means the model says 16 psi is 16 psi no matter what turbo produces it — a K03 making 16 psi and a GT35R making 16 psi produce the same load at the same RPM.

The chart shows `pssol`, the manifold pressure ME7 asks for. Under boost with the throttle open, the boost controller's target `plsol` is the same pressure, because KFVPDKSD/E is about 100% there.

Despite the simplicity, this model is remarkably consistent with real-world results. The reason it works is that ME7 *itself* uses this simplified model — so even if the physics are more complex, the ECU's behavior follows this math.

You can edit barometric pressure, intake air temperature, and the pressure-to-load conversion to see how ME7 would respond to these parameters changing in the real world.

Note that for 2.7L of displacement to approach 900 horsepower, the pressure required is approaching 3 bar (45 psi) relative and 4 bar (60 psi) absolute. At that point you've left "calibration" and entered "engineering project."

#### Log Overlay & KFURL Auto-Fill

**Boost Request** (pills **Request**, **Airflow**, and **Horsepower**) plots your calibration's `LDRXN` (and `LDRXNZK`, when defined) request curve over RPM in **psi over ambient** or **mbar** against full-throttle (`wdkba > 90 %`) log points from the revision's logs, with a **By load** view for the classic load-to-pressure curve. Its logs bar names the logs it read, and **Change logs** picks others.

When WOT log data is loaded, MxT uses `KfurlSolver.solveFromActuals()` to back-solve an optimal KFURL value from the logged load, pressure, and barometric data. This auto-fills the KFURL field so you don't have to guess. If sufficient per-RPM data exists, the solver also reports per-RPM KFURL variation (typical range: 0.105–0.142 %/hPa) — useful for diagnosing whether your VE model needs a flat correction or an RPM-dependent one.

<img src="/documentation/images/plsol.png" alt="PLSOL, Load: requested pressure over load with the logged WOT points" width="800">

#### Writing the boost request

Under the chart, **Boost Request** writes the request itself. Type or paste either row, engine speed across:

- **Boost** (over the ambient pressure on the page, in the unit of the toggle) becomes `LDRXN` load with the
  relation above, at the page's ambient pressure and intake temperature and the file's `KFURL` and `KFPRG` (your
  own KFURL once you type one).
- **LDRXN · % load** is stored as typed.

`LDRXNZK`, the load allowed under continuous knock, moves only at its engine speeds where `LDRXN` changes: it
becomes 15 % below a raised `LDRXN`, and below a lowered one it takes the smaller of that and the file's value, so
asking for less never raises it. A value typed in **Under knock** stays as typed. The rows marked **In Rev. n** are what the file holds, and
**Most logged** is the highest boost any full-load sample reached near that engine speed.

The **boost ceiling** `KFLDHBN` is a pressure ratio over engine speed and intake temperature: ratio times ambient
pressure is the highest boost allowed. It starts from the file. MxT has no compressor maps and does not suggest
a turbo's limit line. A request above the ceiling says so before the write.

The band writes every changed map to the draft in one batch. A load past the end of `KFMIOP`'s load axis
(191 % on a stock M-box file; a rescaled definition takes more) or past what the map stores is refused with that
number, never clamped.

#### PLSOL -> Airflow (Pressure to Airflow)

The **Airflow** pill estimates mass airflow (`g/s`) across `LDRXN`'s RPM axis (or across relative load in **By load**) from engine displacement and RPM, overlaid with logged full-throttle airflow. This tells you whether your MAF housing can support the load you're requesting — because if the MAF can't measure the airflow, the ECU can't control it.

<img src="/documentation/images/plsol_airflow.png" alt="PLSOL, Airflow: estimated airflow over load for a 2.7 L engine" width="800">

#### PLSOL -> Power (Pressure to Horsepower)

The **Horsepower** pill estimates brake horsepower (`bhp`) from airflow across RPM (or relative load).

<img src="/documentation/images/plsol_power.png" alt="PLSOL, Power: estimated horsepower over load for a 2.7 L engine" width="800">

---

### KFVPDKSD (Throttle Transition)

In a turbocharged ME7 application, the throttle isn't just an on/off switch — it's one half of a pressure control system. The ECU coordinates the throttle body valve and the turbo wastegate (N75 valve) to hit the requested manifold pressure. KFVPDKSD defines where the handoff happens.

Here's the logic: at any given RPM, the ECU checks whether the desired boost pressure can be achieved by the turbo. If it *can't* (low RPM, turbo hasn't spooled yet), the throttle opens to 100% to minimize restriction — get out of the turbo's way and let it spool. If it *can* (mid-to-high RPM, turbo is producing boost), the throttle closes to the choke angle defined in WDKUGDN, and the wastegate takes over pressure control.

The Z-axis of KFVPDKSD is a pressure ratio — effectively the transition zone in the last ~5% between atmospheric pressure (<1) and positive boost (>1). It marks where the pressure crosses from sub-atmospheric (~0.95) to super-atmospheric (~1.0+). In the region where the turbo can produce boost but hasn't reached the wastegate cracking pressure (the N75 is unresponsive), the throttle is used to keep boost under control at the requested limit.

<img src="/documentation/images/kfvpdksd.png" alt="KFVPDKSD, Boost Chart: the maximum boost reached at each RPM" width="800">

#### Algorithm

ME7 has two of these maps. `KFVPDKSE` is the steady map, the one used in ordinary driving. `KFVPDKSD` is the dynamic map, used on a quick change of the request. MxT calculates each for its job:

* **KFVPDKSE** from the boost held at each RPM at full throttle: the mean of the highest 5 % of `pvdks_w / pus_w` above 80 ° plate.
* **KFVPDKSD** from the boost that is there within a window after it is asked for, 0.5 s as opened. A **tip-in** starts where `pssol_w` passes `pvdks_w` from below; the ratio is read one window later, at full or part throttle. A row needs two tip-ins (their median is used), a row without them between two measured rows is filled by RPM, and one below or above the measured rows takes the steady value. It never lets go later than the steady map.

A tip-in is not counted if the log ends or has a gap of 1 s or more inside the window, if the request falls below its starting value (a lift), or if it never rises 100 hPa above the boost (cruise). With **Base-spring only** ticked, one that reads a row above 5 % duty is not counted either. Tip-ins never run from one log into the next.

At the lowest RPM row neither calculated map reaches `PSPVDKUG` (the start functions are disturbed otherwise). `CWLDRPLS` can switch the dynamic map off: MxT says so beside `KFVPDKSD` when it is not 0.

MED9 has a single map, so it shows the held boost only.

#### Usage

You need a large set of logs — the more operating conditions covered, the more accurate the transition map. One revision's logs usually hold tip-ins on only part of the RPM range.

Required Logged Parameters:

* RPM - 'nmot'
* Throttle plate angle - 'wdkba'
* Barometric Pressure - 'pus_w'
* Absolute Pressure - 'pvdks_w'
* Requested Pressure - 'pssol_w' (for the tip-ins; logs without it feed the steady map only)

In MxT (**Throttle Handoff**):

* Import full-throttle logs into the revision. Logs of any wastegate duty calculate at once. **Base-spring only (WGDC ≤ 5%)** leaves out the rows above 5 % duty; it is off unless you tick it.
* **Boost Chart** plots **Holds**, the boost held at each RPM, and **Within 0.5 s**, the boost that is there within the window. Type another window (0.1 to 3.0 s) to see what it moves; a write keeps it with the revision. An RPM the logs never reached at full throttle is a gap in the line, not 0 psi.
* The **KFVPDKSD** and **KFVPDKSE** pills show each file's table beside the editable, paste-able calculated one with changed cells ringed. A definition with `KFVPDKSD` only gets the dynamic calculation. When `PSPVDKUG` is absent from the definition, enter a custom `PSPVDKUG` ratio (`0 < v < 1.0`) or leave it blank to keep the Funktionsrahmen `0.95` default. The value is kept with the car.
* Any out-of-range ratio axis or unencodable cell value is refused in the pinned write band before the Write button. **Write 2 maps** writes both maps and their shared ratio axis to the draft in one batch; when only one map changes, the button names it.

<img src="/documentation/images/kfvpdksd_table.png" alt="KFVPDKSD Table: the current map beside the suggested one" width="800">

---

### LDRPID (Feed-Forward PID)

The stock ME7 boost controller is a PID loop that fights the wastegate. It works, but it's reactive — it waits for boost error and then corrects. A feed-forward (pre-control) factor tells the PID *approximately* what duty cycle to start with at each RPM and boost level, so the PID only has to handle small corrections instead of doing all the work from scratch. The result is faster spool, less overshoot, and more consistent boost curves.

This is one of the highest-value calibrations you can do. Highly recommended for any setup — stock or modified.

The linearization process is tedious to do by hand — you need WOT pulls at various fixed duty cycles, manual duty cycle vs. boost pressure plotting, and careful interpolation. MxT automates most of this. You provide the logs; it provides the linearization table.

Read [Actual pre-control in LDRPID](http://nefariousmotorsports.com/forum/index.php?topic=12352.0title=)

<img src="/documentation/images/ldrpid.png" alt="Boost Control, Linearization: measured boost over duty, KFLDRL and KFLDIMX" width="800">

#### Algorithm

The algorithm is mostly based on [elRey's algorithm](http://nefariousmotorsports.com/forum/index.php?;topic=517.0) from the Nefarious Motorsports forums — one of the best-documented boost control linearization methods for ME7. Instead of building the table by hand from a handful of points, MxT fits a straight line between the lowest and highest logged duties of each RPM row with at least two rising duty columns; rows without two duties keep the file's cells. Outside a row's logged duty span, boost is not extrapolated: **Non-Linear Boost** and **Linear Boost** stay empty with no chart line, **KFLDRL** passes the controller duty straight through (`out = in`, joining the line at both ends without falling), and **KFLDIMX** keeps the file's value read at the new pressure breakpoint below the line (capped at the line's start, with I-limit corrections taken off the line only) and holds the line's end above it. When the logs start above the file's first breakpoint, the new **KFLDIMX** pressure axis fixes its anchors at the last file breakpoint up to which every row still holds its first value, the lowest and highest logged boost, and the file's highest boost request, then places each remaining column where the rows (kept or computed) differ most from linear interpolation over the breakpoints chosen so far.

#### Usage

Log the following parameters:
* RPM — nmot
* Actual Absolute Manifold Pressure — pvdks_w
* Barometric Pressure — pus_w
* Throttle Plate Angle — wdkba
* Wastegate Duty Cycle — ldtvm
* Selected Gear — gangi
* Requested Boost — plsol (for the request on the chart, tracking and the gains)
* Intake Air Temperature — tans (optional, for **At 20 °C** and `LDIATA` offset)

Boost Control has three views on ME7: **Linearization**, **PID gains**, and **Faults**.

**Linearization** puts the measured boost-over-duty chart (with **Non-Linear Boost**, where cells outside a row's logged span stay empty and typing a value into an empty cell extends the line to that duty, and **Linear Boost** derived from it) together with the proposed **KFLDRL** and **KFLDIMX** beside the tables in the file. For feed-forward pre-control, the proposed **KFLDRL** uses the duty of pulls on target and steps it away from the target within the logged range. For a file that defines the axis twice, the axis choice is in the write band.

Open **Options** in the header to configure:
* **At 20 °C** (on by default): corrects boost above ambient using logged `tans` before rows are pooled. If no log has `tans`, rows are used as logged; if only some have it, rows without it are left out and counted.
* **KFLDIMX from steady duty** (off by default, for a car that runs the Bosch PID): takes `KFLDIMX` from the duty your logs held within 50 mbar of the boost request, adds the configured overhead (default 8 %), subtracts the ECU's additive I-limit offsets (`KFLDIOPU` altitude correction and `LDIATA` intake air temperature correction, or logged I-limit channels when present), and checks whether the `KFLDIMX` pressure axis reaches the file's boost request. **Invert through KFLDRL** takes that duty back through the file's `KFLDRL`.
* Log filter thresholds (minimum throttle angle, minimum RPM, minimum sample count).

**Fixed-duty run** (opt-in tick in the write band, off by default): leave it unticked to calculate and write your linearization directly from existing logs. Tick it when you want MxT to guide a fixed-duty sweep starting from the 0 % baseline. Each step advances by at most 10 percentage points and stops within 10 points of older logged duties or at 50 %. A run flattens `KFLDRL` at the chosen duty and, above 0 %, can raise `KFDLULS` to leave 150 hPa above predicted boost relative to the request. Review the overboost cut in the band; if boost exceeds the request, throttle closure can remove rows from the full-throttle measurement. Use **Use these logs** to finish from the selected logs at any time: the finishing write writes the calculated boost maps and restores protection in one atomic draft batch, computing `KFDLULS` from measured base boost and restoring original cells outside the logged range. Clear LDR adaptation after the sweep.

Untick any map in the write band to leave it as it is; only changed maps are written.

**Faults** groups the ME7 charge-pressure underboost fault maps (`NDLDRAPU` minimum RPM for checking the fault, `TDLDRA` fault delay timer, `EDLDRP` deviation threshold, and `SDLDRL` duty threshold) alongside a **Time to boost** chart against `TDLDRA`. Raising `NDLDRAPU` narrows the underboost fault and also raises the minimum RPM gate on overboost-fault healing (detection is not gated). Note that `TDLDRA2` is the pre-throttle pressure-ratio fault delay (`B_mxldra`), not the boost-deviation fault timer.

<img src="/documentation/images/ldrpid_faults.png" alt="Boost Control, Faults: KFDLULS, LDORXN and ME7 charge-pressure fault maps" width="800">

**PID gains** shows the boost-over-RPM chart with the signed tracking error strip directly underneath, plus all dynamic gain maps at once (**LDRQ0DY**, **LDRQ1DY**, and **KFLDRQ2**) and (opt-in) steady-state gains **LDRQ0S** and **LDRQ1ST**. When logged rows sit at the ECU's effective I-limit in the controller domain, the metrics strip reports the **at I-limit** count and the optimizer refuses to raise I-gain into windup.

<img src="/documentation/images/ldrpid_pid_gains.png" alt="Boost Control, PID gains: boost tracking over RPM with error strip and all dynamic gain maps" width="800">

1-D maps are plotted as curves over RPM alongside their tables. Every cell in every gain map is typeable; hand edits turn amber with a per-map count and **Reset** restores the suggestion. Unmoved maps stay out of writes.

- With a **0 % baseline** run in the sweep, **LDRQ0DY** is `100 % / emax` (`emax` = mean full-load requested boost minus mean 0 %-duty base boost over the shared rpm rows, in % per 100 hPa). **KFLDRQ2** is capped at `0` below 2500 rpm and outside 100–500 hPa of deviation, and at `0.6 × LDRQ0DY` otherwise. Suggestions only lower a cell (`min(file, calculated)`); cells already lower or zero are left unchanged.
- Without a 0 % baseline, **LDRQ0DY** shows **No 0 % baseline** with **Open Linearization**, and **KFLDRQ2** keeps the log-based optimizer suggestion.
- **LDRQ1DY** is fitted from RPM load steps in your logs: it lowers cells where boost overshoots after a load step, raises cells where boost arrives slowly while controller-domain duty stays below the effective I-limit, and holds cells unchanged when pinned on the I-limit or when the logs contain no load steps (tagged **No load steps**).
- **Steady-state gains** (tick in the write band, available when a 0 % baseline exists and the definition carries `LDRQ0S`, `LDRQ1ST`, and `UMDYLDR`, and not blocked by a fixed-duty run) runs the Ziegler-Nichols oscillation test: it writes `LDRQ1ST = 0`, `LDRQ0S` to the gain you enter, and `UMDYLDR` to its largest encodable value in one atomic draft batch.
- With logs of the oscillation run selected, MxT looks for a sustained sinusoidal oscillation (at least 3 complete cycles, at least 6 samples per period, period CV ≤ 15 % and max deviation ≤ 20 %, and per-cycle amplitude at least 3× the logged signal step). If found, it suggests `LDRQ0S = 0.4 × Kkrit` and `LDRQ1ST = 0.5 × Kkrit × 0.05 s / Tkrit` across every rpm cell (`Kkrit` is read from the run revision's own BIN). If not clearly periodic, it warns **No clear oscillation in these logs** and offers another run with a higher gain.
- Any write that leaves an oscillation run (from **PID gains** or **Linearization**) restores `UMDYLDR` to the base revision's value and sets `LDRQ0S` / `LDRQ1ST` to the oscillation result (when ticked and present) or back to the base revision's values. Logs driven on an oscillation run never feed `KFLDRL`, `KFLDIMX`, or dynamic gain suggestions.

One practical tip: at RPM ranges where the turbo can't produce enough boost to crack the wastegates, request 95% duty cycle. There's no reason to be conservative when you're below the wastegate cracking pressure — you want the turbo spooling as hard as possible.

---

<a id="load-and-boost-in-cold-air"></a>

### Intake Temp

Cold air is denser. The turbo spools faster and the same boost puts more air in the cylinders. A file that lowers the
load request in the cold (KFTARX below 1) asks for less boost just when the turbo makes more, and the ECU then closes
the throttle to hold the request. You see it in a log as `pssol_w` well below `pvdks_w` with `wdkba` falling at full pedal.

**Intake Temp** works like LDRPID: load the logs, look at the load they made, set the load to ask for, check the maps that
follow and write them one by one.

<img src="/documentation/images/me7_intake_temp.png" alt="Intake Temp, Load view: the logged load on the left and the load to ask for on the right, by RPM and intake air temperature" width="800">

#### Algorithm

The page holds the boost the file asks for at 20 °C (68 °F) and lets the denser air add the load that comes with it. That
stops at the first limit an engine speed reaches, and the **Limits** view names it for every cold cell:

| Limit | The load goes no higher than |
|---|---|
| same boost | what the 20 °C boost request fills; boost never goes above it |
| peak load | the highest load in LDRXN, or the **Peak load** you enter. Lower it to protect the gearbox or rods |
| knock | LDRXN (KFTARX 1.0), where 10 % or more of the cold full-pedal samples have 3° or more of retard |
| injectors | 85 % injector duty, from the logged injection time |
| airflow meter | the end of MLHFM |
| KFMIRL | the most KFMIRL can ask for |
| KFLDHBN | the compressor pressure ratio the file allows at that temperature |

These limits hold back what cold air adds, not the tune itself: no cold cell goes below the load the file asks for at
20 °C, and a note says where that load is past a limit already. The 20 °C cells, warmer ones and engine speeds below
2000 rpm stay unless you change them.

The maps that follow, each with its own view of what is in the file beside what is proposed, and why:

- **KFTARX** for the load request.
- **LDIATA** lowers the boost controller's integrator limit by the extra boost the same duty makes in dense air.
- **KFLDRL**, only where a row holds one duty whatever the controller asks and cold logs ran over the request. Below 30 %
  demand the wastegate may then open; from 30 % on, spool stays as it was.
- **FWFTBRTA**, only when the logs of one tune span 15 °C or more and the load at the same boost is off by more than twice
  its standard error over at least five logs. It moves the cold side only, by 3 % at most each time and never further than
  3 % from the ECU's standard curve.

<img src="/documentation/images/me7_intake_temp_kftarx.png" alt="Intake Temp KFTARX panel showing the original and calculated factors side by side" width="800">

#### Usage

1. Import full-pedal logs from cold and mild days on the car. Keep the logs of different tunes on their own revisions.
   Log `nmot`, `rl_w`, `tans`, `tmot`, `pvdks_w`, `pssol_w`, `pus_w`, `ldtvm`, `wped_w`, `wdkba`, `ti_b1` and
   `dwkrz_0` to `dwkrz_5`. Without logs the page uses the ECU's own model and cannot check knock or injectors. With logs
   it names the engine speeds that have too few cold samples with `dwkrz` to check.
2. Check the **Boost against intake temperature** chart at the top of the page (in **psi** or **mbar** over ambient)
   comparing logged full-pedal boost against the theoretical $\sqrt{T_{\text{ref}}/T}$ density curve.
3. If the drivetrain cannot take LDRXN's own peak at every engine speed, open **Options** and enter a **Peak load**. The
   header always shows the one in use.
4. On **Load**, compare **Logged load** with **Load to ask for (editable)**, or switch to **Limits** to inspect what
   holds each cold cell. Type a load into any cell to pin it. Pinned cells appear in amber and the table counts them as
   **by hand**. The map panels follow the new loads. **Reset** clears the pins and restores the proposal.
5. Scroll through the four separate map panels (**KFTARX**, **LDIATA**, **FWFTBRTA**, **KFLDRL**). Each panel shows the
   file's original table beside its editable calculated table and keeps its own write band. Ringed cells differ from
   the file. Cells you edit or paste over are amber and included in the **by hand** count. **Reset** restores that table's
   calculated values. If **FWFTBRTA** has changed cells, write **FWFTBRTA** first so **KFTARX** recalculates against it; then
   write each remaining map panel you want to apply to the active draft revision.
6. Open **Simulate** and select the **Throttle** check to see where the throttle closes. Set **IAT (°C)**, barometer
   and gear to inspect another condition.
7. Flash it, log the first cold pulls and check knock before a hard one.

<img src="/documentation/images/me7_intake_temp_limits.png" alt="Intake Temp, Limits view: load and boost at 20 °C, in the coldest air now and as proposed, with the limit of each cell" width="800">

KFTARX's engine speeds must be the ones the ECU uses. The 2017 551M XDFs, `8D0907551M-20190711-kfldhbn16.xdf` and the 2019
KP point KFTARX, KFLDHBN and 18 other maps at another map's axis. MxT reads and writes them on the ECU's own one. A
definition that points KFTARX anywhere else gets no proposal.

---

## Engine Speed

Both pages show what the file holds and write only the constants you change, in one batch, to the draft. A constant your
definition does not have is named on the page and on **Setup**, and the rest stays available. No log is needed.

### Rev Limit

<img src="/documentation/images/me7-settings/rev-limit.png" alt="Rev Limit: the limit, how it cuts and the overspeed fault beside launch control, with the write band naming the constants that change" width="800">

| Row | Constants | What it does |
|---|---|---|
| Rev limit | `NMAX`, `NMAXOG` | Both are set to the speed you type, unless launch control is on |
| Cut by | `KFTSRL`, `FTOMN` | **Torque** is the ECU's own limiter. **Ignition** removes the dwell at the limit |
| Fuel cut above the limit | `DNMAXH` | Where the limiter takes away all the cylinders |
| Overspeed fault at | `NMAXF` | The speed stored as an over-rev fault. A limit within 300 rpm of it moves it up |

**Launch control** is two limits and a speed. Below **Released above** (`VNMX`), 1.25 km/h when you switch it on, the
engine is held at **Launch at** (`NMAX`). That holds for any standstill, in gear or not. Above that speed the rev limit
(`NMAXOG`) applies. Switching it on also sets the timer (`TNMXH`) to the longest it can hold, the re-arm time
(`ITNMXH`) to 0 and the coolant threshold (`TMOTNMX`) to its lowest, so it works on a cold engine. The timer counts
while you are moving and above the launch speed: after 10:55 of that, the limit ramps down to the launch speed and
stays there until the revs drop below it. Switching launch control off makes the two limits equal again and leaves the
rest as it is. A definition without `NMAXOG` cannot have launch control.

**Cut by Ignition** moves the last two engine speeds of the dwell map `KFTSRL` to 40 rpm below the limit and to the
limit. The row below the limit gets the dwell the map had at that speed, the row at the limit gets none, and the minimum
dwell `FTOMN` is set to 0. The torque limiter stays 100 rpm higher as a backstop. You can type any cell of the map, and
a cut you have already written is undone by choosing **Torque**: the map and `FTOMN` come back from the newest earlier
revision that had dwell there.

<img src="/documentation/images/me7-settings/rev-limit-ignition.png" alt="Rev Limit with Cut by Ignition: the dwell map with a row without dwell at the limit and the warning beside the write" width="800">

> **Unburnt fuel reaches the exhaust** while the ignition cut holds the engine. That is hard on catalysts and turbos.
>
> The ECU looks dwell up in `KFTSRL` and keeps a zero through its corrections; only the floor `FTOMN` would lift it,
> which is why both are zero. It does not look there on overrun or in some throttle and load faults, and other paths to
> the coil exist. That no spark follows has been reported for the M-box and has not been checked on a car with this tool.
> Later coil drivers may behave differently. There is no anti-lag and no no-lift shift.

### Idle

<img src="/documentation/images/me7-settings/idle.png" alt="Idle: the out-of-gear and in-gear idle speeds by coolant temperature in one table" width="800">

`NLLM` is the idle speed out of gear and `NFSM` in gear, by coolant temperature. **Raise both by** adds the same rpm to
every cell you have not typed. The temperature axis is shared with other maps and is never edited. The second set of
curves (`NLL2M`, `NFS2M`), which the ECU takes under a diagnostic condition, is left as it is.

With a WinOLS CSV and no XDF, `NLLM` and `NFSM` are withheld and named as not found with the reason, because the export does not carry the offset for their temperature axis; attach an XDF or KP alongside the CSV to provide it. Scalar temperature values (such as `TMOTNMX` on **Rev Limit**) derive their offset from the export's min/max columns.

---

## Drivetrain

The three Drivetrain pages read what the file holds and write only the constants or curves you change, in one batch, to
the draft. A constant missing from your definition is named on the page and on **Setup** while the rest stays usable.
Only **Wheels & Gears** reads logs.

### Speed Limit

<img src="/documentation/images/drivetrain/speed-limit.png" alt="Speed Limit: Speed limiter switch and Limit field in km/h with the write band showing VMAXNB" width="800">

`VMAXNB` is the normal road-speed limiter. Switching **Speed limiter** off hides **Limit** and writes the highest
encodable value (`VMAXNB` at its maximum count); only that maximum count reads **Off**, and any lower value reads
**On**. Thermal and ride-height speed limits (`VMAXTM`, `VMAXTOL`, `VMAXNIV`, `VMAXPNG`) are left alone.

### Wheels & Gears

<img src="/documentation/images/drivetrain/wheels-gears.png" alt="Wheels & Gears: tyre sizes, rolling circumference, speed pulses per metre and road-speed source beside the six gear-detection threshold bands" width="800">

**Wheels** scales `AIMVM` (speed pulses per metre) by the ratio of the rolling circumference the file was calibrated for
(**File is set for**) to the tyre **On the car**. Because the file does not record a tyre size, MxT stores the size you
enter with the car, keyed by the file's stored `AIMVM` value, and promotes the fitted size after a matching `AIMVM`
write. **Road speed** reads `CWGGVFZG` (read-only): when the ECU takes road speed over CAN from the cluster or ABS, the
page shows `CAN · AIMVM has no effect`.

**Gear detection** calibrates the twelve manual-gearbox `rpm / (km/h)` thresholds (`NVQUOT1O`/`1U` through
`NVQUOT6O`/`6U`). Steady-state rows are taken from the car's ME7 logs (`vfzg_w`, `vfil_w`, or `vfzg` against engine
speed, ignoring `gangi` because it depends on these bands) and scaled on pulse-speed cars when `AIMVM` differs between a
log's revision and the planned write. When any detected gear sits outside its file band, adjacent logged pairs are set
around their geometric mean with ±3 % overlap, and the outer edges (`NVQUOT1O`, `NVQUOT6U`) extend only when crossed.
You can type any threshold directly and use **Reset** to return to the calculated bands. Only the `20170411` M-box XDF
includes `NVQUOT1O`–`NVQUOT6U`; definitions without them show **Open Setup** on the Gears panel while leaving **Wheels**
usable.

### Traction

<img src="/documentation/images/drivetrain/traction.png" alt="Traction with On, Ignition only and Off available, Ignition only selected, and CWMSRCAN and KLDMASRL in the write band" width="800">

| Control | Constants | What it does |
|---|---|---|
| Traction control (ASR) | `CWMSRCAN` bit 2, `KLDMASRL`, `NASNOTKL` | **Ignition only** sets bit 2 and tops `KLDMASRL` to take out the ASR throttle path. **Off** also raises every `NASNOTKL` cell to the definition maximum. |
| Engine drag control (MSR) | `CWMSRCAN` bit 0 | Switching **Off** sets bit 0 to disable MSR. Bit 1 and unrelated codeword bits keep their values. |
| Left-foot braking | `NWPMBBR`, `VWPMBBR` | Switching **On** tops the engine-speed and road-speed brake-override thresholds so throttle stays available while braking (effect depends on the ECU's `SY_PBRPW` configuration). |

Below the `NASNOTKL` stall-guard threshold, the ECU suppresses ASR and gearbox torque-reduction requests through both
ignition and charge, including gearbox protection. Before writing **Off**, the band warns that an automatic gearbox
loses shift torque reduction. Bosch's function text specifies a ceiling of 2550 rpm for this threshold and gives no
reason for the limit. **Off** deliberately uses the active definition's maximum, 10200 rpm on the public 551M XDFs.
A file reads as **Off** when every `NASNOTKL` cell is at that maximum.

Going back to **Ignition only** restores `NASNOTKL` and keeps `KLDMASRL` topped. **On** also clears bit 2 and restores
`KLDMASRL` if it was topped. The page takes each curve from its newest compatible earlier revision with an untopped
curve. If it finds none, enter every cell by hand within the definition's range before writing. Switching left-foot
braking off also restores its topped thresholds from earlier revisions or lets you enter them by hand.

---

*MxT is free software. It comes with no warranty. If you send 25 psi into a motor that can handle 15 psi because you didn't read the output, that's between you and your engine builder.*
