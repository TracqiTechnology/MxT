package replay

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import data.preferences.bin.BinFilePreferences
import domain.model.fueltrim.FuelTrimBulkApply
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import support.GlobalTestStateSnapshot
import support.RequiresPrivateTestData
import ui.screens.fueltrim.FuelTrimScreen
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * #160: after another BIN is chosen, Write rk_w waits, and says why, until that BIN's map list is published.
 * The BIN's parse is held on the parser's own lock, so "still being parsed" does not depend on machine speed.
 * The choice is made through BinFilePreferences.setFile, which File > Open Bin..., the Configuration BIN card and
 * the car switch all call. The draft is chosen again right after, so the write target stays the draft and only
 * the parse holds the button.
 *
 * Expected words (hand derivation, see [FuelTrimW3] and FuelTrimW3WriteDuringRereadTest): "Rel fuel mass fac inj
 * type corr HO1 Gasoline 0", z at file offset 0x67980, 16 x 16, 16-bit LSB first. Stock (5,5) at 0x67A2A holds
 * 31945, (6,3) at 0x67A46 holds 31458 (xxd). The log 2024-10-25_17.50.39 asks -15.7 +- 0.4 % at (5,5) and
 * -20.93 +- 0.35 % at (6,3), so one write leaves (5,5) in 26802..27057 and (6,3) in 24764..24984.
 */
@Tag("replay")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class FuelTrimBinSwitchReplayTest {

    @Test
    fun `Write rk_w waits, with its reason, until a newly selected BIN's maps are read`() {
        val globalState = GlobalTestStateSnapshot.capture()
        var session: ReplaySession? = null
        var held = false
        val mutex = checkNotNull(ReplayHarness.parseMutex()) { "BinParser's parse lock was not found" }
        val other = File.createTempFile("mxt-bin-switch-", ".bin")
        try {
            val open = DraftSessions.open(
                FuelTrimW3.file(FuelTrimW3.XDF), FuelTrimW3.file(BIN), family = EcuPlatform.MED17
            ).also { session = it }
            assertTrue(open.xdfLoaded, "the app must load the 404E XDF")
            FuelTrimW3.applyProfile()
            val input = FuelTrimBulkApply.enumerateRkwTables(open.shown).map { it.tableDefinition }
                .single { it.tableName == FuelTrimW3.INPUT_TABLE }
            assertEquals(FuelTrimW3.INPUT_Z, input.zAxis.address)
            other.writeBytes(FuelTrimW3.file(BIN).readBytes())
            val before = open.bytes()
            CarLogs.open(listOf(FuelTrimW3.file(FuelTrimW3.REGRESSION_LOG)))

            runComposeUiTest(testTimeout = 5.minutes) {
                setContent { FuelTrimScreen() }
                awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 1 file(s)") }
                waitUntil(timeoutMillis = 120_000) { writeButtonCount() != null && isWriteEnabled() }
                val cells = writeButtonCount()!!
                val label = textOfTag("fuel-trim-write")
                assertEquals("Write $cells cell${if (cells == 1) "" else "s"} to R1 draft", label)

                // Another BIN is chosen, then the draft again, while the parse is held.
                runBlocking { mutex.lock() }
                held = true
                BinFilePreferences.setFile(other)
                waitForIdle()
                BinFilePreferences.setFile(open.binFile)
                waitForIdle()

                waitUntil(timeoutMillis = 30_000) { !isWriteEnabled() }
                onNodeWithTag("fuel-trim-write").assertIsNotEnabled()
                // The reason names the BIN that is being read, and does not send the tuner to Configuration.
                val reason = textOfTag("fuel-trim-bin-reading")
                assertTrue(
                    reason != null && reason.contains(open.binFile.name),
                    "Write is held, so the screen must say it is reading ${open.binFile.name}; the reason shows: $reason"
                )
                assertTrue(
                    onAllNodesWithText("Not configured", substring = true).fetchSemanticsNodes().isEmpty(),
                    "the rk_w map is not unconfigured, its BIN is being read"
                )
                // A click on the held button asks nothing and writes nothing.
                onNodeWithTag("fuel-trim-write").performScrollTo().performClick()
                waitForIdle()
                assertTrue(
                    onAllNodesWithText(FuelTrimW3.WRITE_QUESTION).fetchSemanticsNodes().isEmpty(),
                    "a held Write must not ask the question"
                )
                assertContentEquals(before, open.bytes(), "a held Write must write nothing")

                mutex.unlock()
                held = false
                open.awaitShownMatchesDisk(listOf(input))
                waitUntil(timeoutMillis = 120_000) { isWriteEnabled() }
                assertEquals(label, textOfTag("fuel-trim-write"), "the button offers the same cells once the BIN is read")
                assertFalse(
                    onAllNodesWithTag("fuel-trim-bin-reading").fetchSemanticsNodes().isNotEmpty(),
                    "the reason goes once the BIN's maps are published"
                )

                onNodeWithTag("fuel-trim-write").performScrollTo().performClick()
                onNodeWithText("Yes").performClick()
                waitForIdle()
                waitUntil(timeoutMillis = 120_000) {
                    onAllNodesWithText("Written successfully", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                val written = open.bytes()
                val word55 = FuelTrimW3.u16(written, 0x67A2A)
                val word63 = FuelTrimW3.u16(written, 0x67A46)
                assertTrue(word55 in 26802..27057, "(5,5) holds $word55, expected 26802..27057")
                assertTrue(word63 in 24764..24984, "(6,3) holds $word63, expected 24764..24984")
                val data = FuelTrimW3.INPUT_Z until FuelTrimW3.INPUT_Z + 16 * 16 * 2
                assertTrue(
                    written.indices.none { written[it] != before[it] && it !in data },
                    "Write rk_w changed bytes outside its own rk_w data"
                )
            }
        } finally {
            try {
                if (held) mutex.unlock()
                session?.close()
            } finally {
                other.delete()
                globalState.restore()
            }
        }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.isWriteEnabled(): Boolean =
        onAllNodesWithTag("fuel-trim-write").fetchSemanticsNodes().singleOrNull()
            ?.config?.contains(SemanticsProperties.Disabled) == false

    private companion object {
        const val BIN = "example/med17/404E/MED17_1_62_STOCK.bin"
    }
}
