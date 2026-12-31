# Maintaining the documentation and screenshots

Read the landed page, render it, then update the guide. Keep the README walkthrough short and put reference material in **Details**. The [doc map](../docs/doc-map.md) points to the governing code, architecture and guides.

## Generating screenshots

```sh
posse run --pull 'build/guide-dark/**' -- ./gradlew screenshots -Pscreenshots.out=build/guide-dark -x installPrivateTestData
posse run --pull 'build/guide-light/**' -- ./gradlew screenshots -Pscreenshots.out=build/guide-light -Pscreenshots.theme=light -x installPrivateTestData
```

Start with empty output directories. Use JDK 17. The Gradle `screenshots` task runs `ScreenshotHarnessKt` from the screenshots source set. It draws the real `MxTApp` with Compose Desktop's `ImageComposeScene` and uses the isolated `build/screenshot-app-data` store.

| Flag | Default | Effect |
|---|---|---|
| `-Pscreenshots.out=<dir>` | `documentation/images` | Destination for guide images. A custom destination also gathers diagnostics under its `screenshot-diagnostics/`. |
| `-Pscreenshots.theme=dark\|light` | `dark` | Theme used by the capture scenes. |
| `-x installPrivateTestData` | Gradle schedules the installer | Skips the optional installation of private test fixtures. Screenshot inputs come from the public repository or the harness. |

The default task writes diagnostic images under `build/screenshot-diagnostics/`. This includes layout and keyboard focus captures, component samples, draft states and log details. `MXT_SCREENSHOTS_MED17=1` limits a run to MED17, including its diagnostics. The other targeted modes are listed in `ScreenshotHarness.kt`. Set environment variables for remote execution with `posse run --env NAME=VALUE -- ...`.

### Example cars

| Family | Car under You | Inputs |
|---|---|---|
| ME7 | 2000 Audi S4 551M | Public stock BIN, 551M XDF and ME7Logger examples. Wheels & Gears uses the public 20170411 definition with the gear thresholds. Quick start intentionally uses **Unfiled**. |
| MED17 | MED17 example | `Med17ScreenshotExample.kt` creates the made-up BIN, XDF and CSV logs from public symbols and column formats. |
| MED9 | Golf V GTI 2.0 TFSI | Public files under `example/med9`, including the logs. |
| Motronic | 1.8T AGU | Public BIN and XDF under `example/motronic`. The harness creates an illustrative closed-loop and airflow log. |

For calibration, open a draft and wait for the selected step and populated results. The **Setup** captures show the file pairing and checks. Keep the start screen, quick-open flow and finished revision in their actual states. Show dialogs when they are the subject. Use a 1480 × 1080 dark frame where it fits the subject. Use the layout captures to inspect 1100, 1440 and 2000 px widths, the light theme and keyboard focus.

Keep the made-up MED17 car and input filenames visibly marked as examples. Before copying a render, inspect the pixels, PNG text chunks and EXIF as well as its alt text and caption. Extend the example generator when a view needs another table or log channel. If a scene cannot render accurately with the available inputs, record the page and reason.

`python3 scripts/generate_charts.py` draws the hardware charts with matplotlib and the app's bundled fonts. The compressor maps are scans. Keep those assets when refreshing screenshots.

### Adding a capture

1. Use the family's example car. Create a real scene with `MxTApp` and choose the route through `NavigationState.openStep(step, view)`, `navigateToTools` or `navigateToCar`.
2. Use the intended view's semantics to wait for the layout and data. For log-fed pages wait for the selected logs and the populated chart or result. Open drafts through the harness draft helper.
3. Render to an empty audit directory. Inspect the frame and its actual theme, viewport, state and focus. Copy the approved PNG unchanged into `documentation/images/` and add alt text that describes what the picture shows.

## Auditing the guides

1. Read each ECU's `*WorkflowDescriptor.kt`, `CalibrationSteps.kt`, `CalibrationContent.kt`, `ProjectRail.kt` and `ToolsTab.kt`. Match the README matrix and the four family guides to the steps and views that are available with the open definition. Keep agent phases in the tuning protocol and desktop steps in the guides.
2. Check each real Markdown heading that the app links to. `ui.HowToUseTest` exercises the calibration, Simulate and Tools anchors and the desktop footer. Check the **Logger** footer against the Data Logger section as well. The desktop footer targets `master`, so a local check proves the candidate headings and the generated URLs. The release branch determines what is live.
3. Check screenshot history alongside the page it shows. `git log -1 --format='%h %cs' -- PATH` gives the last commit for an image or source path. Compare commits as well as dates because the app and a screenshot can change on the same day. Review the new render and the committed PNG before choosing which to ship.
4. Run the harness again in a clean checkout with `-x installPrivateTestData` and compare the image paths. Check the default output for orphan images and remove files the docs no longer show.
5. Run the documentation checks.

```sh
posse run -- ./gradlew compileScreenshotsKotlin :test --tests ui.HowToUseTest
python3 scripts/check_doc_images.py
python3 scripts/check_doc_images.py --older-than YYYY-MM-DD
python3 scripts/check_doc_links.py
python3 scripts/check_doc_links.py docs/handoffs/refresh/README.md
```

Use the date filter to find review candidates. The image checker requires every file under `documentation/images/` to be shown by a maintained document and every image reference to have alt text. Both checkers exclude the frozen handoff tree by default.
