# ChannelPicker

Adds and removes Plotter channels: a picker for one axis of one pane, and the Channels list in the bar that places a channel anywhere.

**You provide** the log's channels by category (symbol, plain name, unit, a sparkline of the open pull, where each already is), and for the pane picker the pane and axis being edited.

- **Pane picker**: an `is-signal` plate with `shadow-popover`, opened by a pane's + and placed beside that axis so it never covers the pane it edits. Title "Pane 3 · right axis", under it "6 on this axis · showing 19 of 92"; "Clear axis" and "Done" at the right.
- A filter field ("Symbol, name, unit or category"), then two columns: the categories with their counts (All channels, On this axis, Dyno & calculated, Boost & pressure, …; the open one `mxt-signal-fill`) and the channels of the open category.
- **A channel row**: checkbox, the symbol in mono semibold over its plain name, a sparkline, the unit. A family (dwkrz_1–6) is one row that ticks all its members, which are listed under it, indented. "All" and "None" act on the open category.
- Ticking applies at once. A channel already placed elsewhere says where ("P3 · left").
- **Channels** (the Picker "Channels 14 of 110" in the Plotter bar): the same rows for the whole chart, under a filter that is focused when it opens. Matches are highlighted (`mxt-hit-fill`) in the symbol and in the name. At the right of each row: its unit and where the channel is ("On P2 · left") or would go ("→ P1 · right").
- Beside the list, "Add to": "Auto, by unit" (the default: the pane that already holds that unit), each pane's left and right slot labelled with what it holds, and "+ New pane". The slot the highlighted row would land in is outlined dashed.
- Keyboard first: ↑↓ moves, Enter adds or removes, Esc closes. The footer says so in mono `tq-text-3`.
- Channel names are the log's own symbols in mono (pvdks_w, zwout), each with a plain name beside it.
- Compose: `PaneChannelPickerOverlay`, `CommandBarChannelDropdown` and `AddToTargetMatrix` (`ui/screens/plotter/ChannelPickerControls.kt`).
