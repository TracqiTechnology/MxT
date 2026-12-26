package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import data.writer.BinWriter
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.openRail
import replay.AxisRescalerKfzwSession.tagText
import replay.ClosedOpenLoopW8.clickForFile
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.toolLogsLabel
import replay.ClosedOpenLoopW8.exists
import replay.ClosedOpenLoopW8.textExists
import replay.ClosedOpenLoopW8.waitFor
import replay.ComposeInteractions.editCell
import replay.InjectionW7.Pair404E
import replay.InjectionW7.bytes
import replay.InjectionW7.chartSeries
import replay.InjectionW7.degrees
import replay.InjectionW7.field
import replay.InjectionW7.fieldHolding
import replay.InjectionW7.u16
import support.RequiresPrivateTestData
import ui.components.LocalFileChooser
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * W7 sessions through the app shell ([MxTApp]) and its real wiring on MED17 404E, stock and tuned; the only seam
 * is the file picker's answer. Expected values and their derivations are in [InjectionW7].
 *
 * Each test runs every pair in scope (one plain method per session: scripts/verify-test-catches-bug matches by
 * method name).
 */
@Tag("replay")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class InjectionW7ReplayTest {

    private companion object {
        val WINDOW = Size(1800f, 2000f)
        const val KFZWOP_QUESTION = "Are you sure you want to write KFZWOP to the binary?"
        val PFI = InjectionW7.KRKTE_PFI

        /** Requested absolute pressure (hPa) at load 50 / 100 / 150, from the FR arithmetic in the PLSOL test's KDoc. */
        val PROFILE_HPA = listOf(482.160, 964.320, 1446.480)
        val MEANS_HPA = listOf(814.569, 1293.038, 1771.507)
        val TYPED_HPA = listOf(504.545, 959.091, 1413.636)
    }

    // ── KFZWOP ────────────────────────────────────────────────────────────

    @Test
    fun `404E KFZWOP session - move two shared load breakpoints, write twice and reopen`() = eachPair { pair, s ->
        val stock = s.bytes()
        var written = stock
        app {
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
            val kfzwop = s.fixture.findMap(CalibrationMapSlot.KFZWOP)?.first ?: fail("the profile selected no KFZWOP")
            assertEquals(InjectionW7.KFZWOP_Z, kfzwop.zAxis.address, "KFZWOP z address")
            assertEquals(InjectionW7.LOAD_AXIS, kfzwop.xAxis?.address, "KFZWOP load axis address")
            assertLoadAxisShown("stock", InjectionW7.LOAD_RAW.map { it * InjectionW7.LOAD_SCALE })
            assertColumnsShown(
                "stock", "kfzwop-calculated",
                mapOf(9 to InjectionW7.COL9, 10 to InjectionW7.COL10, 11 to InjectionW7.COL11).mapValues { (_, words) ->
                    listOf(0, 4, 6, 11, 15).associateWith { words[it] }
                }
            )

            // ── 1. Move the last load breakpoint ──
            editCell("kfzwop-output-x_cell_0_11", InjectionW7.EDIT1)
            assertColumnsShown("calculated, edit 1", "kfzwop-calculated", mapOf(11 to InjectionW7.EXACT1))
            writeKfzwop(s)
            val first = s.bytes()
            assertLoadWrite("first write", stock, first, col = 11, means = InjectionW7.COL10 to InjectionW7.COL11)
            assertEquals(InjectionW7.AXIS_WORD_11, bytes(first, InjectionW7.LOAD_AXIS + 22, 2), "breakpoint 11")
            assertExact("first write", first, 11, InjectionW7.EXACT1)

            s.awaitShownMatchesDisk(listOf(kfzwop))
            val axis1 = InjectionW7.LOAD_RAW.map { it * InjectionW7.LOAD_SCALE }.dropLast(1) + 205.0078125
            awaitCell("kfzwop-calculated-cell-4-11", degrees(24))
            assertLoadAxisShown("after the first write", axis1)
            assertColumnsShown("after the first write", "kfzwop-calculated", mapOf(11 to InjectionW7.EXACT1))

            // ── 2. Then the one before it, on what was just written ──
            mainClock.advanceTimeBy(3500) // the success text clears itself after 3 s
            waitForIdle()
            assertTrue(!exists("kfzwop-write-status"), "the first write's status is gone before the second")
            editCell("kfzwop-output-x_cell_0_10", InjectionW7.EDIT2)
            assertColumnsShown("calculated, edit 2", "kfzwop-calculated", mapOf(10 to InjectionW7.EXACT2))
            writeKfzwop(s)
            written = s.bytes()
            assertLoadWrite("second write", first, written, col = 10, means = InjectionW7.COL9 to InjectionW7.COL10)
            assertEquals(InjectionW7.AXIS_WORD_10, bytes(written, InjectionW7.LOAD_AXIS + 20, 2), "breakpoint 10")
            assertEquals(InjectionW7.AXIS_WORD_11, bytes(written, InjectionW7.LOAD_AXIS + 22, 2), "breakpoint 11 stays")
            assertExact("second write", written, 10, InjectionW7.EXACT2)
            assertExact("second write keeps column 11", written, 11, InjectionW7.EXACT1)

            s.awaitShownMatchesDisk(listOf(kfzwop))
            awaitCell("kfzwop-calculated-cell-4-10", degrees(26))
            assertKfzwopAfterBoth("after the second write")
        }
        // ── 3. Reopen the written BIN ──
        reopen(pair, s) { fresh ->
            assertContentEquals(written, fresh.bytes(), "the reopened BIN is the written one")
            app {
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
                awaitCell("kfzwop-calculated-cell-4-10", degrees(26))
                assertKfzwopAfterBoth("reopened")
            }
            assertContentEquals(written, fresh.bytes(), "looking changes nothing")
        }
    }

    /** Write KFZWOP → the confirmation lists the maps on the shared breakpoints → "Write anyway". */
    private fun SkikoComposeUiTest.writeKfzwop(s: ReplaySession) {
        val kfzwop = s.fixture.findMap(CalibrationMapSlot.KFZWOP)!!.first
        val sharers = BinWriter.sharedAxisSiblings(kfzwop, s.shown.map { it.first })
        onNodeWithTag("kfzwop-write-button").performClick()
        waitForIdle()
        onNodeWithText(KFZWOP_QUESTION, substring = true).assertExists()
        val listed = tagText("shared-axis-affected-list").split("•").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        assertTrue(InjectionW7.SHARER in listed, "the dialog lists '${InjectionW7.SHARER}': $listed")
        // Membership only: whatever the writer would resample, the user was told about.
        val untold = sharers.map { it.tableName }.filter { name -> listed.none { it.startsWith(name.trim()) } }
        assertEquals(emptyList(), untold, "maps on the shared axis the dialog does not list")
        onNodeWithTag("write-confirm-yes").assertTextEquals("Write anyway")
        onNodeWithTag("write-confirm-yes").performClick()
        waitForIdle()
        assertStatus("kfzwop-write-status")
    }

    private fun assertLoadWrite(what: String, before: ByteArray, after: ByteArray, col: Int, means: Pair<List<Int>, List<Int>>) {
        val problems = InjectionW7.loadEditProblems(before, after, col)
        assertEquals(emptyList(), problems.take(5), "$what: ${problems.size} bytes changed that must not")
        // Every row: the stored word is the mean of its two neighbours, or one of the two words around it.
        for (r in 0 until InjectionW7.ROWS) {
            val sum = means.first[r] + means.second[r]
            val stored = after[InjectionW7.KFZWOP_Z + r * InjectionW7.COLS + col].toInt()
            assertTrue(abs(2 * stored - sum) <= 1, "$what: KFZWOP[$r][$col] stores $stored, the mean is ${sum / 2.0}")
        }
        assertEquals(
            List(InjectionW7.LOAD_RAW.size - 2) { InjectionW7.LOAD_RAW[it] },
            List(InjectionW7.LOAD_RAW.size - 2) { u16(after, InjectionW7.LOAD_AXIS + 2 * it) }, "$what: breakpoints 0..9"
        )
        assertEquals(
            bytes(before, InjectionW7.RPM_AXIS, 32), bytes(after, InjectionW7.RPM_AXIS, 32), "$what: rpm axis"
        )
    }

    private fun assertExact(what: String, b: ByteArray, col: Int, expected: Map<Int, Int>) {
        for ((r, word) in expected) {
            assertEquals(word, b[InjectionW7.KFZWOP_Z + r * InjectionW7.COLS + col].toInt(), "$what: KFZWOP[$r][$col]")
            if (r in InjectionW7.SHARER_ROWS) {
                assertEquals(word, b[InjectionW7.SHARER_Z + r * InjectionW7.COLS + col].toInt(), "$what: ${InjectionW7.SHARER}[$r][$col]")
            }
        }
    }

    private fun SkikoComposeUiTest.assertColumnsShown(what: String, prefix: String, columns: Map<Int, Map<Int, Int>>) {
        val expected = columns.flatMap { (c, rows) -> rows.map { (r, word) -> "[$r][$c]=${degrees(word)}" } }
        val shown = columns.flatMap { (c, rows) -> rows.keys.map { r -> "[$r][$c]=${tagText("$prefix-cell-$r-$c")}" } }
        assertEquals(expected, shown, "$what: KFZWOP on screen")
    }

    /** SRLOPUW keeps its 12 points: KFMIOP's longer load axis is never copied into it. */
    private fun SkikoComposeUiTest.assertLoadAxisShown(what: String, loads: List<Double>) {
        assertEquals(
            loads.map { AxisRescalerKfzwSession.axis(it) },
            List(InjectionW7.COLS) { tagText("kfzwop-output-x_cell_0_$it") }, "$what: load axis on screen"
        )
        assertTrue(!exists("kfzwop-output-x_cell_0_${InjectionW7.COLS}"), "$what: a 13th load breakpoint")
    }

    private fun SkikoComposeUiTest.assertKfzwopAfterBoth(what: String) {
        val axis = InjectionW7.LOAD_RAW.map { it * InjectionW7.LOAD_SCALE }.dropLast(2) + 175.0078125 + 205.0078125
        assertLoadAxisShown(what, axis)
        assertColumnsShown(
            what, "kfzwop-calculated",
            mapOf(9 to listOf(4, 6, 11, 15).associateWith { InjectionW7.COL9[it] }, 10 to InjectionW7.EXACT2, 11 to InjectionW7.EXACT1)
        )
    }

    // ── KRKATE ────────────────────────────────────────────────────────────

    /*
     * The MED17 formula worked by hand: KRKATE [ms/%] = air x Vh / (100 x Nmin x AFR x cc/min x density), stored as
     * the whole part of KRKATE x 96000. Inputs: air 1.2929 g/dm3, Vh 2.48 / 5 = 0.496 dm3 per cylinder,
     * Nmin 1/60000 min/ms, gasoline 14.7 / 0.755, ethanol 9.0 / 0.785 (typed, see below).
     *
     *   cc/min     E0 counts            E100 counts
     *   145        22952.86 -> 22952    36056.95 -> 36056
     *   290        11476.43 -> 11476    18028.47 -> 18028
     *   440         7564.01             11882.40 -> 11882
     *   1615.5      2060.15 -> 2060      3236.31 ->  3236
     *
     * The app takes Nmin as 1.6667e-5, about 0.002 % lower. The default ethanol density 0.789 would put 145, 290 and
     * 440 cc/min within one count's rounding edge, so the sessions type 0.785. The 440 cc/min gasoline word is on
     * that edge and stays 7563, as InjectionW7 derives it for the native word ([InjectionW7.PFI_440]).
     *
     * The BIN has map switch copies, so a write goes to all ten: native and gasoline words E0, ethanol words E100.
     */
    @Test
    fun `404E KRKATE session - the profile's injector, a bigger one, the page shows it, reopen`() = eachPair { pair, s ->
        val stock = s.bytes()
        var written = stock
        app {
            openStep(CalibrationStepId.INJECTORS)
            tickAllMapSwitches()
            typeInjectorField("med17-e100-density", "0.785")
            // The anchor: what map switch 0 holds in the BIN, hand-decoded (OTS Stage 1 differs from the native word).
            awaitBandBefore("med17-port-write-band", switch0Shown(stock, Med17Injectors.PORT))
            // 2.48 dm3 over 5 cylinders.
            assertText("med17-cylinder-displacement", "0.496")
            assertKrkate("145 cc/min", "0.2391", InjectionW7.FR_KRKATE_145)

            val first = writeKrkate(s, stock, Med17Injectors.PORT, e0 = 22952, e100 = 36056)
            assertEquals(InjectionW7.PFI_145, bytes(first, PFI, 2), "native KRKATE_PFI for 145 cc/min")
            awaitBandBefore("med17-port-write-band", "0.239083")

            typeInjectorField("med17-injector-flow", "440")
            assertKrkate("440 cc/min", "0.0788", InjectionW7.FR_KRKATE_440)
            written = writeKrkate(s, first, Med17Injectors.PORT, e0 = 7563, e100 = 11882)
            assertEquals(InjectionW7.PFI_440, bytes(written, PFI, 2), "native KRKATE_PFI for 440 cc/min")
            awaitBandBefore("med17-port-write-band", "0.078781")

            // Hand off by navigation: the page works from the value just written.
            openStep(CalibrationStepId.PFI_SHARE)
            openStep(CalibrationStepId.INJECTORS)
            awaitBandBefore("med17-port-write-band", "0.078781")
        }
        reopen(pair, s) { fresh ->
            assertContentEquals(written, fresh.bytes(), "the reopened BIN is the written one")
            assertEquals(InjectionW7.PFI_440, bytes(fresh.bytes(), PFI, 2), "KRKATE_PFI after reopening")
            app {
                openStep(CalibrationStepId.INJECTORS)
                awaitBandBefore("med17-port-write-band", "0.078781")
            }
        }
    }

    private fun SkikoComposeUiTest.assertKrkate(what: String, shown: String, fr: Double) {
        val value = writeBandAfter("med17-port-write-band").first().toDouble()
        assertEquals(shown, "%.4f".format(Locale.ROOT, value), what)
        assertTrue(abs(value - fr) <= fr * InjectionW7.FR_TOLERANCE, "$what: $value is not the FR's $fr")
    }

    private fun SkikoComposeUiTest.awaitBandBefore(band: String, value: String) =
        waitUntil(timeoutMillis = 120_000) { writeBandBefore(band).firstOrNull() == value }

    /** Writes all ten switches; then the status, every byte and what the app re-reads. */
    private fun SkikoComposeUiTest.writeKrkate(
        s: ReplaySession, before: ByteArray, slots: Med17Injectors.Slots, e0: Int, e100: Int
    ): ByteArray {
        writeInjectorBand(if (slots === Med17Injectors.PORT) "KRKATE_PFI" else "KRKATE_GDI")
        val after = s.bytes()
        Med17Injectors.assertAllSwitchesWritten(before, after, slots, e0, e100)
        s.awaitShownMatchesDisk()
        return after
    }

    // ── Injector changes ──────────────────────────────────────────────────

    @Test
    fun `404E injector session - port injectors up, back and up again, then direct injectors, reopen`() = eachPair { pair, s ->
        val stock = s.bytes()
        var written = stock
        app {
            openStep(CalibrationStepId.INJECTORS)
            tickAllMapSwitches()
            typeInjectorField("med17-e100-density", "0.785")
            awaitBandBefore("med17-port-write-band", switch0Shown(stock, Med17Injectors.PORT))
            // The profile's stock DAZA port injector: 145 cc/min.
            onNodeWithTag("med17-injector-flow").assertTextContains("145.0")

            // ── 1. 290 cc/min ports at the same pressure ──
            typeInjectorField("med17-injector-flow", "290")
            val first = writeKrkate(s, stock, Med17Injectors.PORT, e0 = 11476, e100 = 18028)
            awaitBandBefore("med17-port-write-band", "0.119542")
            // ── 2. Back to 145 ──
            typeInjectorField("med17-injector-flow", "145")
            val second = writeKrkate(s, first, Med17Injectors.PORT, e0 = 22952, e100 = 36056)
            awaitBandBefore("med17-port-write-band", "0.239083")
            // ── 3. And to 290 again ──
            typeInjectorField("med17-injector-flow", "290")
            val third = writeKrkate(s, second, Med17Injectors.PORT, e0 = 11476, e100 = 18028)

            // ── 4. Direct injectors 1077 -> 1615.5 cc/min ──
            showInjectorsView("direct")
            tickAllMapSwitches()
            awaitBandBefore("med17-direct-write-band", switch0Shown(stock, Med17Injectors.DIRECT))
            onNodeWithTag("med17-injector-flow").assertTextContains("1077.0")
            typeInjectorField("med17-injector-flow", "1615.5")
            written = writeKrkate(s, third, Med17Injectors.DIRECT, e0 = 2060, e100 = 3236)
            awaitBandBefore("med17-direct-write-band", "0.021458")
        }
        reopen(pair, s) { fresh ->
            assertContentEquals(written, fresh.bytes(), "the reopened BIN is the written one")
            app {
                openStep(CalibrationStepId.INJECTORS)
                awaitBandBefore("med17-port-write-band", "0.119542")
                showInjectorsView("direct")
                awaitBandBefore("med17-direct-write-band", "0.021458")
            }
            assertContentEquals(written, fresh.bytes(), "looking changes nothing")
        }
    }

    // ── PLSOL ─────────────────────────────────────────────────────────────

    /**
     * The file picker, the log auto-fill, the logged overlay and the saved inputs, whether the logs or the tuner
     * set them. PLSOL writes nothing. The requested-pressure curve is asserted against the MED17 Funktionsrahmen
     * (me7-internal med17/Funktionsrahmen_MED17.1.62_audiR5TFSI_EA855EVOSPORT.txt, BGRLSOL Bild PSRS l.181930-181948;
     * rlrints_w = 0 at lambda <= 1, BGLWM l.48038; pbrints_w BGLWM l.48352; fupsrls_w without ftbr, l.48508-48510):
     *
     *     psrs_w = rlsol_w / fupsrls_w + pbrints_w
     *
     * Hand arithmetic for the three loads (hPa absolute), re-derived for #220 (the curve had used ME7's pirg = 70 *
     * fho and two divisions by 1.016):
     *  - profile 1013 / 20 / 0.1037 with no pbrints_w yet (0): load 50 -> 482.160; load 100 -> 964.320; load 150 -> 1446.480.
     *  - log means 1002.4 / 30.2 / 0.1045 / 336.1 (the fields hold the means as written, the last the WOT mean of
     *    pbrints_w): load 50 -> 478.469 + 336.1 = 814.569; load 100 -> 956.938 + 336.1 = 1293.038;
     *    load 150 -> 1435.407 + 336.1 = 1771.507.
     *  - typed 990 / 35 / 0.11 / 50: load 50 -> 454.545 + 50 = 504.545; load 100 -> 909.091 + 50 = 959.091;
     *    load 150 -> 1363.636 + 50 = 1413.636.
     */
    @Test
    fun `404E PLSOL session - load DS1 logs, auto-fill, overlay the WOT points and keep typed inputs`() = eachPair { pair, s ->
        val stock = s.bytes()
        val logs = InjectionW7.logDirectory()
        val rows = InjectionW7.wotRows(logs.listFiles()!!.sortedBy { it.name })
        assertEquals(InjectionW7.WOT_COUNT, rows.size, "WOT rows in the logs")
        assertEquals(
            listOf(InjectionW7.MEAN_BARO, InjectionW7.MEAN_TANS, InjectionW7.MEAN_FUPSRL, InjectionW7.MEAN_PBRINTS),
            listOf(
                "%.1f".format(java.util.Locale.ROOT, rows.map { it.baroHpa }.average()), "%.1f".format(java.util.Locale.ROOT, rows.map { it.tans }.average()),
                "%.4f".format(java.util.Locale.ROOT, rows.map { it.fupsrl }.average()), "%.1f".format(java.util.Locale.ROOT, rows.map { it.pbrints }.average())
            ),
            "the means the literals claim"
        )
        val requested = listOf("Requested Absolute", "Requested Relative (Boost)")
        val means = listOf(InjectionW7.MEAN_BARO, InjectionW7.MEAN_TANS, InjectionW7.MEAN_FUPSRL, InjectionW7.MEAN_PBRINTS)
        val chooser = FakeFileChooser()
        var filledCurves: List<List<Pair<Double, Double>>> = emptyList()
        var typedCurves: List<List<Pair<Double, Double>>> = emptyList()
        app(chooser) {
            openStep(CalibrationStepId.BOOST_REQUEST)
            for (value in listOf("1013.0", "20.0", "0.1037", "0.0", "2.48", "7000")) fieldHolding(value).assertExists()
            assertEquals(requested, chartSeries().map { it.name }, "series before any log")
            // A car's PLSOL reads its revision's logs: the hidden "Load DS1 Logs" is an import link now.
            assertTrue(!exists("plsol-load-logs"), "a car's PLSOL has no log directory button")
            assertEquals("No logs in Rev. 0 yet", toolLogsLabel(), "the logs bar before any import")
            val profileCurves = requestedCurves()
            assertRequested("the profile inputs, PSI", PROFILE_HPA, 1013.0, psi = true)
            onNode(isToggleable()).performClick()
            waitForIdle()
            assertRequested("the profile inputs, mbar", PROFILE_HPA, 1013.0, psi = false)
            onNode(isToggleable()).performClick()
            waitForIdle()

            // The logs are loaded on a desktop that writes decimals with a comma: the fields still take the means.
            withDefaultLocale(Locale.GERMANY) {
                importOnTool(chooser, logs.listFiles()!!.sortedBy { it.name })
                assertEquals(listOf("Import logs into Rev. 0"), chooser.openTitles)
                assertTrue(waitFor { chartSeries().size == 3 }, "the logged series never appeared")
                assertEquals(
                    "${logs.listFiles()!!.size} logs from Rev. 0", toolLogsLabel(), "the logs the tool reads"
                )
                for (value in means) assertTrue(waitFor(10_000) { holds(value) }, "no field holds the log mean $value")
            }

            assertEquals(requested + "Logged (WOT)", chartSeries().map { it.name }, "series with logs")
            assertLogged("PSI", rows.map { it.load to it.manifoldHpa * InjectionW7.PSI_PER_HPA }, InjectionW7.PSI_TOLERANCE)
            onNode(isToggleable()).performClick()
            waitForIdle()
            assertShown("PLSOL", "mbar")
            assertLogged("mbar", rows.map { it.load to it.manifoldHpa }, 1e-9)
            assertRequested("the log means, mbar", MEANS_HPA, 1002.4, psi = false)

            // ── What the logs filled in is still there after leaving the screen ──
            onNode(isToggleable()).performClick()
            waitForIdle()
            filledCurves = requestedCurves()
            assertRequested("the log means, PSI", MEANS_HPA, 1002.4, psi = true)
            assertTrue(filledCurves != profileCurves, "the curves did not follow the log means")
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
            openStep(CalibrationStepId.BOOST_REQUEST)
            assertInputs("back from KFZWOP", means, filledCurves)
        }
        assertContentEquals(stock, s.bytes(), "PLSOL writes nothing")
        // ── And in a fresh session, without applying a profile over the saved inputs ──
        val typed = listOf("990.0", "35.0", "0.11", "50.0")
        val savedSetup = s.fixture.openCar!!.setup
        DraftSessions.open(File(InjectionW7.XDF), s.binFile, family = EcuPlatform.MED17, setup = savedSetup).use { fresh ->
            app {
                openStep(CalibrationStepId.BOOST_REQUEST)
                assertInputs("a new session after the logs", means, filledCurves)
                assertEquals(requested, chartSeries().map { it.name }, "${pair.label}: logs are not kept")

                // The tuner overrides what the logs filled in; the curves follow and the typed values are saved.
                fieldHolding(InjectionW7.MEAN_BARO).performTextReplacement("990")
                fieldHolding(InjectionW7.MEAN_TANS).performTextReplacement("35")
                fieldHolding(InjectionW7.MEAN_FUPSRL).performTextReplacement("0.11")
                fieldHolding(InjectionW7.MEAN_PBRINTS).performTextReplacement("50")
                waitForIdle()
                typedCurves = requestedCurves()
                assertRequested("the typed inputs, PSI", TYPED_HPA, 990.0, psi = true)
                assertTrue(typedCurves != filledCurves, "the curves did not follow the typed values")
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
                openStep(CalibrationStepId.BOOST_REQUEST)
                assertInputs("back from KFZWOP after typing", typed, typedCurves)
            }
            DraftSessions.reopenSameCar(fresh)
            app {
                openStep(CalibrationStepId.BOOST_REQUEST)
                assertInputs("a new session after typing", typed, typedCurves)
            }
        }
        assertContentEquals(stock, s.bytes(), "PLSOL writes nothing")
    }

    private fun withDefaultLocale(locale: Locale, block: () -> Unit) {
        val before = Locale.getDefault()
        Locale.setDefault(locale)
        try {
            block()
        } finally {
            Locale.setDefault(before)
        }
    }

    private fun SkikoComposeUiTest.assertInputs(what: String, values: List<String>, curves: List<List<Pair<Double, Double>>>) {
        for (value in values) assertTrue(holds(value), "$what: no field holds $value")
        assertTrue(requestedCurves() == curves, "$what: the curves are not the ones for $values")
    }

    /**
     * The requested curves at loads 50, 100 and 150: absolute is [hpa] (hPa, or x 0.0145038 in PSI), relative is that
     * minus the barometric pressure [pu]. [hpa] are the FR hand derivations in the test's KDoc, not MxT output.
     */
    private fun SkikoComposeUiTest.assertRequested(what: String, hpa: List<Double>, pu: Double, psi: Boolean) {
        val unit = if (psi) 0.0145038 else 1.0
        val tolerance = if (psi) 0.1 * 0.0145038 else 0.1
        for ((name, offset) in listOf("Requested Absolute" to 0.0, "Requested Relative (Boost)" to pu)) {
            val points = chartSeries().single { it.name == name }.points.toMap()
            for ((load, expected) in listOf(50.0, 100.0, 150.0).zip(hpa)) {
                val shown = points[load] ?: fail("$what: $name has no point at load $load")
                assertEquals((expected - offset) * unit, shown, tolerance, "$what: $name at load $load")
            }
        }
    }

    /** The two requested curves as plotted. Only compared with each other here: [assertRequested] asserts the values. */
    private fun SkikoComposeUiTest.requestedCurves(): List<List<Pair<Double, Double>>> =
        chartSeries().filter { it.name.startsWith("Requested") }.map { it.points }

    private fun SkikoComposeUiTest.holds(value: String): Boolean =
        runCatching { fieldHolding(value).assertExists() }.isSuccess

    /** The logged overlay is the logs' own (load, manifold pressure) pairs. */
    private fun SkikoComposeUiTest.assertLogged(unit: String, expected: List<Pair<Double, Double>>, tolerance: Double) {
        val order = compareBy<Pair<Double, Double>>({ it.first }, { it.second })
        val shown = chartSeries().single { it.name == "Logged (WOT)" }.points.sortedWith(order)
        val wanted = expected.sortedWith(order)
        assertEquals(wanted.size, shown.size, "logged points in $unit")
        val off = wanted.indices.firstOrNull {
            abs(wanted[it].first - shown[it].first) > 1e-9 || abs(wanted[it].second - shown[it].second) > tolerance
        }
        if (off != null) fail("logged point $off in $unit: the log has ${wanted[off]}, the chart plots ${shown[off]}")
    }

    // ── the session ───────────────────────────────────────────────────────

    private fun eachPair(session: (Pair404E, ReplaySession) -> Unit) {
        val failures = InjectionW7.pairs.mapNotNull { pair ->
            runCatching {
                onMed17 {
                    open(pair, File(pair.bin)).use { s ->
                        assertEquals(emptyList(), InjectionW7.premise(s.bytes()), "the BIN is not the one the expected values are derived from")
                        session(pair, s)
                    }
                }
            }.exceptionOrNull()?.let { pair to it }
        }
        if (failures.isNotEmpty()) {
            throw AssertionError(failures.joinToString("\n") { (pair, cause) -> "$pair: ${cause.message}" }, failures.first().second)
        }
    }

    private fun onMed17(block: () -> Unit) {
        ClosedOpenLoopW8.onPlatform(EcuPlatform.MED17, block)
    }

    private fun open(pair: Pair404E, bin: File): ReplaySession {
        ReplayFixtures.require(File(pair.bin))
        return ClosedOpenLoopW8.open(File(InjectionW7.XDF), bin, InjectionW7.PROFILE)
    }

    private fun reopen(pair: Pair404E, written: ReplaySession, session: (ReplaySession) -> Unit) =
        open(pair, written.binFile).use(session)

    private fun app(chooser: FakeFileChooser = FakeFileChooser(), test: SkikoComposeUiTest.() -> Unit) {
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

    // ── the screen ────────────────────────────────────────────────────────

    private fun SkikoComposeUiTest.assertText(tag: String, text: String) {
        assertEquals(text, if (exists(tag)) tagText(tag) else "(not on screen)", tag)
    }

    /** [assertText], once the app's background re-read has reached the screen. */
    private fun SkikoComposeUiTest.awaitText(tag: String, text: String) {
        waitFor(30_000) { exists(tag) && tagText(tag) == text }
        assertText(tag, text)
    }

    private fun SkikoComposeUiTest.awaitCell(tag: String, text: String) = awaitText(tag, text)

    private fun SkikoComposeUiTest.assertShown(what: String, text: String) {
        assertTrue(textExists(text), "$what: \"$text\" is not on screen")
    }

    private fun SkikoComposeUiTest.assertStatus(tag: String) {
        assertEquals("Written successfully", if (exists(tag)) tagText(tag) else "(no status on screen)", tag)
    }
}
