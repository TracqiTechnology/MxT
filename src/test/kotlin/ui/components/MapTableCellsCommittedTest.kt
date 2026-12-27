package ui.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import domain.math.map.Map3d
import replay.ComposeInteractions.editCell
import replay.ComposeInteractions.pasteBlock
import ui.screens.axisrescaler.InMemoryClipboard
import ui.theme.MxTTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** [MapTable]'s `onCellsCommitted` names what the tuner entered, which a comparison of maps cannot. */
@OptIn(ExperimentalTestApi::class)
class MapTableCellsCommittedTest {

    private val map = Map3d(
        arrayOf(1000.0, 2000.0),
        arrayOf(20.0, 60.0),
        arrayOf(arrayOf(210.0, 220.0), arrayOf(190.0, 200.0)),
    )

    private fun table(test: androidx.compose.ui.test.SkikoComposeUiTest.(List<List<MapCellCommit>>, InMemoryClipboard) -> Unit) {
        val commits = mutableListOf<List<MapCellCommit>>()
        val clipboard = InMemoryClipboard()
        runSkikoComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                    MxTTheme { MapTable(map = map, onCellsCommitted = { commits += it }) }
                }
            }
            waitForIdle()
            test(commits, clipboard)
        }
    }

    @Test
    fun `a typed cell is reported, also when it is given the value it already held`() = table { commits, _ ->
        editCell("map-cell-0-1", "220.0")

        assertEquals(listOf(listOf(MapCellCommit(0, 1, 220.0))), commits)
    }

    @Test
    fun `opening a cell and leaving it as it was reports nothing`() = table { commits, _ ->
        onNodeWithTag("map-cell-0-0").performClick()
        waitForIdle()
        onNodeWithTag("map-cell-0-0").performClick()
        waitForIdle()
        onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("map-cell-0-0")))
            .performKeyInput { pressKey(Key.Enter) }
        waitForIdle()

        assertEquals(emptyList(), commits)
    }

    @Test
    fun `every pasted cell inside the table is reported, equal values included`() = table { commits, clipboard ->
        pasteBlock(clipboard, "map-root", "map-cell-1-0", "190\t205\t999")

        assertEquals(listOf(listOf(MapCellCommit(1, 0, 190.0), MapCellCommit(1, 1, 205.0))), commits)
    }

    @Test
    fun `a paste with axes reports its cells only when the owner takes it`() {
        val commits = mutableListOf<List<MapCellCommit>>()
        val clipboard = InMemoryClipboard()
        var refusal: String? = "not this map"
        runSkikoComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                    MxTTheme { MapTable(map = map, onMapPasted = { refusal }, onCellsCommitted = { commits += it }) }
                }
            }
            waitForIdle()
            val withAxes = "\t1000\t2000\n20\t210\t225\n60\t190\t200"
            pasteBlock(clipboard, "map-root", "map-cell-0-0", withAxes)
            assertEquals(emptyList(), commits)

            refusal = null
            clipboard.setText(AnnotatedString(withAxes))
            pasteBlock(clipboard, "map-root", "map-cell-0-1", withAxes)

            assertEquals(
                listOf(
                    MapCellCommit(0, 0, 210.0), MapCellCommit(0, 1, 225.0),
                    MapCellCommit(1, 0, 190.0), MapCellCommit(1, 1, 200.0),
                ),
                commits.single()
            )
        }
    }
}
