# WriteBand

The bar at the bottom of every step: what the step would change, and one button.

**You provide** the step's label (its maps, or a plain name), the values it changes with their units, any choice the write depends on, and where the step stands.

- It sticks to the bottom of the main column at full width: `mxt-band-1` to `mxt-band-2`, a `mxt-band-edge` border, `shadow-band` above it. Square, not chamfered. Padding `space-4` by `space-6`.
- Left: the label in display 18px bold. It is the maps the write holds ("KFMIOP · KFMIRL · KFZWOP · KFZW") or one plain name ("Axes", "Next run"). Then up to three values.
- **A value**: a kicker ("In R5"), the old figure (`type-data-large`, `tq-text-2`), an arrow, the new figure (`type-value`), the unit. With nothing to change it shows the one figure, smaller. Show what a tuner checks before writing: a scale factor, a ceiling, the largest change. Never a table.
- **The button**, at the right, is one of three, in this order:
  1. Something to write: primary, "Write 12 tables to R6". It says how much and names the draft. The first write on a car opens the draft, so the name is already right.
  2. No step left with something to write and the draft has changes: primary, "Finish R6".
  3. Finished and without logs yet: primary, "Import logs into R6…".
  Written, with other steps still waiting: no button. There is no "Next": the sidebar's dots say where the waiting steps are.
  A car can be taken from logs to a finished revision by pressing this button and nothing else.
- **One write per step.** Maps that share an axis, or are each other's inverse, go in the same write ("Write 7 maps to R6").
- **Opt in** to anything beyond the step's own maps with a tick in the band: "Torque Monitor · KFMIZUOF", "Steady-state gains", "All 10 map switches". Off by default; the count on the button follows. One exception: a tick that keeps the car working is on by itself and can be taken off (the torque monitor on MED17, when MDNORM changes or a pedal map is raised).
- **Followers are named when they move**: "MLHFM · KFKHFM · KFMLDMX · MLMAX", "KRKTE · KVB". With nothing to lift the label is the step's own maps.
- **Always there**: a step whose tables can be written at any time keeps "Write KFPED to R6" as a plain outlined button when nothing has changed, and it turns primary when something has.
- **Only what changed**: on a page of constants the label and the button name the constants that differ from the file ("NMAX · NMAXOG · NMAXF", "Write 3 maps to R6"; one constant is "Write NMAX to R6").
- A choice the write depends on sits in the band: a Stepper (the duty of the next run), an `is-small` SegmentedToggle (1.0× · 1.25×), a MapSwitchPicker.
- One note at most (`mx-status is-small`, `tq-warn` dot): what this write leaves behind, in a few words and a count: "Torque monitor not raised at 2 points", "A spark cut puts unburnt fuel in the exhaust". It never blocks the write.
- Nothing else: no description, no second button, no "written" message. After a write the step's dot turns `tq-ok` and the button moves on.
- Compose: replaces the "Write to Binary" card and `WriteStatusLine` on every calculator. Labels come from `WriteTarget.writeLabel` (`ui/components/DraftWriteTarget.kt`); a write the gateway refuses keeps its reason beside the button (`WriteTargetNote`).
