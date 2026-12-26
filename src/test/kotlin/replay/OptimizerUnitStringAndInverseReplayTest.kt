package replay

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.runtime.remember
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ui.navigation.NavigationState
import androidx.compose.ui.test.ExperimentalTestApi
import org.junit.jupiter.api.Tag
import replay.OptimizerW9Interactions.openView
import replay.OptimizerW9Interactions.applyProfile
import replay.OptimizerW9Interactions.assertKfldimxCells
import replay.OptimizerW9Interactions.assertNoKfldrlSuggestion
import replay.OptimizerW9Interactions.awaitSteadyDutyAnalysis
import replay.OptimizerW9Interactions.exportSelected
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
 * Decisions that must not depend on what the XDF's axis unit text says (#174), on the 551M stock BIN with the W9
 * logs. The KFMIRL the analysis suggests (#171) is in [OptimizerKfmiopLiteralsTest].
 *
 * The XDF variants are the shipped 8D0907551M-20190711.xdf with one `<units>` element edited.
 *
 * KFLDRL's x axis is the controller duty ldtvr_w whatever the XDF calls it (Funktionsrahmen LDRPID block
 * diagram KFLDRL (SNM16LDUW, STV10LDSW) fed by ldtvr_w, me7-raw.txt :143465-143472, :144358-144359). KFLDIMX's
 * is plsolr_w in hPa (LDR block diagram plsolr_w -> SPL08LDUW -> KFLDIMX; DAMOS `p_uw_q0p039 ... {hPa}`), read
 * through the chosen definition's equation. Expected cells are [OptimizerW9]'s hand oracle.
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

    private fun ComposeUiTest.openBoost(view: String) {
        openStep(CalibrationStepId.BOOST_CONTROL)
        openView(view)
    }

    /** #174: a KFLDRL x axis without the unit '%' is still the controller duty: no KFLDRL is suggested or offered. */
    @Test
    fun `KFLDRL is refused when its x axis carries no unit`() {
        session(withAxisUnit("KFLDRL", "x", "")) { open ->
            openBoost("KFLDRL")
            assertNoKfldrlSuggestion()

            // Only KFLDIMX is written: the chain offers KFMIOP/KFMIRL/KFPBRK too, which this test leaves out.
            val before = open.bytes()
            openStep(CalibrationStepId.SIGNAL_CHAIN)
            val offered = offeredExports()
            assertTrue("kfldrl" !in offered, "maps the band offers: $offered")
            for (map in offered - "kfldimx") uncheckExport(map)
            assertEquals(OptimizerW9.written(1), exportSelected(1), "write status")
            val outside = SweepOracles.nonChecksumChangedOffsets(before, open.bytes())
                .filter { it !in pair.z until pair.z + OptimizerW9.Z_BYTES }
            assertTrue(outside.isEmpty(), "bytes changed outside KFLDIMX z, first at ${outside.take(5)}")
        }
    }

    /** #174: KFLDIMX's x axis labelled kPa (equation unchanged) is still plsolr_w in hPa. */
    @Test
    fun `KFLDIMX is binned by hPa when its x axis unit reads kPa`() {
        session(withAxisUnit("KFLDIMX", "x", "kPa")) {
            openBoost("KFLDIMX")
            assertKfldimxCells("suggested at 0 % overhead, x axis labelled kPa", "ldrpid-kfldimx-calculated", pair) {
                suggestedDuty(it, 0.0)
            }
        }
    }

    // Verify-Guard: passes on master by design. Before #174 an unknown or empty unit already fell back to hPa;
    // this pins the Funktionsrahmen's reading (hPa) for an unlabelled axis so a later unit lookup cannot change it.
    @Test
    fun `KFLDIMX is binned by hPa when its x axis has no unit`() {
        session(withAxisUnit("KFLDIMX", "x", "")) {
            openBoost("KFLDIMX")
            assertKfldimxCells("suggested at 0 % overhead, x axis without unit", "ldrpid-kfldimx-calculated", pair) {
                suggestedDuty(it, 0.0)
            }
        }
    }
}
