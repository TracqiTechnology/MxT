package ui.screens.axisrescaler

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import java.io.File
import java.io.FileInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runSkikoComposeUiTest

/**
 * Bug #20 reproduction: the Axis Rescaler fills cells beyond the source axis
 * range with edge values (clamp — what the ECU itself does) but labels them
 * "Extrapolated". Default must stay clamp with honest labeling ("Clamped" +
 * explanatory message); linear extrapolation bounded to the source map's
 * value range is opt-in via the "Extrapolate linearly" switch; dropping a
 * source edge breakpoint from the new axis must warn.
 *
 * Real wiring: stock XDF + BIN → TSV → clipboard → Paste button →
 * MapClipboardParser → AxisRescaler.rescaleMap → MapTable render → Copy
 * button → clipboard. No parser singletons/init(), no preferences.
 *
 * Fixtures:
 *  - MED17 404E "Ignition GDI ex cam control/std valve lift (MAIN)"
 *    (IgCtl_agGDIout_GM[0], rlzwgru_w(%) × nmot_w(1/min), 20×16, z = X*0.75
 *    signed 8-bit at 0x9D5D37 − base 9961472). Stock load axis ends at
 *    259.9921875 %, rpm at 7000 — exactly the map family from the tuner's
 *    screenshot (load extended to 475, rpm to 9000).
 *  - ME7 551M "KFZW" Ignition angle map (12 load % × 16 rpm, z = 0.75*X
 *    signed 8-bit at 0x11C72). Stock load ends 191.25 %, rpm 6520.
 *
 * All expected cell values are hand-derived from the stock BIN bytes
 * (independent decode; see PR body), never from running MxT's own math.
 */
@OptIn(ExperimentalTestApi::class)
@org.junit.jupiter.api.Tag("replay")
class AxisRescalerBug20E2ETest {

    companion object {
        private val ME7_XDF = File("example/me7/xdf/8D0907551M-20190711.xdf")
        private val ME7_BIN = File("example/me7/bin/8D0907551M-0002.bin")

        /**
         * 404E MAIN ignition map (the KFZW-equivalent zwgru map the tuner
         * rescales). The MED17 fixtures are private (#122): installed by
         * installPrivateTestData, skipped via [RequiresPrivateTestData] when
         * absent.
         */
        private val med17Map: Map3d by lazy {
            loadMap(
                PrivateTestData.file("example/med17/404E/404E_normal.xdf"),
                PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
            ) {
                it.tableName == "Ignition GDI ex cam control/std valve lift (MAIN)"
            }
        }

        /** ME7 551M 8-bit KFZW (the pairing Me7TestBase uses). */
        private val me7Map: Map3d by lazy {
            loadMap(ME7_XDF, ME7_BIN) {
                it.tableName == "KFZW" && it.tableDescription == "Ignition angle map"
            }
        }

        private fun loadMap(xdf: File, bin: File, predicate: (TableDefinition) -> Boolean): Map3d {
            assertTrue(xdf.exists(), "XDF fixture missing: $xdf")
            assertTrue(bin.exists(), "BIN fixture missing: $bin")
            val (_, defs) = XdfParser.parseToList(FileInputStream(xdf))
            val matches = defs.filter(predicate)
            assertEquals(1, matches.size, "expected exactly one matching table, got ${matches.map { it.tableName }}")
            return BinParser.parseToList(FileInputStream(bin), matches).single().second
        }

        /** TSV exactly as MapClipboardParser expects: leading tab + x row, then y\tz rows. */
        private fun tsvOf(map: Map3d): String = buildString {
            append("\t").append(map.xAxis.joinToString("\t"))
            for (r in map.yAxis.indices) {
                append("\n").append(map.yAxis[r]).append("\t")
                append(map.zAxis[r].joinToString("\t"))
            }
        }
    }

    /** Paste [map], set output dims, paste [targetX]/[targetY] into the output axes. */
    private fun ComposeUiTest.setUpRescale(
        clipboard: ClipboardManager,
        map: Map3d,
        targetX: Array<Double>,
        targetY: Array<Double>
    ) {
        runOnIdle { clipboard.setText(AnnotatedString(tsvOf(map))) }
        onNodeWithTag("axis-paste-map").performClick()
        waitForIdle()
        onNodeWithTag("axis-rescaler-status")
            .assertTextEquals("Pasted ${map.yAxis.size}×${map.xAxis.size} source map")

        onNodeWithTag("axis-output-rows").performTextReplacement(targetY.size.toString())
        onNodeWithTag("axis-output-cols").performTextReplacement(targetX.size.toString())
        waitForIdle()

        pasteAxis(clipboard, "axis-output-x", targetX)
        pasteAxis(clipboard, "axis-output-y", targetY)
    }

    private fun ComposeUiTest.pasteAxis(
        clipboard: ClipboardManager,
        tagPrefix: String,
        values: Array<Double>
    ) {
        runOnIdle { clipboard.setText(AnnotatedString(values.joinToString("\t"))) }
        onNodeWithTag("${tagPrefix}_cell_0_0").performScrollTo().performClick()
        onNodeWithTag("${tagPrefix}_root").performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.V)
            keyUp(Key.CtrlLeft)
        }
        mainClock.advanceTimeBy(200) // MapAxis paste debounce is 100 ms
        waitForIdle()
    }

    private fun ComposeUiTest.rescale() {
        onNodeWithTag("axis-rescale").performScrollTo().performClick()
        waitForIdle()
    }

    private fun edgeChip(label: String, count: Int): SemanticsMatcher =
        hasTestTag("axis-edge-chip")
            .and(hasAnyDescendant(hasText("$label:")))
            .and(hasAnyDescendant(hasText(count.toString())))

    // ── MED17 404E: the tuner's exact scenario (load → 475, rpm → 9000) ──

    /**
     * Default mode: beyond-range cells hold the stock edge values (what the
     * ECU already used there) and the UI says "Clamped", with the approved
     * message and a dropped-edge warning (475 replaced the 259.99 edge, 9000
     * replaced the 7000 edge).
     *
     * Stock values (hand-decoded): corner z[19][15] = 10.5, row0 edge
     * z[0][15] = −7.5, col0 last row z[19][0] = 47.25, intersection
     * z[0][0] = 23.25. Beyond-range cells: last col (20) + last row (16) − 1 = 35.
     */
    @Test
    @RequiresPrivateTestData
    fun med17DefaultClampShowsEdgeValuesAndHonestLabels() = runSkikoComposeUiTest(size = Size(1600f, 6000f)) {
        val clipboard = InMemoryClipboard()
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) { AxisRescalerScreen() }
        }
        val map = med17Map
        assertEquals(20, map.yAxis.size, "404E MAIN ignition map rows (rpm)")
        assertEquals(16, map.xAxis.size, "404E MAIN ignition map cols (load)")

        val targetX = map.xAxis.copyOf().also { it[15] = 475.0 }
        val targetY = map.yAxis.copyOf().also { it[19] = 9000.0 }
        setUpRescale(clipboard, map, targetX, targetY)
        rescale()

        // Honest labeling: "Clamped", never "Extrapolated", for edge-held cells.
        onNodeWithTag("axis-rescaler-status").assert(hasText("35 clamped", substring = true))
        onNode(edgeChip("Clamped", 35)).assertExists()

        // Operator-approved message with the real exceeded bounds substituted.
        onNodeWithTag("axis-clamp-message")
            .assert(hasText("35 cells lie beyond the source axis range", substring = true))
            .assert(hasText("X > 259.99", substring = true))
            .assert(hasText("Y > 7000", substring = true))
            .assert(hasText("filled with the edge values", substring = true))
            .assert(hasText("not calibrated values", substring = true))

        // Raising the last breakpoint dropped the old edge → values inside the
        // old range shift when the ECU interpolates across it.
        onNodeWithTag("axis-dropped-edge-warning")
            .assert(hasText("259.99", substring = true))
            .assert(hasText("7000", substring = true))

        // Beyond-range cells hold the stock edge values.
        onNodeWithTag("axis-output-map-cell-19-15").assertTextEquals("10.5")
        onNodeWithTag("axis-output-map-cell-0-15").assertTextEquals("-7.5")
        onNodeWithTag("axis-output-map-cell-19-0").assertTextEquals("47.25")
        // Exact source intersection copied unchanged (10.0078125 %, 600 rpm).
        onNodeWithTag("axis-output-map-cell-0-0").assertTextEquals("23.25")

        // Copy to Clipboard equals what the grid shows.
        onNodeWithTag("axis-copy-output").performScrollTo().performClick()
        waitForIdle()
        val copied = clipboard.getText()!!.text.lines()
        assertEquals("475", copied[0].split("\t")[16], "copied x header, last breakpoint")
        val lastRow = copied[20].split("\t")
        assertEquals("9000", lastRow[0], "copied y header, last breakpoint")
        assertEquals("10.5", lastRow[16], "copied clamped corner")
        assertEquals("23.25", copied[1].split("\t")[1], "copied exact intersection")
    }

    /**
     * Opt-in mode: "Extrapolate linearly" extends from the two outermost
     * source breakpoints per axis (X pass, then Y pass for the corner) and
     * bounds the result to the stock map's value range [−7.5, 47.25].
     *
     * Hand derivations from the stock bytes (x14 = 240.0, x15 = 259.9921875,
     * y18 = 6500, y19 = 7000; ratioX = (475−259.9921875)/19.9921875 =
     * 10.754591...; ratioY = (9000−7000)/500 = 4):
     *  - z[19][13] (x = 220.0078125 in range, y = 9000): 11.25, 12.75 →
     *    12.75 + 1.5·4 = 18.75 (unbounded; clamp would show 12.75).
     *  - z[10][15] (y = 4500 in range, x = 475): 5.25, 4.5 →
     *    4.5 − 0.75·10.754591... = −3.5659437... → "-3.57" (unbounded).
     *  - z[19][15] corner: row19 X-ext 10.5 − 0.75·r = 2.434056...,
     *    row18 X-ext 9.75 − 0.75·r = 1.684056..., Y-ext + 0.75·4 →
     *    5.434056... → "5.43" (unbounded, pins X-then-Y corner rule).
     *  - z[0][15]: raw −7.5 − 0.75·r = −15.56... → bounded to source min −7.5.
     *  - z[19][0]: raw 47.25 + 0.75·4 = 50.25 → bounded to source max 47.25.
     */
    @Test
    @RequiresPrivateTestData
    fun med17ExtrapolateSwitchProducesBoundedLinearExtrapolation() = runSkikoComposeUiTest(size = Size(1600f, 6000f)) {
        val clipboard = InMemoryClipboard()
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) { AxisRescalerScreen() }
        }
        val map = med17Map
        val targetX = map.xAxis.copyOf().also { it[15] = 475.0 }
        val targetY = map.yAxis.copyOf().also { it[19] = 9000.0 }
        setUpRescale(clipboard, map, targetX, targetY)

        onNodeWithTag("axis-extrapolate-switch").performScrollTo().performClick()
        rescale()

        onNode(edgeChip("Extrapolated", 35)).assertExists()
        onNodeWithTag("axis-rescaler-status").assert(hasText("35 extrapolated", substring = true))
        onNodeWithTag("axis-extrapolate-message")
            .assert(hasText("extrapolated linearly", substring = true))
            .assert(hasText("starting guesses", substring = true))
        onNodeWithTag("axis-dropped-edge-warning").assertExists()

        onNodeWithTag("axis-output-map-cell-19-13").assertTextEquals("18.75")
        onNodeWithTag("axis-output-map-cell-10-15").assertTextEquals("-3.57")
        onNodeWithTag("axis-output-map-cell-19-15").assertTextEquals("5.43")
        onNodeWithTag("axis-output-map-cell-0-15").assertTextEquals("-7.5")
        onNodeWithTag("axis-output-map-cell-19-0").assertTextEquals("47.25")
        // Exact source intersections still copied unchanged (brief item 4).
        onNodeWithTag("axis-output-map-cell-0-0").assertTextEquals("23.25")

        onNodeWithTag("axis-copy-output").performScrollTo().performClick()
        waitForIdle()
        val copied = clipboard.getText()!!.text.lines()
        val lastRow = copied[20].split("\t")
        assertEquals("18.75", lastRow[14], "copied extrapolated cell")
        assertEquals("5.43", lastRow[16], "copied extrapolated corner")
        assertEquals("-3.57", copied[11].split("\t")[16], "copied extrapolated column cell")
    }

    // ── ME7 551M KFZW: same symptom on the ME7 fixture ────────────────

    /**
     * 551M KFZW (12×16), load → 300 (stock ends 191.25), rpm → 9000 (stock
     * ends 6520). Clamp: corner z[15][11] = −1.5, row0 edge z[0][11] = −10.5,
     * intersection z[0][0] = 25.5; 16 + 12 − 1 = 27 beyond-range cells.
     * Extrapolated (hand-derived; ratioY = 2480/520 = 4.769230...):
     *  - z[15][9] (x = 144.75 in range): 12.0, 14.25 → 14.25 + 2.25·4.769230...
     *    = 24.980769... → "24.98" (unbounded).
     *  - z[15][11] corner: raw 65.77... → bounded to source max 42.75.
     *  - z[0][11]: flat edge slope (−10.5, −10.5) → −10.5 unchanged.
     */
    @Test
    fun me7KfzwClampThenBoundedExtrapolation() = runSkikoComposeUiTest(size = Size(1600f, 6000f)) {
        val clipboard = InMemoryClipboard()
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) { AxisRescalerScreen() }
        }
        val map = me7Map
        assertEquals(16, map.yAxis.size, "551M KFZW rows (rpm)")
        assertEquals(12, map.xAxis.size, "551M KFZW cols (load)")

        val targetX = map.xAxis.copyOf().also { it[11] = 300.0 }
        val targetY = map.yAxis.copyOf().also { it[15] = 9000.0 }
        setUpRescale(clipboard, map, targetX, targetY)
        rescale()

        onNodeWithTag("axis-rescaler-status").assert(hasText("27 clamped", substring = true))
        onNode(edgeChip("Clamped", 27)).assertExists()
        onNodeWithTag("axis-clamp-message")
            .assert(hasText("X > 191.25", substring = true))
            .assert(hasText("Y > 6520", substring = true))
        onNodeWithTag("axis-dropped-edge-warning")
            .assert(hasText("191.25", substring = true))
            .assert(hasText("6520", substring = true))
        onNodeWithTag("axis-output-map-cell-15-11").assertTextEquals("-1.5")
        onNodeWithTag("axis-output-map-cell-0-11").assertTextEquals("-10.5")
        onNodeWithTag("axis-output-map-cell-0-0").assertTextEquals("25.5")

        onNodeWithTag("axis-extrapolate-switch").performScrollTo().performClick()
        rescale()

        onNode(edgeChip("Extrapolated", 27)).assertExists()
        onNodeWithTag("axis-output-map-cell-15-9").assertTextEquals("24.98")
        onNodeWithTag("axis-output-map-cell-15-11").assertTextEquals("42.75")
        onNodeWithTag("axis-output-map-cell-0-11").assertTextEquals("-10.5")
        onNodeWithTag("axis-output-map-cell-0-0").assertTextEquals("25.5")
    }

    /**
     * Control: appending a beyond-range breakpoint while KEEPING the old edge
     * (13 cols: stock 12 + 300) clamps only the new last column (16 cells)
     * and must NOT warn about a dropped edge — the calibrated edge breakpoint
     * is still in the new axis.
     */
    @Test
    fun me7AppendedBreakpointKeepingEdgeHasNoDroppedEdgeWarning() = runSkikoComposeUiTest(size = Size(1600f, 6000f)) {
        val clipboard = InMemoryClipboard()
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) { AxisRescalerScreen() }
        }
        val map = me7Map
        val targetX = map.xAxis.copyOf() + 300.0
        val targetY = map.yAxis.copyOf()
        setUpRescale(clipboard, map, targetX, targetY)
        rescale()

        onNodeWithTag("axis-rescaler-status").assert(hasText("16 clamped", substring = true))
        onNode(edgeChip("Clamped", 16)).assertExists()
        onNodeWithTag("axis-dropped-edge-warning").assertDoesNotExist()
        // Kept edge column is an exact copy; appended column clamps to it.
        onNodeWithTag("axis-output-map-cell-0-11").assertTextEquals("-10.5")
        onNodeWithTag("axis-output-map-cell-0-12").assertTextEquals("-10.5")
        onNodeWithTag("axis-output-map-cell-15-12").assertTextEquals("-1.5")
    }
}
