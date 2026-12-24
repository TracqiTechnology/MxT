# Maintaining the documentation and screenshots

How to audit MxT's documentation against the app, regenerate its screenshots and keep the two in sync.
The source of truth flows **app, then screenshots, then docs**. Never edit a screenshot by hand to match
a document; change the app or the harness and regenerate.

The README is a guide to using the app first. Its reference material sits under **Details**, one collapsed
section per topic; keep new reference text there and keep the guide short.

## Generating screenshots

```bash
./gradlew screenshots
```

The `screenshots` task is registered in `build.gradle.kts` (`tasks.register<JavaExec>("screenshots")`). It runs
`ScreenshotHarnessKt` (`src/screenshots/kotlin/ScreenshotHarness.kt`), which renders the real app headlessly
through Compose Desktop's `ImageComposeScene`.

| Flag | Default | Effect |
|---|---|---|
| `-Pscreenshots.out=<dir>` | `documentation/images` | Output root. |
| `-Pscreenshots.theme=dark\|light` | `dark` | Theme the scenes render in. |

Example: `./gradlew screenshots -Pscreenshots.out=build/shots -Pscreenshots.theme=light` writes light-theme
captures to `build/shots` and leaves the committed images alone.

The task keeps the run away from your own data: the app data directory is `build/screenshot-app-data`
(system property `mxt.appDataDir`), and the harness builds a project store of its own.

### What the harness captures

In order, each platform loading its own example XDF and BIN:

1. **ME7**: `example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf` with
   `example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin`. It auto-selects the maps, then captures the banner, the customer,
   car and revision screens, the ME7 calibration screens, the log-driven screens (Closed Loop, Open Loop,
   PLSOL), the Optimizer, dialogs and status lines, the narrow window, the tools, the logs and logger
   screens, and the draft workflow. Output: `documentation/images/`, plus `dialogs/`, `narrow/`, `tools/`,
   `components/` (the component gallery), `logs/` and `draft/`.
2. **MED9** and **Motronic** (public example files): `captureOtherPlatform` captures the configuration
   screen, every `CalibrationTab` whose `platforms` contains the platform, and every `ToolsTab` that
   applies. Output: `documentation/images/med9/` and `documentation/images/motronic/`, named
   `<tab name lower case>_<dir>.png` and `tools_<tab name lower case>_<dir>.png`. A new tab or tool for these
   platforms is captured without a harness change.
3. **MED17**: `example/med17/404E/404E_normal.xdf` with `MED17_1_62_STOCK.bin`. Output:
   `documentation/images/med17/`, and the 404E draft-workflow scenes in `draft/`.
4. **README workflow**: `documentation/images/workflow/` follows a fresh ME7 car using the public
   551M stock BIN, matching XDF and three ME7Logger CSVs. The companion MED17 capture uses the
   404E stock BIN and its XDF on a separate car with no logs. For the ME7 guide the same 551M
   car supplies `documentation/images/me7_limits_and_map.png`.

The task depends on `installPrivateTestData`, which copies the private MED17 test data from
`TracqiTechnology/me7-internal` (cloned next to MxT, or `-PmxtInternalFixtures=/path/to/me7-internal`) into
the checkout after checking each file's SHA-256 against `tools/private-test-data/med17-test-data-v1.json`.
Without that data the MED17 step stops with an error asking for it. Those files are git-ignored; never
commit them or quote their contents.

The harness does not produce `documentation/images/charts/` or `documentation/images/compressor_maps/`.
The charts are drawn by `python3 scripts/generate_charts.py` (needs matplotlib) from the numbers at the top of
that script, in the design system's colours and the app's bundled fonts. The compressor maps are scans of
KKK's own sheets and are kept as they are. `scripts/generate_banner.py` also writes
`banner.png`; the harness rewrites it.

### What a documentation screenshot shows

A reader should see the screen as it looks in the middle of real work, and the same car from one picture to
the next.

- **One car per ECU family.** Every screenshot a document shows uses that family's example car, so the rail
  reads the same customer and car throughout: *2000 Audi S4 551M* for ME7, *MED17 404E* for MED17, and the
  example cars of MED9 and Motronic.
- **A draft is open** on every Calibration screen, so the draft bar shows and each write button names the
  revision (*Write KFMIOP + KFMIRL to Rev. 1*).
- **The logs are read** on every screen that uses logs: data in the charts and tables, and the logs bar
  naming the logs. An empty state is shown only where the document is about that state.
- **One subject per picture.** A dialog is open only when the dialog is the subject.
- **1480 x 1080**, dark theme.
- **Alt text** on every picture, saying what the reader should see in it.

Pictures the harness takes to check a layout or a state (`narrow/`, `logs/`, `draft/`, `components/` and the
files `scripts/check_doc_images.py` lists as `TEST_CAPTURES`) are test captures, not documentation. Everything
else under `documentation/images/` is shown by some document; the check below fails when a file is not.

### Adding a capture

In `src/screenshots/kotlin/ScreenshotHarness.kt`:

1. If the screen needs a new map preference, add `autoSelectMap(CalibrationMapSlot.X, "MAP_NAME")` to the setup for
   its platform (the ME7 block is near the top of `main`; the MED17 block follows the `404E` load).
2. Add a `captureScreen("filename.png") { ... }` block that navigates to the target with
   `NavigationState().navigateToCalibration(CalibrationTab.X)` (or `navigateToTools`, `navigateToCar`) and
   renders `MxTApp(navState)`. Use `<dir>/filename.png` for a platform directory.
3. For log-dependent screens use `captureScreenWithLogData()`; where ME7 logs must be collected before AFR logs
   emit (Open Loop) use `captureScreenWithTwoPhaseLogData()`. `captureAfterTaps()` presses controls before
   the frame is taken.
4. Run `./gradlew screenshots` and look at the new image.

## Documentation audit checklist

When auditing the documentation against the current app:

1. **Enumerate the tabs.** Read `src/main/kotlin/ui/navigation/CalibrationTab.kt` and `ToolsTab.kt` for the
   authoritative lists and their platform assignments. `EcuPlatform` (`core/src/main/kotlin/data/model/EcuPlatform.kt`)
   defines the platforms: `ME7`, `MED17`, `MED9`, `MOTRONIC`. A tab's label and tooltip can differ per
   platform (`labelOverrides`, `tooltipOverrides`: `KFMIOP / KFMIRL` is `KFLMIOP / KFLMIRL` on MED17 and `KFMDOPT` on Motronic).
2. **Cross-reference `README.md`.** Every tab and tool needs, as applicable to its platforms:
   - its name in the table under "What you get for your ECU" (the lists come from each ECU module's
     `calibrationWorkflows` and `toolsWorkflows`, and the labels from its nomenclature);
   - an entry in the Tool Catalog, and a Platform Differences row wherever behaviour differs between platforms;
   - for a tool, a section under Details with a description and usage;
   - the stability tier shown in Feature Maturity (`EcuPlatform.stability`, `StabilityLevel`).

   Then read "The workflow, step by step" against the app and check each control label against the source.
   The app's own Help buttons open `README.md#closed-loop-mlhfm` and `README.md#open-loop`; the README keeps
   those two anchors above step 4.
3. **Cross-reference `documentation/me7-calibration-guide.md`.** Every ME7 tab needs a Table of Contents entry,
   an algorithm description and usage instructions with ME7 screenshots.
4. **Cross-reference `documentation/med17-calibration-guide.md`.** Every MED17 tab needs a Table of Contents
   entry, an algorithm description and usage instructions with MED17 screenshots.
5. **Check MED9 and Motronic.** They have no guide under `documentation/`. Their documentation is the
   README (Platform Differences, "How MED9 Works", "How Motronic 3/5 Works", the Tool Catalog), the
   workflow guides `technical/med9/med9-tuning-workflow.md` and
   `technical/motronic/motronic-tuning-workflow.md`, and the screenshots in `documentation/images/med9/` and
   `documentation/images/motronic/`. Every tab that `CalibrationTab` assigns to them should have an image there
   and a section in the workflow guide, and each guide's status table must match what the code does (tabs that
   refuse a platform are listed as refusing). `technical/` is git-ignored except for the allow-list in
   `.gitignore`: add a `!` rule there for any new file you put under it.
6. **Verify the pictures.** Every picture a document shows must exist, every file under
   `documentation/images/` must be shown by a document or be a test capture, and every picture needs alt text:

   ```bash
   python3 scripts/check_doc_images.py
   python3 scripts/check_doc_images.py --older-than 2026-12-08    # screenshots a UI change left behind
   ```

   The second form lists the screenshots last committed before a date. After a change to the navigation or
   to a shared bar, give it the date of that change: anything it lists still shows the old screen.

   Then check every Markdown link and anchor in the README, `documentation/`, `docs/` and `technical/`:

   ```bash
   python3 scripts/check_doc_links.py
   ```

   It prints each broken link with its file and line, and exits non-zero if there are any.
7. **Verify the screenshot content.** Run `./gradlew screenshots` and spot-check that each screen shows real
   data, not a blank or error state.

## Files

| File | Role |
|---|---|
| `src/screenshots/kotlin/ScreenshotHarness.kt` | Headless screenshot generator |
| `src/main/kotlin/ui/navigation/CalibrationTab.kt` | Authoritative calibration tab list and platform assignments |
| `src/main/kotlin/ui/navigation/ToolsTab.kt` | Authoritative tools tab list and platform assignments |
| `core/src/main/kotlin/data/model/EcuPlatform.kt` | Platforms, display names and stability tiers |
| `README.md` | How to use the app, then the reference under Details (landing page) |
| `documentation/me7-calibration-guide.md` | ME7 step-by-step calibration guide |
| `documentation/med17-calibration-guide.md` | MED17 step-by-step calibration guide |
| `documentation/images/` | ME7 screenshots; subdirectories `med17/`, `med9/`, `motronic/`, `tools/`, `dialogs/`, `narrow/`, `components/`, `charts/`, `compressor_maps/` |
| `scripts/check_doc_images.py` | Checks pictures against documents: missing, unused, without alt text, left behind by a UI change |
| `scripts/generate_charts.py` | Draws `documentation/images/charts/` |
| `documentation/images/workflow/` | Harness-generated README walkthrough and 404E companion screenshot |

## When something is wrong

- **A missing map.** `autoSelectMap()` prints `WARNING: No map found for keyword '<keyword>'`. Check the run
  output for these.
- **A blank screenshot.** Usually the map was not auto-selected or the BIN does not contain the expected map.
  Verify that the XDF and BIN belong together.
- **The MED17 step fails.** The private test data is missing; see above.
- **A broken image reference, or a picture nothing shows.** Run the check in step 6; fix the reference, regenerate the
  image, or delete the file.
