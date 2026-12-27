# AppIcon

Everything needed to ship MxT's app icon. The drawings themselves are in the Logos group (`mxt-icon.svg` and its small-size versions); these are the files built from them.

- `icon.ico` (Windows) and `linux/icon-512.png` (Linux, copied into the repo as `icon.png`): two of the three files `build.gradle.kts` reads from `src/main/resources/icons/`.
- `icon.icns` (macOS) is the third. This system can't hold `.icns` files, so it is inside `MxT-logo-kit.zip`, or build it from `mac/` with the script.
- `mac/`: the macOS iconset, `icon_<pt>x<pt>.png` and `@2x`, for 16, 32, 128, 256 and 512pt. The tile sits at 824 of 1024px with a soft shadow.
- `win/`: `icon-16.png` to `icon-256.png` for the `.ico`. The tile fills the canvas.
- Which drawing each size uses. macOS: 16px simplest; 32 and 64px bolder; 128px and up full. Windows: 16 and 24px simplest; 32 and 48px bolder; 64px and up full.
- `generate_icons.py.txt`: the script that assembles the PNGs into the three build files. In the repo it is `scripts/generate_icons.py` and reads `scripts/icons/`. On a Mac it uses `iconutil`; elsewhere it writes the `.icns` itself.
- `mxt-icon-1024.png`: the full icon at 1024px, tile filling the canvas.
- `MxT-logo-kit.zip`: all of this plus `icon.icns` and the wordmarks, laid out like the repo, with a note on the Kotlin lines that load the wordmark.

Don't resize these PNGs to make another size. Render the right drawing from the Logos group instead.
