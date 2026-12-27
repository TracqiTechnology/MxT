#!/usr/bin/env python3
"""Generate launcher icons for native distributions (macOS .icns, Windows .ico, Linux .png).

The art is drawn per size (the 16 and 32 px icons are simpler drawings, not
scaled-down copies), so this script only assembles the PNGs in scripts/icons/
into the three files the build reads:

    scripts/icons/mac/icon_<pt>x<pt>[@2x].png  ->  src/main/resources/icons/icon.icns
    scripts/icons/win/icon-<px>.png            ->  src/main/resources/icons/icon.ico
    scripts/icons/linux/icon-512.png           ->  src/main/resources/icons/icon.png

On macOS the .icns is built with iconutil. Elsewhere it is written directly,
with the same entries iconutil produces.
"""

import shutil
import struct
import subprocess
import tempfile
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
SRC_DIR = ROOT / "scripts" / "icons"
OUT_DIR = ROOT / "src" / "main" / "resources" / "icons"

MAC_POINTS = [16, 32, 128, 256, 512]            # each at 1x and 2x
WIN_SIZES = [16, 24, 32, 48, 64, 128, 256]


def _rle(plane: bytes) -> bytes:
    """Pack one channel the way .icns ARGB entries expect (runs of 3..130, literals of 1..128)."""
    out = bytearray()
    i, n = 0, len(plane)
    while i < n:
        run = 1
        while i + run < n and run < 130 and plane[i + run] == plane[i]:
            run += 1
        if run >= 3:
            out += bytes([run + 125, plane[i]])
            i += run
            continue
        start = i
        while i < n and i - start < 128:
            if i + 2 < n and plane[i] == plane[i + 1] == plane[i + 2]:
                break
            i += 1
        out += bytes([i - start - 1]) + plane[start:i]
    return bytes(out)


def _argb(png: Path) -> bytes:
    """16 and 32 px entries (ic04, ic05) are stored as packed ARGB planes, not PNG."""
    a, r, g, b = (Image.open(png).convert("RGBA").getchannel(c).tobytes() for c in "ARGB")
    return b"ARGB" + _rle(a) + _rle(r) + _rle(g) + _rle(b)


def _write_icns(out_path: Path):
    mac = SRC_DIR / "mac"
    entries = [
        (b"ic12", (mac / "icon_32x32@2x.png").read_bytes()),
        (b"ic07", (mac / "icon_128x128.png").read_bytes()),
        (b"ic13", (mac / "icon_128x128@2x.png").read_bytes()),
        (b"ic08", (mac / "icon_256x256.png").read_bytes()),
        (b"ic04", _argb(mac / "icon_16x16.png")),
        (b"ic14", (mac / "icon_256x256@2x.png").read_bytes()),
        (b"ic09", (mac / "icon_512x512.png").read_bytes()),
        (b"ic05", _argb(mac / "icon_32x32.png")),
        (b"ic10", (mac / "icon_512x512@2x.png").read_bytes()),
        (b"ic11", (mac / "icon_16x16@2x.png").read_bytes()),
    ]
    body = b"".join(kind + struct.pack(">I", len(data) + 8) + data for kind, data in entries)
    out_path.write_bytes(b"icns" + struct.pack(">I", len(body) + 8) + body)


def generate_icns(out_path: Path):
    """Generate .icns: iconutil on macOS, written directly elsewhere."""
    if shutil.which("iconutil"):
        with tempfile.TemporaryDirectory() as tmpdir:
            iconset = Path(tmpdir) / "icon.iconset"
            iconset.mkdir()
            for pt in MAC_POINTS:
                for suffix in ("", "@2x"):
                    name = f"icon_{pt}x{pt}{suffix}.png"
                    shutil.copy(SRC_DIR / "mac" / name, iconset / name)
            subprocess.run(["iconutil", "-c", "icns", str(iconset), "-o", str(out_path)], check=True)
        print(f"  .icns -> {out_path} (iconutil)")
    else:
        _write_icns(out_path)
        print(f"  .icns -> {out_path} (written directly; iconutil not available)")


def generate_ico(out_path: Path):
    """Generate .ico with one drawing per Windows size."""
    images = {s: Image.open(SRC_DIR / "win" / f"icon-{s}.png").convert("RGBA") for s in WIN_SIZES}
    largest = images[max(WIN_SIZES)]
    largest.save(
        out_path,
        format="ICO",
        sizes=[(s, s) for s in WIN_SIZES],
        append_images=[images[s] for s in WIN_SIZES if s != max(WIN_SIZES)],
    )
    print(f"  .ico  -> {out_path}")


def generate_png(out_path: Path):
    """Copy the 512x512 PNG for Linux."""
    shutil.copy(SRC_DIR / "linux" / "icon-512.png", out_path)
    print(f"  .png  -> {out_path}")


def main():
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    print("Generating icons:")
    generate_png(OUT_DIR / "icon.png")
    generate_ico(OUT_DIR / "icon.ico")
    generate_icns(OUT_DIR / "icon.icns")
    print("Done.")


if __name__ == "__main__":
    main()
