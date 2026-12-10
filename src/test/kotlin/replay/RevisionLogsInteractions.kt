package replay

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.semantics.getOrNull
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * How the sessions bring logs to a tool now that a car owns them: the tool's "Import logs into R<n>…"
 * link (the file dialog is only used to import), after which the tool reads the revision's logs by itself;
 * "Reload" reads the same logs again.
 */
@OptIn(ExperimentalTestApi::class)
object RevisionLogsInteractions {

    private fun SemanticsNode.allText(): String {
        val text = StringBuilder()
        fun walk(n: SemanticsNode) {
            n.config.getOrNull(SemanticsProperties.Text)?.forEach { text.append(it.text) }
            n.children.forEach(::walk)
        }
        walk(this)
        return text.toString()
    }

    /** The text under [tag] anywhere on screen, or null. */
    fun ComposeUiTest.textUnderTag(tag: String): String? =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()?.allText()

    /** The colour mark ("lime", "coral", "amber") of the first element under [tag], or null. */
    fun ComposeUiTest.markUnderTag(tag: String): String? =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
            ?.config?.getOrNull(SemanticsProperties.StateDescription)

    /** Every piece of text on screen, joined with newlines. */
    fun ComposeUiTest.screenText(): String =
        onAllNodes(androidx.compose.ui.test.isRoot(), useUnmergedTree = true).fetchSemanticsNodes().joinToString("\n") { it.allText() }

    fun ComposeUiTest.tagExists(tag: String): Boolean =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** "3 logs from R0" / "No logs in R0 yet" as the open tool shows it. */
    fun ComposeUiTest.toolLogsLabel(prefix: String = "tool-logs"): String? = textUnderTag("$prefix-label")

    /** The result lines the tool under [prefix] shows now, in screen order. */
    private fun ComposeUiTest.importResultTexts(prefix: String): List<String> =
        onAllNodes(hasTestTag("$prefix-import-result"), useUnmergedTree = true).fetchSemanticsNodes().map { it.allText() }

    /** True when [results] has one line per file and names each of them (every kind of import result names its file). */
    private fun namesEach(results: List<String>, files: List<File>): Boolean =
        results.size == files.size && files.all { f -> results.any { f.name in it } }

    /**
     * Presses "Import logs into R<revision>…" on the open tool, answers the dialog with [files], and returns
     * the result lines the screen shows for them. The dialog's title is asserted.
     *
     * The import's lines replace the previous import's some time after the click, off the UI thread's idle
     * point, so [waitForIdle] is no proof that the lines on screen are this import's (#283): this waits until the
     * dialog was opened and there is one line per file, each naming its file. Importing a file again answers with
     * another line ("<name> is already in R0"), so lines that were already accepted as an import's are not
     * taken for the next one's when that import left a file imported.
     */
    fun ComposeUiTest.importOnTool(
        chooser: FakeFileChooser, files: List<File>, revision: Int = 0, prefix: String = "tool-logs"
    ): List<String> {
        val titlesBefore = chooser.openTitles.size
        val before = importResultTexts(prefix)
        val beforeNamedThese = files.isNotEmpty() && namesEach(before, files)
        chooser.queueOpenMultiple(files)
        onNodeWithTag("$prefix-import").performClick()
        waitForIdle()
        var results = emptyList<String>()
        try {
            waitUntil(timeoutMillis = 30_000) {
                results = importResultTexts(prefix)
                chooser.openTitles.size > titlesBefore &&
                    (files.isEmpty() || (namesEach(results, files) && !(beforeNamedThese && results == before && results.any { it.startsWith("Imported ") })))
            }
        } catch (e: Throwable) {
            throw AssertionError(
                "the import of ${files.map { it.name }} never showed its own results; the lines before it were $before, " +
                    "now $results (dialogs opened: ${chooser.openTitles.size - titlesBefore})", e
            )
        }
        assertEquals("Import logs into R$revision", chooser.openTitles.last(), "the dialog the import link opens")
        return results
    }

    /** Reads the revision's logs of the open tool again. */
    fun ComposeUiTest.reloadTool(prefix: String = "tool-logs") {
        onNodeWithTag("$prefix-reload").performClick()
        waitForIdle()
    }

    /**
     * Gets [files] to the open tool: imports them into R[revision] when the tool shows no logs yet, otherwise
     * reads the ones it has again. Returns once "<n> logs from R<revision>" is on screen.
     */
    fun ComposeUiTest.provideLogs(chooser: FakeFileChooser, files: List<File>, revision: Int = 0) {
        waitUntil(timeoutMillis = 30_000) { toolLogsLabel() != null }
        val label = toolLogsLabel()!!
        if (label.startsWith("No logs in")) {
            val results = importOnTool(chooser, files.sortedBy { it.name }, revision)
            assertEquals(files.size, results.count { it.startsWith("Imported ") }, "import results $results")
        } else {
            reloadTool()
        }
        val noun = if (files.size == 1) "log" else "logs"
        waitUntil(timeoutMillis = 30_000) { toolLogsLabel()?.startsWith("${files.size} $noun from R$revision") == true }
        assertTrue(toolLogsLabel()!!.startsWith("${files.size} $noun from R$revision"), toolLogsLabel()!!)
    }

    /**
     * Opens "Change logs" on the open tool and leaves ticked exactly the logs whose name contains one of
     * [names] (none ticked when empty), then applies.
     */
    fun ComposeUiTest.keepOnly(vararg names: String) {
        tickOnly(*names)
        onNodeWithTag("change-logs-apply").performClick()
        waitForIdle()
    }

    /** Opens "Change logs" on the open tool, unticks every log and leaves the dialog open: Apply must be off. */
    fun ComposeUiTest.untickAllThenCancel() {
        tickOnly()
        onNodeWithTag("change-logs-apply").assertIsNotEnabled()
        assertTrue(tagExists("change-logs-none"), "the dialog says one log has to be ticked")
        onNodeWithTag("change-logs-cancel").performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.tickOnly(vararg names: String) {
        // A tool screen that scrolls (Fuel Trim) may have its logs bar out of view.
        runCatching { onNodeWithTag("tool-logs-change").performScrollTo() }
        onNodeWithTag("tool-logs-change").performClick()
        waitForIdle()
        val rows = onAllNodes(
            SemanticsMatcher("a Change logs row") { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("change-logs-row-") == true },
            useUnmergedTree = true
        ).fetchSemanticsNodes()
        for (row in rows) {
            val id = row.config.getOrNull(SemanticsProperties.TestTag)!!.removePrefix("change-logs-row-")
            val want = names.any { row.allText().contains(it) }
            val box = onNodeWithTag("change-logs-check-$id", useUnmergedTree = true)
            val on = box.fetchSemanticsNode().config.getOrNull(SemanticsProperties.ToggleableState) == androidx.compose.ui.state.ToggleableState.On
            // A row below the dialog's scroll area is scrolled to first: a click at its clipped position lands on
            // the scrim and dismisses the dialog.
            if (on != want) { box.performScrollTo(); box.performClick() }
        }
        waitForIdle()
    }
}
