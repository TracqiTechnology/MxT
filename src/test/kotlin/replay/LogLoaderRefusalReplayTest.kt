package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithTag
import data.model.EcuPlatform
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.openRail
import replay.AxisRescalerKfzwSession.tagText
import replay.ClosedOpenLoopW8.exists
import replay.ClosedOpenLoopW8.textExists
import replay.ClosedOpenLoopW8.waitFor
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.keepOnly
import replay.RevisionLogsInteractions.toolLogsLabel
import ui.components.LocalFileChooser
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * #180: the LDRPID, PLSOL and Optimizer screens say why an ME7-family log (here MED9) gave them nothing,
 * instead of reading as if the car had no WOT rows. Closed and Open Loop did already (#151).
 *
 * The logs are the public MED9 ones in `example/med9/logs`. Their column names are the MED9 profile's
 * `logHeaders`, which are the ME7 Funktionsrahmen variable names; the lacking columns below come from
 * `sed -n 21p example/med9/logs/<log>.csv` (the header line), checked against the columns each tool reads:
 *
 *  - LDRPID reads TIME, nmot_w, wdkba, ldtvm, pus_w, pvdks_w, gangi: boost duty (ldtvm) and the actual boost
 *    pressure (pvdks_w) against the wastegate duty cycle, the barometric pressure (pus_w) and the gear.
 *  - Optimizer reads TIME, nmot_w, wdkba, ldtvm, pus_w, pvdks_w, pssol_w, rlsol_w, rl_w: requested pressure
 *    (pssol_w) and load (rlsol_w) against the actual ones.
 *  - PLSOL reads TIME, rl_w, pvdks_w, pus_w, wdkba: load and boost pressure of the WOT rows.
 *
 *  | log                | has                                           | lacks (of the tool's columns)  |
 *  |--------------------|-----------------------------------------------|--------------------------------|
 *  | ldrpid_log.csv     | all of LDRPID's and PLSOL's, not pssol_w      | Optimizer: pssol_w             |
 *  | closed_loop_log.csv| TIME nmot_w wdkba pus_w rl_w (no pvdks, ldtvm)| LDRPID: ldtvm, pvdks_w; PLSOL: pvdks_w |
 *  | open_loop_log.csv  | all nine of the Optimizer's                   | nothing                        |
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class LogLoaderRefusalReplayTest {

    private companion object {
        val WINDOW = Size(1800f, 2000f)
        const val WHERE_COLUMNS_ARE_SET = "Column names are set in Setup → Log Headers."
        const val LOGS = "example/med9/logs"
        const val LDRPID_LOG = "$LOGS/ldrpid_log.csv"
        const val CLOSED_LOOP_LOG = "$LOGS/closed_loop_log.csv"
        const val OPEN_LOOP_LOG = "$LOGS/open_loop_log.csv"
        /** The PLSOL chart's legend entry for the WOT points read from the logs: none of these logs draws one. */
        const val LOGGED_LEGEND = "Logged (WOT)"

        fun reason(file: String, lacks: String) =
            "No usable log data in 1 log from Rev. 0. $file lacks $lacks. $WHERE_COLUMNS_ARE_SET"
    }

    // ── Optimizer ─────────────────────────────────────────────────────────

    @Test
    fun `Optimizer names the column a MED9 log lacks, shows no result and writes nothing`() {
        val reason = reason("ldrpid_log.csv", "pssol_w")
        onMed9 { s, chooser ->
            val stock = s.bytes()
            val log = ClosedOpenLoopW8.logCopy(LDRPID_LOG)
            app(chooser) {
                openStep(CalibrationStepId.SIGNAL_CHAIN)
                importOnTool(chooser, listOf(log))
                assertRefused("Optimizer", "opt", reason)
                assertTrue(!exists("opt-analysis-summary"), "no analysis of a log that was not read")
                assertTrue(!exists("opt-kfldimx-write") && !exists("opt-export-write"), "nothing to write")
            }
            assertContentEquals(stock, s.bytes(), "nothing was written")
        }
    }

    @Test
    fun `Optimizer drops the result of an earlier good log when the next one lacks a column`() {
        val reason = reason("ldrpid_log.csv", "pssol_w")
        onMed9 { s, chooser ->
            val stock = s.bytes()
            val good = ClosedOpenLoopW8.logCopy(OPEN_LOOP_LOG)
            val wrong = ClosedOpenLoopW8.logCopy(LDRPID_LOG)
            app(chooser) {
                openStep(CalibrationStepId.SIGNAL_CHAIN)
                importOnTool(chooser, listOf(good))
                assertTrue(waitFor(60_000) { exists("opt-analysis-summary") }, "the usable log gave no analysis")
                assertTrue(!exists("opt-log-problem"), "a usable log carries no refusal")

                importOnTool(chooser, listOf(wrong))
                keepOnly(wrong.name)
                assertRefused("Optimizer, the wrong log after a good one", "opt", reason)
                assertTrue(!exists("opt-analysis-summary"), "the earlier analysis is gone")
            }
            assertContentEquals(stock, s.bytes(), "nothing was written")
        }
    }

    // Verify-Guard: pins that the column lists accept the same logs as before (a log with every column reads)
    @Test
    fun `Optimizer reads a MED9 log that has every column it needs`() {
        onMed9 { _, chooser ->
            val good = ClosedOpenLoopW8.logCopy(OPEN_LOOP_LOG)
            app(chooser) {
                openStep(CalibrationStepId.SIGNAL_CHAIN)
                importOnTool(chooser, listOf(good))
                assertTrue(waitFor(60_000) { exists("opt-analysis-summary") }, "the usable log gave no analysis")
                assertTrue(!exists("opt-log-problem"), "a usable log carries no refusal")
            }
        }
    }

    // ── LDRPID ────────────────────────────────────────────────────────────

    @Test
    fun `LDRPID names the columns a MED9 log lacks, shows no tables and offers no write`() {
        val reason = reason("closed_loop_log.csv", "ldtvm, pvdks_w")
        onMed9 { s, chooser ->
            val stock = s.bytes()
            val log = ClosedOpenLoopW8.logCopy(CLOSED_LOOP_LOG)
            app(chooser) {
                openStep(CalibrationStepId.BOOST_CONTROL)
                importOnTool(chooser, listOf(log))
                assertLdrpidRefused(reason)
            }
            assertContentEquals(stock, s.bytes(), "nothing was written")
        }
    }

    @Test
    fun `LDRPID drops the tables of an earlier good log when the next one lacks columns`() {
        val reason = reason("closed_loop_log.csv", "ldtvm, pvdks_w")
        onMed9 { s, chooser ->
            val stock = s.bytes()
            val good = ClosedOpenLoopW8.logCopy(LDRPID_LOG)
            val wrong = ClosedOpenLoopW8.logCopy(CLOSED_LOOP_LOG)
            app(chooser) {
                openStep(CalibrationStepId.BOOST_CONTROL)
                importOnTool(chooser, listOf(good))
                assertTrue(waitFor(60_000) { exists("ldrpid-nonlinear-cell-0-0") }, "the usable log gave no tables")
                assertTrue(!exists("ldrpid-log-status"), "a usable log carries no refusal")

                importOnTool(chooser, listOf(wrong))
                keepOnly(wrong.name)
                assertLdrpidRefused(reason)
            }
            assertContentEquals(stock, s.bytes(), "nothing was written")
        }
    }

    // Verify-Guard: pins that the column lists accept the same logs as before (a log with every column reads)
    @Test
    fun `LDRPID reads a MED9 log that has every column it needs`() {
        onMed9 { _, chooser ->
            val good = ClosedOpenLoopW8.logCopy(LDRPID_LOG)
            app(chooser) {
                openStep(CalibrationStepId.BOOST_CONTROL)
                importOnTool(chooser, listOf(good))
                assertTrue(waitFor(60_000) { exists("ldrpid-nonlinear-cell-0-0") }, "the usable log gave no tables")
                assertTrue(!exists("ldrpid-log-status"), "a usable log carries no refusal")
            }
        }
    }

    // ── PLSOL ─────────────────────────────────────────────────────────────

    @Test
    fun `PLSOL names the column a MED9 log lacks and plots no logged points`() {
        val reason = reason("closed_loop_log.csv", "pvdks_w")
        onMed9 { s, chooser ->
            val stock = s.bytes()
            val log = ClosedOpenLoopW8.logCopy(CLOSED_LOOP_LOG)
            app(chooser) {
                openStep(CalibrationStepId.BOOST_REQUEST)
                importOnTool(chooser, listOf(log))
                assertRefused("PLSOL", "plsol", reason)
                assertTrue(!textExists(LOGGED_LEGEND), "no logged points of a log that was not read")
            }
            assertContentEquals(stock, s.bytes(), "PLSOL writes nothing")
        }
    }

    // None of the public MED9 logs has a throttle angle over PLSOL's 90 % WOT line (wdkba tops out at 85 in
    // open_loop_log.csv), so no real log plots a point here: what an earlier log left on screen is its reason,
    // and the reason is what has to go when the next log reads fine.
    @Test
    fun `PLSOL takes its reason away when the next log has every column`() {
        val reason = reason("closed_loop_log.csv", "pvdks_w")
        onMed9 { _, chooser ->
            val wrong = ClosedOpenLoopW8.logCopy(CLOSED_LOOP_LOG)
            val good = ClosedOpenLoopW8.logCopy(LDRPID_LOG)
            app(chooser) {
                openStep(CalibrationStepId.BOOST_REQUEST)
                importOnTool(chooser, listOf(wrong))
                assertRefused("PLSOL", "plsol", reason)

                importOnTool(chooser, listOf(good))
                keepOnly(good.name)
                assertTrue(waitFor(30_000) { !exists("plsol-log-problem") }, "the reason of the earlier log is still shown")
                assertEquals("1 log from Rev. 0", toolLogsLabel())
            }
        }
    }

    // Verify-Guard: pins that the column lists accept the same logs as before (a log with every column reads)
    @Test
    fun `PLSOL shows no refusal for a MED9 log that has every column it needs`() {
        onMed9 { _, chooser ->
            val good = ClosedOpenLoopW8.logCopy(LDRPID_LOG)
            app(chooser) {
                openStep(CalibrationStepId.BOOST_REQUEST)
                importOnTool(chooser, listOf(good))
                waitFor(30_000) { toolLogsLabel() == "1 log from Rev. 0" }
                waitFor(3_000) { false } // time for a refusal to appear, if the screen were still to make one
                assertTrue(!exists("plsol-log-problem"), "a usable log carries no refusal")
            }
        }
    }

    @Test
    fun `PLSOL clears plotted MED9 WOT points when switching to a refused log (#303)`() {
        val reason = reason("closed_loop_log.csv", "pvdks_w")
        val wotLog = java.nio.file.Files.createTempDirectory("mxt-med9-wot-").toFile().also { it.deleteOnExit() }
            .let { dir ->
                File(dir, "med9_wot_95pct.csv").apply {
                    writeText(
                        listOf(
                            "TIME,nmot_w,rl_w,pvdks_w,wdkba,tans,pus_w",
                            "sec.ms,1/min,%,hPa,% DK,Grad C,hPa",
                            "\"TIME\",\"EngineSpeed\",\"EngineLoad\",\"BoostPressureActual\",\"ThrottlePlateAngle\",\"IntakeAirTemperature\",\"AtmosphericPressure\"",
                            "0.00,3000.0,170.0,2050.0,95.0,24.0,1000.0",
                            "0.10,3500.0,185.0,2150.0,96.0,25.0,1000.0",
                            "0.20,4000.0,192.0,2200.0,98.0,25.0,1000.0",
                            "0.30,4500.0,190.0,2180.0,99.0,26.0,1000.0",
                            "0.40,5000.0,182.0,2100.0,97.0,26.0,1000.0",
                        ).joinToString("\n") + "\n"
                    )
                    deleteOnExit()
                }
            }
        onMed9 { _, chooser ->
            val wrong = ClosedOpenLoopW8.logCopy(CLOSED_LOOP_LOG)
            app(chooser) {
                openStep(CalibrationStepId.BOOST_REQUEST)
                importOnTool(chooser, listOf(wotLog))
                assertTrue(
                    waitFor(30_000) {
                        val logged = InjectionW7.run { chartSeries() }.firstOrNull { it.name == LOGGED_LEGEND }
                        logged != null && logged.points.size == 5
                    },
                    "Expected 5 plotted WOT points from MED9 >90% throttle log"
                )

                importOnTool(chooser, listOf(wrong))
                keepOnly(wrong.name)
                assertRefused("PLSOL refused after MED9 WOT", "plsol", reason)
                assertTrue(!textExists(LOGGED_LEGEND), "Stale MED9 WOT points must be cleared on refusal (#303)")
                val loggedAfter = InjectionW7.run { chartSeries() }.firstOrNull { it.name == LOGGED_LEGEND }
                assertTrue(loggedAfter == null || loggedAfter.points.isEmpty(), "Logged series must be empty after refusal")
            }
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────

    /** The reason is on screen under [prefix]-log-problem. */
    private fun SkikoComposeUiTest.assertRefused(what: String, prefix: String, reason: String) {
        val tag = "$prefix-log-problem"
        waitFor(30_000) { exists(tag) && tagText(tag) == reason }
        assertEquals(reason, if (exists(tag)) tagText(tag) else "(no reason on screen)", what)
    }

    /** LDRPID shows the reason in its logs line, the tables of the BIN are not offered as a result, nothing can be written. */
    private fun SkikoComposeUiTest.assertLdrpidRefused(reason: String) {
        waitFor(30_000) { exists("ldrpid-log-status") && tagText("ldrpid-log-status").endsWith(reason) }
        assertEquals(
            "Error: $reason", if (exists("ldrpid-log-status")) tagText("ldrpid-log-status") else "(no reason on screen)",
            "LDRPID's logs line"
        )
        waitFor(3_000) { false } // time for tables to appear, if the screen were still to make them
        assertTrue(!exists("ldrpid-nonlinear-cell-0-0"), "no boost tables of a log that was not read")
        val writable = listOf("ldrpid-write-kfldrl", "ldrpid-write-kfldimx").filter {
            exists(it) && runCatching { onNodeWithTag(it).assertIsEnabled() }.isSuccess
        }
        assertEquals(emptyList(), writable, "no write is on offer")
    }

    /** MED9 stock BIN with its profile, as a tuner sets the car up. */
    private fun onMed9(session: (ReplaySession, FakeFileChooser) -> Unit) {
        ClosedOpenLoopW8.onPlatform(EcuPlatform.MED9) {
            ClosedOpenLoopW8.open(ReplayFixtures.MED9_XDF, ReplayFixtures.MED9_BIN, ClosedOpenLoopW8.MED9_PROFILE)
                .use { session(it, FakeFileChooser()) }
        }
    }

    private fun app(chooser: FakeFileChooser, test: SkikoComposeUiTest.() -> Unit) {
        val navState = NavigationState() // after the platform preference, which it reads once
        runReplayUiTest(size = WINDOW, testTimeout = 10.minutes) {
            setContent {
                CompositionLocalProvider(
                    LocalClipboardManager provides InMemoryClipboard(),
                    LocalFileChooser provides chooser
                ) { MxTAppWithCar(navState) }
            }
            waitForIdle()
            test()
        }
    }
}
