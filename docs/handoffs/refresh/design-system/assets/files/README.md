# MxT logo kit

The chosen logo: the two-tone crossed-pistons icon (amber over violet on a dark tile) and the wordmark that reads M, crossed pistons, T.

## What's here

- `repo/` mirrors the MxT repository. Copy its contents over the repo root.
  - `src/main/resources/icons/icon.icns`, `icon.ico`, `icon.png`: the three files `build.gradle.kts` already points at.
  - `scripts/icons/`: the per-size PNG art those files are built from (`mac/`, `win/`, `linux/`).
  - `scripts/generate_icons.py`: replaces the old script. It assembles the PNGs in `scripts/icons/` into the three icon files. The old script rebuilt the icon from `pistons_0.png`, so running it would bring the old icon back.
  - `src/main/resources/brand/mxt-wordmark.svg` (and `.png`), `mxt-mark.svg`: for use inside the app.
- `svg/`: vector masters.
  - `mxt-icon.svg` (full tile), `mxt-icon-macos.svg` (macOS shape: tile at 824 of 1024 with its shadow), `mxt-icon-32.svg` and `mxt-icon-16.svg` (simpler drawings for small sizes).
  - `mxt-wordmark.svg` (dark grounds), `mxt-wordmark-light.svg` (light grounds), `mxt-wordmark-white.svg` and `mxt-wordmark-ink.svg` (one colour).
  - `mxt-mark.svg`: the pistons alone.
- `png/`: the icon at 1024 px and the four wordmarks at 240 px high.

## Icon sizes

| File | Sizes | Drawing used |
| --- | --- | --- |
| `icon.icns` | 16, 32, 128, 256, 512 pt at 1x and 2x | 16 px: tiny; 32 and 64 px: bold; 128 px and up: master |
| `icon.ico` | 16, 24, 32, 48, 64, 128, 256 px | 16 and 24: tiny; 32 and 48: bold; 64 and up: master |
| `icon.png` | 512 px | master |

The macOS icon now sits on Apple's icon grid (the tile is 824 of 1024 px with a soft shadow). The old icon filled the whole canvas, which is why it looked larger than its neighbours in the Dock.

## Code changes to make

The app header still loads the old pistons and sets "MxT" in type. In `ui/screens/projects/ChooseCustomerScreen.kt` (and the same row in `ScreenshotHarness.kt`), replace the `Row { Image(pistons_0.png) + Text("MxT") }` with:

```kotlin
Image(
    painter = painterResource("brand/mxt-wordmark.svg"),
    contentDescription = "MxT",
    modifier = Modifier.height(30.dp),
)
```

No tint: the wordmark carries its own colours. `scripts/generate_banner.py` and the README banner still use `pistons_0.png`; once they are updated, that file can go.

## Checked and not checked

- Checked here: every size was rendered and looked at; each entry inside `icon.icns` and `icon.ico` was read back and compared with its source PNG; `generate_icons.py` was run to produce the three files.
- Not checked: the `.icns` has not been opened on a Mac. It was written directly, with the same entry types as the `iconutil`-built file in the repo. Running `python3 scripts/generate_icons.py` on a Mac rebuilds it with `iconutil`.
- Not checked: the SVG wordmark has not been loaded in Compose. If `painterResource` has trouble with it, use `brand/mxt-wordmark.png`.
