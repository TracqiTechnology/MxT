package replay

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
import androidx.compose.ui.test.runSkikoComposeUiTest
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.preferences.kfzwop.KfzwopPreferences
import data.preferences.plsol.PlsolPreferences
import data.preferences.platform.EcuPlatformPreference
import data.writer.BinWriter
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.openRail
import replay.AxisRescalerKfzwSession.openTab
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
        const val KRKATE_QUESTION = "Are you sure you want to write KRKATE to the binary?"
        const val FLOW = "Flow Rate (cc/min)"
        val PFI = InjectionW7.KRKTE_PFI
        val GDI = InjectionW7.KRKTE_GDI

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
            openRail("Calibration")
            openTab("KFZWOP")
            val kfzwop = KfzwopPreferences.getSelectedMap()?.first ?: fail("the profile selected no KFZWOP")
            assertEquals(InjectionW7.KFZWOP_Z, kfzwop.zAxis.address, "KFZWOP z address")
            assertEquals(InjectionW7.LOAD_AXIS, kfzwop.xAxis?.address, "KFZWOP load axis address")
            assertLoadAxisShown("stock", InjectionW7.LOAD_RAW.map { it * InjectionW7.LOAD_SCALE })
            assertColumnsShown(
                "stock", "kfzwop-input",
                mapOf(9 to InjectionW7.COL9, 10 to InjectionW7.COL10, 11 to InjectionW7.COL11).mapValues { (_, words) ->
                    listOf(0, 4, 6, 11, 15).associateWith { words[it] }
                }
            )

            // ── 1. Move the last load breakpoint ──
            editCell("kfzwop-output-x_cell_0_11", InjectionW7.EDIT1)
            openTab("KFZWOP (Comparison)")
            assertColumnsShown("calculated, edit 1", "kfzwop-calculated", mapOf(11 to InjectionW7.EXACT1))
            writeKfzwop(s)
            val first = s.bytes()
            assertLoadWrite("first write", stock, first, col = 11, means = InjectionW7.COL10 to InjectionW7.COL11)
            assertEquals(InjectionW7.AXIS_WORD_11, bytes(first, InjectionW7.LOAD_AXIS + 22, 2), "breakpoint 11")
            assertExact("first write", first, 11, InjectionW7.EXACT1)

            s.awaitShownMatchesDisk(listOf(kfzwop))
            openTab("KFZWOP (Input)")
            val axis1 = InjectionW7.LOAD_RAW.map { it * InjectionW7.LOAD_SCALE }.dropLast(1) + 205.0078125
            awaitCell("kfzwop-input-cell-4-11", degrees(24))
            assertLoadAxisShown("after the first write", axis1)
            assertColumnsShown("after the first write", "kfzwop-input", mapOf(11 to InjectionW7.EXACT1))

            // ── 2. Then the one before it, on what was just written ──
            mainClock.advanceTimeBy(3500) // the success text clears itself after 3 s
            waitForIdle()
            assertTrue(!exists("kfzwop-write-status"), "the first write's status is gone before the second")
            editCell("kfzwop-output-x_cell_0_10", InjectionW7.EDIT2)
            openTab("KFZWOP (Comparison)")
            assertColumnsShown("calculated, edit 2", "kfzwop-calculated", mapOf(10 to InjectionW7.EXACT2))
            writeKfzwop(s)
            written = s.bytes()
            assertLoadWrite("second write", first, written, col = 10, means = InjectionW7.COL9 to InjectionW7.COL10)
            assertEquals(InjectionW7.AXIS_WORD_10, bytes(written, InjectionW7.LOAD_AXIS + 20, 2), "breakpoint 10")
            assertEquals(InjectionW7.AXIS_WORD_11, bytes(written, InjectionW7.LOAD_AXIS + 22, 2), "breakpoint 11 stays")
            assertExact("second write", written, 10, InjectionW7.EXACT2)
            assertExact("second write keeps column 11", written, 11, InjectionW7.EXACT1)

            s.awaitShownMatchesDisk(listOf(kfzwop))
            openTab("KFZWOP (Input)")
            awaitCell("kfzwop-input-cell-4-10", degrees(26))
            assertKfzwopAfterBoth("after the second write")
        }
        // ── 3. Reopen the written BIN ──
        reopen(pair, s) { fresh ->
            assertContentEquals(written, fresh.bytes(), "the reopened BIN is the written one")
            app {
                openRail("Calibration")
                openTab("KFZWOP")
                awaitCell("kfzwop-input-cell-4-10", degrees(26))
                assertKfzwopAfterBoth("reopened")
            }
            assertContentEquals(written, fresh.bytes(), "looking changes nothing")
        }
    }

    /** Write KFZWOP → the confirmation lists the maps on the shared breakpoints → "Write anyway". */
    private fun SkikoComposeUiTest.writeKfzwop(s: ReplaySession) {
        val kfzwop = KfzwopPreferences.getSelectedMap()!!.first
        val sharers = BinWriter.sharedAxisSiblings(kfzwop, BinParser.mapList.value.map { it.first })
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
            what, "kfzwop-input",
            mapOf(9 to listOf(4, 6, 11, 15).associateWith { InjectionW7.COL9[it] }, 10 to InjectionW7.EXACT2, 11 to InjectionW7.EXACT1)
        )
    }

    // ── KRKATE ────────────────────────────────────────────────────────────

    @Test
    fun `404E KRKATE session - the profile's injector, a bigger one, Dual Injection shows it, reopen`() = eachPair { pair, s ->
        val stock = s.bytes()
        var written = stock
        app {
            openRail("Calibration")
            openTab("Fueling")
            openTab("KRKATE")
            // The anchor: what the BIN holds, hand-decoded.
            assertText("krkte-bin-value", "In BIN: 0.238396 ms/%")
            // 2.48 dm3 over 5 cylinders.
            assertText("krkte-cylinder-displacement", "0.496")
            assertKrkate("220 cc/min", "0.1576", InjectionW7.FR_KRKATE_220)

            val first = writeKrkate(s, stock, InjectionW7.PFI_220)
            awaitText("krkte-bin-value", "In BIN: 0.157573 ms/%")

            mainClock.advanceTimeBy(3500)
            waitForIdle()
            fieldHolding("220.0").performScrollTo().performTextReplacement("440")
            waitForIdle()
            assertKrkate("440 cc/min", "0.0788", InjectionW7.FR_KRKATE_440)
            written = writeKrkate(s, first, InjectionW7.PFI_440)
            awaitText("krkte-bin-value", "In BIN: 0.078781 ms/%")

            // Hand off by navigation: the port injector tab works from the value just written.
            openTab("Dual Injection")
            awaitText("dual-injection-pfi-current", "KRKTE_PFI in BIN: 0.078781 ms/%")
        }
        reopen(pair, s) { fresh ->
            assertContentEquals(written, fresh.bytes(), "the reopened BIN is the written one")
            assertEquals(InjectionW7.PFI_440, bytes(fresh.bytes(), PFI, 2), "KRKTE_PFI after reopening")
            app {
                openRail("Calibration")
                openTab("Fueling")
                awaitText("krkte-bin-value", "In BIN: 0.078781 ms/%")
                openTab("Dual Injection")
                awaitText("dual-injection-pfi-current", "KRKTE_PFI in BIN: 0.078781 ms/%")
            }
        }
    }

    private fun SkikoComposeUiTest.assertKrkate(what: String, shown: String, fr: Double) {
        assertText("krkte-result", shown)
        val value = shown.toDouble()
        assertTrue(abs(value - fr) <= fr * InjectionW7.FR_TOLERANCE, "$what: $value is not the FR's $fr")
    }

    private fun SkikoComposeUiTest.writeKrkate(s: ReplaySession, before: ByteArray, word: List<Int>): ByteArray {
        onNodeWithText("Write KRKATE to R1").performScrollTo().performClick()
        waitForIdle()
        onNodeWithText(KRKATE_QUESTION).assertExists()
        onNodeWithText("Yes").performClick()
        waitForIdle()
        assertStatus("krkte-write-status")
        val after = s.bytes()
        assertScalarWrite("KRKATE write", before, after, PFI, word)
        s.awaitShownMatchesDisk()
        return after
    }

    // ── Dual Injection ────────────────────────────────────────────────────

    @Test
    fun `404E Dual Injection session - port injectors up, back and up again, then direct injectors, reopen`() = eachPair { pair, s ->
        val stock = s.bytes()
        var written = stock
        app {
            openRail("Calibration")
            openTab("Dual Injection")
            assertText("dual-injection-pfi-current", "KRKTE_PFI in BIN: 0.238396 ms/%")
            // The profile's port injector: 220 cc/min.
            field(FLOW, 0).assertTextContains("220.0")

            // ── 1. 440 cc/min ports at the same pressure ──
            val first = scaleAndWrite(
                s, stock, "PFI", PFI, old = null, new = "440", factor = "0.500000",
                current = "0.238396", next = "0.119198", word = InjectionW7.PFI_HALVED
            )
            // ── 2. Back to 220, from what is in the BIN now ──
            val second = scaleAndWrite(
                s, first, "PFI", PFI, old = "440", new = "220", factor = "2.000000",
                current = "0.119198", next = "0.238396", word = InjectionW7.PFI_STOCK
            )
            // ── 3. And to 440 again ──
            val third = scaleAndWrite(
                s, second, "PFI", PFI, old = "220", new = "440", factor = "0.500000",
                current = "0.238396", next = "0.119198", word = InjectionW7.PFI_HALVED
            )

            // ── 4. Direct injectors 380 -> 570 cc/min ──
            openTab("Direct Injector")
            assertText("dual-injection-gdi-current", "KRKTE_GDI in BIN: 0.032156 ms/%")
            field(FLOW, 0).assertTextContains("380.0")
            written = scaleAndWrite(
                s, third, "GDI", GDI, old = null, new = "570", factor = "0.666667",
                current = "0.032156", next = "0.021437", word = InjectionW7.GDI_TWO_THIRDS
            )
            assertEquals(
                listOf(PFI, PFI + 1, GDI, GDI + 1), ReplayOracles.changedOffsets(stock, written),
                "the session changed the two scalars and nothing else"
            )
        }
        reopen(pair, s) { fresh ->
            assertContentEquals(written, fresh.bytes(), "the reopened BIN is the written one")
            app {
                openRail("Calibration")
                openTab("Dual Injection")
                awaitText("dual-injection-pfi-current", "KRKTE_PFI in BIN: 0.119198 ms/%")
                openTab("Direct Injector")
                awaitText("dual-injection-gdi-current", "KRKTE_GDI in BIN: 0.021437 ms/%")
            }
            assertContentEquals(written, fresh.bytes(), "looking changes nothing")
        }
    }

    /** Type the injectors, Calculate, Write, confirm; then status, bytes and what the tab shows after the re-read. */
    private fun SkikoComposeUiTest.scaleAndWrite(
        s: ReplaySession, before: ByteArray, kind: String, at: Int, old: String?, new: String,
        factor: String, current: String, next: String, word: List<Int>
    ): ByteArray {
        val what = "KRKTE_$kind ${old ?: "profile"} -> $new cc/min"
        mainClock.advanceTimeBy(3500)
        waitForIdle()
        assertTrue(!exists("dual-injection-write-status"), "$what: no status from an earlier write")
        if (old != null) field(FLOW, 0).performScrollTo().performTextReplacement(old)
        field(FLOW, 1).performScrollTo().performTextReplacement(new)
        val calculate = if (kind == "PFI") "Calculate Port KRKTE Scale Factor" else "Calculate DI KRKTE Scale Factor"
        onNodeWithText(calculate).performScrollTo().performClick()
        waitForIdle()
        assertShown(what, "KRKTE_$kind scale factor: $factor")
        assertShown(what, "Current KRKTE_$kind: $current  →  New: $next")
        onNodeWithText("Write KRKTE_$kind to R1").performScrollTo().performClick()
        waitForIdle()
        assertShown(what, "Write $next to KRKTE_$kind? (was $current)")
        onNodeWithText("Yes").performClick()
        waitForIdle()
        assertStatus("dual-injection-write-status")
        val after = s.bytes()
        assertScalarWrite(what, before, after, at, word)
        s.awaitShownMatchesDisk()
        awaitText("dual-injection-${kind.lowercase()}-current", "KRKTE_$kind in BIN: $next ms/%")
        return after
    }

    private fun assertScalarWrite(what: String, before: ByteArray, after: ByteArray, at: Int, word: List<Int>) {
        assertEquals(word, bytes(after, at, 2), "$what: the word at 0x${at.toString(16)}")
        val outside = ReplayOracles.changedOffsets(before, after).filter { it !in at..at + 1 }
        assertEquals(emptyList(), outside.take(5), "$what changed ${outside.size} other bytes")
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
                "%.1f".format(rows.map { it.baroHpa }.average()), "%.1f".format(rows.map { it.tans }.average()),
                "%.4f".format(rows.map { it.fupsrl }.average()), "%.1f".format(rows.map { it.pbrints }.average())
            ),
            "the means the literals claim"
        )
        val requested = listOf("Requested Absolute", "Requested Relative (Boost)")
        val means = listOf(InjectionW7.MEAN_BARO, InjectionW7.MEAN_TANS, InjectionW7.MEAN_FUPSRL, InjectionW7.MEAN_PBRINTS)
        val chooser = FakeFileChooser()
        var filledCurves: List<List<Pair<Double, Double>>> = emptyList()
        var typedCurves: List<List<Pair<Double, Double>>> = emptyList()
        app(chooser) {
            openRail("Calibration")
            openTab("PLSOL")
            for (value in listOf("1013.0", "20.0", "0.1037", "0.0", "2.48", "7000")) fieldHolding(value).assertExists()
            assertEquals(requested, chartSeries().map { it.name }, "series before any log")
            // A car's PLSOL reads its revision's logs: the hidden "Load DS1 Logs" is an import link now.
            assertTrue(!exists("plsol-load-logs"), "a car's PLSOL has no log directory button")
            assertEquals("No logs in R0 yet", toolLogsLabel(), "the logs bar before any import")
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
                assertEquals(listOf("Import logs into R0"), chooser.openTitles)
                assertTrue(waitFor { chartSeries().size == 3 }, "the logged series never appeared")
                assertEquals(
                    "${logs.listFiles()!!.size} logs from R0", toolLogsLabel(), "the logs the tool reads"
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
            openTab("KFZWOP")
            openTab("PLSOL")
            assertInputs("back from KFZWOP", means, filledCurves)
        }
        assertContentEquals(stock, s.bytes(), "PLSOL writes nothing")
        // ── And in a fresh session, without applying a profile over the saved inputs ──
        val typed = listOf("990.0", "35.0", "0.11", "50.0")
        freshPlsol(s) {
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
            openTab("KFZWOP")
            openTab("PLSOL")
            assertInputs("back from KFZWOP after typing", typed, typedCurves)
        }
        freshPlsol(s) { assertInputs("a new session after typing", typed, typedCurves) }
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

    /** PLSOL in a new harness session, navigation and composition, with no profile applied over the saved inputs. */
    private fun freshPlsol(s: ReplaySession, test: SkikoComposeUiTest.() -> Unit) {
        DraftSessions.open(File(InjectionW7.XDF), s.binFile).use {
            app {
                openRail("Calibration")
                openTab("PLSOL")
                test()
            }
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
        val platformBefore = EcuPlatformPreference.platform
        val directoryBefore = PlsolPreferences.lastDirectory
        val pbrintsBefore = PlsolPreferences.pbrints
        try {
            // A profile sets no pbrints_w: every pair starts from the 0 of a car that never logged it (#220).
            PlsolPreferences.pbrints = 0.0
            ClosedOpenLoopW8.onPlatform(EcuPlatform.MED17, block)
        } finally {
            EcuPlatformPreference.platform = platformBefore
            PlsolPreferences.lastDirectory = directoryBefore
            PlsolPreferences.pbrints = pbrintsBefore
        }
    }

    private fun open(pair: Pair404E, bin: File): ReplaySession {
        ReplayFixtures.require(File(pair.bin))
        return ClosedOpenLoopW8.open(File(InjectionW7.XDF), bin, InjectionW7.PROFILE)
    }

    private fun reopen(pair: Pair404E, written: ReplaySession, session: (ReplaySession) -> Unit) =
        open(pair, written.binFile).use(session)

    private fun app(chooser: FakeFileChooser = FakeFileChooser(), test: SkikoComposeUiTest.() -> Unit) {
        val navState = NavigationState() // after the platform preference, which it reads once
        runSkikoComposeUiTest(size = WINDOW, testTimeout = 10.minutes) {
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
