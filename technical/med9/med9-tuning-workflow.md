# MED9 Tuning Workflow

This guide follows the rail for Bosch MED9.1. The public example is the **Golf V GTI 2.0 TFSI** with the bundled MED9.1 profile, BIN and XDF in `example/med9`.

[Setup](#setup) · [Logs](#logs) · [Fueling](#fueling) · [Air Model](#air-model) · [Torque & Timing](#torque--timing) · [Boost](#boost) · [Tools](#tools) · [Limitations](#limitations)

| Rail group | Steps and views |
|---|---|
| Fueling | [Injectors](#injectors-krkate) |
| Air Model | [VE Model](#ve-model) · [Alpha-N](#alpha-n) |
| Torque & Timing | [Torque & Timing](#torque--timing) · [Knock](#knock) view |
| Boost | [Boost Request](#boost-request) · [Throttle Handoff](#throttle-handoff) · [Boost Control](#boost-control) |

## Setup

Choose the stock BIN in **New car**. MxT can match a profile from the BIN or a definition next to it. Use **Change** to correct the family and choose the right files. **Setup → Definitions** holds the XDF, A2L, WinOLS KP or CSV definitions for this car. The example uses `example/med9/1K090711S.xdf`. The bundled profile supplies the injector and engine inputs and common map and log assignments.

<img src="/documentation/images/med9/configuration_med9.png" alt="Golf V GTI MED9 Setup with the open definition and map check" width="800">

**Maps in the definition** counts read-and-write-back checks on temporary copies. In **11 of 20 read and written back**, 11 entries passed and the total includes **Not found** and writer refusals. Read the reason on the affected row. **Choose** or **Change** selects a compatible map and its units. A step can open with the available subset. A step whose required maps are missing or all refused can disappear when other maps pass. If every tested map fails, the rail stays available so you can inspect the definition and refusals.

## Logs

Open **Revisions** to inspect the stock copy, finished BINs and their logs. **Logger** records ME7Logger or MxT Logger CSV, and **Plotter** compares the imported figures. MED9 can also import a Zeitronix wideband CSV. The bundled profile uses `nmot_w` for engine speed and `ti_w` for injector time. Correct differing signals in **Setup → Log Headers**.

New logs go to the newest finished revision awaiting logs, unless you marked a revision by hand after it was finished. Otherwise they go to the revision marked **On the car**, with the newest as fallback. Use **Mark on the car** after flashing an older BIN. **Change logs** lets you review the selected revision or date pool and the excluded files. On tools that support the signal, a whole byte with multiple nonzero flag values is treated as absent.

| Step or view | Log evidence |
|---|---|
| Boost Request | `TIME`, `rl_w`, `pvdks_w`, `pus_w`, `wdkba` for the full-throttle overlay |
| Throttle Handoff | `TIME`, engine speed, `wdkba`, `pus_w`, `pvdks_w` for the held boost curve |
| Boost Control | Engine speed, `wdkba`, `ldtvm`, `pus_w`, `pvdks_w` and `gangi`. Add the setpoint, normally `plsol_w` or `plsol`, for tracking and gains. |
| VE Model | Engine speed, `wdkba`, `ldtvm`, `pus_w`, `pvdks_w`, `rl_w` and available request or airflow channels |
| Knock | Engine speed, load and cylinder retard plus the logged channels that identify the active ignition map |

The first write creates a draft from the open finished revision. Each page shows the proposed changes and one action in its write band. A write takes changed maps together. A storage refusal leaves the batch unwritten and a no-op makes no change. Amber rail dots show a result awaiting a write, lime dots a draft change. [Simulate](../../README.md#6-preview-the-draft-in-the-simulator) previews the draft before it is finished and exported.

## Fueling

### Injectors (KRKATE)

<img src="/documentation/images/med9/fueling_med9.png" alt="MED9 Injectors showing the KRKATE calculation in a draft" width="800">

**KRKATE** is the direct-injection constant in ms per percent of relative fuel mass. Use the fitted injector flow, total displacement and cylinder count, fuel density and stoichiometric AFR. If the supplied flow is rated at a different rail pressure, **Adjust for rail pressure** converts it from the rated to the operating pressure. Review the calculated value against the one the BIN holds. The injector size is shared with **Setup → On the car**. The example XDF exposes KRKATE. TVUB, TEMIN and FKKVS views depend on the maps in the loaded definition. A readback or log from your own setup is needed to verify fueling after flashing.

## Air Model

### VE Model

**VE Model** fits the available KFURL, KFPRG and KFPBRK maps to logged pressures and load. Use qualifying logs that span the pressure and RPM you want to fit. The write includes only the proposed or typed tables that changed. The public MED9 XDF lacks these maps. Setup shows the missing inputs. Add a compatible definition to use the fit. [VE Model method](../../documentation/me7-calibration-guide.md#ve-model)

<img src="/documentation/images/med9/ve_model_med9.png" alt="MED9 Setup inventory for the example definition without the VE fitting maps" width="800">

### Alpha-N

#### WDKUGDN (throttle angle without restriction)

This view calculates the throttle choke point from an available WDKUGDN and its input maps. The example definition holds WDKUGDN and lacks KFWDKMSN, KFURL and KFPRG. The file's map can be viewed. The proposed WDKUGDN needs the missing inputs and KUMSRL. **MAF vs throttle model** compares measured airflow `mshfm_w` with `msdk_w` at logged engine speeds when those columns are present. The public logs lack `msdk_w`.

<img src="/documentation/images/med9/wdkugdn_med9.png" alt="MED9 Alpha-N shows the available WDKUGDN and missing inputs" width="800">

## Torque & Timing

Use the joint page to review the torque and timing proposal. A write includes the changed maps and the maps that share any moved breakpoints. A change confined to ignition cells keeps the torque maps as they were.

### KFMIOP (optimal torque)

<img src="/documentation/images/med9/kfmiop_med9.png" alt="MED9 Torque & Timing with the KFMIOP view selected" width="800">

Set the sensor and boost targets for the loaded calibration and review the resulting torque scale, RPM and load axes. MED9 can store RPM on the X axis and load on Y. MxT reads that orientation and writes in the file's orientation. **KFMIRL** converts requested torque back to load and follows the KFMIOP proposal. Review the inverse alongside its file values in the same batch.

### KFZWOP and KFZW (ignition)

<img src="/documentation/images/med9/kfzw_med9.png" alt="MED9 Torque & Timing with the KFZW ignition view selected" width="800">

**KFZWOP** is the optimum timing table and **KFZW** the base timing table. Select the intended KFZW map or switch variant. The proposed axes and shared families are part of the joint torque and timing batch. Some MED9.1 software selects fuel-quality maps through VKKRAQU. The map you select to edit in MxT does not change which one the ECU selects.

### Knock

Select the relevant ignition log and compare the retard against the ignition tables that ran. The view shows logged coverage and the proposed reduction at affected cells. Review the operating state and variant before applying the change. Use a fresh log after flashing to validate the result.

<img src="/documentation/images/med9/knock_med9.png" alt="MED9 Knock view with the selected log evidence" width="800">

## Boost

### Boost Request

#### PLSOL (pressure to load)

Review the boost request and the maps that limit it before flashing. The **Request**, **Airflow** and **Horsepower** views convert between pressure, relative load and the estimates for the engine. Full-throttle logs supply the overlay. Enter the desired boost or load when the definition exposes the request. The write includes the available load request and limiting maps, such as **Max Compressor Pressure Ratio** (`KFLDHBN`), when they change. A load outside a usable torque axis can be refused with the supported value in the band.

<img src="/documentation/images/med9/plsol_med9.png" alt="MED9 Boost Request with the request and logged full-throttle data" width="800">

### Throttle Handoff

#### KFVPDKLD (max permissible pressure ratio)

Use full-throttle logs that cover the RPM of interest and compare the boost the system holds. Any wastegate duty is eligible. **Base-spring only** is an optional filter when the log has the duty channel. KFVPDKLD is a diagnostic pressure ratio table on MED9. This page shows the held boost chart. There is no dynamic time window and no draft write.

<img src="/documentation/images/med9/kfvpdkld_med9.png" alt="MED9 Throttle Handoff showing the held boost diagnostic" width="800">

### Boost Control

**Safety before a run.** Review the selected duty, trial gains, cut and map changes before flashing any temporary run. Fixed duty bypasses normal controller output and an oscillation run uses temporary gain and limiter values. When boost cannot be predicted, the run leaves the cut as it was. Verify restoration of the temporary settings and protection when leaving the run, then collect fresh logs. For ordinary fitting, use qualifying logs in the selected range with the run options off. The guided sweep is optional.

#### LDRPID (boost control linearization)

**Linearization** shows measured boost over duty and the proposed **KFLDRL** and **KFLDIMX**. Check where the logs cover each RPM. The public logs show measured boost but leave gaps in duty coverage for a fit. For closed-loop pulls on target, **KFLDIMX from steady duty** can fit the integrator limit from the held duty. **Invert through KFLDRL** uses the file's linearization for that conversion. One draft write includes the changed maps selected in the band.

<img src="/documentation/images/med9/ldrpid_med9.png" alt="MED9 Boost Control Linearization using the public logs" width="800">

**PID gains** shows tracking and the proposed gains for the available maps. The public example shows the tracking chart and reports that its definition lacks KFLDRQ2. Include the pressure setpoint and RPM in the logs and review overshoot and I-limit behavior before writing. Use fresh logs to check the result.

<img src="/documentation/images/med9/ldrpid_pid_gains_med9.png" alt="MED9 Boost Control with the PID gains view selected" width="800">

## Tools

**Axis Rescaler** previews a map on new breakpoints. For a car map the write takes its affected axis family. Torque-owned maps use **Open Torque & Timing** for the joint write. **A2L → XDF Generator** creates a TunerPro definition from a compatible A2L. The Logger also prepares `.ecu` and `.cfg` files from a suitable A2L or finds relocated addresses in a BIN. [A2L → ECU Pipeline](../a2l-ecu-pipeline.md)

<img src="/documentation/images/med9/tools_xdf_generator_med9.png" alt="MED9 Tools with A2L to XDF Generator open" width="800">

## Limitations

MED9 uses `MSHFMTPH`, a period-based air mass curve. MxT's voltage-based MLHFM correction is unavailable and Setup lists **MAF** under **Not on MED9 yet**. Use Plotter to review fuel trims and airflow and use a compatible editor for changes to MSHFMTPH. Fuel-system tables such as the high-pressure pump volume, rail targets and ignition minimums require their own validation and editing workflow. Use your flashing tool to handle MED9 checksums.
