# FieldList

A plate of labelled values, one per row with its unit: what you type, what MxT read or worked out, and what you pick.

**You provide** a title and the rows: label, kind, value, unit.

- Rows are `size-row` with `mxt-row-line` above each. The label is left in 14.5px `tq-text`; the value sits in a 112px column and the unit in a 64px mono column (`tq-text-3`), so figures and units line up down the plate.
- **Input** (`mx-input is-small`): a value the user owns: injector size, displacement, the top of an axis. Right-aligned mono. A name is `is-wide`, left-aligned in body type.
- **Read-only** (`output`): a value MxT read from the BIN or worked out, in bold mono with no box: "Cylinder Displacement 0.445 dm³". Never a disabled input.
- **Typed over** (`mx-input is-small is-typed`): a constant shown with the value the file holds. While what is typed differs from the file it is amber with a `mxt-cell-changed` edge, the same mark a typed table cell carries.
- **Switch** (`mx-switch`): on or off: launch control, the speed limit, MSR, left-foot braking. It takes the place of the input and carries no unit. See Switch.
- **Segmented** (`mx-seg is-small`): two or three answers in the row: "Cut by · Torque · Ignition", "Traction control · On · Ignition only · Off".
- A row that only matters when a switch is on appears with it and goes with it. A row MxT works out from the others is read-only: "Longest stretch above launch rpm 10:55 min".
- **Picker**: a fixed set of answers: "MAF housing · Stock 62 mm", "Pressure sensors · 3 bar".
- The title names the thing, not the action: "Fuel Injector", "Engine", "On the car". One `is-xs` button may sit in the title row.
- **On the car** (Setup) holds the hardware every step reads: injectors, MAF housing, pressure sensors. Where a step shows the same value it is the same field; changing either changes both, and the steps that depend on it get a state dot.
- No helper text under a field and no formula beside it. A field that needs defining gets a tooltip.
- Field plates sit beside the chart or table they feed (`flex: 1 1 300px`); the result of what was typed is in the WriteBand, not in another field.
- Compose: `TqPillField` (`ui/components/tq/Fields.kt`); `ParameterField` and `InfoTooltip` (`ui/components/InfoTooltip.kt`).
