import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from xml.etree import ElementTree as ET
from zipfile import ZipFile

from verify import ROOT, application_jar, check_reports, required_cases, shard_of, unpassed_cases


class AcceptanceChecks(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder = Path(temp.name)
        self.path = self.folder / "TEST-replay.Customer.xml"
        self.cases = ["replay.Customer\tfuel", "replay.Customer\ttiming"]
        self.suite = ET.Element("testsuite", name="replay.Customer", tests="2",
                                failures="0", skipped="0", errors="0")
        for test in ("fuel()", "timing()"):
            ET.SubElement(self.suite, "testcase", name=test, classname="replay.Customer")

    def check(self):
        ET.ElementTree(self.suite).write(self.path)
        check_reports(self.folder, self.cases)

    def test_named_passes(self):
        self.check()

    def test_unrelated_passes_cannot_replace_a_required_test(self):
        for replacement in ("extra()", "fuel()"):
            with self.subTest(replacement=replacement), self.assertRaises(ValueError):
                self.suite[1].set("name", replacement)
                self.check()

    def test_skip_or_failure_even_when_totals_claim_success(self):
        for tag in ("skipped", "failure", "error"):
            item = ET.SubElement(self.suite[1], tag)
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                self.check()
            self.suite[1].remove(item)

    def test_previous_green_run_cannot_qualify_this_one(self):
        self.check()
        os.utime(self.path, (1, 1))
        marker = self.folder / "start"
        marker.touch()
        with self.assertRaisesRegex(ValueError, "Stale report"):
            check_reports(self.folder, self.cases, marker)

    def test_missing_file_and_incomplete_suite(self):
        with self.assertRaises(FileNotFoundError):
            check_reports(self.folder, self.cases)
        self.suite.set("tests", "3")
        with self.assertRaises(ValueError):
            self.check()

    def test_the_shards_agree_with_how_gradle_split_these_classes(self):
        # CRC-32 of the class name alone, as in build.gradle.kts: 1 for an even checksum, 2 for an odd one.
        ran_in = {"replay.TunerSession404eTest": 1, "replay.OptimizerW9ReplayTest": 2,
                  "ui.screens.replay.ReplayKfzwErrorAndNoDraftLayoutTest": 1}
        self.assertEqual({name: shard_of(name) for name in ran_in}, ran_in)
        self.assertEqual(shard_of("replay.TunerSession404eTest$Reopened"), ran_in["replay.TunerSession404eTest"])

    def test_only_windows_requires_both_lock_cases(self):
        windows = set(required_cases(True))
        portable = set(required_cases(False))
        self.assertEqual(windows - portable, {
            "data.project.draft.DraftsTest\tfinish removes draft while a reader holds the draft BIN",
            "data.project.draft.DraftsTest\tfinish removes draft while a reader holds draft json",
        })
        self.assertEqual(7, sum("CalibrationStrategyReplayTest" in case for case in portable))
        self.assertIn("replay.Med17FullWorkflowReplayTest\tdazaDs1FullSession", portable)

    def test_every_named_test_is_in_the_sources(self):
        # A renamed test otherwise fails first in the hour-long run after the merge.
        for case in required_cases(windows=True):
            suite, test = case.split("\t")
            source = ROOT.joinpath("src/test/kotlin", *suite.split(".")).with_suffix(".kt").read_text(encoding="utf-8")
            with self.subTest(case=case):
                self.assertTrue(f"fun `{test}`(" in source or f"fun {test}(" in source)

    def test_upgrade_cannot_pass_with_baseline_still_installed(self):
        jar = self.folder / "app/MxT-example.jar"
        jar.parent.mkdir()
        with ZipFile(jar, "w") as out:
            out.writestr("version.txt", "1.0.0")
        self.assertEqual(jar, application_jar(self.folder, Path("MxT-1.0.0.msi")))
        with self.assertRaises(ValueError):
            application_jar(self.folder, Path("MxT-2.1.7-beta.311.msi"))


class UnpassedCaseReport(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.results = Path(temp.name) / "results.tsv"
        self.cases = ["replay.A\tfuel", "replay.A\ttiming", "replay.B\tidle with spaces"]

    def write(self, *lines):
        self.results.write_text("".join(line + "\n" for line in lines), encoding="utf-8")

    def test_every_case_passed(self):
        self.write(*(f"PASSED\t{case}" for case in self.cases))
        self.assertEqual([], unpassed_cases(self.cases, self.results))

    def test_failed_skipped_and_aborted_are_named_with_their_status(self):
        self.write("PASSED\treplay.A\tfuel", "FAILED\treplay.A\ttiming", "SKIPPED\treplay.B\tidle with spaces")
        self.assertEqual([("replay.A\ttiming", "FAILED"), ("replay.B\tidle with spaces", "SKIPPED")],
                         unpassed_cases(self.cases, self.results))
        self.write("ABORTED\treplay.A\tfuel", "PASSED\treplay.A\ttiming", "PASSED\treplay.B\tidle with spaces")
        self.assertEqual([("replay.A\tfuel", "ABORTED")], unpassed_cases(self.cases, self.results))

    def test_a_crash_leaves_the_unfinished_cases_not_run(self):
        self.write("PASSED\treplay.A\tfuel")
        self.assertEqual([("replay.A\ttiming", "NOT_RUN"), ("replay.B\tidle with spaces", "NOT_RUN")],
                         unpassed_cases(self.cases, self.results))

    def test_no_results_file_means_nothing_ran(self):
        self.assertEqual([(case, "NOT_RUN") for case in self.cases], unpassed_cases(self.cases, self.results))

    def test_a_case_reported_twice_is_not_a_clean_pass(self):
        self.write(*(f"PASSED\t{case}" for case in self.cases), "PASSED\treplay.A\tfuel")
        self.assertEqual([("replay.A\tfuel", "PASSED/PASSED")], unpassed_cases(self.cases, self.results))
