# PullSummary

The strip between the Plotter's bar and its chart: the figures of the ticked pull, or a comparison when several are ticked.

**You provide** for one pull: peak power, peak torque, the crank estimate, peak boost, knock retard and the times; for two or more: one row per pull or set.

- **One pull**: a plate of five cells and a Times column. A cell is a kicker with the line sample of the channel it comes from, the figure in display 20px with its unit in `tq-text-3`, and one line of context ("@ 5,320 rpm", "3rd gear"). Knock retard gets a `tq-warn` dot and how much of it there was ("84 samples").
- **Two or more pulls**: a table (`mx-cmp`): Pull (its colour and name) · Power · Torque · Δ power · Boost · 60–90 mph · Knock. Units go in the header. The first pull ticked is the baseline and Δ is against it.
- **Sets**: the same table with ± σ under each mean and, under each Δ, whether the difference holds: "p = 0.62 · not significant".
- Units and basis follow the dyno readout (Wheel or Crank, the correction, Imperial or Metric). The readout is a Picker in the Plotter bar ("Wheel · Uncorrected · Imperial") that opens Dyno setup, a side panel of FieldLists saved with the car.
- Figures only: no verdict, and no colouring of better or worse.
- Times are the ranges set in Dyno setup ("60–90 mph", "4,200–6,500 rpm").
- Compose: `SinglePullSummaryPlate`, `MultiPullComparisonPlate` and `AggregateComparisonPlate` (`ui/screens/plotter/LogPlotterPlates.kt`); `DynoSetupDrawer` (`LogPlotterDynoDrawer.kt`).
