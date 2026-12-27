# MxT simulator: how closely it runs the binary, and how good the engine model is

Audit of `develop` at `4475b2ca`. Read: the simulator in `core/src/main/kotlin/domain/model/simulator/`, the ME7 adapter and controller law in `core/src/main/kotlin/ecu/shared/`, and the ME7 Funktionsrahmen's LDRPID and LDRPLS modules. Nothing was built or run.

## Verdict

The simulator does read the real binary and it does run the boost controller in the Funktionsrahmen's form. It is not yet a faithful run of the binary, for three reasons:

1. When a map is missing from the definitions it uses a built-in number instead and says nothing.
2. Several constants that decide how the boost controller behaves are assumed, not read.
3. Some maps MxT itself writes are not read at all.

The engine model is reasonable inside the range the logs cover, because it is fitted to the car's own pulls and checked against past revisions. Its weakest part is the wastegate, which it treats as linear in duty.

## What it does today

- **Scope:** one full-throttle pull in one gear, stepped every 20 ms, base BIN against candidate BIN.
- **From the binary:** about 50 maps and scalars, found through the car's Setup assignments, then the profile, then the Bosch name (`EcuCalibrationSnapshot.kt`). Torque and load (KFMIOP, KFMIRL, LDRXN, KFTARX, KFLDHBN), VE (KFURL, KFPRG, KFPBRK), boost control (KFLDRL, KFLDIMX, LDIATA, the gain maps), fuelling (MLHFM, KRKTE, TVUB, FKKVS, LAMFA, KFLBTS), ignition (KFZW, KFZWOP).
- **ECU logic per step** (`ClosedLoopEngineSimulator.stepOnce`): requested load, manifold and boost setpoints, the boost controller with its I-limit and KFLDRL, measured load, lambda and trim, ignition and knock risk.
- **Controller law** (`BoschPidLaws.velocityPer100Step`): P = (Q0 − Q2) × deviation, I from the previous deviation, D on its change, with a dynamic and a quasi-stationary mode. This matches the Funktionsrahmen.
- **Engine model** (`EnginePlantCalibrator`): turbo, air, fuel, knock and vehicle, each fitted from the car's logs. The turbo and the knock picture also learn from older revisions.
- **Accuracy check** (`PlantBacktestValidator`): each recent revision is predicted from the ones before it and compared with its real pulls. The screen shows the median boost and load error, against "nothing changed" as the baseline.

## Findings: running the binary

Ranked by how much each one can move a result.

| # | Finding | Where | What to do |
|---|---|---|---|
| 1 | **Silent defaults.** A map the definitions do not hold is replaced by a constant: gains 5.5 / 4.5 / 0.6, stationary gains as 0.35 × dynamic, KFURL 0.106, KFPRG 70, KFPBRK 1.016, timing 10°, best timing as base + 6°, load target 185 %. The screen does not say so. | `Me7StyleSimulatorAdapter.kt:67, 193-209`; `EcuCalibrationSnapshot.kt` (`kfurlFallback`, `kfprgFallback`); `Me7Simulator.kt:138`; `ClosedLoopEngineSimulator.kt:541-543` | Show coverage per map: read from the BIN (definition and address), defaulted, or not modelled. Mark every figure that rests on a default. |
| 2 | **Controller cycle on ME7.** The ME7 controller is stepped as a 20 ms task. The Funktionsrahmen places LDRPID in the 50 ms raster and gives 0.05 s as its sample time. At 20 ms the integral builds 2.5 times faster than the ECU's, and the D-term sees changes 2.5 times smaller. The MED17 adapter already uses 50 ms; MED9 uses 20 ms and is unverified. | `Me7StyleSimulatorAdapter.kt:231`; `ClosedLoopEngineSimulator.kt:24`; `Med17SimulatorAdapter.kt:253`; `Med9Module.kt:79` | Make the cycle a per-ECU constant taken from that ECU's Funktionsrahmen, and run the controller at it. |
| 3 | **Controller constants assumed.** Not read from the BIN: the dynamic-mode threshold UMDYLDR (replaced by the larger of 50 mbar and 6 % of the setpoint), the I-limit margins LDDIMXN and LDDIMNN (the I-term is clamped at KFLDIMX itself, floor 0), the altitude correction KFLDIOPU, and the duty ceiling TVLDMX (fixed 95 %). The D-gain is also capped at 0.6 × the P-gain inside the P-term, which departs from the BIN wherever KFLDRQ2 is larger. | `ClosedLoopEngineSimulator.kt:429, 466-469`; `Me7StyleSimulatorAdapter.kt:219` | Read them. Where the cap on Q2 was added because Q2 came out larger than Q0, check the scaling of those two definitions instead. |
| 4 | **Maps that are left out.** KFDLULS (overboost cut) and LDRXNZK (the load limit under knock fallback) are not read. Nor are KFZW2 and KFZWOP2, or the throttle maps. KFVPDKSD/E is taken as 1, so a Throttle Handoff write changes nothing in a run. For the one case simulated that is right: the code notes that the logs show the boost and manifold setpoints equal with the throttle open under boost. | `Me7StyleSimulatorAdapter.kt:127-129`; `EcuCalibrationSnapshot.kt:773` | Read KFDLULS and LDRXNZK. KFVPDKSD/E is needed once part throttle is simulated, not before. |
| 5 | **Cam angle ignored.** KFURL and KFPRG are always read at their first cam row. | `Me7Simulator.kt:87-126` | Use the cam angle the logs show at full throttle by rpm, as the WDKUGDN calculation already does. |
| 6 | **Requested load is a shortcut.** LDRXN × KFTARX, capped by KFMIRL and KFMIOP only above 3,000 and 3,200 rpm and only when they differ by 3 to 5 %. There is no pedal map and no torque request path. | `Me7StyleSimulatorAdapter.kt:44-90` | Acceptable for full-throttle pulls. Replace the rpm and percentage thresholds with the real comparison. |
| 7 | **Knock does not feed back.** Timing is KFZW as written. Expected knock is listed, but it does not pull timing or torque in the run, so adding timing where knock is expected shows more power. Intake and coolant timing corrections are not applied. | `ClosedLoopEngineSimulator.kt:541-552` | Take the expected retard off the simulated timing. |
| 8 | **Lambda target leans on an estimate.** The target is the logged one plus the change in LAMFA and KFLBTS, and exhaust temperature is a fixed formula that decides when KFLBTS applies. | `ClosedLoopEngineSimulator.kt:499-508` | Use logged exhaust temperature where the car logs it. |

Not modelled and not knowable from a BIN: the I-limit adaptation the ECU learns while driving. The simulator should say it assumes none.

## Findings: the engine model

| # | Finding | Where | What to do |
|---|---|---|---|
| 1 | **Wastegate is linear in duty.** Held boost is spring pressure plus a gain times duty, per rpm. A real wastegate is S-shaped over duty, which is the reason KFLDRL exists. A KFLDRL edit is therefore judged against the wrong engine. | `TurboDynamics.kt:28` (`gateBoostMbar`) | Use the boost-by-duty table that Boost Control already measures from the logs as the steady-state curve, and keep the fitted spool rate and time constant for the dynamics. |
| 2 | **Vehicle is a default car.** Mass, drag and gear ratios come from one preset per platform: B5 S4 for ME7 and Motronic, RS3 for MED17, Golf R/S3 for MED9. The car's own dyno setup from the Plotter is not passed in. Power, torque and pull time are for the preset car. | `PlantSimulationGateway.kt:88`; `EnginePlantCalibrator.kt:36-40` | Pass the car's dyno setup. |
| 3 | **"True" load inherits the MAF.** Engine load is the base BIN's own VE model times a per-rpm correction from the logs. On a MAF car the logged load carries that revision's MLHFM error. | `EnginePlantModel.kt:108-155` | Fine for base-against-candidate. Say so beside absolute figures. |
| 4 | **Torque model is simple.** Torque per % load by rpm, times an analytic spark-efficiency curve. No lambda efficiency, and the ECU's own efficiency curve is not read. | `EnginePlantModel.kt:366-418` | Low priority. |

## What is sound

- Maps come from the car's real BIN through the car's own definition assignments.
- The controller's structure, its two modes and the KFLDRL and KFLDIMX path follow the Funktionsrahmen.
- The engine model is fitted per car, warns when the logs are thin, and is scored on revisions it has not seen.

## Not checked

- The MED17 and MED9 adapters against their own Funktionsrahmen. Only ME7's boost controller and setpoint path were compared.
- Measured accuracy. Nothing was run, so there is no figure here for how far the simulator is off on real logs.

## Suggested order

1. Coverage per map on the screen (binary finding 1). Without it nobody can tell a faithful run from a defaulted one.
2. Controller cycle per ECU (2), then the controller constants (3).
3. KFDLULS and LDRXNZK (4).
4. Measured wastegate curve in the engine model (engine finding 1).
5. The car's dyno setup (engine finding 2).
6. Knock feedback (7) and cam angle (5).
7. A test that runs the held-out check over the private fixture corpus and fails when the error grows, so accuracy is measured on every change.
