#!/usr/bin/env python3
"""Check the documentation's pictures against the documents that show them.

Usage, from anywhere:

    python3 scripts/check_doc_images.py                      # the three checks below
    python3 scripts/check_doc_images.py --older-than DATE    # also list screenshots last committed before DATE

Checked, over README.md and every Markdown file under docs/, documentation/ and technical/, except
docs/handoffs/ (a handoff is a frozen copy: it neither needs a picture kept nor counts as showing one):

  1. every picture a document shows is a file under documentation/images/;
  2. every file under documentation/images/ is shown by a document, unless it is a test capture
     (TEST_CAPTURES below: pictures the screenshot harness takes to check a layout or a state);
  3. every <img> of a documentation picture has alt text.

--older-than takes a date (2026-12-20) and lists the screenshots some document shows whose last commit
is older, which is how to tell which ones a UI change has left behind. Charts, compressor maps and the
banner are not screenshots and are never listed. It needs git.

Exit status 1 when a check fails, or when --older-than lists anything.
"""

import os
import re
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
IMAGES = "documentation/images"
DOCS = ["README.md", "docs", "documentation", "technical"]
HANDOFFS = os.path.join(ROOT, "docs", "handoffs")

# Test captures: written by the harness, shown by no document.
TEST_CAPTURES = (
    "narrow/", "components/", "logs/", "draft/",
    "configuration_required.png", "optimizer_me7_kfurl_assigned.png", "optimizer_me7_kfurl_twice.png",
    "dialogs/alpha_beta_disclaimer.png", "dialogs/eula.png", "dialogs/map_picker.png",
    "dialogs/write_confirmation_plain.png", "dialogs/write_status.png",
)
# Pictures that are not screenshots of the app.
NOT_SCREENSHOTS = ("charts/", "compressor_maps/", "banner.png")

IMG_TAG = re.compile(r"<img\b[^>]*>")
SRC = re.compile(r'src="([^"]+)"')
MD_IMAGE = re.compile(r"!\[([^\]]*)\]\(([^)\s]+)\)")
FENCE = re.compile(r"```.*?```", re.S)


def markdown_files():
    for entry in DOCS:
        path = os.path.join(ROOT, entry)
        if os.path.isfile(path):
            yield entry
        for folder, subdirs, names in os.walk(path):
            subdirs[:] = [d for d in subdirs if os.path.join(folder, d) != HANDOFFS]
            for name in sorted(names):
                if name.endswith(".md"):
                    yield os.path.relpath(os.path.join(folder, name), ROOT)


def resolve(doc, target):
    """Repository-relative path of a picture a document names, or None when it is not a local file."""
    if re.match(r"^(https?:|data:)", target) or target in ("...", ""):
        return None
    target = target.split("#")[0]
    base = "" if target.startswith("/") else os.path.dirname(doc)
    return os.path.normpath(os.path.join(base, target.lstrip("/"))).replace(os.sep, "/")


def main():
    args = sys.argv[1:]
    older_than = args[args.index("--older-than") + 1] if "--older-than" in args else None
    shown = {}          # picture -> documents that show it
    problems = []
    for doc in markdown_files():
        text = FENCE.sub("", open(os.path.join(ROOT, doc), encoding="utf-8").read())
        for tag in IMG_TAG.findall(text):
            src = SRC.search(tag)
            path = resolve(doc, src.group(1)) if src else None
            if path is None or not path.startswith(IMAGES + "/"):
                continue
            shown.setdefault(path, []).append(doc)
            if not re.search(r'alt="[^"]+"', tag):
                problems.append(f"{doc}: no alt text on {path}")
        for alt, target in MD_IMAGE.findall(text):
            path = resolve(doc, target)
            if path is None or not path.startswith(IMAGES + "/"):
                continue
            shown.setdefault(path, []).append(doc)
            if not alt.strip():
                problems.append(f"{doc}: no alt text on {path}")

    for path, docs in sorted(shown.items()):
        if not os.path.isfile(os.path.join(ROOT, path)):
            problems.append(f"{docs[0]}: shows {path}, which does not exist")

    on_disk = []
    for folder, _, names in os.walk(os.path.join(ROOT, IMAGES)):
        for name in names:
            on_disk.append(os.path.relpath(os.path.join(folder, name), ROOT).replace(os.sep, "/"))
    for path in sorted(on_disk):
        rel = path[len(IMAGES) + 1:]
        if path not in shown and not rel.startswith(TEST_CAPTURES):
            problems.append(f"{path}: no document shows it (delete it, show it, or list it in TEST_CAPTURES)")

    stale = []
    if older_than:
        for path in sorted(shown):
            rel = path[len(IMAGES) + 1:]
            if rel.startswith(NOT_SCREENSHOTS) or not os.path.isfile(os.path.join(ROOT, path)):
                continue
            date = subprocess.run(["git", "log", "-1", "--format=%cs", "--", path], cwd=ROOT,
                                  capture_output=True, text=True).stdout.strip()
            if date and date < older_than:
                stale.append(f"{path}: last committed {date}")

    for line in problems:
        print(line)
    for line in stale:
        print(line)
    print(f"{len(shown)} pictures shown by {len(set(d for ds in shown.values() for d in ds))} documents, "
          f"{len(on_disk)} files under {IMAGES}: {len(problems)} problems"
          + (f", {len(stale)} screenshots older than {older_than}" if older_than else ""))
    return 1 if problems or stale else 0


if __name__ == "__main__":
    sys.exit(main())
