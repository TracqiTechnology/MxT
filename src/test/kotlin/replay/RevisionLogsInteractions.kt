package replay

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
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

    /** "3 logs from Rev. 0" / "No logs yet" as the open tool shows it. */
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
        val importNode = onNodeWithTag("$prefix-import")
        runCatching { importNode.performScrollTo() }
        importNode.performClick()
        waitForIdle()
        // If an async BIN parse inserted a table above ToolLogsBar mid-gesture and shifted the link away
        // between press and release, the tap is cancelled before opening the dialog — scroll and click again.
        if (chooser.openTitles.size == titlesBefore) {
            runCatching { importNode.performScrollTo() }
            importNode.performClick()
            waitForIdle()
        }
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
        assertEquals("Import logs into Rev. $revision", chooser.openTitles.last(), "the dialog the import link opens")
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
        if (label.startsWith("No logs")) {
            val results = importOnTool(chooser, files.sortedBy { it.name }, revision)
            assertEquals(files.size, results.count { it.startsWith("Imported ") }, "import results $results")
        } else {
            reloadTool()
        }
        val noun = if (files.size == 1) "log" else "logs"
        waitUntil(timeoutMillis = 30_000) { toolLogsLabel()?.startsWith("${files.size} $noun from Rev. $revision") == true }
        assertTrue(toolLogsLabel()!!.startsWith("${files.size} $noun from Rev. $revision"), toolLogsLabel()!!)
    }

    /**
     * Opens "Change logs" on the open tool and leaves ticked exactly the logs whose name contains one of
     * [names] (none ticked when empty), then applies.
     */
    fun ComposeUiTest.keepOnly(vararg names: String) {
        val last = tickOnly(*names)
        try {
            onNodeWithTag("change-logs-apply").performClick()
        } catch (e: Throwable) {
            throw AssertionError("Change logs: Apply could not be pressed; ${lastActionText(last)}", e)
        }
        waitForIdle()
    }

    /** Changes one revision's warned first drive, optionally replacing the ordinary selections in the same dialog. */
    fun ComposeUiTest.pickFirstDrive(revision: Int, include: Boolean = true, vararg ordinaryLogs: String) {
        if (include) {
            waitUntil(timeoutMillis = CHANGE_LOGS_WAIT_MS) {
                onAllNodes(hasText("1 still adapting")).fetchSemanticsNodes().isNotEmpty()
            }
        }
        if (ordinaryLogs.isEmpty()) openChangeLogs() else tickOnly(*ordinaryLogs)
        val checkbox = "change-logs-$revision-still-adapting-check"
        waitUntil(timeoutMillis = CHANGE_LOGS_WAIT_MS) { tagExists(checkbox) }
        val control = onNodeWithTag(checkbox, useUnmergedTree = true)
        val state = control.fetchSemanticsNode().config.getOrNull(SemanticsProperties.ToggleableState)
        val expected = if (include) androidx.compose.ui.state.ToggleableState.Off else androidx.compose.ui.state.ToggleableState.On
        assertEquals(expected, state, "Rev. $revision · first drive")
        control.performScrollTo().performClick()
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

    /** Whether anything on screen shows progress (a progress indicator is in the semantics tree). */
    fun ComposeUiTest.loading(): Boolean =
        onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /**
     * Waits until [tag] is one control on screen that is enabled, clickable, wholly visible and has not moved since the
     * previous frame, and (with [noProgress]) until nothing on screen is loading any more. A click is a press and a
     * release 60 ms of test time apart: a control that the screen lays out again in between (the result of a
     * background load arrives) is no longer under the pointer at the release, which then is no click (#365, #362).
     */
    fun ComposeUiTest.awaitSettledControl(tag: String, noProgress: Boolean) {
        var previous: Rect? = null
        var seen = "no node"
        try {
            waitUntil(timeoutMillis = CHANGE_LOGS_WAIT_MS) {
                val nodes = onAllNodes(hasTestTag(tag)).fetchSemanticsNodes()
                val node = nodes.singleOrNull()
                if (node == null) {
                    previous = null
                    seen = "${nodes.size} nodes"
                    return@waitUntil false
                }
                val bounds = node.boundsInWindow
                val enabled = SemanticsProperties.Disabled !in node.config
                val clickable = SemanticsActions.OnClick in node.config
                val whole = bounds.width >= node.size.width - 1 && bounds.height >= node.size.height - 1
                val quiet = !noProgress || !loading()
                val still = previous == bounds
                seen = "bounds $bounds enabled=$enabled clickable=$clickable whole=$whole loading=${!quiet} still=$still"
                previous = bounds
                enabled && clickable && whole && quiet && still
            }
        } catch (e: Throwable) {
            throw AssertionError("$tag never became a settled control to click ($seen)", e)
        }
    }

    /** A log row of the open Change logs dialog: the id in its tags and everything it says. */
    private class DialogRow(val id: String, val text: String) {
        override fun toString() = "$id ($text)"
    }

    private const val CHANGE_LOGS_WAIT_MS = 30_000L

    private val changeLogsRow = SemanticsMatcher("a Change logs row") {
        it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("change-logs-row-") == true
    }

    private fun ComposeUiTest.dialogRows(): List<DialogRow> =
        onAllNodes(changeLogsRow, useUnmergedTree = true).fetchSemanticsNodes().map {
            DialogRow(it.config.getOrNull(SemanticsProperties.TestTag)!!.removePrefix("change-logs-row-"), it.allText())
        }

    /** Whether the checkbox of row [id] is ticked now, or null when the dialog has no such row. */
    private fun ComposeUiTest.isTicked(id: String): Boolean? =
        onAllNodes(hasTestTag("change-logs-check-$id"), useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()
            ?.config?.getOrNull(SemanticsProperties.ToggleableState)
            ?.let { it == androidx.compose.ui.state.ToggleableState.On }

    private fun lastActionText(last: DialogRow?) =
        if (last == null) "no log needed toggling, so the dialog was gone before any row was touched"
        else "the last row toggled was change-logs-row-${last.id} ${last.text}"

    private val changeLogsExpand = SemanticsMatcher("a Change logs revision expander") {
        it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("change-logs-expand-") == true
    }

    private fun ComposeUiTest.expandCollapsedRevisions() {
        val collapsedTags = onAllNodes(changeLogsExpand, useUnmergedTree = true).fetchSemanticsNodes()
            .filter { it.config.getOrNull(SemanticsProperties.StateDescription) == "collapsed" }
            .mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
        for (tag in collapsedTags) {
            runCatching { onNodeWithTag(tag, useUnmergedTree = true).performScrollTo() }
            waitForIdle()
            onNodeWithTag(tag, useUnmergedTree = true).performClick()
            waitForIdle()
        }
    }

    private fun ComposeUiTest.openChangeLogs() {
        // Some tools scroll, and an analysis result can move the link while loading (#365).
        runCatching { onNodeWithTag("tool-logs-change").performScrollTo() }
        awaitSettledControl("tool-logs-change", noProgress = tagExists("signalchain-screen"))
        onNodeWithTag("tool-logs-change").performClick()
        waitForIdle()
        waitUntil(timeoutMillis = CHANGE_LOGS_WAIT_MS) { tagExists("change-logs-apply") }
    }

    /**
     * Opens "Change logs", waits until the dialog has composed (Apply and every row with its checkbox, naming each
     * of [names]), ticks exactly the logs naming one of [names], and returns the last row it toggled (null when
     * none needed it). The dialog opens some time after the click, off the idle point, so [waitForIdle] is no proof
     * that its rows are there (#359). Apply is only required to exist: it is off when nothing is ticked.
     */
    private fun ComposeUiTest.tickOnly(vararg names: String): DialogRow? {
        openChangeLogs()
        expandCollapsedRevisions()
        var rows = emptyList<DialogRow>()
        try {
            waitUntil(timeoutMillis = CHANGE_LOGS_WAIT_MS) {
                expandCollapsedRevisions()
                rows = dialogRows()
                tagExists("change-logs-apply") && rows.isNotEmpty() &&
                    rows.all { tagExists("change-logs-check-${it.id}") } &&
                    names.all { n -> rows.any { it.text.contains(n) } }
            }
        } catch (e: Throwable) {
            throw AssertionError(
                "Change logs never showed Apply and a row for each of ${names.toList()}: rows now $rows, " +
                    "Apply present: ${tagExists("change-logs-apply")}", e
            )
        }
        var last: DialogRow? = null
        for (row in rows) {
            val want = names.any { row.text.contains(it) }
            val before = isTicked(row.id)
                ?: throw AssertionError("Change logs lost change-logs-row-${row.id} ${row.text} before it was toggled; ${lastActionText(last)}")
            if (before == want) continue
            last = row
            toggleRow(row, want)
        }
        waitForIdle()
        if (!tagExists("change-logs-apply")) {
            throw AssertionError("Change logs closed before Apply; ${lastActionText(last)}")
        }
        return last
    }

    /** Scrolls [row] fully into view, presses its checkbox once, and checks the dialog is still open with it [want]ed. */
    private fun ComposeUiTest.toggleRow(row: DialogRow, want: Boolean) {
        val tag = "change-logs-check-${row.id}"
        try {
            // A row below the dialog's scroll area is scrolled to first: a click at its clipped position lands on
            // the scrim and dismisses the dialog.
            onNodeWithTag(tag, useUnmergedTree = true).performScrollTo()
            waitForIdle()
            waitUntil(timeoutMillis = CHANGE_LOGS_WAIT_MS) {
                onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()
                    ?.let { n -> n.boundsInWindow.width >= n.size.width - 1 && n.boundsInWindow.height >= n.size.height - 1 } == true
            }
            onNodeWithTag(tag, useUnmergedTree = true).performClick()
            var now: Boolean? = null
            waitUntil(timeoutMillis = CHANGE_LOGS_WAIT_MS) { now = isTicked(row.id); now == null || now == want }
            check(now != null) { "the dialog closed when it was pressed" }
        } catch (e: Throwable) {
            throw AssertionError(
                "Change logs: toggling change-logs-row-${row.id} ${row.text} to ${if (want) "ticked" else "unticked"} failed " +
                    "(Apply present: ${tagExists("change-logs-apply")})", e
            )
        }
    }
}
