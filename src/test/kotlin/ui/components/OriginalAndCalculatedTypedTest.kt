package ui.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import domain.math.CellEdits
import domain.math.map.Map3d
import replay.ComposeInteractions.editCell
import replay.ComposeInteractions.pasteBlock
import ui.screens.axisrescaler.InMemoryClipboard
import ui.theme.MxTTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalTestApi::class)
class OriginalAndCalculatedTypedTest {
    @Test
    fun `hand edits count by cell and Reset restores the calculation`() = runComposeUiTest {
        val calculation = Map3d(arrayOf(1000.0, 2000.0, 3000.0), arrayOf(60.0), arrayOf(arrayOf(20.0, 25.0, 30.0)))
        val shown = mutableStateOf(calculation)
        val clipboard = InMemoryClipboard()
        setContent {
            MxTTheme {
                CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                    OriginalAndCalculated(
                        name = "Example",
                        original = calculation,
                        calculated = shown.value,
                        onEdited = { shown.value = it },
                        onReset = if (shown.value != calculation) ({ shown.value = calculation }) else null,
                        tag = "pair",
                        edits = CellEdits.between(calculation, shown.value),
                    )
                }
            }
        }
        val count = onNodeWithTag("pair-by-hand")
        val reset = onNodeWithTag("pair-reset")
        val first = onNodeWithTag("pair-calculated-cell-0-0")
        count.assertDoesNotExist()
        editCell("pair-calculated-cell-0-0", "28")
        count.assertTextEquals("1 by hand")
        assertEquals(true, first.fetchSemanticsNode().config.getOrNull(MapCellTypedKey))
        assertNull(onNodeWithTag("pair-original-cell-0-0").fetchSemanticsNode().config.getOrNull(MapCellTypedKey))

        pasteBlock(clipboard, "pair-calculated-root", "pair-calculated-cell-0-0", "28\t29\t31")
        count.assertTextEquals("3 by hand")
        editCell("pair-calculated-cell-0-0", "20")
        count.assertTextEquals("2 by hand")
        assertNull(first.fetchSemanticsNode().config.getOrNull(MapCellTypedKey))

        reset.performClick()
        count.assertDoesNotExist()
        reset.assertDoesNotExist()
        for ((col, value) in listOf("20", "25", "30").withIndex()) {
            val cell = onNodeWithTag("pair-calculated-cell-0-$col")
            cell.assertTextEquals(value)
            assertNull(cell.fetchSemanticsNode().config.getOrNull(MapCellTypedKey))
        }
    }
}
