# Button

Pill-shaped actions in mono caps, all outlined: primary (amber outline and label), secondary, and two smaller sizes for dialogs, plates and the revision bar.

**You provide** a label that starts with a verb and, when it writes, says how much and where: "Write 12 tables to R6", "Write KRKTE to R3", "Finish R6", "Import BIN".

- **Primary** (`is-primary`): `mxt-primary-edge` outline, `tq-amber` label, no fill and no glow. Hover fills it with `mxt-primary-hover`. It is the next thing to do: the write band's "Write…", "Finish R6" in the revision bar, "Done" or "Create" in a dialog. One per region (the write band, the revision bar, a dialog), never two side by side.
- **Secondary**: `mxt-control-edge` outline, `tq-text` label. Everything else: "Import BIN", "Cancel", and a write that is always there while nothing on its page has changed.
- **Sizes**: `size-button` (48px) in the write band and beside a page title; `is-small` (`size-button-sm`, 38px) in dialogs, empty states and the Plotter bar; `is-xs` (`size-button-xs`, 28px) in the revision bar and a plate's title row.
- Buttons are pills (`radius-pill`). Plates, chips and tags are cut; controls never are.
- Disabled is 45 % opacity. Hide an action that can't apply rather than disabling it.
- Compose: `TqPrimaryButton` and `TqOutlineButton` in `ui/components/tq/Buttons.kt`. The primary there is still a filled amber pill with a glow; this is the look it changes to. The 28dp size is `BAR_ACTION_HEIGHT` in `ui/components/DraftBannerStyle.kt`.
