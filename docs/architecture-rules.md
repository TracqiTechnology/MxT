# Architecture rules

Rules every change keeps on `develop` ([ADR 0007](adr/0007-ecu-modules-and-koin-store-backed-di.md)) and from the documents named in the Source column. Reviewers cite them by ID. The structure they describe is in [ARCHITECTURE.md](ARCHITECTURE.md); the reasons behind them are in [adr/](adr/README.md).

A rule is **checked** when a test or CI job fails on a violation, **enforced at runtime** when the code refuses the operation, and **convention** when only review catches it. A rule the code breaks is listed with its issue; none of the rules below is broken today.

## Layering

Checked by `src/test/kotlin/architecture/LayeringTest.kt` across all six production source roots (`src/main/kotlin`, `core/src/main/kotlin`, `ecu-*/src/main/kotlin`), plus `di.KoinArchitectureAndCarScopeTest`, `ecu.EcuModuleArchitectureTest`, and `agent.AgentArchitectureGuardTest`. All four run in `./gradlew test` (every pull-request run). Each failure names the file, the line and the rule. There is no baseline.

| ID | Rule | Source | Status |
|---|---|---|---|
| L1 | `cli` and `agent` are headless: they import nothing from `ui` and no Compose, Skia, Swing or AWT. | `cli/MxTCli.kt`, `agent/MxTAgentEngine.kt`, [ADR 0007](adr/0007-ecu-modules-and-koin-store-backed-di.md) | Checked (`LayeringTest`, `AgentArchitectureGuardTest`); holds |
| L2 | `data`, `domain`, and `ecu` do not import `ui` or any Compose, Skia, Swing or AWT type. | [ADR 0007](adr/0007-ecu-modules-and-koin-store-backed-di.md); `:core` and `:ecu-*` are pure JVM | Checked (`LayeringTest`); holds |
| L3 | `ui`, `domain`, `ecu`, `cli`, and `agent` write no BIN bytes themselves (`RandomAccessFile`, `FileOutputStream`, `FileChannel`, `ATOMIC_MOVE`, `Files.write(`, `.writeBytes(`, `.outputStream()`). BIN bytes change only inside `BinWriter`. Narrow non-BIN / checksum-CLI exemptions (`InteractiveLogChart.kt`, `Me7Checksum.kt`) are explicitly listed in `LayeringTest.L3_EXEMPT_FILES`. | [ADR 0004](adr/0004-staged-validated-atomic-bin-writes.md); [doc-map.md](doc-map.md) ("BIN writes go through `BinWriter.writeBatch` only") | Checked (`LayeringTest`); holds |
| L4 | `:core` and `:ecu-*` never import Koin or Compose; `:ecu-*` modules never depend on sibling `:ecu-*` modules; root compiles against `:core` only and discovers ECU modules via `ServiceLoader` (`EcuModules`). | [ADR 0007](adr/0007-ecu-modules-and-koin-store-backed-di.md) | Checked (`EcuModuleArchitectureTest`, `KoinArchitectureAndCarScopeTest`); holds |
| L5 | Screens and ViewModels resolve ports/repositories via Koin (`di/MxTKoinBootstrap.kt`) and never instantiate `data.repository.*`, `data.parser.*`, or `BinWriter` directly. | [ADR 0007](adr/0007-ecu-modules-and-koin-store-backed-di.md) | Checked (`KoinArchitectureAndCarScopeTest`); holds |

What is not a rule, so nothing checks it:

- **`data` and `domain` inside `:core` may import each other.** `domain` uses `data` contracts (`TableDefinition`, log contracts) and `data` uses `domain` math/model types (`Map3d`, optimizer and simulator types).

## The write path

All of these hold in `BinWriter` (`core/src/main/kotlin/data/writer/BinWriter.kt`) behind `BinWriteGateway` (`FileBinWriteGateway`) and are enforced at runtime; a violation is a refused write, not a corrupted file.

| ID | Rule | Source |
|---|---|---|
| W1 | Every change to a BIN's bytes goes through `BinWriteGateway` -> `BinWriter.write` or `writeBatch`. `write` is a one-table batch. Creating a BIN by copying is separate: `ProjectStore.copyVerified` (SHA-256 checked) and `DraftService.create`. | ADR 0004, ADR 0007; `BinWriter.kt`, `FileBinWriteGateway.kt` |
| W2 | R0 (the stock BIN) and finished revisions are never written; MxT writes only into the draft revision. | ADR 0004; `DraftService.lockedReason` / `BinWriter.writeBatch` |
| W3 | A batch commits in full or changes nothing: checked and encoded, then staged in memory, decoded back and compared, then replaced by one atomic rename. ME7 checksums are updated in-memory during staging and `ChecksumWriteStatus` is returned directly from `writeBatch`. | ADR 0004, ADR 0007; `BinWriter.stageBatch`, `replaceAtomically` |
| W4 | A write that partly overlaps another table's storage, or changes an axis shared with maps outside the batch, is refused. Of two maps a definition lists over the same cells, either may be written; both in one batch only where their bytes agree. The maps on an axis are every map counted for it, in every definition the car has and among an ignition map's found copies, so a batch may write maps the loaded definition does not list; each carries the definition it was read with. On a stock MED17 BIN such a map is written only in one batch with a listed map whose axis family has it, never by itself, and a DS1 switch table not at all. A gap after a listed map that fails the copy test is not a map: it is reported and left alone. A map that only follows the axis and leaves what it can store holds at the limit of its storage in those cells, and the plan counts them: refusing would mean such an axis could never move. The MED17 extended monitor offset (`MoX_trqOfs_MAP`) follows MDNORM, holds at its storage limit in cells that no longer fit, and the plan counts those cells. | ADR 0004; `SharedAxisWriteRefusedException`, `SharedAxisWritePlanner` |
| W5 | A value the axis cannot store is refused with its reason, never clamped. This covers breakpoints and values the tuner typed or a page calculated; a following map's re-spaced cells are W4. | ADR 0004 |
| W6 | Every refusal names its table and starts with `Refusing to write '<table>'`. | ADR 0004; `BinWriter.kt` |
| W7 | The low-level BIN writer is platform-agnostic (`BinWriter.isBinWriteSupported()` returns `true`); per-family write target policy (e.g. primary vs linked maps, checksum policy) lives in `EcuModule.writeTargetPolicy`. | ADR 0004, ADR 0007 |

Convention: screens resolve the draft write target via `BinWriteGateway.resolveWriteTarget()` (`ui/components/DraftWriteTarget.kt`). W2 refuses a locked file even if a caller passes the wrong one.

## Data and state

| ID | Rule | Source | Status |
|---|---|---|---|
| D1 | ECU-family behavior lives in the registered `:ecu-*` modules. `CalibrationPlatformService` judges the definition and binary independently for each open draft and viewed revision. The binary decides ME7 pressure scale and MED17 switch write eligibility. Definitions decide which calibration workflow is available. Stored legacy values are fallbacks for inconclusive binary evidence. Show a definition/BIN mismatch beside the definition without blocking supported writes. | [ADR 0009](adr/0009-platform-read-from-definition-and-binary.md), [ADR 0007](adr/0007-ecu-modules-and-koin-store-backed-di.md) | Platform, write guard and ECU architecture tests |
| D2 | Definitions from XDF, CSV, KP and A2L merge with priority XDF > CSV > KP > A2L. A table is taken from the highest source that has its name. The car's other library definitions, and copies of an ignition map found in the BIN, add maps to axis families only (`AxisFamilies`), never to pages or slots: a map left on a moved axis would be read against the wrong breakpoints, whichever definition lists it. The switch tables of a DS1 BIN are the exception: they show wherever a DS1 definition of the car lists them and reads as DS1 in that BIN (D1). One that does not is for another file, and its switch tables join no axis family either. | ADR 0003; `BinParser.mergeDefinitions`, `StoreCalibrationRepository` | Enforced by `BinParser` & `StoreCalibrationRepository` |
| D3 | The published `CalibrationState` belongs to the open car's BIN and definition files; switching cars, BINs, or definition files drops the old maps at once. Axis families belong to the same BIN and to the library, and are dropped with them. | ADR 0003, ADR 0007; `StoreCalibrationRepository` | Enforced by `StoreCalibrationRepository` |
| D4 | `CalibrationRepository.state` (`StoreCalibrationRepository`) is the single source of decoded maps for screens and ViewModels, axis families included (`CalibrationState.axisFamilies`, built by `CarAxisFamilies`); parsers (`XdfParser`, `BinParser`, `KpHintParser`, `WinOlsCsvParser`, `A2lParser`) are stateless pure functions. | ADR 0007; `TESTING.md` "The end-to-end recipe" | Checked (`KoinArchitectureAndCarScopeTest`) |
| D5 | Profiles reference maps by name, never by address. The profile JSON is read tolerantly (`ignoreUnknownKeys`) and has no version field. | ADR 0005; `ConfigurationProfile.kt`, `ProfileCatalog.kt` | Convention |
| D6 | All per-car persistence lives in `ProjectStore` (`car.json`). `java.util.prefs` is restricted to `AppUiPreferences` (app-wide UI prefs) and read-only `LegacyPreferencesMigration`. | ADR 0007; `ProjectStore.kt`, `AppProjectController.kt` | Checked (`KoinArchitectureAndCarScopeTest`, `AgentArchitectureGuardTest`) |

## Tests

Stated in [CLAUDE.md](../CLAUDE.md) and [TESTING.md](../TESTING.md); the tiers and commands are there.

| ID | Rule | Status |
|---|---|---|
| T1 | A bug-fix test fails on the pre-fix code for the bug's reason: `scripts/verify-test-catches-bug`. | Checked by the `verify-test-catches-bug` job in `pull-request.yml` |
| T2 | End-to-end tests live under `src/test/kotlin/replay/`, extend `replay.ReplayTestBase`, and load real files through the real Koin + `ProjectStore` + `StoreCalibrationRepository` wiring. | Convention |
| T3 | Expected values come from the spec, hand derivation or captured real data, never from MxT's own parser, writer or maths. | Convention |
| T4 | MED17 test data is private: access it only through `support.PrivateTestData` or `@RequiresPrivateTestData`, and never commit it. | Convention |
| T5 | Test-only tasks make no `src/main/` (or `core/src/main/`, `ecu-*/src/main/`) changes. | Convention |

## Changing a rule

Add or change a layering rule in `LayeringTest.kt` and here in the same commit, with a deliberate violation that shows the test failing. A new architectural decision gets an ADR that supersedes the old one ([adr/README.md](adr/README.md)).
