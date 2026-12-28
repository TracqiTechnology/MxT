package ui.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import domain.math.map.Map3d
import ui.theme.MxTTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class MapTableColumnLabelsTest {
    private class FakeClipboard : ClipboardManager {
        var stored: AnnotatedString? = null
        override fun getText(): AnnotatedString? = stored
        override fun setText(annotatedString: AnnotatedString) { stored = annotatedString }
    }

    @Test
    fun `columnLabels name the columns, widen cells to fit the widest label, and keep select, copy, and paste intact`() {
        val labels = listOf("1st", "2nd", "Overdrive", "4th")
        val map = Map3d(
            xAxis = arrayOf(1.0, 2.0, 3.0, 4.0),
            yAxis = arrayOf(0.0, 1.0),
            zAxis = arrayOf(
                arrayOf(10.0, 20.0, 30.0, 40.0),
                arrayOf(5.0, 15.0, 25.0, 35.0),
            ),
        )
        val clipboard = FakeClipboard()
        val committed = mutableListOf<MapCellCommit>()

        runComposeUiTest {
            setContent {
                CompositionLocalProvider(
                    LocalDensity provides Density(1f, 1f),
                    LocalClipboardManager provides clipboard,
                ) {
                    MxTTheme {
                        MapTable(
                            map = map,
                            editable = true,
                            decimals = 1,
                            rowLabels = listOf("Upper", "Lower"),
                            columnLabels = labels,
                            onCellsCommitted = { committed += it },
                        )
                    }
                }
            }

            // Labels replace numeric xAxis values and drive the shared column width.
            for ((col, label) in labels.withIndex()) {
                val headerTag = "map-x-$col"
                val headerBounds = onNodeWithTag(headerTag).fetchSemanticsNode().boundsInRoot
                val cellBounds = onNodeWithTag("map-cell-0-$col").fetchSemanticsNode().boundsInRoot
                val textBounds = onNode(hasText(label) and hasAnyAncestor(hasTestTag(headerTag)), useUnmergedTree = true)
                    .fetchSemanticsNode().boundsInRoot
                assertEquals(headerBounds.width, cellBounds.width, "column $col header and cell must share width")
                val room = minOf(textBounds.left - headerBounds.left, headerBounds.right - textBounds.right)
                assertTrue(room >= 3.5f, "$label has only $room px horizontal room in $headerBounds")
            }
            val wideCell = onNodeWithTag("map-cell-0-2").fetchSemanticsNode().boundsInRoot
            assertTrue(wideCell.width > 44f, "wide column label 'Overdrive' should widen cells beyond 44 dp, got ${wideCell.width}")

            // Selecting, copying, and pasting cells continues to work identically.
            onNodeWithTag("map-cell-0-1").performClick().assertIsSelected()
            onNodeWithTag("map-root").performKeyInput {
                withKeyDown(Key.CtrlLeft) { pressKey(Key.C) }
            }
            assertEquals("20", clipboard.stored?.text)

            onNodeWithTag("map-cell-1-2").performClick().assertIsSelected()
            onNodeWithTag("map-root").performKeyInput {
                withKeyDown(Key.CtrlLeft) { pressKey(Key.V) }
            }
            waitForIdle()
            assertEquals(listOf(MapCellCommit(1, 2, 20.0)), committed)
        }
    }

    @Test
    fun `omitting columnLabels leaves an existing table with numeric x headers and unchanged widths`() {
        val temperatures = arrayOf(-18.0, 0.0, 40.0, 80.0)
        val map = Map3d(
            xAxis = temperatures,
            yAxis = arrayOf(0.0),
            zAxis = arrayOf(arrayOf(1000.0, 920.0, 840.0, 800.0)),
        )
        val expectedHeaders = listOf("-18", "0", "40", "80")

        runComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1f)) {
                    MxTTheme {
                        MapTable(
                            map = map,
                            testTagPrefix = "idle-NLLM",
                            rowLabels = listOf("NLLM · out of gear"),
                        )
                    }
                }
            }

            onNode(hasText("NLLM · out of gear") and hasAnyAncestor(hasTestTag("idle-NLLM-y-0")), useUnmergedTree = true)
                .fetchSemanticsNode()
            for ((col, expected) in expectedHeaders.withIndex()) {
                val headerTag = "idle-NLLM-x-$col"
                val headerBounds = onNodeWithTag(headerTag).fetchSemanticsNode().boundsInRoot
                val cellBounds = onNodeWithTag("idle-NLLM-cell-0-$col").fetchSemanticsNode().boundsInRoot
                onNode(hasText(expected) and hasAnyAncestor(hasTestTag(headerTag)), useUnmergedTree = true)
                    .fetchSemanticsNode()
                assertEquals(headerBounds.width, cellBounds.width)
                assertEquals(44f, cellBounds.width, "4-digit idle cells keep the 44 dp default width without columnLabels")
            }
        }
    }
}
