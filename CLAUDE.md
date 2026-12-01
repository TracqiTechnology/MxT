# MxT — rules for coding agents

Read `TESTING.md` before writing or changing any test.

- **Bug fixes follow red-before/green-after.** The fix's test must fail on the
  pre-fix code for the bug's reason and pass with the fix. Prove it with
  `scripts/verify-test-catches-bug` (see TESTING.md for outcomes, exit codes and
  the `Verify-Guard:` / `Verify-Inconclusive:` PR-body markers).
- **End-to-end tests** go under `src/test/kotlin/e2e/` on the real app wiring
  (extend `e2e.E2eTestBase`; run with `./gradlew e2eTest`). Never use
  `setMapListForTesting` / `setTableDefinitionsForTesting` in an E2E test.
- **Expected values** come from the spec, hand derivation from the XDF/BIN
  (`xxd` + the `<MATH>` equation), or captured real data — never from calling
  MxT's own parser/writer/math.
- **Fixtures**: copy committed example files to temp files before pointing file
  preferences at them; assert fixture existence with a message, never skip
  silently.
- **Test-only tasks make no `src/main/` changes.**
- Test tiers: `./gradlew test` (fast), `e2eTest` (real wiring),
  `internalFixtureTest` (private corpus), `contributedFixtureTest`.
