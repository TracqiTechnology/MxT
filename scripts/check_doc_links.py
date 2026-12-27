#!/usr/bin/env python3
"""Check that every relative link and image in the repository's Markdown resolves.

Usage, from anywhere:

    python3 scripts/check_doc_links.py            # README.md, TESTING.md, CLAUDE.md, doc/, docs/, documentation/, technical/
    python3 scripts/check_doc_links.py PATH...    # only these files or directories

Checked: `[text](target)`, `![alt](target)` and HTML `src="..."` / `href="..."`. A target that starts
with `/` is relative to the repository root. A `#fragment` on a Markdown target must match a heading
in that file (GitHub's slug rules). `http(s):`, `mailto:` and `data:` targets are not fetched.
Fenced code blocks and inline code are ignored. Exit status 1 when anything is broken.

docs/handoffs/ is skipped unless it is named: a handoff is a frozen copy, and its links into the living
documents go stale when those change.
"""

import os
import re
import sys
import urllib.parse

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEFAULT_PATHS = ["README.md", "TESTING.md", "CLAUDE.md", "doc", "docs", "documentation", "technical"]
HANDOFFS = os.path.join(ROOT, "docs", "handoffs")
EXTERNAL = re.compile(r"^(https?:|mailto:|tel:|data:)")
LINK = re.compile(
    r"(?<!\!)\[[^\]]*\]\(([^)\s]+)(?:\s+\"[^\"]*\")?\)"  # [text](target "title")
    r"|!\[[^\]]*\]\(([^)\s]+)\)"                          # ![alt](target)
    r"|(?:src|href)=\"([^\"]+)\""                         # <img src="..."> <a href="...">
)


def slug(heading):
    heading = re.sub(r"<[^>]+>", "", heading.strip().lower())
    heading = re.sub(r"[^\w\- ]", "", heading, flags=re.UNICODE)
    return heading.replace(" ", "-")


def anchors(path):
    found, seen, in_code = set(), {}, False
    with open(path, encoding="utf-8", errors="replace") as handle:
        for line in handle:
            if line.lstrip().startswith("```"):
                in_code = not in_code
                continue
            if in_code:
                continue
            match = re.match(r"^#{1,6}\s+(.*?)\s*#*\s*$", line)
            if match:
                base = slug(match.group(1))
                count = seen.get(base, 0)
                seen[base] = count + 1
                found.add(base if count == 0 else f"{base}-{count}")
            found.update(re.findall(r"<a\s+(?:name|id)=\"([^\"]+)\"", line))
    return found


def markdown_files(paths):
    for path in paths:
        full = os.path.join(ROOT, path)
        if os.path.isfile(full):
            yield full
        elif os.path.isdir(full):
            for directory, subdirs, files in os.walk(full):
                subdirs[:] = [d for d in subdirs if d not in (".git", "build", "node_modules")
                              and os.path.join(directory, d) != HANDOFFS]
                for name in sorted(files):
                    if name.endswith(".md"):
                        yield os.path.join(directory, name)


def main(argv):
    paths = argv or DEFAULT_PATHS
    anchor_cache, total, broken = {}, 0, 0
    for md in markdown_files(paths):
        in_code = False
        with open(md, encoding="utf-8", errors="replace") as handle:
            for number, line in enumerate(handle, 1):
                if line.lstrip().startswith("```"):
                    in_code = not in_code
                    continue
                if in_code:
                    continue
                for match in LINK.finditer(re.sub(r"`[^`]*`", "", line)):
                    target = next(group for group in match.groups() if group)
                    if EXTERNAL.match(target):
                        continue
                    total += 1
                    file_part, _, fragment = target.partition("#")
                    file_part = urllib.parse.unquote(file_part)
                    if not file_part:
                        resolved = md
                    elif file_part.startswith("/"):
                        resolved = os.path.join(ROOT, file_part.lstrip("/"))
                    else:
                        resolved = os.path.normpath(os.path.join(os.path.dirname(md), file_part))
                    shown = os.path.relpath(md, ROOT)
                    if not os.path.exists(resolved):
                        print(f"{shown}:{number}: missing file: {target}")
                        broken += 1
                    elif fragment and resolved.endswith(".md") and os.path.isfile(resolved):
                        wanted = urllib.parse.unquote(fragment).lower()
                        if resolved not in anchor_cache:
                            anchor_cache[resolved] = {a.lower() for a in anchors(resolved)}
                        if wanted not in anchor_cache[resolved]:
                            print(f"{shown}:{number}: missing anchor: {target}")
                            broken += 1
    print(f"{total} links checked, {broken} broken")
    return 1 if broken else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
