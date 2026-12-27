# StatusDot

A steady dot and plain words: how MxT shows state in lists, bars and write bands, and the smaller dot that marks a section or step with work in it.

**You provide** the state and the words. The words carry the meaning; the dot only helps scanning.

- `is-ok` (`tq-ok`): on the car, matches, checksums OK, good pull. `is-warn` (`tq-warn`): left out, still adapting, too short, a limit this write runs into. `is-bad` (`tq-bad`): no match, checksums not updated. `is-signal` (`mxt-signal`): recording. `is-info` (`tq-info`) for neutral notes.
- Words in `tq-text-2`, sentence case, no full stop, two to six words: "On the car", "R319 left out", "Load axis ends at 200 %".
- `is-small` (13px) beside a control or inside a write band. A note can end with one link to the step that settles it: "Load axis ends at 200 % · Open Range".
- The dot never pulses or blinks, recording included: the timer counting up shows it's live.
- **State dot** (`mx-state`, `size-state-dot`) on a sidebar section and a step tab, with no words: `is-ready` (`tq-warn`) when the step has something to write from the logs or from what's on the car; `is-done` (`tq-ok`) once that is in the open draft. No dot means nothing to do. It is the only mark a tab or section gets.
- Compose: `StatusDot` with `StatusKind` (`ui/components/tq/StatusDot.kt`).
