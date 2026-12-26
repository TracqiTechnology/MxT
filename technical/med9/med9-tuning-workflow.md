# MED9 Tuning Workflow

> **Status:** Alpha. MED9 is badged ALPHA in the app (`EcuPlatform.MED9`). Verify every output against your own reference before you write it.
> **Scope:** Bosch MED9.1 on the VW/Audi EA113 2.0 TFSI (Golf V GTI, A3 2.0T, Leon FR and related). The bundled profile is *VW Golf V GTI 2.0 TFSI — MED9.1* (AXX/BWA, K03).
> **Source of truth:** the MxT code. `CalibrationTab`, `ToolsTab` and `EcuPlatform` decide what MED9 shows; where this guide and the code disagree, the code is right and this guide is the bug.
> **Related:** [README](../../README.md#how-med9-works-direct-injection-me7) for the platform background, the [ME7](../../documentation/me7-calibration-guide.md) and [MED17](../../documentation/med17-calibration-guide.md) calibration guides for the tools MED9 shares with them, and [A2L → ECU Pipeline](../a2l-ecu-pipeline.md).

---

## What MxT does on MED9

MED9 follows ME7's torque-based structure and most of its map names, so MxT reuses the ME7 tools. Three things differ and decide what works: direct injection only (KRKATE instead of KRKTE), a period-based MAF (MSHFMTPH instead of the voltage-based MLHFM) and a 2 MB big-endian binary (MPC562, PowerPC) that stores some maps with RPM and load swapped relative to ME7.

| Tab | On MED9 today |
|---|---|
| Fueling | Works. KRKATE calculator and injector scaling. The first sub-tab is still labelled "KRKTE". |
| Closed Loop | **Refused.** It says MLHFM correction is not available on MED9. Reads no logs, writes nothing. |
| Open Loop | **Refused**, same notice. Log import is still offered but produces no correction. |
| PLSOL | Works. |
| KFMIOP | Works. Handles the MED9 axis orientation. |
| KFMIRL | Runs, but the result is **unverified on MED9** (see below). |
| KFZWOP | Works. Its write is refused while KFMIOP's recalculated axes are still unwritten. |
| KFZW | Works, in multi-map mode when the profile supplies the switch maps. |
| KFVPDKLD | **Refused** for the bundled XDF's KFVPDKLD table. |
| Alpha-N | WDKUGDN is **not calculated** with the bundled XDF (its prerequisite maps are not in the file). MAF vs throttle model works. |
| VE Model | Fits KFURL from logs; only maps the definition has can be written. |
| LDRPID | Works. |

Dual Injection and Fuel Trim are MED17-only and do not appear. The Optimizer is a separate section of the car, not a calibration tab; see [Optimizer](#optimizer).

The labels on MED9: the KFVPDKSD tab reads **KFVPDKLD**, KFMIOP and KFMIRL keep their ME7 names, and Fueling's tooltip reads "KRKATE Calculator & Injector Scaling".

## Setting up a MED9 car

<img src="/documentation/images/med9/configuration_med9.png" alt="Setup on a MED9 car with the Golf V GTI profile applied" width="800">

MxT works per car. You start a car from its **stock BIN**; MxT keeps that file untouched, and every write goes to the car's draft revision (the write buttons read *Write … to R<n>*).

1. **New car.** Pick the stock BIN. MxT looks for a bundled profile's part number as ASCII text in the BIN (the MED9 profile lists `1K0907115` and `0261S02469`) and otherwise matches the table names in an XDF next to the BIN. File size is never used as evidence. If it cannot tell, you choose the ECU family yourself. A MED9 car is a 2 MB image; `example/med9/MED9_STOCK.bin` is 2,097,152 bytes.
2. **Definitions.** MED9 maps come from one of:
   - a TunerPro XDF (`XDF → Select XDF...`; the example is `example/med9/1K090711S.xdf`, 81 tables);
   - an **A2L** calibration file (the Setup card *A2L Calibration File (MED9)*), which lets you work without an XDF;
   - a WinOLS KP or CSV export (`WinOLS` menu).

   The **A2L → XDF Generator** (Tools, MED9 only) builds an XDF from the CHARACTERISTIC blocks of a MED9.1 A2L, with big-endian axes and no base offset.
3. **Profile.** The bundled MED9 profile fills the Setup map slots and the numeric settings. Load or save others from the `Profiles` menu.
4. **Setup.** MED9 offers 15 map slots: KRKTE (the profile key is `KRKATE`), KFMIOP, KFMIRL, KFZWOP, KFZW, KFVPDKSD, WDKUGDN, KFWDKMSN, KFLDRL, KFLDIMX, KFLDIOPU, KFWTBR and KFLDRQ0 to KFLDRQ2. There is no MLHFM, KFPBRK, KFPRG or KFFWTBR slot, because MED9.1 does not use those maps. With the example XDF, KFWDKMSN, KFLDIOPU, KFWTBR and KFLDRQ0 to KFLDRQ2 have no table to select.

   The profile also carries a `KFLDHBN` entry. MxT has no slot for it and ignores it.

Pick the definition for **every** slot yourself when the XDF holds several tables with different units for one map. Setup is also where the log column names are edited (see [Logs](#logs)).

### What the bundled profile sets

| Setting | Value |
|---|---|
| Engine | 1.984 dm³ total, 4 cylinders (the KRKATE screen divides by the cylinder count) |
| Fueling | injector 200 cc/min, gasoline 0.7 g/cc, stoichiometric AFR 14.7, air density 1.2929 |
| PLSOL | 1013 mbar, 20 °C, KFURL 0.1037, 6500 rpm |
| KFMIOP | MAP sensor limit 2300 mbar, boost limit 1800 mbar |
| Open Loop filters | throttle ≥ 80, rpm ≥ 2000, ≥ 75 ME7-log points, ≥ 150 wideband points, AFR ≤ 16 (unused on MED9) |
| KFZW switch maps | `KFZW_0_A`, `KFZW_1_A`, `KFZW_2_A` |

## Logs

MxT reads these log kinds for a MED9 car: **ME7Logger CSV**, **MxT Logger CSV** (header `; MxT Logger Export`) and **Zeitronix wideband CSV**. Formats are detected from the file content, not the extension. A VCDS export, a DS1 file or a file from another ECU is refused with a message that names what MxT found and what the car reads. There is no CCP parser.

Logs are imported **into a revision** (Logger section, or *Import logs into Rev. \<n\>…* on a tool's log bar). Boost Control, VE Model, Boost Request, Throttle Handoff and Intake Temp pool every revision whose measured WOT boost agrees with the revision on the car; other tools read the active revision. There is no per-tab "Load Log" button. A tool's bar shows how many logs and revisions it reads (plus any excluded revisions or missing channels) and opens *Change logs*, alongside *Reload* and *Open Logger*.

The profile names the columns MxT expects. They are ME7Logger names: RPM is `nmot_w` (not `nmot`) and injector time is `ti_w`. Edit them in Setup if your log differs.

| Tool | Columns it needs |
|---|---|
| Closed Loop (refused on MED9) | `TIME`, RPM, `fr_w`, `fra_w`, `uhfm_w`, `wdkba`, `B_lr`, `rl_w` |
| KFVPDKSD / KFVPDKLD | `TIME`, RPM, `wdkba`, `pus_w`, `pvdks_w` |
| PLSOL | `TIME`, `rl_w`, `pvdks_w`, `pus_w`, `wdkba` |
| LDRPID | `TIME`, RPM, `wdkba`, `ldtvm`, `pus_w`, `pvdks_w`, `gangi`; the boost setpoint is `plsol_w`, else `plsol` (never `pssol_w`) |
| Optimizer | `TIME`, RPM, `wdkba`, `ldtvm`, `pus_w`, `pvdks_w`, `pssol_w`, `rlsol_w`, `rl_w` |

`example/med9/logs/` holds three ME7Logger-format samples (closed loop, open loop, LDRPID). The LDRPID sample has no `pssol_w`, so it is not an Optimizer log.

## Fueling (KRKATE and injector scaling)

<img src="/documentation/images/med9/fueling_med9.png" alt="MED9 Fueling: the KRKATE calculator" width="800">

MED9 injects directly, so injection time is `te = rk_w × KRKATE + TVUB(ubat)`. KRKATE is a scalar in ms/% and plays the role of ME7's KRKTE. In the XDF it is *Conversion of Relative Fuel Mass into Effective Injection time (KRKATE)*, a 1×1 map.

**KRKATE view** (the calculator for KRKATE on MED9):

1. Inputs: injector size (cc/min), displacement (dm³, the engine total), number of cylinders, gasoline density, stoichiometric AFR, rail-pressure adjustment, and an *Injector Offset* slider of −25 % to +25 %. Air density is read-only (1.2929).
2. *Apply Engine Preset* offers EA855 EVO 2.5T, EA825 4.0T, 5.2 V10 FSI, EA113 1.8T and EA835 2.7T. There is **no EA113 2.0 TFSI preset**: the MED9 profile preloads 1.984 dm³ and 4 cylinders instead.
3. *Apply Fuel Preset* offers E0 (0.755 g/cc, AFR 14.7), E85 (0.78, 9.765), E100 (0.789, 9.0), Race Gas 100 and Race Gas 116 (leaded). *Ethanol Blend (E0–E100 slider)* interpolates between the E0 and E100 endpoints, and *Expert* edits those endpoints.
4. The pinned write band shows `In Rev. <n> <bin> → Calculated <calc> ms/% <change>` (or only the calculated side when the file value is unknown) and *Write KRKATE to Rev. <n>* writes the value to the KRKTE slot.

The calculator has **no rail-pressure term**: it works from the nominal injector flow, air density, cylinder displacement (the engine total divided by the cylinder count), fuel density and AFR.

**Injector Scaling sub-tab** compares a stock and a new injector: flow (cc/min), fuel pressure (bar gauge), dead time at 14 V and an optional TVUB table. It applies the `√(P_new ÷ P_old)` flow correction and produces a KRKATE scale factor and a TVUB table. It is display-only: there is no write button. The pressure fields start at 3.0 bar, the port-injection default. Enter the rail pressure of your injectors' data sheet (MED9 runs 50 to 110 bar), or the correction is meaningless.

The HPFP is the limit for power on larger-turbo builds, because direct-injector flow follows rail pressure. MxT does not model or log the pump; verify rail pressure under load in your own logs.

## Closed Loop and Open Loop (not available)

<img src="/documentation/images/med9/closed_loop_med9.png" alt="Closed Loop on MED9: the notice that no MLHFM correction is available" width="800">

Both tabs exist on MED9 but calculate nothing. They show this notice:

> MLHFM correction is not available on MED9. This ECU linearises its air mass meter with MSHFMTPH, a mass flow curve over the sensor's signal period, not an MLHFM curve over voltage, so MxT cannot calculate or write a correction here.

The sub-tabs stay disabled, Closed Loop offers no log import, and Open Loop accepts a log but never turns it into a correction. A profile that points the MLHFM slot at MSHFMTPH does not change this. A test (`MED9 closed and open loop say MSHFMTPH cannot be corrected and write nothing`) asserts that the BIN is unchanged.

To correct MSHFMTPH (*MAF Mass Flow vs Period*, 256 points in the example XDF) use another tool. Log fuel trims and wideband AFR with the Data Logger and review them yourself.

## PLSOL (pressure to load)

**Boost Request** converts between manifold pressure and relative load. Pills: **Request**, **Airflow**, and **Horsepower**, in **psi over ambient** or **mbar**. When `Max Load (LDXRN)` is loaded from the open calibration, Boost Request plots the requested curve over RPM alongside full-throttle (`wdkba > 90 %`) log points and a read-only `LDRXN · % load` row; switch to **By load** for the classic load-to-pressure curve. Inputs: barometric pressure, intake air temperature, KFURL, displacement, RPM, and target load.

The bundled profile sets KFURL to 0.1037; change it if your engine's measured value differs.

## KFMIOP (optimal torque)

<img src="/documentation/images/med9/kfmiop_med9.png" alt="KFMIOP on a MED9 car" width="800">

MED9.1 stores KFMIOP with **RPM on the x axis and load on the y axis**, the reverse of the convention the calculation uses. The KFMIOP tab reads the stored orientation from the axes (their unit or identifier; only an unlabeled map falls back to the platform) and converts to load-on-x before it calculates or displays. It converts back before it writes.

Stock KFMIOP in the example: 16 RPM columns, 11 load rows, values in percent torque.

1. All torque and timing maps share the unified **Torque & Timing** page (`KFMIOP`, `KFMIRL`, `KFZWOP`, `KFZW`, `Knock`) with one pinned write band.
2. *Select Map* picks `KFMIOP` (or any other map pill).
3. **Target (Desired)** starts at **Current (Analyzed)**. Enter a new **MAP Sensor Max** and **Boost Pressure Max** in mbar (or edit the RPM axis) to rescale `KFMIOP`, `KFMIRL`, `KFZWOP`, and `KFZW` together in one atomic batch.
4. Use **Tables** / **Charts** inside each pill (**KFMIOP → Charts** shows boost curves and deltas in `PSI` / `mbar abs`).
5. The page refuses any torque above what the map can encode (never clamping). A confirmation dialog lists every shared-axis sibling resampled in the batch.

Editing only `KFZWOP` or `KFZW` leaves `KFMIOP` untouched (no "Write KFMIOP first" block); hand-editing an axis shared with `KFMIOP` resamples `KFMIOP` in the same batch.

## KFMIRL (torque to load)

KFMIRL is the inverse of KFMIOP. The **KFMIRL** pill of the **Torque & Timing** page works it out from the KFMIOP on that page, beside the map in the file, and one write takes both.

**Unverified on MED9.** MED9 stores both maps with RPM on x. MxT turns them for the calculation and back for the write, but no MED9 test checks the KFMIRL it writes. Compare it with the stock table first.

In the example XDF, KFMIRL has 16 RPM columns and 12 torque rows. Keep KFMIRL's load ceiling at or above KFMIOP's top load, or the ECU never requests the extra load.

## KFZWOP and KFZW (ignition)

<img src="/documentation/images/med9/kfzw_med9.png" alt="KFZW on a MED9 car" width="800">

The example XDF carries these ignition tables:

| Group | Titles |
|---|---|
| Optimal ignition | *Optimal Ignition Angle (KFZWOP)*, *Optimal Ignition Angle Variant 2 (KFZWOP2)* |
| Base ignition | *Ignition Timing KFZW_0_A*, *KFZW_1_A*, *KFZW_2_A*, *KFZW2_0_A*, *KFZW2_1_A*, *KFZW2_2_A* |
| Minimum angle | *Minimum Ignition Angle (ZWMN)*, *KFZWMNST*, *KFZWMN_LB*, *KFZWMN_KH*, *KFZWMN_GE* |

Some MED9.1 software versions select between the KFZW and KFZW2 sets through VKKRAQU, the long-coding fuel-quality selector; see the [README](../../README.md#how-med9-works-direct-injection-me7). Selecting maps in MxT does not change how the ECU selects them.

- **KFZWOP** resamples the optimal-ignition map onto the rescaled load and RPM axes. While KFMIOP's recalculated axes are unwritten, the write is refused (*Write KFMIOP first: KFZWOP and KFZWOP2 share its axis*); afterwards it goes through the shared-axis confirmation.
- **KFZW** runs in single-map mode, or in **multi-map mode** when the profile's `KFZW_SWITCH` list is loaded (the bundled profile lists `KFZW_0_A`, `KFZW_1_A`, `KFZW_2_A`; the `KFZW2_*` maps are not in the list). Multi-map mode has an *Active Map* selector, *+ Add Switch Map* and *Write All Switch Maps*.

MxT rescales the axes. It does not tune the ignition values: validate timing with knock logging.

## KFVPDKLD (max permissible pressure ratio)

On MED9, **Throttle Handoff** uses **KFVPDKLD**, the equivalent of ME7's KFVPDKSD (pills **Boost Chart** and **KFVPDKLD**, pinned write band *Write KFVPDKLD to Rev. `<n>`*). With the bundled XDF it **refuses**: *Max Permissible Pressure Ratio (KFVPDKLD)* stores 8-bit values (x 0.015625, 10 by 12 cells), while the KFVPDKSD calculation expects unsigned 16-bit pressure ratios. The write band states the refusal ("not a KFVPDKSD layout … No suggestion is calculated and nothing is written"), the write button is disabled and the BIN is unchanged (replay test `MED9 KFVPDKLD is refused as not a KFVPDKSD layout and cannot be written`). The boost chart needs logs; without a full-throttle row at 0 % wastegate duty the page shows **Needs the 0 % run**, and **Use these logs** draws the chart from boosted ones.

Edit KFVPDKLD outside MxT. When you raise boost, check the related limiters in the XDF too: *Max Compressor Pressure Ratio (KFLDHBN)*, *Max Load (LDXRN)* and *Boost Altitude Correction (KFDPLGU)*. MxT has no screen for them.

## WDKUGDN (throttle angle without restriction)

**Air Model → Alpha-N** calculates *Throttle Angle No-Restriction (WDKUGDN)* from KFWDKMSN, KFURL, KFPRG, KUMSRL and the cam angle. The example MED9 XDF has **none of KFWDKMSN, KFURL or KFPRG**, so the page shows the file's WDKUGDN read-only, names the four missing maps (KUMSRL too) and keeps the write button disabled. A definition source that includes those maps would unlock it; that has not been tested on MED9.

**MAF vs throttle model**, on the same page, does not need them. It compares `mshfm_w` with the throttle-model `msdk_w` from a log (columns `nmot`, `mshfm_w`, `msdk_w`) and works on MED9.

## LDRPID (boost control linearization)

<img src="/documentation/images/med9/ldrpid_med9.png" alt="LDRPID on a MED9 car" width="800">

LDRPID turns WOT logs into a linearized wastegate duty map. In the example XDF the maps are *Boost Linearization (KFLDRL)* (x engine speed, y duty cycle from controller; 16 by 10) and *Boost I-Regulator Limit (KFLDIMX)* (x engine speed, y relative pressure; 16 by 8).

1. Import WOT logs into the revision (see [Logs](#logs) for the columns).
2. Views: **Measured** (WOT rows by duty and rpm, boost over duty, the non-linear and linear maps), **KFLDRL**, **KFLDIMX**, **Tracking** (requested and logged boost by rpm) and **PID gains**.
3. *Write 2 maps to Rev. <n>* writes KFLDRL and KFLDIMX together. Untick a map to leave it. **KFLDIMX from steady duty** (off by default) takes KFLDIMX from the duty the logs held on their boost request and keeps KFLDRL; **Invert through KFLDRL** does the same through the file's KFLDRL.

After a turbo or wastegate change the stock KFLDRL no longer matches the hardware. Repeat the log, write and re-log cycle: each pass gives the next one cleaner data.

## Optimizer

The Optimizer is its own section of the car (it needs a BIN and one definition source). It reads the revision's logs and, for MED9, runs the ME7 analysis path. Tabs: **Signal chain**, **Details**, **Boost Control**, **Calibration**, **Prediction**, **Pulls** and **Export** (plus **VE Model** when a KFPBRK is assigned, which MED9 does not offer).

- The **Signal chain** shows four links (torque, PLSOL, boost, VE) and a *Changes for R<n> draft* plate that lists each proposed change (KFMIOP, KFMIRL, KFPBRK, KFLDRL or KFLDIMX) with a checkbox. *Write N maps to R<n> draft* writes the ticked maps in one batch. On MED9 the chain shows even before any log is loaded.
- **Settings** exposes MAP tolerance (mbar), the LDRXN target (%), the KFLDIMX overhead (%), the minimum throttle angle and KFURL.
- **Export** offers an XDF patch and an HTML report.

Unverified on MED9: the Optimizer's KFMIOP suggestion reads KFMIOP with RPM on y, the ME7 orientation, and the KFMIRL suggestion is built from it. The tab normalizes MED9's axes and the Optimizer does not, and no MED9 test covers it. Review those two tables against stock before you accept them. The boost control (KFLDRL, KFLDIMX) path is the one to rely on.

## Tools

| Tool | Notes on MED9 |
|---|---|
| **Data Logger** | ME7Logger.exe wrapper (Windows; needs the program path, an `.ecu` and a `.cfg`) or **Native KWP** (K-line over a serial port; needs an `.ecu` and a COM port, the `.cfg` is optional). Native UDS over CAN is MED17-only. *Export CSV* saves the session, and Ctrl+Shift+D starts a demo mode that replays the example logs in `example/med9/logs/`. |
| **Make from an A2L** | Under the Logger's **Variables**: writes the `.ecu` and `.cfg` files from a DAMOS A2L. See [A2L → ECU Pipeline](../a2l-ecu-pipeline.md). |
| **A2L → XDF Generator** | MED9 only. Generates a TunerPro XDF from MED9.1 A2L CHARACTERISTIC blocks (PowerPC big-endian, no base offset). |
| **Find addresses in a BIN** | Under the Logger's **Variables**: finds relocated RAM addresses in another software version's binary. MED9 uses 4-byte addresses and the RAM range `0x7F0000` to `0x7FFFFF`. |
| **Axis Rescaler** | Stable. Paste a map, edit its axes and rescale it (bilinear or monotone cubic interpolation); *Copy to Clipboard* returns the result. It does not write the BIN. |

## Maps that MxT does not edit on MED9

These exist in the example XDF and have no MxT screen or slot. Edit them in TunerPro or WinOLS.

| Group | XDF titles |
|---|---|
| Air mass | *MAF Mass Flow vs Period (MSHFMTPH)*, *MAF Correction Map (KFKHFM)* |
| Lambda | *Lambda Drivers Wish LAMFA_0_A*, *LAMFA_1_A*, *LAMFA_2_A* |
| High-pressure fuel | *HPFP Volume (VHDP)*, *HPFP Piston Area/Radius (RQUAHDPK)*, *HPFP Compression Limit (SKHDPMX)*, *PRV Threshold (PGBDVHDO)* |
| Low-pressure fuel | *LPFP Target Pressure (KFNTBKS)*, *LPFP Duty Cycle (KFFLAF)*, *LPFP Max Duty Cycle (LEPWMMX)* |
| Injection timing | *Injection Start Angle 1* to *4* (KFWBHO1SLE, KFWBHO1SWE, KFWBHO1SS, KFWBHO1SWS), *Injection End Angle 1* and *2* (KFWEHK2K1, KFWEHP2K1) |
| Start and warm-up | *Cold Start Enrichment KFKSTT_0_A* to *5_A*, *HP Cold Start Enrichment KFKSTTHDR_0_A* to *5_A*, *Warmup Fuel (KFLASWLR)* |
| Limits | *Max Load (LDXRN)*, *Max Compressor Pressure Ratio (KFLDHBN)*, *Boost Altitude Correction (KFDPLGU)*, the NMAX* speed limits |

## Suggested order of work

For a turbo upgrade on MED9, in the order that respects the tools' dependencies:

1. **Fueling:** KRKATE for the new injectors; scale injectors with the rail pressure of their data sheet.
2. **Outside MxT:** MSHFMTPH for a changed MAF, and the pressure and load limiters (KFVPDKLD, KFLDHBN, LDXRN) for the new boost.
3. **PLSOL:** check pressure against load at the new boost target.
4. **KFMIOP:** rescale the axes, then write.
5. **KFMIRL:** compute and compare with stock before writing (see the caveat).
6. **KFZWOP, then KFZW:** rescale onto the new axes.
7. **LDRPID:** log WOT pulls, generate KFLDRL and KFLDIMX, write, re-log and repeat.
8. **Optimizer:** use its boost control results; review KFMIOP and KFMIRL suggestions as above.
9. Validate AFR, rail pressure and knock in your own logs.

## Where this is defined

| Question | Look at |
|---|---|
| Which tabs and labels MED9 has | `CalibrationTab`, `ToolsTab`, `EcuPlatform` |
| Why Closed and Open Loop refuse | `Med9MlhfmUnavailable`, `ClosedLoopScreen`, `OpenLoopScreen` |
| KFMIOP axis orientation | `KfmiopAxisConvention`, `KfmiopScreen` |
| KFVPDKLD refusal | `Kfvpdksd.layoutProblem`, replay test `ThrottleW10ReplayTest` |
| Log kinds per ECU family | `LogPolicy`, `LogTool` |
| Profile contents | `MED9_Golf_GTI_2_0_TFSI.mxtprofile.json` |
| MED9 test contract | `Med9WorkflowContractTest`, `Med9ProfileIntegrationTest`, `ClosedOpenLoopW8ReplayTest` |
