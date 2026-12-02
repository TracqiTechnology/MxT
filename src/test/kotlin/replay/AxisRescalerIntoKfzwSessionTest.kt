package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runSkikoComposeUiTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import replay.AxisRescalerKfzwSession.ME7
import replay.AxisRescalerKfzwSession.MED17
import replay.AxisRescalerKfzwSession.Layout
import replay.AxisRescalerKfzwSession.assertGrid
import replay.AxisRescalerKfzwSession.axis
import replay.AxisRescalerKfzwSession.axisTexts
import replay.AxisRescalerKfzwSession.confirmWrite
import replay.AxisRescalerKfzwSession.grid
import replay.AxisRescalerKfzwSession.kfzwDefinition
import replay.AxisRescalerKfzwSession.openRail
import replay.AxisRescalerKfzwSession.openTab
import replay.AxisRescalerKfzwSession.openWriteDialog
import replay.AxisRescalerKfzwSession.pasteIntoKfzwInput
import replay.AxisRescalerKfzwSession.rescaleAndCopy
import replay.AxisRescalerKfzwSession.table
import replay.AxisRescalerKfzwSession.tagText
import replay.AxisRescalerKfzwSession.tsv
import replay.ComposeInteractions.editCell
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.File
import java.security.MessageDigest
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * W11, Axis Rescaler into a map: the stock KFZW is copied the way TunerPro copies it, rescaled on the
 * Axis Rescaler tab, copied out of it, pasted into the KFZW screen and written; then the tuner pulls one
 * cell, writes again, and reopens the BIN. Every step goes through the app shell ([MxTApp]) and its real
 * wiring: the XDF and BIN are loaded through the file preferences, the background parsers publish the
 * maps the screens show, and a write is followed by the app's own re-parse.
 *
 * Expected values are derived from the XDF and `xxd` of the BIN, never from MxT's parser, writer or math
 * (see [AxisRescalerKfzwSession] for where each map lives). The whole BIN after a write is compared with
 * a byte image built by hand: the pre-write file with exactly the hand-derived bytes changed.
 *
 *  - 551M (ME7): 0002, stock MAP 5120, nyet 5120 (the tune). 404E (MED17): stock and the eight OTS tunes.
 *    Quick scope runs 551M 0002 and 404E stock; `-PsweepScope=full` runs all twelve.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class AxisRescalerIntoKfzwSessionTest {

    companion object {
        private const val ME7_XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
        private val WINDOW = Size(1800f, 2600f)

        fun pairs(all: List<BinPair> = BinSweepPairs.inScope): List<BinPair> = all.filter { p ->
            !p.isKp && (
                (p.platform == "MED17" && p.label.startsWith("404E")) ||
                    (p.platform == "ME7" && p.xdfPath == ME7_XDF)
                )
        }

        fun layoutOf(p: BinPair): Layout = if (p.platform == "ME7") ME7 else MED17

        private fun hex(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

        private fun sha256(b: ByteArray) =
            MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    }

    /** What one BIN needs: the rescale, what the screen must show after the paste, and the bytes the write must leave. */
    private class Scenario(
        val title: String,
        val targetX: Array<Double>,
        val targetY: Array<Double>,
        val extrapolate: Boolean,
        /** Substring of the Axis Rescaler's status line after Rescale. */
        val rescaleStatus: String,
        /** z as the table shows it after the paste (the copy writes `#.##`). */
        val shownZ: List<List<String>>,
        /** The whole BIN after the write: the pre-write file with the hand-derived bytes changed. */
        val afterWrite: ByteArray,
        /** Maps that share the changed axis storage and must be named in the confirmation. */
        val siblings: List<String>,
        val editRow: Int,
        val editCol: Int,
        val editTyped: String,
        val editOffset: Int,
        val editByte: Int
    )

    // ── the two scenarios ─────────────────────────────────────────────────

    /**
     * ME7-A: rpm axis extended 6520 -> 9000 with "Extrapolate linearly" on; the load axis keeps its 12 stock breakpoints.
     *
     * Stock bytes (`xxd -s 0x11d1a -l 24`): row 14 (y=6000) `37 37 34 31 2b 27 21 19 16 10 02 f9`,
     * row 15 (y=6520) `37 37 35 31 2d 2b 25 20 19 13 03 fe`; z = 0.75 * signed byte, so
     * row 14 = 41.25 41.25 39 36.75 32.25 29.25 24.75 18.75 16.5 12 1.5 -5.25 and
     * row 15 = 41.25 41.25 39.75 36.75 33.75 32.25 27.75 24 18.75 14.25 2.25 -1.5.
     * Map min is -13.5 (0xEE), max 42.75 (0x39).
     *
     * Row 15 at y=9000: ratio = (9000-6520)/(6520-6000) = 2480/520 = 4.769230...; value = row15 + (row15-row14)*ratio,
     * bounded to [-13.5, 42.75]; the copy rounds to two decimals. The write stores the count below a value that lies
     * between two steps (BinWriter truncates; pinned by BinWriterRoundTripRulesTest "values between two steps still truncate"),
     * the exact multiples of 0.75 are stored as they are:
     *   col  row15-row14   unbounded   bounded   copied   copied/0.75         count  byte
     *    0    0            41.25       41.25     41.25    55                  55     37
     *    1    0            41.25       41.25     41.25    55                  55     37
     *    2    0.75         43.327      42.75     42.75    57                  57     39
     *    3    0            36.75       36.75     36.75    49                  49     31
     *    4    1.5          40.904      40.904    40.9     54.53               54     36
     *    5    3            46.558      42.75     42.75    57                  57     39
     *    6    3            42.058      42.058    42.06    56.08               56     38
     *    7    5.25         49.038      42.75     42.75    57                  57     39
     *    8    2.25         29.481      29.481    29.48    39.31               39     27
     *    9    2.25         24.981      24.981    24.98    33.31               33     21
     *   10    0.75          5.827       5.827     5.83     7.77                7     07
     *   11    3.75         16.385      16.385    16.38    21.84               21     15
     * rpm axis element 15 = 9000/40 = 225 = 0xE1 at 0x100C2 + 15 = 0x100D1.
     * Cells beyond the stock rpm range in one row: 12 (status "12 extrapolated").
     */
    private fun me7(pre: ByteArray): Scenario {
        val z = ME7.z(pre)
        val x = ME7.x.decode(pre)
        val y = ME7.y.decode(pre).also { it[15] = 9000.0 }
        val row15 = listOf("41.25", "41.25", "42.75", "36.75", "40.9", "42.75", "42.06", "42.75", "29.48", "24.98", "5.83", "16.38")
        val shown = List(16) { r -> if (r == 15) row15 else z[r].map(::table) }
        val after = pre.copyOf()
        after[0x100D1] = 0xE1.toByte()
        hex(0x37, 0x37, 0x39, 0x31, 0x36, 0x39, 0x38, 0x39, 0x27, 0x21, 0x07, 0x15).copyInto(after, 0x11D26)
        // Pull cell [15][7] from 42.75 to 41.25: raw 57 -> 55, byte 0x39 -> 0x37 at 0x11D26 + 7 = 0x11D2D.
        return Scenario(
            "ME7-A rpm to 9000, extrapolate", x, y, true, "12 extrapolated", shown, after,
            listOf("KFZW2", "KFZWMS"), editRow = 15, editCol = 7, editTyped = "41.25", editOffset = 0x11D2D, editByte = 0x37
        )
    }

    /**
     * MED17-A (Balazs's range): load axis last breakpoint 259.99 -> 475, rpm axis ..., 6250, 7000, 9000 (stock ...6250, 6500, 7000);
     * clamp (default). #126: a breakpoint that exists in both axes copies the stock column/row, a cell beyond the
     * stock range holds the stock edge value.
     *   - rows 0..17 keep their stock values (y0..y17 are unchanged);
     *   - new row 18 (7000) is the stock row 19 (7000): bytes of row 19;
     *   - new row 19 (9000) is beyond the stock range: stock row 19;
     *   - column 15 (475) is beyond the stock load range: each row keeps its own stock column 15;
     *   - beyond-range cells: 20 + 16 - 1 = 35.
     * Disk: z row 18 := the pre-write bytes of row 19 (so are the other rows' column 15, unchanged);
     * load[15] = 475 / 0.0234375 = 20266.67, a value between two steps: the writer keeps the count below (see ME7-A) = 20266 = 0x4F2A,
     * little endian `2a 4f` (reads back as 474.98);
     * rpm[18] = 7000 / 0.25 = 28000 = 0x6D60 `60 6d`, rpm[19] = 9000 / 0.25 = 36000 = 0x8CA0 `a0 8c`.
     * Load [0..14] must read back to the same raw word after going through the two-decimal copy
     * (shown 10.01 for 427 * 0.0234375 = 10.0078; error 0.0022 / 0.0234 < 0.5 count).
     */
    private fun med17(pre: ByteArray): Scenario {
        val z = MED17.z(pre)
        val x = MED17.x.decode(pre).also { it[15] = 475.0 }
        val y = MED17.y.decode(pre).also { it[18] = 7000.0; it[19] = 9000.0 }
        val shown = List(20) { r -> (if (r >= 18) z[19] else z[r]).map(::table) }
        val after = pre.copyOf()
        pre.copyOfRange(MED17.zAt + 19 * 16, MED17.zAt + 20 * 16).copyInto(after, MED17.zAt + 18 * 16)
        hex(0x2A, 0x4F).copyInto(after, MED17.x.at + 15 * 2)
        hex(0x60, 0x6D).copyInto(after, MED17.y.at + 18 * 2)
        hex(0xA0, 0x8C).copyInto(after, MED17.y.at + 19 * 2)
        // Pull cell [0][0] by 1.5 degrees: -2 raw counts at the first z byte (0.75 per count).
        val raw00 = MED17.zRaw(pre, 0, 0)
        return Scenario(
            "MED17-A load to 475, rpm to 7000/9000, clamp", x, y, false, "35 clamped", shown, after,
            listOf("Ignition special valve lift", "Ignition closed charge flap"),
            editRow = 0, editCol = 0, editTyped = table(raw00 * 0.75 - 1.5), editOffset = MED17.zAt, editByte = raw00 - 2
        )
    }

    private fun scenarioOf(layout: Layout, pre: ByteArray) = if (layout === ME7) me7(pre) else med17(pre)

    /**
     * The stock bytes everything above is derived from, per BIN (the three 551M BINs and the nine 404E BINs share their KFZW axes;
     * only the 404E tunes' z differ from stock).
     *
     * 551M: `xxd -s 0x100c2 -l 16` = `0b 12 19 1f 26 2c 32 3f 4b 58 64 71 7d 8a 96 a3` (440 ... 6000, 6520);
     *       `xxd -s 0x100ff -l 12` = `0d 18 24 34 43 53 63 82 a1 c1 e0 ff` (9.75 ... 191.25).
     * 404E: rpm words (at 0x59892) [17] = 0x61a8 = 25000 (6250), [18] = 0x6590 = 26000 (6500), [19] = 0x6d60 = 28000 (7000);
     *       load word [15] = 0x2b55 = 11093 (259.9921875). Stock z row 19 (0x743f0) `3f 3e 3a 36 33 2c 29 25 20 1c 18 16 14 11 0f 0e`,
     *       row 18 (0x743e0) `3e 3c 37 33 2f 2a 27 25 20 1c 18 15 13 0f 0e 0d`, z[0][0] = 0x1f = 31 -> 23.25.
     */
    private fun assertPremise(pair: BinPair, layout: Layout, pre: ByteArray) {
        if (layout === ME7) {
            assertContentEquals(
                hex(0x0b, 0x12, 0x19, 0x1f, 0x26, 0x2c, 0x32, 0x3f, 0x4b, 0x58, 0x64, 0x71, 0x7d, 0x8a, 0x96, 0xa3),
                pre.copyOfRange(0x100C2, 0x100C2 + 16), "$pair: rpm axis bytes"
            )
            assertContentEquals(
                hex(0x0d, 0x18, 0x24, 0x34, 0x43, 0x53, 0x63, 0x82, 0xa1, 0xc1, 0xe0, 0xff),
                pre.copyOfRange(0x100FF, 0x100FF + 12), "$pair: load axis bytes"
            )
            assertContentEquals(
                hex(0x37, 0x37, 0x34, 0x31, 0x2b, 0x27, 0x21, 0x19, 0x16, 0x10, 0x02, 0xf9),
                pre.copyOfRange(0x11D1A, 0x11D1A + 12), "$pair: KFZW row 14"
            )
            assertContentEquals(
                hex(0x37, 0x37, 0x35, 0x31, 0x2d, 0x2b, 0x25, 0x20, 0x19, 0x13, 0x03, 0xfe),
                pre.copyOfRange(0x11D26, 0x11D26 + 12), "$pair: KFZW row 15"
            )
            assertEquals(0x22, pre[0x11C72].toInt(), "$pair: KFZW z[0][0] (0x22 * 0.75 = 25.5)")
        } else {
            assertEquals(25000, MED17.y.raw(pre, 17), "$pair: rpm[17] (6250)")
            assertEquals(26000, MED17.y.raw(pre, 18), "$pair: rpm[18] (6500)")
            assertEquals(28000, MED17.y.raw(pre, 19), "$pair: rpm[19] (7000)")
            assertEquals(11093, MED17.x.raw(pre, 15), "$pair: load[15] (259.99)")
            if (pair.label.endsWith("stock")) {
                assertContentEquals(
                    hex(0x3f, 0x3e, 0x3a, 0x36, 0x33, 0x2c, 0x29, 0x25, 0x20, 0x1c, 0x18, 0x16, 0x14, 0x11, 0x0f, 0x0e),
                    pre.copyOfRange(0x743F0, 0x743F0 + 16), "$pair: KFZW row 19"
                )
                assertContentEquals(
                    hex(0x3e, 0x3c, 0x37, 0x33, 0x2f, 0x2a, 0x27, 0x25, 0x20, 0x1c, 0x18, 0x15, 0x13, 0x0f, 0x0e, 0x0d),
                    pre.copyOfRange(0x743E0, 0x743E0 + 16), "$pair: KFZW row 18"
                )
                assertEquals(0x1f, pre[0x742C0].toInt(), "$pair: KFZW z[0][0] (0x1f * 0.75 = 23.25)")
            }
        }
    }

    private fun firstDifferentOffset(expected: ByteArray, actual: ByteArray): String? {
        if (expected.size != actual.size) return "size ${actual.size}, expected ${expected.size}"
        val i = expected.indices.firstOrNull { expected[it] != actual[it] } ?: return null
        val all = expected.indices.count { expected[it] != actual[it] }
        return "$all bytes differ, first at 0x${i.toString(16)}: expected %02x, on disk %02x".format(expected[i].toInt() and 0xff, actual[i].toInt() and 0xff)
    }

    private fun assertBin(what: String, expected: ByteArray, session: ReplaySession) {
        firstDifferentOffset(expected, session.bytes())?.let { fail("$what: $it") }
    }

    // ── maps that share a moved axis (#136) ───────────────────────────────

    /**
     * Changed for #136 (ME7 KFZWOP/KFZWOP2 shared-axis resample fix): confirming a write that moves a
     * shared axis resamples every other map that reads that axis storage onto the new breakpoints
     * instead of keeping its bytes. A [Sharer] is one such map (one per z storage), as shown before
     * the write, with the moved axis each of its own axes reads (null: that axis did not move).
     */
    private class Sharer(
        val def: data.parser.xdf.TableDefinition,
        val before: domain.math.map.Map3d,
        val x: MovedAxis?,
        val y: MovedAxis?
    ) {
        val zBytes: IntRange
            get() = def.zAxis.let { z -> z.address until z.address + maxOf(z.rowCount, 1) * maxOf(z.columnCount, 1) * (z.sizeBits / 8) }
    }

    /** A moved axis storage: its breakpoints decoded from the pre-write bytes, and the scenario's new ones. */
    private class MovedAxis(val storage: AxisRescalerKfzwSession.Axis, val old: Array<Double>, val new: Array<Double>)

    /** Every map but the KFZW whose x or y axis reads a moved axis storage (same address, count and width). */
    private fun sharersOf(
        layout: Layout,
        moved: List<MovedAxis>,
        shown: List<Pair<data.parser.xdf.TableDefinition, domain.math.map.Map3d>>
    ): List<Sharer> {
        fun movedFor(a: data.parser.xdf.AxisDefinition?): MovedAxis? = a?.let { axisDef ->
            moved.firstOrNull { m ->
                axisDef.address == m.storage.at && axisDef.indexCount == m.storage.count && axisDef.sizeBits == m.storage.width * 8
            }
        }
        return shown.mapNotNull { (def, map) ->
            val x = movedFor(def.xAxis)
            val y = movedFor(def.yAxis)
            val isAxisView = moved.any { def.zAxis.address == it.storage.at }
            if ((x == null && y == null) || isAxisView || def.zAxis.address == layout.zAt) null
            else Sharer(def, map, x, y)
        }.distinctBy { it.def.zAxis.address }
    }

    /**
     * Hand derivation of one breakpoint lookup on a moved axis: a new breakpoint that is an old one takes
     * that row/column as it is; between two old breakpoints it interpolates linearly; beyond the old range
     * the x (row-wise) pass extrapolates linearly from the edge pair and the y pass holds the edge
     * (SharedAxisResample: x as Kfzw.generateKfzw, y as AxisRescaler, edge-clamped). Returns the value and
     * whether it was copied unchanged.
     */
    private fun lookup(old: Array<Double>, values: List<Double>, v: Double, extrapolate: Boolean): Pair<Double, Boolean> {
        old.indexOfFirst { it == v }.takeIf { it >= 0 }?.let { return values[it] to true }
        val last = old.lastIndex
        if (!extrapolate && v > old[last]) return values[last] to true
        if (!extrapolate && v < old[0]) return values[0] to true
        val i = when {
            v < old[0] -> 0
            v > old[last] -> last - 1
            else -> (0 until last).first { old[it] <= v && v <= old[it + 1] }
        }
        return values[i] + (v - old[i]) / (old[i + 1] - old[i]) * (values[i + 1] - values[i]) to false
    }

    /**
     * The sharer after the write must hold its pre-write values resampled onto the new breakpoints:
     * copied cells exactly as before, computed cells within one raw step of the hand derivation
     * (the writer truncates), saturated at what the z storage can encode.
     */
    private fun assertResampled(what: String, sharer: Sharer, after: domain.math.map.Map3d) {
        val b = sharer.before
        // x pass (row-wise), then y pass (column-wise), as the batch does.
        val xPass: List<List<Pair<Double, Boolean>>> = b.zAxis.map { row ->
            val vals = row.toList()
            sharer.x?.let { m -> m.new.map { v -> lookup(m.old, vals, v, extrapolate = true) } } ?: vals.map { it to true }
        }
        val expected: List<List<Pair<Double, Boolean>>> = sharer.y?.let { m ->
            m.new.map { v ->
                List(xPass[0].size) { c ->
                    val (value, copied) = lookup(m.old, xPass.map { it[c].first }, v, extrapolate = false)
                    val sourceCopied = m.old.indexOfFirst { it == v }.let { k ->
                        if (k >= 0) xPass[k][c].second else if (v > m.old.last()) xPass.last()[c].second else xPass.first()[c].second
                    }
                    value to (copied && sourceCopied)
                }
            }
        } ?: xPass
        val range = data.writer.BinWriter.encodableRange(sharer.def.zAxis)
            ?: fail("$what: '${sharer.def.tableName}' z storage has no encodable range")
        val step = (range.endInclusive - range.start) / ((1L shl sharer.def.zAxis.sizeBits) - 1)
        for (r in expected.indices) for (c in expected[r].indices) {
            val (value, copied) = expected[r][c]
            val bounded = value.coerceIn(range.start, range.endInclusive)
            val actual = after.zAxis[r][c]
            val tolerance = if (copied) 1e-9 * maxOf(1.0, kotlin.math.abs(value)) else step + 1e-9
            assertTrue(
                kotlin.math.abs(actual - bounded) <= tolerance,
                "$what: '${sharer.def.tableName}' z@0x${sharer.def.zAxis.address.toString(16)} [$r][$c] " +
                    "is $actual, expected ${if (copied) "its pre-write value" else "the resample"} $bounded"
            )
        }
    }

    /** What the screen must show for a BIN image: the KFZW as hand-decoded from the bytes. */
    private fun ComposeUiTest.assertScreenShows(what: String, layout: Layout, image: ByteArray) {
        assertGrid("$what input", layout.z(image).map { row -> row.map(::table) }, grid("kfzw-input", layout.rows, layout.cols))
        assertEquals(layout.x.decode(image).map(::axis), axisTexts("kfzw-input-x", layout.cols), "$what load axis")
        assertEquals(layout.y.decode(image).map(::axis), axisTexts("kfzw-output-y", layout.rows), "$what rpm axis")
    }

    private fun appUnder(navState: NavigationState, clipboard: InMemoryClipboard, test: ComposeUiTest.() -> Unit) =
        runSkikoComposeUiTest(size = WINDOW) {
            setContent { CompositionLocalProvider(LocalClipboardManager provides clipboard) { MxTApp(navState) } }
            waitForIdle()
            test()
        }

    /**
     * Runs [session] on every pair and reports all pairs that failed, each with its own message. A skipped
     * fixture (a missing file outside strict mode) skips the test, as for any other replay test.
     */
    private fun eachPair(pairs: List<BinPair>, session: (BinPair) -> Unit) {
        assertTrue(pairs.isNotEmpty(), "no BIN pair in scope")
        val failures = mutableListOf<String>()
        for (pair in pairs) {
            try {
                session(pair)
            } catch (e: org.opentest4j.TestAbortedException) {
                throw e
            } catch (e: Throwable) {
                failures += "$pair: ${e.message ?: e.toString()}"
            }
        }
        if (failures.isNotEmpty()) fail("${failures.size} of ${pairs.size} BIN pairs failed:\n" + failures.joinToString("\n"))
    }

    // ── the session ───────────────────────────────────────────────────────

    @Test
    fun `rescaled KFZW goes through paste, write, edit, write and reopen`() = eachPair(pairs()) { session(it) }

    private fun session(pair: BinPair) {
        val layout = layoutOf(pair)
        AxisRescalerKfzwSession.open(layout, pair.xdf, pair.bin).use { s ->
            assertTrue(s.xdfLoaded, "$pair: the app never finished loading ${pair.xdf.name}")
            val pre = s.bytes()
            assertPremise(pair, layout, pre)
            val sc = scenarioOf(layout, pre)
            val kfzwDef = kfzwDefinition()
            val stockTsv = tsv(layout.x.decode(pre), layout.y.decode(pre), layout.z(pre))
            // #136: the maps that read an axis this scenario moves, as shown before the write.
            val moved = listOfNotNull(
                MovedAxis(layout.x, layout.x.decode(pre), sc.targetX).takeIf { !it.old.contentEquals(it.new) },
                MovedAxis(layout.y, layout.y.decode(pre), sc.targetY).takeIf { !it.old.contentEquals(it.new) }
            )
            val sharers = sharersOf(layout, moved, s.shown)
            assertTrue(sharers.isNotEmpty(), "${sc.title}: the moved axes must be shared (the prompt lists ${sc.siblings})")
            var afterWrite = sc.afterWrite
            val clipboard = InMemoryClipboard()
            val navState = NavigationState() // after the platform preference, which it reads once

            appUnder(navState, clipboard) {
                // 0. The KFZW screen shows the stock map as the XDF and the bytes say it is (a wrong derivation fails here).
                openRail("Calibration")
                openTab("KFZW")
                assertScreenShows("${sc.title} stock", layout, pre)

                // 1. Axis Rescaler: stock KFZW in, rescaled map out.
                openRail("Tools")
                openTab("Axis Rescaler")
                val copied = rescaleAndCopy(
                    clipboard, stockTsv, layout.rows, layout.cols, sc.targetX, sc.targetY, sc.extrapolate, sc.rescaleStatus
                )

                // 2. KFZW screen: paste the copied map into the input table.
                openRail("Calibration")
                openTab("KFZW")
                pasteIntoKfzwInput(clipboard, copied)
                // Values first, then the axes, then the table that is written.
                assertGrid("${sc.title} input after paste", sc.shownZ, grid("kfzw-input", layout.rows, layout.cols))
                assertEquals(sc.targetX.map(::axis), axisTexts("kfzw-input-x", layout.cols), "${sc.title}: load axis after paste")
                assertEquals(sc.targetY.map(::axis), axisTexts("kfzw-output-y", layout.rows), "${sc.title}: rpm axis after paste")
                openTab("KFZW (Comparison)")
                assertGrid("${sc.title} calculated", sc.shownZ, grid("kfzw-calculated", layout.rows, layout.cols))

                // 3. Write: the axis moved, so the shared-axis prompt must name the maps that read it.
                assertTrue(openWriteDialog(), "${sc.title}: a changed axis must show the shared-axis warning")
                val listed = tagText("shared-axis-affected-list")
                sc.siblings.forEach { assertTrue(listed.contains(it), "prompt must list '$it', got: ${listed.take(300)}") }
                confirmWrite("Write anyway")
                assertTrue(tagText("kfzw-write-status").contains("Written successfully"), "status: ${tagText("kfzw-write-status")}")
                // Changed for #136: Confirm resamples the sharers instead of keeping their bytes. Every
                // byte outside their z storage is still the hand-derived image; their own bytes are
                // checked after the re-parse below, and the image takes them from here on.
                val disk = s.bytes()
                afterWrite = sc.afterWrite.copyOf().also { image ->
                    sharers.forEach { disk.copyInto(image, it.zBytes.first, it.zBytes.first, it.zBytes.last + 1) }
                }
                assertBin("${sc.title} after the first write", afterWrite, s)

                // 4. The app's own re-parse: the screen now shows what the BIN holds (quantized).
                s.awaitShownMatchesDisk(listOf(kfzwDef) + sharers.map { it.def })
                waitForIdle()
                openTab("KFZW (Input)")
                assertScreenShows("${sc.title} after re-parse", layout, afterWrite)
                sharers.forEach { assertResampled(sc.title, it, s.shown(it.def)) }

                // 5. The tuner pulls one cell and writes again: no axis change, no shared-axis prompt.
                mainClock.advanceTimeBy(3500) // the success text clears itself after 3 s
                waitForIdle()
                val cellTag = "kfzw-input-cell-${sc.editRow}-${sc.editCol}"
                editCell(cellTag, sc.editTyped)
                assertEquals(sc.editTyped, tagText(cellTag), "typed value is shown")
                assertFalse(openWriteDialog(), "${sc.title}: an edit that keeps the axes must not show the shared-axis warning")
                confirmWrite("Yes")
                assertTrue(tagText("kfzw-write-status").contains("Written successfully"), "second write status: ${tagText("kfzw-write-status")}")
                val afterEdit = afterWrite.copyOf().also { it[sc.editOffset] = sc.editByte.toByte() }
                assertBin("${sc.title} after the second write", afterEdit, s)
                s.awaitShownMatchesDisk(listOf(kfzwDef))
                waitForIdle()
                assertScreenShows("${sc.title} after the second re-parse", layout, afterEdit)
            }

            // 6. Reopen the written BIN in a fresh session: the same values and axes, no profile applied again.
            val written = s.bytes()
            AxisRescalerKfzwSession.open(layout, pair.xdf, s.binFile, applyProfile = false).use { fresh ->
                assertContentEquals(written, fresh.bytes(), "$pair: the reopened BIN is the written one")
                val freshNav = NavigationState()
                appUnder(freshNav, InMemoryClipboard()) {
                    openRail("Calibration")
                    openTab("KFZW")
                    assertScreenShows("${sc.title} after reopening", layout, written)
                }
            }
        }
    }

    // ── errors are results ────────────────────────────────────────────────

    /**
     * A map rescaled to one breakpoint more than the BIN's KFZW has cannot be written over it.
     * The screen says so (both sizes), keeps the BIN's values, and the BIN stays as it was.
     */
    @Test
    fun `a pasted map with another breakpoint count is refused with both sizes`() =
        eachPair(pairs(BinSweepPairs.all).filter { it.quick }) { sizeMismatch(it) }

    private fun sizeMismatch(pair: BinPair) {
        val layout = layoutOf(pair)
        AxisRescalerKfzwSession.open(layout, pair.xdf, pair.bin).use { s ->
            assertTrue(s.xdfLoaded, "$pair: the app never finished loading ${pair.xdf.name}")
            val pre = s.bytes()
            val preHash = sha256(pre)
            val z = layout.z(pre)
            val x = layout.x.decode(pre)
            val y = layout.y.decode(pre)
            val clipboard = InMemoryClipboard()
            val navState = NavigationState()
            appUnder(navState, clipboard) {
                openRail("Tools")
                openTab("Axis Rescaler")
                // One more load breakpoint beyond the stock edge; the old edge stays (clamp, no dropped edge).
                val copied = rescaleAndCopy(clipboard, tsv(x, y, z), layout.rows, layout.cols, x + 300.0, y, extrapolate = false)
                openRail("Calibration")
                openTab("KFZW")
                pasteIntoKfzwInput(clipboard, copied)

                // The BIN's values are still what the screen shows (a paste that went in would move them) ...
                assertGrid("$pair input after the refused paste", z.map { row -> row.map(::table) }, grid("kfzw-input", layout.rows, layout.cols))
                assertEquals(x.map(::axis), axisTexts("kfzw-input-x", layout.cols), "$pair: load axis after the refused paste")
                // ... and the reason names both sizes.
                val reason = tagText("kfzw-input-error")
                assertTrue(
                    reason.contains("${layout.rows}×${layout.cols + 1}") && reason.contains("${layout.rows}×${layout.cols}"),
                    "$pair: the refusal must name both sizes, got '$reason'"
                )
            }
            assertEquals(preHash, sha256(s.bytes()), "$pair: a refused paste must leave the BIN as it was")
        }
    }

    /**
     * 551M: a load axis stretched to 300 % cannot be stored (the KFZW load axis is 8 bit, 0.75 per count, 191.25 at most).
     * Confirming the write must show the writer's reason and leave the BIN untouched.
     * 300 / 0.75 = 400 counts > 255.
     */
    @Test
    fun `a load axis beyond the 8 bit storage shows the writer reason`() =
        eachPair(pairs(BinSweepPairs.all).filter { it.platform == "ME7" && it.quick }) { loadAxisBeyondRange(it) }

    private fun loadAxisBeyondRange(pair: BinPair) {
        val layout = ME7
        AxisRescalerKfzwSession.open(layout, pair.xdf, pair.bin).use { s ->
            assertTrue(s.xdfLoaded, "$pair: the app never finished loading ${pair.xdf.name}")
            val pre = s.bytes()
            val preHash = sha256(pre)
            val z = layout.z(pre)
            val x = layout.x.decode(pre)
            val y = layout.y.decode(pre)
            val targetX = x.copyOf().also { it[11] = 300.0 }
            val clipboard = InMemoryClipboard()
            appUnder(NavigationState(), clipboard) {
                openRail("Calibration")
                openTab("KFZW")
                assertScreenShows("$pair stock", layout, pre)
                openRail("Tools")
                openTab("Axis Rescaler")
                val copied = rescaleAndCopy(clipboard, tsv(x, y, z), layout.rows, layout.cols, targetX, y, extrapolate = false)
                openRail("Calibration")
                openTab("KFZW")
                pasteIntoKfzwInput(clipboard, copied)
                // Clamped: the 300 % column holds the stock edge column's values; the other columns keep theirs.
                val expectedZ = z.map { row -> row.map(::table) }
                assertGrid("$pair input after paste", expectedZ, grid("kfzw-input", layout.rows, layout.cols))
                assertEquals(targetX.map(::axis), axisTexts("kfzw-input-x", layout.cols), "$pair: load axis after paste")

                assertTrue(openWriteDialog(), "$pair: a changed axis must show the shared-axis warning")
                confirmWrite("Write anyway")
                val status = tagText("kfzw-write-status")
                assertTrue(
                    status.contains("outside 8-bit unsigned range") && status.contains("191.25"),
                    "$pair: the writer's reason must be on screen, got '$status'"
                )
            }
            assertEquals(preHash, sha256(s.bytes()), "$pair: a refused write must leave the BIN as it was")
        }
    }
}
