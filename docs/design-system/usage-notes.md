# Design system: usage notes

## Building a screen

- Compose from `ui.components.tq` ([components.md](components.md)). `OptimizerStyle.kt`
  (`src/main/kotlin/ui/screens/optimizer/`) is the model: its screen defines no token, font or component of its own.
- Read colours and type through `TqTheme.colors` and `TqTheme.typography`
  ([tokens.md](tokens.md)). In `remember {}` blocks, `DrawScope` lambdas and non-composable helpers, capture
  `val tq = TqTheme.colors` and use the `TqColors` extension properties from `ChartColors.kt`.
- `MxTApp` (`src/main/kotlin/ui/navigation/MxTApp.kt`) puts the whole app on a `ScreenGround`, so a screen does not add another; group a screen's content in `Plate`s.
- Pick feature tier chips with `StabilityBadge(StabilityLevel)`, not by hand: BETA is the warn chip, ALPHA
  the bad chip, STABLE no chip.
- Meaning by colour: lime (`ok`) good or validated, amber (`warn`, `amber`) warning and primary action,
  coral (`bad`, `coral`) errors and failures, blue (`info`) information, violet selection and the
  active location.
- Touch targets are 44 dp minimum (`MxTTheme` sets `LocalMinimumInteractiveComponentSize`). The segmented
  pill is 36 dp inside a 44 dp row for that reason.
- The draft bar sits above every calibration and optimizer screen, so its actions are 28 dp and the bar
  32 dp; form buttons there pushed the KFZW table's first row out of view at 1100 x 800
  (`DraftBannerStyle.kt`). Reset in the title row of a calculated table is 28 dp for the same reason
  (`OriginalAndCalculated.kt`).
- Text actions (Material `TextButton`) draw in `primary`. In the light theme `primary` is the readable
  `warn` colour rather than amber; `TextActionContrastTest` requires 4.5:1 on the dialog surface in both
  themes.

## Words on a screen

- A screen does not explain itself: no intro line under a title, no formulas, how-to steps, chart guides or general
  advice. That belongs in the guides, and `HowToUseLink` (`ui.components`) opens the right section on GitHub.
  Calibration tabs name theirs in `EcuWorkflowDescriptor.calibrationGuide`; `HowToUseTest` checks that it is there.
- What stays: labels, values, what is missing and where to set it, why a write is off, and a warning that comes from
  this car's own data ("DS1 reads its switch maps, not native KFZW."). One short sentence.
- A field that needs a definition has a tooltip (`ParameterField`, `InfoTooltip`).
- A revision is "Rev. 8", never "R8", which reads as the Audi: use `revLabel` (`data.project`). Its files and log ids
  keep the short form (`R8.bin`, `R8/pull.csv`).

## Themes

- The app runs dark. `MxTTheme(darkTheme = false)` exists for the screenshot harness and tests.
- Anything rendered without `MxTTheme` is dark (`LocalTqColors` defaults to `TqDarkColors`). Charts must
  keep that: a light scene that has closed must not change how an unthemed chart renders
  (`ChartThemeScopeTest`).
- Keep `TqDarkColors` and `TqLightColors` in step: `TqThemeTest` asserts both token sets and that the two
  are not interchangeable.

## Testing UI built on the system

- Render pixels with `renderFrame` (`src/test/kotlin/ui/components/tq/PixelSupport.kt`): it takes
  `darkTheme` and `themed` flags, and returns a `Frame` with `argb(x, y)`.
- Select controls by label text and role, not by drawn text: tq components keep the source string as
  their semantics text (see the semantics contract in [components.md](components.md)).
- Fonts: `BundledFontsTest` checks the TrueType files and their OFL texts. Add a font only with its OFL
  text beside it under `src/main/resources/fonts/`.

## Screenshots of the system

`./gradlew screenshots` renders `ComponentGallery` to `documentation/images/components/`; add a new
component there. `-Pscreenshots.theme=light` renders the light theme. See
[maintaining-docs.md](../../documentation/maintaining-docs.md).
