package replay

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.preferences.MapPreferenceManager
import data.preferences.closedloopfueling.ClosedLoopFuelingLogPreferences
import data.preferences.logheaderdefinition.LogHeaderPreference
import data.preferences.platform.EcuPlatformPreference
import data.profile.ConfigurationProfile
import data.profile.ProfileManager
import kotlinx.serialization.json.Json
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

    /** Both loops read this log: its trims for closed loop, its pulls (with [AFR_LOG]) for open loop. */
    const val ME7_LOG = "example/me7/logs/me7/log_typical_20190105_094614.csv"

    /** A second public ME7Logger log: with [ME7_LOG] in one revision, Open Loop has two ME7 logs to choose from. */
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
        // Row 57, 1.1133 V, 0x75C6. xxd `f5 06` = 1781 = 22.625. CL (140 samples) c = 0.16761336812736363:
        // 26.417252453881606, raw 1811.338 -> 1811 = 26.375 (sum: 1810). Re-read: 30.79580258435922.
        // OL keeps 26.375 ("26.38"; from stock: 22.62).
        Row(57, 1781, "26.42", 1811, "30.8", "26.38", 1811, "26.38", "30.8"),
        // Row 78, 1.5234 V, 0x75F0. xxd `a4 07` = 1956 = 44.5. CL (31 samples) c = 0.16873110772865937:
        // 52.00853429392534, raw 2016.068 -> 2016 = 52.0 (sum: 2015). Re-read: 60.774017601890286.
        // OL keeps 52.0 ("52"; from stock: 44.5).
        Row(78, 1956, "52.01", 2016, "60.77", "52", 2016, "52", "60.77"),
        // Row 96, 1.875 V, 0x7614. xxd `79 08` = 2169 = 71.125. No CL sample: 71.125 ("71.12"), word kept.
        // OL (15 pull samples) c = 0.10739328630552314: 78.76334748848033, raw 2230.107 -> 2230 = 78.75.
        // Re-read, OL again: 87.20722129655995. Reopened, CL: 78.75 as stored.
        Row(96, 2169, "71.12", 2169, "71.12", "78.76", 2230, "87.21", "78.75"),
        // Row 100, 1.9531 V, 0x761C. xxd `b2 08` = 2226 = 78.25. OL (8 samples) c = 0.09607114874574108:
        // 85.76756738935424, raw 2286.141 -> 2286 = 85.75. Re-read: 93.9881010049473. Reopened: 85.75.
        Row(100, 2226, "78.25", 2226, "78.25", "85.77", 2286, "93.99", "85.75"),
        // Row 189, 3.6914 V, 0x76CE. xxd `38 11` = 4408 = 351.0. OL (20 samples) c = 0.011088270562237934:
        // 354.89198296734554, raw 4439.136 -> 4439 = 354.875. Re-read: 358.8099500157742.
        // Reopened: 354.875, half even "354.88".
        Row(189, 4408, "351", 4408, "351", "354.89", 4439, "358.81", "354.88")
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

    /** Open loop, on that curve, corrects from row 86 to the last row, 255 (rows 86..255 listed). */
    val OPEN_WRITE = Write(
        86, intArrayOf(
            2084, 2109, 2134, 2164, 2192, 2200, 2204, 2211, 2213, 2223, 2230, 2238, 2249, 2270,
            2286, 2300, 2311, 2315, 2319, 2321, 2326, 2332, 2342, 2356, 2371, 2388, 2407, 2425,
            2445, 2467, 2486, 2503, 2520, 2535, 2551, 2567, 2582, 2597, 2613, 2629, 2647, 2667,
            2694, 2720, 2745, 2776, 2802, 2825, 2849, 2876, 2897, 2920, 2946, 2973, 2994, 3017,
            3045, 3066, 3087, 3114, 3140, 3163, 3193, 3219, 3247, 3280, 3305, 3331, 3362, 3392,
            3420, 3452, 3483, 3512, 3540, 3565, 3593, 3625, 3652, 3677, 3712, 3739, 3762, 3790,
            3816, 3838, 3866, 3895, 3925, 3958, 3996, 4035, 4068, 4103, 4146, 4181, 4212, 4253,
            4296, 4330, 4362, 4393, 4410, 4439, 4463, 4488, 4520, 4562, 4591, 4626, 4662, 4698,
            4734, 4771, 4807, 4844, 4880, 4917, 4953, 4990, 5027, 5064, 5101, 5139, 5177, 5214,
            5252, 5290, 5328, 5366, 5404, 5443, 5482, 5521, 5560, 5599, 5638, 5677, 5717, 5756,
            5796, 5837, 5877, 5917, 5957, 5998, 6038, 6079, 6120, 6161, 6202, 6243, 6284, 6326,
            6367, 6408, 6450, 6492, 6534, 6576, 6618, 6661, 6703, 6745, 6788, 6830, 6874, 6917,
            6959, 7002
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

    private val profileJson = Json { ignoreUnknownKeys = true }

    /** Runs [block] on [platform] and puts back the preferences a profile and this session change. */
    fun onPlatform(platform: EcuPlatform, block: () -> Unit) {
        val platformBefore = EcuPlatformPreference.platform
        val profileBefore = ProfileManager.exportCurrentProfile("w8-before")
        val mapsBefore = MapPreferenceManager.snapshot()
        val headersBefore = Me7LogFileContract.Header.entries.associateWith { LogHeaderPreference.getHeader(it) }
        val directoryBefore = ClosedLoopFuelingLogPreferences.lastDirectory
        EcuPlatformPreference.platform = platform
        try {
            block()
        } finally {
            EcuPlatformPreference.platform = platformBefore
            ProfileManager.applyProfile(profileBefore)
            headersBefore.forEach { (header, value) -> LogHeaderPreference.setHeader(header, value) }
            MapPreferenceManager.restore(mapsBefore)
            ClosedLoopFuelingLogPreferences.lastDirectory = directoryBefore
        }
    }

    /** The files through the preferences, then the profile the user applies on the Configuration screen. */
    fun open(xdf: File, bin: File, profile: String): ReplaySession {
        val session = DraftSessions.open(xdf, bin)
        assertTrue(session.xdfLoaded, "the app never finished loading ${xdf.name}")
        val stream = ProfileManager::class.java.getResourceAsStream(profile) ?: error("Profile not found: $profile")
        ProfileManager.applyProfile(
            profileJson.decodeFromString(ConfigurationProfile.serializer(), stream.bufferedReader().readText())
        )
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
        onNodeWithTag(tag).performClick()
        assertTrue(waitFor { exists("map-cell-0-0") }, "the MLHFM tab shows no table")
    }

    /** The MLHFM table cells of the checked rows, `bin=text`. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.shownRows(): List<String> = ROWS_CHECKED.map { "${it.bin}=${tagText("map-cell-${it.bin}-0")}" }

    fun expectedRows(text: (Row) -> String): List<String> = ROWS_CHECKED.map { "${it.bin}=${text(it)}" }
}
