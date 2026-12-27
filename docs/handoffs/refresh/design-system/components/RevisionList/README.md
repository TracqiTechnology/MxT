# RevisionList

A car's history: each revision with what it was built from, the logs taken on it, and which one is on the car.

**You provide** the revisions newest first: number, version, the revision it was built from and the steps written to it, its log count, and which one is on the car.

- A RowList in a plate: numeral (`mx-rev-n`, display 18px) · Binary (the version over "From R4 · Fuel Trim, Boost Control") · Logs · state.
- The open draft is the first row: `mxt-draft-fill`, numeral in `tq-amber`, "v1.5 · Draft". It has no logs and can't take any.
- The revision on the car has its numeral in `tq-ok` and a StatusDot "On the car". Other numerals are `tq-text-2`.
- "6 logs +" opens that revision's logs and takes new ones, imported or recorded. Logs given to the newest finished revision put it on the car; nothing is marked flashed by hand.
- Every finished row offers "New draft" on hover or focus, to start again from that revision. There is one draft at a time.
- "Import BIN" (`is-xs`) in the title row adds a revision from a file.
- Above the plate: the car's name (`type-page-title`), "Marco Ruiz · MED17.1.62 · DAZA" in mono `tq-text-2`. No button sits beside them: "Finish R6" is in the revision bar, and each row imports its own logs.
- No progress strips and no loop diagram: the list is the story.
