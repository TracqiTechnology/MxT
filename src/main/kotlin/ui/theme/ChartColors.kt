package ui.theme

import androidx.compose.ui.graphics.Color

/**
 * The active theme's colours for code that has no composition to read [TqTheme] from: chart
 * series lists built in `remember {}` blocks and plain helpers, and `DrawScope` lambdas.
 * [MxTTheme] sets it as it composes; a theme change recomposes everything below the theme, but a
 * value remembered earlier keeps the colour it was built with, so these colours follow a
 * `darkTheme` change only for content composed after it.
 */
object ActiveTq {
    @Volatile
    var colors: TqColors = TqDarkColors
        internal set
}

// Chart palette (design-system.md chart-1 ... chart-10). The old Material-red/green/... names keep
// their meaning by hue: orange to chart-1 (amber), green to chart-2 (lime), blue to chart-3,
// red to chart-5 (coral), magenta to chart-6, cyan to chart-8.
val ChartOrange: Color get() = ActiveTq.colors.chart[0]
val ChartGreen: Color get() = ActiveTq.colors.chart[1]
val ChartBlue: Color get() = ActiveTq.colors.chart[2]
val ChartRed: Color get() = ActiveTq.colors.chart[4]
val ChartMagenta: Color get() = ActiveTq.colors.chart[5]
val ChartCyan: Color get() = ActiveTq.colors.chart[7]

/** chart-grid: chart gridlines. */
val GridColor: Color get() = ActiveTq.colors.chartGrid

/** The reference ("actual"/original) series line: accent violet #A98BFF. */
val Primary: Color get() = ActiveTq.colors.violet
