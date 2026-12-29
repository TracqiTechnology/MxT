package ui.components.tq

import androidx.compose.ui.graphics.toArgb
import ui.components.ChartBand
import ui.components.ChartBandPoint
import ui.components.ChartRegion
import ui.components.ChartSeries
import ui.components.LineChart
import ui.theme.TqDarkColors
import ui.theme.TqTheme
import kotlin.test.Test
import kotlin.test.assertTrue

class LineChartBandsTest {
    private val points = listOf(0.0 to 0.0, 100.0 to 0.0)

    @Test
    fun `the band expands the plotted range and stops at gaps`() {
        val image = renderFrame(400, 240) {
            val color = TqTheme.colors.mint
            val section = listOf(
                ChartBandPoint(0.0, -50.0, 50.0), ChartBandPoint(24.0, -50.0, 50.0),
                null, ChartBandPoint(76.0, -50.0, 50.0), ChartBandPoint(100.0, -50.0, 50.0)
            )
            LineChart(
                listOf(
                    ChartSeries("Candidate", points, TqTheme.colors.amber),
                    ChartSeries("Base", listOf(0.0 to 20.0, 100.0 to 20.0), TqTheme.colors.blue),
                ),
                bands = listOf(ChartBand("±50", color, section)),
                regions = listOf(ChartRegion("Beyond the logs", TqTheme.colors.violetFill, 72.0, 100.0))
            )
        }
        val fill = TqDarkColors.mint.toArgb()
        val candidate = (24..225).first { image.argb(103, it) == TqDarkColors.amber.toArgb() }
        val base = (24..225).first { image.argb(103, it) == TqDarkColors.blue.toArgb() }
        assertTrue(candidate - base in 24..48, "20 units should span about one fifth of the plot with a ±50 band")
        val bandPixels = (0 until 240).filter { image.argb(103, it) == fill }
        assertTrue(bandPixels.size > 120, "both halves of the 100-unit band must be visible")
        assertTrue(bandPixels.first() > 20 && bandPixels.last() < 220, "the region must fit inside the plot")
        assertTrue((35..205).none { image.argb(216, it) == fill }, "the series gap must stay clear")
    }
}
