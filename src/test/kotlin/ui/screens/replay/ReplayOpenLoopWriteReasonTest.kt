package ui.screens.replay

import replay.FuelingBandTestHelpers.writeButtonMatcher
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.performClick
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import support.Me7RealWiringTestBase
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import support.runDesktopComposeUiTest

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

    private val me7Log get() = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20181230_101420.csv")
    private val afrLog get() = File(PROJECT_ROOT, "example/me7/logs/ziet/zeitronix.csv")

    @BeforeTest
    fun setFilter() {
        assertTrue(me7Log.isFile, "ME7 log fixture missing: ${me7Log.absolutePath}")
        assertTrue(afrLog.isFile, "Zeitronix fixture missing: ${afrLog.absolutePath}")
        // The values OpenLoopReplayE2ETest uses for this log pair.
        fixture.settings.saveOpenLoopSettings(
            fixture.settings.loadOpenLoopSettings().copy(
                minThrottleAngle = 80.0,
                minRpm = 2000.0,
                minMe7Points = 75,
                minAfrPoints = 150,
                maxAfr = 16.0,
            )
        )
        // The 551M XDF carries two tables titled MLHFM; fall back to the single
        // one the app exposes, as OpenLoopReplayE2ETest does.
        if (selectedMap(CalibrationMapSlot.MLHFM) == null) {
            selectMap(
                CalibrationMapSlot.MLHFM,
                fixture.tables.map { it.first }.single { it.tableName == "MLHFM" }
            )
        }
        val selected = selectedMap(CalibrationMapSlot.MLHFM) ?: error("MLHFM not resolved")
        assertEquals(0x14254, selected.first.zAxis.address, "premise: MLHFM z address")
    }

    @Test
    fun refusedMlhfmViewWriteShowsTheWritersReason() = assertWriteShowsReason("MLHFM") {}

    /** The same band from the Correction view, with a fitted curve. */
    @Test
    fun refusedWriteOfAFittedCurveShowsTheWritersReason() = assertWriteShowsReason("MLHFM") {
        onNode(hasText("Fit MLHFM") and hasClickAction()).performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag("maf-tab-1").performClick()
        waitForIdle()
    }

    private fun assertWriteShowsReason(tab: String, prepare: ComposeUiTest.() -> Unit) {
        var truncated = ""
        runDesktopComposeUiTest(width = 1600, height = 1200) {
            replay.CarLogs.open(listOf(me7Log, afrLog), fixture = fixture)
            setFixtureContent { ui.screens.maf.MafScreen() }
            // The top tab; the Correction tab's own "MLHFM" sub-tab appears only
            // after selecting it.
            val tabMatcher = hasText(tab) and hasClickAction()
            waitUntil(timeoutMillis = 300_000) {
                onAllNodes(tabMatcher and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            onNode(tabMatcher).performClick()
            val write = writeButtonMatcher("maf-write-band")
            // The band is on screen from the start; its button enables once there is a correction to write.
            waitUntil(timeoutMillis = 300_000) { onAllNodes(write and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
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
            // One write carries every changed map; the writer refuses it whole and names KFMLDMX, whose x-axis at
            // 0x1BA76 lies past the truncated end (0x142B8).
            val shown = onAllNodes(hasText("Refusing to write 'KFMLDMX'", substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes()
            assertEquals(1, shown.size, "the screen must show the writer's reason \"Refusing to write 'KFMLDMX'\"")
            assertTrue(
                onAllNodes(hasText("outside the 82616-byte BIN", substring = true), useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty(),
                "reason must say the region is outside the 82616-byte BIN"
            )
        }
        assertEquals(truncated, sha256(tempBinFile), "a refused write must not touch the file")
    }
}
