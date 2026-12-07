package ui.screens.replay

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.parser.afrlog.AfrLogParser
import data.parser.bin.BinParser
import data.parser.me7log.OpenLoopLogParser
import data.preferences.mlhfm.MlhfmPreferences
import data.preferences.openloopfueling.OpenLoopFuelingLogFilterPreferences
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
 * Bug #15 follow-up: both "Write MLHFM" buttons of the Open Loop screen called
 * BinWriter.write with no catch, so a refusal was thrown out of the onClick and
 * the user saw nothing. Each must show the writer's reason and not touch the
 * BIN. Real wiring on ME7 551M with the committed ME7 and Zeitronix logs loaded
 * through the seams the load buttons' file dialogs call.
 *
 * Refusal: after the correction is on screen the temp BIN is cut to 82616
 * bytes. MLHFM's 512 x 16-bit z-data starts at 0x14254 = 82516
 * (8D0907551M-20190711.xdf), so only 100 of its 1024 bytes remain in the file.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ReplayOpenLoopWriteReasonTest : Me7RealWiringTestBase() {

    private val me7Log get() = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20190105_094614.csv")
    private val afrLog get() = File(PROJECT_ROOT, "example/me7/logs/ziet/zeitronix.csv")
    private lateinit var savedFilter: List<Double>

    @BeforeTest
    fun setFilter() {
        assertTrue(me7Log.isFile, "ME7 log fixture missing: ${me7Log.absolutePath}")
        assertTrue(afrLog.isFile, "Zeitronix fixture missing: ${afrLog.absolutePath}")
        val prefs = OpenLoopFuelingLogFilterPreferences
        savedFilter = listOf(
            prefs.minThrottleAngle, prefs.minRpm, prefs.minMe7Points.toDouble(),
            prefs.minAfrPoints.toDouble(), prefs.maxAfr
        )
        // The values OpenLoopReplayE2ETest uses for this log pair.
        prefs.minThrottleAngle = 80.0
        prefs.minRpm = 2000.0
        prefs.minMe7Points = 75
        prefs.minAfrPoints = 150
        prefs.maxAfr = 16.0
        // The 551M XDF carries two tables titled MLHFM; fall back to the single
        // one the app exposes, as OpenLoopReplayE2ETest does.
        if (MlhfmPreferences.getSelectedMap() == null) {
            MlhfmPreferences.setSelectedMap(
                BinParser.mapList.value.map { it.first }.single { it.tableName == "MLHFM" }
            )
        }
        val selected = MlhfmPreferences.getSelectedMap() ?: error("MLHFM not resolved")
        assertEquals(0x14254, selected.first.zAxis.address, "premise: MLHFM z address")
    }

    @AfterTest
    fun restoreFilter() {
        val prefs = OpenLoopFuelingLogFilterPreferences
        prefs.minThrottleAngle = savedFilter[0]
        prefs.minRpm = savedFilter[1]
        prefs.minMe7Points = savedFilter[2].toInt()
        prefs.minAfrPoints = savedFilter[3].toInt()
        prefs.maxAfr = savedFilter[4]
    }

    @Test
    fun refusedMlhfmTabWriteShowsTheWritersReason() = assertWriteShowsReason("MLHFM") {}

    @Test
    fun refusedCorrectionTabWriteShowsTheWritersReason() = assertWriteShowsReason("Correction") {
        onNode(hasText("Fit MLHFM") and hasClickAction()).performClick()
        waitForIdle()
    }

    private fun assertWriteShowsReason(tab: String, prepare: ComposeUiTest.() -> Unit) {
        var truncated = ""
        runDesktopComposeUiTest(width = 1600, height = 1200) {
            setContent { ui.screens.openloop.OpenLoopScreen() }
            OpenLoopLogParser.loadFile(me7Log)
            AfrLogParser.load(afrLog)
            // The top tab; the Correction tab's own "MLHFM" sub-tab appears only
            // after selecting it.
            val tabMatcher = hasText(tab) and hasClickAction()
            waitUntil(timeoutMillis = 300_000) {
                onAllNodes(tabMatcher and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            onNode(tabMatcher).performClick()
            val write = hasText("Write MLHFM to R1") and hasClickAction()
            waitUntil(timeoutMillis = 300_000) { onAllNodes(write).fetchSemanticsNodes().isNotEmpty() }
            prepare()

            RandomAccessFile(tempBinFile, "rw").use { it.setLength(82616) }
            truncated = sha256(tempBinFile)

            // Without the fix the writer's exception escapes the onClick and
            // can come back out of performClick/waitForIdle; swallow it here so
            // the failure reported is the missing reason on screen.
            runCatching {
                onNode(write).performClick()
                waitForIdle()
            }
            val shown = onAllNodes(hasText("Refusing to write 'MLHFM'", substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes()
            assertEquals(1, shown.size, "the screen must show the writer's reason \"Refusing to write 'MLHFM'\"")
            assertTrue(
                onAllNodes(hasText("outside the 82616-byte BIN", substring = true), useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty(),
                "reason must say the region is outside the 82616-byte BIN"
            )
        }
        assertEquals(truncated, sha256(tempBinFile), "a refused write must not touch the file")
    }
}
