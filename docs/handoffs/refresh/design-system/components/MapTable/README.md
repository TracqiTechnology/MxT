# MapTable

A calibration map as a table: its values on a one-hue ramp, with views for what MxT proposes, what the revision holds, the change between them, and the samples behind it.

**You provide** the axes (labels, both named in the corner), the values at the definition's decimal places, and what each view shows per cell.

- Title row: a kicker naming the map and its unit ("KFMIOP · % torque", "rk_w · HO1 · HO2 · HO3 · map switches 0, 2"), and at the right a mono note in `tq-text-3` saying which view this is ("Proposed", "In R5") or what the marks mean ("Ringed · past the old axis").
- The views are the step's view pills (CalibrationTabs): **Proposed** (or Suggested) first when the step has something to write, then **In R5**, **Change**, **Samples**.
- **Values**: one hue. Each cell's fill runs from `mxt-map-lo` (lowest value in the map) to `mxt-map-hi` (highest); text stays `tq-text`. No green-to-red: a high value isn't bad.
- **Change**: `tq-amber` up, `tq-blue` down, from `mxt-delta-up-min` / `mxt-delta-down-min` to `mxt-delta-up` / `mxt-delta-down` by size. No change has no fill and shows a `mxt-text-faint` dot. Signed, with a real minus: "−7.5".
- **Samples** (`is-narrow`): how many logged rows fell in each cell, on the same ramp by count; a cell with none is blank. The note sums it up: "Corrected 17 · Within 3 % 103 · Too few 136".
- **Ring** (`is-ringed`, 1.5px `mxt-cell-changed`): the cells that deserve a look. Cells corrected from the logs, or past the old end of a rescaled axis. An axis breakpoint can be ringed the same way.
- Cells are `size-cell-h` by at least `size-cell-w`, 2px apart, `type-data-small` tabular; axis headers `tq-text-3`. The corner names both axes: "rpm \ load".
- Row headers can pick a row to chart beside the table (`mx-map-rowpick`, selected `mxt-signal-fill`).
- A map wider than its plate scrolls sideways inside it.
- **Every calculated map can be typed over** before it is written; the selected cell takes a 2px `mxt-focus` ring. Copy and paste work as in a spreadsheet. A typed cell (`is-typed`) is amber and bold with a 1.5px `mxt-cell-changed` outline, the note becomes the count ("2 by hand"), and one `is-xs` Reset in the title row puts the calculated values back. A typed cell belongs to the scale it was typed on: changing the input that rescales the map clears it.
- The page shows the new values only. What the revision holds is not drawn beside a calculated map.
- **A line** (`is-line-top`, `is-line-left`): a 3px `mxt-chart-logged` edge on a cell, marking where something starts: the first pedal position that asks for boost. On top for a map read down its columns, at the left for one read along its rows; cell by cell it draws a stepped line through the map. A typed cell keeps its line.
- **One row** is still a map: a curve, or a knob that differs by engine speed ("Boost from · % pedal"), with the axis as its header row.
- **Maps written together** sit on one tab, two to a row on a wide window; sixteen columns pair up only on a very wide one.
- The map is laid out as the definition has it: which axis runs across follows the definition, not a house rule.
- Compose: `MapTable` and `MapAxis` (`ui/components`), `OriginalAndCalculated` for the two side by side; fills from `MxtMapRamp.value` and `MxtMapRamp.change`.
