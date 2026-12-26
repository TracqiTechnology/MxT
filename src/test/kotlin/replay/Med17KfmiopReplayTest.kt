package replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import data.model.EcuPlatform
import replay.ComposeInteractions.editCell
import org.junit.jupiter.api.Tag
import java.io.File
import support.PrivateTestData
import support.RequiresPrivateTestData
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import support.runReplayUiTest

/**
 * Real-wiring end-to-end example: MED17 404E, KFMIOP (KFLMIOP) screen.
 *
 * Full recipe: load the real XDF+BIN through the app wiring → verify the shown value →
 * edit one cell on screen → Write → Yes → verify the exact bytes on disk → verify the
 * value the background re-parse publishes → verify the screen shows the re-parsed value.
 *
 * Expected values are hand-derived from the XDF definition and the stock BIN, never from
 * MxT's own parser/writer (see TESTING.md, "Where expected values come from"):
 *
 *   404E_normal.xdf, table "Opt eng tq" (KFMIOP): the output RPM (y) axis is linked
 *   (embedinfo type=3) to table "Opt eng tq y nmot_w(1/min)", whose z data is
 *   mmedaddress=0x9CFCBE, 16 elements, 16-bit, LSB-first (header DEFAULTS lsbfirst=1),
 *   MATH equation X*0.25. Header BASEOFFSET offset=9961472 subtract=1, so the file
 *   offset is 0x9CFCBE - 9961472 = 0x4FCBE.
 *
 *   xxd -s 0x4fcbe -l 32 MED17_1_62_STOCK.bin:
 *     b80b 480d a00f 8813 7017 581b 401f 1027  e0 2e b036 803e 5046 f055 c05d 9065 606d
 *   Element 12 (offset 0x4FCBE + 12*2 = 0x4FCD6) is f0 55 → raw 0x55F0 = 22000
 *   → 22000 * 0.25 = 5500.0 rpm (neighbours: [11]=0x4650=18000→4500, [13]=0x5DC0=24000→6000).
 *
 *   Edit 5500 → 5000 rpm: 5000 / 0.25 = 20000 = 0x4E20 → bytes 20 4e (LSB first).
 *   5000 keeps the axis strictly increasing (4500 < 5000 < 6000) and encodes exactly.
 */
@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
@Tag("replay")
class Med17KfmiopReplayTest : ReplayTestBase() {

    companion object {
        private const val KFMIOP_TITLE = "Opt eng tq"
        private const val EDIT_INDEX = 12
        private const val STOCK_RPM = 5500.0
        private const val NEW_RPM = 5000.0
        /** File offset of y-axis element 12: 0x9CFCBE - 9961472 + 12*2 (see class KDoc). */
        private const val EDITED_ELEMENT_OFFSET = 0x4FCD6L
        private val STOCK_BYTES = byteArrayOf(0xF0.toByte(), 0x55)        // 22000 LE
        private val EXPECTED_BYTES = byteArrayOf(0x20, 0x4E)              // 20000 LE
        private const val CELL_TAG = "kfmiop-output-y_cell_0_$EDIT_INDEX"
    }

    @Test
    fun editWriteReparseShowsNewRpmOnKfmiopScreen() {
        val tune = loadTune(
            platform = EcuPlatform.MED17,
            // Private MED17 fixtures: installPrivateTestData copies them here from
            // me7-internal; PrivateTestData skips the test when they are not installed.
            xdfSource = PrivateTestData.file("example/med17/404E/404E_normal.xdf"),
            binSource = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin"),
            profileResource = "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json",
            xdfReady = { defs -> defs.any { it.tableName == KFMIOP_TITLE } },
            mapsReady = { maps ->
                maps.find { it.first.tableName == KFMIOP_TITLE }
                    ?.second?.yAxis?.getOrNull(EDIT_INDEX) == STOCK_RPM
            }
        )

        // The real parse must agree with the hand derivation before anything is edited.
        val kfmiop = assertNotNull(tune.findMap(KFMIOP_TITLE), "KFMIOP map missing after load")
        assertEquals(14, kfmiop.second.xAxis.size, "KFMIOP x-axis (load) breakpoints")
        assertEquals(16, kfmiop.second.yAxis.size, "KFMIOP y-axis (RPM) breakpoints")
        assertContentEquals(
            STOCK_BYTES, readBinBytes(tune.binFile, EDITED_ELEMENT_OFFSET, 2),
            "Stock bytes at y[$EDIT_INDEX] before the edit"
        )

        runReplayUiTest {
            setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }

            // 1. Shown output comes from the real parse.
            onNodeWithTag(CELL_TAG).assertTextEquals("5500.00")

            // 2. Edit the cell on screen.
            editCell(CELL_TAG, "5000")
            onNodeWithTag(CELL_TAG).assertTextEquals("5000.00")

            // 3. Write through the production dialog.
            writePage(label = "Write 2 maps to Rev. 1") {
                onNodeWithText("Are you sure you want to write KFLMIOP and KFLMIRL to the binary?").assertExists()
                onNode(hasTestTag("write-confirm-yes") and hasText("Yes")).assertExists()
            }

            // 4. Exact hand-derived bytes on disk.
            assertContentEquals(
                EXPECTED_BYTES, readBinBytes(tune.binFile, EDITED_ELEMENT_OFFSET, 2),
                "Bytes on disk at y[$EDIT_INDEX] after the write"
            )

            // 5. The write event makes StoreCalibrationRepository re-parse from disk.
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                tune.fixture.tables.find { it.first.tableName == KFMIOP_TITLE }
                    ?.second?.yAxis?.getOrNull(EDIT_INDEX) == NEW_RPM
            }

            // 6. The screen recomposed from the re-parsed map list, not from stale state.
            waitForIdle()
            onNodeWithTag(CELL_TAG).assertTextEquals("5000.00")
        }
    }
}
