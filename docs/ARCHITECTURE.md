# Architecture

How MxT is built on `develop` ([ADR 0007](adr/0007-ecu-modules-and-koin-store-backed-di.md)). Rules enforced in tests live in [architecture-rules.md](architecture-rules.md); decisions and history live in [adr/](adr/README.md).

MxT is a multi-module Gradle project (`settings.gradle.kts`: root desktop/CLI/MCP app + `:core` + `:ecu-me7`, `:ecu-med17`, `:ecu-med9`, `:ecu-motronic`) built on JDK 17, Kotlin 2.2, Compose Desktop, Material 3, and Koin ([ADR 0001](adr/0001-compose-desktop-on-the-jvm.md), [ADR 0007](adr/0007-ecu-modules-and-koin-store-backed-di.md)).

## Gradle Modules

| Module | Dependencies | Holds |
|---|---|---|
| `:core` | Pure JVM (zero Compose, zero Koin) | `domain/port/*` interfaces, `domain/session/CarSession`, `domain/math/*`, `domain/model/*` calculators, `ecu/api/*` SPI & `ecu/registry/EcuModules`, stateless `data/parser/*`, `data/writer/BinWriter`, `data/project/ProjectStore`, `data/project/draft/DraftService`, `data/profile/ProfileCatalog`, `data/repository/AppProjectController` & `Store*` repositories, `data/adapter/*`, `data/logger/*`, `data/sniffer/*`, `data/preferences/AppUiPreferences` |
| `:ecu-me7`, `:ecu-med17`, `:ecu-med9`, `:ecu-motronic` | `:core` only | Family-specific `EcuModule` implementations (`physics`, `mapCatalog`, `logs`, `optimizer`, `simulator`, `workflow`, `writeTargetPolicy`, `calibrationStrategies`) registered via `META-INF/services/ecu.api.EcuModule` |
| root (`MxT`) | `:core` compile-time; `:ecu-*` runtime-only | `di/` (Koin `mxTStoreAppModule`, `MxTKoin`, Compose scope helpers), `ui/` (ViewModels + Compose screens + `components/tq`), `agent/` (`MxTAgentEngine`, MCP server & 14 tools), `cli/` (`MxTCli` + `CliContext`), `Main.kt`, PCAN-Basic JNI wrapper (`src/main/java/peak/can/basic/`); `src/screenshots/kotlin/ScreenshotHarness.kt` lives in a dedicated `screenshots` source set excluded from packaged JARs/installers |

## Data Loop and State Ownership

```
ProjectStore (car.json) ──► AppProjectController ──► StoreCalibrationRepository
        ▲                           │                 (stateless parsers on IO scope)
        │                           │                           │
        │                    StoreCarSettingsRepository         ▼
  car.json writes            StoreProjectWorkspaceRepo    CalibrationState (StateFlow)
  (synchronous, locked)             │                           │
                                    ▼                           ▼
                          Koin AppScope / CarScope ──► ViewModels & Compose Screens
                                                                │
                                                        BinWriteGateway
                                                        (FileBinWriteGateway)
                                                                │
                                                        BinWriter.writeBatch
                                                        (staged, validated, atomic)
                                                                │
                                                        commitCount++ ──► re-parse BIN
```

- **Single source of truth (`ProjectStore`):** All customers, cars, revisions (`R0.bin`..`Rn.bin`), drafts (`draft/R<n>.bin`), definition libraries, map assignments, KFZW switch lists, confirmed calibration strategy (`CarSetup.calibrationStrategy`), numeric settings (`CarSetup.settings`), and ME7/MED17 log header mappings live in `car.json` under the app data directory (`-Dmxt.appDataDir` overrides it in tests).
- **Zero legacy singletons:** All 55 per-car/map/settings `data/preferences/*` singletons, `CurrentProject`, `Drafts`, `ProfileManager`, `LdrpidOptimizerBridge`, and stateful parser collectors are retired. Only `AppUiPreferences` (EULA and file-chooser last directories) and read-only `LegacyPreferencesMigration` (first-start v1/v2 upgrade) touch `java.util.prefs`.
- **Stateless parsers:** `XdfParser`, `BinParser`, `KpHintParser`, `WinOlsCsvParser`, and `A2lParser` expose pure functions. `StoreCalibrationRepository` observes `AppProjectController.openCar`, `cars`, `binSelectVersion`, and `BinWriteGateway.commitCount`, merges definitions with priority `XDF > CSV > KP > A2L` ([ADR 0003](adr/0003-definition-sources-merge-by-priority.md)), and parses on a cancellable per-repository coroutine scope.
- **Per-car ViewModels and Koin scopes:** Every screen resolves dependencies through `di/MxTKoinBootstrap.kt` (`LocalMxTKoin`, `ProvideCarScope`, `remember*ViewModel()`, `remember*Repository()`). `CarScope` owns per-car `CarSession`, `CarSharedAxisWorkspace`, `ParserLogSessionRepository`, and ViewModel lifecycles.
- **Writes:** All BIN mutations route through `BinWriteGateway` -> `BinWriter.writeBatch` ([ADR 0004](adr/0004-staged-validated-atomic-bin-writes.md)), refusing locked files (R0 and finished revisions), partial overlaps, and unsafe shared-axis edits, updating ME7 checksums atomically in-memory during staging, and returning `ChecksumWriteStatus` directly to the gateway.
- **Headless Agent & CLI:** `MxTAgentEngine` owns its own isolated `ProjectStore`, `DraftService`, `RevisionLogStore`, and `FileBinWriteGateway` and enforces the same `SharedAxisWritePlanner` + `EcuModule.writeTargetPolicy` rules as the desktop UI. `MxTCli` is a thin instance-scoped (`CliContext`) frontend over `MxTAgentEngine`.

### Starting without a customer

A car can start from a BIN or a log with no customer chosen first (`ui/screens/projects/QuickStart.kt`: the picker's "Without a customer" rows, and one file dropped on the window). Every start still makes a car:

- **Unfiled** is a reserved customer, id `unfiled` (`ProjectStore.UNFILED_CUSTOMER_ID`; real ids are UUIDs), written to `customers/unfiled.json` the first time it is needed and never at startup. `car.json` is unchanged; the picker hides the record from the customer list and shows it as its own row. "File under a customer…" is `ProjectStore.moveCar`, one atomic rewrite that changes `customerId` only. See [ADR 0008](adr/0008-unfiled-is-a-reserved-customer.md).
- **From a BIN**, `AppProjectController.startCarFromBin` copies the file to R0 (`ProjectStore.copyVerified`), records the car's own R0 as its working BIN (the user's file is only read), starts the R1 draft (`DraftService.create`) and removes the car again if any step fails. `Car.copyNoticePending` carries the one-time "MxT copied … into this car as R0" notice.
- **From a log**, `startCarFromLog` makes a car with no BIN and imports the log as a car log (`RevisionLogStore` revision -1); the family comes from `LogFamilyDetector`, which asks only when the log fits several.
- **Export…** in a row of Revisions and **Export Rev. <n>…** in the draft bar (`exportRevisionBin`) save a verified copy of a revision's or the draft's BIN outside the project store and remember the folder (`PickerIds.EXPORT_BIN`). It refuses a target in the store, the exported file itself, and any file a revision came from (`Revision.sourcePath`, also through a link): the user's own BIN is never replaced. The copy is staged in an exclusively created file of its own beside the target, so no file the user keeps there is touched.
- **Delete** (`deleteCar`) moves the car's folder, draft included, into `trash/` in one rename and then clears it; when the rename fails it throws and the car stays whole and listed.

## Navigation

### Car checks and drafts

**Setup** resolves the current BIN, its definition library and its map assignments. `CarCheckService` gathers the maps relevant to the ECU's step probes and sends them through the gateway on temporary BIN copies. **Maps in the definition** reports the entries that read and wrote back, missing or unchosen entries, and failures with their reasons. The same result supplies `missingSteps` and `failedSteps` to `ProjectRail` and `CalibrationContent`. If every tested map fails, the rail stays available so a bad file or definition pairing can be diagnosed. A usable subset of a step is enough to keep it open.

`ProjectRail` orders Revisions, Logger, Plotter, the available calibration groups, Simulate where supported, Tools and Setup. The ECU's `EcuWorkflowDescriptor` declares the step order and definition-dependent capabilities. MED17 has Pressure Sensors under Air Model and offers PFI Share and Lambda Target based on the tables it finds. Motronic has Fueling and Air Model. `NavigationState.openGroup` remembers the step last used for that car. `openStep(step, view)` targets a specific step and view. Torque & Timing opens on KFMIOP; ignition, Pedal where offered and Knock are views of that step. The rail's **How to use** footer resolves the open view through `stepGuide`, or uses the Logger, Simulate or Tools anchor.

The revision bar appears once above the car section. The first calibration write can create the draft from the selected finished revision. A page submits the maps that changed as one validated batch through `BinWriteGateway`. A no-op leaves the BIN untouched. The write band offers the action for that state and the rail dots show where results are waiting. Torque-owned maps in Axis Rescaler redirect to Torque & Timing for their joint write. After **Finish Rev. n**, new logs go to the newest finished revision awaiting logs unless the tuner has since marked a revision by hand. Subsequent imports use the revision on the car, with the newest revision as the fallback.

## ECU Communication

| Path | Chain |
|---|---|
| CAN (UDS / MED17) | `CanTransport` (`SlcanTransport` or `PcanTransport`) -> `IsoTpTransport` -> `UdsSession` -> `UdsNativeLogger` |
| K-line (KWP2000 / ME7) | `KLineTransport` -> `Kwp2000Session` -> `Kwp2000NativeLogger` |
| External | `Me7LoggerProcess` spawns `ME7Logger.exe` and parses its CSV output |

Screens interact strictly via `LoggerGateway` and `RecordingCoordinator` (which keeps per-car `LoggerManager` instances alive across navigation and guards quit/car-switch while recording).

## Entry Points

| Entry | What it does |
|---|---|
| `Main.kt` | Creates `ProjectStore` + `AppProjectController`, starts Koin with `mxTStoreAppModule`, runs `LegacyPreferencesMigration` on first start, then launches Compose Desktop (`MxTApp`) |
| `agent/MxTMcpMain.kt` | `./gradlew mcp`: stdio JSON-RPC 2.0 MCP server backed by an isolated `MxTAgentEngine` |
| `cli/MxTCli.kt` | `./gradlew cli` / `bin/mxtcli`: one-shot & REPL CLI over `CliContext` + `MxTAgentEngine` |
| `src/screenshots/kotlin/ScreenshotHarness.kt` | `./gradlew screenshots`: renders `MxTApp` into `ImageComposeScene` over a throwaway `ProjectStore` (excluded from production builds) |
