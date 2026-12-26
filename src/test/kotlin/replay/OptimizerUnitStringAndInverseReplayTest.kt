package replay

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import org.junit.jupiter.api.Tag
import replay.OptimizerW9Interactions.openView
import replay.OptimizerW9Interactions.applyProfile
import replay.OptimizerW9Interactions.assertCalibrationWithoutKfldrl
import replay.OptimizerW9Interactions.assertExportWithoutKfldrl
import replay.OptimizerW9Interactions.assertKfldimxCells
import replay.OptimizerW9Interactions.assertNoKfldrlSuggestion
import replay.OptimizerW9Interactions.awaitSteadyDutyAnalysis
import replay.OptimizerW9Interactions.calibrationValues
import replay.OptimizerW9Interactions.exportSelected
import replay.OptimizerW9Interactions.offeredExports
import replay.OptimizerW9Interactions.openSettings
import replay.OptimizerW9Interactions.suggestedDuty
import replay.OptimizerW9Interactions.uncheckExport
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * Optimizer decisions that must not depend on what the XDF's axis unit text says (#174), and the KFMIRL it
 * suggests (#171), on the 551M stock BIN with the W9 logs.
 *
 * The XDF variants are the shipped 8D0907551M-20190711.xdf with one `<units>` element edited.
 *
 * KFLDRL's x axis is the controller duty ldtvr_w whatever the XDF calls it (Funktionsrahmen LDRPID block
 * diagram KFLDRL (SNM16LDUW, STV10LDSW) fed by ldtvr_w, me7-raw.txt :143465-143472, :144358-144359). KFLDIMX's
 * is plsolr_w in hPa (LDR block diagram plsolr_w -> SPL08LDUW -> KFLDIMX; DAMOS `p_uw_q0p039 ... {hPa}`), read
 * through the chosen definition's equation. Expected cells are [OptimizerW9]'s hand oracle.
 *
 * KFMIRL is "invers zum Kennfeld KFMIOP" (me7-raw.txt :128517), and the stock 0002 KFMIRL is that inverse
 * of the stock KFMIOP, so wherever the Optimizer does not scale KFMIOP its KFMIRL is the BIN's. Which KFMIOP
 * rows the logs scale comes from src/test/resources/optimizer/derive_kfmiop_rows.py
 * ([OptimizerKfmiopLiterals]), which reads the CSVs, the XDF text and the BIN bytes.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class OptimizerUnitStringAndInverseReplayTest {

    private val pair get() = OptimizerW9.me7Pairs.first { it.label == "551M stock" }

    /** `<units>` of the first axis [axis] ("x") of table [title], replaced by [unit]. */
    private fun withAxisUnit(title: String, axis: String, unit: String): (ByteArray) -> ByteArray = { bytes ->
        val text = String(bytes, Charsets.ISO_8859_1)
        val table = text.indexOf("<title>$title</title>")
        val axisAt = text.indexOf("<XDFAXIS id=\"$axis\"", table)
        val units = Regex("<units>[^<]*</units>").find(text, axisAt)!!
        check(units.range.first - axisAt < 600) { "$title axis $axis: the <units> element is not its own" }
        (text.substring(0, units.range.first) + "<units>$unit</units>" + text.substring(units.range.last + 1))
            .toByteArray(Charsets.ISO_8859_1)
    }

    /** Opens the 551M stock BIN with the (edited) XDF and the W9 logs, runs the Optimizer at 0 % overhead. */
    private fun session(xdfTransform: ((ByteArray) -> ByteArray)?, block: ComposeUiTest.(ReplaySession) -> Unit) {
        var logs: File? = null
        var open: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val xdf = ReplayFixtures.file(pair.xdf)
                val session = DraftSessions.open(xdf, ReplayFixtures.file(pair.bin), xdfTransform, family = pair.platform)
                    .also { open = it }
                applyProfile(pair)
                val directory = OptimizerW9Interactions.logDirectory(pair.logs.map { ReplayFixtures.file(it) })
                    .also { logs = it }
                OptimizerW9Interactions.openCarWithLogs(directory)
                val settings = session.fixture.settings
                settings.saveOptimizerSettings(settings.optimizerSettings.value.copy(kfldimxOverheadPercent = 0.0))
                val screen = OptimizerWithSetup()
                runReplayUiTest(testTimeout = 10.minutes) {
                    setContent { session.fixture.ProvideKoin { screen.Content() } }
                    waitForIdle()
                    openSettings()
                    with(screen) { typeInSetup("setup-kfldimx-overhead", "0") }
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

    /** #174: a KFLDRL x axis without the unit '%' is still the controller duty: no KFLDRL is suggested or offered. */
    @Test
    fun `KFLDRL is refused when its x axis carries no unit`() {
        session(withAxisUnit("KFLDRL", "x", "")) { open ->
            openView("Boost Control")
            assertNoKfldrlSuggestion()
            assertCalibrationWithoutKfldrl()
            assertExportWithoutKfldrl()

            // Only KFLDIMX is written: the chain offers KFMIOP/KFMIRL/KFPBRK too, which this test leaves out.
            val before = open.bytes()
            openView("Signal chain")
            val offered = offeredExports()
            assertTrue("kfldrl" !in offered, "maps Export offers: $offered")
            for (map in offered - "kfldimx") uncheckExport(map)
            assertEquals(OptimizerW9.written(1), exportSelected(1), "Export status")
            val outside = SweepOracles.nonChecksumChangedOffsets(before, open.bytes())
                .filter { it !in pair.z until pair.z + OptimizerW9.Z_BYTES }
            assertTrue(outside.isEmpty(), "bytes changed outside KFLDIMX z, first at ${outside.take(5)}")
        }
    }

    /** #174: KFLDIMX's x axis labelled kPa (equation unchanged) is still plsolr_w in hPa. */
    @Test
    fun `KFLDIMX is binned by hPa when its x axis unit reads kPa`() {
        session(withAxisUnit("KFLDIMX", "x", "kPa")) {
            openView("Boost Control")
            assertKfldimxCells("suggested at 0 % overhead, x axis labelled kPa", "opt-kfldimx-suggested", pair) {
                suggestedDuty(it, 0.0)
            }
        }
    }

    // Verify-Guard: passes on master by design. Before #174 an unknown or empty unit already fell back to hPa;
    // this pins the Funktionsrahmen's reading (hPa) for an unlabelled axis so a later unit lookup cannot change it.
    @Test
    fun `KFLDIMX is binned by hPa when its x axis has no unit`() {
        session(withAxisUnit("KFLDIMX", "x", "")) {
            openView("Boost Control")
            assertKfldimxCells("suggested at 0 % overhead, x axis without unit", "opt-kfldimx-suggested", pair) {
                suggestedDuty(it, 0.0)
            }
        }
    }

    /**
     * #171: KFMIRL is the KFMIRL-screen inverse of KFMIOP. A KFMIRL row whose bracketing KFMIOP rows the logs
     * leave alone keeps the BIN's values (stock Bosch data: the inverse of the stock KFMIOP), within 0.05 %
     * load; the 7000 rpm row lies above KFMIOP's last rpm and stays exactly as the BIN has it. The old index-paired
     * cubic inverse paired 7000 rpm with KFMIOP's 6520 row (+5..16 points) and deviated up to 1.6 points in range.
     */
    @Test
    fun `KFMIRL suggestion is the BIN's where KFMIOP is not scaled and above its last rpm`() {
        session(null) {
            openView("Calibration")
            val kfmirl = OptimizerW9.Table("kfmirl", 0x14BEE, 16, 12, 0.023438)
            val shown = calibrationValues(kfmirl, "suggested")
            val unscaled = OptimizerKfmiopLiterals.kfmirl.withIndex().filter { !it.value.bracketScaled }
            assertTrue(unscaled.size >= 10, "the oracle leaves at least ten KFMIRL rows unscaled: ${unscaled.size}")
            val wrong = unscaled.flatMap { (r, row) ->
                val tolerance = if (row.bracket.isEmpty()) 0.006 else 0.05
                row.stock.indices.mapNotNull { c ->
                    val error = abs(shown[r][c] - row.stock[c])
                    if (error <= tolerance) null
                    else "KFMIRL (${row.rpm} rpm, col $c) shows ${shown[r][c]}, BIN ${row.stock[c]}"
                }
            }
            assertTrue(wrong.isEmpty(), "KFMIRL suggestion differs from the BIN where KFMIOP is not scaled:\n" +
                wrong.take(12).joinToString("\n"))
        }
    }
}
