package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import data.model.EcuPlatform
import org.junit.jupiter.api.io.TempDir
import replay.RevisionLogsInteractions.importOnTool
import support.TestCarFixture
import support.runReplayUiTest
import ui.components.FileChooser
import ui.components.LocalFileChooser
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.MxTTheme
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [importOnTool] returns this import's own answer from the real [ToolLogsBar] — never the previous import's
 * refusal or result, even when the file dialog holds back its answer (#283, #341).
 */
@OptIn(ExperimentalTestApi::class)
class RevisionLogsInteractionsTest {

    @TempDir
    lateinit var tmp: File

    private val me7Xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val me7Bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val validLogA = File("example/me7/logs/me7/log_typical_20180722_131032.csv")
    private val validLogB = File("example/me7/logs/me7/log_typical_20181230_101420.csv")

    /**
     * Wraps [FakeFileChooser] without changing it, optionally holding [openMultiple] on a latch
     * after recording the dialog title so the test proves [importOnTool] waits for the event-thread
     * import call to finish.
     */
    private class HoldingFileChooser(private val delegate: FakeFileChooser) : FileChooser by delegate {
        @Volatile
        var holdNextOpen: (() -> Unit)? = null

        override fun openMultiple(title: String, filter: ((String) -> Boolean)?): List<File> {
            val picked = delegate.openMultiple(title, filter)
            holdNextOpen?.also { holdNextOpen = null }?.invoke()
            return picked
        }
    }

    private fun withToolLogsBar(block: suspend androidx.compose.ui.test.SkikoComposeUiTest.(FakeFileChooser, HoldingFileChooser) -> Unit) {
        TestCarFixture(File(tmp, "store-${System.nanoTime()}")).use { fixture ->
            val opened = fixture.openCar(EcuPlatform.ME7, bin = me7Bin, xdf = me7Xdf, openDraft = false)
            fixture.controller.openRevision(0)
            val r0 = assertNotNull(opened.r0Bin)
            fixture.awaitCalibrationState { it.mapSource == r0 && it.tables.isNotEmpty() }

            val chooser = FakeFileChooser()
            val holding = HoldingFileChooser(chooser)
            runReplayUiTest {
                setContent {
                    fixture.ProvideKoin {
                        CompositionLocalProvider(LocalFileChooser provides holding) {
                            MxTTheme(darkTheme = true) {
                                val toolLogs = rememberToolLogs(LogTool.CLOSED_LOOP)
                                if (toolLogs != null) ToolLogsBar(toolLogs, facts = null)
                            }
                        }
                    }
                }
                waitForIdle()
                block(chooser, holding)
            }
        }
    }

    @Test
    fun `reimporting a previously refused file after fixing it returns the second import's answer`() = withToolLogsBar { chooser, holding ->
        val file = File(tmp, "reimport.csv").apply { writeText("not,a,valid,log\n1,2,3,4\n") }
        val first = importOnTool(chooser, listOf(file))
        assertEquals(1, first.size)
        assertTrue("reimport.csv" in first.single() && !first.single().startsWith("Imported "), "expected refusal, got $first")

        validLogA.copyTo(file, overwrite = true)
        val release = CountDownLatch(1)
        holding.holdNextOpen = {
            thread(isDaemon = true, name = "release-import-dialog") {
                Thread.sleep(150)
                release.countDown()
            }
            assertTrue(release.await(10, TimeUnit.SECONDS), "dialog hold released")
        }

        val second = importOnTool(chooser, listOf(file))
        assertEquals(listOf("Imported reimport.csv into Rev. 0"), second)
    }

    @Test
    fun `importing multiple files after a single refusal returns every new file's line`() = withToolLogsBar { chooser, holding ->
        val bad = File(tmp, "bad.csv").apply { writeText("not,a,valid,log\n1,2,3,4\n") }
        val first = importOnTool(chooser, listOf(bad))
        assertTrue("bad.csv" in first.single() && !first.single().startsWith("Imported "), "expected refusal, got $first")

        val a = validLogA.copyTo(File(tmp, "a.csv"), overwrite = true)
        val b = validLogB.copyTo(File(tmp, "b.csv"), overwrite = true)
        holding.holdNextOpen = { Thread.sleep(150) }

        val second = importOnTool(chooser, listOf(a, b))
        assertEquals(listOf("Imported a.csv into Rev. 0", "Imported b.csv into Rev. 0"), second)
    }

    @Test
    fun `importing the same accepted file again returns the already-in-revision answer`() = withToolLogsBar { chooser, holding ->
        val a = validLogA.copyTo(File(tmp, "repeat.csv"), overwrite = true)
        assertEquals(listOf("Imported repeat.csv into Rev. 0"), importOnTool(chooser, listOf(a)))

        holding.holdNextOpen = { Thread.sleep(150) }
        val second = importOnTool(chooser, listOf(a))
        assertEquals(listOf("repeat.csv is already in Rev. 0"), second)
    }
}
