#!/usr/bin/env python3
"""Turns the sweep's JUnit XML into a Markdown job summary.

Lists each XDF/BIN pair with its result and the SWEEP, WIRING and FINDING lines the
tests print, so a run's findings are readable without downloading the artifact.
"""
import glob
import os
import sys
import xml.etree.ElementTree as ET

results_dir = sys.argv[1] if len(sys.argv) > 1 else "build/test-results"
rows, lines = [], []
for path in sorted(glob.glob(os.path.join(results_dir, "TEST-*.xml"))):
    root = ET.parse(path).getroot()
    for case in root.iter("testcase"):
        failed = case.find("failure") is not None or case.find("error") is not None
        skipped = case.find("skipped") is not None
        state = "failed" if failed else "skipped" if skipped else "passed"
        rows.append((case.get("name", ""), state, case.get("time", "")))
        if failed:
            node = case.find("failure") if case.find("failure") is not None else case.find("error")
            msg = (node.get("message") or "").replace("\n", " ")[:300]
            print(f"::error title={case.get('name')}::{msg}", file=sys.stderr)
    out = root.find("system-out")
    if out is not None and out.text:
        lines += [l for l in out.text.splitlines() if l.startswith(("SWEEP:", "WIRING:", "FINDING:"))]

print(f"### {os.path.basename(results_dir.rstrip('/'))}\n")
if not rows:
    print("No test results found.")
    sys.exit(0)
print("| Pair | Result | Seconds |\n| --- | --- | --- |")
for name, state, secs in rows:
    print(f"| {name} | {state} | {secs} |")
if lines:
    print("\n```")
    for l in lines:
        print(l[:400])
    print("```")
