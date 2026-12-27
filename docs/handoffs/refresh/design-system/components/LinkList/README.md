# LinkList

How a log is tied to a car, a revision and a definition set, and how MxT knows.

**You provide** each link (Car, Revision, Definitions), what it points to, how MxT matched it ("VIN in the file matches"), and whether that's a match, an assumption or no match.

- Rows: kicker label, value in `type-row-title` with the how in `type-body-small` `tq-text-3`, and a 10px status mark at the end: `tq-ok` matched, `tq-warn` assumed, `tq-bad` no match (the value turns `tq-bad` too).
- When the revision doesn't match, put a Banner above with the fix ("Add file as R3").
- Under it, a "Used by" list in the same rows: which tools used this log and what they wrote.
