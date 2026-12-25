package ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** Token values are typed in from design-system.md, not read from the theme code. */
@OptIn(ExperimentalTestApi::class)
class TqThemeTest {

    private class Seen(val tq: TqColors, val scheme: androidx.compose.material3.ColorScheme)

    private fun seen(darkTheme: Boolean?): Seen {
        var out: Seen? = null
        runComposeUiTest {
            setContent {
                val probe: @Composable () -> Unit = { out = Seen(TqTheme.colors, MaterialTheme.colorScheme); Text("probe") }
                if (darkTheme == null) probe() else MxTTheme(darkTheme = darkTheme, content = probe)
            }
        }
        return out!!
    }

    private fun hex(c: Color): Long = (c.copy(alpha = 1f).value shr 32).toLong() and 0xFFFFFF

    @Test
    fun `dark theme carries the dark tokens`() {
        val s = seen(true)
        assertEquals(0x09090BL, hex(s.scheme.background))
        assertEquals(0xB8F516L, hex(s.scheme.tertiary))
        assertEquals(0xEF6157L, hex(s.scheme.error))
        assertEquals(0xF9B925L, hex(s.scheme.primary))
        assertEquals(0x0E0B18L, hex(s.tq.plate1))
        assertEquals(0x08060EL, hex(s.tq.plate2))
        assertEquals(0x0C0A14L, hex(s.tq.nav))
        assertEquals(0xF7F3FFL, hex(s.tq.text))
        assertEquals(0xB4ADC6L, hex(s.tq.text2))
        assertEquals(0x8C85A0L, hex(s.tq.text3))
        assertEquals(0xA98BFFL, hex(s.tq.violet))
        assertEquals(0.08f, s.tq.line.alpha, 0.005f)
        assertEquals(0.018f, s.tq.grid.alpha, 0.005f)
        assertEquals(0.2f, s.tq.glow.alpha, 0.005f)
        assertEquals(
            listOf(0xF9B925L, 0xB8F516L, 0x52A8FFL, 0x4FF0C1L, 0xEF6157L, 0xC46BFFL, 0xFF7AB6L, 0x22D3EEL, 0xFFE14DL, 0x6C8CFFL),
            s.tq.chart.map(::hex),
        )
        assertEquals(0xF9B925L, hex(s.tq.primaryText))
        assertEquals(0xFFE08AL, hex(s.tq.primaryTextHover))
        assertEquals(0xF9B925L, hex(s.tq.primaryEdge))
        assertEquals(0.72f, s.tq.primaryEdge.alpha, 0.005f)
        assertEquals(0.10f, s.tq.primaryHover.alpha, 0.005f)
        assertEquals(0.18f, s.tq.primaryPressed.alpha, 0.005f)
        assertEquals(0.28f, s.tq.controlEdgeHover.alpha, 0.005f)
        assertEquals(0.05f, s.tq.controlHover.alpha, 0.005f)
        assertEquals(0.09f, s.tq.controlPressed.alpha, 0.005f)
        assertEquals(0.025f, s.tq.quietFill.alpha, 0.005f)
        assertEquals(0x110E1CL, hex(s.tq.band1))
        assertEquals(0x0A0811L, hex(s.tq.band2))
        assertEquals(0.13f, s.tq.bandEdge.alpha, 0.005f)
        assertEquals(0x09090BL, hex(s.tq.bandShadow))
        assertEquals(0.78f, s.tq.bandShadow.alpha, 0.005f)
        assertEquals(0xF9B925L, hex(s.tq.cellChanged))
    }

    @Test
    fun `light theme carries the light tokens`() {
        val s = seen(false)
        assertEquals(0xF3F2F7L, hex(s.scheme.background))
        assertEquals(0x237A00L, hex(s.tq.ok))
        assertEquals(0xA92A1FL, hex(s.tq.bad))
        assertEquals(0xC9372CL, hex(s.tq.coral))
        assertEquals(0xE8A80EL, hex(s.tq.amber))
        assertEquals(0xFFFFFFL, hex(s.tq.plate1))
        assertEquals(0xFAF9FCL, hex(s.tq.plate2))
        assertEquals(0x15121DL, hex(s.tq.text))
        assertEquals(0.1f, s.tq.line.alpha, 0.005f)
        assertEquals(0.035f, s.tq.grid.alpha, 0.005f)
        assertEquals(0.07f, s.tq.glow.alpha, 0.005f)
        assertEquals(0xC98A00L, hex(s.tq.chart[0]))
        assertEquals(
            listOf(0xC98A00L, 0x3DAA00L, 0x1565C8L, 0x0E8C6BL, 0xC9372CL, 0x8A3FD1L, 0xC2306FL, 0x0E8FA8L, 0xA07800L, 0x3F5FD6L),
            s.tq.chart.map(::hex),
        )
        assertEquals(0x7A5000L, hex(s.tq.primaryText))
        assertEquals(0x5C3C00L, hex(s.tq.primaryTextHover))
        assertEquals(0x9E6800L, hex(s.tq.primaryEdge))
        assertEquals(0.75f, s.tq.primaryEdge.alpha, 0.005f)
        assertEquals(0.12f, s.tq.primaryHover.alpha, 0.005f)
        assertEquals(0.20f, s.tq.primaryPressed.alpha, 0.005f)
        assertEquals(0.36f, s.tq.controlEdgeHover.alpha, 0.005f)
        assertEquals(0.05f, s.tq.controlHover.alpha, 0.005f)
        assertEquals(0.09f, s.tq.controlPressed.alpha, 0.005f)
        assertEquals(0.03f, s.tq.quietFill.alpha, 0.005f)
        assertEquals(0xFFFFFFL, hex(s.tq.band1))
        assertEquals(0xF7F5FBL, hex(s.tq.band2))
        assertEquals(0.16f, s.tq.bandEdge.alpha, 0.005f)
        assertEquals(0x15121DL, hex(s.tq.bandShadow))
        assertEquals(0.12f, s.tq.bandShadow.alpha, 0.005f)
        assertEquals(0xC98A00L, hex(s.tq.cellChanged))
    }

    @Test
    fun `the two themes are not interchangeable`() {
        val dark = seen(true)
        val light = seen(false)
        assertNotEquals(hex(dark.scheme.background), hex(light.scheme.background))
        assertNotEquals(hex(dark.tq.text), hex(light.tq.text))
        assertNotEquals(hex(dark.scheme.onSurface), hex(light.scheme.onSurface))
        assertEquals(true, dark.tq.isDark)
        assertEquals(false, light.tq.isDark)
    }

    @Test
    fun `without a theme wrapper the dark tokens apply`() {
        val bare = seen(null)
        assertEquals(0x0E0B18L, hex(bare.tq.plate1))
        assertEquals(0x09090BL, hex(bare.tq.bg))
        assertEquals(true, bare.tq.isDark)
    }

    @Test
    fun `the app default is dark`() {
        // Every call site uses MxTTheme { } with no argument; the app stays dark.
        var isDark: Boolean? = null
        runComposeUiTest {
            setContent { MxTTheme { isDark = TqTheme.colors.isDark; Text("x") } }
        }
        assertEquals(true, isDark)
    }
}
