package replay

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import data.parser.bin.BinParser
import replay.ComposeInteractions.clickWriteAndConfirm
import replay.ComposeInteractions.editCell
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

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
 *   KFZWOP2's RPM breakpoints from 0x12B04 too (16 x u16, same storage), so moving one of
 *   them now opens the "Shared breakpoints" confirmation naming both sharers, and the
 *   write lands on "Write All" as one batch that also resamples their z data.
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

        runComposeUiTest {
            setContent { ui.screens.kfmiop.KfmiopScreen() }

            onNodeWithTag(CELL_TAG).assertTextEquals("5000.00")

            editCell(CELL_TAG, "5200")
            onNodeWithTag(CELL_TAG).assertTextEquals("5200.00")

            clickWriteAndConfirm(
                "Write KFMIOP",
                "Are you sure you want to write KFMIOP to the binary?"
            )

            // Shared-axis resample fix: the RPM breakpoints at 0x12B04 are also KFZWOP's
            // and KFZWOP2's, so the write waits for the shared-axis confirmation.
            onNodeWithText("Shared breakpoints").assertExists()
            val sharedList = onNodeWithTag("kfmiop-shared-list").fetchSemanticsNode()
                .config[SemanticsProperties.Text].joinToString("") { it.text }
            val sharers = sharedList.substringAfter("also used by: ").substringBefore(". ")
                .split(", ").toSet()
            assertEquals(setOf("KFZWOP", "KFZWOP2"), sharers, "Sharers listed in: $sharedList")
            onNodeWithText("Write All").performClick()
            waitForIdle()

            assertContentEquals(
                EXPECTED_BYTES, readBinBytes(tune.binFile, EDITED_ELEMENT_OFFSET, 2),
                "Bytes on disk at y[$EDIT_INDEX] after the write"
            )

            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                BinParser.mapList.value.find { it.first.tableName == KFMIOP_TITLE }
                    ?.second?.yAxis?.getOrNull(EDIT_INDEX) == NEW_RPM
            }

            waitForIdle()
            onNodeWithTag(CELL_TAG).assertTextEquals("5200.00")
        }
    }
}
