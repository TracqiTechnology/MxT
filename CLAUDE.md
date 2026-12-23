# MxT — rules for coding agents

Read `TESTING.md` before writing or changing any test.

- **Bug fixes follow red-before/green-after.** The fix's test must fail on the
  pre-fix code for the bug's reason and pass with the fix. Prove it with
  `scripts/verify-test-catches-bug` (see TESTING.md for outcomes, exit codes and
  the `Verify-Guard:` / `Verify-Inconclusive:` PR-body markers).
- **End-to-end tests** go under `src/test/kotlin/replay/` on the real Koin +
  `ProjectStore` + `StoreCalibrationRepository` wiring (extend `replay.ReplayTestBase`;
  run with `./gradlew replayTest`). Never inject fake `CalibrationRepository` state
  in a replay test.
- **Expected values** come from the spec, hand derivation from the XDF/BIN
  (`xxd` + the `<MATH>` equation), or captured real data — never from calling
  MxT's own parser/writer/math.
- **Fixtures**: copy fixture files to temp files before importing or writing to
  them; assert fixture existence with a message, never skip silently. MED17 test
  data is private: access it only through `support.PrivateTestData` /
  `@RequiresPrivateTestData`, and never commit it or quote its contents.
- **Test-only tasks make no `src/main/`, `core/src/main/`, or `ecu-*/src/main/` changes.**
- Test tiers: `./gradlew test` (fast), `replayTest` (real wiring), `realTuneTest`
  (every BIN and definition tuned through the real UI),
  `internalFixtureTest` (private corpus), `contributedFixtureTest`.

## Agents and skills

The agents and skills are canonical and user-level; this repo defines none. Repository knowledge is indexed in the doc map:

@docs/doc-map.md
