# SegmentedToggle

Chooses one of a few settings in place: how hard to pull timing where the engine knocked, what the dyno reads, which kind of data the Plotter lists.

**You provide** two to four short options and the selected one. Each option is a pill button inside a `mxt-control-edge` pill, `role="radiogroup"` with `role="radio"` options.

- The selected option takes `mxt-signal-fill` with a `mxt-signal-edge` border; the rest are `tq-text-2`.
- `is-small` (30px options) inside a write band, a dialog row or a side panel: "1.0× · 1.25×", "Wheel · Crank", "Pulls · Sets · Full log". The full size is for a choice that stands alone on a screen.
- `is-fill` stretches the options across the width of a narrow panel.
- The change applies at once; there is no Apply.
- Not for the views of a step (those are view pills: CalibrationTabs), not for navigation, and not for on/off (use a tick).
- Compose: `TqSegmented` (`ui/components/tq/Segmented.kt`).
