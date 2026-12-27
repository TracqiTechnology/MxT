# CalibrationTabs

The steps of the open section as a tab row, and the views of the open step as pills under it.

**You provide** the section's steps for the car's family in the order they are done, each step's tier and state, the selected step, its views, and the selected view.

- **Steps**: `type-nav`, `tq-text-2`, `size-tab` tall. The selected step is `tq-text` with a 2px `mxt-signal` underline. The selected tab is the screen's title: no heading follows it.
- Steps are named for what they do, in plain words: Injectors, MAF, Lambda Target, PFI Share, Fuel Trim, MAP Sensor, Pressure Sensors, VE Model, Alpha-N, Displacement, Boost Request, Throttle Handoff, Boost Control, Intake Temp, Rev Limit, Idle, Speed Limit, Wheels & Gears, Traction. Map names belong to the views.
- After the name, a state dot (StatusDot): `is-ready` when the step has something to write, `is-done` once it is in the draft. No counts, no progress.
- A section with a single step (Torque & Timing) has no tab row, only views: Maps, Pedal, Knock, and KFZW on MED17.
- **Views**: pills (`mx-subtab`, 36px, selected `mxt-signal-fill`) named for the map or the look: "KFLDRL", "KFLDIMX", "Proposed", "In R5", "Change", "Samples". All views of a step share its one write. A thin separator sets apart views that only show, and write nothing or something of their own ("PID gains", "Faults", "Logs").
- A row of choices can take a kicker: "Map switch" before 0 to 9, "Sensor" before Stock · 2.5 bar · 3.0 bar · 4.0 bar.
- The right end of the views row is the LogPicker chip, on every step that reads logs.
- The tab row scrolls sideways when the window is narrow; views wrap.
- Compose: `TqTabStrip` and `TqTab` (`ui/components/tq/Tabs.kt`); views are `TqSegmented`.
