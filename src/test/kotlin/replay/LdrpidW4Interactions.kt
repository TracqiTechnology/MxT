package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import ui.components.LocalFileChooser
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Screen steps of the LDRPID real-app workflow (W4), kept out of the shared replay helpers. */
@OptIn(ExperimentalTestApi::class)
object LdrpidW4Interactions {

    private const val LOAD_TIMEOUT_MS = 180_000L

    /** Applies the profile the user chooses on the Setup screen. */
    fun applyProfile(pair: LdrpidW4.Pair) {
        ReplayHarness.currentFixture().applyBundledProfile(pair.platform.profile)
    }

    /** A temporary directory holding copies of [logs]: what the tuner picks in the load dialog. */
    fun logDirectory(logs: List<File>): File {
        val dir = Files.createTempDirectory("mxt-w4-logs").toFile()
        for (log in logs) log.copyTo(File(dir, log.name))
        return dir
    }

    /** The whole app, as the window shows it. Raising [generation] closes it and opens it afresh. */
    fun ComposeUiTest.showApp(
        chooser: FakeFileChooser,
        generation: MutableState<Int>,
        clipboard: InMemoryClipboard = InMemoryClipboard(),
    ) {
        setContent {
            CompositionLocalProvider(
                LocalFileChooser provides chooser,
                LocalClipboardManager provides clipboard
            ) {
                key(generation.value) {
                    val navigation = remember { NavigationState() }
                    MxTAppWithCar(navigation)
                }
            }
        }
        waitForIdle()
    }

    fun ComposeUiTest.openLdrpid() {
        openStep(CalibrationStepId.BOOST_CONTROL)
    }

    private fun SemanticsNode.walk(visit: (SemanticsNode) -> Unit) {
        visit(this)
        children.forEach { it.walk(visit) }
    }

    private fun SemanticsNode.allText(): String {
        val text = StringBuilder()
        walk { node -> node.config.getOrNull(SemanticsProperties.Text)?.forEach { text.append(it.text) } }
        return text.toString()
    }

    fun ComposeUiTest.exists(tag: String): Boolean =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** The text drawn under [tag], or null when nothing carries the tag. */
    fun ComposeUiTest.textUnder(tag: String): String? =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()?.allText()

    /** The texts of every node tagged with [prefix], by tag. */
    private fun ComposeUiTest.textsByTag(prefix: String): Map<String, String> {
        val found = HashMap<String, String>()
        onRoot(useUnmergedTree = true).fetchSemanticsNode().walk { node ->
            val tag = node.config.getOrNull(SemanticsProperties.TestTag)
            if (tag != null && tag.startsWith(prefix)) found[tag] = node.allText()
        }
        return found
    }

    /** A MapTable's cells under [prefix], row by row, as the screen writes them. */
    fun ComposeUiTest.cells(prefix: String, rows: Int, cols: Int): List<List<String>> {
        val texts = textsByTag("$prefix-cell-")
        return List(rows) { r ->
            List(cols) { c -> texts["$prefix-cell-$r-$c"] ?: throw AssertionError("no cell $prefix-cell-$r-$c on screen") }
        }
    }

    /** Header texts of a MapTable (`prefix-x-i`) or cells of a MapAxis (`prefix_cell_0_i`). */
    fun ComposeUiTest.texts(tagStart: String, count: Int): List<String> {
        val found = textsByTag(tagStart)
        return List(count) { found["$tagStart$it"] ?: throw AssertionError("no $tagStart$it on screen") }
    }

    /**
     * The Measured view with the logs of [directory] in the car's revision: imported through "Import logs
     * into R0…" the first time, "Reload" afterwards; returns once the tables of that load are on screen. The old
     * load button is gone: the file dialog only imports.
     */
    fun ComposeUiTest.loadLogs(chooser: FakeFileChooser, directory: File, buttonText: String) {
        openView("Measured")
        // The expected tables are the means of the logged rows, so they are read as recorded, not at 20 °C.
        readBoostAsLogged()
        assertTrue(!exists("ldrpid-load-logs"), "a car's LDRPID reads its revision's logs and has no \"$buttonText\" button")
        with(RevisionLogsInteractions) {
            provideLogs(chooser, directory.listFiles()!!.filter { it.isFile }.toList())
        }
        waitUntil(timeoutMillis = LOAD_TIMEOUT_MS) {
            textUnder("ldrpid-log-status")?.startsWith("Error") == true || exists("ldrpid-linear-cell-0-0")
        }
        // What a revision load shows, counted from the files the test put in the directory: the tool's own line
        // "<n> logs from R0 · <rows> WOT rows", and no directory/status text (the old line named the folder).
        val files = directory.listFiles()!!.count { it.isFile }
        val noun = if (files == 1) "log" else "logs"
        assertEquals(null, textUnder("ldrpid-log-status"), "a revision load shows no status line, only an error would")
        val line = with(RevisionLogsInteractions) { toolLogsLabel() }
        assertTrue(Regex("$files $noun from Rev\\. 0 · [0-9,]+ WOT rows").matches(line ?: ""), "the tool's log-source line: $line")
    }

    /** Turns the "At 20 °C" option off, when it is on. */
    fun ComposeUiTest.readBoostAsLogged() {
        val toggle = hasTestTag("ldrpid-at-20c")
        val opened = onAllNodes(toggle).fetchSemanticsNodes().isEmpty()
        if (opened) {
            onNodeWithTag("ldrpid-options-toggle").performClick()
            waitForIdle()
        }
        if (onNode(toggle).fetchSemanticsNode().config.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On) {
            onNode(toggle).performClick()
            waitForIdle()
        }
        if (opened) {
            onNodeWithTag("ldrpid-options-toggle").performClick()
            waitForIdle()
        }
    }

    /** The one write button of KFLDRL and KFLDIMX. */
    private val writeButton = hasClickAction() and hasText("Write", substring = true) and
        !hasText("% run", substring = true) and hasAnyAncestor(hasTestTag("ldrpid-write-band"))

    fun ComposeUiTest.useExistingBoostLogs() {
        // Default band is Finish; no button click needed unless fixed-duty run was ticked on.
    }

    /** Waits until the write band offers [map] from the logs; without fixed-duty runs that is behind "Use these logs". */
    fun ComposeUiTest.awaitMapOffered(map: String, timeoutMillis: Long = 45_000) =
        waitUntil("Boost Control offers $map", timeoutMillis) {
            useExistingBoostLogs()
            exists("ldrpid-write-${map.lowercase()}-tick")
        }

    fun ComposeUiTest.ldrpidWriteOffered(): Boolean =
        onAllNodes(writeButton and isEnabled()).fetchSemanticsNodes().isNotEmpty()

    /** Ticks [map] in the write band and unticks the other one, so the button writes [map] alone. */
    fun ComposeUiTest.tickOnly(map: String) {
        useExistingBoostLogs()
        for (other in listOf("KFLDRL", "KFLDIMX")) {
            val tick = hasTestTag("ldrpid-write-${other.lowercase()}-tick")
            val node = onAllNodes(tick).fetchSemanticsNodes().firstOrNull() ?: continue
            val ticked = node.config.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On
            if (ticked != (other == map)) {
                onNode(tick).performClick()
                waitForIdle()
            }
        }
    }

    /** Ticks [map] alone and presses the write button. */
    fun ComposeUiTest.pressWrite(map: String) {
        tickOnly(map)
        onNode(writeButton).assertIsEnabled().performClick()
        waitForIdle()
    }

    /** What the write band says about the last write: "Written", the failure it names, or null. */
    fun ComposeUiTest.writeStatus(): String? {
        val text = onAllNodes(hasAnyAncestor(hasTestTag("ldrpid-write-band")), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
            .map { it.text }
        return if ("Written successfully" in text) "Written" else text.firstOrNull {
            it.startsWith("Write failed") || it == LdrpidW4.NOTHING_TO_WRITE
        }
    }

    /**
     * Writes [map] alone, or with its low-valve-lift [copy], confirms with "Yes" and returns what the band then says. The clock is held so the
     * success line cannot time out before it is read.
     */
    fun ComposeUiTest.write(map: String, copy: String? = null): String {
        pressWrite(map)
        val named = listOfNotNull(map, copy).joinToString(" and ")
        onNodeWithText("Are you sure you want to write $named to the binary?").assertExists()
        mainClock.autoAdvance = false
        try {
            onNodeWithText("Yes").performClick()
            mainClock.advanceTimeBy(500)
            return writeStatus() ?: "no status line after confirming Write $map"
        } finally {
            mainClock.autoAdvance = true
            waitForIdle()
        }
    }

    /** With no writable row the reason is visible without a Write button or confirmation. */
    fun ComposeUiTest.refusedWrite(map: String): String {
        tickOnly(map)
        onNode(writeButton).assertDoesNotExist()
        assertTrue(
            onAllNodes(hasText("Are you sure you want to write", substring = true)).fetchSemanticsNodes().isEmpty(),
            "Write $map asks to confirm although no row of these logs can be linearized"
        )
        return writeStatus() ?: "no status line after Write $map"
    }

    /** After its own write the screen drops the tables it built from the old BIN. */
    fun ComposeUiTest.awaitCleared() {
        waitUntil(timeoutMillis = 60_000) {
            onAllNodes(hasText(LdrpidW4.CLEARED), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
