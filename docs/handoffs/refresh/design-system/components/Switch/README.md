# Switch

On or off, in a FieldList row.

**You provide** the row's label and whether it is on.

- `mx-switch`: a 44 by 24px track with a 18px thumb, `role="switch"` with `aria-checked`. Off is `mxt-quiet-fill` with a `mxt-control-edge` outline; on is `mxt-signal-fill` with a `mxt-signal` thumb.
- It sits where the row's input would, right-aligned in the value column, and the row has no unit.
- **Changed** (`is-typed`): while the switch differs from what the file holds it takes the `mxt-cell-changed` edge, as a typed constant does. The WriteBand shows the change as words: "Launch Off → 4,500 rpm", "ASR On → Off".
- The label names the thing, not the action: "Launch control", "Speed limit", "Left-foot braking". Never "Enable …".
- Turning one on can bring rows with it: Launch control brings "Launch at" and "Released above". The rows go when it is turned off.
- A switch is for a setting the file holds as on or off. A choice between named answers is a SegmentedToggle; a write's opt-in is a tick in the WriteBand.
- A setting a definition does not define is left off the page, and Setup lists it as not found.
- Compose: a Material 3 `Switch` with `MxtColors.signal` for the checked thumb and `signalFill` for its track, inside a `TqPillField` row.
