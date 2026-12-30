#!/usr/bin/env python3
"""Unit tests (stdlib only) for scripts/verify-test-catches-bug.

Run directly: python3 scripts/test_verify_test_catches_bug.py
The verify CI job runs this before the real verification.
"""
import importlib.machinery
import importlib.util
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

_path = Path(__file__).resolve().parent / "verify-test-catches-bug"
_loader = importlib.machinery.SourceFileLoader("vtcb", str(_path))
_spec = importlib.util.spec_from_loader("vtcb", _loader)
vtcb = importlib.util.module_from_spec(_spec)
sys.modules["vtcb"] = vtcb  # dataclasses resolve annotations through sys.modules
_loader.exec_module(vtcb)


class ProductionPaths(unittest.TestCase):
    def test_reverts_app_core_and_ecu_sources_only(self):
        for root in ("", "core/", "ecu-med17/", "ecu-me7/", "ecu-motronic/", "ecu-med9/"):
            with self.subTest(root=root):
                self.assertTrue(vtcb.is_production(root + "src/main/kotlin/Target.kt"))
                self.assertTrue(vtcb.is_production(root + "src/main/resources/profiles/p.mxtprofile.json"))
                self.assertFalse(vtcb.is_production(root + "src/test/kotlin/TargetTest.kt"))
                self.assertFalse(vtcb.is_production(root + "build.gradle.kts"))
        self.assertTrue(vtcb.is_production("example/motronic/06A906018CG.xdf"))
        self.assertTrue(vtcb.is_production("example/me7/kp/8D0907551M-20190711.kp"))
        self.assertTrue(vtcb.is_production("example/me7/kp/8D0907551M-20190711.csv"))
        self.assertFalse(vtcb.is_production("example/me7/logs/me7/me7logger.csv"))
        self.assertFalse(vtcb.is_production("example/me7/logs/README.md"))
        self.assertFalse(vtcb.is_production("example/me7/bin/8D0907551M-0002.bin"))
        self.assertFalse(vtcb.is_production("tools/src/main/example.kt"))

    def test_reverts_example_definition_fix_so_test_reads_caught(self):
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            xdf = Path("example/motronic/xdf/demo.xdf")
            test = Path("src/test/kotlin/XdfFixTest.kt")

            def git(*args):
                return vtcb.git(*args, cwd=repo).strip()

            git("init", "-q")
            git("config", "user.name", "Verifier Test")
            git("config", "user.email", "verifier@example.invalid")
            git("config", "commit.gpgsign", "false")
            (repo / xdf).parent.mkdir(parents=True)
            (repo / xdf).write_text("<XDF>buggy</XDF>\n")
            git("add", str(xdf))
            git("commit", "-qm", "Baseline XDF")
            base = git("rev-parse", "HEAD")

            (repo / xdf).write_text("<XDF>fixed</XDF>\n")
            (repo / test).parent.mkdir(parents=True)
            (repo / test).write_text("class XdfFixTest {\n    @Test\n    fun rejectsBuggyXdf() {}\n}\n")
            git("add", str(xdf), str(test))
            git("commit", "-qm", "Fix XDF")

            def run_tests(worktree, tests, label, *args, **kwargs):
                text = (worktree / xdf).read_text()
                outcome = "Passed" if "fixed" in text else "Failed"
                return vtcb.Run(results={item.key: outcome for item in tests})

            with mock.patch.object(vtcb.Path, "cwd", return_value=repo), mock.patch.object(
                vtcb, "run_tests", side_effect=run_tests
            ), mock.patch.object(sys, "argv", ["verify-test-catches-bug", "--base", base]):
                self.assertEqual(0, vtcb.main())

    def test_example_files_a_test_reads_are_not_reverted(self):
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            source = Path("src/main/kotlin/Fix.kt")
            inputs = [Path("example/me7/logs/new.csv"), Path("example/me7/xdf/new.xdf")]
            test = Path("src/test/kotlin/FixTest.kt")

            def git(*args):
                return vtcb.git(*args, cwd=repo).strip()

            git("init", "-q")
            git("config", "user.name", "Verifier Test")
            git("config", "user.email", "verifier@example.invalid")
            git("config", "commit.gpgsign", "false")
            (repo / source).parent.mkdir(parents=True)
            (repo / source).write_text("buggy\n")
            git("add", str(source))
            git("commit", "-qm", "Baseline")
            base = git("rev-parse", "HEAD")

            (repo / source).write_text("fixed\n")
            for path in (*inputs, test):
                (repo / path).parent.mkdir(parents=True, exist_ok=True)
                (repo / path).write_text("class FixTest {\n    @Test\n    fun readsTheNewFiles() {}\n}\n")
                git("add", str(path))
            git("add", str(source))
            git("commit", "-qm", "Fix")
            seen = {}

            def run_tests(worktree, tests, label, *args, **kwargs):
                seen[label] = [(worktree / path).is_file() for path in inputs]
                outcome = "Passed" if "fixed" in (worktree / source).read_text() else "Failed"
                return vtcb.Run(results={item.key: outcome for item in tests})

            with mock.patch.object(vtcb.Path, "cwd", return_value=repo), mock.patch.object(
                vtcb, "run_tests", side_effect=run_tests
            ), mock.patch.object(sys, "argv", ["verify-test-catches-bug", "--base", base]):
                self.assertEqual(0, vtcb.main())
            self.assertTrue(seen)
            self.assertTrue(all(all(there) for there in seen.values()), seen)

    def test_restores_source_when_production_moves_between_modules(self):
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            old = Path("src/main/kotlin/Calculation.kt")
            new = Path("core/src/main/kotlin/Calculation.kt")
            test = Path("src/test/kotlin/MoveTest.kt")

            def git(*args):
                return vtcb.git(*args, cwd=repo).strip()

            git("init", "-q")
            git("config", "user.name", "Verifier Test")
            git("config", "user.email", "verifier@example.invalid")
            git("config", "commit.gpgsign", "false")
            git("config", "diff.renames", "true")
            (repo / old).parent.mkdir(parents=True)
            (repo / old).write_text("fun calculate() = 1\n")
            git("add", str(old))
            git("commit", "-qm", "Before move")
            base = git("rev-parse", "HEAD")
            (repo / new).parent.mkdir(parents=True)
            git("mv", str(old), str(new))
            (repo / test).parent.mkdir(parents=True)
            (repo / test).write_text("class MoveTest {\n    @Test\n    fun keepsCalculation() {}\n}\n")
            git("add", str(test))
            git("commit", "-qm", "Move calculation")

            def run_tests(worktree, tests, label, *args, **kwargs):
                source, absent = (old, new) if label == "without-fix" else (new, old)
                self.assertTrue((worktree / source).is_file(), f"{label} must contain {source}")
                self.assertFalse((worktree / absent).exists(), f"{label} must omit {absent}")
                return vtcb.Run(results={item.key: "Passed" for item in tests})

            with mock.patch.object(vtcb.Path, "cwd", return_value=repo), mock.patch.object(
                vtcb, "run_tests", side_effect=run_tests
            ), mock.patch.object(sys, "argv", [
                "verify-test-catches-bug", "--base", base, "--expect-unchanged", "MoveTest#keepsCalculation"
            ]):
                self.assertEqual(2, vtcb.main())


def tests_in(path, source):
    lines = source.splitlines()
    return vtcb.collect_tests(path, lines, [], set(range(1, len(lines) + 1)))


class RoutingByTag(unittest.TestCase):
    def test_class_level_tag_outside_replay_routes_to_replay_task(self):
        tests = tests_in("src/test/kotlin/ui/screens/AxisRescalerBug20E2ETest.kt", """\
package ui.screens
import org.junit.jupiter.api.Tag
import kotlin.test.Test
@Tag("replay")
class AxisRescalerBug20E2ETest {
    @Test
    fun rescaleSurvivesWrite() {}
}
""")
        self.assertEqual([("ui.screens.AxisRescalerBug20E2ETest#rescaleSurvivesWrite", "replayTest")],
                         [(t.key, t.task) for t in tests])

    def test_tags_container_annotation_counts(self):
        tests = tests_in("src/test/kotlin/x/T.kt", """\
package x
@Tags(Tag("slow"), Tag("replay"))
class T {
    @Test
    fun a() {}
}
""")
        self.assertEqual("replayTest", tests[0].task)

    def test_method_level_tag_routes_only_that_method(self):
        tests = tests_in("src/test/kotlin/x/MixedTest.kt", """\
package x
class MixedTest {
    @Test
    @Tag("replay")
    fun realWiring() {}

    @Test
    fun plainUnit() {}
}
""")
        by_name = {t.name: t.task for t in tests}
        self.assertEqual({"realWiring": "replayTest", "plainUnit": "test"}, by_name)

    def test_one_line_test_annotation_is_a_changed_test(self):
        tests = tests_in("src/test/kotlin/x/OneLineTest.kt", """\
package x
class OneLineTest {
    @Test fun oneLine() {}
    @DisplayName("writes (and re-reads)") @Test internal fun `named one-liner`() = Unit
    @ParameterizedTest @ValueSource(ints = [1, 2]) fun parameterized(x: Int) {}
}
""")
        self.assertEqual([("x.OneLineTest#oneLine", "test"),
                          ("x.OneLineTest#named one-liner", "test"),
                          ("x.OneLineTest#parameterized", "test")],
                         [(t.key, t.task) for t in tests])

    def test_one_line_test_with_replay_tag_routes_to_replay(self):
        tests = tests_in("src/test/kotlin/x/OneLineReplayTest.kt", """\
package x
class OneLineReplayTest {
    @Test @Tag("replay") fun realWiring() {}
    @Test fun plainUnit() {}
}
""")
        self.assertEqual({"realWiring": "replayTest", "plainUnit": "test"}, {t.name: t.task for t in tests})

    def test_untagged_test_under_replay_dir_routes_to_test(self):
        tests = tests_in("src/test/kotlin/replay/HelperTest.kt", """\
package replay
class HelperTest {
    @Test
    fun pureHelper() {}
}
""")
        self.assertEqual("test", tests[0].task)


REPLAY_TEST_BASE = """\
package replay
import org.junit.jupiter.api.Tag
@Tag("replay")
abstract class ReplayTestBase {
    fun setUpHarness() {}
}
"""


class RoutingThroughSuperclasses(unittest.TestCase):
    """@Tag is @Inherited: a concrete subclass of a tagged base is a replay test even
    when it does not repeat the tag, and wherever its file lives."""

    def index(self, **files):
        return vtcb.build_class_index({p: src.splitlines() for p, src in files.items()})

    def changed(self, path, source, index):
        lines = source.splitlines()
        return vtcb.collect_tests(path, lines, [], set(range(1, len(lines) + 1)), index)

    def test_subclass_of_tagged_base_routes_to_replay_without_repeating_the_tag(self):
        index = self.index(**{"src/test/kotlin/replay/ReplayTestBase.kt": REPLAY_TEST_BASE})
        tests = self.changed("src/test/kotlin/ui/screens/RescalerE2ETest.kt", """\
package ui.screens
import replay.ReplayTestBase
import kotlin.test.Test
class RescalerE2ETest : ReplayTestBase() {
    @Test
    fun `rescale survives a write`() {}
}
""", index)
        self.assertEqual([("ui.screens.RescalerE2ETest#rescale survives a write", "replayTest", None)],
                         [(t.key, t.task, t.abstract_owner) for t in tests])

    def test_tag_resolves_through_a_two_level_chain_and_interfaces(self):
        index = self.index(**{
            "src/test/kotlin/replay/ReplayTestBase.kt": REPLAY_TEST_BASE,
            "src/test/kotlin/replay/KfmiopBase.kt": """\
package replay
abstract class KfmiopBase(
    val fixture: String,
) : ReplayTestBase(), AutoCloseable {
    override fun close() {}
}
""",
        })
        tests = self.changed("src/test/kotlin/replay/Me7KfmiopE2ETest.kt", """\
package replay
class Me7KfmiopE2ETest : KfmiopBase("me7") {
    @Test
    fun writesKfmiop() {}
}
""", index)
        self.assertEqual("replayTest", tests[0].task)

    def test_untagged_superclass_chain_routes_to_test(self):
        index = self.index(**{"src/test/kotlin/support/FixtureBase.kt": """\
package support
abstract class FixtureBase {
}
"""})
        tests = self.changed("src/test/kotlin/x/ParserTest.kt", """\
package x
import support.FixtureBase
class ParserTest : FixtureBase() {
    @Test
    fun parses() {}
}
""", index)
        self.assertEqual("test", tests[0].task)

    def test_test_declared_in_an_abstract_class_is_flagged_and_broken(self):
        index = self.index(**{"src/test/kotlin/replay/ReplayTestBase.kt": REPLAY_TEST_BASE})
        tests = self.changed("src/test/kotlin/replay/SharedWriteChecks.kt", """\
package replay
abstract class SharedWriteChecks : ReplayTestBase() {
    @Test
    fun `write lands on disk`() {}
}
""", index)
        self.assertEqual([("replay.SharedWriteChecks#write lands on disk", "replayTest", "replay.SharedWriteChecks")],
                         [(t.key, t.task, t.abstract_owner) for t in tests])
        verdicts = vtcb.classify(tests, vtcb.Run(), vtcb.Run(), set())
        self.assertEqual(tests, verdicts["BROKEN"])
        self.assertIn("abstract", tests[0].outcome_without)
        self.assertIn('concrete @Tag("replay") class', vtcb.abstract_owner_message(tests[0]))

    def test_test_declared_in_an_interface_is_flagged(self):
        tests = self.changed("src/test/kotlin/x/Contract.kt", """\
package x
interface WriterContract {
    @Test
    fun roundTrips() {}
}
""", {})
        self.assertEqual("x.WriterContract", tests[0].abstract_owner)


class Declarations(unittest.TestCase):
    def _tests(self):
        mk = lambda cls, name, task="test": vtcb.ChangedTest(task=task, file="f.kt", class_fqn=cls, name=name)
        return [
            mk("pkg.BulkApplyOnDiskValuesTest",
               "x axis survives an rk_w write (user report - X axis reset to 0)"),
            mk("pkg.BulkApplyOnDiskValuesTest", "x axis survives an rk_w write"),
            mk("replay.Med17KfmiopReplayTest", "editWriteReparseShowsNewRpmOnKfmiopScreen", "replayTest"),
        ]

    def parse(self, lines):
        warnings = []
        guards, inconclusive = vtcb.parse_declarations(lines, self._tests(), warn=warnings.append)
        return guards, inconclusive, warnings

    def test_from_git_log_and_body_text(self):
        git_log = [
            "fix: the thing",
            "",
            "Verify-Inconclusive: replay.Med17KfmiopReplayTest#editWriteReparseShowsNewRpmOnKfmiopScreen - reproduction: mutant suppressing BinParser.init() fails",
        ]
        body = ["Some PR text", "Verify-Guard: pkg.BulkApplyOnDiskValuesTest#x axis survives an rk_w write - pins round-trip"]
        guards, inconclusive, warnings = self.parse(git_log + body)
        self.assertEqual({"pkg.BulkApplyOnDiskValuesTest#x axis survives an rk_w write"}, guards)
        self.assertEqual({"replay.Med17KfmiopReplayTest#editWriteReparseShowsNewRpmOnKfmiopScreen"}, inconclusive)
        self.assertEqual([], warnings)

    def test_longest_name_wins_for_names_containing_dash_and_parens(self):
        line = ("Verify-Guard: pkg.BulkApplyOnDiskValuesTest#x axis survives an rk_w write "
                "(user report - X axis reset to 0) - pins the 77a6e7e behaviour")
        guards, _, warnings = self.parse([line])
        self.assertEqual(
            {"pkg.BulkApplyOnDiskValuesTest#x axis survives an rk_w write (user report - X axis reset to 0)"},
            guards)
        self.assertEqual([], warnings)

    def test_shorter_name_still_resolves_with_its_own_reason(self):
        guards, _, warnings = self.parse(
            ["Verify-Guard: pkg.BulkApplyOnDiskValuesTest#x axis survives an rk_w write - reason here"])
        self.assertEqual({"pkg.BulkApplyOnDiskValuesTest#x axis survives an rk_w write"}, guards)
        self.assertEqual([], warnings)

    def test_malformed_lines_warn_and_are_ignored(self):
        guards, inconclusive, warnings = self.parse([
            "Verify-Guard: no hash separator here - reason",
            "Verify-Guard: pkg.Unknown#whatever - reason",
            "Verify-Guard: pkg.BulkApplyOnDiskValuesTest#x axis survives an rk_w write",   # no reason
            "Verify-Inconclusive: pkg.BulkApplyOnDiskValuesTest#not a real test - reason",
        ])
        self.assertEqual(set(), guards)
        self.assertEqual(set(), inconclusive)
        self.assertEqual(4, len(warnings))

    def test_duplicates_collapse(self):
        line = "Verify-Guard: pkg.BulkApplyOnDiskValuesTest#x axis survives an rk_w write - reason"
        guards, _, _ = self.parse([line, line, line])
        self.assertEqual(1, len(guards))

    def test_inconclusive_reason_requires_prefix(self):
        prefix = "Verify-Inconclusive: replay.Med17KfmiopReplayTest#editWriteReparseShowsNewRpmOnKfmiopScreen - "
        for reason, accepted in [
            ("reproduction: mutant suppressing BinParser.init() fails", True),
            ("guard: pins kept behaviour; mutant reordering the loop passes (expected)", True),
            ("needs the new hook to compile; mutant proven", False),
            ("mutant fails (reproduction)", False),
        ]:
            _, inconclusive, warnings = self.parse([prefix + reason])
            if accepted:
                self.assertEqual(1, len(inconclusive), reason)
                self.assertEqual([], warnings, reason)
            else:
                self.assertEqual(set(), inconclusive, reason)
                self.assertEqual(1, len(warnings), reason)
                self.assertIn("treated as undeclared", warnings[0])


class Precedence(unittest.TestCase):
    """Each test keeps its newest declaration: later commit > earlier commit; PR body > all commits."""
    KEY = "replay.Med17KfmiopReplayTest#editWriteReparseShowsNewRpmOnKfmiopScreen"
    GUARD = f"Verify-Guard: {KEY} - pins the write path"
    INCONCLUSIVE = f"Verify-Inconclusive: {KEY} - reproduction: mutant suppressing BinParser.init() fails"
    UNPREFIXED = f"Verify-Inconclusive: {KEY} - needs the new hook to compile"

    def resolve(self, sources):
        tests = [vtcb.ChangedTest(task="replayTest", file="f.kt", class_fqn="replay.Med17KfmiopReplayTest",
                                  name="editWriteReparseShowsNewRpmOnKfmiopScreen")]
        warnings = []
        return vtcb.resolve_declarations(sources, tests, warn=warnings.append), warnings

    def test_newest_commit_wins_over_older_commits(self):
        out, _ = self.resolve([("commit old", [self.GUARD]), ("commit new", [self.INCONCLUSIVE])])
        self.assertEqual(set(), out.guards)
        self.assertEqual({self.KEY}, out.inconclusive)
        out, _ = self.resolve([("commit old", [self.INCONCLUSIVE]), ("commit new", [self.GUARD])])
        self.assertEqual({self.KEY}, out.guards)
        self.assertEqual(set(), out.inconclusive)

    def test_body_overrides_all_commits(self):
        out, _ = self.resolve([("commit a", [self.INCONCLUSIVE]), ("commit b", [self.INCONCLUSIVE]),
                               ("pr-body.txt", [self.GUARD])])
        self.assertEqual({self.KEY}, out.guards)
        self.assertEqual(set(), out.inconclusive)

    def test_newest_invalid_line_leaves_test_undeclared(self):
        out, warnings = self.resolve([("commit a", [self.INCONCLUSIVE]), ("pr-body.txt", [self.UNPREFIXED])])
        self.assertEqual(set(), out.guards | out.inconclusive)
        self.assertTrue(any("treated as undeclared" in w for w in warnings), warnings)

    def test_last_line_wins_within_one_source(self):
        out, _ = self.resolve([("pr-body.txt", [self.GUARD, self.INCONCLUSIVE])])
        self.assertEqual({self.KEY}, out.inconclusive)
        self.assertEqual(set(), out.guards)

    def test_commit_messages_are_read_oldest_first(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            run = lambda *a: subprocess.run(["git", *a], cwd=repo, check=True, capture_output=True, text=True)
            run("init", "-q")
            run("config", "user.email", "t@example.invalid")
            run("config", "user.name", "t")
            run("commit", "-q", "--allow-empty", "-m", "base")
            run("commit", "-q", "--allow-empty", "-m", f"older\n\n{self.GUARD}")
            run("commit", "-q", "--allow-empty", "-m", f"newer\n\n{self.INCONCLUSIVE}")
            sources = vtcb.commit_messages(repo, "HEAD~2..HEAD")
        self.assertEqual(["older", "newer"], [lines[0] for _, lines in sources])
        out, _ = self.resolve(sources)
        self.assertEqual({self.KEY}, out.inconclusive)
        self.assertEqual(set(), out.guards)


class StaleDeclarations(unittest.TestCase):
    def test_stale_declaration_is_a_warning_not_a_failure(self):
        tests = [vtcb.ChangedTest(task="test", file="f.kt", class_fqn="pkg.T", name="m")]
        stale_line = "Verify-Guard: pkg.Removed#gone - pinned something once"
        warnings = []
        out = vtcb.resolve_declarations([("commit a", [stale_line]), ("pr-body.txt", [stale_line])],
                                        tests, warn=warnings.append)
        self.assertEqual([("commit a", stale_line)], out.stale)       # listed once
        self.assertEqual(set(), out.guards | out.inconclusive)
        self.assertTrue(any("stale declaration" in w for w in warnings), warnings)

        verdicts = {k: [] for k in vtcb.EMPTY_VERDICTS}
        verdicts["CAUGHT"].append(tests[0])
        self.assertEqual([], vtcb.declaration_mismatches(verdicts, out.guards, out.inconclusive))
        self.assertEqual(0, vtcb.exit_code(verdicts))
        summary = vtcb.summary_line(verdicts, 1, 1, 0, 0, len(out.stale))
        self.assertIn(" stale_declarations=1 ", summary)
        self.assertIn(" declaration_mismatch=0 ", summary)

    def test_ci_does_not_fail_on_stale_declarations(self):
        workflow = (Path(__file__).resolve().parent.parent / ".github/workflows/pull-request.yml").read_text()
        step = workflow[workflow.index("get stale_declarations"):]
        step = step[:step.index("fi\n")]
        self.assertIn("::warning::", step)
        self.assertNotIn("exit 1", step)


class DeclarationMismatches(unittest.TestCase):
    KEY = "pkg.T#m"

    def mismatches(self, verdict, guards=frozenset(), inconclusive=frozenset()):
        t = vtcb.ChangedTest(task="test", file="f.kt", class_fqn="pkg.T", name="m")
        verdicts = {k: [] for k in vtcb.EMPTY_VERDICTS}
        verdicts[verdict].append(t)
        return vtcb.declaration_mismatches(verdicts, set(guards), set(inconclusive))

    def test_guard_on_inconclusive_mismatches(self):
        out = self.mismatches("INCONCLUSIVE", guards={self.KEY})
        self.assertEqual(1, len(out))
        self.assertIn("observed INCONCLUSIVE", out[0][1])

    def test_guard_on_caught_and_notcaught_mismatches(self):
        for verdict in ("CAUGHT", "NOT CAUGHT"):
            out = self.mismatches(verdict, guards={self.KEY})
            self.assertEqual(1, len(out), verdict)
            self.assertIn(f"observed {verdict}", out[0][1])

    def test_guard_on_guard_is_fine(self):
        self.assertEqual([], self.mismatches("GUARD", guards={self.KEY}))

    def test_inconclusive_declaration_on_test_that_ran_mismatches(self):
        for verdict in ("CAUGHT", "NOT CAUGHT", "GUARD", "UNAFFECTED", "BROKEN"):
            out = self.mismatches(verdict, inconclusive={self.KEY})
            self.assertEqual(1, len(out), verdict)
            self.assertIn("actually ran", out[0][1])

    def test_inconclusive_declaration_on_inconclusive_is_fine(self):
        self.assertEqual([], self.mismatches("INCONCLUSIVE", inconclusive={self.KEY}))


# Stand-in for ./gradlew. Like the real build it runs `test` before `replayTest` and
# `internalFixtureTest` (both shouldRunAfter test) and stops at the first failing task
# unless --continue is given. Each task writes JUnit XML for the outcomes in
# outcomes.json; a task listed under "never_runs" writes nothing, and so does
# internalFixtureTest without -PmxtInternalFixtures (its doFirst check fails).
FAKE_GRADLEW = r'''#!/usr/bin/env python3
import json, sys
from pathlib import Path
from xml.sax.saxutils import quoteattr

args = sys.argv[1:]
plan = json.loads(Path("outcomes.json").read_text())
requested, i = [], 0
while i < len(args):
    if args[i] == "--tests":
        i += 2
        continue
    if not args[i].startswith("-"):
        requested.append(args[i])
    i += 1
failed = False
Path("gradle-args.json").write_text(json.dumps(args))
for task in [t for t in ("test", "replayTest", "internalFixtureTest", "privateA2lTest") if t in requested]:
    if task == "internalFixtureTest" and not any(a.startswith("-PmxtInternalFixtures=") for a in args):
        print("> Task :internalFixtureTest FAILED (Private fixture root does not exist)")
        failed = True
        if "--continue" not in args:
            sys.exit(1)
        continue
    if task in plan.get("never_runs", []):
        print(f"> Task :{task} SKIPPED (a dependency failed)")
        failed = True
        continue
    out = Path("build/test-results") / task
    out.mkdir(parents=True, exist_ok=True)
    by_class = {}
    for cls, name, outcome in plan.get(task, []):
        by_class.setdefault(cls, []).append((name, outcome))
    task_failed = False
    for cls, cases in by_class.items():
        body = ""
        for name, outcome in cases:
            inner = '<failure message="assertion failed"/>' if outcome == "Failed" else ""
            task_failed |= outcome == "Failed"
            body += f"<testcase classname={quoteattr(cls)} name={quoteattr(name + '()')}>{inner}</testcase>"
        (out / f"TEST-{cls}.xml").write_text(f"<testsuite name={quoteattr(cls)}>{body}</testsuite>")
    if task_failed:
        print(f"> Task :{task} FAILED")
        failed = True
        if "--continue" not in args:
            sys.exit(1)
sys.exit(1 if failed else 0)
'''


@unittest.skipIf(os.name == "nt", "the fake gradlew is a POSIX script")
class EveryGradleTaskRuns(unittest.TestCase):
    """A failing unit test must not stop the replay tests from running (and vice versa)."""
    UNIT = ("pkg.UnitTest", "unit test fails without the fix")
    REPLAY = ("replay.E2eTest", "e2e fails without the fix")

    def setUp(self):
        self.sent = []

    def changed(self):
        return [vtcb.ChangedTest(task="test", file="src/test/kotlin/pkg/UnitTest.kt",
                                 class_fqn=self.UNIT[0], name=self.UNIT[1]),
                vtcb.ChangedTest(task="replayTest", file="src/test/kotlin/replay/E2eTest.kt",
                                 class_fqn=self.REPLAY[0], name=self.REPLAY[1])]

    def verdicts(self, without_plan, with_plan):
        with tempfile.TemporaryDirectory() as tmp:
            worktree, logs = Path(tmp) / "repo", Path(tmp) / "logs"
            worktree.mkdir()
            logs.mkdir()
            gradlew = worktree / "gradlew"
            gradlew.write_text(FAKE_GRADLEW)
            gradlew.chmod(0o755)
            runs = []
            for label, plan in (("without-fix", without_plan), ("with-fix", with_plan)):
                (worktree / "outcomes.json").write_text(json.dumps(plan))
                runs.append(vtcb.run_tests(worktree, self.changed(), label, logs,
                                           allow_dropping=label == "without-fix"))
                self.sent.append(json.loads((worktree / "gradle-args.json").read_text()))
        tests = self.changed()
        verdicts = vtcb.classify(tests, runs[0], runs[1], set())
        return {v: {t.key: t for t in items} for v, items in verdicts.items()}

    def plan(self, unit, replay, never_runs=()):
        return {"test": [[*self.UNIT, unit]], "replayTest": [[*self.REPLAY, replay]],
                "never_runs": list(never_runs)}

    def key(self, test):
        return f"{test[0]}#{test[1]}"

    def test_unit_and_replay_test_both_failing_without_the_fix_are_both_caught(self):
        verdicts = self.verdicts(self.plan("Failed", "Failed"), self.plan("Passed", "Passed"))
        self.assertEqual({self.key(self.UNIT), self.key(self.REPLAY)}, set(verdicts["CAUGHT"]),
                         {v: sorted(k) for v, k in verdicts.items() if k})

    def test_both_runs_compile_whole_modules(self):
        # An incremental compile after the fix is restored can keep a class from without it.
        self.verdicts(self.plan("Failed", "Failed"), self.plan("Passed", "Passed"))
        self.assertEqual([True, True], ["-Pkotlin.incremental=false" in args for args in self.sent])

    def test_both_runs_disable_file_watching_and_build_cache(self):
        self.verdicts(self.plan("Failed", "Failed"), self.plan("Passed", "Passed"))
        self.assertEqual(2, len(self.sent))
        for label, args in zip(("without-fix", "with-fix"), self.sent):
            for flag in ("--no-watch-fs", "--no-build-cache"):
                with self.subTest(run=label, flag=flag):
                    self.assertIn(flag, args)

    def test_a_task_that_never_ran_without_the_fix_is_broken_not_missing(self):
        verdicts = self.verdicts(self.plan("Failed", "Failed", never_runs=["replayTest"]),
                                 self.plan("Passed", "Passed"))
        self.assertEqual({self.key(self.UNIT)}, set(verdicts["CAUGHT"]))
        self.assertEqual({self.key(self.REPLAY)}, set(verdicts["BROKEN"]))
        self.assertEqual(set(), set(verdicts["INCONCLUSIVE"]))
        self.assertIn("replayTest never ran", verdicts["BROKEN"][self.key(self.REPLAY)].outcome_without)

    def test_a_task_that_never_ran_with_the_fix_is_broken(self):
        verdicts = self.verdicts(self.plan("Failed", "Failed"),
                                 self.plan("Passed", "Passed", never_runs=["test"]))
        self.assertEqual({self.key(self.REPLAY)}, set(verdicts["CAUGHT"]))
        self.assertEqual({self.key(self.UNIT)}, set(verdicts["BROKEN"]))
        self.assertIn("test never ran", verdicts["BROKEN"][self.key(self.UNIT)].outcome_with)



@unittest.skipIf(os.name == "nt", "the fake gradlew is a POSIX script")
class InternalFixtureRouting(unittest.TestCase):
    """@Tag("internal-fixture") tests run in internalFixtureTest when a corpus root is
    configured, and are INCONCLUSIVE (never BROKEN) when it is not."""
    UNIT = vtcb.ChangedTest(task="test", file="src/test/kotlin/pkg/UnitTest.kt",
                            class_fqn="pkg.UnitTest", name="unit fails without the fix")
    CORPUS = vtcb.ChangedTest(task="internalFixtureTest", file="src/test/kotlin/data/TunedBinE2ETest.kt",
                              class_fqn="data.TunedBinE2ETest", name="tuned bin round-trips")

    def fresh(self):
        return [vtcb.ChangedTest(**{k: getattr(t, k) for k in ("task", "file", "class_fqn", "name")})
                for t in (self.UNIT, self.CORPUS)]

    def run_both(self, corpus_root):
        plan = lambda outcome: {"test": [[self.UNIT.class_fqn, self.UNIT.name, outcome]],
                                "internalFixtureTest": [[self.CORPUS.class_fqn, self.CORPUS.name, outcome]]}
        tests = self.fresh()
        runnable, gradle_args = vtcb.plan_runs(tests, corpus_root)
        with tempfile.TemporaryDirectory() as tmp:
            worktree, logs = Path(tmp) / "repo", Path(tmp) / "logs"
            worktree.mkdir()
            logs.mkdir()
            gradlew = worktree / "gradlew"
            gradlew.write_text(FAKE_GRADLEW)
            gradlew.chmod(0o755)
            runs = []
            for label, outcome in (("without-fix", "Failed"), ("with-fix", "Passed")):
                (worktree / "outcomes.json").write_text(json.dumps(plan(outcome)))
                runs.append(vtcb.run_tests(worktree, runnable, label, logs,
                                           allow_dropping=label == "without-fix", gradle_args=gradle_args))
            sent = json.loads((worktree / "gradle-args.json").read_text())
        verdicts = vtcb.classify(tests, runs[0], runs[1], set())
        return {v: {t.key: t for t in items} for v, items in verdicts.items()}, sent

    def test_class_tag_routes_to_internal_fixture_task(self):
        tests = tests_in("src/test/kotlin/data/writer/TunedBinCorpusTest.kt", """\
package data.writer
@Tag("internal-fixture")
class TunedBinCorpusTest {
    @Test fun `every tuned BIN round-trips`() {}
}
""")
        self.assertEqual("internalFixtureTest", tests[0].task)

    def test_tag_inherited_through_superclass_routes_to_internal_fixture_task(self):
        index = vtcb.build_class_index({"src/test/kotlin/support/CorpusTestBase.kt": """\
package support
@Tag("internal-fixture")
abstract class CorpusTestBase {
}
""".splitlines()})
        lines = """\
package data
import support.CorpusTestBase
class TunedBinE2ETest : CorpusTestBase() {
    @Test
    fun `tuned bin round-trips`() {}
}
""".splitlines()
        tests = vtcb.collect_tests("src/test/kotlin/data/TunedBinE2ETest.kt", lines, [],
                                   set(range(1, len(lines) + 1)), index)
        self.assertEqual("internalFixtureTest", tests[0].task)

    def test_without_a_corpus_root_it_is_inconclusive_not_broken(self):
        verdicts, sent = self.run_both(None)
        self.assertEqual({self.UNIT.key}, set(verdicts["CAUGHT"]))
        self.assertEqual({self.CORPUS.key}, set(verdicts["INCONCLUSIVE"]))
        self.assertEqual(set(), set(verdicts["BROKEN"]))
        self.assertEqual(vtcb.NO_CORPUS_REASON, verdicts["INCONCLUSIVE"][self.CORPUS.key].outcome_without)
        self.assertNotIn("internalFixtureTest", sent)

    def test_with_a_corpus_root_it_runs_in_internal_fixture_task(self):
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp) / "mxt-fixtures").mkdir()
            (Path(tmp) / vtcb.CORPUS_MANIFEST).write_text("{}")
            root = vtcb.find_corpus_root(Path("/nonexistent/repo"), tmp)
            self.assertEqual(Path(tmp).resolve(), root)
            verdicts, sent = self.run_both(root)
        self.assertEqual({self.UNIT.key, self.CORPUS.key}, set(verdicts["CAUGHT"]))
        self.assertIn(f"-PmxtInternalFixtures={root}", sent)
        self.assertIn("internalFixtureTest", sent)

    def test_corpus_root_needs_the_manifest(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertIsNone(vtcb.find_corpus_root(Path("/nonexistent/repo"), tmp))
            (Path(tmp) / "mxt-fixtures").mkdir()
            (Path(tmp) / vtcb.CORPUS_MANIFEST).write_text("{}")
            old = os.environ.get("ORG_GRADLE_PROJECT_mxtInternalFixtures")
            os.environ["ORG_GRADLE_PROJECT_mxtInternalFixtures"] = tmp
            try:
                self.assertEqual(Path(tmp).resolve(), vtcb.find_corpus_root(Path("/nonexistent/repo")))
            finally:
                if old is None:
                    del os.environ["ORG_GRADLE_PROJECT_mxtInternalFixtures"]
                else:
                    os.environ["ORG_GRADLE_PROJECT_mxtInternalFixtures"] = old

    # PR CI's private-test-data action sparse-checks-out mxt-fixtures/med17-test-data
    # in cone mode, which also brings mxt-fixtures/med17-corpus-v1.json but none of
    # the BINs it lists. Such a root must not count: the internal-fixture test would
    # fail both ways (BROKEN) instead of reading INCONCLUSIVE.
    CORPUS_BIN = "med17/OTS tunes/404E/MED17_1_62_OTS Stage 1 91 93 100 104 octane.bin"
    CORPUS_XDF = "med17/Normal XDF/404E_normal.xdf"

    def write_manifest(self, root: Path):
        (root / "mxt-fixtures" / "med17-test-data").mkdir(parents=True)
        (root / vtcb.CORPUS_MANIFEST).write_text(json.dumps({
            "schemaVersion": 1,
            "normalXdfs": [{"path": self.CORPUS_XDF, "sha256": "0" * 64, "variant": "404E"}],
            "tunedBinaries": [{"path": self.CORPUS_BIN, "sha256": "0" * 64,
                               "variant": "Stage 1", "xdfVariant": "404E"}],
        }))

    def test_manifest_without_the_files_it_lists_is_no_corpus_root(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_manifest(root)
            (root / self.CORPUS_XDF).parent.mkdir(parents=True)
            (root / self.CORPUS_XDF).write_text("<XDFFORMAT/>")
            self.assertIsNone(vtcb.find_corpus_root(Path("/nonexistent/repo"), tmp))
            verdicts, sent = self.run_both(vtcb.find_corpus_root(Path("/nonexistent/repo"), tmp))
        self.assertEqual({self.CORPUS.key}, set(verdicts["INCONCLUSIVE"]))
        self.assertEqual(set(), set(verdicts["BROKEN"]))
        self.assertEqual(vtcb.NO_CORPUS_REASON, verdicts["INCONCLUSIVE"][self.CORPUS.key].outcome_without)
        self.assertNotIn("internalFixtureTest", sent)

    def test_manifest_with_every_file_it_lists_is_the_corpus_root(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_manifest(root)
            for rel in (self.CORPUS_XDF, self.CORPUS_BIN):
                (root / rel).parent.mkdir(parents=True, exist_ok=True)
                (root / rel).write_bytes(b"\x00")
            self.assertEqual(root.resolve(), vtcb.find_corpus_root(Path("/nonexistent/repo"), tmp))

@unittest.skipIf(os.name == "nt", "the fake gradlew is a POSIX script")
class PrivateA2lRouting(unittest.TestCase):
    """@Tag("private-a2l") tests run in privateA2lTest (`test` excludes the tag) when the
    private A2L files are installed, and are INCONCLUSIVE (never BROKEN) when not."""
    UNIT = vtcb.ChangedTest(task="test", file="src/test/kotlin/pkg/UnitTest.kt",
                            class_fqn="pkg.UnitTest", name="unit fails without the fix")
    A2L = vtcb.ChangedTest(task="privateA2lTest", file="src/test/kotlin/data/PrivateA2lCaseTest.kt",
                           class_fqn="data.PrivateA2lCaseTest", name="reads the private file")
    FILES = {"me7/first.A2L": 2048, "med9/second.A2L": 4096}

    def fresh(self):
        return [vtcb.ChangedTest(**{k: getattr(t, k) for k in ("task", "file", "class_fqn", "name")})
                for t in (self.UNIT, self.A2L)]

    def run_both(self, a2l_root, corpus_root=None):
        plan = lambda outcome: {"test": [[self.UNIT.class_fqn, self.UNIT.name, outcome]],
                                "privateA2lTest": [[self.A2L.class_fqn, self.A2L.name, outcome]]}
        tests = self.fresh()
        runnable, gradle_args = vtcb.plan_runs(tests, corpus_root, a2l_root=a2l_root)
        with tempfile.TemporaryDirectory() as tmp:
            worktree, logs = Path(tmp) / "repo", Path(tmp) / "logs"
            worktree.mkdir()
            logs.mkdir()
            gradlew = worktree / "gradlew"
            gradlew.write_text(FAKE_GRADLEW)
            gradlew.chmod(0o755)
            runs = []
            for label, outcome in (("without-fix", "Failed"), ("with-fix", "Passed")):
                (worktree / "outcomes.json").write_text(json.dumps(plan(outcome)))
                runs.append(vtcb.run_tests(worktree, runnable, label, logs,
                                           allow_dropping=label == "without-fix", gradle_args=gradle_args))
            sent = json.loads((worktree / "gradle-args.json").read_text())
        verdicts = vtcb.classify(tests, runs[0], runs[1], set())
        return {v: {t.key: t for t in items} for v, items in verdicts.items()}, sent

    def write_repo(self, repo: Path):
        manifest = repo / "tools/private-test-data/med17-test-data-v1.json"
        manifest.parent.mkdir(parents=True)
        manifest.write_text(json.dumps({
            "source": "mxt-fixtures/med17-test-data", "files": [],
            "a2l": {"source": "vag/a2l", "target": "technical/vag/a2l",
                    "files": [{"path": path, "sha256": "0" * 64, "size": size}
                              for path, size in self.FILES.items()]},
        }))

    def write_a2l_files(self, root: Path, sizes: dict):
        for path, size in sizes.items():
            file = root / "vag/a2l" / path
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_bytes(b"a" * size)

    def test_class_tag_routes_to_private_a2l_task(self):
        tests = tests_in("src/test/kotlin/data/parser/a2l/WholeFileTest.kt", """\
package data.parser.a2l
/** Reads the private files. */
@Tag("private-a2l")
class WholeFileTest {
    @Test fun `every private A2L parses`() {}
}
""")
        self.assertEqual("privateA2lTest", tests[0].task)

    def test_method_tag_routes_only_that_method(self):
        tests = tests_in("src/test/kotlin/data/parser/a2l/MixedTest.kt", """\
package data.parser.a2l
class MixedTest {
    @Test
    @Tag("private-a2l")
    fun `reads the private file`() {}

    @Test
    fun `reads a hand-written string`() {}

    @Tags(Tag("slow"), Tag("private-a2l"))
    @Test fun `reads another private file`() {}
}
""")
        self.assertEqual({"reads the private file": "privateA2lTest",
                          "reads a hand-written string": "test",
                          "reads another private file": "privateA2lTest"},
                         {t.name: t.task for t in tests})

    def test_tag_inherited_from_a_supertype_under_src_test_routes_to_private_a2l_task(self):
        index = vtcb.build_class_index({"src/test/kotlin/support/PrivateA2lBase.kt": """\
package support
@Tag("private-a2l")
abstract class PrivateA2lBase {
}
""".splitlines()})
        lines = """\
package data
import support.PrivateA2lBase
class BoraTest : PrivateA2lBase() {
    @Test
    fun `bora reads`() {}
}
""".splitlines()
        tests = vtcb.collect_tests("src/test/kotlin/data/BoraTest.kt", lines, [],
                                   set(range(1, len(lines) + 1)), index)
        self.assertEqual("privateA2lTest", tests[0].task)

    def test_precedence_when_a_test_carries_two_routing_tags(self):
        tests = tests_in("src/test/kotlin/data/TwoTagsTest.kt", """\
package data
@Tag("private-a2l")
class TwoTagsTest {
    @Test
    @Tag("internal-fixture")
    fun `needs the corpus and the A2Ls`() {}

    @Test
    @Tag("replay")
    fun `replays with the A2Ls`() {}
}
""")
        self.assertEqual({"needs the corpus and the A2Ls": "internalFixtureTest",
                          "replays with the A2Ls": "privateA2lTest"},
                         {t.name: t.task for t in tests})

    def test_inherited_private_a2l_tag_wins_over_a_replay_tag_on_the_method(self):
        index = vtcb.build_class_index({"src/test/kotlin/support/PrivateA2lBase.kt": """\
package support
@Tag("private-a2l")
abstract class PrivateA2lBase {
}
""".splitlines()})
        lines = """\
package data
import support.PrivateA2lBase
class BoraReplayTest : PrivateA2lBase() {
    @Test
    @Tag("replay")
    fun `replays the bora`() {}
}
""".splitlines()
        tests = vtcb.collect_tests("src/test/kotlin/data/BoraReplayTest.kt", lines, [],
                                   set(range(1, len(lines) + 1)), index)
        self.assertEqual("privateA2lTest", tests[0].task)

    def test_without_the_a2l_files_it_is_inconclusive_not_broken(self):
        verdicts, sent = self.run_both(None)
        self.assertEqual({self.UNIT.key}, set(verdicts["CAUGHT"]))
        self.assertEqual({self.A2L.key}, set(verdicts["INCONCLUSIVE"]))
        self.assertEqual(set(), set(verdicts["BROKEN"]))
        self.assertEqual("private-a2l test: private A2L files not installed here",
                         verdicts["INCONCLUSIVE"][self.A2L.key].outcome_without)
        self.assertNotIn("privateA2lTest", sent)

    def test_with_the_a2l_files_it_runs_in_private_a2l_task(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo, root = Path(tmp) / "repo", Path(tmp) / "internal"
            self.write_repo(repo)
            self.write_a2l_files(root, self.FILES)
            found = vtcb.find_a2l_root(repo, str(root))
            self.assertEqual(root.resolve(), found)
            verdicts, sent = self.run_both(found)
        self.assertEqual({self.UNIT.key, self.A2L.key}, set(verdicts["CAUGHT"]))
        self.assertIn("privateA2lTest", sent)
        self.assertEqual([f"-PmxtInternalFixtures={found}"],
                         [a for a in sent if a.startswith("-PmxtInternalFixtures")])

    def test_the_root_is_passed_once_when_the_corpus_uses_it_too(self):
        corpus = vtcb.ChangedTest(task="internalFixtureTest", file="src/test/kotlin/data/CorpusTest.kt",
                                  class_fqn="data.CorpusTest", name="corpus")
        root = Path("/somewhere/internal")
        _, gradle_args = vtcb.plan_runs([*self.fresh(), corpus], root, a2l_root=root)
        self.assertEqual([f"-PmxtInternalFixtures={root}"], gradle_args)

    def test_a_missing_or_short_file_is_no_a2l_root(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo, root = Path(tmp) / "repo", Path(tmp) / "internal"
            self.write_repo(repo)
            self.assertIsNone(vtcb.find_a2l_root(repo, str(root)))
            self.write_a2l_files(root, {"me7/first.A2L": 2048})
            self.assertIsNone(vtcb.find_a2l_root(repo, str(root)))
            # A Git LFS pointer is a small text file where the A2L should be.
            self.write_a2l_files(root, {"med9/second.A2L": 130})
            self.assertIsNone(vtcb.find_a2l_root(repo, str(root)))
            self.write_a2l_files(root, {"med9/second.A2L": 4096})
            self.assertEqual(root.resolve(), vtcb.find_a2l_root(repo, str(root)))

    def test_a_repo_without_an_a2l_group_has_no_a2l_root(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo, root = Path(tmp) / "repo", Path(tmp) / "internal"
            self.write_a2l_files(root, self.FILES)
            self.assertIsNone(vtcb.find_a2l_root(repo, str(root)))
            manifest = repo / "tools/private-test-data/med17-test-data-v1.json"
            manifest.parent.mkdir(parents=True)
            manifest.write_text('{"source": "x", "files": []}')
            self.assertIsNone(vtcb.find_a2l_root(repo, str(root)))

    def test_the_root_comes_from_the_gradle_property_or_the_sibling_checkout(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo, sibling, other = Path(tmp) / "mxt", Path(tmp) / "me7-internal", Path(tmp) / "other"
            self.write_repo(repo)
            self.write_a2l_files(sibling, self.FILES)
            self.write_a2l_files(other, self.FILES)
            with mock.patch.dict(os.environ, {}, clear=False):
                os.environ.pop("ORG_GRADLE_PROJECT_mxtInternalFixtures", None)
                self.assertEqual(sibling.resolve(), vtcb.find_a2l_root(repo))
                os.environ["ORG_GRADLE_PROJECT_mxtInternalFixtures"] = str(other)
                self.assertEqual(other.resolve(), vtcb.find_a2l_root(repo))


@unittest.skipIf(os.name == "nt", "the fake gradlew is a POSIX script")
class ContributedFixtureRouting(unittest.TestCase):
    """@Tag("contributed-fixture") tests run in contributedFixtureTest (`test` excludes the
    tag) when the fetched public fixtures are present, and are INCONCLUSIVE when not."""
    SOURCE = """\
package data.fixtures
@Tag("contributed-fixture")
class ContributedA2lTest {
    @Test
    fun `issue 93 A2Ls parse and round trip definitions`() {}
}
"""
    A2L = "med9/D915A_41W200.a2l"

    def collect(self):
        return tests_in("src/test/kotlin/data/fixtures/ContributedA2lTest.kt", self.SOURCE)

    def write_manifest(self, repo: Path):
        (repo / "tools" / "fixtures").mkdir(parents=True)
        (repo / vtcb.CONTRIBUTED_MANIFEST).write_text(json.dumps([{"path": self.A2L, "sha256": "0" * 64}]))

    def test_class_tag_routes_to_contributed_fixture_task(self):
        self.assertEqual(["contributedFixtureTest"], [t.task for t in self.collect()])

    def test_tag_inherited_through_superclass_routes_to_contributed_fixture_task(self):
        index = vtcb.build_class_index({"src/test/kotlin/support/PublicBase.kt": """\
package support
@Tag("contributed-fixture")
abstract class PublicBase {
}
""".splitlines()})
        lines = """\
package data
import support.PublicBase
class A2lTest : PublicBase() {
    @Test
    fun parses() {}
}
""".splitlines()
        tests = vtcb.collect_tests("src/test/kotlin/data/A2lTest.kt", lines, [],
                                   set(range(1, len(lines) + 1)), index)
        self.assertEqual("contributedFixtureTest", tests[0].task)

    def test_other_routing_tags_keep_their_task(self):
        # Only tests that would otherwise land in `test` (which excludes the tag) move.
        for tag, task in (("replay", "replayTest"), ("internal-fixture", "internalFixtureTest")):
            both = tests_in("src/test/kotlin/x/BothTest.kt", f"""\
package x
@Tag("contributed-fixture")
class BothTest {{
    @Test
    @Tag("{tag}")
    fun a() {{}}
}}
""")
            self.assertEqual([task], [t.task for t in both], tag)
        index = vtcb.build_class_index({"src/test/kotlin/support/ReplayBase.kt": """\
package support
@Tag("replay")
abstract class ReplayBase {
}
""".splitlines()})
        lines = """\
package x
import support.ReplayBase
@Tag("contributed-fixture")
class InheritedReplayTest : ReplayBase() {
    @Test
    fun a() {}
}
""".splitlines()
        tests = vtcb.collect_tests("src/test/kotlin/x/InheritedReplayTest.kt", lines, [],
                                   set(range(1, len(lines) + 1)), index)
        self.assertEqual("replayTest", tests[0].task)

    def test_without_the_fetched_fixtures_it_is_inconclusive_not_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.write_manifest(Path(tmp))
            root = vtcb.find_contributed_root(Path(tmp), env={})
        self.assertIsNone(root)
        tests = self.collect()
        runnable, _ = vtcb.plan_runs(tests, None, root)
        self.assertEqual([], runnable)
        self.assertEqual(vtcb.NO_CONTRIBUTED_REASON, tests[0].skip_reason)

    def test_fetched_fixtures_are_found_and_handed_to_the_worktree_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            self.write_manifest(repo)
            fetched = repo / "build" / "contributed-fixtures"
            (fetched / self.A2L).parent.mkdir(parents=True)
            (fetched / self.A2L).write_bytes(b"\x00")
            root = vtcb.find_contributed_root(repo, env={})
            self.assertEqual(fetched.resolve(), root)
            tests = self.collect()
            runnable, _ = vtcb.plan_runs(tests, None, root)
            self.assertEqual(tests, runnable)
            # The throwaway worktree has no build/ directory, so the root travels by env.
            self.assertEqual({"MXT_CONTRIBUTED_FIXTURES": str(root)}, vtcb.run_env(runnable, root))
            self.assertEqual({}, vtcb.run_env([], root))

    def test_explicit_environment_root_wins(self):
        with tempfile.TemporaryDirectory() as tmp, tempfile.TemporaryDirectory() as other:
            self.write_manifest(Path(tmp))
            (Path(other) / self.A2L).parent.mkdir(parents=True)
            (Path(other) / self.A2L).write_bytes(b"\x00")
            root = vtcb.find_contributed_root(Path(tmp), env={"MXT_CONTRIBUTED_FIXTURES": other})
            self.assertEqual(Path(other).resolve(), root)


if __name__ == "__main__":
    unittest.main(verbosity=2)
