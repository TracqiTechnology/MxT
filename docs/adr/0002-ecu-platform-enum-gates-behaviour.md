# ADR 0002: One `EcuPlatform` enum gates platform behaviour

- Status: Superseded by [ADR 0007](0007-ecu-modules-and-koin-store-backed-di.md) (originally recorded retroactively 2026-12-14). Note: the `CalibrationTab` enum described below has since been replaced by `EcuWorkflowDescriptor.calibrationGroups` and `CalibrationStepId` ([ARCHITECTURE.md](../ARCHITECTURE.md#navigation)).
- Date: 2026-03-10 (commit 682167e3)

## Context

The application began as an ME7-only tuner. `682167e3` ("Add MED17 platform support with dual injection and ECU platform switching") added a second family, MED17, "throughout the app", because the two families differ in log signals, injection (MED17 runs port and direct injection), map names (KFMIOP is KFLMIOP on MED17) and which calibration workflows apply. `d2ed3713` added MED9 and `7a050d5e` added Motronic, making four families.

## Decision

Platform differences are expressed by one closed enum, `EcuPlatform` (`src/main/kotlin/data/model/EcuPlatform.kt:13`), with the entries `MOTRONIC`, `ME7`, `MED9` and `MED17` (lines 28, 38, 48, 62). Its KDoc (lines 3-12) states the purpose: it "gates all platform-specific behaviour throughout the app: which calibration tabs are visible, which log contract is used, which map name labels are displayed, and which optimizer path runs", and it carries the memory layout the RAM sniffer needs (`addressWidth`, `ramRangeStart`/`ramRangeEnd`, `codeRanges`, `dataRanges`) plus a `StabilityLevel` (`ALPHA`, `BETA`, `STABLE`) that drives the maturity badges.

- Tabs are filtered per platform, and labels and tooltips are overridden per platform, by data on the tab enum: `CalibrationTab.platforms`, `labelOverrides`, `tooltipOverrides` (`src/main/kotlin/ui/navigation/CalibrationTab.kt:9-11`, `labelFor` at line 46). `d2ed3713` replaced a single `med17Label` field with the `labelOverrides` map "for clean 3+ platform label support".
- Log files are read through one contract per family (`Me7LogFileContract`, `Med17LogFileContract` in `src/main/kotlin/data/contract/`). `Med17LogAdapter` translates MED17 signals into the ME7 vocabulary so that the optimizer and LDRPID calculators run unchanged (`src/main/kotlin/data/parser/med17log/Med17LogAdapter.kt:7-10`).
- A profile names its platform in the `ecuPlatform` field (`src/main/kotlin/data/profile/ConfigurationProfile.kt:9`, added in `682167e3`), and a car records its family as an `EcuPlatform` (`src/main/kotlin/data/project/ProjectModel.kt:74`).
- The selected platform is persisted by `EcuPlatformPreference` (`src/main/kotlin/data/preferences/platform/EcuPlatformPreference.kt`), whose setter clears `SharedAxisPreferences`. `NavigationState` starts from the open car's family and falls back to that preference (`src/main/kotlin/ui/navigation/NavigationState.kt:127`).
- Writing is not gated by platform. `682167e3` blocked MED17 BIN writes; `ec2b1473` removed the block and `BinWriter.isBinWriteSupported()` now returns `true` (`src/main/kotlin/data/writer/BinWriter.kt:58`; see [ADR 0004](0004-staged-validated-atomic-bin-writes.md)).

## Consequences

- Adding a family means adding an enum entry and then revisiting every place that selects on it: 41 source files under `src/main` reference `EcuPlatform`. The tab sets default to "all platforms" (`CalibrationTab.kt:9`), so a new entry shows every tab until each one is narrowed by hand.
- Maturity is a property of the platform (`StabilityLevel`), so a whole family is labelled alpha or beta; ME7 is `STABLE`, MED17 `BETA`, Motronic and MED9 `ALPHA` (`EcuPlatform.kt`).
- The platform is held in three places: the global preference, `NavigationState.ecuPlatform`, and `Car.family`. Switching car moves the navigation state to the car's family (`src/main/kotlin/ui/navigation/NavigationState.kt:178-183`).
- Profiles store the platform as a string (`ConfigurationProfile.ecuPlatform`) and are matched to a car by comparing it with `car.family.name` (`src/main/kotlin/data/profile/ProfileManager.kt:100-104`), so renaming an enum entry would silently unbind profiles.
- MED17 analysis depends on the ME7 signal vocabulary through the adapter.

Rationale not recorded: why a closed enum with per-tab platform sets was chosen over separate modules or per-platform plug-ins, and why platform maturity is modelled per family rather than per feature.
