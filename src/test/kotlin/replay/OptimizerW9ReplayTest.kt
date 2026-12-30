package replay

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import data.model.EcuPlatform
import domain.model.optimizer.OptimizerCalculator
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import replay.OptimizerW9Interactions.applyProfile
import replay.OptimizerW9Interactions.assertFeedForwardOffers
import replay.OptimizerW9Interactions.assertFeedForwardRefused
import replay.OptimizerW9Interactions.assertKfldimxAxes
import replay.OptimizerW9Interactions.assertKfldimxCells
import replay.OptimizerW9Interactions.assertLogsBar
import replay.OptimizerW9Interactions.assertNoKfldrlSuggestion
import replay.OptimizerW9Interactions.awaitAnalysis
import replay.OptimizerW9Interactions.awaitSteadyDutyAnalysis
import replay.OptimizerW9Interactions.logDirectoryWithoutPvdg1
import replay.OptimizerW9Interactions.openView
import replay.OptimizerW9Interactions.reloadLogs
import replay.OptimizerW9Interactions.selectBoostControlMode
import replay.OptimizerW9Interactions.suggestedDuty
import replay.OptimizerW9Interactions.writeKfldimx
import replay.OptimizerW9Interactions.writeFeedForwardKfldrlCheckedAgainstLogs
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import ui.navigation.NavigationState
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * Workflow 9, Boost Control as a tuner runs it: load a directory of WOT logs, read
 * the suggested KFLDIMX, write it, run again with more overhead on the written BIN,
 * and reopen. Expected values and their derivations are in [OptimizerW9].
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class OptimizerW9ReplayTest {

    private companion object {
        const val CURRENT = "ldrpid-kfldimx-original"
        const val SUGGESTED = "ldrpid-kfldimx-calculated"
    }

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
                val settings = open.fixture.settings
                settings.saveOptimizerSettings(settings.optimizerSettings.value.copy(mapToleranceMbar = OptimizerW9.STEADY_TOLERANCE_HPA))
                runReplayUiTest(testTimeout = 5.minutes) {
                    showBoostControl(open)
                    awaitSteadyDutyAnalysis(OptimizerW9.PVDG1_LOG_WOT_ROWS)
                    assertLogsBar(1, OptimizerW9.PVDG1_LOG_WOT_ROWS)
                    openBoostKfldimx()
                    val rowE = pair.copy(cells = pair.cells.filter { it.row == 10 && it.col == 6 })
                    awaitKfldimxCells("row E without pvdg1_w", SUGGESTED, rowE) {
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
                session(OptimizerW9.withLoggedDuties(pair, file), file)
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
                    showBoostControl(open)
                    awaitAnalysis(pair.boostRows)
                    assertLogsBar(pair.logs.size, pair.boostRows)
                    // The logs' requests lie between the first two KFLDIMX columns: the duty that held them would need
                    // more than 100 % there, so nothing is offered and the BIN stays as it is.
                    // Bosch PID linearizes, and no rpm row of these logs can be: nothing of either boost map is offered.
                    selectBoostControlMode(OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID)
                    waitForIdle()
                    selectBoostControlMode(OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL)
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
                        activeFixture.value?.let { f -> key(generation.value) { AppOn(f, pair) } }
                    }
                    openStep(CalibrationStepId.BOOST_CONTROL)
                    awaitAnalysis(pair.boostRows)
                    assertLogsBar(pair.logs.size, pair.boostRows)
                    assertFeedForwardOffers()

                    // Write suggested KFLDRL to the draft and verify strictly KFLDRL Z bytes changed (KFLDIMX untouched).
                    writeFeedForwardKfldrlCheckedAgainstLogs(
                        open, "MED17", pair.label, xdf, file(pair.bin), pair.logs.map(file)
                    )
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
                    openStep(CalibrationStepId.BOOST_CONTROL)
                    awaitAnalysis(pair.boostRows)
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
                    open.fixture.settings.optimizerSettings.value.copy(kfldimxOverheadPercent = 0.0, mapToleranceMbar = OptimizerW9.STEADY_TOLERANCE_HPA)
                )
                runReplayUiTest(testTimeout = 10.minutes) {
                    setContent {
                        activeFixture.value?.let { f -> key(generation.value) { AppOn(f, pair) } }
                    }
                    waitForIdle()

                    // ── 1. Overhead 0: the suggestion is the logged steady-state duty ──
                    setInSetup("setup-kfldimx-overhead" to "0")
                    awaitSteadyDutyAnalysis(pair.boostRows)
                    assertLogsBar(pair.logs.size, pair.boostRows)
                    openStep(CalibrationStepId.BOOST_CONTROL)
                    openView("KFLDRL")
                    assertNoKfldrlSuggestion()
                    openBoostKfldimx()
                    assertKfldimxAxes(CURRENT, pair)
                    assertShownRaws("stock", pair) { it.stockRaw }
                    assertKfldimxAxes(SUGGESTED, pair)
                    awaitKfldimxCells("suggested at 0 % overhead", SUGGESTED, pair) { suggestedDuty(it, 0.0) }

                    // ── 2. Write it ──
                    openBoostKfldimx()
                    writeKfldimx()
                    val first = open.bytes()
                    assertWrittenWords("write at 0 %", pair, first) { it.raw0 }
                    assertOnlyKfldimx("write at 0 %", pair, stock, first)
                    open.awaitShownMatchesDisk()
                    reloadLogs()
                    awaitShownRaws("after the write at 0 %", pair) { it.raw0 }

                    // ── 3. Run again on the written BIN, with 8 % overhead ──
                    setInSetup("setup-kfldimx-overhead" to "8")
                    openBoostKfldimx()
                    reloadLogs()
                    awaitKfldimxCells("suggested at 8 % overhead", SUGGESTED, pair) { suggestedDuty(it, 8.0) }
                    writeKfldimx()
                    val second = open.bytes()
                    assertWrittenWords("write at 8 %", pair, second) { it.raw8 }
                    assertOnlyKfldimx("write at 8 %", pair, stock, second)
                    open.awaitShownMatchesDisk()
                    reloadLogs()
                    awaitShownRaws("after the write at 8 %", pair) { it.raw8 }

                    // ── 4. The suggestion at 0 % again, written over the 8 % one ──
                    setInSetup("setup-kfldimx-overhead" to "0")
                    openBoostKfldimx()
                    reloadLogs()
                    awaitKfldimxCells("suggested at 0 % again", SUGGESTED, pair) { suggestedDuty(it, 0.0) }
                    writeKfldimx()
                    val third = open.bytes()
                    assertWrittenWords("write at 0 % again", pair, third) { it.raw0 }
                    assertOnlyKfldimx("stock to the third write", pair, stock, third)
                    open.awaitShownMatchesDisk()
                    reloadLogs()
                    awaitShownRaws("after the third write", pair) { it.raw0 }

                    // ── 5. Reopen the BIN as it was after each write, in a fresh session ──
                    val writes: List<Triple<String, ByteArray, (OptimizerW9.Cell) -> Int>> = listOf(
                        Triple("write-0", first, { it.raw0 }),
                        Triple("write-8", second, { it.raw8 }),
                        Triple("write-0-again", third, { it.raw0 })
                    )
                    for ((label, image, raw) in writes) {
                        val copy = File(snapshots, "$label-${File(pair.bin).name}").apply { writeBytes(image) }
                        activeFixture.value = null
                        waitForIdle()
                        open.close()
                        open = DraftSessions.open(xdf, copy, family = pair.platform).also { session = it }
                        applyProfile(pair)
                        // A fresh session is a new car: its R0 gets the same logs, read again with this BIN
                        OptimizerW9Interactions.openCarWithLogs(directory)
                        activeFixture.value = open.fixture
                        generation.value++
                        waitForIdle()
                        awaitSteadyDutyAnalysis(pair.boostRows)
                        openBoostKfldimx()
                        awaitShownRaws("$label reopened", pair, raw)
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

    /** The whole app on the open car of [fixture]. */
    @Composable
    private fun AppOn(fixture: TestCarFixture, pair: OptimizerW9.Pair) {
        val navigation = remember { NavigationState(initialEcuPlatform = pair.platform, initialCarOpen = true) }
        MxTAppWithCar(navigation, fixture = fixture)
    }

    private fun ComposeUiTest.showBoostControl(open: ReplaySession) {
        setContent {
            val navigation = remember { NavigationState(initialEcuPlatform = open.fixture.openCar!!.family, initialCarOpen = true) }
            MxTAppWithCar(navigation, fixture = open.fixture)
        }
        openStep(CalibrationStepId.BOOST_CONTROL)
    }

    private fun ComposeUiTest.openBoostKfldimx() {
        openStep(CalibrationStepId.BOOST_CONTROL)
        openView("KFLDIMX")
    }

    /** The Original KFLDIMX table shows the asserted cells' words as % duty. */
    private fun ComposeUiTest.assertShownRaws(what: String, pair: OptimizerW9.Pair, raw: (OptimizerW9.Cell) -> Int) {
        assertKfldimxCells("Original KFLDIMX, $what", CURRENT, pair) { raw(it) * OptimizerW9.Z_FACTOR }
    }

    private fun ComposeUiTest.awaitShownRaws(what: String, pair: OptimizerW9.Pair, raw: (OptimizerW9.Cell) -> Int) {
        awaitKfldimxCells("Original KFLDIMX, $what", CURRENT, pair) { raw(it) * OptimizerW9.Z_FACTOR }
    }

    private fun ComposeUiTest.awaitKfldimxCells(
        what: String, prefix: String, pair: OptimizerW9.Pair, expected: (OptimizerW9.Cell) -> Double
    ) {
        runCatching {
            waitUntil(timeoutMillis = 180_000) { runCatching { assertKfldimxCells(what, prefix, pair, expected) }.isSuccess }
        }
        assertKfldimxCells(what, prefix, pair, expected)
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
}
