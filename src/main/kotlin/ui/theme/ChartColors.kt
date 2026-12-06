package ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color

/**
 * The colours of the enclosing composition (the same set as [TqTheme.colors], dark when there is
 * no [MxTTheme]). Nothing is process-global: read these in a composable and capture the value
 * before drawing or passing it to a plain helper.
 */
object ActiveTq {
    val colors: TqColors
        @Composable @ReadOnlyComposable get() = LocalTqColors.current
}

// Chart palette (design-system.md chart-1 ... chart-10). The old Material-red/green/... names keep
// their meaning by hue: orange to chart-1 (amber), green to chart-2 (lime), blue to chart-3,
// red to chart-5 (coral), magenta to chart-6, cyan to chart-8.
val ChartOrange: Color
    @Composable @ReadOnlyComposable get() = ActiveTq.colors.chart[0]
val ChartGreen: Color
    @Composable @ReadOnlyComposable get() = ActiveTq.colors.chart[1]
val ChartBlue: Color
    @Composable @ReadOnlyComposable get() = ActiveTq.colors.chart[2]
val ChartRed: Color
    @Composable @ReadOnlyComposable get() = ActiveTq.colors.chart[4]
val ChartMagenta: Color
    @Composable @ReadOnlyComposable get() = ActiveTq.colors.chart[5]
val ChartCyan: Color
    @Composable @ReadOnlyComposable get() = ActiveTq.colors.chart[7]

/** chart-grid: chart gridlines. */
val GridColor: Color
    @Composable @ReadOnlyComposable get() = ActiveTq.colors.chartGrid

/** The reference ("actual"/original) series line: accent violet #A98BFF. */
val Primary: Color
    @Composable @ReadOnlyComposable get() = ActiveTq.colors.violet

// The same series colours as plain properties of a captured [TqColors] (`val tq = TqTheme.colors`),
// for `remember {}` blocks, `DrawScope` lambdas and helpers that cannot call a composable getter.
val TqColors.chartOrange: Color get() = chart[0]
val TqColors.chartGreen: Color get() = chart[1]
val TqColors.chartBlue: Color get() = chart[2]
val TqColors.chartRed: Color get() = chart[4]
val TqColors.chartMagenta: Color get() = chart[5]
val TqColors.chartCyan: Color get() = chart[7]
