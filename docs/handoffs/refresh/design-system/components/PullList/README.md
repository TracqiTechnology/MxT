# PullList

The Plotter's data panel: the pulls MxT found in a car's logs, grouped by revision, to tick onto the chart.

**You provide** the revisions with their logs and pulls; for each pull its number in its log, gear, rpm range, duration, date, peak power and rating (Good, Incomplete, Short or Noisy, as PullSegmenter rates them); and which are ticked.

- Top: an `is-small` SegmentedToggle, Pulls · Sets · Full log. It sets what the panel lists and what the chart draws: single pulls over rpm, sets of pulls averaged, or one whole log over time. The mode lives here and nowhere else.
- Filters: gear pills (All · 2nd · 3rd · 4th · 5th), a tick "Good pulls only", and the text actions "Best" (tick the strongest pull) and "Clear".
- Groups: the revision in display bold, "5 logs · 3 pulls" in `tq-text-3`, a chevron to fold. The newest revision is open; older ones start folded. Logs added from outside the car sit in a last group, "External".
- A pull row: a checkbox, "Pull 1 · 3rd" in mono semibold over "1,320–6,640 rpm · 11.6 s" and its date, and at the right its peak power over a StatusDot rating (`is-ok` Good, `is-warn` the rest).
- Pulls the filters hide are counted, not listed: "12 other pulls hidden by the filters".
- Bottom: "+ Add CSV…" for a log from outside the car, and "‹ Hide" to give the chart the width.
- In Sets, the panel lists sets instead: a colour swatch, the set's name, "1 log · 4 pulls used", and the text actions "Edit sources" and "Rename". The first set is the baseline.
- The panel is 290px wide beside the chart; the chart takes the rest.
- Compose: `PlotterDataPanel`, `RevisionGroupHeader` and `PullRowItem` (`ui/screens/plotter/LogPlotterSidebars.kt`), `GearFilterPill` (`LogPlotterControls.kt`), `AggregateSetsPanelBody` (`LogPlotterAggregateSetsPanel.kt`).
