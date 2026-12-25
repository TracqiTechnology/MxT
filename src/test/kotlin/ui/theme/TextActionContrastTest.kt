package ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ui.components.tq.Frame
import ui.components.tq.TqLink
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqQuietLink
import ui.components.tq.renderFrame
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Text actions (Material `TextButton`, the "No" / "Write anyway" of the write
 * confirmation) draw in the theme's `primary`. WCAG AA asks 4.5:1 for that text on the dialog
 * surface in both themes; amber #E8A80E on a light surface is only about 2:1.
 */
class TextActionContrastTest {

    private fun luminance(argb: Int): Double {
        fun lin(c: Int): Double {
            val v = c / 255.0
            return if (v <= 0.03928) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * lin((argb shr 16) and 0xFF) + 0.7152 * lin((argb shr 8) and 0xFF) + 0.0722 * lin(argb and 0xFF)
    }

    private fun contrast(a: Int, b: Int): Double {
        val (hi, lo) = listOf(luminance(a), luminance(b)).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }

    /** The pixel in [x0, x1) x [y0, y1) that differs most from the background: the full-coverage text colour. */
    private fun strongest(frame: Frame, x0: Int, y0: Int, x1: Int, y1: Int): Pair<Int, Int> {
        val bg = frame.argb(1, 1)
        var best = bg
        var bestContrast = 1.0
        for (y in y0 until y1) for (x in x0 until x1) {
            val c = contrast(frame.argb(x, y), bg)
            if (c > bestContrast) { bestContrast = c; best = frame.argb(x, y) }
        }
        return best to bg
    }

    private fun assertReadable(
        darkTheme: Boolean,
        action: String,
        x0: Int = 12,
        y0: Int = 12,
        x1: Int = 200,
        y1: Int = 58,
        content: @androidx.compose.runtime.Composable () -> Unit,
    ) {
        val frame = renderFrame(260, 70, darkTheme = darkTheme) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(8.dp)) { content() }
        }
        // Inside the requested glyph region.
        val (text, bg) = strongest(frame, x0, y0, x1, y1)
        val ratio = contrast(text, bg)
        assertTrue(
            ratio >= 4.5,
            "$action contrast ${"%.2f".format(ratio)}:1 (text ${Integer.toHexString(text)} on ${Integer.toHexString(bg)}) is below 4.5:1",
        )
    }

    private fun textButton(darkTheme: Boolean) =
        assertReadable(darkTheme, "TextButton") { TextButton(onClick = {}) { Text("Write anyway") } }

    @Test
    fun `a text button is readable on the dark surface`() = textButton(darkTheme = true)

    @Test
    fun `a text button is readable on the light surface`() = textButton(darkTheme = false)

    @Test
    fun `outlined primary button label is readable on dark and light surfaces`() {
        // Scan strictly inside the pill interior (past the 8 dp container padding and 1 dp pill border)
        // so the contrast check measures the label glyphs, not the 1 dp outline.
        for (dark in listOf(true, false)) {
            assertReadable(dark, "TqPrimaryButton(dark=$dark)", x0 = 30, y0 = 18, x1 = 220, y1 = 46) {
                TqPrimaryButton("Write KRKTE", onClick = {})
            }
        }
    }

    @Test
    fun `links and quiet links are readable on dark and light surfaces`() {
        for (dark in listOf(true, false)) {
            assertReadable(dark, "TqLink(dark=$dark)") { TqLink("Change logs", onClick = {}) }
            assertReadable(dark, "TqQuietLink(dark=$dark)") { TqQuietLink("Rev. 323", onClick = {}, underline = true) }
        }
    }
}
