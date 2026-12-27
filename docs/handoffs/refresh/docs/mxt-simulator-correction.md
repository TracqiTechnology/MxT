# Simulator: run the binary faithfully, show every signal, measure both halves

Repository: TracqiTechnology/MxT, branch `develop` (written against `4475b2ca`). The findings behind each item, with file and line, are in `mxt-simulator-audit.md`.

Part 1 (items 1 to 7) closes the gaps in what exists. Part 2 (items 8 to 14) widens what is simulated. Do Part 1 first.

## Goal

The simulator is there to help tune and validate a binary before it is flashed. That needs three things it does not have yet:

1. **The ECU half runs the actual binary.** Every map and constant the modelled functions use comes from the BIN, or the screen says it did not.
2. **Every simulated signal can be seen.** Ignition, airflow, fuel, boost control and torque, as channels beside the car's real logs.
3. **Each half is measured on its own.** How closely the ECU model reproduces what the real ECU logged, and how closely the engine model reproduces what the sensors logged.

The simulator screen's layout stays as it is. Do not redesign it.

## Approach

- **ECU half:** a model of the Funktionsrahmen's functions that reads the BIN through the car's definitions. This is what exists. Keep it and close the gaps below.
- **Engine half:** a mean-value engine model fitted to the car's own logs. This is also what exists. Keep it and make the weak parts physical.
- **Not this:** no 1D wave-action or 3D CFD solver in the app, and no firmware emulation. They need geometry and turbo maps a tuner does not have, and they describe a generic engine instead of the car in the logs.

## Work, in order

### 1. Say what came from the BIN

- For every map and scalar the simulator uses, record one of: read from the BIN (definition name and address), defaulted (the constant used), or not modelled.
- Show it on the simulator screen as a coverage line with a list behind it, for the base and the candidate BIN.
- Mark any figure that depends on a defaulted input.
- No default may be used without appearing in that list.

Check: load a definition set with KFLDRQ2 and KFPBRK removed. Both appear as defaulted with their values, and the boost and load figures are marked.

### 2. Run the boost controller as the ECU does

- Make the controller's cycle time a constant per ECU family, taken from that family's Funktionsrahmen, and step the controller at it. ME7 is stepped at 20 ms today; its Funktionsrahmen gives 50 ms. MED17 already uses 50 ms. MED9 uses 20 ms and needs checking.
- Read from the BIN instead of assuming: UMDYLDR, LDDIMXN, LDDIMNN, KFLDIOPU and TVLDMX.
- Remove the cap that holds KFLDRQ2 to 0.6 × the P-gain inside the P-term. If KFLDRQ2 then exceeds the P-gain on a stock BIN, the scaling of one of the two definitions is wrong: fix that.
- State on the screen that the learned I-limit adaptation is taken as zero.

Check: a test that steps the controller on a fixed deviation trace gives the same I-term after one second at 10 ms, 20 ms and 50 ms plant steps.

### 3. Read the maps that are left out

- KFDLULS, so a run shows where the overboost cut would act.
- LDRXNZK where the logs show the knock fallback active.
- KFURL and KFPRG at the cam angle the logs show at full throttle by rpm, as the WDKUGDN calculation already does.
- Leave KFVPDKSD and KFVPDKSE as they are. The simulator takes their ratio as 1, and the logs bear that out with the throttle open under boost (`Me7StyleSimulatorAdapter.kt:127-129`). They are needed once part throttle is simulated, not for a full-throttle pull.

Check: with KFDLULS lowered until the simulated overshoot passes it, the run shows the cut and the engine speed where it starts.

### 4. Measure the ECU half against the logs

New. The logs hold what the real binary computed, so they are the test of whether the model runs that binary.

- **ECU replay:** feed a logged pull's sensor inputs (rpm, pressures, temperatures, pedal) into the ECU model alone, with no engine model, and compare its outputs with the logged ECU variables: requested load, manifold and boost setpoints, wastegate duty, ignition angle, lambda target, injection time.
- Report the error per signal on the screen, next to the existing past-revisions figure.
- **Engine replay:** the reverse. Feed the logged duty, ignition and fuelling into the engine model alone and compare boost, load, airflow, lambda and knock with the logged sensors.
- Keep the existing closed-loop past-revisions check as the third figure.

Check: with a deliberately wrong controller cycle, the ECU replay error for wastegate duty rises and the engine replay error does not.

### 5. Show every signal

- Every quantity the two models compute is a channel, named as the same quantity is named in the car's logs.
- Add the ones not computed today: injection time, injector duty, fuel flow, MAF voltage, throttle angle, cam angle, the controller's P, I and D parts and its mode, expected knock retard, exhaust temperature.
- The simulated base pull and candidate pull open in the Plotter as logs, beside the car's real pulls, with the Plotter's own channel picker and panes. `PullSimulationResult.toMe7LogMap` and `toMed17LogMap` already build such a log and are not used by the app yet: extend them to carry every channel.
- The simulator screen keeps its four tabs and gains one action: open this run in the Plotter.

Check: a simulated pull and a real pull of the same revision overlay in one Plotter pane for boost, duty, ignition, lambda and injection time.

### 6. Make the engine model's weak parts physical

- **Wastegate:** replace the straight line over duty with the boost-by-duty curve per rpm that Boost Control already measures from the logs, corrected to 20 °C. Keep the fitted spool rate and time constant for the dynamics.
- **Vehicle:** pass the car's dyno setup from the Plotter (mass, drag, gearing, tyres) instead of the platform preset.
- **Knock:** take the expected retard off the simulated ignition angle, so torque falls where the logs say the engine knocks.
- **Lambda and exhaust temperature:** use logged exhaust temperature where the car logs it; otherwise keep the estimate and list it as an estimate in the coverage of item 1.

Check: on a car with a non-linear wastegate, a KFLDRL fitted by Boost Control lowers the simulated boost error. On the linear model it could not.

### 7. Keep accuracy measured

- A test that runs the three figures of item 4 over the private fixture corpus and fails when any of them grows past a stored value.

## Part 2: widen what is simulated

A run today is one full-throttle pull, in one gear, at one intake temperature. Fuel exists only as a ratio between two BINs and ignition is one table lookup. Items 8 to 14 change that, in order. Two rules hold for all of them:

- **Formulas come from that ECU's Funktionsrahmen.** Every new ECU output is scored by the ECU replay of item 4 against the logged variable.
- **New things on the screen are designed in the prototype first.** Build the computation and its tests. Do not lay out new screen elements from this document. The prototype's Simulate page holds a first design for items 8 and 11 (the checks, the accuracy bands and the marking of where a run leaves the logs). Build the screen from it once the owner has approved it.

### 8. Sweep the conditions and judge the draft

Validation needs the worst case, not one pull.

- Run the candidate over a set of conditions on the same fitted engine model (`SimulationConditions`). Default set: every combination of intake temperature (reference, 0 °C, −15 °C, 45 °C), ambient pressure (reference, 850 mbar, 1040 mbar) and gear (each one the screen offers), which is 60 runs with five gears. Cold air at high pressure is the dense corner; −15 °C and 1040 mbar were added on 27 December.
- For each check, report pass or fail, the worst value, and the conditions it occurred in.
- Use the limits the highlights already use (`buildHighlights`) or the BIN's own limit. Add no new thresholds.
  - Boost more than 120 mbar over the setpoint.
  - Overboost cut reached (KFDLULS, item 3).
  - Throttle closes on boost over the request (`throttleClosesRpm`).
  - Torque monitor: the torque the monitor works out from load is over what it permits at some pedal position (added 27 December; item 8a).
  - I-term held at KFLDIMX for more than 35 % of the pull with boost short of the request.
  - Lambda more than 0.04 leaner than target.
  - A cell where heavy knock retard is expected (knock risk high).
  - Requested load capped by the torque structure (`torqueCappedSteps`).
  - After item 9: injector duty reaches 100 %, and MAF voltage reaches the top of MLHFM.
- The list informs. It does not block a write or an export.
- The gear cases need the car's own gearing (item 6).

Check: a draft with KFLDIMX lowered far enough fails the I-term check, and the result names the conditions where it was worst. A draft identical to its base gives the same result as the base.

### 8a. The torque monitor check (added 27 December)

The simulator has no model of the torque monitor, though Torque & Timing has one (`core/src/main/kotlin/domain/model/me7/TorqueMonitor.kt`). A car that made its power on a very cold day had its throttle cut, and nothing in a simulated pull could have shown it.

- **What the ECU does** (ME7, from the function text's description of the permitted-torque limit): the monitor works out the engine's torque from load with a map of its own (KFMI_UM), and compares it with what the pedal permits (KFMPED_UM and its offset map). KFMIZUFIL and KFMIZUOF limit the request so that the monitor has no cause to respond.
- **The check.** For each pedal position and engine speed: the driver's request (KFPED), the load KFMIRL asks for it, the monitor's torque for that load, and what the monitor permits. Report the worst case, in points of torque over or clear, with the pedal position and engine speed.
- **It reads the candidate BIN and needs no engine model**, so it runs even when the car has no logs. Inside a simulated run, use the load the run reached in place of the load asked for, and the timing the run used, so boost over the request and a cold day's full timing both count.
- **Build it on `TorqueMonitor`**, which already compares each monitoring map with KFMIOP and with the monitor's limits and cites the monitor's functions. How the monitor weights ignition efficiency, its filter and its response time were not read for this note. ME7 first; MED17 and MED9 after their own function texts.
- **Torque & Timing already keeps KFMI_UM in step with a KFMIOP it writes.** The check is for a file that arrives otherwise, such as an imported BIN, and for KFMIZUFIL and KFMIZUOF opened past what the monitor permits.

Check: a file whose KFMIOP load axis was stretched with KFMI_UM left alone fails at part pedal and passes at full pedal; the same file with KFMI_UM re-spaced passes. A stock file passes at every pedal position.

### 9. Fuel as the ECU commands it

Fuel is computed only as how much more the candidate commands than the base (`FuelingPlantModel.commandedFuelRatio`). Injection time never exists, so a run cannot show the injectors running out.

- Compute injection time as the ECU does, from measured load, KRKTE, the lambda target, FKKVS, the trims and TVUB. `commandedFuelRatio` already holds the core of it. Injector duty follows from injection time and engine speed.
- Compute MAF voltage by reading MLHFM backwards at the simulated airflow (`mlhfmVoltageForFlow` exists).
- Keep the lambda prediction as it is. It is anchored to the trims the car measured on the base revision.
- Port injection first: ME7, Motronic and the port side on MED17. Direct injection (MED9, the direct side on MED17) needs rail pressure for injection time. Until that is modelled, list injection time there as not modelled in the coverage of item 1.
- The logs carry injection time (`ti_b1`) and MAF voltage (`uhfm_w`). The loader reads both and the simulator uses neither. Score the two new outputs against them.

Check: on a revision whose logs hold injection time, the ECU replay reports its error. Raising the load request until duty passes 100 % fails the injector check of item 8.

### 10. Ignition as the ECU computes it

Timing is one lookup in KFZW (`ClosedLoopEngineSimulator.kt:541-543`).

- Follow the ECU's own path. On ME7: ZWGRU gives the base angle, ZUE adds the warm-up and knock angles, the torque functions may move it, and it is limited before output. Torque interventions stay out: list them as not modelled.
- Use KFZW or KFZW2 by the cam state the logs show at each engine speed, as the Knock page already does (`KfzwKnockOverlay`, `CamTiming`). The same for KFZWOP and KFZWOP2.
- Apply the temperature corrections that path holds, at the pull's intake and coolant temperature.
- The expected knock retard comes off as in item 6.
- Score the angle before knock retard: logged angle plus logged mean retard, as `KnockHistory` already forms it.
- Knock expectation: add measured lambda and ethanol content as inputs where the car's pulls differ in them. Where they do not, say that the expectation does not account for them. Do not assume an effect.

Check: on a car whose logs show the cam switched over part of the pull, the ECU replay's ignition error is smaller with the cam-switched map than without it.

### 11. Show how far to trust a run

- **Accuracy per signal.** The held-out check reports boost and load above 3,500 rpm (`HeldOutAccuracy`). Add wastegate duty, lambda or trim, ignition angle and pull time. `BacktestReport` already computes duty, trim and pull time for one pull.
- **Outside the logs.** For every step of a run, record whether each part of the engine model had logged samples where it was read: the turbo at that engine speed and duty, the air model at that speed, the fuel grid in that cell, knock near that speed and load. The fits know this already and discard it (`veObserved`, the weight test in the fuel grid, `untried` in `KnockHistory`). The turbo fit keeps no such record: add the duty range logged around each engine-speed knot.
- A sweep case of item 8 at a temperature or pressure no log comes near is marked the same way.
- On the screen, as designed in the prototype: accuracy as a band on the charts, coverage as a marked region.

Check: a candidate that asks for more boost than any logged pull made is marked as outside the logs from the engine speed where it leaves them.

### 12. Intake temperature through the pull

A what-if pull holds intake temperature constant (`SimulationConditions.iatC`). In the logs it rises through a pull, and it drives the load limit (KFTARX), the knock expectation and the wastegate.

- Fit how intake temperature moves through a pull from the car's own pulls.
- Use it in what-if pulls. The intake temperature entered becomes the temperature at the start of the pull.
- Logs without intake temperature (`iatLogged` false) take no part in the fit. With too few pulls, keep the constant and list it in the coverage of item 1.

Check: a what-if pull started at a logged pull's first temperature follows that pull's logged temperature within the error the fit reports.

### 13. Test the calibrators against an engine with a known answer

Needs items 5, 6 and 9: every channel in the simulated log, the non-linear wastegate, and MAF voltage.

- Build an engine model by hand with a planted answer: a wastegate curve that is not a straight line over duty, and a MAF curve that reads off by a known amount. The planted values are the expected values (TESTING.md: expected values never come from MxT's own math).
- Generate pulls from it with `toMe7LogMap` and `toMed17LogMap`, run Boost Control's fit and the open-loop MAF correction on them, write the result, and simulate again. The closed-loop MAF correction needs part throttle (item 14).
- Assert that the boost error and the trim fall in each round, and that the written maps approach the planted answer.
- This is a test only. Offering the same loop to the user is not part of this correction: simulated logs must never be filed with a car's real logs, and that needs a design first.

Check: with the calibrator's correction reversed in sign, the test fails.

### 14. Replay a real drive

The largest item, and an outline only. Write a short design note before any code: the functions on the path, and the logged variable that scores each.

- **Goal:** run the candidate BIN over a logged drive (pedal, gear and engine speed over time, not only full-throttle pulls), to see part-throttle load, trims and throttle before flashing.
- **Engine speed comes from the log**, as `replayPullOverLoggedRpm` does for pulls. No vehicle model is needed.
- **ECU half:** the torque request path from pedal to requested load, in place of today's shortcut (LDRXN × KFTARX taken as the request, `Me7StyleSimulatorAdapter.kt:44-90`). On ME7 that runs from MDFAW (the driver's requested torque) to MDFUE (the air charge setpoint from requested torque). Then KFVPDKSD and KFVPDKSE in the boost setpoint, the throttle maps, and closed-loop lambda with its trims.
- **Engine half:** the air model is fitted on open-throttle samples when there are enough (`fitAirflowPlant`). Part throttle needs it fitted over manifold pressure as well as engine speed.
- **Scored by** the ECU replay and the held-out check, on drives instead of pulls.

Check: on a held-out revision, the replay of a logged part-throttle drive predicts requested load and short-term trim more closely than assuming the revision drives like the one before it.

## Not covered

The MED17 and MED9 adapters have not been compared with their own Funktionsrahmen. Only ME7's boost controller, setpoint path and ignition overview were read. Before an item is built for MED17 or MED9, read that ECU's module first.

## Docs, in the same pull requests

Order: app, then screenshots, then docs. The simulator has no section in the guides yet; add one when item 5 lands.
