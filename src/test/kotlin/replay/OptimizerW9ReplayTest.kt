package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import data.preferences.kfldimx.KfldimxPreferences
import data.preferences.optimizer.OptimizerPreferences
import org.junit.jupiter.api.Tag
import replay.OptimizerW9Interactions.applyProfile
import replay.OptimizerW9Interactions.assertBoostChannel
import replay.OptimizerW9Interactions.assertCalibrationWithoutKfldrl
import replay.OptimizerW9Interactions.assertExportWithoutKfldrl
import replay.OptimizerW9Interactions.assertKfldimxAxes
import replay.OptimizerW9Interactions.assertKfldimxCells
import replay.OptimizerW9Interactions.assertNoKfldrlSuggestion
import replay.OptimizerW9Interactions.assertBoostLinkWithoutKfldrlCorrection
import replay.OptimizerW9Interactions.awaitAnalysis
import replay.OptimizerW9Interactions.calibrationValues
import replay.OptimizerW9Interactions.exportSelected
import replay.OptimizerW9Interactions.kfldimxTexts
import replay.OptimizerW9Interactions.assertLogsBar
import replay.OptimizerW9Interactions.reloadLogs
import replay.OptimizerW9Interactions.logDirectoryWithoutPvdg1
import replay.OptimizerW9Interactions.offeredExports
import replay.OptimizerW9Interactions.openSettings
import replay.OptimizerW9Interactions.openTab
import replay.OptimizerW9Interactions.suggestedDuty
import replay.OptimizerW9Interactions.uncheckExport
import replay.OptimizerW9Interactions.writeKfldimx
import support.GlobalTestStateSnapshot
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.components.LocalFileChooser
import ui.screens.optimizer.OptimizerScreen
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Workflow 9, the Optimizer, as a tuner runs it: load a directory of WOT logs, read
 * the suggested KFLDIMX, write it, run again with more overhead on the written BIN,
 * and reopen. Expected values and their derivations are in [OptimizerW9].
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class OptimizerW9ReplayTest {

    @Test
    fun `optimizer session on the 551M - run, accept, write, export, reopen`() {
        sessions(OptimizerW9.me7Pairs) { ReplayFixtures.file(it) }
    }

    @Test
    @RequiresPrivateTestData
    fun `optimizer session on the 404E - run, accept, write, export, reopen`() {
        sessions(OptimizerW9.med17Pairs) { PrivateTestData.file(it) }
        withoutPvdg1(OptimizerW9.med17Pairs.first()) { PrivateTestData.file(it) }
    }

    /**
     * The same log without its pvdg1_w column: the screen falls back to psrg_w and says
     * so, and row E no longer tracks, so its cell keeps the BIN's value.
     */
    private fun withoutPvdg1(pair: OptimizerW9.Pair, file: (String) -> File) {
        val globalState = GlobalTestStateSnapshot.capture()
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val open = DraftSessions.open(file(pair.xdf), file(pair.bin), family = pair.platform).also { session = it }
                applyProfile(pair)
                val log = file(pair.logs.single { it.endsWith(OptimizerW9.PVDG1_LOG) })
                val directory = logDirectoryWithoutPvdg1(log).also { logs = it }
                val stock = open.bytes()
                OptimizerW9Interactions.openCarWithLogs(directory)
                runComposeUiTest(testTimeout = 5.minutes) {
                    setContent { OptimizerScreen() }
                    waitForIdle()
                    awaitAnalysis(OptimizerW9.PVDG1_LOG_WOT_ROWS)
                    assertLogsBar(1, OptimizerW9.PVDG1_LOG_WOT_ROWS)
                    assertBoostChannel(OptimizerW9.BOOST_FROM_PSRG)
                    openTab("Boost Control")
                    val rowE = pair.copy(cells = pair.cells.filter { it.row == 10 && it.col == 6 })
                    assertKfldimxCells("row E without pvdg1_w", "opt-kfldimx-suggested", rowE) {
                        it.stockRaw * OptimizerW9.Z_FACTOR
                    }
                }
                assertTrue(stock.contentEquals(open.bytes()), "analysing must not change the BIN")
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
                globalState.restore()
            }
        }
    }

    // Plain tests over the BINs in scope (not a factory): scripts/verify-test-catches-bug
    // matches results by method name.
    private fun sessions(pairs: List<OptimizerW9.Pair>, file: (String) -> File) {
        val failures = pairs.mapNotNull { pair ->
            runCatching { session(pair, file) }.exceptionOrNull()?.let { pair.label to it }
        }
        if (failures.isNotEmpty()) {
            throw AssertionError(
                failures.joinToString("\n") { (label, cause) -> "$label: ${cause.message}" }, failures.first().second
            )
        }
    }

    private fun session(pair: OptimizerW9.Pair, file: (String) -> File) {
        val globalState = GlobalTestStateSnapshot.capture()
        val snapshots = Files.createTempDirectory("mxt-w9").toFile()
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val xdf = file(pair.xdf)
                var open = DraftSessions.open(xdf, file(pair.bin), family = pair.platform).also { session = it }
                assertTrue(open.xdfLoaded, "the app must load ${xdf.name}")
                applyProfile(pair)
                assertEquals(pair.z, KfldimxPreferences.getSelectedMap()?.first?.zAxis?.address, "the profile's KFLDIMX")
                val stock = open.bytes()
                assertStockWords(pair, stock)

                val directory = OptimizerW9Interactions.logDirectory(pair.logs.map(file)).also { logs = it }
                OptimizerW9Interactions.openCarWithLogs(directory)
                val generation = mutableStateOf(0)
                // The screen reads the car's logs as soon as it shows: it starts with the overhead the test types.
                OptimizerPreferences.kfldimxOverheadPercent = 0.0
                runComposeUiTest(testTimeout = 10.minutes) {
                    setContent {
                        key(generation.value) { OptimizerScreen() }
                    }
                    waitForIdle()

                    // ── 1. Overhead 0: the suggestion is the logged steady-state duty ──
                    openSettings()
                    typeInto("KFLDIMX Overhead (%)", "0")
                    awaitAnalysis(pair.wotRows)
                    assertLogsBar(pair.logs.size, pair.wotRows)
                    openTab("Boost Control")
                    assertNoKfldrlSuggestion()
                    assertKfldimxAxes("opt-kfldimx-current", pair)
                    assertShownRaws("stock", pair) { it.stockRaw }
                    assertKfldimxAxes("opt-kfldimx-suggested", pair)
                    assertKfldimxCells("suggested at 0 % overhead", "opt-kfldimx-suggested", pair) { suggestedDuty(it, 0.0) }
                    assertBoostChannel(pair.boostChannel)
                    assertCalibrationWithoutKfldrl()
                    assertExportWithoutKfldrl()
                    assertBoostLinkWithoutKfldrlCorrection()
                    openTab("Boost Control")

                    // ── 2. Write it ──
                    writeKfldimx()
                    val first = open.bytes()
                    assertWrittenWords("write at 0 %", pair, first) { it.raw0 }
                    assertOnlyKfldimx("write at 0 %", pair, stock, first)
                    open.awaitShownMatchesDisk()
                    waitForIdle()
                    assertShownRaws("after the write at 0 %", pair) { it.raw0 }

                    // ── 3. Run again on the written BIN, with 8 % overhead ──
                    val before = kfldimxTexts("opt-kfldimx-suggested")
                    typeInto("KFLDIMX Overhead (%)", "8")
                    reloadLogs()
                    waitUntil(timeoutMillis = 180_000) {
                        val now = kfldimxTexts("opt-kfldimx-suggested")
                        now.all { it != null } && now != before
                    }
                    awaitAnalysis(pair.wotRows)
                    assertKfldimxCells("suggested at 8 % overhead", "opt-kfldimx-suggested", pair) { suggestedDuty(it, 8.0) }
                    writeKfldimx()
                    val second = open.bytes()
                    assertWrittenWords("write at 8 %", pair, second) { it.raw8 }
                    assertOnlyKfldimx("write at 8 %", pair, stock, second)
                    open.awaitShownMatchesDisk()
                    waitForIdle()
                    assertShownRaws("after the write at 8 %", pair) { it.raw8 }

                    // ── 4. The suggestion at 0 % again, written from the Signal chain tab's Changes for draft ──
                    val at8 = kfldimxTexts("opt-kfldimx-suggested")
                    typeInto("KFLDIMX Overhead (%)", "0")
                    reloadLogs()
                    waitUntil(timeoutMillis = 180_000) {
                        val now = kfldimxTexts("opt-kfldimx-suggested")
                        now.all { it != null } && now != at8
                    }
                    awaitAnalysis(pair.wotRows)
                    val exported = if (pair.platform == EcuPlatform.MED17) export404E(pair, open)
                    else export551M(pair, open)
                    assertWrittenWords("export", pair, exported) { it.raw0 }
                    assertOnlyKfldimx("stock to export", pair, stock, exported)
                    open.awaitShownMatchesDisk()
                    waitForIdle()
                    openTab("Boost Control")
                    assertShownRaws("after the export", pair) { it.raw0 }

                    // ── 5. Reopen the BIN as it was after each write, in a fresh session ──
                    val writes: List<Triple<String, ByteArray, (OptimizerW9.Cell) -> Int>> = listOf(
                        Triple("write-0", first, { it.raw0 }),
                        Triple("write-8", second, { it.raw8 }),
                        Triple("export", exported, { it.raw0 })
                    )
                    for ((label, image, raw) in writes) {
                        val copy = File(snapshots, "$label-${File(pair.bin).name}").apply { writeBytes(image) }
                        open.close()
                        open = DraftSessions.open(xdf, copy, family = pair.platform).also { session = it }
                        applyProfile(pair)
                        generation.value++
                        waitForIdle()
                        // A fresh session is a new car: its R0 gets the same logs, read again with this BIN
                        OptimizerW9Interactions.openCarWithLogs(directory)
                        reloadLogs()
                        awaitAnalysis(pair.wotRows)
                        openTab("Boost Control")
                        assertShownRaws("$label reopened", pair, raw)
                        assertTrue(image.contentEquals(open.bytes()), "$label: reopening must not change the BIN")
                    }
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
                snapshots.deleteRecursively()
                globalState.restore()
            }
        }
    }

    /**
     * 404E: everything checked is refused as a whole because the scaled KFMIOP rows do not fit
     * their u16 words; without KFMIOP and KFMIRL the rest is written.
     */
    private fun ComposeUiTest.export404E(pair: OptimizerW9.Pair, open: ReplaySession): ByteArray {
        val before = open.bytes()
        val kfmiop = OptimizerW9.MED17_KFMIOP
        openTab("Calibration")
        val scaled = calibrationValues(kfmiop, "delta").mapIndexedNotNull { row, delta ->
            row.takeIf { delta.any { it != 0.0 } }
        }
        val maxima = scaled.associateWith { row -> rowMaximum(before, kfmiop, row).second }
        assertTrue(
            maxima.values.any { it * OptimizerW9.KFMIOP_MIN_FACTOR > 65535 },
            "no KFMIOP row the logs scale overflows u16, so no refusal is due: row maxima $maxima"
        )

        openTab("Signal chain")
        assertEquals(listOf("kfmiop", "kfmirl", "kfldimx"), offeredExports(), "maps Export offers")
        assertRefusal(exportSelected(3), OptimizerW9.KFMIOP_REFUSAL, OptimizerW9.MED17_KFMIOP_MAXIMUM)
        assertTrue(before.contentEquals(open.bytes()), "a refused batch must leave the BIN byte-identical")

        uncheckExport("kfmiop")
        uncheckExport("kfmirl")
        assertEquals(OptimizerW9.written(1), exportSelected(1), "Export status")
        val after = open.bytes()
        assertOnlyKfldimx("export", pair, before, after)
        return after
    }

    /**
     * 551M: KFPBRK unchecked. The rest is refused as a whole because the offered KFMIOP
     * does not fit its u16 words; without KFMIOP and KFMIRL, KFLDIMX is written.
     */
    private fun ComposeUiTest.export551M(pair: OptimizerW9.Pair, open: ReplaySession): ByteArray {
        val before = open.bytes()
        val kfmiop = OptimizerW9.ME7_KFMIOP
        openTab("Calibration")
        val raised = calibrationValues(kfmiop, "delta").mapIndexedNotNull { row, delta ->
            if (delta.all { it == 0.0 }) return@mapIndexedNotNull null
            val (col, word) = rowMaximum(before, kfmiop, row)
            val stockValue = word * kfmiop.factor
            row to stockValue * (1.0 + delta[col] / stockValue)
        }.toMap()
        assertTrue(
            raised.values.any { it > 65535 * kfmiop.factor },
            "no KFMIOP row the screen scales overflows u16, so no refusal is due: row maxima as scaled $raised"
        )

        openTab("Signal chain")
        assertEquals(listOf("kfmiop", "kfmirl", "kfpbrk", "kfldimx"), offeredExports(), "maps Export offers")
        uncheckExport("kfpbrk")
        assertRefusal(exportSelected(3), OptimizerW9.ME7_KFMIOP_REFUSAL, OptimizerW9.ME7_KFMIOP_MAXIMUM)
        assertTrue(before.contentEquals(open.bytes()), "a refused batch must leave the BIN byte-identical")

        uncheckExport("kfmiop")
        uncheckExport("kfmirl")
        assertEquals(OptimizerW9.written(1), exportSelected(1), "Export status")
        val after = open.bytes()
        assertOnlyKfldimx("export", pair, before, after)
        return after
    }

    /** The column and word of the largest value in [row] of [table]. */
    private fun rowMaximum(bytes: ByteArray, table: OptimizerW9.Table, row: Int): kotlin.Pair<Int, Int> =
        (0 until table.cols)
            .map { it to OptimizerW9.u16(bytes, table.z + (row * table.cols + it) * 2) }
            .maxBy { it.second }

    /** The Export status is the writer's refusal of a value above [maximum], the most the word holds. */
    private fun assertRefusal(status: String, prefix: String, maximum: String) {
        assertTrue(status.startsWith(prefix), "Export status: $status")
        val reason = OptimizerW9.refusalReason(maximum).matchEntire(status.removePrefix(prefix))
        assertTrue(reason != null, "Export status: $status")
        assertTrue(reason!!.groupValues[1].toDouble() > maximum.toDouble(), "Export status: $status")
    }

    /** The Current KFLDIMX table shows the asserted cells' words as % duty. */
    private fun ComposeUiTest.assertShownRaws(what: String, pair: OptimizerW9.Pair, raw: (OptimizerW9.Cell) -> Int) {
        assertKfldimxCells("Current KFLDIMX, $what", "opt-kfldimx-current", pair) { raw(it) * OptimizerW9.Z_FACTOR }
    }

    /** The BIN holds the hand-derived KFLDIMX axis and cell words before anything is written. */
    private fun assertStockWords(pair: OptimizerW9.Pair, bytes: ByteArray) {
        assertEquals(pair.xWords, List(OptimizerW9.COLS) { OptimizerW9.u16(bytes, pair.xAxisAt + it * 2) }, "KFLDIMX x words")
        assertEquals(
            pair.rpm.map { it * 4 }, List(OptimizerW9.ROWS) { OptimizerW9.u16(bytes, pair.yAxisAt + it * 2) },
            "KFLDIMX y words"
        )
        assertWrittenWords("stock", pair, bytes) { it.stockRaw }
        val drl = pair.kfldrl
        assertEquals(
            drl.words, List(drl.words.size) { OptimizerW9.u16(bytes, drl.z + (drl.row * drl.words.size + it) * 2) },
            "KFLDRL row ${drl.row}"
        )
    }

    private fun assertWrittenWords(what: String, pair: OptimizerW9.Pair, bytes: ByteArray, raw: (OptimizerW9.Cell) -> Int) {
        val wrong = pair.cells.mapNotNull { cell ->
            val at = OptimizerW9.cellAddress(pair, cell.row, cell.col)
            val actual = OptimizerW9.u16(bytes, at)
            if (actual == raw(cell)) null
            else "0x${at.toString(16)} (${cell.row},${cell.col}) holds $actual, expected ${raw(cell)}"
        }
        assertTrue(wrong.isEmpty(), "$what:\n${wrong.joinToString("\n")}")
    }

    private fun assertOnlyKfldimx(what: String, pair: OptimizerW9.Pair, before: ByteArray, after: ByteArray) {
        val outside = ReplayOracles.changedOffsets(before, after).filter { it !in pair.z until pair.z + OptimizerW9.Z_BYTES }
        assertTrue(
            outside.isEmpty(),
            "$what changed ${outside.size} bytes outside KFLDIMX z, first at " +
                outside.take(5).joinToString { "0x" + it.toString(16) }
        )
    }
}
