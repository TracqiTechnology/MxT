#!/usr/bin/env python3
"""Unit tests (stdlib only) for scripts/verify-test-catches-bug.

Run directly: python3 scripts/test_verify_test_catches_bug.py
The verify CI job runs this before the real verification.
"""
import importlib.machinery
import importlib.util
import sys
import unittest
from pathlib import Path

_path = Path(__file__).resolve().parent / "verify-test-catches-bug"
_loader = importlib.machinery.SourceFileLoader("vtcb", str(_path))
_spec = importlib.util.spec_from_loader("vtcb", _loader)
vtcb = importlib.util.module_from_spec(_spec)
sys.modules["vtcb"] = vtcb  # dataclasses resolve annotations through sys.modules
_loader.exec_module(vtcb)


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

    def test_untagged_test_under_replay_dir_routes_to_test(self):
        tests = tests_in("src/test/kotlin/replay/HelperTest.kt", """\
package replay
class HelperTest {
    @Test
    fun pureHelper() {}
}
""")
        self.assertEqual("test", tests[0].task)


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


if __name__ == "__main__":
    unittest.main(verbosity=2)
