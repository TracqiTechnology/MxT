package ui.screens.projects

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import data.project.Revision
import ui.theme.MxTTheme
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class RevisionRowTest {

    /** A car's revisions run into the hundreds, and the number and the export link sit in fixed columns. */
    @Test
    fun `a three-digit revision fits its row`() = runComposeUiTest {
        val revision = Revision(
            number = 888, name = "OTS Stage 4", parent = 887, binFileName = "R888.bin", sourceFileName = "stage4.bin",
            createdAt = "2026-12-24T10:00:00Z",
        )
        setContent {
            MxTTheme {
                Box(Modifier.width(1100.dp)) {
                    RevisionRow(
                        revision, definitionName = "551M.xdf", isActive = false, logCount = 3, onPickDefinition = {},
                        onLogs = {}, onExport = {}, onOpen = {}, onMark = {},
                    )
                }
            }
        }

        for (text in listOf("Rev. 888", "Export…")) {
            val layouts = mutableListOf<TextLayoutResult>()
            onNodeWithText(text).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val needed = layouts.single().multiParagraph.intrinsics.maxIntrinsicWidth
            val given = layouts.single().layoutInput.constraints.maxWidth
            assertTrue(needed <= given, "'$text' needs $needed px and gets $given")
        }
    }
}
