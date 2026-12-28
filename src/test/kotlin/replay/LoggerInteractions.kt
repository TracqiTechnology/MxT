package replay

import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.textUnderTag
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How the sessions move between the Logger page and its tabs, and read what the page says. */
@OptIn(ExperimentalTestApi::class)
object LoggerInteractions {

    /** From the Logger page to the Connection tab, where the files and the Connect button are. */
    fun ComposeUiTest.openLoggerConnection() {
        onNodeWithTag("logger-open-connection").performClick()
        waitForIdle()
    }

    /** From any of the Logger's tabs back to the page; does nothing when the page is already showing. */
    fun ComposeUiTest.backToLoggerPage() {
        if (!tagExists("logger-back")) return
        onNodeWithTag("logger-back").performClick()
        waitForIdle()
    }

    /** Waits until the Logger says the recording is in revision [revision], under a file the Logger named. */
    fun ComposeUiTest.awaitLoggerSaved(revision: Int = 0) {
        waitUntil(timeoutMillis = 30_000) { textUnderTag("logger-state") == "Saved to Rev. $revision" }
        assertEquals("Saved to Rev. $revision", textUnderTag("logger-state"))
        val file = textUnderTag("logger-saved-file")
        assertTrue(file?.startsWith("mxt_log_") == true, "the saved file is named by the Logger: $file")
    }

    /** The cells of the table row tagged [tag]; scrolls the table first, which composes only the rows in view. */
    fun ComposeUiTest.tableRow(tag: String, tableTag: String? = null): List<String> {
        val indexedList = hasScrollToIndexAction()
        val table = if (tableTag == null) indexedList else indexedList and hasTestTag(tableTag)
        onNode(table).performScrollToNode(hasTestTag(tag))
        waitForIdle()
        return textsUnderTag(tag)
    }

    /** The texts under [tag] one by one, in screen order. */
    fun ComposeUiTest.textsUnderTag(tag: String): List<String> {
        val texts = mutableListOf<String>()
        fun walk(node: SemanticsNode) {
            node.config.getOrNull(SemanticsProperties.Text)?.forEach { texts += it.text }
            node.children.forEach(::walk)
        }
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()?.let(::walk)
        return texts
    }
}
