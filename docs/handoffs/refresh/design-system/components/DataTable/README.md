# DataTable

Figures per row in a plate: right-aligned tabular mono, a kicker header, hairlines between rows.

**You provide** columns (label with unit, as "Avg |error| mbar") and rows. The first column is the row's key (rpm, cell, signal) in `tq-text-2`, left-aligned.

- Cells `type-data`, headers `type-kicker` with 1.6px tracking. Thousands separators, units in the header, not the cell.
- Colour a figure only when it crosses a threshold the screen explains: `tq-ok` for good, `tq-warn` for poor. Everything else is `tq-text`.
- Long tables scroll inside their plate; keep the header visible.
- Board data: LDRPID PID analysis on six ME7Logger logs from the example S4.
