<p align="center">
  <img src="/documentation/images/banner.png" alt="TracQi MxT">
</p>

<p align="center">
  <b>Calibrate and optimize Bosch ECUs from the stock BIN and the car's own logs.</b><br>
  ME7 · MED17 · MED9 · Motronic 3.8x–5.9x
</p>

<p align="center">
  <a href="https://opensource.org/licenses/Apache-2.0"><img src="https://img.shields.io/badge/License-Apache_2.0-blue.svg" alt="License"></a>
  <a href="https://github.com/TracqiTechnology/MxT/releases/latest"><img src="https://img.shields.io/github/v/release/TracqiTechnology/MxT?color=green" alt="Release"></a>
  <a href="https://github.com/TracqiTechnology/MxT/actions/workflows/release.yml"><img src="https://github.com/TracqiTechnology/MxT/actions/workflows/release.yml/badge.svg?branch=master" alt="Build"></a>
  <img src="https://img.shields.io/github/downloads/TracqiTechnology/MxT/total?color=brightgreen" alt="Downloads">
  <img src="https://img.shields.io/badge/Java-17+-orange.svg" alt="Java 17+">
  <img src="https://img.shields.io/badge/Kotlin-Compose_Desktop-7F52FF.svg" alt="Kotlin">
  <img src="https://img.shields.io/badge/Platform-macOS_|_Windows_|_Linux-lightgrey.svg" alt="Platform">
</p>

<p align="center">
  <a href="#installation">Install</a> ·
  <a href="#quick-start">Quick start</a> ·
  <a href="#the-workflow-step-by-step">The workflow</a> ·
  <a href="#what-you-get-for-your-ecu">Your ECU</a> ·
  <a href="#when-something-is-wrong">Help</a> ·
  <a href="#details">Details</a>
</p>

MxT keeps a car's stock BIN, definition files, revisions and logs together. Use it to calibrate fueling, MAF, torque, ignition and boost, fit the VE model from qualifying logs, compare logs in Plotter and preview a draft in the simulator before flashing it.

> [!WARNING]
> MxT is free software written by some guy on the internet. ***MxT comes with no warranty.*** Use at your own risk.
>
> It is a certainty that MxT will produce garbage outputs at some point and you will damage your engine if you do not know what you are doing. MxT is software that *helps* you calibrate your engine. It does not calibrate your engine for you. It is not a replacement for knowledge of how to calibrate an engine. If you send 25 psi into a motor that can handle 15 psi because you didn't read the output, that's between you and your engine builder.

## Installation

Download the latest release [here](https://github.com/TracqiTechnology/MxT/releases/latest). MxT ships as a **native application**, with no Java to install:

| Platform | Format | Notes |
|----------|--------|-------|
| **macOS** | `.dmg` | Apple Silicon. On Intel Macs, use the cross-platform JAR with Java 17+. |
| **Windows** | `.msi` + `.zip` | Double-click the installer or unzip the portable build and run `MxT.exe`. Both bundle their own runtime. |
| **Linux** | `.deb` + `.tar.gz` | Debian package or portable archive. |
| **Cross-platform** | `.jar` | Advanced. Requires **Java 17+** already installed. |

> [!NOTE]
> **Windows:** builds are currently unsigned, so Windows Defender SmartScreen may say *"Windows protected your PC"* on first run. Click **More info → Run anyway**. Do not use the `.jar` unless you know you have Java 17+.
>
> **JAR:** the `.jar` needs [Java **17 or newer**](https://www.oracle.com/java/technologies/downloads/). An older install (e.g. Java 8) fails on launch with a bare *"A Java Exception has occurred"* dialog. If in doubt, use the native package for your platform.

## Quick start

You need the car's stock BIN. A definition file for it (XDF, WinOLS KP, WinOLS CSV or A2L) is what lets MxT read and write maps. Keep an XDF, KP or A2L in the same folder as the BIN and MxT finds it; attach a CSV with **Attach KP / A2L / CSV…** in **Setup**.

1. Open MxT and choose **I Accept the Risk** on first launch.
2. Drop the stock BIN on the window, or choose **Open a BIN** on the start screen. MxT works out the ECU family, copies the BIN into a new car as **Rev. 0**, starts draft Rev. 1 and opens **Fueling**. If it needs a definition, add one from **Revisions**. Your own file is never changed.
3. In a tool's logs bar choose **Import logs into Rev. 0…**. Or record with **Logger**. The first log marks Rev. 0 as the one on the car.
4. Work through the groups in the rail (**Fueling**, **Air Model**, **Torque & Timing**, **Boost**). Each write button names the revision it will change.
5. **Finish Rev. 1**, then **Export Rev. 1…** in its row on **Revisions** to get the BIN to flash. Flash it and log: the new logs go to Rev. 1, which then counts as the one on the car.

<table>
  <tr>
    <td width="50%" align="center">
      <img src="/documentation/images/workflow/start.png" alt="Start screen: the customer list, and Open a BIN, Open a log and Unfiled under Without a customer"><br>
      <sub>The start screen</sub>
    </td>
    <td width="50%" align="center">
      <img src="/documentation/images/workflow/quick-car.png" alt="A car started from a dropped BIN: Calibration open on draft Rev. 1, filed under Unfiled"><br>
      <sub>A moment after dropping a BIN</sub>
    </td>
  </tr>
</table>

Only want to read a log? Drop the log instead, or choose **Open a log**. It opens in the **Plotter** as a car with no BIN; you can import the BIN later from **Revisions**.

Cars started this way are kept under **Unfiled**. Choose **File under a customer…** when one is worth keeping. If MxT cannot tell the ECU family from the file it asks **Which ECU is this?** before it makes the car.

Nothing to hand? The repository has a stock B5 S4 to try: `example/me7/bin/8D0907551M-0002.bin`, its definition `example/me7/xdf/8D0907551M-20190711.xdf` (add it with **Add definition** on the Revisions page) and ME7Logger logs under `example/me7/logs/`.

## The workflow, step by step

### 1. Add a customer and a car

On **Who are you working with?**, choose **Add customer** and enter a name. Tuning your own car? Then you are the customer.

On the customer's page choose **New car**, then **Choose BIN** and pick the stock BIN. MxT reads the part number from the BIN, proposes the ECU family and a profile, and picks up a definition file it finds next to the BIN; **Change** lets you correct any of it. Name the car and choose **Create car**.

<img src="/documentation/images/workflow/me7-new-car.png" alt="New car: the stock BIN, the detected ECU profile and the matching XDF">

- **No BIN yet?** Under **Or start without a BIN**, pick the ECU family and name the car. It opens in the Logger so you can record straight away; import the BIN later with **Import BIN** on the Revisions page.
- For **MED17**, MxT reads the stock Bosch or DS1 platform from the definition and the BIN. If they disagree, the warning appears beside the selected definition. [Stock and DS1 calibration](documentation/med17-calibration-guide.md#stock-and-ds1-calibration)

The car opens on **Revisions**: its definition files at the top, then **Rev. 0**, the locked copy of the stock BIN.

### 2. Put logs on the revision

A log belongs to the revision it was recorded or imported for. That is how each tool knows which BIN the logs describe.

New logs go to the newest finished revision awaiting its first logs, unless you have since marked a revision by hand. Otherwise they go to the revision marked **On the car**, falling back to the newest finished revision if none is marked. A draft takes its evidence from finished revisions. The first logs on a waiting revision mark it **On the car**. If you flash an older file, use **Mark on the car** on its **Revisions** row to send subsequent logs there. An explicit import into an older revision keeps the current mark.

On **Revisions**, click the log count in the Rev. 0 row, then **Import logs into Rev. 0…** and pick your files. MxT reads ME7Logger, MxT Logger, Dyno Spectrum DS1 and Zeitronix logs. To record instead, use **Logger**: it saves each recording to the revision new logs go to.

<img src="/documentation/images/workflow/me7-logs.png" alt="Rev. 0 logs: three imported ME7Logger logs, each with Plot and Details">

**Plot** opens a log in the Plotter. **Details** shows what MxT read from the log's header and which tools use it.

### 3. Read the logs in the Plotter

**Plotter** shows every pull in the car's logs. Tick the pulls to compare on the left; filter them by gear, or keep **Good pulls only**.

<img src="/documentation/images/workflow/me7-plotter.png" alt="Plotter: pulls on the left, the dyno readout and three panes of traces">

- **Pulls**, **Sets** and **Full log** change what you compare: single pulls; sets of logs, such as one set per revision, averaged and compared against a baseline; or whole logs over time.
- **Dyno**, **Boost**, **Fueling** and **Ignition** are ready-made views. Traces with different ranges get their own pane, so each one stays readable.
- **Channels** lists every channel in the logs. Filter by symbol, name, unit or category, tick a channel, and choose the pane and axis it goes on.

  <img src="/documentation/images/workflow/me7-plotter-channels.png" alt="Plotter with the Channels list open, showing where a channel can be added">

- The readout chip (for example *Wheel · Uncorrected · Imperial*) opens **Dyno setup**: vehicle, tyres and gearing, and smoothing, saved with the car.
- **EXPORT** offers **Export summary CSV** and **Export chart PNG**. **+ Add CSV…** plots a log that is not filed on the car.

<a id="closed-loop-mlhfm"></a><a id="open-loop"></a>

### 4. Calibrate into a draft

Open the first applicable calibration group in the rail. The available groups are **Fueling**, **Air Model**, **Torque & Timing**, **Boost**, **Engine Speed** and **Drivetrain**, in that order. Your first write creates the next draft from the revision you have open. The bar shows **Rev. 1 DRAFT from Rev. 0** for the first write from stock. Open **1 change** or **n changes** to see the changed maps or discard the draft.

Each group lists its steps in order. The loaded definition determines which ones you see. Start with **Injectors** when changing fueling, then follow the applicable steps in the guide for your ECU. [ME7](documentation/me7-calibration-guide.md), [MED17](documentation/med17-calibration-guide.md), [MED9](technical/med9/med9-tuning-workflow.md), [Motronic](technical/motronic/motronic-tuning-workflow.md)

Amber dots mark a result ready to write, and lime dots mark draft changes. Use the rail and the step tabs to open a result. Each write band offers one action for that state.

<img src="/documentation/images/workflow/me7-calibration.png" alt="Torque and Timing on a draft, with the proposed KFMIOP and one write band">

Review the values and the maps named in the write band. MxT validates the changed maps and commits them to the draft as one atomic batch. A no-op leaves the draft unchanged. A storage or shared-axis refusal explains why the batch cannot be written.

Tools that read logs show a logs bar, for example *3 logs from Rev. 0*, with **Change logs**, **Import logs into Rev. 0…** and **Reload**. A draft made from Rev. 0 defaults to Rev. 0's logs, the logs recorded on the BIN you are correcting.

<table>
  <tr>
    <td width="50%" align="center">
      <img src="/documentation/images/workflow/me7-maf.png" alt="ME7 MAF: MLHFM corrected from the three logs on Rev. 0, with the airflow limits"><br>
      <sub><b>ME7 · MAF.</b> MLHFM, KFKHFM and the airflow limits from Rev. 0's logs</sub>
    </td>
    <td width="50%" align="center">
      <img src="/documentation/images/workflow/med17-calibration.png" alt="MED17 example KFMIOP and Max Load preview on draft Rev. 1"><br>
      <sub><b>MED17 · KFMIOP.</b> Max Load preview on the made-up MED17 car</sub>
    </td>
  </tr>
</table>

On ME7, the draft bar shows the BIN's checksums: **Checksums OK**, or for example **2 of 68 checksums to fix · Fix**. MxT recalculates them on each write to a supported ME7 BIN; if they are ever wrong, **Fix** repairs them. For MED17, MED9 and Motronic, MxT does not update checksums: let your flashing tool correct them.

### 5. Review the boost steps

Review **Boost Request**, **Throttle Handoff** where offered, **Boost Control** and **Intake Temp** in rail order. Each step's guide names the log channels, available maps and write. For normal Boost Control fitting, use qualifying pulls from the selected dates. Read the guide's safety notes before choosing a temporary fixed-duty or oscillation run.

When revisiting **VE Model**, use fresh logs after boost tracks its request. [Log-driven calibration passes](#log-driven-calibration-passes)

### 6. Preview the draft in the Simulator

**Simulate** fits the engine model to the car's logs and compares the base and candidate BINs. **Calibration diff** lists every changed map. **Checks** runs the draft across intake temperatures, ambient pressures and the available gears. Select a result to open its worst case, then select it again to restore your previous view. The ME7 torque monitor check also runs without logs. Checks are advisory. Review the predicted overboost cut where the BIN supplies its threshold and delay. Full-pedal load depends on the driver pedal and torque scaling in the file, including MDNORM on MED17.

**Simulator inputs** counts the maps read from each BIN and identifies defaults and gaps in **Show list**. The chart legends give the held-out error for each measured signal, and **Beyond the logs** marks the parts of a pull outside the model's logged coverage.

<img src="/documentation/images/workflow/me7-simulate.png" alt="Simulate with the I-term worst case selected, the calibration diff, and error and coverage shading on the boost chart">

The model learns from the full-throttle pulls of the base revision and of up to eleven others, the nearest first. Import the Zeitronix log of a drive too and the simulator uses the measured lambda. Logs you pick yourself with **Change logs** are used alone.

It is an approximate preview. **Past revisions** at the top right says how far off it typically was on the last six revisions: each is predicted from the ones before it. It needs pulls on two revisions that use the open definition; until then you see how well the model fits its own logs, which says little about the next flash. **EXPECTED KNOCK** lists the cells where the car's own pulls lead to expect the ECU to pull timing. Where no pull ran that load or that much timing, it goes by the size of your change. Always verify with real logs after flashing.

### 7. Finish, flash, log again

Choose **Finish Rev. 1** and name the revision. It is frozen from then on, and the next draft starts from it. On ME7 the dialog shows the checksum state before you confirm.

<img src="/documentation/images/workflow/me7-finish.png" alt="Finish Rev. 1: name the revision; ME7 checksums valid">

**Export Rev. 1…** in the Rev. 1 row saves a copy of the BIN to flash with your own tool. Once it is on the car, log it: the logs are filed on Rev. 1, which then counts as the one on the car. The first write from Rev. 1 opens the draft for the next pass.

<img src="/documentation/images/workflow/me7-revisions.png" alt="Revisions: Rev. 1 finished from Rev. 0, with Rev. 0 still locked">

## How MxT keeps your work

| Term | What it is |
|---|---|
| **Customer** | Who the work is for. Cars are grouped under a customer by ECU family. |
| **Car** | One ECU: its stock BIN, definition files, setup, revisions and logs. |
| **Definitions** | The XDF, KP or A2L files, registered once for the car. Each revision uses one of them. |
| **Revision** | A BIN that is frozen. **Rev. 0** is the stock BIN; every later revision names the one it came from. |
| **Draft** | The one revision you are writing. It becomes a revision when you finish it. |
| **Logs** | Filed on the revision they were recorded on. Recordings made before the car had a BIN appear under Car logs in Revisions. |

MxT works on copies. Your BIN is copied into the car and checked against the original, and Rev. 0 is read-only. Deleting a car removes it from MxT and leaves your own files alone.

Back up the project store and any definition files it references outside that folder.

| System | Folder |
|---|---|
| macOS | `~/Library/Application Support/MxT` |
| Windows | `%APPDATA%\MxT` |
| Linux | `~/.local/share/mxt` (or `$XDG_DATA_HOME/mxt`) |

Each car is a folder under `cars/` holding `car.json`, `revisions/R0.bin`, `revisions/R1.bin` and so on, each revision's logs in `revisions/R<n>/logs/`, and `draft/`.

**Coming from an older MxT?** Each car carries its own ECU family, files and setup. The first time the new version starts, your previous BIN, definitions and settings become a car under a customer named **You**.

## What you get for your ECU

The car rail lists Revisions, Logger and Plotter, followed by the calibration groups below, Simulate where supported, Tools and Setup.

| | ME7 | MED17 | MED9 | Motronic 3.8x–5.9x |
|---|---|---|---|---|
| **Fueling** | Injectors · MAF · Lambda Target | Injectors · PFI Share · Fuel Trim · Lambda Target | Injectors | Injectors · MAF |
| **Air Model** | MAP Sensor · VE Model · Alpha-N · Displacement | Pressure Sensors | VE Model · Alpha-N | Alpha-N |
| **Torque & Timing** | Torque & Timing · Pedal and Knock views | Torque & Timing · Pedal and Knock views | Torque & Timing · Knock view | — |
| **Boost** | Boost Request · Throttle Handoff · Boost Control · Intake Temp | Boost Request · Boost Control · Intake Temp | Boost Request · Throttle Handoff · Boost Control | — |
| **Engine Speed** | Rev Limit (with launch control) · Idle | — | — | — |
| **Drivetrain** | Speed Limit · Wheels & Gears · Traction | — | — | — |
| **Simulate** | Yes | Yes | Yes | Not yet |
| **Tools** | Axis Rescaler · Limit Maps | Axis Rescaler · A2L → XDF Generator | Axis Rescaler · A2L → XDF Generator | Axis Rescaler |
| **Make an `.ecu`** (in the Logger) | From an A2L · From a BIN | From an A2L | From an A2L · From a BIN | From a BIN |
| **Logs** | ME7Logger · MxT Logger · Zeitronix | Dyno Spectrum (DS1) · MxT Logger | ME7Logger · MxT Logger · Zeitronix | ME7Logger · MxT Logger · Zeitronix |
| **Checksums** | Updated on every write | Not updated by MxT | Not updated by MxT | Not updated by MxT |
| **Guide** | [ME7 Calibration Guide](documentation/me7-calibration-guide.md) | [MED17 Calibration Guide](documentation/med17-calibration-guide.md) | [MED9 Tuning Workflow](technical/med9/med9-tuning-workflow.md) | [Motronic Tuning Workflow](technical/motronic/motronic-tuning-workflow.md) |

Variant coverage depends on the available definitions. On MED17, the detected BIN platform governs which DS1 switch tables can be written. [Stock and DS1 calibration](documentation/med17-calibration-guide.md#stock-and-ds1-calibration)

Bundled profiles are included for the Audi B5 S4/RS4 2.7T, B5/B6 A4 1.8T, Audi TT 1.8T, VW Golf/Jetta 1.8T (ME7), Audi RS3/TTRS 2.5T TFSI (MED17), VW/Audi 1.8T AGU (Motronic), and VW Golf GTI 2.0 TFSI (MED9).

Setup lists **MAF** under **Not on MED9 yet**. MxT corrects voltage-based MLHFM curves and MED9 uses a period-based MAF.

[Platform Differences](#platform-differences) compares the four ECU families map by map, and the [tool catalog](#tool-catalog) describes each tab.

## So, Do I Actually Need This?

MxT covers both **Hardware calibration** and **Log-driven optimization** across **Fueling**, **Air Model**, **Torque & Timing** and **Boost**, and who needs each is different.

**Log-driven corrections: yes, you probably need them.** Boost Control (KFLDRL/KFLDIMX) and VE Model (KFPBRK) read WOT logs so that actual pressure tracks requested pressure and actual load tracks requested load. This is useful at **any power level**: even a completely stock K03 car benefits from having an accurate VE model and properly linearized wastegate duty cycle. If your car runs a supported Bosch ECU and you datalog, they can improve your tune.

**Calibration: only if you've changed hardware.** The Calibration tools (fueling, MAF scaling, torque/load tables, ignition timing, throttle transition) are for engines where the base maps no longer match reality, typically because you've upgraded turbos, injectors, MAF housings, or increased the MAP sensor limit.

For detailed hardware reference charts, turbo compressor maps, and "how much calibration do I need?" guidance, see your platform's guide:
- **ME7:** [ME7 Hardware Reference](documentation/me7-calibration-guide.md#do-i-need-calibration-me7-hardware-reference): turbo airflow charts, MAF limits, load/HP tables, and KKK compressor maps for K03 through RS2
- **MED17:** [MED17 Hardware Reference](documentation/med17-calibration-guide.md#do-i-need-calibration-med17-hardware-reference): 2.5T-specific thresholds and aftermarket turbo context
- **Motronic:** [Motronic Tuning Workflow](technical/motronic/motronic-tuning-workflow.md): What each tab does on Motronic, MLHFM correction, and which tools are not validated for ms/rev load
- **MED9:** [MED9 Tuning Workflow](technical/med9/med9-tuning-workflow.md): What each tab does on MED9, KRKATE and injector scaling, and which tabs refuse

Before you change a map, read [How ME7 Actually Works](#how-me7-actually-works-read-this-first). Everything revolves around requested load, and no hardware adds power until the tune requests more of it.

## The rest of the car's rail

### Logger

**Logger** shows the destination beside **Logs go to** before recording. It uses the [same revision routing as imports](#2-put-logs-on-the-revision), and a saved recording marks its destination on the car. Recordings made before the first BIN appear as **Car logs**.

1. Press **Connection** and pick how to reach the ECU: the **ME7Logger.exe** wrapper (Windows), or MxT's own protocols, KWP2000 over K-line and UDS over CAN.
2. Choose the files and the port the mode asks for, then **Connect**.
3. Press **Edit signals** to pick what to record.
4. **Start logging**. The page shows the live values, the boost chart and the pulls as they are found; **Stop** saves the recording.

**Change**, beside *Logs go to*, lists the car's revisions: choose one to mark it on the car and send the recordings to it.

<img src="/documentation/images/workflow/me7-logger.png" alt="Logger recording into Rev. 0, with live values">

After a recording the page offers to plot it, to start a new log, or to continue the revision's draft. [Data Logger](#data-logger) has the setup in full.

### Tools

**Axis Rescaler** is available on all four families. From a car map it can write an eligible rescale and its axis siblings. For maps owned by Torque & Timing, **Open Torque & Timing** leads to their joint write. ME7 also has **Limit Maps**. MED17 and MED9 have **A2L → XDF Generator**.

### Setup

**Setup** holds the car's BIN, its definition library, hardware inputs, profile, map choices and log headers. **In use** shows the definition for the open revision or draft. **Choose** and **Change** under **Maps in the definition** assign the entry the tool will read. Pick the correct units when a symbol appears more than once. [Unit assumptions](#unit-assumptions)

A count such as **11 of 20 read and written back** means 11 entries passed a round trip on a temporary BIN copy. The total includes **Not found** entries and write refusals. Setup gives the reason beside each affected entry. A partly defined step can still open with the maps it has. If a step disappears, add a compatible definition or correct its map selection in Setup. If every tested map fails, the rail stays available so you can inspect the pairing and the refusals.

<img src="/documentation/images/configuration.png" alt="ME7 Setup with the current BIN, definition and map check">

A named flag must carry one bit. When a log exposes a whole byte for a flag and MxT detects multiple nonzero values, the flag is treated as absent. Log the individual named bit to use that evidence.

## Bug Reporting

**Found a bug?** Use **Help → Report Issue...** in the app. It copies diagnostic info to your clipboard and opens the [issue tracker](https://github.com/TracqiTechnology/MxT/issues). You can also file issues directly on GitHub using the bug report, feature request, or calibration data templates.

## When something is wrong

| You see | What to do |
|---|---|
| **Fueling**, **Air Model**, **Torque & Timing**, **Boost** and **Simulate** are greyed out | Load the BIN and a definition in **Setup**, or add the definition from **Revisions**. |
| *No logs yet* | Choose **Import logs into Rev. 0…** or **Open Logger** in the same bar. |
| *No logs selected* | Choose **Change logs** in the same bar and tick the logs to read. |
| A tool says it reads none of the revision's logs | The logs are of a kind that tool does not read. The message names the kinds it does. |
| **… checksums to fix** in the draft bar (ME7) | Choose **Fix**. |
| *ME7 checksums NOT auto-updated* | MxT could not update this image's checksums and says why. Run ME7Sum on the exported BIN before flashing. |
| A map shows values that make no sense | Check its definition and units in **Setup → Maps in the definition**. |
| Windows says *"Windows protected your PC"* | **More info → Run anyway**. Builds are unsigned for now. |
| *"A Java Exception has occurred"* when starting the `.jar` | Your Java is older than 17. Use the native package instead. |

Anything else: **Help → Report Issue...**, or the [issue tracker](https://github.com/TracqiTechnology/MxT/issues).

## Details

The reference behind the guide above. Each section opens on a click.

### How ME7 Actually Works (Read This First)

<details>
<summary>How a pedal request becomes boost</summary>

Everything in ME7 revolves around requested load (or cylinder fill). Understand this and everything else makes sense. Skip it and you'll spend weeks chasing symptoms.

* Read [Engine load](https://s4wiki.com/wiki/Load)

The pedal sets a torque request, and KFMIRL turns that request into load. ME7 then calculates how much pressure (boost) is required to achieve that load — and that calculation depends heavily on hardware (engine, turbo, intercooler) and weather (cold, dry air is denser than hot, humid air). Tuning ME7 means calibrating the various maps so this model accurately reflects *your* hardware in *your* conditions. If the model is wrong, ME7 knows something doesn't add up and protects the engine by pulling power at various levels of intervention.

Here's the part people miss: **no amount of hardware modifications will increase power if actual load already equals or exceeds requested load.** Bigger turbo, bigger intercooler, better exhaust — none of it matters if the ECU is already capping output. ME7 uses interventions to *decrease* actual load to match the request. You must calibrate the tune to *request more load* before you'll see more power.

MxT provides the calculations that let you get airflow, pressure, and load measurements right — so the model works instead of fighting you.

</details>

### How MED17 Works (Same Idea, Modern Execution)

<details>
<summary>What changes from ME7: an adaptive VE model, dual injection and DS1 logs</summary>

MED17 follows the same torque-based architecture as ME7 — torque request → load request → pressure target → boost control. The driver model, torque monitoring, and intervention logic are conceptually identical. The differences are in the details: MED17 uses an adaptive volumetric efficiency model instead of the static KFURL/KFPBRK maps, it has dual injection (port + direct) with separate injector characterization for each bank, and the logging ecosystem is Dyno Spectrum (DS1) instead of ME7Logger.

MED17 still uses KFMIOP for optimum torque and KFMIRL for requested load. Its logs distinguish manifold pressure (`psrg_w`) from boost setpoint (`pvds_w`).

</details>

### How Motronic 3/5 Works (ME7's Predecessor)

<details>
<summary>No MAP sensor, load in ms/rev, FGAT0 and KHFM</summary>

Motronic 3.8x–5.9x uses the same torque-based architecture as ME7 — torque request → load request → boost control — but with one critical difference: **there is no MAP sensor**. Engine load is inferred entirely from the MAF sensor and expressed in **ms/rev** (injection on-time), not percentage. Every map axis that says "load" on ME7 says "ms/rev" on Motronic.

The MAF linearization curve (MLHFM) is 256 points instead of ME7's 512. The fuel constant is FGAT0, a dimensionless multiplier scaled by ×128 — when you swap injectors, you multiply FGAT0 by (old_flow / new_flow). The companion constant KHFM converts airflow (kg/h) into the ms/rev load unit; changing injectors or MAF housing requires recalculating KHFM as well, because it shifts the load axis of every map in the ECU.

Fuel correction works as on ME7: the MAF step corrects the MAF linearization curve (MLHFM), here its 256 points, and writes it back to the BIN.

Boost control uses load-based maps (KFLDP/KFLDS/KFLDTV in ms/rev) instead of pressure-based maps (KFLDRL in mbar). The torque model is one-directional: KFMDOPT maps RPM × load to torque in Nm, but there is no inverse map (no KFMIRL equivalent). Ignition timing uses KFZWOPT and KFZW — same concept as ME7, different map names.

Motronic runs on a C166 16-bit processor and logs via K-line serial using ME7Logger `.ecu` files. The RAM Sniffer and the Logger support Motronic binaries natively.

Motronic's calibration rail offers Fueling and Air Model. Setup lists Torque & Timing and Boost Control under **Not on Motronic yet**. The agent can still write individual KFZWOPT and KFZW cells.

</details>

### How MED9 Works (Direct Injection ME7)

<details>
<summary>Direct injection, a period-based MAF, KRKATE and fuel-quality map sets</summary>

MED9 shares ME7's torque-based architecture and most of its map names — KFMIOP, KFMIRL, KFZW, KFPBRK all work the same way. The critical difference is **direct injection only**: Bosch HDEV injectors firing directly into the combustion chamber at 50–110 bar rail pressure from a mechanically-driven high-pressure fuel pump (HPFP).

The MAF sensor is **period/frequency-based** (MSHFMTPH, µs → kg/h) rather than voltage-based. MxT's MAF step corrects a voltage-based MLHFM, so MED9 does not have it.

The fuel constant is KRKATE (ms/%, same physics as KRKTE but with fuel pressure correction). Unlike port injection where rail pressure is fixed by a vacuum-referenced regulator, DI injector flow varies with HPFP rail pressure — the HPFP is the critical constraint for power scaling on K04 and larger turbo builds.

Some MED9.1 software versions provide multiple KFZW/KFZW2 ignition map sets selected by **VKKRAQU** (VariantenKriteriumKraftstoffqualität), the long-coding fuel-quality selector used for regional octane grades. Map counts and suffixes depend on the software version; these are fuel-quality variants, not simply extra knock-management maps. LDRXN variants can also depend on gearbox coding. The contributor to [issue #108](https://github.com/TracqiTechnology/MxT/issues/108) reports LDRXN_A_1/2/3 for manual gearboxes and LDRXN_A_0/4/5 for DSG/Multitronic on the described variants; verify the selection logic against the specific ECU software before applying that mapping elsewhere.

The [MED9.1 Multimap Tool](https://github.com/EliasTuning/MED9.1-Multimap-Tool) uses the VKKRAQU map selection mechanism for runtime switching and requires adaptation to the target binary. MxT does not currently install that patch; selecting calibration maps in MxT does not change the ECU's runtime switching logic.

The throttle transition map is KFVPDKLD (same concept as ME7's KFVPDKSD). The static VE model (KFURL/KFPBRK) works like ME7's, not MED17's adaptive model.

MED9 runs on a **Motorola MPC562 (PowerPC 32-bit, Big-Endian)** with a 2 MB BIN (vs ME7's 512 KB–1 MB). Logging uses KWP2000 over K-line (same physical connection as ME7) or CAN/CCP depending on the variant.

</details>

### Platform Differences

<details>
<summary>ME7, MED17, Motronic 3/5 and MED9 compared, map by map</summary>

The physics doesn't change between platforms. The ECU's opinion about how to manage it does.

| Feature | ME7 | MED17 | Motronic 3/5 | MED9 |
|---------|-----|-------|--------------|------|
| **Injection** | Port only | Direct with optional port injection. Separate `KRKATE_PFI` + `KRKATE_GDI`, plus `TVUB_PFI` (GDI dead time is firmware-managed). Split ratio varies across the map. | Port only | Direct only (Bosch HDEV, 50–110 bar HPFP) |
| **Air Metering** | MAF voltage (MLHFM, 512 pts, V → kg/h) | Pressure-based. Adaptive VE model (`fupsrls_w`) — no MAF to calibrate. | MAF voltage (MLHFM, 256 pts, V → kg/h) | MAF period (MSHFMTPH, µs → kg/h) |
| **Fuel Constant** | KRKTE (ms/%) | Dual KRKATE (`KRKATE_PFI` + `KRKATE_GDI`, ms/%) | FGAT0 (dimensionless × 128) + KHFM (MAF-to-load constant) | KRKATE (ms/%), with optional rail-pressure adjustment in the KRKATE view |
| **MAF Scaling** | MLHFM linearization from trims and wideband (MAF step) | N/A — adaptive VE handles air metering | MLHFM linearization (same tools, 256-pt curve) | Period-based (MSHFMTPH) — no correction in MxT yet |
| **VE Model** | KFURL / KFPBRK (static). Recalibrate by hand or from logs on VE Model. | Adaptive (`fupsrls_w` / `pbrints_w`). ECU adjusts continuously. | Static, no MAP sensor — load inferred entirely from MAF | Static (KFURL / KFPBRK), same as ME7 |
| **Torque Tables** | KFMIOP / KFMIRL (load ↔ torque, %) | KFMIOP / KFMIRL (same math). DS1 auto-detects scalar mode. | KFMDOPT (torque at optimum timing, Nm). One-directional — no inverse map. | KFMIOP / KFMIRL (same as ME7) |
| **Ignition Timing** | KFZWOP + KFZW/2 (single map set) | KFZW/2 on Torque & Timing, with native and DS1 switch maps. KFZWOP in Axis Rescaler. | KFZWOPT + KFZW (same concept, different names) | KFZWOP + software-dependent KFZW/KFZW2 sets; supported MED9.1 versions select fuel-quality variants via VKKRAQU |
| **Throttle Model** | KFVPDKSD and KFVPDKSE handoff, WDKUGDN choke point | Internal — not calibratable here | N/A — no throttle transition map | KFVPDKLD held boost ratio diagnostic, chart only |
| **Boost Control** | KFLDRL / KFLDIMX (pressure-based, mbar) | Same maps, same PID algorithm | KFLDP / KFLDS / KFLDTV (load-based, ms/rev) | KFLDRL / KFLDIMX (same as ME7) |
| **Fuel Trim** | MAF step (narrowband O2 + trims, wideband) → correct MLHFM | `rk_w` STFT/LTFT → correct base fuel mass map | MAF step → correct MLHFM (same tool, 256-pt curve) | Not available in MxT for MED9 (no MLHFM) |
| **Log Format** | ME7Logger CSV (K-line serial) | Dyno Spectrum (DS1) CSV. MxT adapter translates automatically. | ME7Logger CSV (K-line serial) | ME7Logger CSV or MxT Logger CSV (K-line KWP2000) |
| **Architecture** | C166 16-bit, 512 KB–1 MB BIN | TriCore 32-bit, large BIN | C166 16-bit | MPC562 (PowerPC 32-bit BE), 2 MB BIN |

A car shows only the tabs that apply to its ECU family. MxT detects the family from the stock BIN when you create the car (**+ New car**), and you can correct it there.

</details>

### Tool Catalog

<details>
<summary>Calibration steps in the order they appear in the rail</summary>

#### Fueling

| Step | ECU families | Result |
|---|---|---|
| Injectors | All | Calculates the primary constant. The definition enables the applicable scaling, Dead Time, minimum pulse and FKKVS views. Motronic's FGAT0 needs external calibration. [ME7](documentation/me7-calibration-guide.md#injectors) · [MED17](documentation/med17-calibration-guide.md#injectors) · [MED9](technical/med9/med9-tuning-workflow.md#injectors-krkate) · [Motronic](technical/motronic/motronic-tuning-workflow.md#fueling) |
| [PFI Share](documentation/med17-calibration-guide.md#pfi-share) | MED17 | Uses full-load on-time evidence and the target DI on-time to propose port share. |
| [Fuel Trim](documentation/med17-calibration-guide.md#fuel-trim) | MED17 | Uses qualifying STFT/LTFT evidence to correct fuel-mass tables by log coverage, switch and fuel. |
| [MAF](documentation/me7-calibration-guide.md#maf-mlhfm) | ME7, Motronic | Corrects MLHFM from closed-loop trims and paired full-load wideband logs. |
| Lambda Target | ME7, MED17 | Edits the high-load lambda target in the draft. [ME7 LAMFA](documentation/me7-calibration-guide.md#lambda-target) · [MED17 KFLBTS](documentation/med17-calibration-guide.md#lambda-target) |

#### Air Model

| Step | ECU families | Result |
|---|---|---|
| [MAP Sensor](documentation/me7-calibration-guide.md#map-sensor) | ME7 | Converts two sensor points to DSLGRAD and DSLOFS. |
| [Pressure Sensors](documentation/med17-calibration-guide.md#pressure-sensors) | MED17 | Edits the available manifold and pre-throttle sensor constants and shows the stored limits. |
| [VE Model](documentation/me7-calibration-guide.md#ve-model) | ME7, MED9 | Fits the available KFURL, KFPRG and KFPBRK maps to logged pressure and load. |
| [Alpha-N](documentation/me7-calibration-guide.md#alpha-n) | ME7, MED9, Motronic | Compares MAF and throttle-model airflow. Writes WDKUGDN when the required maps are present. Motronic KFTLWS is read-only. |
| [Displacement](documentation/me7-calibration-guide.md#displacement) | ME7 | Scales the intake model's KUMSRL and KISRM constants and shares the engine size with Injectors. |

#### Torque & Timing

**Torque & Timing** proposes one batch for the applicable KFMIOP, KFMIRL, timing and shared-axis changes. **Pedal** is a separate write view on ME7 and MED17. **Knock** uses the logs to propose timing changes only for the applicable cells and operating states. [ME7](documentation/me7-calibration-guide.md#torque--timing) · [MED17](documentation/med17-calibration-guide.md#torque--timing) · [MED9](technical/med9/med9-tuning-workflow.md#torque--timing)

#### Boost

| Step | ECU families | Result |
|---|---|---|
| [Boost Request](documentation/me7-calibration-guide.md#boost-request) | ME7, MED17, MED9 | Converts boost to load and previews airflow and power. Writes available ME7/MED9 load requests and limits or MED17 pressure ratio and its limiting tables. |
| [Throttle Handoff](documentation/me7-calibration-guide.md#throttle-handoff) | ME7, MED9 | Derives steady and windowed ME7 ratios from full-throttle logs. MED9 shows the held KFVPDKLD diagnostic chart. |
| [Boost Control](documentation/me7-calibration-guide.md#boost-control) | ME7, MED17, MED9 | Fits KFLDRL/KFLDIMX and PID gains from qualifying logs. Use the Faults view on ME7 when defined. |
| Intake Temp | ME7, MED17 | Reviews boost against charge temperature and writes supported temperature maps. [ME7](documentation/me7-calibration-guide.md#intake-temp) · [MED17](documentation/med17-calibration-guide.md#intake-temp) |

#### Engine Speed

ME7 has [Rev Limit](documentation/me7-calibration-guide.md#rev-limit), including launch control and cut, and [Idle](documentation/me7-calibration-guide.md#idle), including in-gear and out-of-gear values.

#### Drivetrain

ME7 has [Speed Limit](documentation/me7-calibration-guide.md#speed-limit), [Wheels & Gears](documentation/me7-calibration-guide.md#wheels--gears) and [Traction](documentation/me7-calibration-guide.md#traction).

</details>

### Unit assumptions

<details>
<summary>The units MxT expects from each map definition</summary>

In **Setup → Maps in the definition** you tell MxT what definition you want to use for *all* fields, unless a profile has already assigned them. This is necessary because many XDF files have multiple definitions for the same map using different units. ***Pay attention to the units!*** Seriously — picking the wrong unit definition is the single most common setup mistake, and MxT cannot save you from it.

MxT makes the following assumptions about units:

* KRKTE - ms/%
* MLHFM - kg/h
* KFMIOP - %
* KFMIRL - %
* KFZWOP - grad KW
* KFZW - grad KW
* KFVPDKSD - unitless
* WDKUGDN - %
* KFWDKMSN - %
* KFLDRL - %
* KFLDIMX - %
* KFPBRK - unitless (multiplier)
* KFPBRKNW - unitless (multiplier)
* KFPRG - hPa

**MED17 unit assumptions:**

* KRKTE (Port) - ms/%
* KRKTE (Direct) - ms/%
* TVUB (Port) - ms
* KFMIOP - %
* KFMIRL - %
* KFZWOP - grad KW
* KFZW - grad KW
* KFLDRL - %
* KFLDIMX - %

The definition picker filters as you type. A profile made for another ECU family is refused: the car carries its ECU.

<img src="/documentation/images/configuration.png" alt="Setup with the car files, hardware and map definitions" width="800">

</details>

### Log Headers

<details>
<summary>ME7Logger header names, and how Dyno Spectrum (DS1) signals map to them</summary>

Some tools can parse logs automatically to suggest calibrations. The catch: there are often many names for the same logged parameter, and MxT can't guess which one you're using.

You *must* define the headers for the parameters that the log parser uses in **Setup → Log Headers**. A bundled profile sets them for you.

#### MED17 Log Headers (Dyno Spectrum / DS1)

MED17 cars typically use Dyno Spectrum (DS1) for logging. The signal names differ from ME7Logger:

| Parameter | DS1 Header | ME7 Equivalent | Description |
|-----------|-------------------|----------------|-------------|
| RPM | `nmot_w` | `nmot` | Engine speed |
| Throttle Plate Angle | `wdkba` | `wdkba` | Throttle position (degrees) |
| Wastegate Duty Cycle | `tvldste_w` / `ldtvm_w` | `ldtvm` | Final WGDC output (%) |
| Barometric Pressure | `pu_w` | `pus_w` | Ambient barometric pressure (mbar) |
| Absolute Pressure | `psrg_w` / `pvdg1_w` | `pvdks_w` | Actual manifold / pre-throttle pressure (mbar) |
| Requested Pressure | `pvds_w` | `pssol_w` | ECU's requested pressure before throttle (mbar) |
| Requested Load | `rlsol_w` / `rlmds_w` | `rlsol_w` | ECU's requested load (%) |
| Engine Load | `rl_w` | `rl_w` | Actual measured engine load (%) |
| Live VE / Residual Gas | `fupsrls_w` / `pbrints_w` | — | Live volumetric efficiency & residual-gas partial pressure (MED17 only) |
| Gear | `gangi` | `gangi` | Current gear |

MxT detects DS1 logs and matches these names from the CSV headers by itself. No log header setup is needed for them.

<img src="/documentation/images/med17/configuration_med17.png" alt="Setup on the synthetic MED17 example with temporary-copy write checks" width="800">

</details>

### XDF Format Support

MxT implements the **full** TunerPro XDF format. This means any ECU binary that has a valid XDF file can be loaded — the parser is not limited to the B5 S4 MBox format. We reverse-engineered every field, every flag, every stride mode. The XDF spec is not publicly documented, so we had to figure it out the hard way.

<details>
<summary>Supported ECUs and supported XDF features</summary>

#### Supported ECUs

| ECU | Application | Notes |
|-----|-------------|-------|
| **ME7 MBox (8D0907551M)** | Audi B5 S4 2.7T | Primary supported ECU — example XDF included |
| **ME7 ABox** | Audi B5 S4 2.7T | Same engine family, compatible maps |
| **ME7 RS4 (8D0907551R)** | Audi B5 RS4 2.7T | Higher boost maps; same VE model |
| **ME7 1.8T (A4/TT/Golf)** | Various 1.8T platforms | Same ME7 software generation; maps compatible |
| **ME7.1** | Later Audi/VW platforms | Compatible when XDF is available |
| **MED17.1.62 (8S0907404x)** | Audi RS3 / TTRS 2.5T TFSI (EA855 EVO) | Full support — bundled DAZA & DNWA DS1 profiles, dual injection, DS1 logs |
| **MED17.1 (4.0T)** | Audi RS6/RS7/S6/S7 4.0T TFSI | Compatible via manual XDF map assignment (bundled DS1 profiles target 2.5T DAZA/DNWA) |
| **MED17.1 (5.2 V10)** | Audi R8 / Lamborghini Huracán 5.2 V10 | Compatible via manual XDF map assignment (bundled DS1 profiles target 2.5T DAZA/DNWA) |
| **Motronic 3.8x–5.9x** | VW/Audi 1.8T (AGU, AEB, etc.) | C166 16-bit, MAF-based (256-pt MLHFM), load in ms/rev, FGAT0/KHFM fueling, K-line logging |
| **MED9.x** | VW Golf GTI 2.0 TFSI, Audi A4 2.0 TFSI, SEAT Leon 2.0 TFSI | MPC562 (PowerPC 32-bit BE), 2 MB BIN, direct injection (HDEV), period-based MAF, KRKATE fueling, KWP2000/K-line logging |

XDF files for many of these can be found at [files.s4wiki.com/defs/](https://files.s4wiki.com/defs/) and the [Nefarious Motorsports forums](http://nefariousmotorsports.com/forum).

#### Supported XDF Features

| Feature | Support | Notes |
|---------|---------|-------|
| `XDFHEADER` BASEOFFSET | Full | Applied to all addresses at parse time |
| `DEFAULTS` (lsbfirst, signed, float, datasizeinbits) | Full | Inherited as fallbacks when per-axis values are absent |
| `CATEGORY` name map | Full | Available for future UI filtering |
| `CATEGORYMEM` table grouping | Full | Category indices stored per-table |
| `XDFTABLE` (1-D, 2-D, 3-D maps) | Full | All axis combinations supported |
| `XDFCONSTANT` (scalar values) | Full | |
| 8/16/32-bit integer data (signed / unsigned) | Full | |
| 32-bit IEEE-754 float data | Full | |
| Little-endian byte order | Full | Default for all ME7 ECUs |
| Big-endian byte order | Full | Per-axis via `mmedtypeflags` bit 1 or `DEFAULTS lsbfirst="0"` |
| `mmedmajorstridebits` row stride / padding | Full | Negative = virtual axis (LABEL values used) |
| `mmedminorstridebits` element padding | Full | Interleaved data layouts |
| Column-major data layout (`mmedtypeflags` bit 2) | Full | Automatically transposed to row-major |
| Virtual / shared axes (negative stride) | Full | Falls back to `LABEL` breakpoint values |
| `LABEL` axis breakpoint values | Full | Used when axis has no binary address |
| `<decimalpl>` display precision | Parsed | Stored in `AxisDefinition.decimalPl` |
| `<min>` / `<max>` range hints | Parsed | Stored in `AxisDefinition.min/max` |
| `XDFPATCH` code patches | Not supported | No byte-patch UI |
| `XDFFLAG` bitfields | Not supported | No bitfield editor UI |
| `DALINK` / `uniqueid` cross-references | Not needed | All standard ME7 XDFs use `uniqueid="0x0"` |

</details>

#### Write-Back (Equation Inversion)

<details>
<summary>How values are converted back to raw integers when MxT writes a map</summary>

When MxT writes a corrected map back to the binary, it analytically inverts the XDF's forward equation to convert engineering-unit values back to raw integers. No GraalVM round-trip, no numerical solver — just algebra:

| Forward Equation | Inverse Applied |
|-----------------|----------------|
| `A * X` | `X / A` |
| `A * X + B` | `(X - B) / A` |
| `A * X - B` | `(X + B) / A` |
| `X * A` | `X / A` |
| `X + B` | `X - B` |
| `X - B` | `X + B` |
| `X / A` | `X * A` |
| Anything else | `X` (pass-through — safe for identity equations) |

These cover every equation form produced by the Bosch ME7 TunerPro translators for standard map types.

</details>

### WinOLS Support (KP + CSV)

MxT imports WinOLS CSV exports and supported `.kp` map-pack layouts. KP coverage depends on the record layout and encoding; recognizing the file container alone does not guarantee that every map can be imported.

**An XDF file, WinOLS CSV export, or KP file is sufficient for binary reading and writing.** Any combination works — MxT merges definitions with priority: XDF > CSV > KP.

<details>
<summary>What KP files are, how MxT merges them, address verification and known limitations</summary>

#### What KP files are

WinOLS `.kp` files (EVC GmbH — https://www.evc.de) are **proprietary binary containers**, NOT XML. The format is:

```
[WinOLS binary header]   — WinOLS proprietary metadata
[Embedded ZIP archive]   — standard DEFLATE
  └── intern             — proprietary binary record database
```

MxT reverse-engineered the binary record layout and can extract map names, addresses, dimensions, scaling factors, units, and axis addresses from each record.

#### How it works

When you add a KP file to a car (on **Revisions** with **Add definition**, in **Setup → Load Files**, or with `WinOLS → Open KP File...` in the menu bar):

1. MxT parses the KP binary and extracts **full map definitions** — name, address, dimensions (cols×rows), scaling factor, units, bit width, and axis addresses
2. These definitions are merged into BinParser alongside any XDF or CSV definitions
3. When you open a map selection dialog (e.g. *Select KFPBRK*), MxT:
   - Shows a **badge** with KP-derived dimensions, units, scaling, and address
   - **Auto-pre-selects** the definition whose address matches the KP address
   - Marks the matched definition with a **KP badge** in the list

If no XDF is loaded, KP definitions alone are sufficient to read and write maps in the BIN file.

#### Address verification

KP AR addresses and XDF addresses match perfectly for the `8D0907551M` ECU:

| Map | KP address | XDF address |
|-----|-----------|------------|
| KFPBRK | `0x1E3B0` | `0x1E3B0` |
| MLHFM | `0x13974` | `0x13974` |
| KFMIRL | `0x14A1C` | `0x14A1C` |
| KRKTE | `0x1EB44` | `0x1EB44` |
| KFKHFM | `0x10CCE` | `0x10CCE` |

#### Known limitations

The WinOLS binary format is proprietary with no public specification. Our reverse-engineering covers the core fields (name, address, dimensions, scaling, units, axes) but has these caveats:

- **Legacy scale discrepancy:** Some records in the legacy ME7 reader differ from the CSV reference by a factor of two. Those scales need verification against a matching definition; successful byte readback does not establish correct physical units.
- **Legacy encoding:** The original ME7 heuristic reader assumes little-endian storage and derives signedness from the scale sign. The counted v2 reader instead preserves explicit map/axis widths, byte order, signedness, scale, and offset.
- **Counted v2 coverage:** The contributed D915C N46A510 pack yields 10,123 unique address hints and 8,451 full definitions. Unsupported axis modes (including ordinal axes with no physical breakpoints), mirrored/reciprocal data, and conflicting same-name definitions are not promoted to editable maps. Other layouts are not claimed as supported.
- **Coverage:** ~90 maps with addresses vs. ~393 in a typical XDF. KP definitions fill gaps when combined with XDF/CSV, or work standalone for the maps they cover.

KP files available from https://files.s4wiki.com/defs/ can be used alongside the XDF files from the same source.

</details>

#### KP vs XDF vs CSV coverage

<details>
<summary>What each definition source provides</summary>

| | XDF | KP | CSV |
|-|-----|-----|-----|
| Map definitions | ~393 | ~90 with address | ~90 |
| Dimensions (cols×rows) | Full | Full | Full |
| Scaling factors | Full | Full | Full |
| Axis addresses | Full | Full | Full |
| Units | Full | Full | Full |
| Bit width | Full | Derived | Full |
| Byte order | Full | Explicit in counted v2; assumed LE in legacy reader | Full |
| Use case | Primary source | Standalone or gap-fill | Standalone or gap-fill |

</details>

<a id="corrections-from-wot-logs"></a>

### Log-driven calibration passes

<details>
<summary>When to use fresh pressure and load evidence</summary>

In **Boost → Boost Control**, compare the pressure request and actual pressure for qualifying pulls. Fit and review the proposed KFLDRL/KFLDIMX maps before writing. Finish and flash the draft, then log that revision. [ME7](documentation/me7-calibration-guide.md#ldrpid-feed-forward-pid) · [MED17](documentation/med17-calibration-guide.md#ldrpid-feed-forward-pid) · [MED9](technical/med9/med9-tuning-workflow.md#ldrpid-boost-control-linearization)

When boost tracks its request, **Air Model → VE Model** can use that pressure and the logged load to fit the available ME7 or MED9 filling maps. Check the fit and its coverage, then use another log to verify the result. [VE Model](documentation/me7-calibration-guide.md#ve-model)

MED17 reports the ECU's adaptive pressure-to-load factor `fupsrls_w` in Boost Request. The ME7 VE write is specific to definitions with the relevant filling maps.

</details>

### Data Logger

<details>
<summary>ME7Logger setup, live data, charts, offline logs and the native protocols</summary>

A built-in data logger that replaces external tools like VisualME7Logger. Connect to your ECU, log data in real time, and view results, all without leaving MxT. It is the **Logger** item of a car's rail, and each recording is saved to the newest finished revision while it has no logs, otherwise to the one marked **On the car** (or to the car, as **Car logs**, while it has no BIN).

<img src="/documentation/images/tools/logger_connection.png" alt="Data Logger — Connection Tab" width="800">

#### Setup

1. Open the car, choose **Logger** and press **Connection**
2. Configure:
   - **ME7Logger.exe** — path to `ME7Logger.exe` (the same binary used by VisualME7Logger)
   - **COM Port** — serial port connected to your ECU (e.g., `COM3`)
   - **.ecu File** — `.ecu` characteristics file for your ECU (a community file, or one made [from an A2L](#a2l--ecu-generator) or [from a BIN](#ram-sniffer))
   - **.cfg File** — optional configuration for an explicit list of variables to log
3. Click **Connect** to validate the configuration, then go back to the Logger page and press **Start logging**. **Stop** ends the recording and saves it

| Logger mode | What it is | `.cfg` |
|-------------|------------|--------|
| **ME7Logger.exe** | The Windows ME7Logger.exe wrapper | Generated from the selected signals when none is supplied |
| **Native KWP** | MxT's KWP2000 over K-line, through a serial port | Optional |
| **Native UDS** | MxT's UDS over CAN, through an SLCAN or PCAN adapter | Optional |

On MED17, **Native UDS** reads in one of two ways:

- **Standard UDS 0x22** works on any stock or tuned MED17 without an `.ecu` file: the logger asks the ECU which identifiers it supports, and falls back to OBD Mode 01.
- **.ecu RAM (0x2C)** reads RAM addresses from an `.ecu` file made for the ECU's software, and needs an ECU that supports UDS 0x2C.

#### Variables

**Edit signals** selects channels used by the car's calibration steps. Each step lists any of its channels that the current logging source lacks. Filter the list or change individual selections. **Save .cfg** exports the selected `.ecu` variables. The picker at the top chooses or creates an `.ecu` file. On MED17's Standard UDS, the list shows identifiers from the Standard UDS registry. When the Logger has an `.ecu` for a stock MED17, it can select the RAM channels needed to identify each row's Knock ignition map. On ME7, a pressure-scale mismatch is shown beside the `.ecu` before recording.

<img src="/documentation/images/logs/logger_step_channels_1440x900.png" alt="Logger Variables with Select step channels and the selected channels checked" width="800">

#### Live Data

The **Live Data** tab displays a real-time table of all logged variables with their current values, aliases, and units. Values update on every sample from the ECU.

#### Charts

The **Chart** tab provides real-time line charts with two view modes, controlled by a toggle at the top:

- **Combined** (default) — All signals overlaid on a single chart. Signals are grouped by unit and assigned to left or right Y axes, so variables with different scales (e.g., RPM vs. %) are readable simultaneously. A color-coded legend identifies each signal.
- **Individual** — Each signal gets its own dedicated chart with proper X/Y axes, grid lines, and tick labels. Scrollable when logging many variables.

Both views show time on the X axis (seconds) with automatically scaled tick intervals.

#### Loading Existing Logs

You don't need a live ECU connection to use the charts. Click **Open Log File** under **Offline Log Viewer** on the Connection tab to open any ME7Logger CSV file. The data populates the Live Data and Chart tabs for offline analysis.

#### Exporting

Click **Export CSV** to save the current session in ME7Logger-compatible CSV format. The exported file can be opened in MxT, VisualME7Logger, or any spreadsheet application.

#### Dev Mode

Press **Ctrl+Shift+D** on the Data Logger screen to activate demo mode. This replays bundled log fixtures through the charting system at ~20 samples/second — useful for exploring the UI without an ECU connection. Press again to stop; the session auto-saves to your Desktop.

#### Native Protocol Support

In addition to wrapping ME7Logger.exe, the Data Logger includes built-in diagnostic protocol implementations:

| Protocol | Standard | ECU Targets | Adapter |
|----------|----------|-------------|---------|
| **KWP2000 (K-Line)** | ISO 14230 | ME7, Motronic, MED9 | K-Line serial adapter (e.g., Ross-Tech HEX-COM) |
| **UDS (CAN)** | ISO 14229 | MED17 | SLCAN (USB-to-CAN) or PCAN adapter |

These protocols allow native logging without ME7Logger.exe — useful on macOS/Linux where ME7Logger is unavailable, or for MED17 ECUs that ME7Logger doesn't support.

> **Note:** The ME7Logger.exe wrapper remains the recommended path for ME7 users on Windows.

</details>

### RAM Sniffer

<details>
<summary>Find RAM variable addresses in an unknown BIN from a known reference</summary>

The RAM Sniffer discovers RAM variable addresses in unknown ECU binaries using byte-pattern signatures from a known reference. If you have a DAMOS file or `.ecu` file for one ECU variant, the sniffer can locate the same variables in a different variant's binary — even when the addresses have moved.

<img src="/documentation/images/tools/ram_sniffer.png" alt="Find addresses in a BIN, under the Logger's Variables" width="800">

#### Workflow

1. Open a car, choose **Logger**, press **Edit signals** and choose **Find addresses in a BIN…**
2. Choose the **Reference** (a DAMOS `.dam`, an `.ecu` or an A2L file) and **Its BIN**. The signatures are built from the instruction patterns around each known RAM address
3. The **Target BIN** is the revision new logs go to; choose another revision if you want to. The page searches it and resolves the relocated addresses
4. Choose the lowest **Confidence** to keep: rows below it stay listed, dimmed, and are not saved
5. **Save .ecu + .cfg…**. The Logger opens the new `.ecu` and selects the car's step channels when there is no existing selection or `.cfg`

The ECU family is the car's.

#### Supported Platforms

| Platform | Architecture | Address Width |
|----------|-------------|--------------|
| Motronic 3.8x–5.9x | C166/C167 (16-bit) | 2 bytes |
| ME7 | C166/C167 (16-bit) | 2 bytes |
| MED9 | MPC562 (PowerPC 32-bit BE) | 4 bytes |
| MED17 | TriCore (32-bit) | 4 bytes |

#### Confidence Scoring

Each discovered address is ranked by match quality. Results with multiple agreeing signature matches score higher than single-match results. **Confidence** (All, over 60 %, over 90 %) sets which of them are saved.

#### Export

The sniffer generates `.ecu` and `.cfg` files compatible with ME7Logger and the built-in Data Logger.

> **Note:** Verify discovered addresses against known-good references before using them for live ECU logging.

It is offered on ME7, MED9 and Motronic cars.

</details>

### A2L → ECU Generator

<details>
<summary>ME7Logger .ecu and .cfg files from a DAMOS A2L</summary>

Convert DAMOS A2L files into ME7Logger-compatible `.ecu` and `.cfg` files. If you have a DAMOS export for your ECU, this tool generates the logging configuration files automatically — no manual editing required.

<img src="/documentation/images/tools/a2l_generator.png" alt="Make from an A2L, under the Logger's Variables" width="800">

#### Usage

1. Open a car, choose **Logger**, press **Edit signals** and choose **Make from an A2L…**
2. The car's A2L definition is read if it has one; **Choose A2L file…** reads another
3. The parser extracts all loggable signals (typically 9,000–14,000+ entries) and displays them in a searchable table
4. Check the header fields. **Part number** comes from the car; **SW number** and **Engine ID** from the Logger's current `.ecu`
5. Click **Save .ecu + .cfg…** to generate the files. The Logger opens the new `.ecu` and selects the car's step channels when there is no existing selection or `.cfg`

#### What Gets Generated

**`.ecu` file** — Complete ECU characteristics file containing every loggable variable with:
- RAM address, data size, bitmask
- Scaling formula (factor + offset, or inverse scaling)
- Human-readable alias (44 well-known signals auto-aliased)
- Unit and description from the A2L source

**`.cfg` file** — Ready-to-use log configuration with:
- Reference to the generated `.ecu` file
- **Basic Variables** preset — 18 essential tuning signals (engine speed, load, MAF, boost, fuel trims, ignition, temperatures)
- **LDRPID Variables** preset — 13 boost control signals for PID tuning

#### Signal Browser

The table shows all parsed entries with columns for Name, Alias, Address, Size, Unit, Factor, and Description. Use the search field to filter by any column — useful for finding specific signals in ECUs with thousands of variables.

#### Conversion Math

The generator handles two conversion types from A2L rational function coefficients:

- **Linear** (most signals): `Value = Factor × raw - Offset`
- **Inverse** (~25 signals): `Value = Factor / (raw - Offset)` — used for temperature sensors and similar non-linear conversions

For technical details on the A2L parsing pipeline and conversion formulas, see [A2L → ECU Pipeline](technical/a2l-ecu-pipeline.md).

It is offered on ME7, MED17 and MED9 cars. On a MED17 car, first choose **.ecu RAM (0x2C)** under **Connection**: Standard UDS reads no `.ecu`.

</details>

### A2L → XDF Generator

<details>
<summary>A TunerPro-compatible XDF from a MED17 or MED9 A2L</summary>

Generate a TunerPro-compatible XDF from the CHARACTERISTIC blocks of the A2L in use on a MED17 or MED9 car.

<img src="/documentation/images/med9/tools_xdf_generator_med9.png" alt="A2L to XDF Generator in MED9 Tools" width="800">

1. Add the car's A2L in **Setup → Definitions**.
2. Open **Tools → A2L → XDF Generator**. It shows how many scalar values (VALUE), 1D curves (CURVE) and 2D maps (MAP) it will write
3. Click **Generate & Save XDF** and choose where to save it

The generator keeps the axis and data byte order from the definition and uses `BASEOFFSET = 0`. It emits scalar, curve and map entries.

</details>

### Axis Rescaler

<details>
<summary>Move a map onto new axis breakpoints</summary>

<img src="/documentation/images/tools/axis_rescaler.png" alt="Axis Rescaler in Tools" width="800">

Move any map onto new axes, for example when a load axis has to reach further than the stock one. A pasted or empty map needs no BIN.

1. Open a car and choose **Tools → Axis Rescaler**
2. Choose the source: **Map from this car** (the whole definition, searchable), **Paste map** (a map with its axes), or **Empty map** and its **Rows** and **Columns**. A map from the car is shown as the file holds it; the others can be typed over
3. Set the new axes. They start as the source's own. A new row or column count runs that axis evenly between its ends, and **Torque & Timing load axis** puts the load axis of Torque & Timing on the X axis
4. Choose what the map does past the old axis, **Hold the last value** (default) or **Follow the slope**, and between breakpoints, **Bilinear** (default) or **Monotone cubic**
5. The result follows every change. **Copy** takes it with its axes

A value at an unchanged breakpoint is carried over exactly. Cells past the source range are dashed. **Follow the slope** continues the two outermost breakpoints, bounded to the source map's value range unless **Cap to source min/max** is unchecked. Either way those cells are starting guesses, not calibrated values: review them before raising load or rpm.

**Writing a map from the car** keeps its size in the file: at another size it can only be copied out. An axis is one array in the file, so the write takes every map stored on an axis it moves, and the band names and counts them. It goes to the draft. On a DS1 car, switch tables the BIN cannot confirm are left as they are and counted on the band. KFMIOP, KFMIRL and, on ME7, KFZWOP and KFZWOP2 can be rescaled and copied here; they are written on Torque & Timing. On MED17, Axis Rescaler writes KFZWOP. Where a write re-spaces KFMIOP or KFMIRL but not the other, the band says so.

</details>

### AI Agent MCP Server & Headless CLI

<details>
<summary>Agent integrations and headless commands</summary>

MxT includes a zero-dependency **Model Context Protocol (MCP)** server over stdio JSON-RPC 2.0 and an upgraded headless CLI sharing the same `MxTAgentEngine` — giving Claude Desktop, Cursor, Antigravity, VS Code, or scripts direct access to local project cars/drafts, ME7 & MED17 calibrators, the Virtual Dyno, multi-log Aggregate Sets, and the 50 Hz closed-loop plant simulator with draft-only write safety and `BinWriter` round-trip validation.

- **Launch MCP server:** `MxT --mcp` (packaged app), `bin/mxt-mcp`, or `./gradlew -q --console=plain mcp`
- **Launch headless CLI/REPL:** `MxT --cli`, `bin/mxtcli`, or `./gradlew -q cli`
- **Setup guide & tool reference:** [Agent & MCP Guide](documentation/agent-mcp-guide.md)
- **Bundled Bosch-FR tuning skill:** [mxt-ecu-tuner/SKILL.md](documentation/skills/mxt-ecu-tuner/SKILL.md)

</details>

## For contributors

The architecture is described in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md), testing in [TESTING.md](TESTING.md), and how to regenerate the screenshots, and audit this documentation against the app, in [documentation/maintaining-docs.md](documentation/maintaining-docs.md).

### Private MED17 test data

The MED17 XDFs, stock BINs and Dyno Spectrum logs that the regular suite reads
are private. They live in `TracqiTechnology/me7-internal` under
`mxt-fixtures/med17-test-data`, and every Gradle test run copies them into
`example/med17/` and `src/test/resources/logs/` after checking each file against
`tools/private-test-data/med17-test-data-v1.json`. Those paths are git-ignored.

With access, clone me7-internal next to mxt (or pass its path):

```sh
./gradlew test -PmxtInternalFixtures=/path/to/me7-internal
```

Without it, tests that need the data are skipped, and everything else still runs.
Pull requests from this repository run with the data required; pull requests
from forks run without it, and a separate "Fork view" job checks that the tests the
change needs pass that way.

### Contributor fixture checks

Public attachments from [Volvo ME7 #89](https://github.com/TracqiTechnology/MxT/issues/89) and [MED9 #93](https://github.com/TracqiTechnology/MxT/issues/93) have a separate, SHA-256-pinned regression suite:

```sh
python3 tools/fixtures/fetch_contributed.py
./gradlew contributedFixtureTest
```

Downloads stay under `build/contributed-fixtures`; source URLs and hashes are in `tools/fixtures/contributed.json`. PR CI runs this suite alongside the normal platform regressions.

<details>
<summary>What the contributed fixtures cover</summary>

The four actual A2Ls yield 7,540 (D9156), 7,485 (D915A 41W200), 8,051 (D915A N43J050), and 8,774 (D915E) calibration definitions. Tests cover all supported VALUE/CURVE/MAP characteristics, XDF export/reimport, encoding metadata, and address bounds. VAL_BLK/ASCII characteristics remain unsupported. Matching BINs were not supplied in #93, so this does not verify decoded calibration values against those ECU versions.

D915C N46A510 is a binary WinOLS KP file despite its `.a2l` filename. Rename a copy to `.kp` and open it through the WinOLS KP workflow. Its counted v2 records yield 10,123 address hints and 8,451 full definitions. Fixture tests verify the encoding metadata and use an explicitly synthetic BIN to check signed values, mixed axis widths, big-endian storage, column-major maps, identity writes, and localized edits. A matching N46A510 BIN is still needed for real calibration-value validation.

The contributed Volvo `2350WRHJ` XDF / `VVT16` BIN pair passes byte-identical MLHFM writes and localized cell edit/readback checks, including signed airflow values. Its 129 voltage labels are empty and decode as zeros, so MAF correction is blocked until a definition with verified voltage breakpoints is available. Horizontal curves with valid axes are normalized for calculation and restored to their original layout for writing. Tests of valid horizontal axes use explicitly synthetic breakpoints, not inferred Volvo calibration data. These checks establish file handling, not vehicle or flashing validation.

</details>

---

*MxT is free software. It comes with no warranty. If you send 25 psi into a motor that can handle 15 psi because you didn't read the output, that's between you and your engine builder.*

*Built with mass quantities of coffee by [TracQi Technology](https://github.com/TracqiTechnology).*
