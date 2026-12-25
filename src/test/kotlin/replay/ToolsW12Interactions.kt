package replay

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasNoClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import ui.components.FileChooser
import ui.components.LocalFileChooser
import java.io.File

/**
 * Helpers for the tool-screen replay tests (Logger, RAM sniffer, A2L→ECU, A2L→XDF).
 * Kept in their own file so the shared replay helpers stay untouched.
 */

/**
 * Stands in for the native file dialog: returns the path a user would have picked, which
 * is what the AWT dialog's OK handler receives. [openAnswers] / [saveAnswers] are consumed
 * in order, one per dialog the screen opens; an exhausted queue fails the test loudly
 * rather than answering "cancel".
 */
class FakeFileChooser(
    openAnswers: List<File> = emptyList(),
    saveAnswers: List<File> = emptyList(),
    directoryAnswers: List<File> = emptyList(),
) : FileChooser {
    private val opens = ArrayDeque(openAnswers)
    private val saves = ArrayDeque(saveAnswers)
    private val directories = ArrayDeque(directoryAnswers)
    val openTitles = mutableListOf<String>()
    val saveTitles = mutableListOf<String>()
    val saveSuggestions = mutableListOf<String?>()
    val directoryTitles = mutableListOf<String>()

    private val multiples = ArrayDeque<List<File>>()

    fun queueOpen(file: File) = opens.addLast(file)

    /** The answer to the next multi-select dialog ("Import logs into R0"): every file the user ticks. */
    fun queueOpenMultiple(files: List<File>) = multiples.addLast(files)
    fun queueSave(file: File) = saves.addLast(file)
    fun queueDirectory(dir: File) = directories.addLast(dir)

    override fun open(title: String, filter: ((String) -> Boolean)?): File {
        openTitles += title
        val file = opens.removeFirstOrNull() ?: error("Unexpected open dialog \"$title\": no answer queued")
        if (filter != null) {
            kotlin.test.assertTrue(filter(file.name), "Dialog \"$title\" filter must accept ${file.name}")
        }
        return file
    }

    override fun openMultiple(title: String, filter: ((String) -> Boolean)?): List<File> {
        if (multiples.isEmpty()) return listOf(open(title, filter))
        openTitles += title
        val files = multiples.removeFirst()
        if (filter != null) for (f in files) {
            kotlin.test.assertTrue(filter(f.name), "Dialog \"$title\" filter must accept ${f.name}")
        }
        return files
    }

    override fun save(title: String, suggestedName: String?): File {
        saveTitles += title
        saveSuggestions += suggestedName
        return saves.removeFirstOrNull() ?: error("Unexpected save dialog \"$title\": no answer queued")
    }

    override fun openDirectory(title: String, initialDirectory: File?): File {
        if (directories.isEmpty()) return open(title)
        directoryTitles += title
        return directories.removeFirst()
    }
}

/** Sets [content] with [chooser] installed as the screens' file picker and an isolated Koin scope. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.setContentWithChooser(chooser: FileChooser, content: @Composable () -> Unit) {
    val active = ReplayHarness.activeFixture
    setContent {
        val fixture = active ?: remember { support.TestCarFixture() }
        if (active == null) {
            DisposableEffect(fixture) {
                onDispose { fixture.close() }
            }
        }
        fixture.ProvideKoin {
            CompositionLocalProvider(LocalFileChooser provides chooser) { content() }
        }
    }
}

/** Every text currently on screen (own text of every node, merged tree), joined by newlines. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.screenText(): String {
    val out = mutableListOf<String>()
    fun walk(n: SemanticsNode) {
        n.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }?.let { out += it }
        n.config.getOrNull(SemanticsProperties.EditableText)?.text?.let { out += "[field: $it]" }
        n.children.forEach(::walk)
    }
    walk(onRoot(useUnmergedTree = true).fetchSemanticsNode())
    return out.joinToString("\n")
}

/** True when any node's text contains [text] (use for status lines that accumulate). */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.hasTextOnScreen(text: String): Boolean =
    onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

/** Waits until [text] is on screen; on timeout fails showing everything that is. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.awaitText(text: String, timeoutMs: Long = 30_000L) {
    try {
        waitUntil(timeoutMillis = timeoutMs) { hasTextOnScreen(text) }
    } catch (e: Throwable) {
        throw AssertionError("Timed out waiting for \"$text\" on screen. Screen shows:\n${screenText().lines().take(70).joinToString("\n")}", e)
    }
}

/** Fails with the whole screen text when [text] is not shown. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.assertShows(text: String) {
    if (!hasTextOnScreen(text)) throw AssertionError("Expected \"$text\" on screen. Screen shows:\n${screenText().lines().take(70).joinToString("\n")}")
}

/** Fails with the whole screen text when [text] is shown. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.assertNotShown(text: String) {
    if (hasTextOnScreen(text)) throw AssertionError("Did not expect \"$text\" on screen. Screen shows:\n${screenText().lines().take(70).joinToString("\n")}")
}

/** Types [text] into the text field whose label or accessible name is [label] (replacing its content). */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.typeInto(label: String, text: String) {
    onNode(hasSetTextAction() and (hasText(label) or hasContentDescription(label))).performTextReplacement(text)
    waitForIdle()
}

/** Clicks the node with exactly [text], scrolling it into view first when it sits in a scrollable column. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.click(text: String) {
    val node = onNodeWithText(text)
    try {
        node.performScrollTo()
    } catch (_: AssertionError) {
        // not inside a scrollable container: already in view
    }
    node.performClick()
    waitForIdle()
}

/**
 * The texts of the row (siblings in the unmerged tree) that holds the text node [firstCell],
 * in left-to-right order. Scrolls the lazy list so the row is composed first.
 */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.rowTexts(firstCell: String, cells: Int = 4): List<String> {
    val cell = onNode(hasText(firstCell) and hasNoClickAction(), useUnmergedTree = true)
    try {
        cell.fetchSemanticsNode()
    } catch (_: AssertionError) {
        onNode(hasScrollAction()).performScrollToNode(hasText(firstCell))
        waitForIdle()
    }
    val parent = onNode(hasText(firstCell) and hasNoClickAction(), useUnmergedTree = true)
        .fetchSemanticsNode().parent ?: error("Text \"$firstCell\" has no row")
    val texts = parent.children.map { n ->
        n.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text } ?: ""
    }
    // A Row has no semantics of its own, so the cells of consecutive rows are siblings:
    // the row is the [cells] texts that start at the first cell.
    val start = texts.indexOf(firstCell)
    check(start >= 0) { "\"$firstCell\" not among ${texts.take(12)}" }
    return texts.subList(start, minOf(start + cells, texts.size))
}
