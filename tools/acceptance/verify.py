"""Require named Gradle replay results, or run them inside the jpackage launcher."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from zipfile import ZipFile
import zlib

ROOT = Path(__file__).resolve().parents[2]
CASES = Path(__file__).with_name("cases.tsv")
LOCKS = "data.project.draft.DraftsTest\t"


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def required_cases(windows):
    cases = CASES.read_text(encoding="utf-8").splitlines()
    require(len(cases) == len(set(cases)) and all(c.count("\t") == 1 for c in cases),
            "Duplicate or malformed acceptance case")
    require(sum(c.startswith(LOCKS) for c in cases) == 2, "Missing Windows lock cases")
    return [c for c in cases if windows or not c.startswith(LOCKS)]


def shard_of(test_class):
    """1 or 2: the split of replayTest's -PreplayShard in build.gradle.kts."""
    return zlib.crc32(test_class.split(".")[-1].split("$")[0].encode()) % 2 + 1


def check_reports(folder, cases, since=None):
    """Check the entire reported suite for skips as well as the named regressions."""
    require(cases, "Empty required case list")
    for suite in sorted({line.split("\t")[0] for line in cases}):
        path = folder / f"TEST-{suite}.xml"
        if since is not None:
            require(path.stat().st_mtime_ns >= since.stat().st_mtime_ns, f"Stale report for {suite}")
        report = ET.parse(path).getroot()
        expected = {line.split("\t")[1] + "()" for line in cases if line.startswith(suite + "\t")}
        names = []
        for case in report.findall("testcase"):
            require(case.get("classname") == suite and not any(
                case.find(tag) is not None for tag in ("skipped", "failure", "error")
            ), f"Unsuccessful or misplaced case in {suite}")
            names.append(case.attrib["name"])
        require(report.get("name") == suite and len(names) == len(set(names)) == int(report.attrib["tests"])
                and not any(int(report.attrib[k]) for k in ("skipped", "failures", "errors")),
                f"Incomplete or unsuccessful suite {suite}")
        require(expected.issubset(names), f"Missing from {suite}: {sorted(expected.difference(names))}")


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def application_jar(root, installer):
    jars = list((root / "app").glob("MxT-*.jar"))
    require(len(jars) == 1, "Expected exactly one installed MxT application JAR")
    with ZipFile(jars[0]) as archive:
        version = archive.read("version.txt").decode("utf-8").strip()
    if installer:
        require(installer.name == f"MxT-{version}.msi", "Installed application does not match candidate version")
    return jars[0]


def parse_results(path):
    """Status per case from the results.tsv the packaged run appends to as each case ends."""
    results = {}
    if not path.is_file():
        return results
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        status, _, case = line.partition("\t")
        if case:
            results.setdefault(case, []).append(status)
    return results


def unpassed_cases(cases, results_path):
    """(case, status) for every required case that did not pass; NOT_RUN if it never finished."""
    results = parse_results(results_path)
    unpassed = []
    for case in cases:
        statuses = results.get(case, [])
        if statuses != ["PASSED"]:
            unpassed.append((case, "/".join(statuses) if statuses else "NOT_RUN"))
    return unpassed


def report_unpassed(args, cases, results_path, log_path):
    """Name the failing workflows on stderr while the temporary work directory still exists."""
    unpassed = unpassed_cases(cases, results_path)
    out = sys.stderr
    print(f"{args.phase} {args.locale}: {len(cases) - len(unpassed)} of {len(cases)} workflows passed",
          file=out)
    for case, status in unpassed:
        print(f"  {status}: {case.replace(chr(9), '.')}", file=out)
    if log_path.is_file() and log_path.stat().st_size:
        print(f"Packaged run log: {log_path}", file=out)
    else:
        print(f"No packaged run log at {log_path}: the JVM exited before PackagedReplay wrote one", file=out)
    out.flush()


def run_package(args):
    windows = sys.platform == "win32"
    cases = required_cases(windows)
    exe = args.launcher.resolve(strict=True)
    root = exe.parent if windows else exe.parents[1]
    agent = ROOT / "build/acceptance/replay-agent.jar"
    require(args.phase == "rehearsal" or (windows and args.msi and args.msi.is_file()),
            "MSI evidence requires a Windows installation and its installer")
    app = application_jar(root, args.msi)
    sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    require(sha == os.environ.get("GITHUB_SHA", sha), "Checkout SHA differs from the workflow SHA")
    # The private checkout in CI is separate from the public source tree.
    dirty = bool(subprocess.check_output(
        ["git", "status", "--porcelain", "--", ".", ":(exclude)me7-internal"], cwd=ROOT,
    ))
    require(not dirty or args.phase == "rehearsal", "Refusing MSI evidence from a modified checkout")
    language, country = args.locale.split("-")
    receipt = ROOT / f"build/acceptance/results/{args.phase}-{args.locale}.json"
    receipt.parent.mkdir(parents=True, exist_ok=True)
    receipt.unlink(missing_ok=True)
    log_path = (args.log or receipt.with_suffix(".log")).resolve()
    log_path.parent.mkdir(parents=True, exist_ok=True)
    log_path.unlink(missing_ok=True)
    with tempfile.TemporaryDirectory(prefix="mxt-packaged-") as tmp:
        work = Path(tmp)
        home = work / "home"
        home.mkdir()
        (work / "cases.tsv").write_text("\n".join(cases) + "\n", encoding="utf-8")
        options = [
            "-Xmx1536m", f"-Duser.dir={ROOT}", f"-Duser.home={home}",
            f"-Duser.language={language}", f"-Duser.country={country}",
            "-Djava.util.prefs.PreferencesFactory=support.InMemoryPreferencesFactory",
            "-Dmxt.requirePrivateTestData=true", "-Dmxt.sweep.scope=full",
            f"-javaagent:{agent}={work}",
        ]
        env = dict(os.environ, APPDATA=str(home), MXT_REPLAY_STRICT="true",
                   MXT_REOPEN="false", MXT_PACKAGE_ROOT=str(root), MXT_EXPECTED_LOCALE=args.locale,
                   MXT_PACKAGED_LOG=str(log_path),
                   JAVA_TOOL_OPTIONS=" ".join(f'"{o}"' for o in options))
        try:
            # If the agent is missing, run smoke and exit instead of opening the desktop.
            # A zero exit alone cannot satisfy the fresh per-method receipt.
            subprocess.run([exe, "--smoke-test"], cwd=ROOT, env=env, check=True, timeout=3600)
            passed = (work / "passed.tsv").read_text(encoding="utf-8").splitlines()
            require(sorted(passed) == sorted(cases), "Incomplete packaged workflow results")
            subprocess.run([exe, "--smoke-test"], cwd=ROOT, env=dict(env, MXT_REOPEN="true"),
                           check=True, timeout=240)
            require((work / "reopened").is_file(), "Second process did not reopen both R1 projects")
        except BaseException:
            report_unpassed(args, cases, work / "results.tsv", log_path)
            raise
    receipt.write_text(json.dumps({
        "reopened_from_disk": ["DAZA", "DNWA"],
        "app_jar_sha256": sha256(app),
        "source_sha": sha, "local_changes": dirty, "phase": args.phase,
        "locale": args.locale, "os": platform.platform(),
        "msi_sha256": sha256(args.msi) if args.msi else None, "launcher_sha256": sha256(exe),
        "fixture_manifest_sha256": sha256(ROOT / "tools/private-test-data/med17-test-data-v1.json"),
        "cases": sorted(passed),
    }, indent=2) + "\n", encoding="utf-8")
    print(f"{args.phase} {args.locale}: {len(passed)} workflows passed")


def main():
    cli = argparse.ArgumentParser()
    commands = cli.add_subparsers(dest="command", required=True)
    xml = commands.add_parser("reports")
    xml.add_argument("folder", type=Path)
    xml.add_argument("--shard", type=int, choices=[1, 2])
    xml.add_argument("--since", type=Path, help="File created just before starting this Gradle run")
    package = commands.add_parser("package")
    package.add_argument("launcher", type=Path)
    package.add_argument("--locale", required=True, choices=["en-US", "sv-SE"])
    package.add_argument("--phase", default="rehearsal", choices=["rehearsal", "clean", "upgrade"])
    package.add_argument("--msi", type=Path)
    package.add_argument("--log", type=Path, help="Packaged run log; default beside the receipt")
    args = cli.parse_args()
    if args.command == "reports":
        cases = [c for c in required_cases(True) if c.startswith(("replay.", "ui.screens."))]
        if args.shard:
            cases = [c for c in cases if shard_of(c.split("\t")[0]) == args.shard]
        check_reports(args.folder, cases, args.since)
        print(f"{len(cases)} required Gradle replays passed")
    else:
        run_package(args)


if __name__ == "__main__":
    main()
