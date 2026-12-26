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
