# DraftBar

The 32px strip above every screen of a car: which revision you are looking at, what state it is in, and which definition reads it.

**You provide** the revision, its state, what it was built from (or its version and file), the draft's change count, the definition in use, the checksum status where MxT updates checksums, and the one action the state allows.

- It reads left to right: the revision in mono bold, its state in small caps, then details in `type-body-small`.
  - **Draft**: "R6 DRAFT from R5", state in `tq-amber`; then "3 changes" with a chevron (opens the ChangeList); at the right "Finish R6" (`is-xs` primary).
  - **On the car**: "R5 ON THE CAR v1.4 · 2018-Audi-RS3-R5.bin", state in `tq-ok`. No action: the first write on any step opens the draft.
  - **Finished**, not on the car yet: "R6 FINISHED v1.5 · 2018-Audi-RS3-R6.bin", state in `tq-text-3`.
- After a separator: the definition file with a chevron. It opens the car's definitions to switch between them.
- At the right, where MxT updates checksums itself (ME7): a StatusDot, "Checksums OK", or in `tq-bad` "Checksums not updated". Other families show nothing here; finishing says what to do before flashing (Dialog).
- `tq-nav` ground with a `tq-line` under it, `size-bar` high. No fill and no border in the draft's colour: the state word is the only colour in the bar.
- It never wraps. File names shorten with an ellipsis first.
- There is no "Create draft", "Continue" or "Mark flashed" here. Writing opens the draft; a finished revision is on the car once it has logs.
- Every write on the screen goes to the draft this bar names, so write buttons name it too: "Write KFLDRL to R6".
- On the Logger the LogTarget line follows it.
- Compose: `DraftBanner` (`ui/components/DraftBanner.kt`); its look is chosen in `DraftBannerStyle.kt`, where `BAR_ACTION_HEIGHT` is `size-button-xs`.
