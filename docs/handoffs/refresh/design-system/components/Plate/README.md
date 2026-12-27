# Plate

The chamfered card everything sits on: a gradient edge, cut top-left and bottom-right corners (`chamfer-plate`), no shadow.

**You provide** a title (`type-plate-title`) and content. Pad `space-5` by `space-6`; lists inside run to the padding with `mxt-row-line` between rows.

- Plates on a step screen sit side by side and wrap (`flex: 1 1 300px`), `space-5` apart: fields beside the chart or table they feed.
- `is-signal`: a violet edge for the one plate that is live right now (the Logger while it records) and for a popover over the screen (the ChannelPicker, with `shadow-popover`). At most one per screen; most screens have none.
- Don't nest plates. Don't put a plate behind a single line of text: a sentence can sit on the screen ground.
- The WriteBand is not a plate: it is square and sticks to the bottom.
- Compose: `Plate` with `PlateVariant.Normal` or `Highlighted` (`ui/components/tq/Plate.kt`); the shape is `ChamferShape` (`Shapes.kt`).
