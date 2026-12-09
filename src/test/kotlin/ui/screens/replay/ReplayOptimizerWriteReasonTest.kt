package ui.screens.replay

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.preferences.optimizer.OptimizerPreferences
import org.junit.jupiter.api.Tag
import support.Me7RealWiringTestBase
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Bug #15 follow-up: the Optimizer's three single-map write buttons called
 * BinWriter.write with no catch, so a refusal was thrown out of the onClick and
 * the user saw nothing. Each must show the writer's reason and leave the BIN
 * byte-identical. Real wiring on ME7 551M, a real committed ME7 log loaded
 * through the screen's preloadedLogDir seam, production buttons found by text.
 *
 * Refusals: the temp BIN is cut to 4096 bytes after the analysis, so KFLDIMX
 * (z 0x1D65C) and KFPBRK lie outside the file. KFLDRL has no button: its x axis
 * is the controller duty (x units "%" in 8D0907551M-20190711.xdf), which WOT
 * logs cannot calibrate (ME7 FR, me7-raw.txt :144430-144442).
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ReplayOptimizerWriteReasonTest : Me7RealWiringTestBase() {

    private lateinit var logDir: File
    private var savedTolerance = 0.0
    private var savedKfurl: data.preferences.MapPreference.State? = null

    @BeforeTest
    fun prepareLog() {
        val log = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20180722_131032.csv")
        assertTrue(log.isFile, "ME7 log fixture missing: ${log.absolutePath}")
        logDir = kotlin.io.path.createTempDirectory("mxt-optimizer-logs").toFile()
        log.copyTo(File(logDir, log.name))
        savedTolerance = OptimizerPreferences.mapToleranceMbar
        // This log has too few samples within the default 30 mbar of requested
        // boost for a KFPBRK suggestion (and its write button) to exist.
        OptimizerPreferences.mapToleranceMbar = 500.0
        // #253: the 551M XDF holds KFURL twice; with none assigned the Optimizer withholds KFPBRK. The stock BIN
        // (not the 5120 hPa one) takes the table that is not the "2x value" one.
        savedKfurl = data.preferences.kfurl.KfurlPreferences.snapshotState()
        data.preferences.kfurl.KfurlPreferences.setSelectedMap(
            data.parser.bin.BinParser.mapList.value.map { it.first }
                .single { it.tableName == "KFURL" && "2x value" !in it.tableDescription }
        )
    }

    @AfterTest
    fun restore() {
        OptimizerPreferences.mapToleranceMbar = savedTolerance
        // Restore the exact prior assignment, including none: a KFURL left selected leaks into the next test (#315).
        savedKfurl?.let { data.preferences.kfurl.KfurlPreferences.restoreState(it) }
        if (::logDir.isInitialized) logDir.deleteRecursively()
    }

    @Test
    fun refusedKfldimxWriteShowsTheWritersReason() = assertTruncatedBinReason("Boost Control", "KFLDIMX")

    @Test
    fun noKfldrlWriteIsOfferedForADutyAxis() = onOptimizerTab("Boost Control") {
        onAllNodes(hasText("Write KFLDRL to R1") and hasClickAction()).fetchSemanticsNodes()
            .let { assertTrue(it.isEmpty(), "a KFLDRL write is offered although KFLDRL's x axis is the controller duty") }
        onNode(hasText("No KFLDRL suggestion: its x axis is the controller duty ldtvr_w (%)", substring = true))
            .assertExists()
    }

    @Test
    fun refusedKfpbrkWriteShowsTheWritersReason() = assertTruncatedBinReason("VE Model", "KFPBRK")

    private fun assertTruncatedBinReason(tab: String, table: String) {
        var truncated = ""
        onOptimizerTab(tab) {
            RandomAccessFile(tempBinFile, "rw").use { it.setLength(4096) }
            truncated = sha256(tempBinFile)
            clickAndExpectReason("Write $table to R1", "Refusing to write '$table'", "outside the 4096-byte BIN")
        }
        assertEquals(truncated, sha256(tempBinFile), "a refused write must not touch the file")
    }

    private fun onOptimizerTab(tab: String, block: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = 1600, height = 1600) {
            replay.CarLogs.open(logDir.listFiles()!!.filter { it.isFile }.sortedBy { it.name })
            setContent { ui.screens.optimizer.OptimizerScreen() }
            val tabMatcher = hasText(tab) and hasClickAction()
            waitUntil(timeoutMillis = 45_000) { onAllNodes(tabMatcher).fetchSemanticsNodes().isNotEmpty() }
            onNode(tabMatcher).performClick()
            waitForIdle()
            block()
        }

    private fun ComposeUiTest.clickAndExpectReason(button: String, vararg reason: String) {
        onNode(hasText(button) and hasClickAction()).assertExists("premise: the '$button' button is on screen")
        // Without the fix the writer's exception escapes the onClick and can
        // come back out of performClick/waitForIdle; swallow it here so the
        // failure reported is the missing reason on screen.
        runCatching {
            onNode(hasText(button) and hasClickAction()).performScrollTo().performClick()
            waitForIdle()
        }
        val shown = onAllNodes(hasText(reason.first(), substring = true), useUnmergedTree = true)
            .fetchSemanticsNodes()
        assertEquals(1, shown.size, "after '$button' the screen must show the reason \"${reason.first()}\"")
        for (part in reason) {
            onAllNodes(hasText(part, substring = true), useUnmergedTree = true).fetchSemanticsNodes()
                .let { assertTrue(it.isNotEmpty(), "reason must contain \"$part\"") }
        }
    }
}
