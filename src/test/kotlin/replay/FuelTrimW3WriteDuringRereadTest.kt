package replay

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.preferences.fueltrim.FuelTrimPreferences
import data.preferences.platform.EcuPlatformPreference
import data.profile.ConfigurationProfile
import data.profile.ProfileManager
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.fueltrim.FuelTrimSettings
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Tag
import support.GlobalTestStateSnapshot
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.screens.fueltrim.FuelTrimScreen
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Workflow 3, the single "Write rk_w" while the app is still re-reading the BIN:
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
        val afterOne: IntRange, val afterTwo: IntRange, val afterThree: IntRange
    )

    private val cells = listOf(
        Cell(5, 5, 0x67A2A, 31945, 26802..27057, 26802..27057, 31945..31945),
        Cell(6, 3, 0x67A46, 31458, 24764..24984, 24764..24984, 24764..24984)
    )

    @Test
    fun `write rk_w waits for the app to re-read the BIN after a bulk apply`() =
        onStockBin { open, input, tables, reread ->
            onNodeWithText("Show (", substring = true).performScrollTo().performClick()
            onNodeWithTag("fuel-trim-write").performScrollTo().assertIsEnabled()

            reread.hold()
            bulkApply(tables.size)
            // The screen still holds the BIN from before the apply: it says so
            // and does not offer to write that back.
            onNodeWithText(WAITING).performScrollTo().assertExists()
            onNodeWithTag("fuel-trim-write").assertIsNotEnabled()
            assertWords("first bulk apply", open.bytes()) { it.afterOne }

            // A second apply lands on the BIN while the screen is still behind. It corrects R0 again, so it
            // writes the words the first one did.
            val afterFirst = open.bytes()
            bulkApply(tables.size)
            val applied = open.bytes()
            assertWords("second bulk apply", applied) { it.afterTwo }
            assertContentEquals(afterFirst, applied, "the second apply of the same log must change no byte")

            // The user clicks the write button, and confirms if still asked.
            onNodeWithTag("fuel-trim-write").performScrollTo().performClick()
            waitForIdle()
            if (onAllNodesWithText("Yes").fetchSemanticsNodes().isNotEmpty()) {
                onNodeWithText("Yes").performClick()
                waitForIdle()
            }
            assertWords("Write rk_w during the re-read", open.bytes()) { it.afterTwo }
            assertContentEquals(applied, open.bytes(), "Write rk_w during the re-read must write nothing")
            onNodeWithText(WAITING).assertExists()

            // Once the app has re-read the BIN the button works on its contents.
            reread.release()
            open.awaitShownMatchesDisk(tables)
            waitUntil(timeoutMillis = 120_000) { onAllNodesWithText(WAITING).fetchSemanticsNodes().isEmpty() }
            assertInputShows(applied)
            // The draft holds every correction now: there is nothing to write until the tuner keeps (5,5) at R0.
            waitUntil(timeoutMillis = 120_000) { textOf("fuel-trim-no-cells") == "Nothing to write" }
            onNodeWithTag("fuel-trim-write").assertIsNotEnabled()
            selectGridCell(5, 5)
            onNodeWithTag("fuel-trim-keep").performScrollTo().performClick()
            waitUntil(timeoutMillis = 120_000) { isWriteEnabled() }
            assertEquals("Write 1 cell to R1 draft", textOf("fuel-trim-write"))
            onNodeWithTag("fuel-trim-write").performScrollTo().performClick()
            onNodeWithText("Yes").performClick()
            waitForIdle()
            assertWriteStatus("Written successfully")
            val written = open.bytes()
            assertWords("Write rk_w after the re-read", written) { it.afterThree }
            assertEquals(31945, word(written, 0x67A2A), "(5,5) is back at its R0 word")
            val data = input.zAxis.address until input.zAxis.address + 16 * 16 * 2
            assertTrue(
                written.indices.none { written[it] != applied[it] && it !in data },
                "Write rk_w changed bytes outside its own rk_w data"
            )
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

    // The question can already be on screen when the BIN changes underneath it:
    // a write that started before the click commits while the user reads.
    @Test
    fun `a Write rk_w confirmed after the BIN changed under the question is refused`() =
        onStockBin { open, input, _, reread ->
            onNodeWithTag("fuel-trim-write").performScrollTo().performClick()
            onNodeWithText(QUESTION).assertExists()

            reread.hold()
            // (5,5) takes the word the BIN holds at (6,3), 31458.
            val shown = open.shown(input)
            val z = Array(shown.zAxis.size) { shown.zAxis[it].copyOf() }
            z[5][5] = shown.zAxis[6][3]
            BinWriter.write(open.binFile, input, Map3d(emptyArray(), emptyArray(), z))
            val committed = open.bytes()
            assertEquals(31458, word(committed, 0x67A2A))
            waitForIdle()

            onNodeWithText("Yes").performClick()
            waitForIdle()

            assertWriteStatus(
                "Write failed: $WAITING. Nothing was written; press the write button again once the table has refreshed."
            )
            assertEquals(31458, word(open.bytes(), 0x67A2A), "the other write must stay on disk")
            assertContentEquals(committed, open.bytes(), "a refused write must write nothing")
        }

    /** Holds the lock the app's background re-read of the BIN needs. */
    private class HeldReread {
        private val mutex = checkNotNull(ReplayHarness.parseMutex()) { "BinParser's parse lock was not found" }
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
        val globalState = GlobalTestStateSnapshot.capture()
        var session: ReplaySession? = null
        var reread: HeldReread? = null
        try {
            val open = DraftSessions.open(file(XDF), file(BIN), family = EcuPlatform.MED17).also { session = it }
            assertTrue(open.xdfLoaded, "the app must load the 404E XDF")
            applyProfile()
            val tables = FuelTrimBulkApply.enumerateRkwTables(open.shown).map { it.tableDefinition }
            val input = tables.single { it.tableName == "Rel fuel mass fac inj type corr HO1 Gasoline 0" }
            assertEquals(0x67980, input.zAxis.address)
            for (cell in cells) assertEquals(cell.stock, word(open.bytes(), cell.offset))
            val logs = listOf(file(LOG))
            val held = HeldReread().also { reread = it }
            CarLogs.open(logs)
            runComposeUiTest(testTimeout = 5.minutes) {
                setContent { FuelTrimScreen() }
                waitUntil(timeoutMillis = 120_000) { textOf("fuel-trim-status")?.startsWith("✓ Loaded") == true }
                assertEquals("✓ Loaded 1 file(s)", textOf("fuel-trim-status")?.substringBefore(" —"), "the log R0 holds")
                assertEquals("1 log from R0", with(RevisionLogsInteractions) { toolLogsLabel() }, "the logs the screen reads")
                steps(open, input, tables, held)
                // Nothing may be left waiting on the lock when the screen goes away.
                held.release()
            }
        } finally {
            try {
                reread?.release()
                session?.close()
            } finally {
                globalState.restore()
            }
        }
    }

    private fun ComposeUiTest.bulkApply(tables: Int) {
        onNodeWithTag("fuel-trim-bulk-apply").performScrollTo().performClick()
        waitUntil(timeoutMillis = 300_000) {
            textOf("fuel-trim-bulk-status")?.let { it.startsWith("✓") || it.startsWith("⚠") } == true
        }
        assertEquals("✓ Applied corrections to $tables table(s)", textOf("fuel-trim-bulk-status"))
    }

    private fun ComposeUiTest.textOf(tag: String): String? =
        onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()
            ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

    private fun ComposeUiTest.isWriteEnabled(): Boolean =
        onAllNodesWithTag("fuel-trim-write").fetchSemanticsNodes().singleOrNull()
            ?.config?.contains(SemanticsProperties.Disabled) == false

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
            val expected = "In R1 now: " + String.format(java.util.Locale.ROOT, "%.3f", word(bytes, cell.offset) * LSB)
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

    /** The bundled MED17 profile (rk_w selection) with the screen's default analysis settings. */
    private fun applyProfile() {
        val stream = ProfileManager::class.java.getResourceAsStream(
            "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json"
        ) ?: error("MED17 profile not found on classpath")
        EcuPlatformPreference.platform = EcuPlatform.MED17
        ProfileManager.applyProfile(
            Json { ignoreUnknownKeys = true }.decodeFromString(
                ConfigurationProfile.serializer(), stream.bufferedReader().readText()
            )
        )
        FuelTrimPreferences.save(FuelTrimSettings())
    }

    private companion object {
        const val XDF = "example/med17/404E/404E_normal.xdf"
        const val BIN = "example/med17/404E/MED17_1_62_STOCK.bin"
        const val LOG = "example/med17/logs/2024-10-25_17.50.39_log.csv"
        const val LSB = 0.000030517578125
        const val WAITING = "Waiting for the BIN to re-read"
        const val QUESTION = "Are you sure you want to write these rk_w cells to the R1 draft?"
    }
}
