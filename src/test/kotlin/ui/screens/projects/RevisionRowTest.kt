package ui.screens.projects

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import data.project.Revision
import ui.theme.MxTTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class RevisionRowTest {

    /**
     * At 1100 px window width (868 px beside the 232 px rail -> 796 px row inside page + plate padding),
     * three-digit revisions ("Rev. 888", "Export Rev. 888…") and "Mark on the car" (>= 165 px, 38 dp height)
     * must fit cleanly without wrapping or overlapping in both dark and light themes, and no "Active" chip is rendered.
     */
    @Test
    fun `three-digit revision row fits cleanly without overlap at 1100 px in dark and light themes and omits Active chip`() {
        val revision = Revision(
            number = 888,
            name = "OTS Stage 4",
            parent = 887,
            binFileName = "R888.bin",
            sourceFileName = "stage4.bin",
            createdAt = "2026-12-24T10:00:00Z",
        )
        val onCarRev = revision.copy(number = 887, name = "OTS Stage 3", onTheCar = true)

        for (dark in listOf(true, false)) {
            runDesktopComposeUiTest(width = 1100, height = 240) {
                setContent {
                    MxTTheme(darkTheme = dark) {
                        // 1100 - 232 (rail) - 40 (page pad) - 32 (plate pad) = 796 dp
                        Box(Modifier.width(796.dp)) {
                            Column {
                                RevisionRow(
                                    revision = revision,
                                    definitionName = "8D0907551M-20170411-16bit-kfzw.xdf",
                                    isActive = true,
                                    logCount = 12,
                                    onPickDefinition = {},
                                    onLogs = {},
                                    onExport = {},
                                    onOpen = {},
                                    onMark = {},
                                )
                                RevisionRow(
                                    revision = onCarRev,
                                    definitionName = "551M.xdf",
                                    isActive = false,
                                    logCount = 3,
                                    onPickDefinition = {},
                                    onLogs = {},
                                    onExport = {},
                                    onOpen = {},
                                    onMark = {},
                                )
                            }
                        }
                    }
                }

                // Active chip is removed completely.
                assertEquals(0, onAllNodesWithTag("revision-active-888").fetchSemanticsNodes().size)
                assertEquals(0, onAllNodesWithTag("revision-active-887").fetchSemanticsNodes().size)

                // "Rev. 888" and "Export Rev. 888…" must not clip.
                for (text in listOf("Rev. 888", "Export Rev. 888…")) {
                    val layouts = mutableListOf<TextLayoutResult>()
                    onNodeWithText(text, useUnmergedTree = true)
                        .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                    val needed = layouts.single().multiParagraph.intrinsics.maxIntrinsicWidth
                    val given = layouts.single().layoutInput.constraints.maxWidth
                    assertTrue(needed <= given, "dark=$dark '$text' needs $needed px and gets $given")
                }

                // "Mark on the car" button must be 38 dp tall and >= 165 px wide.
                val markNode = onNodeWithTag("revision-mark-888").fetchSemanticsNode()
                assertEquals(38, markNode.size.height, "dark=$dark Mark on the car must be MEDIUM (38 dp)")
                assertTrue(markNode.size.width >= 165, "dark=$dark Mark on the car width ${markNode.size.width} < 165")

                // Row items stay strictly non-overlapping left-to-right.
                val ordered = listOf(
                    "revision-number-888",
                    "revision-name-888",
                    "revision-def-888",
                    "revision-logs-888",
                    "revision-export-888",
                    "revision-mark-888",
                ).map { it to onNodeWithTag(it, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot }
                for (i in 1 until ordered.size) {
                    val (prevTag, prev) = ordered[i - 1]
                    val (currTag, curr) = ordered[i]
                    assertTrue(
                        curr.left >= prev.right - 0.5f,
                        "dark=$dark $currTag ($curr) overlaps $prevTag ($prev)",
                    )
                }

                // On-the-car row renders its status text with StatusDot.
                onNodeWithTag("revision-on-car-887").assertExists()
            }
        }
    }
}
