# Throttle Handoff: remove the 0 % run requirement

Repository: TracqiTechnology/MxT, branch `develop` (written against `4475b2ca`, "Boost Request, Throttle Handoff and Intake Temp (#417)").

## What is wrong

Throttle Handoff (KFVPDKSD / KFVPDKSE) blocks with **Needs the 0 % run** until the logs hold a full-throttle run at or below 5 % wastegate duty. That requirement is not real. It came from the click-through prototype, which was wrong, and #417 built it.

The calculation does not need a base-spring run. It takes the highest boost reached at each RPM from the revision's full-throttle logs (`Kfvpdksd.parseRatio`: the mean of the largest 5 % of a row's full-throttle samples by ratio) and builds the map from that. Any full-throttle logs give a map. This is what the guide's own Algorithm section says.

The older amber warning on the same page ("Active WGDC detected at WOT … must be calibrated from 0% WGDC … pulls") makes the same claim. The owner has decided it goes too.

## What the page should do

1. **Logs of any wastegate duty calculate straight away.** Boost Chart, the tables and the write band appear as soon as the revision has full-throttle logs. No prompt, no extra click.
2. **No logs shows the ordinary no-logs state** that the other log-fed tabs show, not "Needs the 0 % run".
3. **No active-duty warning.** The amber `kfvpdksd-wgdc-warning` plate and its "Open Boost Control" link are gone.
4. **Keep "Base-spring only (WGDC ≤ 5%)".** The checkbox stays as it is, off by default. It is a choice, not a requirement.
5. **Keep everything else:** the smooth-ramp checkbox, the hand-typed `PSPVDKUG`, the gap for an RPM the logs never reached at full throttle, the refusals in the write band, and the shared-axis batch write with KFVPDKSE.
6. **MED9:** KFVPDKLD is still refused for writing, as now. Its boost chart no longer waits for a 0 % run.

## Not in scope

**Boost Control keeps its 0 % run.** The linearization there takes the 0 % duty run as its baseline, and that is correct. Do not touch it.

## Where the code is

Remove:

| File | What |
|---|---|
| `src/main/kotlin/ui/screens/kfvpdksd/KfvpdksdViewModel.kt` | `needsBaseBoostRun`, `canUseBoostedLogs`, `boostedRunsOnly`, `useTheseLogs()`, `sessionState.useBoostedLogs` and every place that resets it, the `"Needs the 0 % run"` problem text, `wgdcWarning` |
| `src/main/kotlin/ui/screens/kfvpdksd/KfvpdksdScreen.kt` | The "Needs the 0 % run" empty state (`kfvpdksd-needs-base-run`), its "Open Boost Control" and "Use these logs" buttons, the `kfvpdksd-wgdc-warning` plate |
| `core/src/main/kotlin/domain/model/kfvpdksd/Kfvpdksd.kt` | `WgdcSafetyReport.warningMessage` and `isActiveBoostLog`. Keep `analyzeWgdcSafety` and the rest of the report: `hasWgdcChannel` still decides whether the base-spring checkbox shows |
| `src/main/kotlin/agent/AgentMe7Calibrators.kt` | The `active_boost_log_warning` key. `avg_wgdc_at_wot_pct` can stay as a plain number |
| `src/main/kotlin/agent/MxTMcpServer.kt` | "(verify 0% WGDC base-spring warning!)" in the calibration-order instructions |

Tests that assert the old behaviour, to rewrite for the new one:

- `src/test/kotlin/ui/screens/kfvpdksd/KfvpdksdScreenTest.kt` (the empty-state tests and the header comment that lists the state)
- `src/test/kotlin/replay/ThrottleW10ReplayTest.kt` (`NEEDS_BASE_RUN`, and "KFVPDKSD logs without a base-boost run need the 0 percent run until Use these logs is taken")
- `src/test/kotlin/replay/CorpusRealWorldQuirksReplayTest.kt` (the table that sits "behind Use these logs")
- `src/test/kotlin/di/Wave3AViewModelTest.kt` (`needsBaseBoostRun`, `wgdcWarning`)
- `src/test/kotlin/domain/model/DomainAuditImprovementsTest.kt` (`isActiveBoostLog`)

## Checks

- A log set with wastegate duty on every full-throttle row gives a suggestion and an enabled write with no prompt and no warning.
- The same log set with "Base-spring only" ticked behaves as it does today.
- A car with no logs shows the ordinary no-logs state on this tab.
- The golden values of the KFVPDKSD suggestion do not change: only the block and the warning are removed, not the calculation.
- `./gradlew test` passes.

## Docs, in the same pull request

Order: app, then screenshots, then docs.

- `documentation/me7-calibration-guide.md`, KFVPDKSD usage: the first step no longer asks for a base-spring log or describes the prompt. The hunk is in `mxt-me7-guide.patch`, which also carries the FKKVS and WDKUGDN corrections.
- `documentation/images/kfvpdksd.png` and `kfvpdksd_table.png`: re-capture only if either shows the warning plate or the prompt.
