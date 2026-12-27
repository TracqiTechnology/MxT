package ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ui.components.tq.TqNavDefaults
import ui.theme.MxtDimens
import ui.theme.TqDarkColors
import ui.theme.TqLightColors
import ui.theme.tqTypography
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MapTableTokenTest {
    @Test
    fun `MxT typography rail and cell dimensions use the handoff sizes`() {
        val type = tqTypography()
        assertEquals(22.sp, type.titleLarge.fontSize)
        assertEquals(18.sp, type.titleMedium.fontSize)
        assertEquals(13.sp, type.bodySmall.fontSize)
        assertEquals(11.5.sp, type.dataSmall.fontSize)
        assertEquals(248.dp, TqNavDefaults.Width)
        assertEquals(26.dp, MxtDimens.sizeCellH)
        assertEquals(44.dp, MxtDimens.sizeCellW)
        assertEquals(70.dp, mapTableHeight(2))
        assertEquals(434.dp, mapTableHeight(16), "sixteen complete rows fit")
        assertEquals(434.dp, mapTableHeight(40), "taller tables scroll after the visible rows")
    }

    @Test
    fun `light text and new control edges and chart marks meet their contrast targets`() {
        val light = TqLightColors
        assertContrast(4.5, light.textFaint, light.plate1, "light placeholder")
        assertContrast(3.0, light.badEdge, light.plate1, "light error outline")
        assertContrast(3.0, light.signalEdge, light.plate1, "light signal outline")
        assertContrast(3.0, light.dropEdge, light.plate1, "light drop outline")
        assertContrast(3.0, light.chartCurrent, light.plate1, "light current series")
        assertContrast(3.0, TqDarkColors.chartCurrent, TqDarkColors.plate1, "dark current series")
    }

    @Test
    fun `map data and typed text over an amber warning stay readable in both themes`() {
        for (colors in listOf(TqDarkColors, TqLightColors)) {
            val low = tqHeatFill(0.0, 0.0, 100.0, colors)
            val high = tqHeatFill(100.0, 0.0, 100.0, colors)
            assertContrast(4.5, colors.text, high, "map data, dark=${colors.isDark}")
            assertContrast(4.5, colors.primaryText, low, "typed text, dark=${colors.isDark}")
            assertContrast(
                4.5, colors.primaryText, colors.amber.copy(alpha = 0.25f).compositeOver(low),
                "typed text on over-limit fill, dark=${colors.isDark}",
            )
        }
    }

    private fun assertContrast(minimum: Double, foreground: Color, background: Color, role: String) {
        val fg = foreground.compositeOver(background).luminance()
        val bg = background.luminance()
        val ratio = (maxOf(fg, bg) + 0.05) / (minOf(fg, bg) + 0.05)
        assertTrue(ratio >= minimum, "$role needs $minimum:1 contrast, got $ratio")
    }
}
