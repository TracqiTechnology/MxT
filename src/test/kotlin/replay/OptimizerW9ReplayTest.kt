package replay

import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import data.model.EcuPlatform
import domain.model.optimizer.OptimizerCalculator
import ecu.shared.OptimizerBoostMaps
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.OptimizerW9Interactions.openView
import replay.OptimizerW9Interactions.applyProfile
import replay.OptimizerW9Interactions.assertBoostChannel
import replay.OptimizerW9Interactions.assertCalibrationWithoutKfldrl
import replay.OptimizerW9Interactions.assertExportWithoutKfldrl
import replay.OptimizerW9Interactions.assertFeedForwardBoostMode
import replay.OptimizerW9Interactions.assertFeedForwardOffers
import replay.OptimizerW9Interactions.assertFeedForwardRefused
import replay.OptimizerW9Interactions.assertKfldimxAxes
import replay.OptimizerW9Interactions.assertKfldimxCells
import replay.OptimizerW9Interactions.assertNoKfldrlSuggestion
import replay.OptimizerW9Interactions.assertBoostLinkWithoutKfldrlCorrection
import replay.OptimizerW9Interactions.awaitAnalysis
import replay.OptimizerW9Interactions.awaitSteadyDutyAnalysis
import replay.OptimizerW9Interactions.calibrationValues
import replay.OptimizerW9Interactions.kfmiopSuggestionShown
import replay.OptimizerW9Interactions.exportSelected
import replay.OptimizerW9Interactions.kfldimxTexts
import replay.OptimizerW9Interactions.assertLogsBar
import replay.OptimizerW9Interactions.reloadLogs
import replay.OptimizerW9Interactions.logDirectoryWithoutPvdg1
import replay.OptimizerW9Interactions.offeredExports
import replay.OptimizerW9Interactions.openSettings
import replay.OptimizerW9Interactions.selectBoostControlMode
import replay.OptimizerW9Interactions.suggestedDuty
import replay.OptimizerW9Interactions.uncheckExport
import replay.OptimizerW9Interactions.writeKfldimx
import replay.OptimizerW9Interactions.writeKfldrl
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import ui.screens.optimizer.OptimizerScreen
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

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
                runReplayUiTest(testTimeout = 5.minutes) {
                    setContent { open.fixture.ProvideKoin { OptimizerScreen() } }
                    waitForIdle()
                    awaitSteadyDutyAnalysis(OptimizerW9.PVDG1_LOG_WOT_ROWS)
                    assertLogsBar(1, OptimizerW9.PVDG1_LOG_WOT_ROWS)
                    assertBoostChannel(OptimizerW9.BOOST_FROM_PSRG)
                    openView("Boost Control")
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
            }
        }
    }

    // Plain tests over the BINs in scope (not a factory): scripts/verify-test-catches-bug
    // matches results by method name.
    private fun sessions(pairs: List<OptimizerW9.Pair>, file: (String) -> File) {
        val failures = pairs.mapNotNull { pair ->
            runCatching {
                if (pair.isFeedForward) {
                    feedForwardSession(pair, file)
                }
                if (pair.label == "404E Stage 1") {
                    feedForwardWriteSession(pair, file)
                }
                session(pair, file)
            }.exceptionOrNull()?.let { pair.label to it }
        }
        if (failures.isNotEmpty()) {
            throw AssertionError(
                failures.joinToString("\n") { (label, cause) -> "$label: ${cause.message}" }, failures.first().second
            )
        }
    }

    /**
     * The Feed-Forward path on a repurposed uniform-KFLDIMX BIN (404E Stage 4). With KFLDRL read between its
     * breakpoints, these logs would need more than 100 % duty: the refusal names the rows and no byte changes.
     */
    private fun feedForwardSession(pair: OptimizerW9.Pair, file: (String) -> File) {
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val xdf = file(pair.xdf)
                val open = DraftSessions.open(xdf, file(pair.bin), family = pair.platform).also { session = it }
                assertTrue(open.xdfLoaded, "the app must load ${xdf.name}")
                applyProfile(pair)
                val stock = open.bytes()

                val directory = OptimizerW9Interactions.logDirectory(pair.logs.map(file)).also { logs = it }
                OptimizerW9Interactions.openCarWithLogs(directory)
                runReplayUiTest(testTimeout = 10.minutes) {
                    setContent {
                        open.fixture.ProvideKoin { OptimizerScreen() }
                    }
                    waitForIdle()
                    awaitAnalysis(pair.wotRows)
                    assertLogsBar(pair.logs.size, pair.wotRows)
                    // The logs' requests lie between the first two KFLDIMX columns: the duty that held them would need
                    // more than 100 % there, so nothing is offered and the BIN stays as it is.
                    // Auto is Bosch PID on a car nobody chose for, and only says the maps read as feed-forward.
                    openView("Boost Control")
                    awaitTag("opt-boost-mode-auto", 180_000) { "Feed-Forward" in it }
                    // Bosch PID linearizes, and no rpm row of these logs can be: nothing of either boost map is offered.
                    awaitTag("opt-kfldrl-refusal", 180_000) { it == OptimizerBoostMaps.NO_LINEARIZABLE_ROW }
                    selectBoostControlMode(OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL, refused = true)
                    assertFeedForwardRefused()
                    assertTrue(stock.contentEquals(open.bytes()), "a refused Feed-Forward must not change the BIN")
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
            }
        }
    }

    /**
     * Feed-forward chosen on a car whose logs prove no duty over 100 %: KFLDRL is offered and KFLDIMX is not, only
     * KFLDRL's bytes change, and the choice and the bytes are still there after a restart.
     */
    private fun feedForwardWriteSession(pair: OptimizerW9.Pair, file: (String) -> File) {
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val xdf = file(pair.xdf)
                val open = DraftSessions.open(xdf, file(pair.bin), family = pair.platform).also { session = it }
                assertTrue(open.xdfLoaded, "the app must load ${xdf.name}")
                applyProfile(pair)
                val stock = open.bytes()
                val kfldrlDef = checkNotNull(open.fixture.findMap(CalibrationMapSlot.KFLDRL)?.first) {
                    "the profile must assign KFLDRL"
                }
                val kfldrlBytes = kfldrlDef.zAxis.rowCount * kfldrlDef.zAxis.columnCount * (kfldrlDef.zAxis.sizeBits / 8)
                val kfldrlRange = kfldrlDef.zAxis.address until (kfldrlDef.zAxis.address + kfldrlBytes)

                // The tuner's choice, saved with the car as Boost Control saves it.
                open.fixture.settings.setFeedForward(true)

                val directory = OptimizerW9Interactions.logDirectory(pair.logs.map(file)).also { logs = it }
                OptimizerW9Interactions.openCarWithLogs(directory)
                val generation = mutableStateOf(0)
                val activeFixture = mutableStateOf<TestCarFixture?>(open.fixture)

                runReplayUiTest(testTimeout = 10.minutes) {
                    setContent {
                        activeFixture.value?.let { f ->
                            key(generation.value) { f.ProvideKoin { OptimizerScreen() } }
                        }
                    }
                    waitForIdle()
                    awaitAnalysis(pair.wotRows)
                    assertLogsBar(pair.logs.size, pair.wotRows)
                    selectBoostControlMode(OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL)
                    assertFeedForwardBoostMode(expectAutoDetected = false)

                    // Write suggested KFLDRL to the draft and verify strictly KFLDRL Z bytes changed (KFLDIMX untouched).
                    writeKfldrl()
                    val written = open.bytes()
                    val changed = SweepOracles.nonChecksumChangedOffsets(stock, written)
                    assertTrue(changed.isNotEmpty(), "Write KFLDRL in Feed-Forward mode changed no bytes")
                    val outside = changed.filter { it !in kfldrlRange }
                    assertTrue(outside.isEmpty(), "Write KFLDRL changed ${outside.size} bytes outside KFLDRL Z (first at 0x${outside.firstOrNull()?.toString(16)})")
                    assertStockWords(pair, written)
                    open.awaitShownMatchesDisk()
                    waitForIdle()

                    // The app restarted on the same car: the choice and the bytes are still there.
                    activeFixture.value = null
                    waitForIdle()
                    DraftSessions.reopenSameCar(open)
                    activeFixture.value = open.fixture
                    generation.value++
                    waitForIdle()
                    awaitAnalysis(pair.wotRows)
                    assertTrue(open.fixture.settings.feedForward.value, "the car must still have Feed-forward chosen")
                    assertFeedForwardOffers()
                    assertTrue(written.contentEquals(open.bytes()), "Feed-Forward reopen must not mutate the BIN")
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
            }
        }
    }

    private fun session(pair: OptimizerW9.Pair, file: (String) -> File) {
        val snapshots = Files.createTempDirectory("mxt-w9").toFile()
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val xdf = file(pair.xdf)
                var open = DraftSessions.open(xdf, file(pair.bin), family = pair.platform).also { session = it }
                assertTrue(open.xdfLoaded, "the app must load ${xdf.name}")
                applyProfile(pair)
                assertEquals(pair.z, open.fixture.findMap(CalibrationMapSlot.KFLDIMX)?.first?.zAxis?.address, "the profile's KFLDIMX")
                val stock = open.bytes()
                assertStockWords(pair, stock)

                val directory = OptimizerW9Interactions.logDirectory(pair.logs.map(file)).also { logs = it }
                OptimizerW9Interactions.openCarWithLogs(directory)
                val generation = mutableStateOf(0)
                val activeFixture = mutableStateOf<TestCarFixture?>(open.fixture)
                // The screen reads the car's logs as soon as it shows: it starts with the overhead the test types.
                open.fixture.settings.saveOptimizerSettings(
                    open.fixture.settings.optimizerSettings.value.copy(kfldimxOverheadPercent = 0.0)
                )
                val screen = OptimizerWithSetup()
                runReplayUiTest(testTimeout = 10.minutes) {
                    setContent {
                        activeFixture.value?.let { f ->
                            key(generation.value) { f.ProvideKoin { screen.Content() } }
                        }
                    }
                    waitForIdle()

                    // ── 1. Overhead 0: the suggestion is the logged steady-state duty ──
                    openSettings()
                    with(screen) { typeInSetup("setup-kfldimx-overhead", "0") }
                    awaitSteadyDutyAnalysis(pair.wotRows)
                    assertLogsBar(pair.logs.size, pair.wotRows)
                    openView("Boost Control")
                    if (pair.isFeedForward) {
                        // Also exercise the manual Bosch PID (KFLDIMX) override on a Feed-Forward BIN.
                        selectBoostControlMode(OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID)
                    } else if (pair.label == "551M stock" || pair.label == "404E Stage 1") {
                        // Also exercise manual Feed-Forward toggle and return to Auto (Bosch PID) on a PID BIN.
                        selectBoostControlMode(OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL)
                        assertFeedForwardBoostMode(expectAutoDetected = false)
                        selectBoostControlMode(
                            OptimizerCalculator.BoostControlMode.AUTO,
                            expectedEffective = OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID,
                        )
                    }
                    assertNoKfldrlSuggestion()
                    assertKfldimxAxes("opt-kfldimx-current", pair)
                    assertShownRaws("stock", pair) { it.stockRaw }
                    assertKfldimxAxes("opt-kfldimx-suggested", pair)
                    assertKfldimxCells("suggested at 0 % overhead", "opt-kfldimx-suggested", pair) { suggestedDuty(it, 0.0) }
                    assertBoostChannel(pair.boostChannel)
                    assertCalibrationWithoutKfldrl()
                    assertExportWithoutKfldrl()
                    assertBoostLinkWithoutKfldrlCorrection()
                    openView("Boost Control")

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
                    with(screen) { typeInSetup("setup-kfldimx-overhead", "8") }
                    reloadLogs()
                    waitUntil(timeoutMillis = 180_000) {
                        val now = kfldimxTexts("opt-kfldimx-suggested")
                        now.all { it != null } && now != before
                    }
                    awaitSteadyDutyAnalysis(pair.wotRows)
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
                    with(screen) { typeInSetup("setup-kfldimx-overhead", "0") }
                    reloadLogs()
                    waitUntil(timeoutMillis = 180_000) {
                        val now = kfldimxTexts("opt-kfldimx-suggested")
                        now.all { it != null } && now != at8
                    }
                    awaitSteadyDutyAnalysis(pair.wotRows)
                    val exported = if (pair.platform == EcuPlatform.MED17) export404E(pair, open)
                    else export551M(pair, open)
                    assertWrittenWords("export", pair, exported) { it.raw0 }
                    assertOnlyKfldimxAndTorque("stock to export", pair, stock, exported)
                    open.awaitShownMatchesDisk()
                    waitForIdle()
                    openView("Boost Control")
                    assertShownRaws("after the export", pair) { it.raw0 }

                    // ── 5. Reopen the BIN as it was after each write, in a fresh session ──
                    val writes: List<Triple<String, ByteArray, (OptimizerW9.Cell) -> Int>> = listOf(
                        Triple("write-0", first, { it.raw0 }),
                        Triple("write-8", second, { it.raw8 }),
                        Triple("export", exported, { it.raw0 })
                    )
                    for ((label, image, raw) in writes) {
                        val copy = File(snapshots, "$label-${File(pair.bin).name}").apply { writeBytes(image) }
                        activeFixture.value = null
                        waitForIdle()
                        open.close()
                        open = DraftSessions.open(xdf, copy, family = pair.platform).also { session = it }
                        applyProfile(pair)
                        activeFixture.value = open.fixture
                        generation.value++
                        waitForIdle()
                        // A fresh session is a new car: its R0 gets the same logs, read again with this BIN
                        OptimizerW9Interactions.openCarWithLogs(directory)
                        reloadLogs()
                        awaitSteadyDutyAnalysis(pair.wotRows)
                        openView("Boost Control")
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
            }
        }
    }

    /**
     * 404E, #170 (private data, not run locally): a KFMIOP row the logs scale is offered only when its words times
     * the factor stay within u16; a row whose largest word times even the smallest factor 1.005 passes 65535 is
     * never scaled (stock 7000 rpm 65441; every OTS row 65535), so the OTS BINs offer neither KFMIOP nor KFMIRL.
     * The rows left as they are are named on the Details tab. It was a refusal of the whole batch before.
     */
    private fun ComposeUiTest.export404E(pair: OptimizerW9.Pair, open: ReplaySession): ByteArray {
        val before = open.bytes()
        val kfmiop = OptimizerW9.MED17_KFMIOP
        val stuck = (0 until kfmiop.rows).filter {
            rowMaximum(before, kfmiop, it).second * OptimizerW9.KFMIOP_MIN_FACTOR > 65535
        }
        assertTrue(stuck.isNotEmpty(), "the BIN has a KFMIOP row no scale can raise")
        openView("Calibration")
        // When every row is stuck (OTS) the screen offers no KFMIOP suggestion at all: no table, nothing raised.
        val delta = if (kfmiopSuggestionShown(kfmiop)) calibrationValues(kfmiop, "delta") else List(kfmiop.rows) { List(kfmiop.cols) { 0.0 } }
        for (row in stuck) assertTrue(delta[row].all { it == 0.0 }, "KFMIOP row $row cannot be raised and shows ${delta[row]}")
        val named = with(OptimizerKfmiopWrites) { rowsNamedUnchanged() }
        assertTrue(named.isNotEmpty(), "the logs ask to scale a row that does not fit: the Details tab names none")
        for ((rpm, line) in named) {
            val reach = Regex("to ([0-9.]+) %, above the maximum encodable ([0-9.]+) %").find(line)
            assertTrue(reach != null && reach.groupValues[1].toDouble() > reach.groupValues[2].toDouble(), "$rpm rpm: $line")
        }

        openView("Signal chain")
        val offered = offeredExports()
        val raised = (0 until kfmiop.rows).filter { row -> delta[row].any { it != 0.0 } }
        assertEquals(raised.isNotEmpty(), "kfmiop" in offered, "KFMIOP is offered exactly when a row is raised: $offered")
        assertEquals("kfmiop" in offered, "kfmirl" in offered, "KFMIRL follows KFMIOP: $offered")
        assertTrue("kfldimx" in offered, "maps Export offers: $offered")
        assertEquals(OptimizerW9.written(offered.size), exportSelected(offered.size), "Export status")
        val after = open.bytes()
        for (row in 0 until kfmiop.rows) {
            val words = (0 until kfmiop.cols).map { OptimizerW9.u16(after, kfmiop.z + (row * kfmiop.cols + it) * 2) }
            val was = (0 until kfmiop.cols).map { OptimizerW9.u16(before, kfmiop.z + (row * kfmiop.cols + it) * 2) }
            if (row !in raised) assertEquals(was, words, "KFMIOP row $row was not raised and must keep its words")
            else assertTrue(words.indices.all { words[it] >= was[it] }, "KFMIOP row $row was raised: $words, the BIN had $was")
        }
        assertOnlyKfldimxAndTorque("export", pair, before, after)
        return after
    }

    /**
     * 551M: KFPBRK unchecked. #170: KFMIOP rows the logs scale and whose words times the factor stay within
     * u16 are offered and written; the rows that would not fit stay as the BIN has them and the Details tab
     * names them, so the batch is no longer refused (it was, with "Refusing to write 'KFMIOP' ... 100.00641").
     */
    private fun ComposeUiTest.export551M(pair: OptimizerW9.Pair, open: ReplaySession): ByteArray {
        val before = open.bytes()
        assertTrue(OptimizerKfmiopWrites.scaledAndFit.isNotEmpty(), "the oracle scales a KFMIOP row that fits")
        assertTrue(OptimizerKfmiopWrites.scaledNotFit.isNotEmpty(), "the oracle scales a KFMIOP row that does not fit")
        with(OptimizerKfmiopWrites) { assertNamedRowsAreTheOnesThatDoNotFit() }

        openView("Signal chain")
        assertEquals(listOf("kfmiop", "kfmirl", "kfpbrk", "kfldimx"), offeredExports(), "maps Export offers")
        uncheckExport("kfpbrk")
        assertEquals(OptimizerW9.written(3), exportSelected(3), "Export status")
        val after = open.bytes()
        OptimizerKfmiopWrites.assertMe7KfmiopWords("KFMIOP words after the export", after)
        OptimizerKfmiopWrites.assertMe7KfmirlWords("KFMIRL words after the export", before, after)
        assertOnlyKfldimxAndTorque("export", pair, before, after)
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
        val outside = SweepOracles.nonChecksumChangedOffsets(before, after).filter { it !in pair.z until pair.z + OptimizerW9.Z_BYTES }
        assertTrue(
            outside.isEmpty(),
            "$what changed ${outside.size} bytes outside KFLDIMX z, first at " +
                outside.take(5).joinToString { "0x" + it.toString(16) }
        )
    }

    /** #170: an export may write KFMIOP and KFMIRL too (551M); nothing else but KFLDIMX z changes. */
    private fun assertOnlyKfldimxAndTorque(what: String, pair: OptimizerW9.Pair, before: ByteArray, after: ByteArray) {
        val torque = if (pair.platform == EcuPlatform.MED17) OptimizerKfmiopWrites.torqueRegions()
        else listOf(
            OptimizerKfmiopWrites.region(OptimizerW9.ME7_KFMIOP),
            OptimizerKfmiopWrites.region(OptimizerKfmiopWrites.ME7_KFMIRL)
        )
        val allowed = listOf(pair.z until pair.z + OptimizerW9.Z_BYTES) + torque
        val outside = SweepOracles.nonChecksumChangedOffsets(before, after).filter { at -> allowed.none { at in it } }
        assertTrue(
            outside.isEmpty(),
            "$what changed ${outside.size} bytes outside KFLDIMX, KFMIOP and KFMIRL z, first at " +
                outside.take(5).joinToString { "0x" + it.toString(16) }
        )
    }
}
