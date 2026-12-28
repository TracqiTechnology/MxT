# Design system: tokens

Source: `src/main/kotlin/ui/theme/TqTokens.kt` (`TqColors`, `TqDarkColors`, `TqLightColors`,
`TqFonts`, `TqTypography`), `src/main/kotlin/ui/theme/ChartColors.kt`,
`src/main/kotlin/ui/theme/MxtDimens.kt` and `src/main/kotlin/ui/theme/MxTTheme.kt`. Values below are copied from those files.

Access: `TqTheme.colors.<property>` and `TqTheme.typography.<style>` (`ui.theme.TqTheme`).

## Colour tokens

Property names are those of `TqColors`. Translucent values show the colour and its alpha.

| Property | Token | Dark | Light | Use |
|---|---|---|---|---|
| `bg` | `tq-bg` | `#09090B` | `#F3F2F7` | Screen ground under the grid and glow |
| `plate1` | `tq-plate-1` | `#0E0B18` | `#FFFFFF` | Plate (card) gradient top |
| `plate2` | `tq-plate-2` | `#08060E` | `#FAF9FC` | Plate gradient bottom; chart plot background |
| `nav` | `tq-nav` | `#0C0A14` | `#FFFFFF` | Navigation rail background (the rail draws it at 92 % alpha) |
| `text` | `tq-text` | `#F7F3FF` | `#15121D` | Primary text, hero numbers |
| `text2` | `tq-text-2` | `#B4ADC6` | `#4A4558` | Secondary text |
| `text3` | `tq-text-3` | `#8C85A0` | `#6B6580` | Meta text, kickers, outlines |
| `line` | `tq-line` | `#FFFFFF` at 8% | `#15121D` at 10% | Hairlines and dividers |
| `amber` | `tq-amber` | `#F9B925` | `#E8A80E` | Brand and accent amber (outlined primary buttons and `TqLink` read `primaryText` / `primaryEdge`) |
| `amberHover` |  | `#FFE08A` | `#E8A80E` | Amber link hover; the light theme has none, so it equals `amber` |
| `lime` | `tq-lime` | `#B8F516` | `#3DAA00` | Good, validated, connected |
| `mint` | `tq-mint` | `#4FF0C1` | `#0E8C6B` | Efficiency accent |
| `blue` | `tq-blue` | `#52A8FF` | `#1565C8` | Info, devices |
| `coral` | `tq-coral` | `#EF6157` | `#C9372C` | Bad, errors, failed |
| `onAccent` | `tq-on-accent` | `#0B0816` | `#0B0816` | Text and icons on amber and accent fills |
| `grid` | `tq-grid` | `#FFFFFF` at 1.8% | `#15121D` at 3.5% | 32 px engineering grid lines on the screen ground |
| `glow` | `tq-glow` | `#5B12C9` at 20% | `#5B12C9` at 7% | Violet glow at the top-right of the screen ground |
| `ok` | `tq-ok` | `#B8F516` | `#237A00` | Success chip text |
| `okFill` | `tq-ok-fill` | `#B8F516` at 12% | `#3DAA00` at 13% | Success chip fill |
| `warn` | `tq-warn` | `#F9B925` | `#7A5000` | Warning chip text, draft banner |
| `warnFill` | `tq-warn-fill` | `#F9B925` at 13% | `#E8A80E` at 20% | Warning chip fill |
| `bad` | `tq-bad` | `#EF6157` | `#A92A1F` | Error chip text |
| `badFill` | `tq-bad-fill` | `#EF6157` at 13% | `#C9372C` at 11% | Error chip fill |
| `info` | `tq-info` | `#52A8FF` | `#0F4E9C` | Info chip text |
| `infoFill` | `tq-info-fill` | `#52A8FF` at 13% | `#1565C8` at 10% | Info chip fill |
| `violet` |  | `#A98BFF` | `#A98BFF` | Accent: active nav text-bg, selected tab underline, selected-cell outline, highlighted plate border |
| `violetFill` |  | `#A98BFF` at 15% | `#A98BFF` at 15% | Violet at 15 %: nav indicator pill (the segmented active pill uses 16 %) |
| `violetLine` |  | `#A98BFF` at 35% | `#A98BFF` at 35% | Violet at 35 %: nested nav left line |
| `chartGrid` | `chart-grid` | `#FFFFFF` at 8% | `#15121D` at 8% | Chart gridlines |
| `chartAxis` | `chart-axis` | `#8C85A0` | `#6B6580` | Chart axis labels (mono) |
| `ink` |  | `#FFFFFF` | `#15121D` | Base of the neutral translucent strokes: white in dark, the ink colour in light |
| `outlineBorder` |  | `#FFFFFF` at 16% | `#15121D` at 22% | Outline button border |
| `fieldBorder` |  | `#FFFFFF` at 14% | `#15121D` at 20% | Input and search border |
| `rowLine` |  | `#FFFFFF` at 7% | `#15121D` at 8% | Table row hairline |
| `primaryText` | `mxt-link` | `#F9B925` | `#7A5000` | Outlined primary button label/icon and `TqLink` default text (>= 4.5:1 in both themes) |
| `primaryTextHover` | `mxt-link-hover` | `#FFE08A` | `#5C3C00` | Outlined primary button and `TqLink` hover text |
| `primaryEdge` | `mxt-primary-edge` | `#F9B925` at 72% | `#9E6800` at 75% | Outlined primary button default 1 dp border |
| `primaryHover` | `mxt-primary-hover` | `#F9B925` at 10% | `#E8A80E` at 12% | Outlined primary button hover fill |
| `primaryPressed` |  | `#F9B925` at 18% | `#E8A80E` at 20% | Outlined primary button pressed fill |
| `controlEdgeHover` | `mxt-control-edge-hover` | `#FFFFFF` at 28% | `#15121D` at 36% | Outline button and `TqPicker` hover/open border |
| `controlHover` | `mxt-control-hover` | `#FFFFFF` at 5% | `#15121D` at 5% | Outline button, `TqPicker` and view-pill hover fill |
| `controlPressed` |  | `#FFFFFF` at 9% | `#15121D` at 9% | Outline button, `TqPicker` and view-pill pressed fill |
| `quietFill` | `mxt-quiet-fill` | `#FFFFFF` at 2.5% | `#15121D` at 3% | `TqPicker` default interior fill |
| `band1` | `mxt-band-1` | `#110E1C` | `#FFFFFF` | `WriteBand` vertical gradient top stop |
| `band2` | `mxt-band-2` | `#0A0811` | `#F7F5FB` | `WriteBand` vertical gradient bottom stop |
| `bandEdge` | `mxt-band-edge` | `#FFFFFF` at 13% | `#15121D` at 16% | `WriteBand` 1 dp border and `TqPicker` menu border |
| `bandShadow` | `shadow-band` | `#09090B` at 78% | `#15121D` at 12% | Upward fade above a pinned `PageWithWriteBand` |
| `cellChanged` | `mxt-cell-changed` | `#F9B925` | `#C98A00` | `MapTable` 1.5 dp inset ring on cells a write would change |
| `textFaint` | `mxt-text-faint` | `#6B6580` | `#6B6580` | Placeholder glyphs |
| `hover` | `mxt-hover` | `#FFFFFF` at 3.1% | `#15121D` at 5% | Row hover |
| `chipFill` | `mxt-chip-fill` | `#FFFFFF` at 7.1% | `#15121D` at 8% | Neutral chip fill |
| `badEdge` | `mxt-bad-edge` | `#EF6157` at 40% | `#A92A1F` at 75% | Error outline |
| `signalTint` | `mxt-signal-tint` | `#A98BFF` at 10.2% | `#5B30B5` at 10% | Subtle signal tint |
| `signalEdge` | `mxt-signal-edge` | `#A98BFF` at 60% | `#5B30B5` at 72% | Signal outline and light switch thumb |
| `hitFill` | `mxt-hit-fill` | `#A98BFF` at 27.8% | `#5B30B5` at 20% | Plotter channel search match |
| `draftFill` | `mxt-draft-fill` | `#F9B925` at 5.1% | `#E8A80E` at 12% | Draft revision row |
| `scrim` | `mxt-scrim` | `#05040A` at 72.2% | `#15121D` at 55% | Dialog backdrop |
| `dropEdge` | `mxt-drop-edge` | `#A98BFF` at 45.1% | `#5B30B5` at 68% | Drop target outline |
| `dropFill` | `mxt-drop-fill` | `#A98BFF` at 5.1% | `#5B30B5` at 7% | Drop target fill |
| `mapLo` | `mxt-map-lo` | `#A98BFF` at 5.1% | `#A98BFF` at 5% | Low map value tint over `plate2` |
| `mapHi` | `mxt-map-hi` | `#A98BFF` at 54.9% | `#A98BFF` at 39% | High map value tint over `plate2` |
| `deltaUpMin` | `mxt-delta-up-min` | `#F9B925` at 14.1% | `#C98A00` at 14% | Small positive map change |
| `deltaUp` | `mxt-delta-up` | `#F9B925` at 50.2% | `#C98A00` at 50% | Large positive map change |
| `deltaDownMin` | `mxt-delta-down-min` | `#52A8FF` at 14.1% | `#1565C8` at 14% | Small negative map change |
| `deltaDown` | `mxt-delta-down` | `#52A8FF` at 50.2% | `#1565C8` at 40% | Large negative map change |
| `chartCurrent` | `mxt-chart-current` | `#F7F3FF` at 60% | `#15121D` at 62% | Current revision series under a proposed line |

`TqColors` also carries `isDark: Boolean` and `chart: List<Color>`.

## Chart palette

`chart` holds ten series colours in series order.

| Token | Property | Dark | Light |
|---|---|---|---|
| chart-1 | `chart[0]` | `#F9B925` | `#C98A00` |
| chart-2 | `chart[1]` | `#B8F516` | `#3DAA00` |
| chart-3 | `chart[2]` | `#52A8FF` | `#1565C8` |
| chart-4 | `chart[3]` | `#4FF0C1` | `#0E8C6B` |
| chart-5 | `chart[4]` | `#EF6157` | `#C9372C` |
| chart-6 | `chart[5]` | `#C46BFF` | `#8A3FD1` |
| chart-7 | `chart[6]` | `#FF7AB6` | `#C2306F` |
| chart-8 | `chart[7]` | `#22D3EE` | `#0E8FA8` |
| chart-9 | `chart[8]` | `#FFE14D` | `#A07800` |
| chart-10 | `chart[9]` | `#6C8CFF` | `#3F5FD6` |

`ChartColors.kt` names the series colours screens use, as composable getters and as `TqColors`
extension properties for code that cannot call a composable getter:

| Composable getter | `TqColors` extension | Source |
|---|---|---|
| `ChartOrange` | `chartOrange` | `chart[0]` |
| `ChartGreen` | `chartGreen` | `chart[1]` |
| `ChartBlue` | `chartBlue` | `chart[2]` |
| `ChartRed` | `chartRed` | `chart[4]` |
| `ChartMagenta` | `chartMagenta` | `chart[5]` |
| `ChartCyan` | `chartCyan` | `chart[7]` |
| `GridColor` | n/a | `chartGrid` |
| `Primary` | n/a | `violet`: the reference ("actual" or original) series line |

## Fonts

Bundled under `src/main/resources/fonts/`, each family with its SIL OFL text. Nothing is loaded from
the network. `TqFonts` exposes them.

| Family | `TqFonts` | Weights | Use |
|---|---|---|---|
| Chakra Petch | `Display` | 600, 700 | Headings and big numbers |
| Schibsted Grotesk | `Body` | 400, 500, 600, 700 | Body text |
| JetBrains Mono | `Mono` | 500, 600, 700 | Labels, buttons, table numbers, kickers, chips |

`BundledFontsTest` checks that every font file is a real TrueType font of its family and that each family
ships its OFL text.

## Type styles

`TqTypography`, read as `TqTheme.typography.<style>`. Where the design gives a range, the middle is used.

| Style | Family | Weight | Size / line height (sp) | Letter spacing |
|---|---|---|---|---|
| `displaySmall` | Display | 700 | 34 / 35.7 | |
| `headlineLarge` | Display | 700 | 28 / 30.8 | |
| `titleLarge` | Display | 700 | 22 / 26.4 | |
| `titleMedium` | Display | 600 | 18 / 22.5 | |
| `bodyLarge` | Body | 400 | 15 / 22.5 | |
| `bodyMedium` | Body | 400 | 14 / 20.3 | |
| `bodySmall` | Body | 400 | 13 / 18.2 | |
| `labelLarge` | Mono | 700 | 12.5 / 12.5 | 1.4 sp |
| `labelMedium` | Mono | 600 | 12 / 18 | |
| `labelSmall` | Mono | 700 | 10.5 / 12.6 | 2 sp |
| `monoNumbers` | Mono | 500 | 13 / 18, tabular figures (`tnum`) | |
| `value` | Display | 700 | 28 / 28, tabular figures | |
| `titleCard` | Display | 700 | 20 / 24 | |
| `rowTitle` | Body | 600 | 15 / 20.2 | |
| `chip` | Mono | 700 | 10.5 / 10.5 | 1.2 sp |
| `dataSmall` | Mono | 500 | 11.5 / 15, tabular figures | |
| `dataLarge` | Mono | 600 | 18 / 19.8, tabular figures | |
| `readout` | Mono | 600 | 26 / 28.6, tabular figures | |
| `file` | Mono | 700 | 24 / 28.8 | |

`labelLarge` (buttons), `labelSmall` (kickers) and chip text are drawn in upper case by
`UppercaseLabel`; Compose has no text transform.

## Shapes and dimensions

| Name | Value | Source |
|---|---|---|
| `TqShapes.Plate` | `ChamferShape(14.dp)` | `components/tq/Shapes.kt` |
| `TqShapes.Chip` | `ChamferShape(5.dp)` | |
| `TqShapes.ChipSmall` | `ChamferShape(4.dp)` | |
| `TqShapes.Pill` | `RoundedCornerShape(percent = 50)` | |
| Minimum interactive size | 44 dp (`LocalMinimumInteractiveComponentSize`) | `MxTTheme.kt` |
| Button & picker sizes (`TqButtonSize`) | `LARGE` 48 dp (22 dp padding), `MEDIUM` 38 dp (16 dp padding), `SMALL` 28 dp (12 dp padding, 11 sp mono bold 1.2 sp tracking) | `Buttons.kt`, `Picker.kt` |
| Keyboard focus ring | 2 dp solid `text` stroke, 2 dp outside bounds (unclipped) | `FocusRing.kt` |
| Pill field height | 48 dp, 18 dp side padding | `Fields.kt` |
| Chip height | 24 dp; small 18 dp | `Chip.kt` |
| Segmented pill | 36 dp pill in a 44 dp row | `Segmented.kt` |
| View pills (`TqViewPills`) | 36 dp pill inside a 44 dp touch target, optional 1 dp x 18 dp vertical divider, optional 6 dp status dot | `ViewPills.kt` |
| Tab | at least 44 dp high, 16 dp side padding, 2 dp violet underline when selected, optional 6 dp status dot | `Tabs.kt` |
| Write band (`WriteBand`, `PageWithWriteBand`) | `TqShapes.Plate` with 24 x 14 dp padding, 38 dp primary CTA, 18 dp upward shadow fade (`WriteBandShadowHeight`) paired with 18 dp scroll bottom clearance | `WriteBand.kt` |
| Map table changed-cell ring | 1.5 dp inset `cellChanged` stroke inside the 1 dp cell separator | `MapTable.kt` |
| Map data cell | 26 dp high and at least 44 dp wide. Every column grows to its widest displayed value or column heading, with 4 dp on each side. | `MxtDimens`, `MapTable.kt` |
| Switch | 44 × 24 dp track, 18 dp thumb and 44 dp target | `TqSwitch.kt` |
| Nav rail | width 248 dp (`TqNavDefaults.Width`), item at least 40 dp (`TqNavDefaults.ItemMinHeight`) | `NavRail.kt` |
| Plate content padding | 20 dp default | `Plate.kt` |
| Table cell padding | 15 dp horizontal, 11 dp vertical (`TqTableDefaults.CellPadding`) | `Table.kt` |
| Screen grid | 32 px lines (`GridPx`); glow ellipse 900 x 520 px at the top-right, fading out at 62 % | `ScreenGround.kt` |

The shared `MxtDimens` values are in dp.

| Group | Values |
|---|---|
| Spacing | `space1` through `space9` are 4, 8, 12, 16, 20, 24, 28, 40, and 48. |
| Chamfers | `chamferPlate` 14, `chamferDrop` 12, `chamferChip` 5. |
| Navigation | `sizeRail` 248, `sizeNavRow` 40, `sizeBar` 32, `sizeTab` 44. |
| Rows | `sizeRow` 52, `sizeRowMd` 44, `sizeRowSm` 38, `sizeRowTall` 72. |
| Controls | `sizeButton` 48, `sizeButtonSm` 38, `sizeButtonXs` 28, `sizeInputSm` 40, `sizeChip` 24, `sizeCheck` 18. |
| Data | `sizeCellH` 26, `sizeCellW` 44, `sizeCellNarrow` 25, `sizePaneAxis` 56, `sizePaneHead` 30. |
| Indicators | `sizeAvatar` 34, `sizeDot` 8, `sizeStateDot` 6. |
| Content widths | `sizeContentTool` 1100, `sizeContentList` 960, `sizeContentForm` 600, `sizeDialog` 560. |

## Material 3 role mapping

`MxTTheme` builds the Material colour scheme from the tokens (`TqColors.toMaterialColorScheme`), so
Material call sites keep their meaning.

| Material role | Token |
|---|---|
| `primary` | `amber` in dark (on-colour `onAccent`); `warn` in light (on-colour white), because amber `#E8A80E` is only about 2:1 on a light surface and Material draws text actions, links, checks and switches in `primary` |
| `primaryContainer` | `amber` (on-colour `onAccent`) |
| `secondary` / `secondaryContainer` | `violet` / `violetFill` |
| `tertiary` / `tertiaryContainer` | `ok` / `okFill` |
| `error` / `errorContainer` | `coral` / `badFill` |
| `background`, `surface`, `surfaceDim` | `bg` |
| `surfaceVariant` | `plate2` |
| `surfaceContainerLowest` / `surfaceContainerLow` / `surfaceContainer` | `plate2` / `plate1` / `plate1` |
| `surfaceContainerHigh`, `surfaceContainerHighest`, `surfaceBright` | not tokens: stepped from the plate colour toward `text` |
| `onSurface`, `onBackground` / `onSurfaceVariant` | `text` / `text2` |
| `outline` / `outlineVariant` | `text3` / `line` |
| `surfaceTint` | `violet` |

Material shapes: `extraSmall` is a 24 dp rounded rectangle; `small` is `ChamferShape(8.dp)`;
`medium`, `large` and `extraLarge` are `ChamferShape(14.dp)`. Material typography maps the
TracQi styles; `displayLarge`, `displayMedium`, `headlineMedium`, `headlineSmall` and `titleSmall`
are derived from `displaySmall`, `headlineLarge` and `bodyMedium`.
