# Testing MxT

How tests are organized, how to run them, and the rules every new test —
especially a bug-fix test — must satisfy.

## Test tiers and commands

| Command | What runs | Notes |
|---|---|---|
| `./gradlew test` | Fast regression suite | Excludes tags `internal-fixture`, `contributed-fixture`, `replay`. Runs on the 3-OS PR matrix. |
| `./gradlew replayTest` | Real-wiring end-to-end tests (`src/test/kotlin/replay/`, tag `replay`) | Own JVM with the app's `--add-opens` flags. On Linux needs a display: `xvfb-run -a ./gradlew replayTest`. |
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
   `setTableDefinitionsForTesting` in a replay test.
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

`src/test/kotlin/replay/Med17KfmiopReplayTest.kt` is the template; `Me7KfmiopReplayTest.kt`
is its ME7 mirror. `replay/ReplayTestBase.kt` provides the wiring (`loadTune`, awaits,
`readBinBytes`) and `replay/ComposeInteractions.kt` the interaction helpers
(`editCell`, `pasteBlock`, `clickWriteAndConfirm`). Base-class notes:

- replay tests live under `src/test/kotlin/replay/` and are tagged `@Tag("replay")`
  (inherited from `ReplayTestBase`). The verify script routes them to `replayTest`.
- The A2L/KP/WinOls definition parsers have no stop hook — the separate
  `replayTest` JVM is the isolation mechanism. `XdfParser` and `BinParser` are
  stopped in teardown via their `stopCollectorsForTesting()`, which joins
  in-flight parses.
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

For a local run, set `ORG_GRADLE_PROJECT_mxtInternalFixtures=/path/to/me7-internal`
first (the script's Gradle calls inherit it). Without it the private-data tests
(MED17/404E) read Skipped both ways and show up as undeclared INCONCLUSIVE.

The script diffs BASE...HEAD, finds the added/edited `@Test` functions, reverses
the `src/main/` diff in a throwaway worktree, runs only those tests (via
`./gradlew test --tests …`, or `replayTest` for tests tagged `replay`),
then restores the fix and runs them again. Outcomes per changed test:

| Outcome | Meaning |
|---|---|
| `CAUGHT` | failed without the fix, passed with it — what a bug-fix test must be |
| `NOT CAUGHT` | a new test that passes without the fix: it does not exercise the bug |
| `GUARD` | passes either way, declared with a `Verify-Guard:` line (or `--expect-unchanged 'pkg.Class#method'`): pins behaviour the fix had to keep |
| `UNAFFECTED` | an edited test that passes either way (usually adapted to new API) |
| `INCONCLUSIVE` | could not run without the fix (usually it calls API the fix added, so it does not compile) |
| `BROKEN` | failed even with the fix; or its Gradle task (`test`/`replayTest`) never ran in one of the two runs (both tasks run in one call with `--continue`); or it is declared in an abstract class/interface (not run) |

Exit codes: `0` at least one CAUGHT and nothing bad; `1` any NOT CAUGHT or
BROKEN; `2` nothing conclusive. The last output line is a machine-readable
`SUMMARY caught=… notcaught=… …` for CI.

The PR CI job (`verify-test-catches-bug` in `pull-request.yml`) fails on
NOT CAUGHT / BROKEN and passes doc/test-only PRs automatically. Two
declarations plumb through the cases the script cannot decide alone, one line
per test, in this exact format (the method may be a backticked Kotlin name
containing `' - '` or parentheses; it is matched against the changed tests'
real names, longest first):

```
Verify-Guard: <fully.qualified.TestClass>#<method> - <reason>
Verify-Inconclusive: <fully.qualified.TestClass>#<method> - <reason>
```

**The rule.**

- `Verify-Guard:` declares a behaviour-pinning test that passes with and
  without the fix on purpose. It is only valid for a test observed GUARD, i.e.
  one that actually ran and passed both ways: a test that cannot compile or run
  without the fix is INCONCLUSIVE and must be declared `Verify-Inconclusive`,
  even when in substance it is a guard.
- `Verify-Inconclusive:` is required, per test, when a test is INCONCLUSIVE
  because it needs the fix's API to compile; an undeclared INCONCLUSIVE test
  fails the job even when other tests are CAUGHT. Prove such a test with a
  hand-made mutant instead: re-introduce the broken behaviour by hand on top of
  the fix (keeping the new API) in a scratch worktree, run the test against the
  mutant, and record the result in the reason. The reason must start with one of

  ```
  reproduction: mutant <what> fails
  guard: pins kept behaviour; mutant <what> passes (expected)
  ```

  Any other reason counts as undeclared. A test that cannot be shown to fail
  for the bug's reason does not cover the bug.

One example of each form:

```
Verify-Guard: ui.bulk.BulkApplyOnDiskValuesTest#x axis survives an rk_w write (user report - X axis reset to 0) - pins the round-trip behaviour the fix must keep
Verify-Inconclusive: data.parser.xdf.XdfParserCollectorShutdownTest#stop waits for the parse started by an XDF file change - reproduction: mutant no-op XdfParser.stopCollectorsForTesting() fails
Verify-Inconclusive: ui.bulk.SomePinnedBehaviourTest#bulk apply keeps axis bytes - guard: pins kept behaviour; mutant reordering the write loop passes (expected)
```

**Mismatches.** Declarations are checked against what the script observes:
`Verify-Guard` on a test observed INCONCLUSIVE / CAUGHT / NOT CAUGHT, or
`Verify-Inconclusive` on a test that actually ran, is a `declaration_mismatch`;
the SUMMARY counts them, the log lists them, and the job fails when the count is
not 0. The script's own exit codes (0/1/2) do not change.

**Sources.** CI collects declarations from **commit-message trailers** on the
PR's commits — the route when automation opened the PR and owns its body — and
the **live PR body** fetched from the API, so editing the body and re-running
the job works.

**Precedence.** Each test has at most one declaration: the newest. A later
commit in `base..HEAD` overrides an earlier one, and the PR body overrides every
commit (within one source, the last line wins). The winning line decides on its
own: if it has no ` - <reason>`, or is a `Verify-Inconclusive` line without one
of the prefixes above, the test is undeclared even when an older line was
valid. To change a declaration, add the corrected line to a newer commit or to
the PR body.

**Stale declarations.** A line naming a test that is not in the changed set
(renamed, removed, or a typo) is listed and counted as `stale_declarations` in
the SUMMARY. It is a warning, never a failure.

A changed test runs via `./gradlew replayTest` iff the method, its class, an
enclosing class, or any superclass/interface of those under `src/test` carries
`@Tag("replay")` (also inside `@Tags(...)`; so a subclass of `ReplayTestBase`
needs no tag of its own), wherever the file lives; everything else runs via
`./gradlew test`. A test tagged `@Tag("internal-fixture")` (directly or through a
superclass) runs via `internalFixtureTest` when a corpus root with
`mxt-fixtures/med17-corpus-v1.json` is configured (`--internal-fixtures`,
`ORG_GRADLE_PROJECT_mxtInternalFixtures`, or `../me7-internal`); without one it
is `INCONCLUSIVE` ("internal-fixture test: no corpus root here"), so declare it
with `Verify-Inconclusive:`. A test tagged `@Tag("contributed-fixture")` runs via
`contributedFixtureTest` when the public fixtures are fetched
(`python3 tools/fixtures/fetch_contributed.py`, or `MXT_CONTRIBUTED_FIXTURES`);
without them it is `INCONCLUSIVE`. A changed `@Test` declared in an abstract class or interface
is not expanded to its subclasses: the script reports it `BROKEN` without
running it. Put the `@Test` in a concrete `@Tag("replay")` class. Known limit:
a `sealed` class is not detected as abstract, so a `@Test` declared in one is
not flagged.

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

Worked example (the public ME7 replay test, `Me7KfmiopReplayTest`): in
`example/me7/xdf/8D0907551M-20190711.xdf`, the KFMIOP y (RPM) axis is
`mmedaddress=0x12B04`, 16 × 16-bit, `mmedtypeflags=0x02` (LSB first), equation
`0.250000 * X`; `baseoffset=0`, so that is the file offset.
`xxd -s 0x12b04 -l 32 example/me7/bin/8D0907551M-0002.bin` shows element 12 as
`20 4e` → raw `0x4E20` = 20000 → 20000 × 0.25 = **5000 rpm**. Editing it to
5200 rpm must put `40 51` (20800) at `0x12B1C` — asserted as those literal bytes.

## Fixtures

Committed public example files (used by tests via `File(PROJECT_ROOT, …)`):

| Path | What it is |
|---|---|
| `example/me7/xdf/8D0907551M-20190711.xdf` + `example/me7/bin/8D0907551M-0002.bin` | ME7 551M MBox definition + stock BIN |
| `example/me7/xdf/…16bit-kfzw.xdf`, `example/me7/bin/…` variants | 16-bit KFZW / MAP 5120 variants |
| `example/me7/logs/` | the 12 real ME7 logs the tests name; the rest of the corpus is private, see `example/me7/logs/README.md` |
| `example/med9/*.ecu`, `example/med9/*.cfg`, `MED9_STOCK.bin` | MED9 definitions + stock BIN |
| `example/motronic/` | Motronic fixtures |

**Private MED17 test data** (XDFs, stock BINs, log CSVs) lives in a private
repository and is not part of this public repo. Every test task runs
`./gradlew installPrivateTestData`, which hash-checks and copies it into the
git-ignored paths the tests read, from a checkout next to this repo or from
`-PmxtInternalFixtures=/path/to/checkout`. Tests that need it are annotated
`@RequiresPrivateTestData` / use `support.PrivateTestData.file(...)`:

- **Without access** (outside contributors): those tests are *skipped with a
  reason*, never silently passed — everything else, including the public ME7
  replay test (`Me7KfmiopReplayTest`), runs normally. CI's fork-view job checks
  exactly this configuration.
- **With access** (maintainers, same-repo CI): `-PrequirePrivateTestData=true`
  turns a missing file into a failure, so the private-data tests cannot be
  skipped by accident.

Rules:

- **Temp-copy rule**: never point `BinFilePreferences` / `XdfFilePreferences` at
  a committed or installed fixture — a write would modify it. Copy to a temp file
  first (the test bases and `ReplayTestBase.loadTune` do this).
- **Fixture-missing policy**: public fixtures are asserted to exist with a message
  (`assertTrue(file.exists(), "XDF not found: …")`, as the bases do); private
  fixtures go through `PrivateTestData`, which skips with a named reason or fails
  when required. Tests must not skip silently; a platform-gated skip must name
  its reason in the skip message.
- A private tuned-BIN corpus also exists for maintainers (`internalFixtureTest`);
  nothing in the public repo or tests may depend on its contents.

## State hygiene

The app uses process-wide singletons and `java.util.prefs`:

- `InMemoryPreferencesFactory` (set for every Test task) keeps tests away from
  your real preferences.
- Injected-state tests use `support.GlobalTestStateSnapshot` to capture/restore
  singleton state. Known hazard: a second capture/restore in one JVM corrupts the
  shared ME7/MED17 log-header preference keys (see the comment in
  `BinParserCollectorShutdownTest`) — don't nest or double-apply it.
- replay tests do **not** use the snapshot; each test fully establishes its own
  state through `ReplayTestBase.loadTune` and tears down `BinParser`'s collectors
  with `stopCollectorsForTesting()`.
