package ui.components.tq

import androidx.compose.ui.graphics.Color
import ui.components.ChartSeries
import ui.components.LineChart
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * A chart's axis and grid colours belong to the composition that draws it, not to the process: a
 * light scene that has come and gone must not change how a chart without [ui.theme.MxTTheme]
 * (most existing tests) renders. design-system.md: unthemed components are dark.
 */
class ChartThemeScopeTest {

    private val series = listOf(
        ChartSeries("A", listOf(0.0 to 0.0, 1.0 to 1.0, 2.0 to 4.0), Color(0xFFF9B925)),
    )

    private fun renderChart(darkTheme: Boolean = true, themed: Boolean) =
        renderFrame(400, 240, darkTheme = darkTheme, themed = themed) { LineChart(series, title = "T") }

    /** The pixels along the chart's left border (x = 60 dp margin) and a gridline row, as one list. */
    private fun fingerprint(frame: Frame): List<Int> =
        (60..62).flatMap { x -> (60..200 step 20).map { y -> frame.argb(x, y) } }

    @Test
    fun `an unthemed chart keeps its dark axis and grid colours after a light scene has closed`() {
        val before = fingerprint(renderChart(themed = false))
        val light = fingerprint(renderChart(darkTheme = false, themed = true))
        val after = fingerprint(renderChart(themed = false))

        assertNotEquals(before, light, "the light chart must differ, or this test cannot see a leak")
        assertEquals(before, after, "an unthemed chart rendered after a light scene must still be dark")
    }

    @Test
    fun `an unthemed chart draws the same as an explicitly dark one`() {
        renderChart(darkTheme = false, themed = true)
        assertEquals(
            fingerprint(renderChart(darkTheme = true, themed = true)),
            fingerprint(renderChart(themed = false)),
        )
    }
}
