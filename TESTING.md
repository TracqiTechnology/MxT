# Testing MxT

How tests are organized, how to run them, and the rules every new test —
especially a bug-fix test — must satisfy.

## Test tiers and commands

| Command | What runs | Notes |
|---|---|---|
| `./gradlew test` | Fast regression suite | Excludes tags `internal-fixture`, `contributed-fixture`, `e2e`. Runs on the 3-OS PR matrix. |
| `./gradlew e2eTest` | Real-wiring end-to-end tests (`src/test/kotlin/e2e/`, tag `e2e`) | Own JVM with the app's `--add-opens` flags. On Linux needs a display: `xvfb-run -a ./gradlew e2eTest`. |
| `./gradlew internalFixtureTest` | Private, hash-pinned MED17 tuned-BIN corpus | Maintainers only; needs `-PmxtInternalFixtures=/path/to/me7-internal`. |
| `./gradlew contributedFixtureTest` | Hash-pinned public contributor fixtures | Fetch first: `python3 tools/fixtures/fetch_contributed.py`. |

All test JVMs run single-forked with
`java.util.prefs.PreferencesFactory=support.InMemoryPreferencesFactory`, so tests
never read or modify your real desktop preferences.

## The end-to-end recipe (real wiring)

The app's data loop is: file preferences → parser collectors → `BinParser.mapList`
→ screens; a committed write (`BinWriter`) emits a write event that re-parses the
BIN from disk and refreshes every screen. An end-to-end test must exercise that
loop, not inject state around it:

1. **Load real files through the app wiring.** Start the collectors the way
   `Main.main()` does, copy the committed fixture XDF+BIN to temp files, and load
   them by setting `XdfFilePreferences` / `BinFilePreferences` (for log-driven
   screens, load real logs through their file preferences the same way). Wait for
   the real parse to publish. Never call `setMapListForTesting` /
   `setTableDefinitionsForTesting` in an E2E test.
2. **Manipulate on screen** via test tags. The two table components use
   different tag dialects:
   - `ui.components.MapTable`: cells `"$prefix-cell-$row-$col"`, root `"$prefix-root"`
   - `ui.components.MapAxis`: cells `"${prefix}_cell_${row}_${col}"`, root `"${prefix}_root"`
3. **Verify the shown output** before editing (the stock value must match your
   hand derivation — a wrong derivation should fail here, loudly).
4. **Write** through the production dialog: click `"Write <label>"`, assert the
   confirmation text, click `"Yes"`.
5. **Verify the bytes on disk** at the hand-derived address, and **verify the
   post-re-parse values**: wait for `BinParser.mapList` to publish the new value
   and assert the screen shows it.

`src/test/kotlin/e2e/Med17KfmiopE2eTest.kt` is the template; `Me7KfmiopE2eTest.kt`
is its ME7 mirror. `e2e/E2eTestBase.kt` provides the wiring (`loadTune`, awaits,
`readBinBytes`) and `e2e/ComposeInteractions.kt` the interaction helpers
(`editCell`, `pasteBlock`, `clickWriteAndConfirm`). Base-class notes:

- E2E tests live under `src/test/kotlin/e2e/` and are tagged `@Tag("e2e")`
  (inherited from `E2eTestBase`). The verify script routes them to `e2eTest`.
- The definition parsers (`XdfParser` etc.) have no stop hook — the separate
  `e2eTest` JVM is the isolation mechanism. `BinParser`'s collectors are stopped
  in teardown via `BinParser.stopCollectorsForTesting()`, which joins in-flight
  re-parses.
- Await predicates must match content unique to the loaded file or edit (a named
  map with a known value), never mere non-emptiness — a stale emission from a
  previous test would satisfy a weak predicate.
- `pasteBlock` uses the real system clipboard (fine locally and under xvfb) and
  is the least deterministic helper; prefer `editCell` for assertions.

## Red before green: bug-fix tests must catch the bug

A bug-fix test is only worth having if it **fails on the pre-fix code for the
bug's reason** and passes with the fix. This is proven mechanically:

```
scripts/verify-test-catches-bug                      # origin/master...HEAD
scripts/verify-test-catches-bug --base <sha>~1 --head <sha>
scripts/verify-test-catches-bug --dry-run            # list what would run
```

The script diffs BASE...HEAD, finds the added/edited `@Test` functions, reverses
the `src/main/` diff in a throwaway worktree, runs only those tests (via
`./gradlew test --tests …`, or `e2eTest` for tests under `src/test/kotlin/e2e/`),
then restores the fix and runs them again. Outcomes per changed test:

| Outcome | Meaning |
|---|---|
| `CAUGHT` | failed without the fix, passed with it — what a bug-fix test must be |
| `NOT CAUGHT` | a new test that passes without the fix: it does not exercise the bug |
| `GUARD` | passes either way, declared with `--expect-unchanged CLASS/method`: pins behaviour the fix had to keep |
| `UNAFFECTED` | an edited test that passes either way (usually adapted to new API) |
| `INCONCLUSIVE` | could not run without the fix (usually it calls API the fix added, so it does not compile) |
| `BROKEN` | failed even with the fix |

Exit codes: `0` at least one CAUGHT and nothing bad; `1` any NOT CAUGHT or
BROKEN; `2` nothing conclusive. The last output line is a machine-readable
`SUMMARY caught=… notcaught=… …` for CI.

The PR CI job (`verify-test-catches-bug` in `pull-request.yml`) fails on
NOT CAUGHT / BROKEN and passes doc/test-only PRs automatically. Two PR-body
markers plumb through the cases the script cannot decide alone:

- `Verify-Guard: pkg.SomeTest/someMethod` — one line per behaviour-pinning test;
  CI turns each into an `--expect-unchanged` flag.
- `Verify-Inconclusive: <explanation>` — required when a test is INCONCLUSIVE
  because it needs the fix's API to compile. Prove such a test with a hand-made
  mutant instead: re-introduce the broken behaviour by hand on top of the fix
  (keeping the new API), confirm the test fails, revert the mutant, and describe
  that in the marker line. A test that cannot be shown to fail for the bug's
  reason does not cover the bug.

## Where expected values come from

Expected values in tests come from, in order of preference:

1. the **Funktionsrahmen / spec** for the function being calibrated;
2. **hand derivation from the definition file**: take the axis/table address,
   element size, endianness and `<MATH>` equation from the XDF, read the raw
   bytes with `xxd`, and apply the equation by hand;
3. **captured real data** (logs, known-good tunes).

Never compute an expected value by calling MxT's own parser, writer or math —
the test would then agree with the code by construction and can never catch a
bug in it. Write disk expectations as literal bytes/raw integers with the
derivation in a comment.

Worked example (the MED17 e2e test): in `404E_normal.xdf`, the KFMIOP
("Opt eng tq") output RPM axis is linked to the z data of
"Opt eng tq y nmot_w(1/min)": `mmedaddress=0x9CFCBE`, 16 × 16-bit LSB-first,
equation `X*0.25`; header `BASEOFFSET offset=9961472`, so the file offset is
`0x9CFCBE − 9961472 = 0x4FCBE`. `xxd -s 0x4fcbe -l 32 MED17_1_62_STOCK.bin`
shows element 12 as `f0 55` → raw `0x55F0` = 22000 → 22000 × 0.25 = **5500 rpm**.
Editing it to 5000 rpm must put `20 4e` (20000) at `0x4FCD6` — asserted as those
literal bytes.

## Fixtures

Committed public example files (used by tests via `File(PROJECT_ROOT, …)`):

| Path | What it is |
|---|---|
| `example/med17/404E/404E_normal.xdf` + `MED17_1_62_STOCK.bin` | MED17.1.62 404E definition + stock BIN |
| `example/me7/xdf/8D0907551M-20190711.xdf` + `example/me7/bin/8D0907551M-0002.bin` | ME7 551M MBox definition + stock BIN |
| `example/me7/xdf/…16bit-kfzw.xdf`, `example/me7/bin/…` variants | 16-bit KFZW / MAP 5120 variants |
| `example/me7/logs/` | real ME7 logs |
| `example/med9/*.ecu`, `example/med9/*.cfg`, `MED9_STOCK.bin` | MED9 definitions + stock BIN |
| `example/motronic/` | Motronic fixtures |

Rules:

- **Temp-copy rule**: never point `BinFilePreferences` / `XdfFilePreferences` at
  a committed fixture — a write would modify the repository. Copy to a temp file
  first (the test bases and `E2eTestBase.loadTune` do this).
- **Fixture-missing policy**: assert existence with a message
  (`assertTrue(file.exists(), "XDF not found: …")`, as the bases do). Tests must
  not skip silently; a platform-gated skip must name its reason in the skip
  message.
- A private fixture corpus exists for maintainers (`internalFixtureTest`);
  nothing in the public repo or tests may depend on its contents.

## State hygiene

The app uses process-wide singletons and `java.util.prefs`:

- `InMemoryPreferencesFactory` (set for every Test task) keeps tests away from
  your real preferences.
- Injected-state tests use `support.GlobalTestStateSnapshot` to capture/restore
  singleton state. Known hazard: a second capture/restore in one JVM corrupts the
  shared ME7/MED17 log-header preference keys (see the comment in
  `BinParserCollectorShutdownTest`) — don't nest or double-apply it.
- E2E tests do **not** use the snapshot; each test fully establishes its own
  state through `E2eTestBase.loadTune` and tears down `BinParser`'s collectors
  with `stopCollectorsForTesting()`.
