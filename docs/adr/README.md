# Architecture decision records

Accepted ADRs are durable constraints. When a decision changes, add a new ADR that supersedes the old one instead of rewriting history. An accepted ADR is edited only to mark it superseded and to link its successor.

## Format

One file per decision, named `NNNN-kebab-title.md` with a four-digit number that is never reused. Each file has:

- a `# ADR NNNN: Title` heading,
- `- Status:` (`Proposed`, `Accepted`, `Accepted (recorded retroactively YYYY-MM-DD)`, or `Superseded by ADR NNNN`, linked to the successor),
- `- Date:` (when the decision was made; for a retroactive record, the date of the first commit that carries it),
- `## Context`, `## Decision`, `## Consequences`.

Evidence is cited as `path:line` and short commit SHAs. A retroactive ADR never invents a rationale: where no commit message, document or code comment says why, it says "Rationale not recorded" and describes only the consequences visible in the code. Line numbers refer to the tree at the time of writing; the SHAs are the durable reference.

MxT has no architecture document. The decisions below are reconstructed from the code and `git log`. Test practice is recorded in [TESTING.md](../../TESTING.md), not here.

| ADR                                                     | Status                                          | Decision                                                                                          |
| ------------------------------------------------------- | ----------------------------------------------- | ------------------------------------------------------------------------------------------------- |
| [0001](0001-compose-desktop-on-the-jvm.md)              | Accepted (recorded retroactively 2026-12-14)    | Kotlin on JDK 17 with Compose Desktop, Material 3 and Gradle, replacing Java Swing and Maven      |
| [0002](0002-ecu-platform-enum-gates-behaviour.md)       | Superseded by [ADR 0007](0007-ecu-modules-and-koin-store-backed-di.md) | One `EcuPlatform` enum gates tabs, labels, log contracts and memory layout per ECU family |
| [0003](0003-definition-sources-merge-by-priority.md)    | Accepted (recorded retroactively 2026-12-14)    | Map definitions come from XDF, WinOLS CSV, WinOLS KP and A2L, merged with priority XDF > CSV > KP > A2L |
| [0004](0004-staged-validated-atomic-bin-writes.md)      | Accepted (recorded retroactively 2026-12-14)    | Every BIN write is staged, checked, round-trip decoded and committed by one atomic rename; unsafe writes are refused |
| [0005](0005-mxtprofile-json-configuration-profiles.md)  | Accepted (recorded retroactively 2026-12-14)    | Configuration profiles are `.mxtprofile.json` files that reference maps by name, not address      |
| [0006](0006-packaging-and-release.md)                   | Accepted (recorded retroactively 2026-12-14)    | Native installers plus an uber JAR; stable releases are manual, master-only, gated drafts         |
| [0007](0007-ecu-modules-and-koin-store-backed-di.md)    | Accepted. Stored strategy selection superseded by [ADR 0009](0009-platform-read-from-definition-and-binary.md) | Plug-in `:ecu-*` ServiceLoader modules, pure `ProjectStore` persistence (zero legacy singletons), and Koin `AppScope`/`CarScope` DI |
| [0008](0008-unfiled-is-a-reserved-customer.md)         | Accepted                                        | Cars started without a customer belong to a reserved customer, `unfiled`, not to a nullable `Car.customerId` |
| [0009](0009-platform-read-from-definition-and-binary.md) | Accepted | Each definition and binary supplies independent evidence for ME7 or MED17 calibration behavior |
