package ui.screens.closedloop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import ui.components.MapCellRingedKey
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.input.key.Key
import ui.components.tq.TqNavDefaults
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A screen as the app's window holds it: the rail beside it, the draft bar and the step tabs above it. */
@Composable
internal fun InAppWindow(screen: @Composable () -> Unit) {
    Column {
        Spacer(Modifier.height(76.dp))
        Row {
            Spacer(Modifier.width(TqNavDefaults.Width))
            Box(Modifier.weight(1f)) { screen() }
        }
    }
}

/** The node is laid out whole: nothing of it is scrolled away or clipped. */
internal fun SemanticsNodeInteraction.assertWhole(what: String) {
    val node = fetchSemanticsNode()
    val shown = node.boundsInRoot
    assertTrue(shown.width > 0f && shown.height > 0f, "$what is not visible: $shown")
    assertEquals(node.size.width.toFloat(), shown.width, 1f, "$what is cut off sideways")
    assertEquals(node.size.height.toFloat(), shown.height, 1f, "$what is cut off")
}

/** A typed value is kept and ringed, and Reset, which comes without moving the tables, takes it back. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.assertEditAndReset() {
    val tag = "mlhfm-calculated-cell-0-0"
    fun cell() = onNodeWithTag(tag)
    fun shown() = cell().fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
        ?: cell().fetchSemanticsNode().children.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.joinToString("") { it.text }
    val before = shown()
    val bounds = cell().fetchSemanticsNode().boundsInRoot
    onNodeWithTag("mlhfm-reset").assertDoesNotExist()

    cell().performClick()
    cell().performClick()
    val editor = onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
    editor.performTextReplacement("123.45")
    onNodeWithTag("mlhfm-calculated-root").performKeyInput { pressKey(Key.Enter) }
    waitForIdle()

    assertEquals("123.45", shown())
    assertTrue(cell().fetchSemanticsNode().config.contains(MapCellRingedKey), "the edited cell is not ringed")
    // The column grows to a longer value, so only its width may differ while the value is there.
    val typed = cell().fetchSemanticsNode().boundsInRoot
    assertEquals(bounds.topLeft, typed.topLeft, "Reset moved the table")
    assertEquals(bounds.height, typed.height, "Reset changed the row height")
    assertTrue(typed.width >= bounds.width, "typing made the column narrower: $bounds, then $typed")
    onNodeWithTag("mlhfm-reset").assertWhole("Reset")
    onNodeWithTag("mlhfm-reset").performClick()
    waitForIdle()
    assertEquals(before, shown())
    assertEquals(bounds, cell().fetchSemanticsNode().boundsInRoot, "the table is not back where it was")
}

/** Both MLHFM tables' first rows right of the chart and above the pinned band, with nothing scrolled. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.assertMlhfmSideBySide(windowWidth: Int, bandTag: String) {
    val at = "at $windowWidth px"
    val bandTop = onNodeWithTag(bandTag).fetchSemanticsNode().boundsInRoot.top
    val contentMiddle = TqNavDefaults.Width.value + (windowWidth - TqNavDefaults.Width.value) / 2
    val cells = listOf("mlhfm-original-cell-0-0", "mlhfm-calculated-cell-0-0").map { tag ->
        val cell = onNodeWithTag(tag)
        cell.assertWhole("$tag $at")
        cell.fetchSemanticsNode().boundsInRoot.also {
            assertTrue(it.bottom <= bandTop, "$tag is under the write band $at: $it, band top $bandTop")
            assertTrue(it.left > contentMiddle, "$tag is not on the right $at: $it")
        }
    }
    assertTrue(cells[1].left > cells[0].right, "the calculated table is not beside the original $at")

    val chartNode = onNodeWithTag("mlhfm-chart")
    chartNode.assertWhole("the chart $at")
    val chart = chartNode.fetchSemanticsNode().boundsInRoot
    assertTrue(chart.right <= cells[0].left, "the tables are not beside the chart $at: chart $chart")
    assertTrue(chart.bottom <= bandTop, "the chart is under the write band $at: $chart")
    assertTrue(chart.width >= 280f, "the chart is squeezed $at: $chart")

    for (title in listOf("MLHFM (Original)", "MLHFM (Calculated, Editable)")) {
        val layouts = mutableListOf<TextLayoutResult>()
        onNodeWithText(title).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        assertEquals(1, layouts.single().lineCount, "\"$title\" wraps $at")
        onNodeWithText(title).assertWhole("\"$title\" $at")
    }
}
