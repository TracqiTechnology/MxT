# Picker

A pill that shows the current choice and opens the list to change it.

**You provide** the current choice as text, and what it opens: a short list, or a Dialog when the choice needs more than a name.

- `mx-pick`: `size-button-sm` high, mono 12.5px, `mxt-control-edge` outline on `mxt-quiet-fill`, a chevron in `tq-text-3`.
- The label is the value itself: "Stock 62 mm", "3 bar", "Map switches 0, 2". Never "Select…". A count can follow in `small`: "Channels 14 of 110".
- Used where the answers are a fixed set: a FieldList row (MAF housing, Pressure sensors, Customer), the MapSwitchPicker, the Plotter's Channels and dyno readout.
- In the revision bar the same control is drawn without the pill (`mx-bar-pick`): the definition file and the draft's change count.
- Two or three answers that fit in a row are a SegmentedToggle instead.
- A few of a few is a row of pills that toggle, under a kicker: "Applies to" before 1 to 9. Each is an `mx-subtab` with `aria-pressed`, filled when it is in. All are in as opened.
- A picker sits on the table it drives: the Map switch pills are directly above the one table they change, not at the top of the page.
- A map picked from the car (the Axis Rescaler's "From this car") opens a Dialog that lists the definition's maps, with search.
