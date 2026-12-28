package replay

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.runtime.remember
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ui.navigation.NavigationState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.jupiter.api.Tag
import replay.LdrpidW4Interactions.pressWrite
import replay.LdrpidW4Interactions.writeStatus
import replay.OptimizerW9Interactions.askWrite
import replay.OptimizerW9Interactions.confirmWrite
import replay.LdrpidW4Interactions.textUnder
import replay.OptimizerW9Interactions.openView
import replay.OptimizerW9Interactions.applyProfile
import replay.OptimizerW9Interactions.assertKfldimxAxes
import replay.OptimizerW9Interactions.assertKfldimxCells
import replay.OptimizerW9Interactions.awaitSteadyDutyAnalysis
import replay.OptimizerW9Interactions.offeredExports
import replay.OptimizerW9Interactions.suggestedDuty
import replay.OptimizerW9Interactions.uncheckExport
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * #317: every 551M XDF reads the words at 0x12B26 twice: as KFLDIMX's own load axis (0.039063 * X) and as the
 * table SPL08LDUW (0.078126 * X). Signal Chain must detect that like LDRPID does (#173), bin and write by the
 * scale the tuner chose, KFLDIMX's own being the default, and name the choice in the write confirmation.
 *
 * `8D0907551M-0002 (stock MAP 5120).bin` holds words 3200 3840 4480 5120 7040 8960 10880 12800 there
 * (xxd; exactly half the stock BIN's 6400 .. 25600). Hand: 3200 * 0.039063 = 125.0, 12800 * 0.039063 = 500.0;
 * 3200 * 0.078126 = 250.0, 12800 * 0.078126 = 1000.0. `derive_ldrpid_w4.py` ("at_spl08lduw") puts the same
 * words at 250..1000 hPa for the 5120 sensor. The logs and the 256 KFLDIMX z bytes are the stock BIN's
 * (`cmp -l -i 0x1D65C:0x1D65C -n 256` shows no difference), so at 250..1000 hPa the cells are the stock pair's
 * W9 oracle cells ([OptimizerW9] ME7_STOCK_CELLS: same duties and words in the same columns); at 125..500 hPa
 * they are ME7_5120_CELLS.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class OptimizerKfldimxAxisReplayTest {

    private val stockPair get() = OptimizerW9.me7Pairs.first { it.label == "551M stock" }

    /** The 5120-sensor stock BIN read at KFLDIMX's own scale (125..500 hPa): the nyet pair's words and cells. */
    private val ownScale
        get() = OptimizerW9.me7Pairs.first { it.label == "551M nyet 5120" }
            .copy(label = "551M stock MAP 5120", bin = "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin")

    /** The same BIN read at SPL08LDUW's scale (250..1000 hPa): the stock pair's cells at 0.078126 hPa per word. */
    private val spl08lduwScale get() = ownScale.copy(cells = stockPair.cells, xFactor = 0.078126)

    private fun session(block: ComposeUiTest.(ReplaySession) -> Unit) {
        var logs: File? = null
        var open: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val pair = ownScale
                val session = DraftSessions.open(
                    ReplayFixtures.file(pair.xdf), ReplayFixtures.file(pair.bin), null, family = pair.platform
                ).also { open = it }
                applyProfile(pair)
                val directory = OptimizerW9Interactions.logDirectory(pair.logs.map { ReplayFixtures.file(it) })
                    .also { logs = it }
                OptimizerW9Interactions.openCarWithLogs(directory)
                val settings = session.fixture.settings
                settings.saveOptimizerSettings(settings.optimizerSettings.value.copy(kfldimxOverheadPercent = 0.0))
                runReplayUiTest(testTimeout = 10.minutes) {
                    setContent {
                        val navigation = remember { NavigationState(initialEcuPlatform = pair.platform, initialCarOpen = true) }
                        MxTAppWithCar(navigation, fixture = session.fixture)
                    }
                    openStep(CalibrationStepId.SIGNAL_CHAIN)
                    setInSetup("setup-kfldimx-overhead" to "0")
                    awaitSteadyDutyAnalysis(pair.wotRows)
                    block(session)
                }
            }
        } finally {
            try {
                open?.close()
            } finally {
                logs?.deleteRecursively()
            }
        }
    }

    private fun ComposeUiTest.openBoostKfldimx() {
        openStep(CalibrationStepId.BOOST_CONTROL)
        openView("KFLDIMX")
    }

    /** SPL08LDUW's reading of the load axis: the second choice. Leaves Signal Chain open, judged again. */
    private fun ComposeUiTest.chooseSpl08lduw() {
        openBoostKfldimx()
        with(OptimizerW9Interactions) { onNodeWithTag("ldrpid-options-toggle").scrolledToIfScrollable() }.performClick()
        waitForIdle()
        with(OptimizerW9Interactions) { onNodeWithTag("ldrpid-kfldimx-axis-choice-1", useUnmergedTree = true).scrolledToIfScrollable() }.performClick()
        waitForIdle()
        with(OptimizerW9Interactions) { onNodeWithTag("ldrpid-options-toggle").scrolledToIfScrollable() }.performClick()
        waitForIdle()
        // The analysis runs again with the chosen scale: wait for its table
        waitUntil(timeoutMillis = 180_000) {
            textUnder("$SUGGESTED-x-0")?.toDoubleOrNull()?.let { kotlin.math.abs(it - 250.0) < 0.1 } == true
        }
        openStep(CalibrationStepId.SIGNAL_CHAIN)
        awaitSteadyDutyAnalysis(ownScale.wotRows)
    }

    private fun words(image: ByteArray, at: Int, count: Int) = List(count) { OptimizerW9.u16(image, at + 2 * it) }

    @Test
    fun `Boost Control on the 5120 BIN says SPL08LDUW reads the load axis twice as large and bins by KFLDIMX's own axis`() {
        session {
            openBoostKfldimx()
            val notice = textUnder(NOTICE)
            assertTrue(notice != null, "Boost Control must say that SPL08LDUW reads the same words at another scale")
            for (part in listOf("0x12B26", "'SPL08LDUW'", "125–500 hPa", "250–1000 hPa")) {
                assertTrue(part in notice, "the notice must contain $part, it reads: $notice")
            }
            assertKfldimxAxes(SUGGESTED, ownScale)
            assertKfldimxCells("suggested at 0 % overhead, KFLDIMX's own axis", SUGGESTED, ownScale) {
                suggestedDuty(it, 0.0)
            }
        }
    }

    @Test
    fun `choosing SPL08LDUW's scale bins the suggestion on 250 to 1000 hPa`() {
        session {
            chooseSpl08lduw()
            openBoostKfldimx()
            assertKfldimxAxes(SUGGESTED, spl08lduwScale)
            assertKfldimxCells("suggested at 0 % overhead, SPL08LDUW's scale", SUGGESTED, spl08lduwScale) {
                suggestedDuty(it, 0.0)
            }
        }
    }

    @Test
    fun `Signal chain write on SPL08LDUW's scale names it and leaves the x axis words as they are`() {
        session { open ->
            chooseSpl08lduw()
            val before = open.bytes()
            val pair = spl08lduwScale
            val offered = offeredExports()
            assertTrue("kfldimx" in offered, "maps the band offers: $offered")
            for (map in offered - "kfldimx") uncheckExport(map)
            val warning = askWrite()
            assertTrue(warning != null, "the confirmation must name the other definition of the load axis")
            for (part in listOf("'SPL08LDUW'", "0x12B26", "breakpoints on 'SPL08LDUW' scale (250–1000 hPa)")) {
                assertTrue(part in warning, "the confirmation must contain $part, it reads: $warning")
            }
            assertEquals(OptimizerW9.written(1), confirmWrite(), "write status")
            assertWrittenAs(pair, before, open.bytes())
        }
    }

    @Test
    fun `Boost Control write on SPL08LDUW's scale writes the same bytes`() {
        session { open ->
            chooseSpl08lduw()
            val before = open.bytes()
            openBoostKfldimx()
            pressWrite("KFLDIMX")
            val warning = textUnder("ldrpid-kfldimx-write-axis-warning")
            assertTrue(warning != null, "Boost Control names the scale it writes")
            assertTrue("breakpoints on 'SPL08LDUW' scale (250–1000 hPa)" in warning, "Boost Control warns: $warning")
            onNodeWithText("Yes").performClick()
            waitForIdle()
            waitUntil(timeoutMillis = 30_000) { writeStatus() != null }
            assertEquals("Written", writeStatus())
            assertWrittenAs(spl08lduwScale, before, open.bytes())
        }
    }

    @Test
    fun `the default write names KFLDIMX's own axis scale and writes the cells of the 125 to 500 hPa columns`() {
        session { open ->
            val before = open.bytes()
            val offered = offeredExports()
            for (map in offered - "kfldimx") uncheckExport(map)
            val warning = askWrite()
            assertTrue(warning != null, "the confirmation must name the other definition of the load axis")
            assertTrue("KFLDIMX's own axis scale (125–500 hPa)" in warning, "the confirmation reads: $warning")
            assertEquals(OptimizerW9.written(1), confirmWrite(), "write status")
            val after = open.bytes()
            val pair = ownScale
            assertEquals(pair.xWords, words(after, pair.xAxisAt, OptimizerW9.COLS), "x words stay as the BIN has them")
            for (cell in pair.cells) {
                assertEquals(
                    cell.raw0, OptimizerW9.u16(after, OptimizerW9.cellAddress(pair, cell.row, cell.col)),
                    "KFLDIMX (${cell.row},${cell.col})"
                )
            }
            val outside = SweepOracles.nonChecksumChangedOffsets(before, after)
                .filter { it !in pair.z until pair.z + OptimizerW9.Z_BYTES }
            assertTrue(outside.isEmpty(), "bytes changed outside KFLDIMX z, first at ${outside.take(5)}")
        }
    }

    @Test
    fun `both definitions of a detected 5120 load axis write the same KFLDIMX words`() {
        fun writtenCells(useSpl08lduw: Boolean): ByteArray {
            var written = byteArrayOf()
            session { open ->
                if (useSpl08lduw) chooseSpl08lduw()
                val before = open.bytes()
                for (map in offeredExports() - "kfldimx") uncheckExport(map)
                assertTrue(askWrite() != null)
                assertEquals(OptimizerW9.written(1), confirmWrite())
                val after = open.bytes()
                assertWrittenAs(ownScale, before, after)
                written = after.copyOfRange(ownScale.z, ownScale.z + OptimizerW9.Z_BYTES)
            }
            return written
        }
        kotlin.test.assertContentEquals(writtenCells(false), writtenCells(true))
    }

    /** The cells of [pair] hold their 0 %-overhead words, the load axis words are the BIN's, nothing else moved. */
    private fun assertWrittenAs(pair: OptimizerW9.Pair, before: ByteArray, after: ByteArray) {
        assertEquals(pair.xWords, words(after, pair.xAxisAt, OptimizerW9.COLS), "x words at 0x12B26 stay as the BIN has them")
        for (cell in pair.cells) {
            assertEquals(
                cell.raw0, OptimizerW9.u16(after, OptimizerW9.cellAddress(pair, cell.row, cell.col)),
                "KFLDIMX (${cell.row},${cell.col}) at ${pair.rpm[cell.row]} rpm"
            )
        }
        val outside = SweepOracles.nonChecksumChangedOffsets(before, after)
            .filter { it !in pair.z until pair.z + OptimizerW9.Z_BYTES }
        assertTrue(outside.isEmpty(), "bytes changed outside KFLDIMX z, first at ${outside.take(5)}")
    }

    private companion object {
        const val NOTICE = "ldrpid-kfldimx-axis-notice"
        const val SUGGESTED = "ldrpid-kfldimx-calculated"
    }
}
