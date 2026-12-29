package replay

import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import replay.ComposeInteractions.editCell
import org.junit.jupiter.api.Tag
import support.nodeText
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import support.runReplayUiTest

/**
 * Real-wiring end-to-end example: ME7 551M, KFMIOP screen. Mirror of [Med17KfmiopReplayTest].
 *
 * Expected values hand-derived from the XDF and stock BIN (never from MxT's own code):
 *
 *   8D0907551M-20190711.xdf, table "KFMIOP": y axis (RPM) mmedaddress=0x12B04,
 *   16 elements, 16-bit, mmedtypeflags=0x02 (LSB first), MATH equation 0.250000 * X.
 *   Header baseoffset=0, so 0x12B04 is the file offset.
 *
 *   xxd -s 0x12b04 -l 32 8D0907551M-0002.bin:
 *     e006 400b a00f 6013 c017 801b 401f 6027  e02e 0037 803e a046 204e 4056 c05d e065
 *   Element 12 (offset 0x12B04 + 12*2 = 0x12B1C) is 20 4e → raw 0x4E20 = 20000
 *   → 20000 * 0.25 = 5000.0 rpm (neighbours: [11]=0x46A0=18080→4520, [13]=0x5640=22080→5520).
 *
 *   Edit 5000 → 5200 rpm: 5200 / 0.25 = 20800 = 0x5140 → bytes 40 51 (LSB first).
 *   5200 keeps the axis strictly increasing (4520 < 5200 < 5520) and encodes exactly.
 *
 *   Changed for the KFZWOP/KFZWOP2 shared-axis resample fix: the same XDF reads KFZWOP and
 *   KFZWOP2's RPM breakpoints from 0x12B04 too (16 x u16, same storage), so the KFMIOP
 *   write confirmation (#133's single dialog) names both sharers, and confirming writes
 *   one batch that also resamples their z data onto the moved breakpoint.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class Me7KfmiopReplayTest : ReplayTestBase() {

    companion object {
        private const val KFMIOP_TITLE = "KFMIOP"
        private const val EDIT_INDEX = 12
        private const val STOCK_RPM = 5000.0
        private const val NEW_RPM = 5200.0
        /** File offset of y-axis element 12: 0x12B04 + 12*2 (see class KDoc). */
        private const val EDITED_ELEMENT_OFFSET = 0x12B1CL
        private val STOCK_BYTES = byteArrayOf(0x20, 0x4E)                 // 20000 LE
        private val EXPECTED_BYTES = byteArrayOf(0x40, 0x51)              // 20800 LE
        private const val CELL_TAG = "kfmiop-output-y_cell_0_$EDIT_INDEX"
    }

    @Test
    fun editWriteReparseShowsNewRpmOnKfmiopScreen() {
        val tune = loadTune(
            platform = EcuPlatform.ME7,
            xdfSource = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf"),
            binSource = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin"),
            profileResource = "/profiles/MBox.mxtprofile.json",
            xdfReady = { defs -> defs.any { it.tableName == KFMIOP_TITLE } },
            mapsReady = { maps ->
                maps.find { it.first.tableName == KFMIOP_TITLE }
                    ?.second?.yAxis?.getOrNull(EDIT_INDEX) == STOCK_RPM
            }
        )

        val kfmiop = assertNotNull(tune.findMap(KFMIOP_TITLE), "KFMIOP map missing after load")
        assertEquals(11, kfmiop.second.xAxis.size, "KFMIOP x-axis (load) breakpoints")
        assertEquals(16, kfmiop.second.yAxis.size, "KFMIOP y-axis (RPM) breakpoints")
        assertContentEquals(
            STOCK_BYTES, readBinBytes(tune.binFile, EDITED_ELEMENT_OFFSET, 2),
            "Stock bytes at y[$EDIT_INDEX] before the edit"
        )

        runReplayUiTest {
            setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }

            onNodeWithTag(CELL_TAG).assertTextEquals("5000.00")

            // The profile's targets, entered: a stored target alone does not put KFMIOP in the write.
            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("2550")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("1900")
            editCell(CELL_TAG, "5200")
            onNodeWithTag(CELL_TAG).assertTextEquals("5200.00")

            onNodeWithText("Write", substring = true).performClick()
            waitForIdle()
            // 100 % torque stood for 212.93 % load and now for 244.21 %, rl of 2550 mbar: x 0.872, and 600 Nm / 0.872 = 688.
            val question = "Are you sure you want to write KFMIOP, KFMIRL, KFMDS, KFMRES, KFMRESK, KFDMDARO, KFDMDADP, MDNORM, " +
                "KFMI_UM, KFZWOP, KFZWOP2, KFZW and KFZW2 to the binary? Written with it: KFMDS, KFMRES, KFMRESK, KFDMDARO and " +
                "KFDMDADP × 0.872, MDNORM 600 → 690 Nm. KFMI_UM (50 cell(s)) updates with KFMIOP."
            val asked = with(TunerSession404e) { allTexts() }
            assertTrue(question in asked, "the question: ${asked.filter { "to the binary" in it }}")
            onNodeWithTag("shared-axis-warning").assertExists()
            val affected = nodeText("shared-axis-affected-list")
            assertTrue(
                affected.contains("KFZWMS") && affected.contains("KFDZK") && affected.contains("KFSWKFZK"),
                "KFMIOP+KFZW write must list other KFZW sharers, got: $affected"
            )
            assertTrue(
                !affected.contains("KFZWOP") && !affected.contains("KFZWOP2") && !affected.contains("KFMDS") && !affected.contains("KFZW2"),
                "Maps already named in the question must not be listed again, got: $affected"
            )
            onNodeWithText("Write anyway").performClick()
            waitForIdle()

            assertContentEquals(
                EXPECTED_BYTES, readBinBytes(tune.binFile, EDITED_ELEMENT_OFFSET, 2),
                "Bytes on disk at y[$EDIT_INDEX] after the write"
            )

            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                tune.fixture.tables.find { it.first.tableName == KFMIOP_TITLE }
                    ?.second?.yAxis?.getOrNull(EDIT_INDEX) == NEW_RPM
            }

            waitForIdle()
            onNodeWithTag(CELL_TAG).assertTextEquals("5200.00")
        }
        // The write went into the draft; R0 is the stock BIN's bytes still.
        assertEquals(support.DraftTestCar.sha256(File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")), support.DraftTestCar.sha256(draftCar!!.r0), "R0 must stay the stock fixture")
    }
}
