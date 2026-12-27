# LoggerPanel

The Logger's Live Data view: connection state, the timer while recording, and the handful of values worth watching.

**You provide** the state (Connected, Recording, Saved to R5), the elapsed time and rows, six live values with what was asked where it applies, and the one action for the state.

- The Logger's tabs are Connection · Variables · Live Data · Chart, under the LogTarget line. Connection is two FieldLists (Connection, Recording). Variables is a RowList with a "Read by" column and the buttons "This car's steps" and "All": by default it logs exactly what this car's steps read.
- Live Data is an `is-signal` plate. Header: StatusDot (`is-ok` connected, `is-signal` recording, `is-ok` saved), the state in `type-plate-title`, the timer in mono, rows in `tq-text-2`, then the action: "Start logging", then "Stop and save to R5".
- Readouts: a kicker, the value in `type-readout` with its unit in `tq-text-3`, and a line under it ("asked 2,700"). A value to worry about gets a `tq-warn` dot ("5 of 6 cylinders" on knock retard).
- Not connected: an EmptyState ("Not connected" · "Connect").
- Nothing pulses. The timer counting is what says it's live.
