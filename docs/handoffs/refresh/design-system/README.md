MxT is TracQi's desktop calibration tool for Bosch ECUs (ME7, MED17, MED9, Motronic 3/5), built in Compose Desktop. This system is TracQi Design System v3 applied to a dense desktop tool: the same ground, plates, chips, pill buttons, fonts and status colours, plus MxT's own signal colour, its navigation, its write workflow and its data components. Dark only, like the app. When this system says nothing, follow the TracQi Design System.

## How MxT is organised

Design every screen around this model; the words in it are the words in the UI.

- A **customer** has **cars**. You pick the customer first ("You" for your own cars, "Unfiled" for cars not filed under anyone), then the car. A car is one vehicle with one ECU family, fixed when it's created from its BIN. The UI says "car"; "project" is the file term only.
- A car's history is its **revisions**. Each is a binary plus what it was built from and what was written to it: "From R5 · Range, Fuel Trim". There is at most one **draft**, built on the revision on the car.
- **Logs** belong to the revision that was on the car when they were taken. They are never filed under a draft.
- **Definitions** (XDF, KP, A2L) belong to the car and change rarely. **Hardware** the steps depend on (injectors, MAF housing, pressure sensors) is entered once, under "On the car" in Setup.
- The loop: read the logs of the revision on the car, write the draft from them, finish it, flash it, log it, repeat. Nothing is created or marked by hand along the way: the first write opens the draft, and a finished revision is on the car once it has logs.
- MxT is a calibration tool, not a BIN editor. **A map is in the workflow when MxT can work it out from the logs or from what's on the car.** There are no raw table editors.
- What a tuner sets by choice has a page of its own, organised by what it does and never as a list of leftovers: the rev limit and launch control, idle speed, the speed limit, wheels and gears, traction, the pedal map. These pages are switches, typed numbers and tables typed over, and each ends in the same WriteBand.

A car's sections in the sidebar, and the steps inside each as tabs:

| Section | ME7 | MED17 | MED9 | Motronic |
|---|---|---|---|---|
| Revisions · Logger · Plotter | yes | yes | yes | yes |
| Fueling | Injectors · MAF · Lambda Target | Injectors · PFI Share · Fuel Trim · Lambda Target | Injectors | Injectors · MAF |
| Air Model | MAP Sensor · VE Model · Alpha-N · Displacement | Pressure Sensors | VE Model · Alpha-N | Alpha-N |
| Torque & Timing | Maps · Pedal · Knock | Maps · KFZW · Pedal · Knock | Maps · Knock | |
| Boost | Boost Request · Throttle Handoff · Boost Control · Intake Temp | Boost Request · Boost Control · Intake Temp | Boost Request · Throttle Handoff · Boost Control | |
| Engine Speed | Rev Limit · Idle | | | |
| Drivetrain | Speed Limit · Wheels & Gears · Traction | | | |
| Simulate · Tools · Setup | yes | yes | yes | Tools · Setup |

There is no Range step, no Optimizer section, no Signal Chain step and no Export: a step that moves an axis re-samples every map on it, the Optimizer's work is inside Boost, and Tools holds the Axis Rescaler. Torque & Timing has no tab row: Maps, Pedal and Knock are its views. Boost Control's views are Linearization, PID gains and, on ME7, Faults. The platform a file is tuned on (5120 or stock on ME7, DS1 or stock on MED17) is read from the definition, never set on the car, and the pages follow the definition.

Sections and steps run in the order they are done. One a family can't do is left out, never greyed; Setup lists them ("Not on Motronic yet").

## The write workflow

- Every step ends in a **WriteBand** with one button: "Write 12 tables to R6" while the step has something to write, "Finish R6" once no step is waiting and the draft has changes, "Import logs into R6…" once it is finished and has no logs. There is no "Next" button anywhere, the Revisions page included: the dots in the car's sidebar say which steps are waiting.
- **One write per step.** Maps that share an axis or are each other's inverse go in the same write, and so do tables that only make sense together: they sit on one tab in columns, not on a tab each. Anything beyond the step's own maps is a tick in the band.
- **A tick is off until asked for**, with one exception: where leaving it off would break the car. On MED17 the torque monitor follows a changed MDNORM, or a raised pedal map, by itself and can be unticked; on ME7 it stays opt-in.
- **Followers go in the write that needs them.** A limit that would cap the new value is lifted in the same write and never lowered (the compressor ratio with the boost request, the MAF limits with the MAF curve); a constant that restates the same hardware follows it (the consumption display with the injector). The band names a follower only when it moves.
- **A table that is always there to write keeps its button.** Injector tables, the torque maps and the pedal map can be written at any time; with nothing changed the button is the plain outline, and it turns primary when something is.
- **A write names only what changed** on a page of constants: "Write NMAX", "Write 3 maps".
- **Every calculated table can be typed over** before it is written. A typed cell is amber, the table's note counts them ("2 by hand") and offers Reset. The page shows the new values only: what the revision held is not drawn beside them.
- **Knobs reshape a table.** A typed number beside a table (Boost from, Response, Full pedal) recalculates it as it is typed, cells can still be typed over afterwards, and after a write the knobs are back at rest.
- **Warn and count, never block.** A mismatch between a definition and a binary, a monitor that has not followed, a map missing from a definition: the page says so in a few words and the write stays available.
- **State dots** on sidebar sections and step tabs say where the work is: `tq-warn` for something to write, `tq-ok` for written to the draft. They are the car's to-do list.
- **Logs choose themselves** (LogPicker): a step reads the revision on the car; the pooled steps (Boost Request, Throttle Handoff, Boost Control, Intake Temp) take a date range that opens on every log the car has, and leave out the revisions that disagree; logs taken while the ECU is still adapting are left out of fuel corrections. What was left out is named in two or three words.
- On MED17 a write goes to the **map switches** the logs were driven on (MapSwitchPicker). Wider is opt-in.
- A step that can't run shows an **EmptyState**: what is missing, and a button to where it is fixed.
- **Finish** is where checksums are settled: updated by MxT where it can ("Checksums OK" in the DraftBar), otherwise the Finish dialog says what to run before flashing.

## Content fundamentals

- MxT is a tool for people writing to an engine. Say exactly what will happen and where: "Write KFLDRL to R6", "Write 8 axes · 153 maps to R6", "Logs go to R5". No jokes near a write, a flash or a log.
- **A screen does not explain itself.** No intro line under a tab, no formula, no how-to, no caption under a chart, no "written successfully". What stays: labels, values, what is missing and where to fix it, and a warning that comes from this car's own data, in two to six words ("R319 left out", "Load axis ends at 200 %"). The guide is one link away: "How to use" in the sidebar.
- Steps have plain names (Boost Request, Throttle Handoff, Alpha-N, Boost Control). Bosch maps keep Bosch's names in mono caps (KFLDRL, KFLMIOP, LDRXN) and appear as views and in the write band. Logged signals are mono lowercase with a plain word beside them: "rlsol · load req.".
- Sentence case for titles and body. Mono caps only for buttons, kickers, chips and the revision's state, set by CSS: write "Finish R6", show FINISH R6.
- Address the user as "you". Lead with the fact: "No wideband lambda in these logs".
- Numbers carry units with a space: "320 %", "2,650 mbar", "5,640 rpm", "18.8°". Thousands separators. Ranges with an en dash: "1,320–6,640 rpm". Negative values with a real minus: "−7.5". Signed changes: "+35.9 %".
- Revisions are written "R6"; versions "v1.5". The middle dot is the separator everywhere: "v1.4 · On the car · 6 logs".
- Counts say what they count: "6 logs from R5", "57 of 66", "21 of 25 logged".
- No emoji. Unicode in UI: · → − ± ° × and the ellipsis on an action that opens a file chooser ("Import logs into R6…").

## Screens

- The frame: the CarSidebar (`size-rail`) on the left, the main column on `mx-screen`.
- The main column of a car, top to bottom: the DraftBar (`size-bar`); on the Logger the LogTarget line; the section's steps (CalibrationTabs); the step's views with the LogPicker at the right; the step's plates; the WriteBand, stuck to the bottom.
- **A step has no title.** The selected tab names it. Only Customers, a customer's cars and a car's Revisions have a page title (`type-page-title`) with one mono line under it and one button at the right.
- **One job per screen.** A step shows what its one write needs. Plates sit side by side and wrap (fields beside the table or chart they feed), `space-5` apart.
- **One primary action per region**: the write band's button, "Finish" in the DraftBar, the last button of a dialog. All buttons are outlined; the primary is the amber one.
- **Status is a dot and words** (StatusDot), never a chip. Chips are for ECU families, and nothing else gets one. Nothing is labelled Alpha or Beta: not a family, a step or a tool.
- A choice with a fixed set of answers is a Picker or a SegmentedToggle; on or off is a Switch; a few of a few is a row of pills that toggle ("Applies to 1 … 9"); many-of-many is a Dialog of ticks. A choice sits on the table it drives, not at the top of the page. Lists apply as you tick: there is no Apply.
- Main column padding: `space-6` top, `space-8` at the sides (down to 16px in a narrow window), `space-9` bottom. Step screens use the full width. List screens stop at `size-content-list`; a lone form at `size-content-form`.
- At most one `is-signal` plate per screen, and only for something live or a popover.

## Step patterns

How the steps are put together from the components. The click-through prototype and its workflow rules are the reference for what each step calculates; this is how it is drawn.

- **A calculator**: field plates beside the chart or table they feed, then the WriteBand. Injectors, MAP Sensor, Displacement.
- **A log-fed step**: the LogPicker at the right of the views, a TargetChart of what the logs show, the tables the write holds, the WriteBand. With no logs it is an EmptyState. Boost Request, Throttle Handoff, Intake Temp, MAF.
- **Tables written together** sit on one tab, two to a row when the window is wide and one to a row when it is not. A table of sixteen columns pairs up only on a very wide window. Torque & Timing shows two field plates side by side ("In R5", "Target") above the matrix of maps, with the load and rpm axes as rows of typed breakpoints.
- **A settings page**: one or two field plates of Switches, SegmentedToggles and typed numbers, a table only when the choice needs one (the dwell map for a spark cut), and a WriteBand that names what changed. Rows that only matter when a switch is on appear with it. Rev Limit, Idle, Speed Limit, Wheels & Gears, Traction.
- **A typed number in a chart's legend** when one number defines a line: "Within 0.5 s" on Throttle Handoff. It is an `mx-input is-small`, 64px wide, between the swatch and the unit.
- **A line through a table** marks where something starts: the first pedal position that asks for boost. It is a 3px `mxt-chart-logged` edge on the cell, on top for a table read down its columns and at the left for one read along its rows, and the chart beside the table draws the same line.
- **A one-row table by rpm** holds a knob that differs by engine speed ("Boost from · % pedal"). It is a MapTable with one row, typed over like any other.
- **Two charts side by side** when a step reads two things against one axis: boost and knock against intake temperature.
- **A limit across a chart** is the `mxt-chart-target` dashed line: TDLDRA across time to boost.
- **A picker on the table it drives**: the Map switch pills sit directly above the one table they change, below the tables they do not.
- **The Axis Rescaler** (Tools): a Source plate (a pasted or typed map with its size and both axes, or a map picked from the car) beside a New axes plate (its own size, both axes typed, how to treat values past the old axis and between breakpoints), then the source table and the result with Copy. A map from the car can be written, and the write takes every map on an axis it moves.

## Visual foundations

- **Ground**: `mx-screen`, which is `tq-bg` with a 32px `tq-grid` and a `tq-glow` in the top-right corner. No other gradient behind content.
- **Plates**: the Plate component. Gradient edge, `tq-plate-1` to `tq-plate-2`, `chamfer-plate` cut corners at top-left and bottom-right, no shadow. Pad `space-5` by `space-6`.
- **Shape**: plates, cards, chips (`chamfer-chip`) and drop zones (`chamfer-drop`) are cut. Buttons, inputs, pickers, the stepper, the segmented toggle and view pills are pills (`radius-pill`). Sidebar rows use `radius-nav`. The write band and the revision bar are square. Nothing else is rounded.
- **Colour, by job**:
  - `tq-amber`: the primary action (outline `mxt-primary-edge`, label `tq-amber`), links (`mxt-link`), the draft (its state word, its numeral, `mxt-draft-fill` on its row), and in charts the request.
  - `mxt-signal`, tuner violet: where you are and what's live. Selected tab underline, active sidebar row and selected pill (`mxt-signal-fill`), ticked boxes, the measured or proposed line in charts, the recording dot, avatar initials. Dots, lines and tints only; never a full re-tint, never text in paragraphs.
  - `tq-ok` (lime): on the car, written, matches. `tq-warn` (amber): something to write, left out, a limit. `tq-bad` (coral): fix first, not updated, knock. `tq-info` (blue): neutral notes, logged values. Each comes with words.
  - Text: `tq-text` for titles and values, `tq-text-2` for details, `tq-text-3` for meta, kickers, units and axes. `mxt-text-faint` is for placeholder glyphs only.
- **Lines**: `tq-line` under bars and tab rows, `mxt-row-line` above each row of a list, field list or dialog. Controls are outlined in `mxt-control-edge`.
- **Type**: Chakra Petch for titles and the one number a band is about (`type-page-title`, `type-title-medium`, `type-plate-title`, `type-value`). Schibsted Grotesk for reading (`type-body-large`, `type-row-title`, `type-body`, `type-body-small`). JetBrains Mono for everything you'd compare or type: figures, map names, signals, file names, nav, buttons (`type-data`, `type-data-small`, `type-data-large`, `type-readout`, `type-nav`, `type-button`, `type-kicker`, `type-chip`). Figures are always tabular.
- **Focus**: a 2px solid `mxt-focus` ring, 2px outside the control (inside on map cells and row headers). 17:1 on plates.
- **States**: hover lightens a control's outline (`mxt-control-edge-hover`) and text; selected is `mxt-signal-fill` (rows, pills, segments) or a `mxt-signal-edge` border (cards); disabled is 45 % opacity. An action every row has may wait for hover or focus; an action that is the point of the row never does.
- **Shadow**: none on plates or buttons. `shadow-band` above the write band; `shadow-popover` under a popover. No glow.
- **Motion**: TracQi's rules. Motion only for real work in progress. Nothing pulses or breathes: the recording dot is steady and the timer shows it's live. Respect reduced motion.
- **Contrast**: every text token is checked on `tq-bg`, `tq-nav`, both plate stops and the write band. `mxt-control-edge` is 1.5:1, as in TracQi; the label marks the control. Map fills are capped so `tq-text` stays at 5:1 or better on them.

## Data

- **Maps** (MapTable): one table with the step's views (Proposed, In R5, Change, Samples). Values on a one-hue violet ramp, `mxt-map-lo` to `mxt-map-hi`; never green-to-red, because a high value isn't bad. Changes in `tq-amber` (up) and `tq-blue` (down), stronger with size, no fill for no change. A `mxt-cell-changed` ring marks cells that deserve a look. Show values at the definition's decimal places.
- **Charts** (TargetChart): lines by job. Request, target or limit dashed in `mxt-chart-target`; measured or proposed solid in `mxt-chart-actual`; what the revision holds now in `mxt-chart-current`; logged values in `mxt-chart-logged`. One axis, one unit: never two y-axes on a calibration chart.
- **The Plotter** is the exception (PlotPane): left and right axes per pane, because laying channels of different units over each other is its purpose. Channels take `chart-1` to `chart-10`; knock is always `mxt-chart-knock`.
- **Tables** (DataTable, RowList): tabular mono, units in the header, the key column in `tq-text-2`. Colour a figure only against a threshold the screen shows.
- **The signal chain** (SignalChain) is Boost's overview: the result as a sentence, the steps as cards that link to them, and what else the logs show as one line each.
- **The write band** carries the figures a tuner checks before writing, old → new. A map or a chart never needs a caption for that.

## Iconography

- **Logo**: two crossed pistons, the amber one over the violet one. TracQi and MxT share this one drawing: it is MxT's mark and icon, and TracQi's company mark. Amber is TracQi's colour and violet is MxT's (`mxt-signal`).
  - **Icon**, `assets/Logos/mxt-icon.svg`: the pistons on the night tile. At 32 to 48px use `mxt-icon-32.svg`, and at 16 to 24px `mxt-icon-16.svg`. They are simpler drawings, not scaled-down copies. The AppIcon card has the rules; the built `icon.ico`, the per-size PNGs and the kit with `icon.icns` are in `assets/AppIcon/`.
  - **Wordmark**, `assets/Logos/mxt-wordmark.svg`: M, the crossed pistons, T. The pistons stand in for the x. It replaces the old lockup of the TracQi pistons beside "MxT" in type. 30px high in the app's header, never under 20px; below that use the icon. Keep half its height clear on every side. The Logo card shows every version.
  - **Light grounds**: `mxt-wordmark-light.svg`. **One colour**: `mxt-wordmark-white.svg` on dark, `mxt-wordmark-ink.svg` on light.
  - **Mark alone**, `assets/Logos/mxt-mark.svg`: the pistons without the tile, for dark grounds.
  - Use the files as supplied. Don't recolour, outline or tilt them, don't swap which piston is on top, and don't set "MxT" in type beside the icon. In running text write MxT.
  - Where TracQi itself is named, use the same pistons: `assets/Logos/mxt-mark.svg` on a dark ground. The TracQi Design System holds the drawing as `tracqi-mark.svg`, with versions for light grounds and one colour, and the icon as `tracqi-icon-1024.png` down to `tracqi-icon-16.png`. The old TracQi pistons drawing is retired.
- **UI icons**: line icons, 1.8 stroke (2.4 for the small chevron), round caps and joins, `currentColor`, 12–16px. The set in use is small: chevron down (opens a list), chevron right (folded), arrow out (leaves the app, on "How to use"), search. Plus, minus and × are typed, in mono. Add icons only where a word won't do; prefer the word.
- No emoji. No illustrations or TracQi scenes (sun, race car) on working screens.

## Compose

The app already carries the TracQi tokens and components; build on them, don't duplicate them.

- Tokens: `ui/theme/TqTokens.kt` (`TqTheme.colors`, `TqTheme.typography`, `TqFonts`), applied by `MxTTheme` (`ui/theme/MxTTheme.kt`). `tq-*` tokens here are `TqTheme.colors` there: `tq-plate-1` is `plate1`, `mxt-signal` is `violet`, `mxt-signal-fill` is `violetFill`, `mxt-tree` is `violetLine`, `mxt-control-edge` is `outlineBorder`, `mxt-row-line` is `rowLine`, `chart-1`…`chart-10` are `chart`.
- `compose/MxtTokens.kt` holds only what those lack: MxT's own colours (`MxtColors`), the map ramp (`MxtMapRamp`), the extra type styles (`MxtType`), sizes (`MxtDimens`) and the logo (`MxtBrand`). Add it beside `TqTokens.kt`.
- Components: `ui/components/tq/` (`Plate`, `TqPrimaryButton`, `TqOutlineButton`, `TqChip`, `TqSegmented`, `TqTabStrip`, `NavRailItem`, `TqPillField`, the table cells, `StatusDot`, `Kicker`), and the shared ones in `ui/components/` (`DraftBanner`, `MapTable`, `LineChart`, `HowToUseLink`, `StabilityBadge`). Each component's guidelines here end with the Compose code it maps to, and say where that code still looks different.
- The Plotter is `ui/screens/plotter/`.
- `MxtBrand` holds the wordmark's resource path and heights: `src/main/resources/brand/mxt-wordmark.svg`, loaded with `painterResource`, 30dp high and untinted.

## Components

HTML references for the Compose components, styled by `components/bundle.css` (classes `mx-*`). `components/bundle.js` defines `window.MxT` with helpers that read tokens.css (`mapFill`, `changeFill`, `mapTable`, `fmt`, `linePath`). No React.

- Actions: Button, SegmentedToggle, Switch, Picker, Stepper
- Status: Chip, StatusDot, Banner, EmptyState
- Containers: Plate, FieldList, RowList, Dialog
- Navigation: CarSidebar, CalibrationTabs
- Revisions: DraftBar, RevisionList, ChangeList, LogTarget, LogPicker
- Workflow: WriteBand, MapSwitchPicker
- Data: MapTable, DataTable, TargetChart (SignalChain is kept for reference only: the step it drew was removed)
- Plotter: PullList, PullSummary, PlotPane, ChannelPicker
- Logs: LoggerPanel, LinkList
- Setup: CustomerList, CarCard, FileDrop
