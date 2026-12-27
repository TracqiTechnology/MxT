# TargetChart

A line chart of one quantity over one axis: what was asked against what happened, or what the revision holds against what MxT proposes.

**You provide** one x-axis (rpm, duty, voltage, time), two or three series in the same unit, a title, and the unit.

- Title row: the title in `type-plate-title` ("4000 rpm", "MLHFM"), the unit beside it in mono `tq-text-3` ("mbar absolute, at 20 °C"), the legend at the right.
- Lines by job, the same on every chart:
  - **Request, target or limit**: `mxt-chart-target`, dashed 6 6, 1.5px.
  - **Measured or proposed**, the thing the step is about: `mxt-chart-actual`, solid 2px. Values the step measured get a ringed dot; the part it expects but hasn't measured is dotted 3 5.
  - **In the revision now**: `mxt-chart-current`, solid 1.5px, under a proposed line.
  - **Logged**, when a proposal is drawn against it: `mxt-chart-logged`, solid 2px.
- **A typed number in the legend** when one number defines a line: "Within [0.5] s". An `mx-input is-small`, 64px wide and 30px high, sits between the label and its unit; `is-typed` while it differs from the file. The line and the tables under it follow as it is typed.
- **A line that moved** is drawn twice while the change is pending: where the revision has it (`mxt-chart-current`, dashed, labelled "In R5") and where it is now (solid, "Entered").
- Two charts sit side by side when a step reads two things against one axis.
- One unit per chart. Never two y-axes: a second quantity gets its own chart. The Plotter is the one exception (PlotPane).
- Four gridlines in `chart-grid`; axis labels in `chart-axis` mono. No fills, and no dot on every sample.
- No headline above the chart and no caption under it. The figure that matters is in the WriteBand.
- Three or more series of one kind use `chart-1` to `chart-10` in order.
- Compose: `LineChart` (`ui/components/LineChart.kt`), colours through `TqTheme.colors` and `MxtColors`.
