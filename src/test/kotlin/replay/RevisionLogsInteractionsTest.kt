package replay

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import replay.RevisionLogsInteractions.importOnTool
import java.io.File
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import support.runReplayUiTest

/**
 * [importOnTool] must return the result lines of the import it started, not whatever the tool showed before (#283).
 *
 * The stand-in tool below behaves like the logs bar on a slow CI machine: clicking "Import" opens the file dialog
 * at once, but the tool replaces its result lines only 150 ms later, from another thread, so for that time the
 * previous import's lines are still on screen. `waitForIdle()` does not wait for that.
 */
@OptIn(ExperimentalTestApi::class)
class RevisionLogsInteractionsTest {

    /** A tool with the logs bar's tags and result texts ("Imported <name> into R0", "<name> is already in R0"). */
    private class SlowTool(val chooser: FakeFileChooser, initial: List<String>, val delayMs: Long = 150) {
        var results by mutableStateOf(initial)
        private val imported = mutableSetOf<String>()

        init {
            initial.filter { it.startsWith("Imported ") }.forEach { imported += it.removePrefix("Imported ").substringBefore(" into") }
        }

        fun clicked() {
            val picked = chooser.openMultiple("Import logs into Rev. 0")
            val lines = picked.map { f ->
                if (f.name.startsWith("old")) "Refused ${f.name}: a ME7Logger CSV file."
                else if (!imported.add(f.name)) "${f.name} is already in Rev. 0"
                else "Imported ${f.name} into Rev. 0"
            }
            thread { Thread.sleep(delayMs); results = lines }
        }
    }

    private fun run(initial: List<String>, files: List<String>, prepare: (SlowTool) -> Unit = {}): List<String> {
        var returned = emptyList<String>()
        runReplayUiTest {
            val chooser = FakeFileChooser()
            val tool = SlowTool(chooser, initial)
            prepare(tool)
            setContent {
                Column {
                    Text("Import logs into Rev. 0…", Modifier.testTag("tool-logs-import").clickable { tool.clicked() })
                    tool.results.forEach { Text(it, Modifier.testTag("tool-logs-import-result")) }
                }
            }
            returned = importOnTool(chooser, files.map { File(it) })
        }
        return returned
    }

    @Test
    fun `waits for this import's results when the previous import's one line is still on screen`() {
        val results = run(listOf("Refused old.csv: a ME7Logger CSV file."), listOf("a.csv", "b.csv"))
        assertEquals(listOf("Imported a.csv into Rev. 0", "Imported b.csv into Rev. 0"), results)
    }

    @Test
    fun `waits when the previous import left as many lines as this one has files`() {
        val results = run(listOf("Refused old.csv: a ME7Logger CSV file."), listOf("a.csv"))
        assertEquals(listOf("Imported a.csv into Rev. 0"), results)
    }

    @Test
    fun `waits for the already-in answer when the same file is imported again`() {
        val results = run(listOf("Imported a.csv into Rev. 0"), listOf("a.csv"))
        assertEquals(listOf("a.csv is already in Rev. 0"), results)
    }
}
