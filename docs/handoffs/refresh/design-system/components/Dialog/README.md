# Dialog

A plate over a veil for one decision or one list: which logs, which map switches, finish a revision, add a car.

**You provide** a title, an optional count, the rows, and one or two actions.

- `mx-scrim` (`mxt-scrim`) with a centred plate `size-dialog` wide, padded 26px by `space-7`. The title is display 24px; a count sits on its line in mono `tq-text-3` ("57 of 66", "from R5").
- Rows are `size-row-md` with `mxt-row-line` above each. A long list scrolls inside the dialog; the title and actions stay put.
- Row kinds:
  - **check**: checkbox, a mono name, details, a StatusDot note, a figure at the end. For many of many (LogPicker, MapSwitchPicker). Ticking applies at once.
  - **pick**: the whole row is a button (hover `mxt-signal-tint`) and choosing closes the dialog. For one of many: a definition, a customer.
  - **plain**: a label 150px wide in `tq-text-2`, then the fact in mono. For what the user should know before agreeing: "Checksums · Not updated for this image".
  - **field**: label, a small input, its unit. New car: Name, Injectors.
  - **choice**: label, then an `is-small` SegmentedToggle.
- Actions sit bottom right as small buttons, the primary last. "Done" for lists that apply as you tick; the verb for the rest ("Finish R3", "Create"). "Cancel" only when the primary would change something.
- A dialog never explains. What needs saying is a plain row: "Before flashing · Run ME7Sum on 2002-Audi-allroad-R3.bin".
- Esc and a click on the veil close it without choosing.
