package ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.test.assertIsSelected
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
import androidx.compose.ui.unit.dp
import domain.math.map.Map3d
import ui.theme.MxTTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Keyboard entry, editing and exit for editable and read-only maps. */
@OptIn(ExperimentalTestApi::class)
class MapTableKeyboardTest {

    private val written = mutableListOf<List<Double>>()

    private val clipboard = object : ClipboardManager {
        var held: AnnotatedString? = AnnotatedString("15")
        override fun getText() = held
        override fun setText(annotatedString: AnnotatedString) {
            held = annotatedString
        }
    }

    /** A field, an editable table, a read-only table and a field. */
    private fun map(first: Double) = Map3d(
        arrayOf(1000.0, 2000.0, 3000.0),
        arrayOf(50.0),
        arrayOf(arrayOf(first, first + 10, first + 20)),
    )
    private fun tables(test: ComposeUiTest.() -> Unit) = runComposeUiTest {
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                MxTTheme {
                    Column {
                        BasicTextField("a", {}, Modifier.testTag("before"), singleLine = true)
                        MapTable(
                            map = map(10.0),
                            editable = true,
                            onMapChanged = { written += it.zAxis.single().toList() },
                            testTagPrefix = "edit",
                        )
                        MapTable(
                            map = map(40.0),
                            editable = false,
                            onMapChanged = { written += it.zAxis.single().toList() },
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
        val places = setOf("before", "edit-root", "read-root", "after")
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
        onNodeWithTag("${prefix}-cell-0-$col").fetchSemanticsNode()
            .config.getOrNull(SemanticsProperties.Selected) == true
    }

    private val editor = hasSetTextAction() and hasAnyAncestor(hasTestTag("edit-root"))

    @Test
    fun `Tab goes into each table and on to the next, and Shift+Tab back`() = tables {
        enter("before")
        val forward = List(3) { press(Key.Tab); focus() }
        assertEquals(listOf<String?>("edit-root", "read-root", "after"), forward)
        val back = List(3) { shiftTab(); focus() }
        assertEquals(listOf<String?>("read-root", "edit-root", "before"), back)
    }

    @Test
    fun `Tab from an open editor writes what was typed and leaves the table`() = tables {
        enter("before")
        press(Key.Tab)
        press(Key.Enter)
        onNode(editor).performTextReplacement("15")
        press(Key.Tab)
        mainClock.advanceTimeBy(300)
        waitForIdle()

        assertEquals(listOf(listOf(15.0, 20.0, 30.0)), written)
        assertEquals("read-root", focus())
        onAllNodes(editor).assertCountEquals(0)
    }

    @Test
    fun `keyboard entry still leaves on Tab after closing an editor with Enter or Escape`() = tables {
        enter("before")
        press(Key.Tab)
        assertEquals("edit-root" to listOf(0), focus() to marked("edit"))

        press(Key.Enter)
        onNode(editor).performTextReplacement("15")
        press(Key.Enter)
        onAllNodes(editor).assertCountEquals(0)
        press(Key.Tab)
        assertEquals("read-root", focus())

        shiftTab()
        assertEquals("edit-root", focus())
        press(Key.Spacebar)
        onNode(editor).performTextReplacement("99")
        press(Key.Escape)
        onAllNodes(editor).assertCountEquals(0)
        press(Key.Tab)
        assertEquals("read-root", focus())
        assertEquals(listOf(listOf(15.0, 20.0, 30.0)), written)
    }

    @Test
    fun `Shift+Tab from an open editor writes what was typed and goes back`() = tables {
        enter("before")
        press(Key.Tab)
        assertEquals(listOf(0), marked("edit"))
        press(Key.DirectionRight)
        assertEquals(listOf(1), marked("edit"))
        press(Key.Spacebar)
        onNode(editor).performTextReplacement("25")
        shiftTab()
        mainClock.advanceTimeBy(300)
        waitForIdle()

        assertEquals(listOf(listOf(10.0, 25.0, 30.0)), written)
        assertEquals("before", focus())
    }

    @Test
    fun `after a click Tab walks the cells and leaves past the last one`() = tables {
        enter("edit-cell-0-0")
        assertEquals("edit-root", focus())
        press(Key.Tab)
        assertEquals("edit-root" to listOf(1), focus() to marked("edit"))
        press(Key.Tab)
        assertEquals("edit-root" to listOf(2), focus() to marked("edit"))
        press(Key.Tab)
        assertEquals("read-root", focus())
    }

    @Test
    fun `after a click Tab keeps walking after cell editors close`() = tables {
        enter("edit-cell-0-0")
        enter("edit-cell-0-0")
        onNode(editor).performTextReplacement("15")
        press(Key.Tab)
        assertEquals("edit-root" to listOf(1), focus() to marked("edit"))

        press(Key.Enter)
        onNode(editor).performTextReplacement("25")
        press(Key.Tab)
        assertEquals("edit-root" to listOf(2), focus() to marked("edit"))
        press(Key.Enter)
        onNode(editor).performTextReplacement("35")
        press(Key.Tab)
        assertEquals("read-root", focus())

        enter("edit-cell-0-0")
        press(Key.Enter)
        onNode(editor).performTextReplacement("51")
        press(Key.Escape)
        onAllNodes(editor).assertCountEquals(0)
        press(Key.Tab)
        assertEquals("edit-root" to listOf(1), focus() to marked("edit"))

        press(Key.Enter)
        onNode(editor).performTextReplacement("26")
        press(Key.Enter)
        onAllNodes(editor).assertCountEquals(0)
        press(Key.Tab)
        assertEquals("edit-root" to listOf(2), focus() to marked("edit"))
        press(Key.Tab)
        assertEquals("read-root", focus())
        assertEquals(
            listOf(
                listOf(15.0, 20.0, 30.0),
                listOf(10.0, 25.0, 30.0),
                listOf(10.0, 20.0, 35.0),
                listOf(10.0, 26.0, 30.0),
            ),
            written,
        )
    }

    @Test
    fun `after a click Shift+Tab leaves the table`() = tables {
        enter("edit-cell-0-1")
        shiftTab()
        assertEquals("before", focus())
    }

    @Test
    fun `a clicked table that was left is walked no more when the keyboard comes back`() = tables {
        enter("edit-cell-0-0")
        enter("after")
        shiftTab()
        shiftTab()
        assertEquals("edit-root", focus())
        press(Key.Tab)
        assertEquals("read-root", focus())
    }

    @Test
    fun `a read-only table does not open or take a paste by keyboard`() = tables {
        enter("after")
        shiftTab()
        assertEquals("read-root", focus())
        press(Key.Enter)
        press(Key.Spacebar)
        onAllNodes(hasSetTextAction() and hasAnyAncestor(hasTestTag("read-root"))).assertCountEquals(0)
        onNodeWithTag("read-root").performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.V) } }
        mainClock.advanceTimeBy(300)
        waitForIdle()

        assertTrue(written.isEmpty(), "written: $written")
        onNodeWithTag("read-cell-0-0").assertExists()
        press(Key.Tab)
        assertEquals("after", focus())
    }
    @Test
    fun `arrows bring the marked cell into view in a scrollable table and Tab leaves`() = runComposeUiTest {
        setContent {
            MxTTheme {
                Column {
                    BasicTextField("a", {}, Modifier.testTag("before"), singleLine = true)
                    MapTable(
                        map = Map3d(
                            arrayOf(1000.0, 2000.0, 3000.0),
                            arrayOf(50.0, 60.0),
                            arrayOf(arrayOf(10.0, 20.0, 30.0), arrayOf(40.0, 50.0, 60.0)),
                        ),
                        modifier = Modifier.width(150.dp),
                        testTagPrefix = "edit",
                    )
                    BasicTextField("b", {}, Modifier.testTag("after"), singleLine = true)
                }
            }
        }
        enter("before")
        press(Key.Tab)
        press(Key.DirectionDown)
        press(Key.DirectionRight)
        press(Key.DirectionRight)
        val last = onNodeWithTag("edit-cell-1-2").assertIsSelected().fetchSemanticsNode()
        assertEquals(last.size.width.toFloat(), last.boundsInRoot.width, 1f, "the marked cell is fully in view")
        press(Key.Tab)
        assertEquals("after", focus())
        shiftTab()
        assertEquals("edit-root", focus())
    }

}
