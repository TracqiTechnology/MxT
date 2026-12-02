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
 * Refusals (hand-derived from 8D0907551M-20190711.xdf):
 *  - KFLDIMX z is 16-bit unsigned, 0.005 * X, so at most 65535 * 0.005 =
 *    327.675 %. With the "KFLDIMX Overhead (%)" setting at 2000 the suggestion
 *    is 21 x KFLDRL, far above it.
 *  - KFLDRL and KFPBRK: the temp BIN is cut to 4096 bytes after the analysis,
 *    so both tables lie outside the file.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ReplayOptimizerWriteReasonTest : Me7RealWiringTestBase() {

    private lateinit var logDir: File
    private var savedOverhead = 0.0
    private var savedTolerance = 0.0

    @BeforeTest
    fun prepareLog() {
        val log = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20180722_131032.csv")
        assertTrue(log.isFile, "ME7 log fixture missing: ${log.absolutePath}")
        logDir = kotlin.io.path.createTempDirectory("mxt-optimizer-logs").toFile()
        log.copyTo(File(logDir, log.name))
        savedOverhead = OptimizerPreferences.kfldimxOverheadPercent
        savedTolerance = OptimizerPreferences.mapToleranceMbar
        // This log has too few samples within the default 30 mbar of requested
        // boost for a KFPBRK suggestion (and its write button) to exist.
        OptimizerPreferences.mapToleranceMbar = 500.0
    }

    @AfterTest
    fun restore() {
        OptimizerPreferences.kfldimxOverheadPercent = savedOverhead
        OptimizerPreferences.mapToleranceMbar = savedTolerance
        if (::logDir.isInitialized) logDir.deleteRecursively()
    }

    @Test
    fun refusedKfldimxWriteShowsTheWritersReason() {
        OptimizerPreferences.kfldimxOverheadPercent = 2000.0
        val before = sha256(tempBinFile)
        onOptimizerTab("Boost Control") {
            clickAndExpectReason("Write KFLDIMX", "Refusing to write 'KFLDIMX'", "outside 16-bit unsigned range", "327.675")
        }
        assertEquals(before, sha256(tempBinFile), "a refused write must leave the BIN byte-identical")
    }

    @Test
    fun refusedKfldrlWriteShowsTheWritersReason() = assertTruncatedBinReason("Boost Control", "KFLDRL")

    @Test
    fun refusedKfpbrkWriteShowsTheWritersReason() = assertTruncatedBinReason("VE Model", "KFPBRK")

    private fun assertTruncatedBinReason(tab: String, table: String) {
        var truncated = ""
        onOptimizerTab(tab) {
            RandomAccessFile(tempBinFile, "rw").use { it.setLength(4096) }
            truncated = sha256(tempBinFile)
            clickAndExpectReason("Write $table", "Refusing to write '$table'", "outside the 4096-byte BIN")
        }
        assertEquals(truncated, sha256(tempBinFile), "a refused write must not touch the file")
    }

    private fun onOptimizerTab(tab: String, block: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = 1600, height = 1600) {
            setContent { ui.screens.optimizer.OptimizerScreen(preloadedLogDir = logDir) }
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
