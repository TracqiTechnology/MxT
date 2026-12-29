package ui.screens.kfmirl

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.geometry.Size
import data.model.EcuPlatform
import org.junit.jupiter.api.Tag
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runSkikoComposeUiTest

/**
 * Real-wiring E2E reproduction for the KFMIRL inverse bug on MED17 404E.
 *
 * Bug: KFMIRL was computed as a cubic, index-paired, clamped inverse of KFMIOP.
 * Stock 404E KFMIRL keeps rising past KFMIOP's 260 % load top — (750 rpm, 100 %
 * torque) = 409.41 % load (raw 17468 * 0.0234375) — while the old code clamped
 * the whole past-top region to 259.99. Expected values decoded from stock BIN
 * bytes and hand arithmetic, never from MxT's own inverse.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
@RequiresPrivateTestData
class Med17KfmirlRealWiringE2ETest : KfmirlRealWiringTestBase(
    platform = EcuPlatform.MED17,
    // Private fixtures (#122): installed into example/med17 by installPrivateTestData;
    // ReplayFixtures.require skips (or fails under MXT_REPLAY_STRICT) when absent.
    xdfProvider = { PrivateTestData.file("example/med17/404E/404E_normal.xdf") },
    binProvider = { PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin") },
    profileResource = "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json"
) {
    companion object {
        /** "Tgt filling" z region: XDF address 0x9CFEFA − base offset 0x980000. */
        private const val KFMIRL_Z_OFFSET = 0x4FEFAL
        private const val COLS = 14
    }

    @Test
    fun `calculated table shows stock past-top values and a load request typed on it is written`() = runSkikoComposeUiTest(size = Size(1800f, 1400f)) {
        openKfmirl("KFLMIRL")

        // The calculated inverse must preserve the stock past-top cells, not clamp them to KFMIOP's 259.99 load top.
        onNodeWithTag("kfmirl-calculated-cell-0-13").assertTextEquals("409.41") // raw 17468 * 0.0234375; old code: 259.99
        onNodeWithTag("kfmirl-calculated-cell-0-10").assertTextEquals("351.3") // raw 14989 * 0.0234375

        // A load request typed on the screen is what gets written; the others stay calculated. 250.0 / 0.0234375 = raw 10666.67.
        val cell = onNodeWithTag("kfmirl-calculated-cell-0-8")
        cell.performClick()
        cell.performClick()
        val editor = onNode(hasSetTextAction() and isFocused())
        editor.performTextReplacement("250.00")
        editor.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithTag("kfmirl-reset").assertExists()
        onNodeWithTag("kfmirl-calculated-cell-0-10").assertTextEquals("351.3")

        onNodeWithText("Write KFLMIRL to Rev. 1").performClick()
        onNodeWithText("Yes").performClick()
        waitForIdle()
        val written = readU16s(tempBinFile, KFMIRL_Z_OFFSET, COLS)
        assertTrue(abs(written[8] - 10667) <= 1, "250 % typed for (750 rpm, 70 %), raw ${written[8]}")
        assertEquals(14989, written[10], "(750, 90 %) past-top must stay stock")
    }

    @Test
    fun `write persists the ECU-style inverse to disk and the re-parse shows it`() = runSkikoComposeUiTest(size = Size(1800f, 1400f)) {
        openKfmirl("KFLMIRL")
        moveARequestRpmBreakpoint()

        // The RPM edit makes the inverse ready to write.
        onNodeWithText("Write KFLMIRL to Rev. 1").performClick()
        onNodeWithText("Are you sure you want to write KFLMIRL to the binary?").assertExists()
        onNodeWithText("Yes").performClick()
        waitForIdle()

        // Bytes on disk, row 750 rpm. Preserved cells byte-identical to stock:
        // col 0 (raw 0), past-top raws 12949 (80 %), 14989 (90 %), 17468 (100 %).
        val stockRow0 = readU16s(stockBinFile, KFMIRL_Z_OFFSET, COLS)
        val writtenRow0 = readU16s(tempBinFile, KFMIRL_Z_OFFSET, COLS)
        assertEquals(stockRow0[0], writtenRow0[0], "col 0 (0 % torque) must stay stock")
        assertEquals(12949, writtenRow0[9], "(750, 80 %) past-top must stay stock")
        assertEquals(14989, writtenRow0[10], "(750, 90 %) past-top must stay stock")
        assertEquals(17468, writtenRow0[13], "(750, 100 %) past-top must stay stock")
        // Computed cell (750 rpm, 60 % torque): hand linear inverse of the stock
        // torque row = 222.2968 % load -> raw 222.2968 / 0.0234375 = 9485 (±1 LSB).
        assertTrue(
            abs(writtenRow0[7] - 9485) <= 1,
            "(750, 60 %) must be the linear inverse raw ~9485, got ${writtenRow0[7]}"
        )

        // The app's own re-parse (BinParser.init collector on writeEvents) must
        // refresh what the screens show to match the bytes on disk.
        session.awaitShownMatchesDisk()
        // The written raw was hand-bounded to 9485 ±1 above; the UI must show
        // exactly what landed on disk (stock showed 222.61 here).
        val writtenLoad = writtenRow0[7] * 0.0234375
        waitUntil(timeoutMillis = 30_000) {
            session.fixture.tables.find { it.first.tableName == "Tgt filling" }
                ?.second?.zAxis?.getOrNull(0)?.getOrNull(7)
                ?.let { abs(it - writtenLoad) < 1e-6 } == true
        }
        waitForIdle()
        onNodeWithTag("kfmirl-calculated-cell-0-13").assertTextEquals("409.41") // preserved past-top survives the round trip
        onNodeWithTag("kfmirl-calculated-cell-0-7")
            .assertTextEquals(java.text.DecimalFormat("#.##", java.text.DecimalFormatSymbols(java.util.Locale.ROOT)).format(writtenLoad))
    }
}
