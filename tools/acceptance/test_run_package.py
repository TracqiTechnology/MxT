import contextlib
import io
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest import mock
from zipfile import ZipFile

import verify


class PackagedRunFailureReport(unittest.TestCase):
    """run_package must name the failing workflow from results.tsv before its work directory is deleted."""

    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.exe = self.root / "pkg" / "bin" / "MxT"
        for app in (self.exe.parent / "app", self.exe.parents[1] / "app"):
            app.mkdir(parents=True)
            with ZipFile(app / "MxT-1.0.0.jar", "w") as archive:
                archive.writestr("version.txt", "1.0.0\n")
        self.exe.write_text("launcher", encoding="utf-8")
        self.cases = verify.required_cases(verify.sys.platform == "win32")
        self.seen = {}

    def launcher(self, command, env, **_):
        """Stands in for the packaged JVM: the first case fails, the second passes, then exit 1."""
        work = Path(env["JAVA_TOOL_OPTIONS"].split("-javaagent:")[1].split("=", 1)[1].rstrip('"'))
        self.seen["log"] = env.get("MXT_PACKAGED_LOG")
        (work / "results.tsv").write_text(
            f"FAILED\t{self.cases[0]}\nPASSED\t{self.cases[1]}\n", encoding="utf-8")
        Path(env["MXT_PACKAGED_LOG"]).write_text("[FAILED] case\n", encoding="utf-8")
        raise subprocess.CalledProcessError(1, command)

    def test_a_failed_packaged_run_names_the_failing_workflow_and_writes_no_receipt(self):
        args = SimpleNamespace(launcher=self.exe, phase="rehearsal", locale="en-US", msi=None, log=None)
        stderr = io.StringIO()
        with mock.patch.object(verify, "ROOT", self.root), \
                mock.patch.object(verify.subprocess, "check_output", side_effect=["abc\n", b""]), \
                mock.patch.object(verify.subprocess, "run", side_effect=self.launcher), \
                mock.patch.dict(verify.os.environ, {"GITHUB_SHA": "abc"}), \
                contextlib.redirect_stderr(stderr):
            with self.assertRaises(subprocess.CalledProcessError):
                verify.run_package(args)
        results = self.root / "build" / "acceptance" / "results"
        report = stderr.getvalue()
        self.assertEqual(str((results / "rehearsal-en-US.log").resolve()), self.seen["log"])
        self.assertIn(f"1 of {len(self.cases)} workflows passed", report)
        self.assertIn("  FAILED: " + self.cases[0].replace("\t", "."), report)
        self.assertIn("  NOT_RUN: " + self.cases[2].replace("\t", "."), report)
        self.assertNotIn(self.cases[1].replace("\t", "."), report)
        self.assertIn("Packaged run log: ", report)
        self.assertFalse((results / "rehearsal-en-US.json").exists())
