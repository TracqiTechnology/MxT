# Design system: usage notes

## Building a screen

- Compose from `ui.components.tq` ([components.md](components.md)). `SignalChainScreen.kt`
  (`src/main/kotlin/ui/screens/signalchain/`) is the model: it defines no token, font or component of its own.
- Read colours and type through `TqTheme.colors` and `TqTheme.typography`
  ([tokens.md](tokens.md)). In `remember {}` blocks, `DrawScope` lambdas and non-composable helpers, capture
  `val tq = TqTheme.colors` and use the `TqColors` extension properties from `ChartColors.kt`.
- `MxTApp` (`src/main/kotlin/ui/navigation/MxTApp.kt`) puts the whole app on a `ScreenGround`, so a screen does not add another; group a screen's content in `Plate`s.
- Meaning by colour: lime (`ok`) good or validated, amber (`warn`, `amber`) warning and primary action,
  coral (`bad`, `coral`) errors and failures, blue (`info`) information, violet selection and the
  active location.
- Touch targets are 44 dp minimum (`MxTTheme` sets `LocalMinimumInteractiveComponentSize`). The segmented
  pill is 36 dp inside a 44 dp row for that reason.
- The draft bar sits above every section of an open car (drawn once in `CarSectionContent.WithDraftBanner`),
  so its actions are 28 dp and the bar 32 dp; form buttons there pushed the KFZW table's first row out of
  view at 1100 x 800 (`DraftBannerStyle.kt`). Reset in the title row of a calculated table is 28 dp for the
  same reason (`OriginalAndCalculated.kt`).
- Text actions (Material `TextButton`, `TqPrimaryButton`, `TqLink`, `TqQuietLink`) must meet 4.5:1
  contrast on both dark and light surfaces; `TqColors.primaryText` resolves to amber (`#F9B925`) in dark
  and readable warm amber (`#7A5000`) in light, enforced by `TextActionContrastTest`.
- Button sizes (`TqButtonSize`): `LARGE` (48 dp) on full pages and dialogs, `MEDIUM` (38 dp) inside
  plates, rows and `WriteBand`, `SMALL` (28 dp) in the draft bar and compact toolbars. Use one outlined
  `TqPrimaryButton` per screen, `TqOutlineButton` for secondary actions, `TqLink`/`TqQuietLink` for
  inline text actions, `TqPicker` for dropdown choices, and `TqViewPills` for sub-views (with
  `dividerBefore` to separate view groups).
- Calculator screens with a single write target pin a `WriteBand` under scrollable content with
  `PageWithWriteBand`: pass `WriteTarget` so the button text comes from `target.writeLabel(what)`
  (`"Rev. <n>"`), pass any missing-map or validation refusal in `reason` (which replaces `options` and
  disables the button while keeping left-side `controls` interactive), and rely on `PageWithWriteBand`'s
  shared `WriteBandShadowHeight` (18 dp) bottom padding so the last scrolled row always rests above the
  upward fade. Use `WriteBandValue(before = null, after = ..., afterLabel = "Calculated")` when the file
  value is unknown. An idle band has no button. When the car has one closing action left, the
  slot offers **Finish Rev. n** or **Import logs into Rev. n…**.
- Mark cells that a write would change via `MapTable(..., ringed = ...)` (forwarded by
  `OriginalAndCalculated`) so the `1.5.dp` `cellChanged` ring renders without altering cell tags or
  selection borders.

### Calculated tables and settings

Pass `CellEdits.between(calculation, shown)` to `OriginalAndCalculated` when the page owns a
calculated map and the tuner can edit it. Use `TypedCellActions` with a custom table header.
The page owns the calculation, Reset and the write state. An edit can make the write available
again when the shown result differs from the current revision. Use `mapTableHeight` to size a
map viewport around the section's header and padding. The default viewport fits sixteen complete rows.

Use `TqSwitch` for an on/off setting and give the field a label. The `changed` property marks a
difference from the file. Use `TqEmptyState` with a title such as “No logs yet” or
“KFWDKMSN is not in this definition”. Add an action such as “Open Setup” when available.

## Words on a screen

- A screen does not explain itself: no intro line under a title, no formulas, how-to steps, chart guides or general
  advice. That belongs in the guides, and `HowToUseLink` (`ui.components`) opens the right section on GitHub.
  Calibration steps name theirs in `EcuWorkflowDescriptor.stepGuide`; `HowToUseTest` checks that it is there.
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

For the shared controls and their ME7 pages, run `MXT_SCREENSHOTS_KIT=1 ./gradlew screenshots`.
The focused gallery captures include the switch's focus ring and a calculated table with three edits
at widths of 1100, 1440 and 2000 px.
