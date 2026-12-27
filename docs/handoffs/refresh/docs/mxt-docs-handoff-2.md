# MxT documentation refresh, part 2: handoff

Screenshots, plots and workflows in every document the README links to. Written Dec 20 2026 against `develop` at `bd47c277`.

Part 1 (the README rewrite and first audit, `claude/mxt-docs-audit.md`) landed on Dec 20 as #374: the README, the guides' first corrections and the agent documents, with the README's screenshots taken by the harness and no videos. This part covers what #374 left: 79 older screenshots, the charts, and the workflows the guides still described the old way.

**Review page:** https://claude.ai/artifact/4wWmt1ha6CxScmit3nwKwL shows each document as it will read, with a card wherever a screenshot is still to be captured.

**Comes with** `MxT-docs-refresh-2.zip`, to unzip over a checkout of that commit. It holds the finished parts: the redrawn charts, the guide text, the picture references and alt text, and a new check. What is left needs the running app, and is specified here.

## Done when

```bash
python3 scripts/check_doc_images.py --older-than 2026-12-08   # 0 problems, 0 screenshots older
python3 scripts/check_doc_links.py                            # 0 broken
./gradlew test                                                # unchanged
```

Straight after the zip is applied the first command reports 20 pictures that do not exist yet, 25 files no document shows and 48 screenshots that predate the customer and car rail (it landed on Dec 7; `--older-than 2026-12-08` lists what was last committed before the day after). That list is the work.

## Why

- **79 of the harness's screenshots predate the customer and car rail.** They show the old rail with its platform switch, Load Logs buttons and no draft bar. Re-running the harness replaces their chrome, but several were set up to show an empty state or a screen with no draft, which is the wrong picture for a guide.
- **Guide screenshots and README screenshots show different cars.** The README's follow *2000 Audi S4 551M*; the guides' come from the harness's first block.
- **Whole features have no picture:** Injector Scaling, FKKVS, the knock overlay, the Alpha-N Diagnostic, the LDRPID outputs, the Optimizer's tabs, the start screen, a quick car, the Logger.
- **The MED9 and Motronic workflows show nothing**, although 29 screenshots of those ECUs are generated and committed.
- **The MED17 guide borrows two ME7 pictures** for PLSOL.

## In the zip (do not redo)

| File | What changed |
|---|---|
| `scripts/generate_charts.py`, `documentation/images/charts/*.png` | The five hardware charts redrawn in the design system: thin horizontal bars, one hue, the value at each tip, Chakra Petch, Schibsted Grotesk and JetBrains Mono. The load and horsepower chart had two y-axes; it is now two panels. The old script named a font file that is no longer bundled and could not run. |
| `documentation/me7-calibration-guide.md` | New sections **FKKVS (Beta)** and **Knock overlay (Beta)**. Usage rewritten for Injector Scaling, KFMIOP, KFMIRL, KFVPDKSD and LDRPID. PLSOL and both Iterate steps follow the revision's logs and the draft. Picture references for every shot below. |
| `documentation/med17-calibration-guide.md` | The same for KFLMIOP, KFLMIRL, PLSOL and LDRPID; its own PLSOL pictures; a picture for the strategy choice. |
| `technical/med9/med9-tuning-workflow.md`, `technical/motronic/motronic-tuning-workflow.md` | Six pictures each, at the sections that describe those screens. |
| `README.md` | Four pictures: the start screen, a quick car, the Plotter's channel list, the Logger. |
| `scripts/check_doc_images.py` | New. Fails on a picture that is missing, a file no document shows, or a picture without alt text; `--older-than` lists screenshots a UI change left behind. |
| `documentation/maintaining-docs.md` | The rules for a documentation screenshot, the chart script, the new check. |

Every documentation picture now has alt text. The charts' alt text carries their numbers.

## What you do

### 1. One car per ECU family

Every screenshot a document shows uses its family's car, so the rail reads the same customer and car in every picture.

| Car | |
|---|---|
| A | ME7 demo car: customer You, car 2000 Audi S4 551M (example/me7/bin/8D0907551M-0002.bin with example/me7/xdf/8D0907551M-20190711.xdf), the ME7Logger logs of example/me7/logs/me7 filed on R0, R0 marked on the car. This is the car captureReadmeWorkflow() already builds. |
| B | MED17 demo car: customer You, car MED17 404E (the private 404E BIN and XDF), DS1 strategy, the private DS1 logs filed on R0. This is the car captureReadmeMed17Calibration() already builds, plus logs. |
| C | MED9 demo car: customer You, car Golf V GTI 2.0 TFSI (example/med9), the generated MED9 logs on R0. |
| D | Motronic demo car: customer You, car 1.8T AGU (example/motronic), its example logs on R0. |

If a tab cannot work on car A's files (the first harness block uses the 16-bit KFZW BIN and the 20170411 XDF), keep those files for that capture but name the customer and car the same, and say so in the PR.

### 2. What every screenshot shows

- A **draft is open** on every Calibration screen: the draft bar shows, and write buttons name R1.
- The **logs are read** on every screen that uses logs: data in the charts, the logs bar naming the logs. No empty states.
- **One subject.** A dialog is open only where the shot list says so.
- **1480 x 1080**, dark theme, the whole window.

### 3. New captures (20)

| ID | File under `documentation/images/` | Car | Used in | What it shows |
|---|---|---|---|---|
| R-01 | `workflow/start.png` | A | README · Quick start | Start screen, Who are you working with?: the customer You in the list, and under Without a customer the rows Open a BIN, Open a log and Unfiled. No dialog open. |
| R-02 | `workflow/quick-car.png` | - | README · Quick start | A car just made with Open a BIN from 8D0907551M-0002.bin. Copy the BIN and its XDF into one folder first, so that MxT finds the definition. Calibration open, draft bar R1 DRAFT · From R0, the rail showing Unfiled, and the one-time notice that MxT copied the file in as R0. |
| R-06 | `workflow/me7-plotter-channels.png` | A | README · step 3 | Plotter as R-05 with the Channels dropdown open: the filter field, two categories expanded, one channel's Add to choices showing. |
| R-14 | `workflow/me7-logger.png` | A | README · Logger | Logger mid-recording (the replay the harness already uses for logs/logger_*): Live Data tab, the line 'Logs go to R0', Stop enabled. |
| M-03 | `injector_scaling.png` | A | ME7 · Fueling · Injector Scaling | Fueling, Injector Scaling sub-tab after Calculate: stock and new injector filled in, the KRKTE scale factor and the TVUB table showing, write buttons naming R1. |
| M-04 | `fkkvs.png` | A | ME7 · Fueling · FKKVS (Beta) | Fueling, FKKVS sub-tab with the logs read: FKKVS (Current BIN) beside FKKVS (Proposed), the summary line, Write FKKVS (n cells) to R1. |
| M-20 | `kfmiop_boost.png` | A | ME7 · KFMIOP · Usage | The same state, Boost Comparison sub-tab. |
| M-24 | `kfzw_knock.png` | A | ME7 · KFZW/2 · Knock overlay (Beta) | KFZW, Knock sub-tab with the logs read: the summary line, the grid in green, amber and red, the 1.0× KR and 1.25× Safe choices. |
| M-26 | `kfvpdksd_table.png` | A | ME7 · KFVPDKSD · Usage | KFVPDKSD Table sub-tab: current beside suggested, Write KFVPDKSD to R1. |
| M-28 | `alpha_n.png` | A | ME7 · Alpha-N · Step 2 | WDKUGDN tab, Alpha-N Diagnostic sub-tab with logs that carry mshfm_w and msdk_w: severity, error type and the per-RPM breakdown. |
| M-30 | `ldrpid_kfldrl.png` | A | ME7 · LDRPID · Usage | KFLDRL view with the linearized table and Write KFLDRL to R1. |
| M-31 | `ldrpid_pid.png` | A | ME7 · LDRPID · Usage | PID analysis view: the Measured WOT log diagnostics table. The harness already makes this as draft/ldrpid_pid_551m.png. |
| M-34 | `optimizer_me7_boost.png` | A | ME7 · Optimizer · Step 4 | Boost Control tab on draft R1: current and suggested KFLDRL, Write KFLDRL to R1. |
| M-35 | `optimizer_me7_ve.png` | A | ME7 · Optimizer · Step 4 | VE Model tab: current and suggested KFPBRK. |
| M-36 | `optimizer_me7_pulls.png` | A | ME7 · Optimizer · Step 4 | Pulls tab with every pull and its verdict. |
| D-01 | `med17/strategy_med17.png` | B | MED17 · Choosing a calibration strategy | New car with the 404E BIN chosen: the calibration strategy choice showing Dyno Spectrum DS1, OEM Bosch (experimental) and the recommendation. |
| D-03 | `med17/dual_injection_port.png` | B | MED17 · Dual Injection · Usage | Dual Injection, Port Injector sub-tab with a result calculated. |
| D-07 | `med17/plsol_airflow_med17.png` | B | MED17 · PLSOL → Airflow | PLSOL, Airflow sub-tab at 2.48 L. Replaces the ME7 image this section borrows. |
| D-08 | `med17/plsol_power_med17.png` | B | MED17 · PLSOL → Power | PLSOL, Power sub-tab at 2.48 L. Replaces the ME7 image this section borrows. |
| D-15 | `med17/optimizer_med17_boost.png` | B | MED17 · Optimizer · Step 4 | Boost Control tab, with Import from LDRPID in view. |

### 4. Captures whose state changes (16)

The file name stays; what it shows changes.

| ID | File under `documentation/images/` | Car | Used in | What it shows |
|---|---|---|---|---|
| R-07 | `workflow/me7-calibration.png` | A | README · step 4; ME7 · KFMIOP · Usage | KFMIOP on draft R1, Torque sub-tab, as now, but with a Target (Desired) MAP sensor max above the Current (Analyzed) one (a 4 bar sensor, as the example logs have), so that the rescaled table and load axis differ from the current ones. Write KFMIOP to R1 in view. |
| M-01 | `dialogs/write_confirmation.png` | A | ME7 · Before You Start | KFMIOP on draft R1 with the write confirmation open (Write KFMIOP to R1?). |
| M-02 | `krkte.png` | A | ME7 · Fueling · KRKTE | Fueling, KRKTE sub-tab, draft R1 open. Engine preset for the 2.7 L V6 (six cylinders), injector size 550 cc/min. The calculated KRKTE and Write KRKTE to R1 both in view. |
| M-06 | `closed_loop_mlhfm_filter.png` | A | ME7 · Closed Loop · In MxT | The same tab with the Configure Filter dialog open. |
| M-11 | `open_loop_mlhfm.png` | A | ME7 · Open Loop · In MxT | Open Loop, ME7 Logs tab, Fueling sub-tab, with log_typical_20190105_094614.csv and zeitronix.csv read: requested and actual AFR, and the ME7 log and Zeitronix log named at the bottom. Today this capture is the empty state; it takes over from open_loop_mlhfm_logs.png, which goes. |
| M-16 | `plsol.png` | A | ME7 · PLSOL · Log Overlay | PLSOL, Load sub-tab with the WOT points of R0's logs overlaid (Logged (WOT) in the legend), KFURL filled from them, displacement 2.671 L, the logs bar in view. Today it shows a Load ME7 Logs button and 1.8 L defaults. |
| M-17 | `plsol_airflow.png` | A | ME7 · PLSOL → Airflow | PLSOL, Airflow sub-tab at 2.671 L. |
| M-18 | `plsol_power.png` | A | ME7 · PLSOL → Power | PLSOL, Power sub-tab at 2.671 L. |
| M-21 | `kfmirl.png` | A | ME7 · KFMIRL | KFMIRL on draft R1 after Use in KFMIRL: KFMIRL (Comparison) sub-tab with KFMIRL (Original) beside KFMIRL (Calculated), Write KFMIRL to R1. |
| M-22 | `kfzwop.png` | A | ME7 · KFZWOP | KFZWOP (Comparison) sub-tab on draft R1 with the KFMIOP axis applied. |
| M-23 | `kfzw.png` | A | ME7 · KFZW/2 | KFZW (Comparison) sub-tab on draft R1 with the KFMIOP axis applied. |
| M-29 | `ldrpid.png` | A | ME7 · LDRPID | LDRPID on draft R1, Boost tables, with the WOT logs read: Non-Linear Boost and Linear Boost filled. Today it is the state before any log. |
| D-05 | `med17/fuel_trim_med17.png` | B | MED17 · Fuel Trim · Usage | Fuel Trim on draft R1, Draft view, with the DS1 trim logs read: corrected cells outlined, one cell selected with its inspector, the Write n cells to R1 draft button. |
| D-06 | `med17/plsol_med17.png` | B | MED17 · PLSOL · Log Overlay | PLSOL, Load sub-tab with the DS1 WOT points overlaid and fupsrls_w filled from them. |
| D-12 | `med17/kfzw_med17.png` | B | MED17 · KFZW/2 | KFZW with Multi-Switch open and the DS1 switch maps loaded. |
| D-13 | `med17/ldrpid_med17.png` | B | MED17 · LDRPID | LDRPID on draft R1 with DS1 logs that carry the LDRPID channels (the ones med17/ldrpid_pid_404e.png uses): Boost tables filled. Today it is empty because the example logs lack the channels. |

### 5. Captures to regenerate as they are (34)

Nothing to change beyond rules 1 and 2. Check each one after the run: a capture that comes out empty, or without the draft bar, belongs in the table above.

| ID | File under `documentation/images/` | Car | Used in |
|---|---|---|---|
| R-15 | `configuration.png` | A | README · Details · Unit assumptions |
| R-16 | `med17/configuration_med17.png` | B | README · Details · Log Headers |
| R-17 | `tools/logger_connection.png` | A | README · Details · Data Logger |
| R-18 | `tools/a2l_generator.png` | A | README · Details · A2L → ECU Generator |
| R-19 | `tools/axis_rescaler.png` | A | README · Details · Axis Rescaler |
| R-20 | `tools/ram_sniffer.png` | A | README · Details · RAM Sniffer |
| R-21 | `med9/tools_xdf_generator_med9.png` | C | README · Details · A2L → XDF Generator |
| M-07 | `closed_loop_mlhfm_corrected.png` | A | ME7 · Closed Loop · In MxT |
| M-08 | `closed_loop_mlhfm_derivative.png` | A | ME7 · Closed Loop · In MxT |
| M-09 | `closed_loop_mlhfm_corrected_percentage.png` | A | ME7 · Closed Loop · In MxT |
| M-10 | `closed_loop_mlhfm_corrected_best_fit.png` | A | ME7 · Closed Loop · Iterate |
| M-12 | `open_loop_mlhfm_airflow.png` | A | ME7 · Open Loop · In MxT |
| M-13 | `open_loop_mlhfm_correction.png` | A | ME7 · Open Loop · In MxT |
| M-14 | `open_loop_mlhfm_correction_percentage.png` | A | ME7 · Open Loop · In MxT |
| M-15 | `open_loop_mlhfm_correction_best_fit.png` | A | ME7 · Open Loop · Iterate |
| M-25 | `kfvpdksd.png` | A | ME7 · KFVPDKSD |
| M-27 | `wdkugdn.png` | A | ME7 · WDKUGDN |
| D-02 | `med17/fueling_med17.png` | B | MED17 · Fueling |
| D-04 | `med17/dual_injection.png` | B | MED17 · Dual Injection · Usage |
| D-10 | `med17/kfmirl_med17.png` | B | MED17 · KFLMIRL |
| D-11 | `med17/kfzwop_med17.png` | B | MED17 · KFZWOP |
| D-14 | `med17/optimizer_med17.png` | B | MED17 · Optimizer · Step 4 |
| N-01 | `med9/configuration_med9.png` | C | MED9 · Setting up a MED9 car |
| N-02 | `med9/fueling_med9.png` | C | MED9 · Fueling |
| N-03 | `med9/closed_loop_med9.png` | C | MED9 · Closed Loop and Open Loop |
| N-04 | `med9/kfmiop_med9.png` | C | MED9 · KFMIOP |
| N-05 | `med9/kfzw_med9.png` | C | MED9 · KFZWOP and KFZW |
| N-06 | `med9/ldrpid_med9.png` | C | MED9 · LDRPID |
| T-01 | `motronic/configuration_motronic.png` | D | Motronic · Setting up a Motronic car |
| T-02 | `motronic/fueling_motronic.png` | D | Motronic · Fueling |
| T-03 | `motronic/closed_loop_motronic.png` | D | Motronic · Closed Loop and Open Loop |
| T-04 | `motronic/kfmiop_motronic.png` | D | Motronic · KFMDOPT |
| T-05 | `motronic/wdkugdn_motronic.png` | D | Motronic · KFTLWS |
| T-06 | `motronic/ldrpid_motronic.png` | D | Motronic · LDRPID |

### 6. Already current (10)

| ID | File under `documentation/images/` | Car | Used in |
|---|---|---|---|
| R-03 | `workflow/me7-new-car.png` | A | README · step 1 |
| R-04 | `workflow/me7-logs.png` | A | README · step 2 |
| R-05 | `workflow/me7-plotter.png` | A | README · step 3 |
| R-08 | `workflow/me7-closed-loop.png` | A | README · step 4; ME7 · Closed Loop · In MxT |
| R-09 | `workflow/med17-calibration.png` | B | README · step 4; MED17 · KFLMIOP · Usage |
| R-10 | `workflow/me7-optimizer.png` | A | README · step 5; ME7 · Optimizer · Step 4 |
| R-11 | `workflow/me7-simulate.png` | A | README · step 6 |
| R-12 | `workflow/me7-finish.png` | A | README · step 7 |
| R-13 | `workflow/me7-revisions.png` | A | README · step 7 |
| M-32 | `me7_limits_and_map.png` | A | ME7 · Limits & MAP |

### 7. Delete (25)

No document shows these once the zip is applied. Delete the files, and stop the harness writing them.

| File under `documentation/images/` | Why |
|---|---|
| `closed_loop_mlhfm.png` | the guide uses workflow/me7-closed-loop.png, the same screen |
| `kfmiop.png` | the guide uses workflow/me7-calibration.png, the same screen |
| `optimizer_me7.png` | the guide uses workflow/me7-optimizer.png, the same screen |
| `med17/kfmiop_med17.png` | the guide uses workflow/med17-calibration.png, the same screen |
| `open_loop_mlhfm_logs.png` | merged into open_loop_mlhfm.png |
| `me7Tuner.png` | old hero shot |
| `med17/me7Tuner_med17.png` | old hero shot |
| `k03_compressor_map.JPG` | not used; the K03 map is compressor_maps/K03-1870_EXA.png |
| `xdf.png` | a strip of an old menu bar |
| `med9/kfmirl_med9.png` | not used by the MED9 workflow |
| `med9/kfvpdksd_med9.png` | not used by the MED9 workflow |
| `med9/kfzwop_med9.png` | not used by the MED9 workflow |
| `med9/open_loop_med9.png` | not used by the MED9 workflow |
| `med9/plsol_med9.png` | not used by the MED9 workflow |
| `med9/tools_a2l_generator_med9.png` | not used by the MED9 workflow |
| `med9/tools_axis_rescaler_med9.png` | not used by the MED9 workflow |
| `med9/tools_logger_med9.png` | not used by the MED9 workflow |
| `med9/tools_ram_sniffer_med9.png` | not used by the MED9 workflow |
| `med9/wdkugdn_med9.png` | not used by the MED9 workflow |
| `motronic/kfzw_motronic.png` | not used by the Motronic workflow |
| `motronic/kfzwop_motronic.png` | not used by the Motronic workflow |
| `motronic/open_loop_motronic.png` | not used by the Motronic workflow |
| `motronic/tools_axis_rescaler_motronic.png` | not used by the Motronic workflow |
| `motronic/tools_logger_motronic.png` | not used by the Motronic workflow |
| `motronic/tools_ram_sniffer_motronic.png` | not used by the Motronic workflow |

`captureOtherPlatform` writes one picture per tab and tool for MED9 and Motronic. Either give it the list of tabs to keep, or have it write the others under a test-capture folder.

### 8. Test captures

`scripts/check_doc_images.py` lets these exist without a document: `narrow/`, `components/`, `logs/`, `draft/`, and the files named in its `TEST_CAPTURES`. If you add a test capture, add it there. If you would rather keep test captures out of `documentation/images/` altogether, move them and empty the list.

### 9. Read these passages with the app open

I wrote them from the source and from the two workflow recordings, not from the running app. Correct anything the app contradicts.

- ME7 guide: **FKKVS (Beta)**; **Knock overlay (Beta)**; Injector Scaling step 6 (which results have a write button); KFMIOP usage (the KFMIZUFIL warning and **Sync & Write KFMIZUFIL**); KFMIRL usage (**Use in KFMIRL**); KFVPDKSD usage; the LDRPID paragraphs on **Boost tables**, **KFLDRL**, **KFLDIMX** and **PID analysis** (I gave the tolerance as ±50 mbar).
- MED17 guide: KFLMIOP and KFLMIRL usage outside DS1 scalar mode; the LDRPID paragraph.
- All four guides: each new picture's alt text against the picture you captured.

## Not in this handoff

- **The compressor maps stay.** They are scans of KKK's sheets; redrawing them would mean inventing data.
- **App wording** from the first audit is still open: 22 messages say Configuration where the rail says Setup; the Help buttons in Closed Loop and Open Loop open README anchors (the README carries both as a stopgap); LDRPID's empty state mentions a load button that is gone; the CLI help says `~/.mxt`.
- **Workflow videos.** The two recordings predate the quick car work and were left out of the README.
- **A Plotter guide.** The Plotter has one step in the README and no document of its own.
