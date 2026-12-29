# Replaying a whole drive (design note, no code yet)

Goal: run a candidate BIN over a logged drive, part throttle included, and see requested load, throttle and fuel trim
before flashing. Today's replay covers full-pedal pulls only. This is item 14 of the simulator correction in the
[refresh handoff](handoffs/refresh/README.md). ME7 only: the MED17 and MED9 adapters have not been compared with their
own function descriptions.

## Inputs

Time, engine speed (`nmot`), gear (`gangi`), pedal (`wped_w`) and the usual sensors (barometer, intake and coolant
temperature), all taken from the log. Engine speed comes from the log as in `replayPullOverLoggedRpm`, so no vehicle
model is needed.

## ECU half: functions on the path, and what scores each

| Step | ME7 function | Works out | Scored against |
|---|---|---|---|
| Driver's torque request | `MDFAW` | requested torque from pedal and engine speed | `mrfa_w`, then `milsol_w` |
| Air charge for that torque | `MDFUE` | requested load | `rlsol_w` |
| Boost setpoint | `LDRPLS`, with `KFVPDKSD`/`KFVPDKSE` | pressure ratio left to the throttle | `plsol_w` |
| Manifold setpoint and throttle | `FUEDK` | `pssol_w`, throttle angle | `pssol_w`, `wdkba` |
| Lambda target and control | `LAMBTS`, `LRS` | target lambda, short-term trim | `lamsbg_w`, `fr_w` |

This replaces today's shortcut, which takes LDRXN × KFTARX as the request
(`Me7StyleSimulatorAdapter.candidateLoadTarget`). The throttle maps and the lambda controller have not been read for
this note; read each in the function description before writing its code.

## Engine half

`fitAirflowPlant` fits the air model on open-throttle rows when there are enough. Part throttle needs it fitted over
manifold pressure (`ps_w`) as well as engine speed, scored against `rl_w`. Trims come from the difference between the
fuel the BIN's maps meter and what the fitted engine takes, scored against `fr_w` while the controller is active.

## Scoring

The same two replays and the same held-out check as for pulls, on drives: errors per signal over all rows with the
signal logged, split into part and full throttle so that pulls do not drown the rest.

Acceptance: on a held-out revision, the replay of a logged part-throttle drive predicts requested load and short-term
trim more closely than assuming the revision drives like the one before it.

## What a log needs

`wped_w`, `gangi`, `mrfa_w`, `milsol_w`, `rlsol_w`, `rl_w`, `ps_w`, `fr_w`. Where a channel is missing, the step it
scores shows no figure; nothing stands in for it.
