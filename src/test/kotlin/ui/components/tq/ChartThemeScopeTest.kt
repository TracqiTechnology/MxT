package ui.components.tq

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import ui.components.ChartSeries
import ui.components.LineChart
import ui.theme.TqDarkColors
import ui.theme.TqTheme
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
        val dark = fingerprint(renderChart(themed = true))
        val light = fingerprint(renderChart(darkTheme = false, themed = true))
        val unthemedAfterLight = fingerprint(renderChart(themed = false))

        assertNotEquals(dark, light, "the light chart must differ, or this test cannot see a leak")
        assertEquals(dark, unthemedAfterLight, "an unthemed chart rendered after a light scene must still be dark")
    }

    @Test
    fun `default chart keeps the existing baseline geometry without overlays`() {
        val image = renderFrame(400, 240) {
            LineChart(listOf(ChartSeries("Candidate", listOf(0.0 to 0.0, 100.0 to 0.0), TqTheme.colors.amber)))
        }
        // For the original 240 dp untitled plot: 8 dp top, 22 dp bottom, and the flat trace centered on Y.
        assertEquals(TqDarkColors.amber.toArgb(), image.argb(215, 112))
        assertEquals(TqDarkColors.plate2.toArgb(), image.argb(215, 118))
    }
}
