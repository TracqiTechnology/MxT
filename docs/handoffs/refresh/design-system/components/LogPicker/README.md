# LogPicker

Which logs a step is reading: a quiet line at the right of the views row, and the dialog it opens.

**You provide** the logs grouped by revision (on MED17 also by fuel and map switch), which groups the step reads by default, and why any are left out.

- The line: "6 logs from R5" with a chevron, in `type-body` `tq-text-2`; "57 logs · 8 revisions" when the step pools revisions. It can say what the logs amount to for this step: "6 logs from R5 · 596 WOT rows".
- Beside it, a `tq-warn` StatusDot note names what was left out, in two or three words: "R319 left out", "2 still adapting".
- The defaults are chosen so it rarely needs opening:
  - A step reads the logs of the revision on the car.
  - Boost Control pools every revision, since each ran a different wastegate duty, and leaves out a revision whose boost disagrees with the rest.
  - Logs taken straight after a flash, while the ECU is still adapting, are left out of fuel corrections.
  - On MED17, logs are grouped by fuel and map switch ("E10 · map switches 0, 2"), and a step reads only the groups it can use together.
- The dialog (Dialog, check rows), newest first: revision, what the group is ("v3.2.2", "E70 · map switch 2", "first drive"), a status note ("On the car", "Boost differs", "Still adapting"), the log count. Ticking applies at once and the title counts "57 of 66".
- "Import logs into R5…" is the dialog's secondary action: new logs go to the revision on the car.
- A step with no usable logs shows an EmptyState, not an empty chart.
