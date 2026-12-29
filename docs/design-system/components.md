# Design system: components

Package `ui.components.tq`, in `src/main/kotlin/ui/components/tq/`. Every component reads its colours and
type from `TqTheme` (see [tokens.md](tokens.md)). Import each by name, for example
`import ui.components.tq.TqPrimaryButton`.

| Component | File | What it is |
|---|---|---|
| `ScreenGround` | `ScreenGround.kt` | Screen background: `bg`, a violet radial glow at the top-right, a 32 px grid of 1 px `grid` lines. `MxTApp` and the start-up license dialog (`EulaDialog`) use it; content color defaults to `text`. |
| `Plate` | `Plate.kt` | Card. `PlateVariant` is `Normal`, `Highlighted` (violet border) or `Amber` (amber border). Pass `onClick` to make the whole plate a `Role.Button` with merged text. Default `contentPadding` is 20 dp. |
| `TqPrimaryButton` | `Buttons.kt` | Transparent pill with a 1 dp amber outline (`primaryEdge`) and uppercase `primaryText` label (no filled background or outer glow). Takes `size: TqButtonSize` (`LARGE` 48 dp, `MEDIUM` 38 dp, `SMALL` 28 dp; legacy `small = true` maps to `MEDIUM`). Distinct default, hover (`primaryHover`), pressed (`primaryPressed`), unclipped 2 dp focus ring, and disabled (`0.45f`) states. Optional `leadingIcon`. `Role.Button` carrying source-case `text`. |
| `TqOutlineButton` | `Buttons.kt` | Transparent pill with a 1 dp `outlineBorder` and uppercase `text` label. Same `TqButtonSize` / `small` parameters, interaction states (`controlHover`, `controlPressed`, `controlEdgeHover`, focus ring, disabled) and semantics as `TqPrimaryButton`. |
| `TqLink`, `TqQuietLink` | `Links.kt` | Inline mixed-case mono text actions (`labelMedium`, `Role.Button`, focus ring, disabled state). `TqLink` draws in `primaryText` brightening to `primaryTextHover`; `TqQuietLink` draws in `text3` lifting to `text` on hover with optional `underline` for inline prose (`from Rev. 323`). |
| `TqSwitch` | `TqSwitch.kt` | Controlled on/off field with `checked`, `onCheckedChange`, `enabled` and `changed`. The track uses `quietFill` or `violetFill`. `changed` adds the `cellChanged` edge. Click, Space and Enter toggle it. Keyboard focus adds a ring and a disabled switch renders at 45%. The containing field supplies the label. |
| `TqEmptyState` | `TqEmptyState.kt` | Full-width plate with a title, an optional sentence in `text2`, and one optional small primary action. |
| `TqPicker` | `Picker.kt` | Rounded pill trigger (`TqButtonSize`, default `MEDIUM` = 38 dp) showing the current choice in mixed-case mono with a trailing chevron, opening a themed `DropdownMenu` (`plate1` container, `bandEdge` border, violet selected item, 2 dp `text` ring on the option the keyboard is on). Both generic `<T>` option-list and controlled `menuContent` overloads. `Role.DropdownList`; disabled blocks opening. |
| `TqChip` | `Chip.kt` | Tag, 24 dp high (`small = true`: 18 dp), chamfered. `ChipKind` is `Ok`, `Warn`, `Bad`, `Info` or `Neutral`; fill and text come from the matching `ok`, `warn`, `bad`, `info` tokens. |
| `Kicker` | `Kicker.kt` | Small uppercase mono label (`labelSmall`) in `text3`; optional `trailing` slot, for example a tier chip. |
| `StatusDot` | `StatusDot.kt` | 8 dp circle (`size` parameter). `StatusKind` is `Ok` (lime), `Warn` (amber), `Bad` (coral) or `Recording` (violet). Decorative: no semantics. |
| `TqPillField` | `Fields.kt` | Text input pill, 48 dp, 1 px `fieldBorder`. `singleLine = false` grows it with a 24 dp radius. Optional `placeholder`, `leadingIcon`, `trailing`. Editable-text semantics. |
| `TqSearchField` | `Fields.kt` | `TqPillField` with a leading magnifier. |
| `TqSegmented` | `Segmented.kt` | Generic segmented control and sub-tabs: `options`, `selected`, `onSelect`, `label`. The selected pill has a 16 % violet fill. A radio group (`Role.RadioButton`); `optionTag` adds a test tag per option. |
| `TqViewPills`, `TqStepStatus` | `ViewPills.kt` | Wrapping `FlowRow` of 36 dp view-switcher pills inside 44 dp touch targets (`Role.Tab` inside `selectableGroup()`). Selected pill uses violet 16 % fill and `text`; inactive uses `text2` lifting to `text` on hover. Optional `dividerBefore` inserts a 1 dp x 18 dp vertical divider between groups; optional `status: (T) -> TqStepStatus` draws a decorative 6 dp dot (`NONE` absent, `READY` amber, `DONE` lime). Calibration supplies the status by view label when the caller omits it. The pill announces Ready to write or Written when its dot is present. Optional `trailing`, `enabled` and `optionTag`. |
| `TqTabStrip`, `TqTab` | `Tabs.kt` | Horizontally scrolling tab row with a `line` hairline. A tab is at least 44 dp high; the selected one is `text` with a 2 dp violet underline, unselected lifts to `text` on hover, and keyboard focus draws a focus ring. `Role.Tab`; optional `trailing` badge and optional `status: TqStepStatus = TqStepStatus.NONE` (6 dp dot). The tab announces Ready to write or Written when its dot is present. |
| `NavRailItem` | `NavRail.kt` | Navigation rail item: at least 40 dp, 16 dp radius, violet 15 % background when selected, optional `icon` and `trailing`. `Role.Tab`. |
| `NavRailSubItem` | `NavRail.kt` | Nested rail item (the car sub-items): mono 12 sp, indented, with a violet 35 % line at its left. |
| `TqNavDefaults` | `NavRail.kt` | `Width` (248 dp) and `ItemMinHeight` (40 dp). |
| `TqTableHeaderCell`, `TqTableCell`, `TqTableRowDivider` | `Table.kt` | Table pieces. Header in kicker style; `numeric = true` right-aligns and uses `monoNumbers`. `TqTableDefaults` holds `CellPadding`, `headerStyle`, `numberStyle`, `rowDivider`. |
| `ChamferShape`, `TqShapes` | `Shapes.kt` | The cut-corner shape (top-left and bottom-right) and the named shapes `Plate`, `Chip`, `ChipSmall`, `Pill`. `ChamferShape` is a `CornerBasedShape`, so it also serves in Material `Shapes`. |

Internal helpers: `UppercaseLabel` (`Labels.kt`) draws text in upper case while keeping the source
string as the accessibility text, so a test that looks for `hasText("Write KFZW")` still finds a button
that draws "WRITE KFZW". `tqFocusRing` (`FocusRing.kt`) draws the unclipped 2 dp outer focus ring at
2 dp offset. `pillGlow` (`Glow.kt`) draws a soft glow behind a pill when needed.

## Semantics contract

- Buttons and links expose `Role.Button`, tabs and view pills expose `Role.Tab`, segmented options
  expose `Role.RadioButton`, and pickers expose `Role.DropdownList`, each carrying its source label
  text so tests select controls by label and role.
- Switches expose `Role.Switch` and `ToggleableState`. Their accessible label comes from the containing field.
- Kickers, chips and button labels keep their source string as semantics text even though they draw
  upper case.
- Decorative status dots (`StatusDot`, `TqStepStatus`) have no focus stop. A calibration rail item, tab or pill with a dot announces its state.
- `TqSemanticsTest` and `TqButtonsAndControlsTest` (`src/test/kotlin/ui/components/tq/`) are the
  executable form of this contract.

## Shared components built on the design system

| Component | File | Notes |
|---|---|---|
| `EulaDialog` | `src/main/kotlin/ui/components/` | License dialog composed from the tq components. |
| `MapTable`, `MapAxis`, `OriginalAndCalculated` | `src/main/kotlin/ui/components/` | Calibration grids. `ringed` marks cells a write would change. A `typed` cell shows an amber bold value and an inset `cellChanged` outline, with its selection border still visible. `dashed` can mark a cell past the file's original axis. `OriginalAndCalculated(edits = ...)` identifies hand edits with `CellEdits`, shows their count as “N by hand”, and uses the supplied Reset action. |
| `TqStepper` | `src/main/kotlin/ui/components/tq/TqStepper.kt` | A number with separate decrease and increase buttons and keyboard focus. Pass `onValueChange` for a typed value, and `tags` for all three controls. |
| `WriteBand`, `WriteBandValue`, `WriteBandAction`, `PageWithWriteBand` | `src/main/kotlin/ui/components/WriteBand.kt` | Calculator write band and pinned-band page layout. `WriteBand` renders title, optional before -> after `WriteBandValue` blocks (omitting `before` and `"→"` when `before == null`, with optional `afterLabel` `Kicker` above `after`), left-side `controls` that stay mounted and usable even when `reason` is set or `target` is `WriteTarget.Refused`, trailing `options` (replaced by an amber refusal reason when `reason` is non-blank or `target` is `WriteTarget.Refused`), `BinWriteStatus` (`"Written successfully"` on `Success`, copyable refusal/error text on `Blocked`/`Error`; it sits beside the button when it fits there and otherwise in its own row above, so no control moves), and a `MEDIUM` `TqPrimaryButton` labelled `target.writeLabel(what)` (`"Write <what> to Rev. <n>"`). The primary slot is empty on an idle band unless the car is ready to finish its draft or import logs into its newest revision. Pass `pending` to leave the primary slot empty while reading or computing. Pass `alwaysWrite` for an editable table that keeps its own write button and `closingOverride` for a held run. `PageWithWriteBand` pins the band below a scrolling viewport with an 18 dp upward fade (`WriteBandShadowHeight`) and matching scroll bottom padding so the last row always clears the shadow. |
| `LineChart` | `src/main/kotlin/ui/components/LineChart.kt` | Lines and point series. Optional `bands` (shaded error bounds with gaps) widen the Y axis. Optional `regions` shade X ranges across the plot. Both draw behind the traces, add legend entries and publish their geometry through semantics. Supply theme tokens for the fills. |
| `ScatterPlot`, `HeatmapChart`, `ContourChart`, `TimingCharts` | `src/main/kotlin/ui/components/` | Axis and grid colours come from the composition's tokens (`ChartThemeScopeTest`). |
| `WriteStatusLine`, `BoundedWriteStatusLine` | `src/main/kotlin/ui/components/` | Status line next to a Write button; shows the writer's refusal reason on error. |
| Signal Chain screen | `src/main/kotlin/ui/screens/signalchain/SignalChainScreen.kt` | The reference for a screen built only from the design system: it holds no token, font or component of its own. |

### Map keyboard and test tags

A table or breakpoint row takes one Tab stop. On keyboard entry, arrows move the marked cell.
Enter or Space opens it for editing. Tab advances to the next control and Shift+Tab moves back.
A click sets up forward Tab to walk the cells in row order, then leave. Shift+Tab leaves
immediately. Tab and Enter commit an open editor. A read-only table supports selection and
copying.

Map table tags are `<tag>-root`, `<tag>-cell-<row>-<col>` and `<tag>-x/y-<index>`.
`MapCellRingedKey`, `MapCellTypedKey` and `MapCellDashedKey` identify the corresponding marks.
Use `<tag>-by-hand` and `<tag>-reset` for a calculated table's count and Reset.
