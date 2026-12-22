#!/usr/bin/env python3
"""Create the hash-pinned manifest for the private MED17 fixture corpus."""

from __future__ import annotations

import argparse
import hashlib
import json
import subprocess
from pathlib import Path


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    root = args.root.resolve()
    revision = subprocess.check_output(
        ["git", "-C", str(root), "rev-parse", "HEAD"],
        text=True,
    ).strip()

    def entry(path: Path, variant: str) -> dict[str, str]:
        return {
            "variant": variant,
            "path": path.relative_to(root).as_posix(),
            "sha256": sha256(path),
        }

    def xdf_entries(kind: str) -> list[dict[str, str]]:
        paths = sorted((root / "med17" / f"{kind} XDF").glob(f"*_{kind if kind == 'DTC' else kind.lower()}.xdf"))
        if len(paths) != 7:
            raise SystemExit(f"Expected 7 {kind} MED17 XDFs, found {len(paths)}")
        return [entry(path, path.name.split("_", 1)[0]) for path in paths]

    stock_binaries = []
    binaries = []
    for path in sorted((root / "med17" / "OTS tunes").glob("*/*.bin")):
        if "STOCK" in path.name.upper():
            stock_binaries.append(entry(path, path.parent.name))
            continue
        xdf_variant = path.parent.name
        # This file is byte-identical to the 404E Stage 1 calibration and was
        # archived under 404J. Pin the compatible definition explicitly rather
        # than trusting the directory name.
        if path.parent.name == "404J" and "Stage-1-" in path.name:
            xdf_variant = "404E"
        binaries.append({**entry(path, path.parent.name), "xdfVariant": xdf_variant})

    if len(binaries) != 17:
        raise SystemExit(f"Expected 17 tuned MED17 BINs, found {len(binaries)}")
    if len(stock_binaries) != 6:
        raise SystemExit(f"Expected 6 stock MED17 BINs, found {len(stock_binaries)}")

    document = {
        "schemaVersion": 1,
        "sourceRevision": revision,
        "normalXdfs": xdf_entries("Normal"),
        "dtcXdfs": xdf_entries("DTC"),
        "bigXdfs": xdf_entries("Big"),
        "stockBinaries": stock_binaries,
        "tunedBinaries": binaries,
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(document, indent=2, sort_keys=True) + "\n")


if __name__ == "__main__":
    main()
