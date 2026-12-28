package replay

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import data.model.EcuPlatform
import domain.model.fueltrim.FuelTrimBulkApply
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.jupiter.api.Tag
import support.RequiresPrivateTestData
import ui.screens.fueltrim.FuelTrimScreen
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * #160: after another BIN is chosen, Write rk_w waits, and says why, until that BIN's map list is published.
 * The BIN's parse is held on the parser's own lock, so "still being parsed" does not depend on machine speed.
 * The choice is made through `AppProjectController.setWorkingBin`, which File > Open Bin..., the Configuration
 * BIN card and the car switch all call. The draft is chosen again right after, so the write target stays the draft
 * and only the parse holds the button.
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
        var session: ReplaySession? = null
        var held = false
        var mutex: Mutex? = null
        val other = File.createTempFile("mxt-bin-switch-", ".bin")
        try {
            val open = DraftSessions.open(
                FuelTrimW3.file(FuelTrimW3.XDF), FuelTrimW3.file(BIN), family = EcuPlatform.MED17
            ).also { session = it }
            assertTrue(open.xdfLoaded, "the app must load the 404E XDF")
            val parseMutex = checkNotNull(ReplayHarness.parseMutex()) { "parse lock was not found" }.also { mutex = it }
            FuelTrimW3.applyProfile()
            val input = FuelTrimBulkApply.enumerateRkwTables(open.shown).map { it.tableDefinition }
                .single { it.tableName == FuelTrimW3.INPUT_TABLE }
            assertEquals(FuelTrimW3.INPUT_Z, input.zAxis.address)
            other.writeBytes(FuelTrimW3.file(BIN).readBytes())
            val before = open.bytes()
            CarLogs.open(listOf(FuelTrimW3.file(FuelTrimW3.REGRESSION_LOG)))

            runReplayUiTest(testTimeout = 5.minutes) {
                setContent { open.fixture.ProvideKoin { FuelTrimScreen() } }
                awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 1 file(s)") }
                pickMapSwitch(0) // the offsets below are map switch 0's; the log ran on switch 2
                waitUntil(timeoutMillis = 120_000) { writeButtonCount() != null && isFuelTrimWriteEnabled() }
                val cells = writeButtonCount()!!
                val write = onNode(fuelTrimWriteButton("Write 6 tables to Rev. 1")).assertExists()
                val click = checkNotNull(write.fetchSemanticsNode().config[SemanticsActions.OnClick].action)

                // Another BIN is chosen, then the draft again, while the parse is held.
                runBlocking { parseMutex.lock() }
                held = true
                open.fixture.controller.setWorkingBin(other)
                waitForIdle()
                open.fixture.controller.setWorkingBin(open.binFile)
                waitForIdle()

                waitUntil(timeoutMillis = 30_000) { !isFuelTrimWriteEnabled() }
                onNode(fuelTrimWriteButton()).assertDoesNotExist()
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
                // An action captured before the BIN switch must still be refused if delivered during the read.
                val commits = open.fixture.binWriter.commitCount.value
                runOnIdle { click() }
                waitForIdle()
                assertEquals(commits, open.fixture.binWriter.commitCount.value)
                assertContentEquals(before, open.bytes(), "a held Write must write nothing")

                parseMutex.unlock()
                held = false
                open.awaitShownMatchesDisk(listOf(input))
                waitUntil(timeoutMillis = 120_000) { isFuelTrimWriteEnabled() }
                assertEquals(cells, writeButtonCount(), "the same cells are offered once the BIN is read")
                assertFalse(
                    onAllNodesWithTag("fuel-trim-bin-reading").fetchSemanticsNodes().isNotEmpty(),
                    "the reason goes once the BIN's maps are published"
                )

                writeFuelTrim(6)
                val written = open.bytes()
                val word55 = FuelTrimW3.u16(written, 0x67A2A)
                val word63 = FuelTrimW3.u16(written, 0x67A46)
                assertTrue(word55 in 26802..27057, "(5,5) holds $word55, expected 26802..27057")
                assertTrue(word63 in 24764..24984, "(6,3) holds $word63, expected 24764..24984")
                assertSwitch0Write(before, written)
            }
        } finally {
            try {
                if (held) mutex?.unlock()
                session?.close()
            } finally {
                other.delete()
            }
        }
    }

    private companion object {
        const val BIN = "example/med17/404E/MED17_1_62_STOCK.bin"
    }
}
