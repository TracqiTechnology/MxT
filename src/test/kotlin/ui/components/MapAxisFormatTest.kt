package ui.components

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import kotlin.test.Test
import kotlin.test.assertEquals
import support.runComposeUiTest

/** #187: axis values keep their zero integer part (0.00, 0.50), the pattern used to drop it (.00, .50). */
@OptIn(ExperimentalTestApi::class)
class MapAxisFormatTest {

    @Test
    fun `cells show a zero integer part`() = runComposeUiTest {
        setContent { MapAxis(data = arrayOf(arrayOf(0.0, 0.5, 100.0, -0.5))) }
        val shown = (0..3).map { c ->
            onNodeWithTag("axis_cell_0_$c", useUnmergedTree = true)
                .onChildren().fetchSemanticsNodes().first().config[SemanticsProperties.Text].joinToString("") { it.text }
        }
        assertEquals(listOf("0.00", "0.50", "100.00", "-0.50"), shown)
    }

    @Test
    fun `copying a zero cell puts 0 point 00 on the clipboard`() = runComposeUiTest {
        var copied: String? = null
        val clipboard = object : ClipboardManager {
            override fun setText(annotatedString: AnnotatedString) { copied = annotatedString.text }
            override fun getText(): AnnotatedString? = null
        }
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                MapAxis(data = arrayOf(arrayOf(0.0, 0.5, 100.0)))
            }
        }
        onNodeWithTag("axis_cell_0_0").performClick()
        waitForIdle()
        onNodeWithTag("axis_root").performKeyInput { keyDown(Key.CtrlLeft); pressKey(Key.C); keyUp(Key.CtrlLeft) }
        waitForIdle()
        assertEquals("0.00", copied)
    }
}
