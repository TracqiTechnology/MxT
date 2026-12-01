package ui.screens.kfmirl

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import data.parser.bin.BinParser
import org.junit.jupiter.api.Tag
import java.io.File
import replay.ReplayFixtures
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Real-wiring E2E reproduction for the KFMIRL inverse bug on ME7 551M.
 *
 * Bug: KFMIRL was computed as a cubic, index-paired, clamped inverse of KFMIOP.
 * Stock 551M holds raw 8149 (190.99 % load) past each row's top torque — NOT
 * KFMIOP's load-axis top raw 8160 (191.25) that the old clamp produced — and the
 * 7000 rpm row has no KFMIOP row at all (KFMIOP ends at 6520): stock keeps its
 * own empirical values there, while index pairing was off by +5..16 points.
 * Expected values decoded from stock BIN bytes, never from MxT's own inverse.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class KfmirlRealWiringE2ETest : KfmirlRealWiringTestBase(
    platform = EcuPlatform.ME7,
    // 551M fixtures are public, in-repo files; ReplayFixtures resolves them from
    // the Gradle test working directory.
    xdfProvider = { ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf") },
    binProvider = { ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin") },
    profileResource = "/profiles/MBox.mxtprofile.json"
) {
    companion object {
        /** KFMIRL z region in the 551M BIN (16 rows × 12 cols, u16 LE, row-major). */
        private const val KFMIRL_Z_OFFSET = 0x14BEEL
        private const val COLS = 12
    }

    @Test
    fun `calculated table preserves the stock past-top and 7000 rpm values`() = runComposeUiTest {
        setContent { KfmirlScreen() }

        onNodeWithText("KFMIRL (Comparison)").performClick()
        waitForIdle()
        // (440 rpm, 60.01 % torque) is past the row's KFMIOP max torque 55.76:
        // stock raw 8149 * 0.023438 = 190.99.. -> rendered "191".
        // Old code clamped to the load-axis top 191.25 -> rendered "191.25".
        onNodeWithTag("kfmirl-calculated-cell-0-7").performScrollTo()
            .assertTextEquals("191")
        // 7000 rpm row (no KFMIOP row): stock (7000, 20 %) raw 1296 * 0.023438
        // = 30.38. Old index pairing used the 6520 row's inverse instead.
        onNodeWithTag("kfmirl-calculated-cell-15-3").performScrollTo()
            .assertTextEquals("30.38")
    }

    @Test
    fun `write persists the ECU-style inverse to disk and the re-parse shows it`() = runComposeUiTest {
        setContent { KfmirlScreen() }

        onNodeWithText("Write KFMIRL").performScrollTo().performClick()
        onNodeWithText("Are you sure you want to write KFMIRL to the binary?").assertExists()
        onNodeWithText("Yes").performClick()
        waitForIdle()

        // Bytes on disk. Row 440 rpm: all past-top raws must be the stock 8149,
        // not KFMIOP's axis-top 8160 the old clamp wrote.
        val writtenRow0 = readU16s(tempBinFile, KFMIRL_Z_OFFSET, COLS)
        for (c in 7..11) {
            assertEquals(8149, writtenRow0[c], "(440 rpm, col $c) past-top must stay stock raw 8149")
        }
        // Computed in-range cell (440 rpm, 50.004 % torque): hand linear inverse
        // = 159.54 % load -> raw 6807, which equals stock (linear in range).
        assertTrue(
            abs(writtenRow0[6] - 6807) <= 1,
            "(440, 50 %) must be the linear inverse raw ~6807, got ${writtenRow0[6]}"
        )
        // 7000 rpm row byte-identical to stock (no KFMIOP information there).
        val stockRow15 = readU16s(stockBinFile, KFMIRL_Z_OFFSET + 15L * COLS * 2, COLS)
        val writtenRow15 = readU16s(tempBinFile, KFMIRL_Z_OFFSET + 15L * COLS * 2, COLS)
        for (c in 0 until COLS) {
            assertEquals(stockRow15[c], writtenRow15[c], "(7000 rpm, col $c) must stay stock")
        }

        // The app's own re-parse must refresh the original table.
        session.awaitShownMatchesDisk()
        waitUntil(timeoutMillis = 30_000) {
            BinParser.mapList.value.find { it.first.tableName == "KFMIRL" }
                ?.second?.zAxis?.getOrNull(0)?.getOrNull(7)
                ?.let { abs(it - 8149 * 0.023438) < 0.02 } == true
        }
        waitForIdle()
        onNodeWithText("KFMIRL (Comparison)").performClick()
        waitForIdle()
        onNodeWithTag("kfmirl-original-cell-0-7").performScrollTo()
            .assertTextEquals("191") // not 191.25 — the clamp never reached the disk
        onNodeWithTag("kfmirl-original-cell-15-3").performScrollTo()
            .assertTextEquals("30.38") // 7000 rpm row untouched after the round trip
    }
}
