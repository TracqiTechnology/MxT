package ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.AnnotatedString
import ui.theme.MxTTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How a breakpoint row is entered, walked and left without a mouse, and after one. */
@OptIn(ExperimentalTestApi::class)
class MapAxisKeyboardTest {

    private val written = mutableListOf<List<Double>>()

    private val clipboard = object : ClipboardManager {
        var held: AnnotatedString? = AnnotatedString("15")
        override fun getText() = held
        override fun setText(annotatedString: AnnotatedString) {
            held = annotatedString
        }
    }

    /** A field, an editable row, a read-only row and a field. */
    private fun rows(test: ComposeUiTest.() -> Unit) = runComposeUiTest {
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                MxTTheme {
                    Column {
                        BasicTextField("a", {}, Modifier.testTag("before"), singleLine = true)
                        MapAxis(
                            data = arrayOf(arrayOf(10.0, 20.0, 30.0)),
                            editable = true,
                            onDataChanged = { written += it[0].toList() },
                            testTagPrefix = "edit",
                        )
                        MapAxis(
                            data = arrayOf(arrayOf(40.0, 50.0, 60.0)),
                            editable = false,
                            onDataChanged = { written += it[0].toList() },
                            testTagPrefix = "read",
                        )
                        BasicTextField("b", {}, Modifier.testTag("after"), singleLine = true)
                    }
                }
            }
        }
        test()
    }

    /** Which of the four has the focus, itself or through something in it. */
    private fun ComposeUiTest.focus(): String? {
        val places = setOf("before", "edit_root", "read_root", "after")
        return onAllNodes(isFocused()).fetchSemanticsNodes().firstNotNullOfOrNull { node ->
            generateSequence(node) { it.parent }
                .mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
                .firstOrNull { it in places }
        }
    }

    private fun ComposeUiTest.press(key: Key) {
        onAllNodes(isFocused()).onFirst().performKeyInput { pressKey(key) }
        waitForIdle()
    }

    private fun ComposeUiTest.shiftTab() {
        onAllNodes(isFocused()).onFirst().performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) } }
        waitForIdle()
    }

    private fun ComposeUiTest.enter(tag: String) {
        onNodeWithTag(tag).performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.marked(prefix: String): List<Int> = (0..2).filter { col ->
        onNodeWithTag("${prefix}_cell_0_$col").fetchSemanticsNode()
            .config.getOrNull(SemanticsProperties.Selected) == true
    }

    private val editor = hasSetTextAction() and hasAnyAncestor(hasTestTag("edit_root"))

    @Test
    fun `Tab goes into each row and on to the next, and Shift+Tab back`() = rows {
        enter("before")
        val forward = List(3) { press(Key.Tab); focus() }
        assertEquals(listOf<String?>("edit_root", "read_root", "after"), forward)
        val back = List(3) { shiftTab(); focus() }
        assertEquals(listOf<String?>("read_root", "edit_root", "before"), back)
    }

    @Test
    fun `Tab from an open editor writes what was typed and leaves the row`() = rows {
        enter("before")
        press(Key.Tab)
        press(Key.Enter)
        onNode(editor).performTextReplacement("15")
        press(Key.Tab)
        mainClock.advanceTimeBy(300)
        waitForIdle()

        assertEquals(listOf(listOf(15.0, 20.0, 30.0)), written)
        assertEquals("read_root", focus())
        onAllNodes(editor).assertCountEquals(0)
    }

    @Test
    fun `Shift+Tab from an open editor writes what was typed and goes back`() = rows {
        enter("before")
        press(Key.Tab)
        press(Key.DirectionRight)
        press(Key.Enter)
        onNode(editor).performTextReplacement("25")
        shiftTab()
        mainClock.advanceTimeBy(300)
        waitForIdle()

        assertEquals(listOf(listOf(10.0, 25.0, 30.0)), written)
        assertEquals("before", focus())
    }

    @Test
    fun `after a click Tab walks the cells and leaves past the last one`() = rows {
        enter("edit_cell_0_0")
        assertEquals("edit_root", focus())
        press(Key.Tab)
        assertEquals("edit_root" to listOf(1), focus() to marked("edit"))
        press(Key.Tab)
        assertEquals("edit_root" to listOf(2), focus() to marked("edit"))
        press(Key.Tab)
        assertEquals("read_root", focus())
    }

    @Test
    fun `after a click Shift+Tab leaves the row`() = rows {
        enter("edit_cell_0_1")
        shiftTab()
        assertEquals("before", focus())
    }

    @Test
    fun `a clicked row that was left is walked no more when the keyboard comes back`() = rows {
        enter("edit_cell_0_0")
        enter("after")
        shiftTab()
        shiftTab()
        assertEquals("edit_root", focus())
        press(Key.Tab)
        assertEquals("read_root", focus())
    }

    @Test
    fun `a read-only row does not open or take a paste by keyboard`() = rows {
        enter("after")
        shiftTab()
        assertEquals("read_root", focus())
        press(Key.Enter)
        press(Key.Spacebar)
        onAllNodes(hasSetTextAction() and hasAnyAncestor(hasTestTag("read_root"))).assertCountEquals(0)
        onNodeWithTag("read_root").performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.V) } }
        mainClock.advanceTimeBy(300)
        waitForIdle()

        assertTrue(written.isEmpty(), "written: $written")
        onNodeWithTag("read_cell_0_0").assertExists()
        press(Key.Tab)
        assertEquals("after", focus())
    }
}
