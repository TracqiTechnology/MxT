# PlotPane

One pane of the Plotter's chart: its header is the legend, the axis assignment, the live readout and the way to add a channel.

**You provide** the pane's channels for the left and the right axis, each with its colour, line pattern, unit and its value at the cursor, and the samples to draw.

- The chart is one plate: the knock rail once at the top, one to four panes sharing an x-axis (rpm for pulls and sets, time for a full log), and a footer with "+ Pane" and the x-axis labels. It takes most of the window's height.
- Above it, one bar: the saved views as tabs (Dyno · Boost · Fueling · Ignition; a view you changed gets a dot and "Reset"), the Channels Picker ("Channels 14 of 110"), the dyno readout Picker, and "Export".
- **Header** (`size-pane-head`): the pane's label ("P2"), the left-axis channels at the left, the right-axis channels at the right. Where a key sits says which axis its channel reads on.
- **A channel key**: a line sample, the name in mono semibold, the value at the cursor, the unit in `tq-text-3`: "Boost actual 18.9 psi". Hover shows a × to remove it. A family (dwkrz_1–6) is one key. Keys that don't fit collapse to "+N".
- **+** (a dashed pill) after the left keys and before the right keys opens the ChannelPicker for that axis. An empty right axis reads "+ Right axis".
- **Two y-axes are allowed here, and only here**: putting channels of different units over each other is what the Plotter is for. Left and right share a tick count so one grid serves both; an axis with a single channel tints its tick labels in that channel's colour.
- **Colour**: with one pull, a colour per channel from `chart-1` to `chart-10` in the order added. With two or more pulls, or sets, a colour per pull and a line pattern per channel (solid, dashed 6 4, dotted 1 4). Knock is always `mxt-chart-knock`. Text stays in the text colours.
- The cursor is a 1px line through every pane, a dot on each line, and the x value in a pill on the axis. The keys read out at the cursor.
- **Knock rail**: a 20px row of `mxt-chart-knock` ticks wherever any cylinder pulled timing, so knock is seen whatever the panes show.
- Sets draw each mean with a ±1σ band at 16 % of the set's colour.
- × at the right end of the header removes the pane.
- Compose: `LogPlotterScreen` and the panes built in `ui/screens/plotter/LogPlotterPaneBuilder.kt`; channel colours from `TqTheme.colors.chart`.
