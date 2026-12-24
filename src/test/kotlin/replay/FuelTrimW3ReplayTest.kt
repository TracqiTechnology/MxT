package replay

import data.model.EcuPlatform
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.parser.xdf.TableDefinition
import domain.model.fueltrim.FuelTrimBulkApply
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import support.RequiresPrivateTestData
import ui.components.LocalFileChooser
import ui.screens.fueltrim.FuelTrimScreen
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * Workflow 3, Fuel Trim (MED17), as a tuner runs it on the 404E: load DS1 logs,
 * check the corrections, apply them to every rk_w table, apply again while the
 * app is still re-reading the BIN from the first apply (the race behind
 * "43 succeeded, 20 failed"), keep one cell at R0 and write rk_w, and reopen.
 *
 * Changed for the fuel trim grid and the write base (Captain/Admiral ruling): the screen is the
 * R0 | Draft | Change grid with its inspector, and a correction is computed on the revision the logs
 * were taken on (R0), not on the draft's current cells. So the second apply no longer compounds
 * (stock * f, byte for byte what the first apply wrote) and the single write, which used to compound a
 * third time, now writes the one cell the tuner kept back to its R0 word.
 *
 * Expected values and their derivations are in [FuelTrimW3].
 */
@Tag("replay")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class FuelTrimW3ReplayTest {

    // One plain test over the BINs in scope (not a factory): scripts/verify-test-catches-bug
    // matches results by method name.
    @Test
    @Tag("replay-windows") // also runs on windows-latest: the second apply races the BIN re-read (#146)
    fun `fuel trim session - load, apply to all, apply again during the re-read, write, reopen`() {
        val failures = FuelTrimW3.bins.mapNotNull { path ->
            runCatching { session(path) }.exceptionOrNull()?.let { path.substringAfterLast('/') to it }
        }
        if (failures.isNotEmpty()) {
            throw AssertionError(
                failures.joinToString("\n") { (bin, cause) -> "$bin: ${cause.message}" }, failures.first().second
            )
        }
    }

    private fun session(binPath: String) {
        val xdf = FuelTrimW3.file(FuelTrimW3.XDF)
        val snapshots = Files.createTempDirectory("mxt-w3").toFile()
        var session: ReplaySession? = null
        try {
            var open = DraftSessions.open(xdf, FuelTrimW3.file(binPath), family = EcuPlatform.MED17).also { session = it }
            assertTrue(open.xdfLoaded, "the app must load the 404E XDF")
            FuelTrimW3.applyProfile()

            val tables = FuelTrimBulkApply.enumerateRkwTables(open.shown).map { it.tableDefinition }
            assertEquals(FuelTrimW3.RKW_TABLES, tables.size, "rk_w tables in the 404E")
            val stock = open.bytes()
            for (z in FuelTrimW3.ASSERTED_Z) for (cell in FuelTrimW3.RAW_CELLS) {
                assertEquals(
                    cell.stock, FuelTrimW3.u16(stock, z + cell.offsetInTable),
                    "stock word at 0x${(z + cell.offsetInTable).toString(16)}"
                )
            }

            val activeFixture = mutableStateOf(open.fixture)
            val generation = mutableStateOf(0)
            val logs = listOf(FuelTrimW3.COLD_LOG, FuelTrimW3.WARM_LOG, FuelTrimW3.REGRESSION_LOG).map(FuelTrimW3::file)
            CarLogs.open(logs)
            // Several whole-BIN re-reads and three reopens: more than the default minute on CI.
            runReplayUiTest(testTimeout = 10.minutes) {
                setContent {
                    key(generation.value) {
                        activeFixture.value.ProvideKoin { FuelTrimScreen() }
                    }
                }
                // The three logs are R0's: the screen reads them together before one is picked at a time. Nothing
                // is selected before that read is done: it clears the selection and shifts the grid under the click.
                awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 3 file(s)") || it.startsWith("Error") }
                assertEquals("3 logs from Rev. 0", with(RevisionLogsInteractions) { toolLogsLabel() }, "Rev. 0's logs")
                assertInputShows(stockRaws())

                // ── 1. Load logs; the shown corrections against the hand oracle ──
                loadLog(FuelTrimW3.file(FuelTrimW3.COLD_LOG))
                assertOutputCells("cold log", FuelTrimW3.COLD_CELLS)
                // rka_w is logged: the rows before the first tmot sample are not learned,
                // so no cell may claim the additive adaptation is missing.
                onNodeWithTag("fuel-trim-ora-marks").assertDoesNotExist()
                loadLog(FuelTrimW3.file(FuelTrimW3.WARM_LOG))
                assertOutputCells("2024-05-19", FuelTrimW3.WARM_CELLS)
                loadLog(FuelTrimW3.file(FuelTrimW3.REGRESSION_LOG))
                assertOutputCells("2024-10-25", FuelTrimW3.REGRESSION_CELLS)

                // ── 2. Apply to all, then apply again while the first re-read is still pending ──
                // Hold BinParser's parse lock (like FuelTrimW3WriteDuringRereadTest) so "still
                // re-reading" does not depend on parser speed.
                onNodeWithText("Show (", substring = true).performScrollTo().performClick()
                onNodeWithTag("fuel-trim-bulk-apply").performScrollTo()
                    .assertTextEquals("Apply to Selected (${FuelTrimW3.RKW_TABLES}) to Rev. 1 draft")
                val parseMutex = checkNotNull(ReplayHarness.parseMutex()) { "StoreCalibrationRepository.parseMutex not found" }
                val first: ByteArray
                val second: ByteArray
                runBlocking { parseMutex.lock() }
                try {
                    onNodeWithTag("fuel-trim-bulk-apply").performClick()
                    awaitBulkDone()
                    first = open.bytes()
                    assertRawCells("first apply", first) { it.afterApply }
                    // Is the app still behind the disk? Taken before anything waits.
                    val behind = behindDisk(open, tables.last(), first)
                    // ── 3. Apply again at once, while that re-read is still running ──
                    onNodeWithTag("fuel-trim-bulk-apply").performClick()
                    assertTrue(behind, "the second apply must start before the app has shown the first one")
                    println("W3: $binPath: second apply clicked while '${tables.last().tableName}' on screen was behind the BIN")
                    awaitBulkDone()
                    second = open.bytes()
                } finally {
                    parseMutex.unlock()
                }

                assertOnlyRkwData("first apply", stock, first, tables)
                // Ruling: the same logs applied again land on the same words (stock * f), not on f².
                assertRawCells("second apply", second) { it.afterApply }
                assertOnlyRkwData("second apply", stock, second, tables)
                assertTrue(
                    first.contentEquals(second),
                    "applying the same logs again must change no byte beyond the first apply's"
                )

                open.awaitShownMatchesDisk(tables)
                assertInputShows(inputRaws(second))

                // ── 4. Keep (5,5) at R0 in the grid and write rk_w (the selected table only) ──
                // After the apply the draft already holds every correction, so nothing is left to write
                // until a cell changes: the kept cell is the one write.
                onNodeWithTag("fuel-trim-write").performScrollTo()
                awaitTag("fuel-trim-no-cells", 120_000) { it == "Nothing to write" }
                onNodeWithTag("fuel-trim-write").assertIsNotEnabled()
                selectGridCell(5, 5)
                onNodeWithTag("fuel-trim-keep").performScrollTo().assertTextEquals("Keep Rev. 0")
                onNodeWithTag("fuel-trim-keep").performClick()
                waitForIdle()
                assertEquals("Write 1 cell to Rev. 1 draft", textOfTag("fuel-trim-write"), "one kept cell differs from the draft")
                onNodeWithTag("fuel-trim-write").performScrollTo().performClick()
                onNodeWithText(FuelTrimW3.WRITE_QUESTION).assertExists()
                onNodeWithText("Yes").performClick()
                waitForIdle()
                onNode(
                    hasText("Written successfully") and hasAnyAncestor(hasTestTag("fuel-trim-write-status")),
                    useUnmergedTree = true
                ).assertExists()
                val third = open.bytes()
                // Only (5,5) of the selected table moved, and it went back to its R0 word.
                val changedCells = (0 until 16 * 16).filter { i ->
                    val at = FuelTrimW3.INPUT_Z + 2 * i
                    FuelTrimW3.u16(second, at) != FuelTrimW3.u16(third, at)
                }
                assertEquals(listOf(5 * 16 + 5), changedCells, "the write changes the kept cell and nothing else")
                assertRawCells("write rk_w", third, listOf(FuelTrimW3.INPUT_Z)) { it.afterWrite }
                val input = tables.single { it.tableName == FuelTrimW3.INPUT_TABLE }
                assertEquals(FuelTrimW3.INPUT_Z, input.zAxis.address)
                assertOnlyRkwData("write rk_w", second, third, listOf(input))
                assertTrue(
                    third.indices.all { third[it] == second[it] || it in (FuelTrimW3.INPUT_Z + 2 * (5 * 16 + 5))..(FuelTrimW3.INPUT_Z + 2 * (5 * 16 + 5) + 1) },
                    "the write changed bytes beyond the kept cell's word"
                )

                open.awaitShownMatchesDisk(tables)
                assertInputShows(inputRaws(third))

                // ── 5a. The same car after a restart: its draft is open again and shows what was written ──
                DraftSessions.reopenSameCar(open)
                FuelTrimW3.applyProfile()
                activeFixture.value = open.fixture
                generation.value++
                waitForIdle()
                assertInputShows(inputRaws(third))
                assertTrue(third.contentEquals(open.bytes()), "reopening the car must not change its draft")

                // ── 5. Reopen the BIN as it was after each write, in a fresh session ──
                for ((label, image) in listOf("first apply" to first, "second apply" to second, "write rk_w" to third)) {
                    val file = File(snapshots, "${label.replace(' ', '-')}.bin").apply { writeBytes(image) }
                    open.close()
                    open = DraftSessions.open(xdf, file, family = EcuPlatform.MED17).also { session = it }
                    FuelTrimW3.applyProfile()
                    activeFixture.value = open.fixture
                    generation.value++
                    waitForIdle()
                    assertInputShows(inputRaws(image))
                    assertTrue(image.contentEquals(open.bytes()), "$label: reopening must not change the BIN")
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                snapshots.deleteRecursively()
            }
        }
    }

    private fun stockRaws() = FuelTrimW3.RAW_CELLS.associate { (it.row to it.col) to it.stock }

    private fun inputRaws(bytes: ByteArray) = FuelTrimW3.RAW_CELLS.associate {
        (it.row to it.col) to FuelTrimW3.u16(bytes, FuelTrimW3.INPUT_Z + it.offsetInTable)
    }

    private fun ComposeUiTest.awaitBulkDone() {
        awaitTag("fuel-trim-bulk-status", 300_000) { it.startsWith("✓") || it.startsWith("⚠") }
        // The exact text: any refused or skipped table changes it and names its reason.
        onNodeWithTag("fuel-trim-bulk-status").assertTextEquals(FuelTrimW3.BULK_DONE)
    }

    /** True while the map the screens hold for [def] differs from the words in [disk]. */
    private fun behindDisk(session: ReplaySession, def: TableDefinition, disk: ByteArray): Boolean {
        val shown = session.shown(def).zAxis
        return shown.indices.any { r ->
            shown[r].indices.any { c ->
                val raw = FuelTrimW3.u16(disk, def.zAxis.address + (r * shown[r].size + c) * 2)
                abs(shown[r][c] - raw * 0.000030517578125) > 1e-9
            }
        }
    }

    private fun assertRawCells(
        label: String,
        bytes: ByteArray,
        tables: List<Int> = FuelTrimW3.ASSERTED_Z,
        window: (FuelTrimW3.RawCell) -> IntRange
    ) {
        val wrong = tables.flatMap { z ->
            FuelTrimW3.RAW_CELLS.mapNotNull { cell ->
                val at = z + cell.offsetInTable
                val raw = FuelTrimW3.u16(bytes, at)
                if (raw in window(cell)) null
                else "0x${at.toString(16)} (${cell.row},${cell.col}) holds $raw, expected ${window(cell)}"
            }
        }
        assertTrue(wrong.isEmpty(), "$label:\n${wrong.joinToString("\n")}")
    }

    /** Only z data of [written] may differ between [before] and [after] (axes included in the rest). */
    private fun assertOnlyRkwData(label: String, before: ByteArray, after: ByteArray, written: List<TableDefinition>) {
        assertEquals(before.size, after.size, "$label: BIN size")
        val data = HashSet<Int>()
        for (def in written) data.addAll(def.zAxis.address until def.zAxis.address + 16 * 16 * 2)
        val outside = before.indices.filter { before[it] != after[it] && it !in data }
        assertTrue(
            outside.isEmpty(),
            "$label changed ${outside.size} bytes outside the written rk_w data, first at " +
                outside.take(5).joinToString { "0x" + it.toString(16) }
        )
        for (def in written) {
            assertNotEquals(
                before.copyOfRange(def.zAxis.address, def.zAxis.address + 512).toList(),
                after.copyOfRange(def.zAxis.address, def.zAxis.address + 512).toList(),
                "$label left '${def.tableName}' unchanged"
            )
        }
    }
}
