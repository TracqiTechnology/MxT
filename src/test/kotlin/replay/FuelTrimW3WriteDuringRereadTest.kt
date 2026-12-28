package replay

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimBulkApply
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.screens.fueltrim.FuelTrimScreen
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * Workflow 3, the write while the app is still re-reading the BIN:
 * the screen then shows the BIN as it was before the last write, and writing
 * what it shows would take that write back.
 *
 * The re-read is held on the parser's own lock, so "still re-reading" does not
 * depend on how fast the machine is. Logs go in through preloadedLogFiles.
 *
 * ── Expected words (hand derivation; see also FuelTrimW3) ───────────────────
 * 404E_normal.xdf, "Rel fuel mass fac inj type corr HO1 Gasoline 0": z at file
 * offset 0x67980, 16 x 16, 16-bit LSB first, X * 2^-15. xxd of
 * MED17_1_62_STOCK.bin: (5,5) at 0x67A2A holds 31945, (6,3) at 0x67A46 holds
 * 31458.
 * 2024-10-25_17.50.39 log, rows meeting the Funktionsrahmen's learning
 * conditions, trim frm_w * fra_w - 1: (5,5) -15.7 ± 0.4 %, (6,3) -20.93 ± 0.35 %.
 *   (5,5): factor 0.839..0.847; 31945 * factor = 26802..27057,
 *          * factor² 22487..22918, * factor³ 18866..19412
 *   (6,3): factor 0.7872..0.7942; 31458 * factor = 24764..24984,
 *          * factor² 19494..19843, * factor³ 15345..15759
 */
@Tag("replay")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class FuelTrimW3WriteDuringRereadTest {

    private class Cell(
        val row: Int, val col: Int, val offset: Int, val stock: Int,
        val afterOne: IntRange, val afterThree: IntRange
    )

    private val cells = listOf(
        Cell(5, 5, 0x67A2A, 31945, 26802..27057, 31945..31945),
        Cell(6, 3, 0x67A46, 31458, 24764..24984, 24764..24984)
    )

    @Test
    fun `write rk_w waits for the app to re-read the BIN after a write of every table`() =
        onStockBin { open, input, tables, reread ->
            onNodeWithTag("map-switch-all").performClick()
            waitForIdle()
            awaitFuelTrimWrite()

            reread.hold()
            writeFuelTrim(tables.size)
            // The screen still holds the BIN from before the write: it says so
            // and does not offer to write that back.
            onNodeWithText(WAITING).assertExists()
            onNode(fuelTrimWriteButton()).assertDoesNotExist()
            assertWords("first write", open.bytes()) { it.afterOne }

            // No second write is available while the app holds the old values.
            val applied = open.bytes()
            val commits = open.fixture.binWriter.commitCount.value
            waitForIdle()
            assertEquals(commits, open.fixture.binWriter.commitCount.value)
            assertContentEquals(applied, open.bytes(), "a write during the re-read must write nothing")
            onNodeWithText(WAITING).assertExists()

            // Once the app has re-read the BIN the screen works on its contents.
            reread.release()
            open.awaitShownMatchesDisk(tables)
            waitUntil(timeoutMillis = 120_000) { onAllNodesWithText(WAITING).fetchSemanticsNodes().isEmpty() }
            assertInputShows(applied)
            // The draft holds every correction now: there is nothing to write until the tuner keeps (5,5) at R0.
            waitUntil(timeoutMillis = 120_000) { textOf("fuel-trim-no-cells") == "Nothing to write" }
            onNode(fuelTrimWriteButton()).assertDoesNotExist()
            onNodeWithTag("map-switch-all").performClick()
            waitForIdle()
            selectGridCell(5, 5)
            onNodeWithTag("fuel-trim-keep").performScrollTo().performClick()
            awaitFuelTrimWrite()
            assertEquals("1 cell changes", textOf("fuel-trim-changed-cells"))
            writeFuelTrim(6)
            assertWriteStatus("Written successfully")
            val written = open.bytes()
            assertWords("write rk_w after the re-read", written) { it.afterThree }
            assertEquals(31945, word(written, 0x67A2A), "(5,5) is back at its R0 word")
            assertSwitch0Write(applied, written)
            open.awaitShownMatchesDisk(tables)
            assertInputShows(written)

            // Reopened in a fresh session, the app reads the same words.
            val copy = File.createTempFile("mxt-w3-reread-", ".bin").apply { writeBytes(written) }
            try {
                DraftSessions.open(file(XDF), copy, family = EcuPlatform.MED17).use { reopened ->
                    val shown = reopened.shown(input)
                    for (cell in cells) {
                        assertEquals(word(written, cell.offset) * LSB, shown.zAxis[cell.row][cell.col], 1e-9)
                    }
                    assertContentEquals(written, reopened.bytes(), "reopening must not change the BIN")
                }
            } finally {
                copy.delete()
            }
        }

    // The BIN can change between the screen working out the correction and the click:
    // a write that started before it commits while the user reads the grid.
    @Test
    fun `a Write rk_w clicked after another write changed the BIN writes nothing`() =
        onStockBin { open, input, _, reread ->
            awaitFuelTrimWrite()
            val click = checkNotNull(onNode(fuelTrimWriteButton()).fetchSemanticsNode()
                .config[SemanticsActions.OnClick].action)

            reread.hold()
            // (5,5) takes the word the BIN holds at (6,3), 31458.
            val shown = open.shown(input)
            val z = Array(shown.zAxis.size) { shown.zAxis[it].copyOf() }
            z[5][5] = shown.zAxis[6][3]
            open.fixture.binWriter.writeBatchToFile(open.binFile, listOf(input to Map3d(emptyArray(), emptyArray(), z)))
            val committed = open.bytes()
            assertEquals(31458, word(committed, 0x67A2A))
            waitForIdle()

            onNode(fuelTrimWriteButton()).assertDoesNotExist()
            runOnIdle { click() } // Deliver the action captured before the competing write.
            waitForIdle()

            onNodeWithText(WAITING).assertExists()
            assertEquals(31458, word(open.bytes(), 0x67A2A), "the other write must stay on disk")
            assertContentEquals(committed, open.bytes(), "a refused write must write nothing")
        }

    /** Holds the lock the app's background re-read of the BIN needs. */
    private class HeldReread {
        private val mutex = checkNotNull(ReplayHarness.parseMutex()) { "parseMutex was not found" }
        private var held = false

        fun hold() {
            runBlocking { mutex.lock() }
            held = true
        }

        fun release() {
            if (!held) return
            held = false
            mutex.unlock()
        }
    }

    private fun onStockBin(
        steps: ComposeUiTest.(ReplaySession, TableDefinition, List<TableDefinition>, HeldReread) -> Unit
    ) {
        var session: ReplaySession? = null
        var reread: HeldReread? = null
        try {
            val open = DraftSessions.open(file(XDF), file(BIN), family = EcuPlatform.MED17).also { session = it }
            assertTrue(open.xdfLoaded, "the app must load the 404E XDF")
            FuelTrimW3.applyProfile()
            val tables = FuelTrimBulkApply.enumerateRkwTables(open.shown).map { it.tableDefinition }
            val input = tables.single { it.tableName == "Rel fuel mass fac inj type corr HO1 Gasoline 0" }
            assertEquals(0x67980, input.zAxis.address)
            for (cell in cells) assertEquals(cell.stock, word(open.bytes(), cell.offset))
            val logs = listOf(file(LOG))
            val held = HeldReread().also { reread = it }
            CarLogs.open(logs)
            runReplayUiTest(testTimeout = 5.minutes) {
                setContent { open.fixture.ProvideKoin { FuelTrimScreen() } }
                waitUntil(timeoutMillis = 120_000) { textOf("fuel-trim-status")?.startsWith("✓ Loaded") == true }
                assertEquals("✓ Loaded 1 file(s)", textOf("fuel-trim-status")?.substringBefore(" —"), "the log R0 holds")
                assertEquals("1 log from Rev. 0", with(RevisionLogsInteractions) { toolLogsLabel() }, "the logs the screen reads")
                pickMapSwitch(0) // the offsets below are map switch 0's; the log ran on switch 2
                steps(open, input, tables, held)
                // Nothing may be left waiting on the lock when the screen goes away.
                held.release()
            }
        } finally {
            reread?.release()
            session?.close()
        }
    }

    private fun ComposeUiTest.textOf(tag: String): String? =
        onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()
            ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

    private fun ComposeUiTest.assertWriteStatus(text: String) {
        onNode(
            hasText(text) and hasAnyAncestor(hasTestTag("fuel-trim-write-status")),
            useUnmergedTree = true
        ).assertExists()
    }

    /** What the draft holds, as the app re-parsed it, shown in the inspector's "In R1 now" line. */
    private fun ComposeUiTest.assertInputShows(bytes: ByteArray) {
        for (cell in cells) {
            selectGridCell(cell.row, cell.col)
            val expected = "In Rev. 1 now: " + String.format(java.util.Locale.ROOT, "%.3f", word(bytes, cell.offset) * LSB)
            waitUntil(timeoutMillis = 120_000) { textOf("fuel-trim-inspector-in-draft") == expected }
        }
    }

    private fun assertWords(label: String, bytes: ByteArray, window: (Cell) -> IntRange) {
        for (cell in cells) {
            val actual = word(bytes, cell.offset)
            assertTrue(
                actual in window(cell),
                "$label: 0x${cell.offset.toString(16)} (${cell.row},${cell.col}) holds $actual, expected ${window(cell)}"
            )
        }
    }

    private fun word(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun file(path: String): File = PrivateTestData.file(path)

    private companion object {
        const val XDF = "example/med17/404E/404E_normal.xdf"
        const val BIN = "example/med17/404E/MED17_1_62_STOCK.bin"
        const val LOG = "example/med17/logs/2024-10-25_17.50.39_log.csv"
        const val LSB = 0.000030517578125
        const val WAITING = "Waiting for the BIN to re-read"
    }
}
