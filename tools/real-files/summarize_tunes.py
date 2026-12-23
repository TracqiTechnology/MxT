#!/usr/bin/env python3
"""Turns the tuning sessions' reports (build/reports/real-tune/*.tsv) into one Markdown table per ECU family.

Each row is a BIN with one definition and one direction; each column a map or reading the session changed on
screen, wrote and found in the file again. Counts come from the reports, never from test names.
"""
import collections
import pathlib
import sys

rows = collections.defaultdict(dict)
columns = collections.defaultdict(list)
for report in sorted(pathlib.Path(sys.argv[1]).glob("*.tsv")):
    for line in report.read_text(encoding="utf-8").splitlines():
        platform, label, tune, _step, what, percent, cells = line.split("\t")
        if what not in columns[platform]:
            columns[platform].append(what)
        rows[platform, label, tune][what] = f"{percent} %" + (f", {cells} cells" if cells != "0" else "")

print("## Cars tuned through the real UI\n")
if not rows:
    print("No session finished.")
for platform in sorted(columns):
    sessions = [key for key in rows if key[0] == platform]
    print(f"### {platform}: {len(sessions)} sessions\n")
    print("| BIN and definition | Tune | " + " | ".join(columns[platform]) + " |")
    print("|---" * (2 + len(columns[platform])) + "|")
    for key in sessions:
        print(f"| {key[1]} | {key[2]} | " + " | ".join(rows[key].get(c, "") for c in columns[platform]) + " |")
    print()
