package replay

import java.io.File
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * W10 (WDKUGDN, KFVPDKSD, MLHFM): the files, and every expected value with its derivation.
 * Nothing here calls MxT's parser, writer or math.
 *
 * Sources
 *  - BIN: ME7 8D0907551M 0002 (`example/me7/bin/8D0907551M-0002.bin`), read with `xxd`; all words 16-bit little endian.
 *    The two tuned 5120 BINs differ from it in 448 bytes, none inside the tables used here (checked by [premise]).
 *  - Bosch DAMOS for the same software, `example/me7/damos/C22mb31g.dam` (private fixture): DAMOS address - 0x800000
 *    = file offset. `/SPW <id>, <bytes>, <min>, <max>` gives the stored scale, max / (2^(8*bytes) - 1):
 *      /SPW 259, 2, 0, 99.99847  -> 100/65536 % per count   (WDKUGDN l.34301, KFWDKMSN l.18245)
 *      /SPW 77,  2, 0, 1.999969  -> 2/65536 per count       (KFVPDKSD l.18221, KFVPDKSE l.18229, PSPVDKUG l.22773)
 *      /SPW 147, 2, 0, 6553.5    -> 0.1 kg/h per count      (MLHFM l.20301)
 *  - Funktionsrahmen `me7-raw.txt` (private).
 */
object ThrottleW10 {

    const val ME7_XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
    private const val ME7_KP = "example/me7/kp/8D0907551M-20190711.kp"
    private const val S4_2017 = "example/me7/s4/8D0907551M-20170411.xdf"
    private const val NEWEST_2019 = "example/me7/s4/8D0907551M-20190711-kfldhbn16.xdf"
    private const val STOCK = "example/me7/bin/8D0907551M-0002.bin"
    private const val NYET = "example/me7/bin/8D0907551M-002_5120-stock_map-nyet.bin"
    private const val MAP5120 = "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin"

    const val MED9_XDF = "example/med9/1K090711S.xdf"
    const val MED9_BIN = "example/med9/MED9_STOCK.bin"
    const val MED9_LOG = "example/med9/logs/ldrpid_log.csv"

    const val DAMOS = "example/me7/damos/C22mb31g.dam"
    const val DAMOS_BASE = 0x800000

    /** Public ME7Logger logs of this software (5120 MAP sensor), with nmot, wdkba, pus_w and pvdks_w. */
    val ME7_LOGS = listOf(
        "example/me7/logs/me7/log_typical_20190623_172212.csv",
        "example/me7/logs/me7/me7logger.csv"
    )

    /** A Zeitronix export: it has none of the columns KFVPDKSD needs. */
    const val ZEITRONIX = "example/me7/logs/ziet/zeitronix.csv"

    // ── file offsets (DAMOS /SPZ address - 0x800000; the XDFs name the same ones) ──────────
    const val WDKUGDN_Z = 0x14B56      // 12 words
    const val WDKUGDN_X = 0x100A4      // 12 bytes, 40 rpm per count (group axis SNM12FEUB, shared with WDKSMX)
    const val KFWDKMSN = 0x1BEC6       // counts, then 16 kg/h words, 6 rpm words, 16 x 6 words
    const val KFVPDK_X = 0x12B42       // 12 words, ratio axis shared by KFVPDKSD and KFVPDKSE
    const val KFVPDK_Y = 0x12AC8       // 12 words, 0.25 rpm per count
    const val KFVPDKSD_Z = 0x1546A     // 12 x 12 words
    const val KFVPDKSE_Z = 0x1558A     // 12 x 12 words
    const val PSPVDKUG = 0x1BE42       // 1 word
    const val MLHFM = 0x14254          // 512 words

    /**
     * One ME7 definition + BIN. [kfvpdkFactor] is KFVPDKSD/E's z equation as the definition writes it (`a * X`);
     * WDKUGDN and KFWDKMSN are `0.001526 * X` in all of them.
     *  - 2019 XDF and newest 2019 XDF: KFVPDKSD/E `0.003053` (percent: 100 x the DAMOS ratio).
     *  - S4 2017 XDF: KFVPDKSD/E `0.000031` (the DAMOS ratio, rounded).
     */
    data class Me7Pair(
        val label: String,
        val xdfPath: String,
        val binPath: String,
        val kfvpdkFactor: Double,
        val quick: Boolean
    ) {
        override fun toString() = label
    }

    // The 2017 pair comes first: its KFVPDKSD scale is right on master, so what fails there is the write itself.
    private val ME7_PAIRS = listOf(
        Me7Pair("S4 2017 XDF + 0002", S4_2017, STOCK, 0.000031, quick = true),
        Me7Pair("2019 XDF + 0002", ME7_XDF, STOCK, 0.003053, quick = true),
        Me7Pair("2019 XDF + nyet 5120 (tuned)", ME7_XDF, NYET, 0.003053, quick = true),
        Me7Pair("2019 XDF + stock MAP 5120", ME7_XDF, MAP5120, 0.003053, quick = false),
        Me7Pair("newest 2019 XDF + 0002", NEWEST_2019, STOCK, 0.003053, quick = false),
        Me7Pair("S4 2017 XDF + nyet 5120", S4_2017, NYET, 0.000031, quick = false)
    )

    /**
     * The 2019 WinOLS KP on its own. Only its WDKUGDN steps run: it reads the KFVPDKSD/E axes and MLHFM wrongly
     * until #138, so it is not in [ME7_PAIRS].
     */
    val KP_PAIR = Me7Pair("2019 KP + 0002", ME7_KP, STOCK, 0.003053, quick = true)

    val me7InScope: List<Me7Pair> get() = if (BinSweepPairs.full) ME7_PAIRS else ME7_PAIRS.filter { it.quick }

    // ── stock bytes ──────────────────────────────────────────────────────────────────────

    /** `xxd -s 0x14b56 -l 24`: 5.048 .. 50.2 % at 100/65536. */
    private val WDKUGDN_STOCK = intArrayOf(3308, 8412, 11924, 14680, 18565, 20900, 23322, 25166, 27105, 28705, 31523, 32899)

    /** `xxd -s 0x100a4 -l 12`: x 40 = 240, 520, 760, 1000, 1520, 2000, 2520, 3000, 3520, 4000, 5000, 6000 rpm. */
    private val WDKUGDN_RPM = intArrayOf(6, 13, 19, 25, 38, 50, 63, 75, 88, 100, 125, 150)

    /** `xxd -s 0x12b42 -l 24`: x 2/32768... = 1.05, 1.09, 1.14, 1.17, 1.2, 1.25, 1.28, 1.32, 1.36, 1.4, 1.5, 1.6. */
    val KFVPDK_X_STOCK = intArrayOf(17203, 17859, 18678, 19169, 19661, 20480, 20972, 21627, 22282, 22938, 24576, 26214)

    /** `xxd -s 0x12ac8 -l 24` x 0.25 = 800, 1000, 1250, 1500, 1750, 2000, 2500, 3500, 4000, 5000, 6000, 6500 rpm. */
    val KFVPDK_Y_STOCK = intArrayOf(3200, 4000, 5000, 6000, 7000, 8000, 10000, 14000, 16000, 20000, 24000, 26000)

    private fun row(vararg head: Int, fill: Int = 32768) = IntArray(12) { if (it < head.size) head[it] else fill }

    /** `xxd -s 0x1546a -l 288`, 12 rows (rpm) of 12 words; every row ends in 32768 (1.0) from where it is cut. */
    val KFVPDKSD_STOCK: List<IntArray> = listOf(
        row(31128, 31293, 31785),
        row(31128, 31293, 31785),
        row(31128, 31128, 31128, 31293, 31785),
        row(31128, 31128, 31128, 31128, 31293, 31457),
        row(31128, 31128, 31128, 31128, 31128, 31293, 31457),
        row(31128, 31128, 31128, 31128, 31128, 31128, 31128, 31293, 31457),
        row(31128, 31128, 31128, 31128, 31128, 31128, 31128, 31128, 31293, 31457),
        row(31128, 31128, 31128, 31128, 31128, 31128, 31128, 31128, 31128, 31293, 31457),
        row(31128, 31128, 31128, 31128, 31128, 31128, 31128, 31128, 31128, 31293, 31457),
        row(31128, 31128, 31128, 31128, 31128, 31128, 31128, 31128, 31293, 31457),
        row(31128, 31128, 31128, 31128, 31128, 31128, 31128, 31293, 31457),
        row(31128, 31128, 31128, 31128, 31128, 31128, 31293, 31457)
    )

    /** `xxd -s 0x1558a -l 288`. */
    val KFVPDKSE_STOCK: List<IntArray> = listOf(
        row(31128, 31457),
        row(31128, 31228, 31392, 31785, 32113),
        row(31128, 31128, 31128, 31128, 31128, 31457, 31785, 32113),
        row(31128, 31128, 31128, 31128, 31128, 31128, 31196, 31457, 31785, 32113),
        row(31128, 31128, 31128, 31128, 31128, 31128, 31128, 31128, 31195, 31261, 31785),
        row(31128, 31128, 31128, 31128, 31128, 31128, 31128, 31128, 31178, 31297, 31809),
        row(31128, 31128, 31128, 31128, 31128, 31128, 31128, 31128, 31166, 31237, 31821),
        row(31128, 31128, 31128, 31128, 31128, 31128, 31128, 31128, 31166, 31237, 31653),
        row(31128, 31128, 31128, 31128, 31128, 31128, 31128, 31128, 31154, 31213, 31473),
        row(31128, 31128, 31128, 31128, 31128, 31128, 31128, 31178, 31334, 31513, 32073),
        row(31128, 31128, 31128, 31128, 31128, 31128, 31457, 32113),
        row(31128, 31128, 31128, 31128, 31128, 31457, 32113)
    )

    /** `xxd -s 0x1be42 -l 2` = `9a 79` = 31130 -> 31130 * 2/65536 = 0.950012. */
    const val PSPVDKUG_RAW = 31130

    // ── WDKUGDN ──────────────────────────────────────────────────────────────────────────
    //
    // These check MxT's implemented model, NOT the ECU's FR definition (FR me7-raw.txt:52965 and
    // :130412-130418 define wdkugd as the angle at pspvdk = PSPVDKUG = 0.95). The model (the in-app
    // guide's "Algorithm"): choked airflow ml = 1.184 kg/m3 x V/2 x n/60 x 3.6 / 0.528 kg/h, looked up
    // in KFWDKMSN, linear between the two bracketing kg/h rows. Only the six WDKUGDN rpm breakpoints
    // that are also KFWDKMSN columns are derived, so no rpm interpolation is involved.
    //
    // KFWDKMSN from the bytes: `xxd -s 0x1bec6 -l 4` = 10 00 06 00 (16 x 6); kg/h axis (x 0.1) 0, 10, 17.8,
    // 39.2, 66, 95, 130, 165, 200, 300, 485, 625, 780, 1000, 1490, 1760; rpm (x 0.25) 1000 .. 6000.
    // % = word x 0.001526; stored word = % / 0.001526, truncated (BinWriter truncates a value between two steps:
    // BinWriterRoundTripRulesTest "values between two steps still truncate").
    //
    //  2.7 L                  rows kg/h   words           %         / 0.001526
    //  1000  181.636 kg/h     165..200    11796, 14956    20.29279  13298.03
    //  2000  363.273          300..485    17511, 23242    29.71288  19471.09
    //  3000  544.909          485..625    23051, 26220    37.24521  24407.09
    //  4000  726.545          625..780    26396, 28923    42.80662  28051.52
    //  5000  908.182          780..1000   28861, 32768    47.51566  31137.39
    //  6000 1089.818          1000..1490  32768, 46083    53.72843  35208.67
    //  2.5 L
    //  1000  168.182          165..200    11796, 14956    18.43907  12083.27
    //  2000  336.364          300..485    17511, 23242    28.44080  18637.49
    //  3000  504.545          485..625    23051, 26220    35.85097  23493.43
    //  4000  672.727          625..780    26396, 28923    41.46769  27174.11
    //  5000  840.909          780..1000   28861, 32768    45.69255  29942.69
    //  6000 1009.091          1000..1490  32768, 46083    50.38094  33015.03

    /** Indices of 1000, 2000, 3000, 4000, 5000, 6000 rpm in the WDKUGDN axis. */
    val WDK_COLUMNS = intArrayOf(3, 5, 7, 9, 10, 11)

    class WdkCase(val litres: String, val shown: List<String>, val words: IntArray)

    val WDK_27 = WdkCase(
        "2.7",
        listOf("20.29", "29.71", "37.25", "42.81", "47.52", "53.73"), intArrayOf(13298, 19471, 24407, 28051, 31137, 35208)
    )
    val WDK_25 = WdkCase(
        "2.5",
        listOf("18.44", "28.44", "35.85", "41.47", "45.69", "50.38"), intArrayOf(12083, 18637, 23493, 27174, 29942, 33015)
    )

    /** WDKUGDN's scale: `0.001526 * X` in the XDFs. */
    const val WDKUGDN_XDF_SCALE = 0.001526

    /** The KP's CSV export, row "WDKUGDN": scale 0.00152587890625, which is DAMOS /SPW 259's 100/65536. */
    const val WDKUGDN_KP_SCALE = 0.00152587890625

    // The same percentages as above (KFWDKMSN is 0.001526 in the KP too), stored at 100/65536 per count, truncated:
    //  2.7 L  13299.08  19472.63  24409.02  28053.74  31139.86  35211.47
    //  2.5 L  12084.23  18638.97  23495.29  27176.27  29945.07  33017.65
    val WDK_27_KP = WdkCase("2.7", WDK_27.shown, intArrayOf(13299, 19472, 24409, 28053, 31139, 35211))
    val WDK_25_KP = WdkCase("2.5", WDK_25.shown, intArrayOf(12084, 18638, 23495, 27176, 29945, 33017))

    // ── KFVPDKSD / KFVPDKSE after the write from [ME7_LOGS] ──────────────────────────────
    //
    // The ratio AXIS expectations are a hand derivation of MxT's own formula, not of the FR (the FR's axis
    // input is a different pressure ratio; see the PR's "Left unfixed"). From the raw rows with wdkba > 80:
    //   achieved ratio = 1 + (pvdks_w - pus_w) / 1000, binned to the nearest KFVPDKSD rpm breakpoint,
    //   per bin the mean of the largest max(1, floor(5 %)) values.
    //     800/1000/1250: no WOT sample. 1500: 1.0897  1750: 1.1395  2000: 1.2137  2500: 1.4815  3500: 2.0306
    //     4000: 2.9739  5000: 3.4536  6000: 3.4478  6500: 3.4424
    //   Largest: 5000 rpm, 42 WOT rows, 2 largest boosts (me7logger.csv lines 882, 885)
    //     3296.17 - 838.984 = 2457.186 and 3288.91 - 838.984 = 2449.926 -> M = 1 + 2453.556/1000 = 3.453556.
    //   New axis: a0 + (a_i - a0) / (a11 - a0) x (M - a0), a_i = stock word x 0.000061; stored word = a / 0.000061, truncated.
    //     1.05, 1.2244, 1.4429, 1.5739, 1.7052, 1.9237, 2.0550, 2.2297, 2.4045, 2.5795, 3.0165, 3.4536

    val KFVPDK_X_NEW = intArrayOf(17203, 20072, 23654, 25801, 27953, 31536, 33688, 36552, 39417, 42286, 49451, 56615)
    val KFVPDK_X_SUGGESTED = listOf("1.05", "1.22", "1.44", "1.57", "1.71", "1.92", "2.05", "2.23", "2.4", "2.58", "3.02", "3.45")

    /**
     * KFVPDKSD z. Raw counts, whatever the definition displays, because the ECU stores 2/65536 per count:
     *  - [THROTTLED] 31129 = 0.949982, the largest count below PSPVDKUG (31130 = 0.950012). FR me7-raw.txt:142847
     *    forbids exceeding PSPVDKUG below the base boost ratio, and :142854 fills that block with 0.949999.
     *    0.949999 x 32768 = 31129.57 would round UP to PSPVDKUG itself. S4 2017: 31129 x 0.000031 = 0.964999, so
     *    the old fill value 0.965 already stored this count there (the control). 2019: 31129 x 0.003053 = 95.0368,
     *    where 0.965 / 0.003053 = 316.1 would be stored as 316.
     *  - [OPEN] 32774 = 1.00018, what the unchanged 1.016 step stores on the DAMOS-scaled 2017 XDF
     *    (1.016 / 0.000031 = 32774.19); 2019: 32774 x 0.003053 = 100.06, where 1.016 / 0.003053 = 332.8 would be
     *    stored as 332.
     *
     * The 2019 scale fault never reached a file through the screen: the write was refused first (KFVPDKSE shares
     * the ratio axis).
     */
    const val THROTTLED = 31129
    const val OPEN = 32774

    /**
     * Rows 800, 1000 and 1250 rpm have no WOT sample in these logs, so nothing is calculated for them: they keep
     * their current values, resampled onto the new ratio axis by the rule KFVPDKSE gets (linear inside the old
     * range 1.05 .. 1.6, edge value outside it, truncated). Stock rows (`xxd -s 0x1546a -l 72`):
     *   800 and 1000: 31128, 31293, 31785, then 32768 from old point 3 (1.1693) on.
     *   1250:         31128, 31128, 31128, 31293, 31785, then 32768 from old point 5 (1.2493) on.
     * New point 0 is old point 0 (31128). Every other new point is at least 1.22441, past old point 3, and new
     * points 2 up are past old point 5:
     *   800, 1000: point 1 lies between old points 4 and 5, both 32768. So the row is 31128 then 32768.
     *   (Stock's 31293 at 1.09 and 31785 at 1.14 fall between new points 0 and 1.)
     *   1250: point 1, t = (1.22441 - 1.19932) / (1.24928 - 1.19932) = 0.50213:
     *         31785 + 0.50213 x (32768 - 31785) = 32278.6 -> 32278.
     */
    private val UNSAMPLED_ROWS: List<IntArray> = listOf(row(31128), row(31128), row(31128, 32278))

    /**
     * The suggestion shows the value before the writer truncates it. Only [1250 rpm][1] lies visibly between two
     * counts: 32278.59, which is 98.55 on the percent definitions (the stored 32278 reads back as 98.54).
     */
    fun suggestedText(row: Int, column: Int, factor: Double): String {
        val counts = if (row == 2 && column == 1) 32278.59 else KFVPDKSD_NEW[row][column].toDouble()
        return shownText(counts * factor)
    }

    /** What the screen says about those rows. */
    const val UNSAMPLED_NOTE = "rpm rows 800, 1000, 1250: no WOT samples, left unchanged"

    /**
     * The rows with samples (1500 rpm up): T where the new axis point is not above that rpm's achieved ratio
     * (column 0 always).
     */
    val KFVPDKSD_PATTERN = listOf(
        "TOOOOOOOOOOO", // 1500  1.0897 < 1.2244
        "TOOOOOOOOOOO", // 1750  1.1395
        "TOOOOOOOOOOO", // 2000  1.2137
        "TTTOOOOOOOOO", // 2500  1.4815 between 1.4429 and 1.5739
        "TTTTTTOOOOOO", // 3500  2.0306 between 1.9237 and 2.0550
        "TTTTTTTTTTOO", // 4000  2.9739 between 2.5795 and 3.0165
        "TTTTTTTTTTTT", // 5000  3.4536 = M
        "TTTTTTTTTTTO", // 6000  3.4478
        "TTTTTTTTTTTO"  // 6500  3.4424
    )

    val KFVPDKSD_NEW: List<IntArray> =
        UNSAMPLED_ROWS + KFVPDKSD_PATTERN.map { r -> IntArray(12) { if (r[it] == 'T') THROTTLED else OPEN } }

    /**
     * Median and maximum achieved ratio (same formula, same rows) of each rpm breakpoint with data. Whatever
     * statistic sits between them, every cell at or below the median must be throttled and every cell above the
     * maximum open.
     */
    val ACHIEVED: Map<Int, Pair<Double, Double>> = mapOf(
        3 to (1.07078 to 1.08969), 4 to (1.10289 to 1.14117), 5 to (1.17336 to 1.21688), 6 to (1.30067 to 1.50454),
        7 to (1.66543 to 2.07282), 8 to (2.48461 to 2.97391), 9 to (3.26961 to 3.45719), 10 to (3.38211 to 3.44782),
        11 to (3.36586 to 3.44243)
    )

    /**
     * KFVPDKSE after "Write anyway": SharedAxisBatch resamples it onto the new breakpoints, linearly inside the
     * old axis range (1.05 .. 1.6) and holding the edge value outside it; the writer truncates. New points 4..11
     * are past 1.6 and take old column 11 (32768 in every row); point 0 is unchanged. Points 1..3 fall inside:
     *   point 1 = 1.22441, between old x4 = 1.199321 and x5 = 1.249280: t = 0.50213
     *   point 2 = 1.44292, between old x9 = 1.399218 and x10 = 1.499136: t = 0.43738
     *   point 3 = 1.57392, between old x10 = 1.499136 and x11 = 1.599054: t = 0.74848
     *   row 1, point 1: 32113 + 0.50213 x (32768 - 32113) = 32441.9 -> 32441
     *   row 4, point 2: 31261 + 0.43738 x (31785 - 31261) = 31490.2 -> 31490
     *   row 4, point 3: 31785 + 0.74848 x (32768 - 31785) = 32520.7 -> 32520
     *   row 8, point 2: 31213 + 0.43738 x (31473 - 31213) = 31326.7 -> 31326
     *   row 8, point 3: 31473 + 0.74848 x (32768 - 31473) = 32442.2 -> 32442
     * SharedAxisBatch is given the calculated points, not the truncated words stored for them; interpolating at
     * the stored words instead would differ by one count in that last cell.
     */
    val KFVPDKSE_NEW: List<IntArray> = listOf(
        row(31128, 32768, 32768, 32768),
        row(31128, 32441, 32768, 32768),
        row(31128, 31293, 32768, 32768),
        row(31128, 31128, 32399, 32768),
        row(31128, 31128, 31490, 32520),
        row(31128, 31128, 31520, 32526),
        row(31128, 31128, 31492, 32529),
        row(31128, 31128, 31418, 32487),
        row(31128, 31128, 31326, 32442),
        row(31128, 31128, 31757, 32593),
        row(31128, 31128, 32768, 32768),
        row(31128, 31293, 32768, 32768)
    )

    // ── on-screen texts ──────────────────────────────────────────────────────────────────

    /** Logs with no full-throttle row that reaches past the first ratio breakpoint give no axis to rescale to. */
    const val NO_WOT_REASON = "No suggestion: these logs hold no WOT sample (wdkba above 80) with a pressure ratio above 1.05, " +
        "the first ratio breakpoint of KFVPDKSD."

    const val SHARED_AXIS_WARNING = "Warning: this write changes the x-axis stored at an address shared by 1 other map(s). " +
        "Confirming includes the listed maps in the same write, resampled onto the new breakpoints:"

    // The column names are the MBox profile's log headers; its time column is "TIME" (ME7Logger's alias row).
    private const val NEEDS = "KFVPDKSD needs a log with the columns TIME, nmot, wdkba, pus_w and pvdks_w."

    fun noColumnsReason(dir: File, file: String) =
        "No usable log data in ${dir.path}. $NEEDS $file lacks TIME, nmot, wdkba, pus_w, pvdks_w."

    fun noFilesReason(dir: File) = "No usable log data in ${dir.path}: the directory holds no files. $NEEDS"

    const val MED9_REFUSAL = "'Max Permissible Pressure Ratio (KFVPDKLD)' is not a KFVPDKSD layout: it stores 8-bit values, " +
        "KFVPDKSD stores unsigned 16-bit pressure ratios. No suggestion is calculated and nothing is written."

    // ── helpers ──────────────────────────────────────────────────────────────────────────

    private val format = DecimalFormat("#.##", DecimalFormatSymbols(Locale.ROOT))

    /** A value as a MapTable prints it. */
    fun shownText(value: Double): String = format.format(value)

    fun u16(b: ByteArray, at: Int): Int = (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8)

    fun words(b: ByteArray, at: Int, count: Int): IntArray = IntArray(count) { u16(b, at + 2 * it) }

    fun grid(b: ByteArray, at: Int): List<IntArray> = List(12) { r -> words(b, at + r * 24, 12) }

    /** What is wrong with [bytes] as an 0002-layout image before any write; empty when the derivations above hold. */
    fun premise(bytes: ByteArray): List<String> {
        val problems = mutableListOf<String>()
        fun expect(what: String, ok: Boolean) { if (!ok) problems += "premise: $what differs from the stock 0002 bytes" }
        expect("WDKUGDN", words(bytes, WDKUGDN_Z, 12).contentEquals(WDKUGDN_STOCK))
        expect("WDKUGDN rpm axis", IntArray(12) { bytes[WDKUGDN_X + it].toInt() and 0xff }.contentEquals(WDKUGDN_RPM))
        expect("KFWDKMSN size", words(bytes, KFWDKMSN, 2).contentEquals(intArrayOf(16, 6)))
        expect("KFVPDK ratio axis", words(bytes, KFVPDK_X, 12).contentEquals(KFVPDK_X_STOCK))
        expect("KFVPDK rpm axis", words(bytes, KFVPDK_Y, 12).contentEquals(KFVPDK_Y_STOCK))
        expect("KFVPDKSD", grid(bytes, KFVPDKSD_Z).zip(KFVPDKSD_STOCK).all { (a, b) -> a.contentEquals(b) })
        expect("KFVPDKSE", grid(bytes, KFVPDKSE_Z).zip(KFVPDKSE_STOCK).all { (a, b) -> a.contentEquals(b) })
        expect("PSPVDKUG", u16(bytes, PSPVDKUG) == PSPVDKUG_RAW)
        // `xxd -s 0x14652 -l 2` = 63 2f = 12131 -> 1213.1 kg/h; word 5 = 3 -> 0.3 kg/h
        expect("MLHFM", u16(bytes, MLHFM + 2 * 511) == 12131 && u16(bytes, MLHFM + 2 * 5) == 3)
        return problems
    }

    /** A map's `/SPZ` file offset and the per-count scale of its `/SPW` line, read straight from the .dam text. */
    class DamosEntry(val offset: Int, val perCount: Double)

    fun damos(dam: File, name: String): DamosEntry {
        val lines = dam.readText(Charsets.ISO_8859_1).lines()
        val spz = Regex("""^\d+, /SPZ, $name, \{[^}]*\}, \d+, \$([0-9A-F]+),.*""")
        val at = lines.indexOfFirst { spz.matches(it) }
        require(at >= 0) { "no /SPZ line for $name in ${dam.name}" }
        val address = spz.matchEntire(lines[at])!!.groupValues[1].toInt(16)
        val spw = lines[at + 1].removeSuffix(";").split(",").map { it.trim() }
        require(spw[0] == "/SPW") { "$name: expected /SPW after /SPZ, got '${lines[at + 1]}'" }
        val bytes = spw[2].toInt()
        val perCount = (spw[4].toDouble() - spw[3].toDouble()) / ((1L shl (8 * bytes)) - 1)
        return DamosEntry(address - DAMOS_BASE, perCount)
    }
}
