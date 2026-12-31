# Testing MxT

How tests are organized, how to run them, and the rules every new test —
especially a bug-fix test — must satisfy.

## Test tiers and commands

| Command | What runs | Notes |
|---|---|---|
| `./gradlew test` | Fast regression suite | Excludes tags `internal-fixture`, `private-a2l`, `contributed-fixture`, `replay`. On pull requests, the 3-OS matrix and the fork-view job run the part of it that reaches the change (see [What CI runs](#what-ci-runs)). |
| `./gradlew replayTest` | Real-wiring end-to-end tests (`src/test/kotlin/replay/`, tag `replay`) | Own JVM with the app's `--add-opens` flags. On Linux needs a display: `xvfb-run -a ./gradlew replayTest`. |
| `./gradlew realTuneTest` | Whole tuning sessions through the real UI, one per BIN, definition and direction (`src/test/kotlin/replay/RealCarTuneTest.kt`, tag `real-tune`) | `-PsweepScope=full` for every car (default `quick`: one per platform), `-PtuneCars=corpus` for the private corpus definitions, `-PtestForks=3` for three processes, `-PtuneShard=2/4`, `-PtuneOnly="404E stock"`. See [Tuning every car](#tuning-every-car). |
| `./gradlew internalFixtureTest` | Private, hash-pinned MED17 corpus: tuned BINs, DTC and big XDFs | Maintainers only; needs the private files (see [Fixtures](#fixtures)). |
| `./gradlew privateA2lTest` | A2L parsing, ECU file generation and UDS requests (tag `private-a2l`) | Requires the private Git LFS A2L files to exercise the tests (see [Fixtures](#fixtures)). |
| `./gradlew releaseCheck` | Pre-release self-check (`test` + `contributedFixtureTest` + full-scope `replayTest` + `internalFixtureTest`) | Auto-fetches contributed fixtures, defaults to `-PsweepScope=full -PrequirePrivateTestData=true`, prints suite totals and UI screenshot path. |
| `./gradlew contributedFixtureTest` | Hash-pinned public contributor fixtures | Fetch first: `python3 tools/fixtures/fetch_contributed.py`. |
| `./gradlew pitest -Ppitest.classes=... -Ppitest.tests=...` | PIT mutation testing of the fast suite, scoped to named classes | On demand only; see [Mutation testing](#mutation-testing). |

After a merge `develop` runs every suite at full scope, once on each system it runs on. Each workflow runs once at a
time: merges that land during a run are tested together in the next one. The run of a merge that a newer one overtook
while it waited shows as cancelled. That is not a failure: the next run has its code.

| Workflow on `develop` | Linux | macOS | Windows |
|---|---|---|---|
| `pull-request.yml` | `test`, the whole `replayTest`, `contributedFixtureTest`, `internalFixtureTest` | `test` | `test`, the whole `replayTest` |
| `real-files.yml` | `binSweepTest`, `realTuneTest` with the corpus cars, `privateA2lTest` | | |

What only a release needs runs once a night in `pre-release.yml`, which then publishes the beta (see
[release.md](release.md)): the [installed app](#installed-customer-workflows), the installer, `binSweepTest` and the
Swedish `test` on Windows, the screenshots, and each past bug before and after its fix when the zoo or the example files
changed since the last beta. To run that on a branch: `gh workflow run pre-release.yml --ref <branch>`. It publishes
nothing there.

So don't add a job that runs some classes of a suite by themselves: the suite has them already. Its report and its
summary show them. Pull requests run one BIN per platform.
Main and test code is compiled once per system for the jobs of `real-files.yml` (all but the A2L one, which uses no
cache) and for the Windows jobs of the other two (`.github/actions/shared-compile`). A new job there `needs` the one
that compiles and uses that action after `setup-gradle`. To run a suite again whatever the cache holds, write `./gradlew replayTest --rerun`:
`--rerun-tasks` compiles everything again too.
`real-files.yml` also runs `privateA2lTest` on same-repository pull requests and pushes to `develop` and `master`.

### A branch at full scope

To know before the merge that every car still tunes and every replay passes, let GitHub run it. It takes about 40
minutes:

```sh
git push origin HEAD:<branch>        # the commit you mean to merge, with develop merged in
gh workflow run real-files.yml --ref <branch> -f scope=full
```

It runs what `develop` runs of `realTuneTest` and `binSweepTest`, and the whole `replayTest`. Don't run these
at `-PsweepScope=full` on your own machine: a sweep keeps it busy for 30 to 70 minutes, and other work waits. There, run
the cars the change touches (`-PtuneOnly="404E stock"`), the replay classes it reaches, or the default scope, which has
one BIN per platform.

All test JVMs run single-forked with
`java.util.prefs.PreferencesFactory=support.InMemoryPreferencesFactory`, so tests
never read or modify your real desktop preferences.

## Tuning every car

`realTuneTest` is the test that MxT can tune the cars we have files for. A session takes one BIN with one of its
definitions, and tunes it up ("more") or down ("less"):

1. New car from the BIN and its definition, through the app's own screens; real logs imported from the tool.
2. On each tab the session reads the values on screen and compares them with the BIN, changes them, writes them, and
   compares the new BIN with the screen: injectors, dead times, port and direct injection with the DS1 copies, fuel
   trims, MAF, throttle, boost sensor, boost ceiling and load axis, load request, limits (knock, exhaust temperature
   and intake temperature ones too), full-load fuel, ignition, boost control, VE model. Each is
   written with the buttons on its own page. What the calculators make of the logs (MAF, fuel
   supply, LDRPID, VE model, throttle) is worked out again from the CSV files by `LogOracle`, which shares no code
   with MxT.
3. The simulator runs the tune against stock: it must list the changed maps, and boost and load must follow the tune.
   "More" on a staged tune, whose request is at its ceiling already, and on MED9, whose load limit MxT has no screen
   for, only has to not go down. Once boost control is fitted to the logs, the car must hold its boost target at
   least as well as the BIN did.
4. The draft is finished and exported. The exported file must differ from stock in the written maps and nowhere else,
   and the app must show the same values after a restart.

Rules for changing it:

- CI logs and reports are public and the MED17 files are not. `PublicLog` blanks every number in a MED17 failure there
  and drops what the app prints. Print nothing from a session except through `step`.
- What a BIN holds is read by `RawXdf`, the test's own XDF reader, and what the logs ask for by `LogOracle`. Never
  replace either with MxT's code.
- A step passes over a map the definition does not have. `RealCars.required` lists what each family's sessions must
  have written, so a map that goes missing fails. When you add a step, add its maps there.
- Where the app cannot do a step on a car, the session checks that it says so and writes nothing: the small S4 KPs and
  the nyet XDF hold at most the boost sensor's maps, and most big MED17 XDFs have no KFLDRL for LDRPID. The
  big XDFs' maps are picked by hand in Setup, by the names in `RealCars.picks`.
- A new BIN or definition goes into `BinSweepPairs` (or the corpus manifest) and is tuned from then on.
  `RealCarsInventoryTest` fails on a file no session loads, unless `RealCars.leftOut` says why.
- Each session leaves how far it moved every map in `build/reports/real-tune/`;
  `python3 tools/real-files/summarize_tunes.py build/reports/real-tune` prints the table CI shows. The reports carry
  percentages, not values: the MED17 maps are private.

## The end-to-end recipe (real wiring)

The app's data loop is: `ProjectStore` (`car.json`) → `AppProjectController` →
`StoreCalibrationRepository` (stateless parsers) → `CalibrationState` (`StateFlow`)
→ ViewModels / Compose screens; a committed write (`BinWriteGateway` → `BinWriter.writeBatch`)
increments `commitCount`, which re-parses the draft BIN from disk and refreshes every
screen. An end-to-end test must exercise that real loop, not inject fake maps around it:

1. **Load real files through the real Koin + `ProjectStore` wiring.** Copy the
   committed fixture XDF+BIN to temp files and open a car / attach files via
   `ReplayTestBase.loadTune(...)` (which runs on the real `mxTStoreAppModule` Koin
   graph over a temp `ProjectStore`). Wait for `StoreCalibrationRepository.state`
   to publish the real parsed tables. Never inject fake `CalibrationRepository`
   data in a replay test.
2. **Manipulate on screen** via test tags. The two table components use
   different tag dialects:
   - `ui.components.MapTable`: cells `"$prefix-cell-$row-$col"`, root `"$prefix-root"`
   - `ui.components.MapAxis`: cells `"${prefix}_cell_${row}_${col}"`, root `"${prefix}_root"`
3. **Verify the shown output** before editing (the stock value must match your
   hand derivation — a wrong derivation should fail here, loudly).
4. **Write** through the production dialog: click `"Write <label>"`, assert the
   confirmation text, click `"Yes"`.
5. **Verify the bytes on disk** at the hand-derived address, and **verify the
   post-re-parse values**: wait for `StoreCalibrationRepository.state` to publish
   the new value and assert the screen shows it.

`src/test/kotlin/replay/Med17KfmiopReplayTest.kt` is the template; `Me7KfmiopReplayTest.kt`
is its ME7 mirror. `replay/ReplayTestBase.kt` provides the wiring (`loadTune`, awaits,
`readBinBytes`, `fixture` Koin graph) and `replay/ComposeInteractions.kt` the interaction
helpers (`editCell`, `pasteBlock`, `clickWriteAndConfirm`). Base-class notes:

- replay tests live under `src/test/kotlin/replay/` and are tagged `@Tag("replay")`
  (inherited from `ReplayTestBase`). The verify script routes them to `replayTest`.
- `runReplayUiTest` doesn't paint the window, which is most of a replay's time. Everything else runs as in the
  app, drawing code included. A test that reads colours or takes a picture (`captureToImage`) passes
  `paint = true`; without it the picture is solid magenta.
- In `runReplayUiTest`, `waitForIdle` and every look at the screen also wait for the app's background work
  (`support.AppDispatchers`). To step through a screen while that work is unfinished, such as one that shows
  "Loading", hold it with a `WorkGate`: give the fixture `GatedDispatchers(gate)`.
- Each test runs inside an isolated temp `ProjectStore` and `KoinApplication`
  (`TestCarFixture`), which closes `StoreCalibrationRepository` and cancels/joins
  its parse scope in teardown.
- Await predicates must match content unique to the loaded file or edit (a named
  map with a known value), never mere non-emptiness — a stale emission from a
  previous test would satisfy a weak predicate.
- `pasteBlock` uses the real system clipboard (fine locally and under xvfb) and
  is the least deterministic helper; prefer `editCell` for assertions.

## What CI runs

On a pull request, `skyhook affected` picks the tests that reach the change, and
runs all of them when it can't tell. See the list with `skyhook affected`.

- The `test` matrix and the fork-view job run the picked tests of `./gradlew test`.
- The contributed-fixture, replay and Windows replay jobs get the picked classes
  of their tags from the `plan` job. A job with none is skipped.
- The BIN sweep in `real-files.yml` runs only when the change reaches it.
- A later push to the same pull request leaves out what already passed and
  nothing has changed for.
- `develop` merges through GitHub's merge queue. An entry runs, on Linux only, the
  tests that both its change and what landed since its pull request's run reach:
  none when `develop` has not moved. So don't merge `develop` into a branch just
  because it moved: that repeats the whole round. Do it for a conflict. The fork
  view, the bug-fix check and `real-files.yml` don't run in the queue.
- As a last resort for deadlocks or non-Compose hangs (Compose drawing errors and
  `waitForIdle` spins now fail the test at once inside `support/ReplayCompose.kt`),
  a test process in which no test starts or ends for 25 minutes (30 outside CI)
  is ended by `support.HangGuard`. The log then has a line with `HANG:`, the
  test and the stack of every thread. The packaged app has no such output: there
  the last `[START]` line names the case.

## Installed customer workflows

Beta and stable releases pass their own `windows-packages` artifact to
`windows-verification.yml`. The installer smoke and the packaged workflow are
separate checks. The latter runs the named cases in `tools/acceptance/cases.tsv`
under en-US and sv-SE, each on a clean install and an upgrade from an MSI with
a lower version built from the same source. Standalone runs use the preview MSI.
The release callers also request full scope for the Gradle replays and BIN sweep.

The test-only Java agent runs inside the launcher before the desktop entry point.
It checks the bundled JVM, production class locations, format locale and strict
private fixtures. JUnit drives Compose with scripted file choices, an isolated
preferences factory and temporary project stores. A second process reopens the
DAZA and DNWA projects, verifies the saved revisions and creates R2 from R1.
Only the JSON result with case names, source SHA and digests is uploaded by the
installed-workflow job. Never distribute the agent or project directories.
The agent needs the checkout, test resources and Gradle cache where it was built.

To rehearse on macOS with the private checkout alongside MxT, run from the repo root.

```sh
./gradlew --no-daemon -PtestForks=1 -PrequirePrivateTestData=true createDistributable packagedReplayAgent
for locale in en-US sv-SE; do
  python3 tools/acceptance/verify.py package build/compose/binaries/main/app/MxT.app/Contents/MacOS/MxT --locale "$locale" || exit 1
done
python3 -m unittest discover -s tools/acceptance
```

On a dedicated Windows 11 machine, install the candidate MSI and run the same
Gradle command with `gradlew.bat`. Use `python tools/acceptance/verify.py package "C:\Program Files\MxT\MxT.exe" --locale sv-SE`
and repeat for en-US. Local runs are labeled rehearsals. Windows includes the
two Windows-only file lock tests. After a full Gradle replay run, check named
methods with `python3 tools/acceptance/verify.py reports build/test-results/replayTest`.
If a required test is renamed, update its row alongside the test.

Hosted Windows coverage does not certify Windows 11 on a customer machine.
To close an individual incident, reproduce it on the failing version and compare
the candidate under the same OS, locale, profile, injector settings and original
input hashes. Work on copies. Record the exact selected tables, before/after
ranges, reloaded values and refusal messages privately. For the partial trim
report, check all 63 selections, including the 20 formerly rejected ones.
A rejected write must preserve every byte. Confirm the native file picker,
clipboard and keyboard navigation on the installed desktop separately.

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
the `src/main/` changes across the app, `core` and ECU modules in a throwaway
worktree, runs only those tests (via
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
with `Verify-Inconclusive:`. A test tagged `@Tag("private-a2l")` (directly or
through a superclass) runs via `privateA2lTest` when every private A2L file is
installed under the same root ([Fixtures](#fixtures)); without them it is
`INCONCLUSIVE` ("private-a2l test: private A2L files not installed here"), which
is what the pull request gate reports, so declare it with `Verify-Inconclusive:`.
A test tagged `@Tag("contributed-fixture")` runs via
`contributedFixtureTest` when the public fixtures are fetched
(`python3 tools/fixtures/fetch_contributed.py`, or `MXT_CONTRIBUTED_FIXTURES`);
without them it is `INCONCLUSIVE`. A changed `@Test` declared in an abstract class or interface
is not expanded to its subclasses: the script reports it `BROKEN` without
running it. Put the `@Test` in a concrete `@Tag("replay")` class. Known limit:
a `sealed` class is not detected as abstract, so a `@Test` declared in one is
not flagged.

## Mutation testing

PIT injects faults into the production bytecode (a flipped condition, a dropped call, a
null return) and re-runs the tests that cover the changed line. A surviving mutant is
behaviour no test pins down. Use it after writing a guard test, and to check that a bug
fix's test is not decoration. It never runs as part of `test`, `check` or `build`, and
there is no CI job for it.

```bash
./gradlew pitest -Ppitest.classes='domain.model.wdkugdn.*' -Ppitest.tests='domain.model.wdkugdn.*'
```

| Flag | Meaning | Default |
|---|---|---|
| `-Ppitest.classes=<glob,glob>` | Classes to mutate. A glob matches the fully qualified class name; end a class name with `*` to include its inner classes and lambdas (`domain.model.rlsol.Rlsol*`). Logic in a `companion object` lives in `Outer$Companion`. | `domain.*,data.*,cli.*` (not `ui`) |
| `-Ppitest.tests=<glob,glob>` | Test classes to run. PIT runs every test in this set once to learn which tests cover which lines, so name only the tests that cover the target. | `domain.*,data.*,cli.*,zoo.*` |
| `-Ppitest.threads=<n>` | Mutation threads | `2` |
| `-Ppitest.verbose=true` | PIT's own diagnostics | off |

To mutate the lines a diff changed, pass the changed classes and their test classes. The
default test set is the fast suite minus `ui.*`, so a one-class run with the default takes about
a minute before it mutates anything. PIT needs every test it runs to pass unmutated, and
runs them in one JVM rather than `test`'s parallel forks, so the default set leaves out
`ui.*` (two `MapTableInteractionTest` cases did not pass under PIT and stopped the run). It
excludes the same tags as `test` (`replay`, `bin-sweep`, `internal-fixture`,
`contributed-fixture`). Tests that need the private MED17 data are skipped when it is not
installed, the same as under `test`.

Gradle skips the task when its inputs are unchanged since the last run; add `--rerun` to run
it again.

Reading the report, `build/reports/pitest/index.html` (also `mutations.xml`): `KILLED`
means a test failed, which is what you want; `SURVIVED` means every covering test passed
with the fault in place; `NO_COVERAGE` means no test runs that line; `TIMED_OUT` counts as
killed. Work through survivors by line: either a test is missing an assertion or the
mutation is equivalent. The console ends with a statistics block (mutations generated,
killed, no coverage, test strength).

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
git-ignored paths the tests read, from a checkout next to this repo or from the
one `mxtInternalFixtures` names. Set that once per computer, in
`~/.gradle/gradle.properties` (`mxtInternalFixtures=/path/to/me7-internal`), and
leave `-PmxtInternalFixtures=...` off the command line: a command that names a
folder of one computer can't run on another. Tests that need the data are annotated
`@RequiresPrivateTestData` / use `support.PrivateTestData.file(...)`:

- **Without access** (outside contributors): those tests are *skipped with a
  reason*, never silently passed — everything else, including the public ME7
  replay test (`Me7KfmiopReplayTest`), runs normally. CI's fork-view job checks
  exactly this configuration.
- **With access** (maintainers, same-repo CI): `-PrequirePrivateTestData=true`
  turns a missing file into a failure, so the private-data tests cannot be
  skipped by accident.

The MED9 DAMOS A2L comes with the regular private data and its tests run in `test`.
For `privateA2lTest`, fetch the `vag/a2l/**` files with Git LFS in me7-internal.
The installer hash-checks them and copies them into `technical/vag/a2l/`. Missing
A2L files skip the tests locally and fail `privateA2lTest` under
`-PrequirePrivateTestData=true`. Same-repository CI fetches these LFS files for this tier.

Rules:

- **Temp-copy rule**: never point a car's `ProjectStore` BIN/XDF import or
  `BinWriter` at a committed or installed fixture — a write would modify it.
  Copy to a temp file first (the test bases, `TestCarFixture`, and
  `ReplayTestBase.loadTune` do this).
- **Fixture-missing policy**: public fixtures are asserted to exist with a message
  (`assertTrue(file.exists(), "XDF not found: …")`, as the bases do); private
  fixtures go through `PrivateTestData`, which skips with a named reason or fails
  when required. Tests must not skip silently; a platform-gated skip must name
  its reason in the skip message.
- A private MED17 corpus (tuned BINs, DTC and big XDFs) also exists for maintainers (`internalFixtureTest`);
  nothing in the public repo or tests may depend on its contents.

## State hygiene

Per-car state lives in `ProjectStore` (`car.json`) and isolated Koin graphs, not
process-wide singletons:

- `InMemoryPreferencesFactory` (set for every Test task) keeps `AppUiPreferences`
  and `LegacyPreferencesMigration` tests away from your real desktop preferences.
- UI and integration tests use `support.TestCarFixture` (isolated temp
  `ProjectStore` + `KoinApplication` + `ProvideKoin`) or `support.FakeDomainPorts`
  for fast unit tests. Always close `TestCarFixture` in teardown (`@AfterEach`) so
  `StoreCalibrationRepository` cancels/joins its parse scope and `StoreProjectWorkspaceRepository`
  resets default log contract headers.
- Replay tests create a fresh `TestCarFixture` per test via `ReplayTestBase.loadTune`
  and close it in `@AfterEach`.
