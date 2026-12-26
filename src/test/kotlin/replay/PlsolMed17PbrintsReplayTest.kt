package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import replay.AxisRescalerKfzwSession.openRail
import replay.ClosedOpenLoopW8.exists
import replay.ClosedOpenLoopW8.waitFor
import replay.InjectionW7.chartSeries
import replay.InjectionW7.field
import replay.InjectionW7.fieldHolding
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.textUnderTag
import ui.navigation.NavigationState
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * #220: the MED17 PLSOL curve is the manifold setpoint psrs_w the MED17 Funktionsrahmen (MED17.1.62) computes in
 * BGRLSOL, Bild PSRS (l.181930-181948): `psrs_w = rl2psrs(rlsol_w, rlrints_w, fupsrls_w, pbrints_w)`. At lambda <= 1
 * (WOT) rlrints_w is 0 (BGLWM l.48038), so psrs_w = rlsol_w / fupsrls_w + pbrints_w, with the target residual-gas
 * partial pressure pbrints_w (BGLWM l.48352). The MED17 FR has no fpbrkds, no fho and no vpsspls term, so the ME7
 * constants (pirg = 70 * fho, / 1.016, / 1.016) must not be in the curve.
 *
 * Public data only: the car's files are the 551M example BIN and XDF, and the logs are DS1-format CSVs written
 * here with hand-chosen values. The platform is MED17, so the screen reads them with the MED17 parser.
 *
 * Hand arithmetic (WOT rows only; the idle row's fupsrls_w 0.5 and pbrints_w 999 must not count):
 *  - means: pu_w (1000 + 1010) / 2 = 1005.0, tans (18 + 30) / 2 = 24.0, fupsrls_w (0.1000 + 0.1100) / 2 = 0.1050,
 *    pbrints_w (30 + 50) / 2 = 40.0.
 *  - psrs at load 50 -> 50 / 0.105 + 40 = 476.190 + 40 = 516.190; load 100 -> 952.381 + 40 = 992.381;
 *    load 150 -> 1428.571 + 40 = 1468.571. (The ME7 constants would give (476.190 + 70 * 1005 / 1013) / 1.032256 =
 *    529.6 at load 50.)
 *  - a log with no pbrints_w column: 476.190 / 952.381 / 1428.571.
 */
@OptIn(ExperimentalTestApi::class)
class PlsolMed17PbrintsReplayTest : ReplayTestBase() {

    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")

    private val WITH_PBRINTS = listOf(516.190, 992.381, 1468.571)
    private val WITHOUT_PBRINTS = listOf(476.190, 952.381, 1428.571)

    private fun log(name: String, withPbrints: Boolean): File {
        val dir = Files.createTempDirectory("mxt-plsol-med17-").toFile().also { it.deleteOnExit() }
        val pb = if (withPbrints) ",Pbrints(pbrints_w) (hPa)" else ""
        fun row(t: Double, load: Double, psrg: Double, pu: Double, wdkba: Double, fup: Double, pbrints: Double, tans: Double) =
            "$t,$load,$psrg,$pu,$wdkba,$fup,$tans" + if (withPbrints) ",$pbrints" else ""
        val text = listOf(
            "DS1 firmware:test,MED17",
            "Time(s),Load(rl_w) (%),Pressure(psrg_w) (hPa),Baro(pu_w) (hPa),Throttle(wdkba) (%)," +
                "Ve(fupsrls_w) (-),Charge temp(tans) (C)$pb",
            row(0.0, 40.0, 900.0, 1000.0, 20.0, 0.5, 999.0, 50.0),
            row(0.1, 150.0, 1500.0, 1000.0, 95.0, 0.1000, 30.0, 18.0),
            row(0.2, 160.0, 1580.0, 1010.0, 95.0, 0.1100, 50.0, 30.0),
        ).joinToString("\n")
        return File(dir, name).also { it.writeText(text); it.deleteOnExit() }
    }

    private fun session(logFile: File, test: SkikoComposeUiTest.() -> Unit) =
        ClosedOpenLoopW8.onPlatform(EcuPlatform.MED17) {
            LogsCar.install(EcuPlatform.MED17, bin, xdf).use { car ->
                val chooser = FakeFileChooser()
                val nav = NavigationState()
                runReplayUiTest(size = Size(1800f, 1400f), testTimeout = 5.minutes) {
                    showCarApp(chooser, nav, fixture = car.fixture)
                    runOnUiThread { nav.openStep(CalibrationStepId.BOOST_REQUEST) }
                    waitForIdle()
                    val results = importOnTool(chooser, listOf(logFile))
                    assertTrue(results.any { it.startsWith("Imported ") }, "the log is imported: $results")
                    assertTrue(waitFor(30_000) { chartSeries().size == 2 }, "the logged series never appeared")
                    test()
                }
            }
        }

    /** The requested MED17 curve (`Boost for the load`, mbar absolute only) at loads 50, 100 and 150 against [hpa]. */
    private fun SkikoComposeUiTest.assertRequested(what: String, hpa: List<Double>) {
        val points = chartSeries().single { it.name == "Boost for the load" }.points.toMap()
        for ((load, expected) in listOf(50.0, 100.0, 150.0).zip(hpa)) {
            val shown = points[load] ?: fail("$what: Boost for the load has no point at load $load")
            assertEquals(expected, shown, 0.1, "$what: Boost for the load at load $load")
        }
    }

    private fun SkikoComposeUiTest.requestedCurves() =
        chartSeries().filter { it.name == "Boost for the load" }.map { it.points }

    private fun SkikoComposeUiTest.holds(value: String) = runCatching { fieldHolding(value).assertExists() }.isSuccess

    @Test
    fun `MED17 PLSOL shows psrs_w from the logged fupsrls_w and pbrints_w and keeps them (#220)`() {
        session(log("2025-01-01_00.00.00_log.csv", withPbrints = true)) {
            // The curve first: the FR's psrs_w in mbar absolute only (no PSI toggle on MED17).
            assertTrue(!exists("plsol-unit-toggle"), "MED17 Boost Request is mbar absolute only")
            assertRequested("log means, mbar absolute", WITH_PBRINTS)

            for (value in listOf("1005.0", "24.0", "0.1050", "40.0")) {
                assertTrue(waitFor(10_000) { holds(value) }, "no field holds the WOT mean $value")
            }
            assertTrue(!exists("plsol-pbrints-note"), "pbrints_w was logged: no note about a missing one")
            assertTrue(!exists("plsol-pbrints-chart-note"), "pbrints_w was logged: no chart note about a missing one")
            val curves = requestedCurves()

            // Leaving the screen and coming back keeps the inputs and the curve.
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
            openStep(CalibrationStepId.BOOST_REQUEST)
            for (value in listOf("1005.0", "24.0", "0.1050", "40.0")) assertTrue(holds(value), "back from KFZWOP: $value")
            assertEquals(curves, requestedCurves(), "the curve after navigating away and back")

            // A typed pbrints_w moves the whole curve by the same hPa (no scaling term on it): 40 -> 60 adds 20.
            fieldHolding("40.0").performTextReplacement("60")
            waitForIdle()
            assertRequested("pbrints typed 60", WITH_PBRINTS.map { it + 20.0 })
        }
    }

    @Test
    fun `a log without pbrints_w leaves the field at 0 with a field note and a chart note, and a typed value replaces both (#220)`() {
        session(log("2025-01-02_00.00.00_log.csv", withPbrints = false)) {
            assertRequested("no pbrints_w, mbar absolute", WITHOUT_PBRINTS)
            assertTrue(waitFor(10_000) { holds("0.1050") }, "fupsrls_w mean not filled in")
            assertTrue(holds("0.0"), "the pbrints_w field is not at 0")
            assertTrue(exists("plsol-pbrints-note"), "no note that pbrints_w was not logged")
            val missing = "pbrints_w is missing from the log: using 0.0 hPa, so the curve reads low by about pbrints_w " +
                "(around 340 hPa at WOT on stock 404E). Log pbrints_w or enter it."
            assertEquals(missing, textUnderTag("plsol-pbrints-note"), "the note under the field")
            assertTrue(exists("plsol-pbrints-chart-note"), "no note on the chart")
            assertEquals(missing, textUnderTag("plsol-pbrints-chart-note"), "the note on the chart")

            // Typing a value replaces the warning with a statement that the entered value is in use, in both places.
            fieldHolding("0.0").performTextReplacement("340")
            waitForIdle()
            assertRequested("pbrints typed 340", WITHOUT_PBRINTS.map { it + 340.0 })
            val typed = "pbrints_w entered by hand: using 340.0 hPa"
            assertEquals(typed, textUnderTag("plsol-pbrints-note"), "the note under the field after typing")
            assertEquals(typed, textUnderTag("plsol-pbrints-chart-note"), "the note on the chart after typing")
        }
    }

    @Test
    fun `a typed pbrints_w is not reported as missing after leaving the screen and returning (#220)`() {
        session(log("2025-01-03_00.00.00_log.csv", withPbrints = false)) {
            assertTrue(waitFor(10_000) { holds("0.1050") }, "fupsrls_w mean not filled in")
            fieldHolding("0.0").performTextReplacement("340")
            waitForIdle()
            assertEquals("pbrints_w entered by hand: using 340.0 hPa", textUnderTag("plsol-pbrints-chart-note"))

            openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
            openStep(CalibrationStepId.BOOST_REQUEST)
            assertTrue(waitFor(30_000) { chartSeries().size == 2 }, "the logged series never came back")
            waitForIdle()
            assertTrue(holds("340.0"), "the typed pbrints_w is kept")
            // 340 hPa is in the curve, so no note may say the curve reads low or ask for the value.
            assertRequested("typed 340, after returning", WITHOUT_PBRINTS.map { it + 340.0 })
            val typed = "pbrints_w entered by hand: using 340.0 hPa"
            assertEquals(typed, textUnderTag("plsol-pbrints-note"), "the note under the field after returning")
            assertEquals(typed, textUnderTag("plsol-pbrints-chart-note"), "the note on the chart after returning")
        }
    }

    @Test
    fun `a typed pbrints_w is not reported as missing on return when no log is loaded (#220)`() {
        ClosedOpenLoopW8.onPlatform(EcuPlatform.MED17) {
            LogsCar.install(EcuPlatform.MED17, bin, xdf).use { car ->
                val chooser = FakeFileChooser()
                val nav = NavigationState()
                runReplayUiTest(size = Size(1800f, 1400f), testTimeout = 5.minutes) {
                    showCarApp(chooser, nav, fixture = car.fixture)
                    runOnUiThread { nav.openStep(CalibrationStepId.BOOST_REQUEST) }
                    waitForIdle()
                    fieldHolding("0.0").performTextReplacement("340")
                    waitForIdle()
                    assertEquals("pbrints_w entered by hand: using 340.0 hPa", textUnderTag("plsol-pbrints-note"))

                    openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
                    openStep(CalibrationStepId.BOOST_REQUEST)
                    waitForIdle()
                    assertTrue(holds("340.0"), "the typed pbrints_w is kept")
                    assertEquals(
                        "pbrints_w entered by hand: using 340.0 hPa",
                        textUnderTag("plsol-pbrints-note"),
                        "the note under the field after returning with no log loaded",
                    )
                }
            }
        }
    }

    @Test
    fun `a typed 0 pbrints_w stays entered by hand after leaving and returning and no-log notes omit log wording (#314)`() {
        ClosedOpenLoopW8.onPlatform(EcuPlatform.MED17) {
            LogsCar.install(EcuPlatform.MED17, bin, xdf).use { car ->
                val chooser = FakeFileChooser()
                val nav = NavigationState()
                runReplayUiTest(size = Size(1800f, 1400f), testTimeout = 5.minutes) {
                    showCarApp(chooser, nav, fixture = car.fixture)
                    runOnUiThread { nav.openStep(CalibrationStepId.BOOST_REQUEST) }
                    waitForIdle()

                    val initialNote = textUnderTag("plsol-pbrints-note").orEmpty()
                    assertTrue(
                        "from the log" !in initialNote && "this log" !in initialNote,
                        "No-log default note must not claim a log is missing pbrints_w: '$initialNote'"
                    )
                    assertTrue(
                        "reads low" in initialNote,
                        "Default 0.0 hPa must still warn that the curve reads low: '$initialNote'"
                    )

                    fieldHolding("0.0").performTextReplacement("0")
                    waitForIdle()
                    assertEquals(
                        "pbrints_w entered by hand: using 0.0 hPa",
                        textUnderTag("plsol-pbrints-note"),
                        "Typing 0 marks pbrints_w as entered by hand"
                    )

                    openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
                    openStep(CalibrationStepId.BOOST_REQUEST)
                    waitForIdle()
                    assertEquals(
                        "pbrints_w entered by hand: using 0.0 hPa",
                        textUnderTag("plsol-pbrints-note"),
                        "Returning to Boost Request must keep typed 0 as entered by hand (#314)"
                    )
                }
            }
        }
    }
}
