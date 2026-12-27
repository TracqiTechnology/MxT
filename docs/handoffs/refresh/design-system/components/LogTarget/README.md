# LogTarget

One line at the top of the Logger saying which revision new logs are filed under.

**You provide** the revision the car is running, its version, and how many logs it has.

- Kicker "Logs go to", the revision in mono bold (`tq-ok` when it is on the car), then "v1.4 · On the car · 6 logs" in `tq-text-2`.
- Logs always go to a finished revision, never the draft. When a newer finished revision has no logs yet, it is the target ("R6 · v1.5 · 0 logs"): the first log filed under it puts it on the car.
- It is a line on the screen ground, not a plate, between the DraftBar and the Logger's tabs. There is nothing to choose here.
- Whether the ECU that answers is this car's ECU is shown where you connect: the Connection tab's "ECU" row, as a StatusDot.
