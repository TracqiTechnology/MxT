# CarCard

A customer's cars on their home screen, grouped under ECU family headings.

**You provide** for each family its tier, and for each car its ECU and engine, its name, where it stands, and its log and revision counts.

- Family heading: a kicker. Cards wrap in a row, 240 to 360px wide, 14px apart.
- A card (`mx-card`): a kicker with the ECU and engine ("MED17.1.62 · DAZA"), the car's name in `type-title-medium`, one line of state in `tq-text-2`, and at the bottom the counts in mono `tq-text-3` ("30 logs · 5 revisions").
- The state line is where the car stands in the loop: "6 to write" (steps with something to write, the sidebar's `is-ready` dots counted), "Waiting for logs · R6", "Add a definition".
- The whole card is the link. Hover: a `mxt-signal-edge` border.
- Above the groups: the customer's name (`type-page-title`), "3 cars" in mono `tq-text-2`, and "New car" (small primary).
