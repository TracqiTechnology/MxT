package replay

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import replay.AxisRescalerKfzwSession.tagText
import java.awt.FileDialog
import java.awt.Window
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * W8, closed loop then open loop MAF correction, on the two platforms the ME7 tests do not cover:
 * the files, the expected values with their derivations, and the helpers of [ClosedOpenLoopW8ReplayTest].
 */
object ClosedOpenLoopW8 {

    // ── Motronic M3.8.3 ───────────────────────────────────────────────────
    //
    // No Motronic datalog exists. The logs are public ME7 logs from another car, so these numbers exercise the
    // write path and this MLHFM layout; the curve written is no calibration for this ECU. The profile's channel
    // names have not been checked against a real Motronic log either.

    const val MOTRONIC_XDF = "example/motronic/06A906018CG.xdf"
    const val MOTRONIC_BIN = "example/motronic/06A906018CG.bin"
    const val MOTRONIC_PROFILE = "/profiles/Motronic_18T_AGU.mxtprofile.json"

    /** Closed loop reads this log's trims. Its pulls are of another day than [AFR_LOG], so open loop refuses the pair. */
    const val ME7_LOG = "example/me7/logs/me7/log_typical_20190105_094614.csv"

    /** The ME7Logger log recorded together with [AFR_LOG]: open loop reads its five pulls. */
    const val OPEN_LOG = "example/me7/logs/me7/log_typical_20181230_101420.csv"

    /** A public ME7Logger log of yet another day. */
    const val ME7_LOG_2 = "example/me7/logs/me7/log_typical_20190120_150427.csv"
    const val AFR_LOG = "example/me7/logs/ziet/zeitronix.csv"

    /**
     * MLHFM: 256 x 16 bit little endian at 0x7554, kg/h = 0.125 x word - 200, row i = i x 0.01953125 V.
     * WinOLS KP me7-internal/m_3_5/06A906018CG.kp, the "MLHFM" record whose name is at byte 334389 of the
     * `intern` member: factor 0.125 (double at 334536), offset -200.0 (334544), address 0x7554 (334552),
     * "Luftmassen-Durchsatzes, 16 Bit, mit Offset". `xxd -s 0x7540 -l 24`: ten zero words, then `40 06`
     * (1600 = 0 kg/h); the last word, at 0x7752, is `4b 1b` (6987 = 673.375 kg/h).
     * Voltage step: me7-internal motronic/Motronic-3.8.x-5.9.x.md, uhfm_w 0.01953125 V.
     */
    const val MLHFM = 0x7554
    const val ROWS = 256
    const val VOLTS_PER_ROW = 0.01953125

    /** Rows 0..11 hold 1600 (0 kg/h); a percentage correction of nothing is nothing. */
    val ZERO_ROWS = 0 until 12

    /**
     * One MLHFM row through the session. All numbers come from
     * `src/test/resources/closedloop/derive_w8_motronic_expected.py` (no MxT code): the documented
     * aggregation over the logs, with the profile's filters, error = fr_w x fra_w - 1 (a product, as the
     * ME7 FR me7-raw.txt 158173-158191 applies the two factors; the M38x/M592 Function Datasheet likewise
     * lists a multiplicative lambda adaptation; these logs carry no rka_w), raw = (kg/h + 200) x 8.
     * Rows were picked so that where a correction applies the fraction of the raw value is 0.05..0.45:
     * truncating and rounding agree.
     *
     * [afterClosed] / [afterOpen] are what the screen recomputes once the app has re-read its own write
     * (the same logs on the new curve); [reopened] is the closed-loop screen on the finally written BIN.
     */
    class Row(
        val bin: Int,
        val stockWord: Int,
        val closedShown: String,
        val closedWord: Int,
        val afterClosed: String,
        val openShown: String,
        val openWord: Int,
        val afterOpen: String,
        val reopened: String
    )

    /*
     * Reading the literals: "xxd" is `xxd -s <offset> -l 2 example/motronic/06A906018CG.bin` (low byte first);
     * kg/h = 0.125 x word - 200; c = the row's mean/mode correction from the logs, after smoothing;
     * corrected = kg/h x (1 + c); written word = the whole part of (corrected + 200) x 8. Shown text is two
     * decimals, half even, trailing zeros dropped. Open loop starts from the curve closed loop wrote.
     */
    val ROWS_CHECKED = listOf(
        // Row 46, 0.8984 V, 0x75B0. xxd `b5 06` = 1717 = 14.625. CL (43 samples) c = 0.1801589696802611:
        // 17.259824931573817, raw 1738.079 -> 1738 = 17.25 (fr + fra - 1 would store 1737).
        // Re-read, CL again: 17.25 -> 20.357742226984502. OL has no pull here and keeps 17.25 (half even
        // "17.25"); started from the stock curve it would show 14.62. Reopened, CL: 20.357742226984502.
        Row(46, 1717, "17.26", 1738, "20.36", "17.25", 1738, "17.25", "20.36"),
        // Row 50, 0.9766 V, 0x75B8. xxd `cb 06` = 1739 = 17.375. CL (56 samples) c = 0.19503638492612518:
        // 20.763757188091425, raw 1766.110 -> 1766 = 20.75 (sum: 1765). Re-read: 24.8.
        // OL has no pull here and keeps 20.75 (from stock: 17.38).
        Row(50, 1739, "20.76", 1766, "24.8", "20.75", 1766, "20.75", "24.8"),
        // Row 57, 1.1133 V, 0x75C6. xxd `f5 06` = 1781 = 22.625. CL (140 samples) c = 0.16761336812736363:
        // 26.417252453881606, raw 1811.338 -> 1811 = 26.375 (sum: 1810). Re-read: 30.79580258435922.
        // OL keeps 26.375 ("26.38"; from stock: 22.62).
        Row(57, 1781, "26.42", 1811, "30.8", "26.38", 1811, "26.38", "30.8"),
        // Row 92, 1.7969 V, 0x760C. xxd `44 08` = 2116 = 64.5. Two CL samples, too few to correct: word kept.
        // OL (13 pull samples) c = 0.06416999170990101: 68.63896446528861, raw 2149.112 -> 2149 = 68.625.
        // Re-read, OL again: 73.03. Reopened, CL: 68.625 as stored, half even "68.62".
        Row(92, 2116, "64.5", 2116, "64.5", "68.64", 2149, "73.03", "68.62"),
        // Row 112, 2.1875 V, 0x7634. xxd `6e 09` = 2414 = 101.75. OL (13 samples) c = -0.026805882185060304:
        // 99.02250148767011, raw 2392.180 -> 2392 = 99.0. Re-read: 96.35. Reopened: 99.0.
        Row(112, 2414, "101.75", 2414, "101.75", "99.02", 2392, "96.35", "99"),
        // Row 178, 3.4766 V, 0x76B8. xxd `c8 0f` = 4040 = 305.0. OL (25 samples) c = 0.015260630354692717:
        // 309.6544922581813, raw 4077.236 -> 4077 = 309.625. Re-read: 314.35. Reopened: 309.625, "309.62".
        Row(178, 4040, "305", 4040, "305", "309.65", 4077, "314.35", "309.62")
    )

    /** The words one write leaves in rows [firstRow] onwards; every other row keeps the word it held. */
    class Write(val firstRow: Int, val words: IntArray)

    // Derivation script (its last two lines), from the logs and the BIN's words: the whole part of
    // (kg/h x (1 + c) + 200) x 8 per row, c as above. No row's value sits within 1e-6 of a word boundary
    // without being on it.

    /** Closed loop corrects rows 31..87 of the stock curve. */
    val CLOSED_WRITE = Write(
        31, intArrayOf(
            1657, 1661, 1667, 1671, 1678, 1683, 1688, 1694, 1700, 1706, 1712, 1717, 1722, 1726,
            1731, 1738, 1745, 1752, 1758, 1766, 1773, 1780, 1786, 1793, 1798, 1803, 1811, 1819,
            1829, 1840, 1851, 1859, 1868, 1876, 1891, 1898, 1906, 1914, 1924, 1928, 1941, 1957,
            1972, 1981, 1991, 1999, 2004, 2016, 2015, 2022, 2035, 2048, 2050, 2063, 2066, 2063,
            2063
        )
    )

    /** Open loop, on that curve, corrects from row 74 to the last row, 255. */
    val OPEN_WRITE = Write(
        74, intArrayOf(
            1982, 1993, 2002, 2008, 2021, 2019, 2025, 2040, 2056, 2064, 2082, 2091, 2090, 2092,
            2096, 2109, 2122, 2136, 2149, 2158, 2164, 2167, 2166, 2167, 2169, 2174, 2186, 2203,
            2223, 2245, 2265, 2284, 2301, 2317, 2330, 2347, 2363, 2379, 2392, 2407, 2426, 2446,
            2466, 2489, 2512, 2532, 2553, 2576, 2598, 2623, 2646, 2668, 2687, 2701, 2718, 2738,
            2760, 2784, 2812, 2837, 2859, 2884, 2907, 2928, 2954, 2986, 3011, 3037, 3066, 3092,
            3108, 3127, 3149, 3172, 3195, 3220, 3246, 3278, 3306, 3335, 3362, 3396, 3424, 3454,
            3480, 3511, 3537, 3563, 3589, 3618, 3649, 3679, 3710, 3740, 3766, 3794, 3819, 3840,
            3865, 3895, 3926, 3960, 4007, 4042, 4077, 4110, 4145, 4172, 4209, 4237, 4270, 4301,
            4332, 4358, 4394, 4425, 4457, 4488, 4523, 4558, 4594, 4630, 4666, 4702, 4738, 4774,
            4810, 4847, 4884, 4921, 4957, 4994, 5031, 5068, 5105, 5143, 5181, 5218, 5256, 5294,
            5332, 5370, 5409, 5448, 5486, 5525, 5564, 5603, 5643, 5682, 5722, 5761, 5801, 5841,
            5881, 5922, 5962, 6003, 6043, 6084, 6125, 6166, 6207, 6248, 6289, 6331, 6372, 6414,
            6456, 6498, 6539, 6581, 6623, 6667, 6709, 6751, 6794, 6836, 6879, 6923, 6965, 7008
        )
    )

    /**
     * What surrounds the curve (`xxd -s 0x7540 -l 20` and `xxd -s 0x7754 -l 4`): ten zero words before it,
     * which the previous definition addressed as rows 0..9, and the 8-bit table that follows it.
     */
    const val BEFORE_MLHFM = 0x7540
    const val AFTER_MLHFM = MLHFM + 2 * ROWS
    val BYTES_AFTER = listOf(0x66, 0x60, 0x5a, 0x53)

    fun kgh(word: Int): Double = word * 0.125 - 200.0

    fun word(bytes: ByteArray, row: Int): Int =
        (bytes[MLHFM + 2 * row].toInt() and 0xff) or ((bytes[MLHFM + 2 * row + 1].toInt() and 0xff) shl 8)

    // ── MED9 ──────────────────────────────────────────────────────────────

    const val MED9_PROFILE = "/profiles/MED9_Golf_GTI_2_0_TFSI.mxtprofile.json"
    const val MED9_OPEN_LOOP_LOG = "example/med9/logs/open_loop_log.csv"
    const val MSHFMTPH = "MAF Mass Flow vs Period (MSHFMTPH)"

    /**
     * MED9 has no MLHFM: D915A_N43J050.A2L declares MSHFMTPH, "Massenstrom aus HFM in Abhängigkeit von
     * Periodendauer", and no MLHFM (me7-internal med9/med9-gap-analysis.md).
     */
    const val MED9_REASON = "MLHFM correction is not available on MED9. This ECU linearises its air mass meter " +
        "with MSHFMTPH, a mass flow curve over the sensor's signal period, not an MLHFM curve over voltage, " +
        "so MxT cannot calculate or write a correction here."

    /**
     * 1K090711S.xdf: MSHFMTPH z at 0x1C4E2C, 256 x 16 bit signed big endian, kg/h = 0.1 x word.
     * `xxd example/med9/MED9_STOCK.bin`: 0x1C4E54 `0d b4`, 0x1C4EAC `00 a6`, 0x1C502A `00 19`.
     */
    class Mshfm(val index: Int, val at: Int, val high: Int, val low: Int, val kgh: Double)

    val MSHFMTPH_CHECKED = listOf(
        Mshfm(20, 0x1C4E54, 0x0d, 0xb4, 350.8),
        Mshfm(64, 0x1C4EAC, 0x00, 0xa6, 16.6),
        Mshfm(255, 0x1C502A, 0x00, 0x19, 2.5)
    )

    // ── session state ─────────────────────────────────────────────────────

    @Volatile
    private var currentPlatform: EcuPlatform = EcuPlatform.ME7

    /** Runs [block] with [platform] as the default platform for [open]. */
    fun onPlatform(platform: EcuPlatform, block: () -> Unit) {
        val previous = currentPlatform
        currentPlatform = platform
        try {
            block()
        } finally {
            currentPlatform = previous
        }
    }

    /** Opens an isolated store-backed session for [family] and applies [profile]. */
    fun open(xdf: File, bin: File, profile: String, family: EcuPlatform = currentPlatform): ReplaySession {
        val session = DraftSessions.open(xdf, bin, family = family)
        assertTrue(session.xdfLoaded, "the app never finished loading ${xdf.name}")
        session.applyBundledProfile(profile)
        return session
    }

    /** A private copy of [log] in its own directory, as a user's log folder holds it. */
    /** A copy of the ME7Logger [log] whose names row calls [column] otherwise, so the log no longer carries it. */
    fun logWithoutColumn(log: String, column: String): File {
        val copy = logCopy(log)
        val lines = copy.readLines(Charsets.ISO_8859_1).toMutableList()
        val header = lines.indexOfFirst { it.startsWith("TimeStamp") }
        lines[header] = lines[header].split(",").joinToString(",") { if (it.trim() == column) "${column}_x" else it }
        val renamed = File(copy.parentFile, "no-$column-${copy.name}")
        renamed.writeText(lines.joinToString("\n"), Charsets.ISO_8859_1)
        renamed.deleteOnExit()
        return renamed
    }

    fun logCopy(log: String): File {
        val source = File(log)
        ReplayFixtures.require(source)
        val dir = Files.createTempDirectory("mxt-w8-logs").toFile().also { it.deleteOnExit() }
        return File(dir, source.name).also {
            source.copyTo(it)
            it.deleteOnExit()
        }
    }

    // ── the screen ────────────────────────────────────────────────────────

    /**
     * Clicks a button that asks for a file. A native AWT dialog would block the click for ever and is not the
     * seam a test can answer, so one that appears is closed and fails the test.
     */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.clickForFile(tag: String) {
        val native = AtomicReference<String>()
        val done = AtomicBoolean(false)
        val watchdog = thread(isDaemon = true, name = "native-dialog-watchdog") {
            while (!done.get()) {
                Window.getWindows().filterIsInstance<FileDialog>().filter { it.isVisible }.forEach {
                    native.set(it.title)
                    it.dispose()
                }
                Thread.sleep(100)
            }
        }
        try {
            onNodeWithTag(tag).performClick()
            waitForIdle()
        } finally {
            done.set(true)
            watchdog.join()
        }
        native.get()?.let { fail("the screen opened a native file dialog (\"$it\") instead of asking LocalFileChooser") }
    }

    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.exists(tag: String): Boolean =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.textExists(text: String): Boolean =
        onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** Waits for work on the app's background threads to reach the screen; false on timeout. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.waitFor(timeoutMs: Long = 120_000, condition: ComposeUiTest.() -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            waitForIdle()
            if (condition()) return true
            Thread.sleep(50)
        }
        return false
    }

    /** Waits for the tab [tag] to become available, opens it and waits for its MLHFM table. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.openMlhfmTab(tag: String) {
        val enabled = waitFor { onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(enabled, "the MLHFM tab never became available: no correction was calculated")
        // A log still loading drops the correction for a moment, and a click on the disabled tab does nothing: click again.
        val shown = waitFor {
            if (exists("map-cell-0-0")) return@waitFor true
            if (onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()) onNodeWithTag(tag).performClick()
            false
        }
        assertTrue(shown, "the MLHFM tab shows no table")
    }

    /** The MLHFM table cells of the checked rows, `bin=text`. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.shownRows(): List<String> = ROWS_CHECKED.map { "${it.bin}=${tagText("map-cell-${it.bin}-0")}" }

    fun expectedRows(text: (Row) -> String): List<String> = ROWS_CHECKED.map { "${it.bin}=${text(it)}" }
}
