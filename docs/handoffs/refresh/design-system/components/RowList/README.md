# RowList

Rows on one grid inside a plate: a header of small caps, then names, figures, text actions, ticks and status dots.

**You provide** the columns as a grid template, the rows, and optionally a title row with a count and one or two small buttons.

- `mx-rl-row`: `size-row-sm` high, `mxt-row-line` above, mono 12.5px tabular. The header (`is-head`) is 10.5px caps in `tq-text-3`.
- Cells: `is-name` (`tq-text`: a map, signal or file name), `is-text` (body 14px `tq-text-2`: a description), `is-quiet` (`tq-text-3`: counts, units), `is-two` (a bold line over a mono line), a checkbox in the first column, a link, a StatusDot. Long text shortens with an ellipsis; rows never wrap.
- An action that is the point of the row stays visible: an axis name that selects it, "6 logs +". An action every row has waits for hover or focus (`is-hover`): "New draft", "Change".
- The title row can carry a count in mono `tq-text-3` ("4 of 4 run past", "21 of 25 logged") and `is-xs` buttons ("This car's steps", "All", "Add definition").
- Used for the axes in Range, the Logger's variables (with "Read by": the steps that need each one), the definitions and maps in Setup, and the RevisionList.
- Ticks apply at once; what is ticked is what the write band's button counts ("Write 8 axes · 153 maps to R6").
- For figures only, compared down columns, use DataTable.
- Compose: `TqTableHeaderCell`, `TqTableCell` and `TqTableRowDivider` (`ui/components/tq/Table.kt`).
