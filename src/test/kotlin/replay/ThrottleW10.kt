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
    const val STOCK = "example/me7/bin/8D0907551M-0002.bin"

    /** Public definitions that name PSPVDKUG (0x1BE42, `0.000031*X`) and KFVPDKSD/E at the 0002 addresses. */
    const val PSPVDKUG_XDF = "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"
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
        val quick: Boolean,
        /** The WDKUGDN steps run: public definitions over the stock 0002 only (#161). */
        val wdkugdn: Boolean = false
    ) {
        override fun toString() = label
    }

    // The 2017 pair comes first: its KFVPDKSD scale is right on master, so what fails there is the write itself.
    private val ME7_PAIRS = listOf(
        Me7Pair("S4 2017 XDF + 0002", S4_2017, STOCK, 0.000031, quick = true),
        Me7Pair("2019 XDF + 0002", ME7_XDF, STOCK, 0.003053, quick = true, wdkugdn = true),
        Me7Pair("2019 XDF + nyet 5120 (tuned)", ME7_XDF, NYET, 0.003053, quick = true),
        Me7Pair("2019 XDF + stock MAP 5120", ME7_XDF, MAP5120, 0.003053, quick = false),
        Me7Pair("newest 2019 XDF + 0002", NEWEST_2019, STOCK, 0.003053, quick = false),
        Me7Pair("S4 2017 XDF + nyet 5120", S4_2017, NYET, 0.000031, quick = false)
    )

    /**
     * The 2019 WinOLS KP on its own. Only its WDKUGDN steps run here: #138 fixed its KFVPDKSD/E axes (covered on the
     * KP-only pair in [KpOnlyCalibrationScreensReplayTest] and [KpOnlyWriteGuardsReplayTest]), while WinOLS does not
     * store MLHFM's voltage axis in the KP (`MLHFM (AR 13974)` remains a hint), so it is not in [ME7_PAIRS].
     */
    val KP_PAIR = Me7Pair("2019 KP + 0002", ME7_KP, STOCK, 0.003053, quick = true, wdkugdn = true)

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
    // #161: WDKUGDN is the Funktionsrahmen's wdkugd (me7-raw.txt:52965 "wdkugd (Drosselklappenwinkel bei pspvdk=0.95)",
    // :52943 rl = ms / (KUMSRL x nmot), :52995-53010, :130380-130418), not the old choked-flow model (these constants held
    // that model's 2.7 L / 2.5 L values, 53.73 % at 6000 rpm, while the stock BIN holds 50.20 %). Per WDKUGDN breakpoint n,
    // at pvdk 1013 hPa and 0 degC (fpvdk = ftvdk = 1), with the first cam row (no logs in this session):
    //     rl = KFURL(cam, n) x (0.95 x 1013 - KFPRG(cam, n));  msndk = rl x KUMSRL x n / KLAF(0.95);  wdkugd = KFWDKMSN(n, msndk)
    // The values are derived from the stock bytes by src/test/resources/wdkugdn/derive_wdkugdn_161.py (no MxT code),
    // through the equations of the definition file each pair loads:
    //   2019 XDF  (#192: Bosch's values) KFURL 0.3/65536 (not the "2x value"), KFPRG 0.039063 (all 6 rows, not the "1/2 value"),
    //             KUMSRL 1/128000, % 100/65536, and KLAF read from the BIN at 0x14766 (0.4450 at 0.95), as the oracle's D1 case
    //   2019 KP   KFURL 0.3/65536 (the KP has it cut to 5.0E-6; MxT puts it back), KFPRG 0.039063 (3 rows), KUMSRL 7.8125E-6,
    //             KFWDKMSN 0.001526, WDKUGDN 0.00152587890625; no KLAF, so the isentropic curve (0.4493)
    // The pairs over a private definition file or a tuned BIN have no WDKUGDN step (#161): new constants come from public
    // data only. % = word x scale; the stored word is % / scale truncated (BinWriter truncates a value between two steps:
    // BinWriterRoundTripRulesTest "values between two steps still truncate").

    /** Indices of 1000, 2000, 3000, 4000, 5000, 6000 rpm in the WDKUGDN axis. */
    val WDK_COLUMNS = intArrayOf(3, 5, 7, 9, 10, 11)

    /** [percent] to 4 decimals (the screen shows two), [words] as the BIN stores them. */
    class WdkCase(val percent: List<Double>, val words: IntArray)

    /** 2019 XDF + stock 0002, no logs: derive_wdkugdn_161.py D1 / N1 at 1000 ... 6000 rpm, 22.5654 ... 58.6273 % (#192: was 64.0334). */
    val WDK_FR = WdkCase(listOf(22.5654, 32.0974, 39.8973, 45.6928, 53.4783, 58.6273), intArrayOf(14788, 21035, 26147, 29945, 35047, 38421))

    /** 2019 KP + stock 0002, no logs: derive_wdkugdn_161.py K1. */
    val WDK_FR_KP = WdkCase(listOf(22.3071, 31.9136, 39.6958, 45.4833, 53.0544, 58.1547), intArrayOf(14619, 20914, 26015, 29807, 34769, 38112))

    /** WDKUGDN's scale in the 2019 XDF since #192: `0.00152587890625 * X` (DAMOS /SPW 259's 100/65536; it was `0.001526`). */
    const val WDKUGDN_XDF_SCALE = 0.00152587890625

    /** The KP's CSV export, row "WDKUGDN": scale 0.00152587890625, which is DAMOS /SPW 259's 100/65536. */
    const val WDKUGDN_KP_SCALE = 0.00152587890625

    // ── KFVPDKSD / KFVPDKSE after the write from [ME7_LOGS] ──────────────────────────────
    //
    // #162: the ECU reads KFVPDKSD over vpssplg_w = pssol / plgru (DAMOS C22mb31g.dam :18223 KFVPDKSD /SPY -> axis
    // 3129 SVP12LDUW :25076 -> source 146 vpssplg_w :37510; FR me7-raw.txt ABK LDRPLS 2.50 Source-Y of KFVPDKSD/E).
    // MxT takes the achieved ratio as pvdks_w / pus_w (plgru is about pu in these logs). From the raw rows with
    // wdkba > 80, binned to the nearest KFVPDKSD rpm breakpoint, per bin the mean of the largest
    // max(1, floor(5 %)) ratios:
    //     800/1000/1250: no WOT sample. 1500: 1.10834  1750: 1.16851  2000: 1.25692  2500: 1.57471
    //     3500: 2.22659  4000: 3.38787  5000: 3.92444  6000: 3.91760  6500: 3.91117
    //   Largest: 5000 rpm, 42 WOT rows, 2 largest ratios (me7logger.csv lines 882, 885)
    //     3296.17 / 838.984 = 3.928764 and 3288.91 / 838.984 = 3.920111 -> M = 3.924437.
    //   (The old formula 1 + (pvdks - pus) / 1000 gave 3.4536 there, 12 % low: it assumes pu = 1000 mbar.)
    //   New axis: a0 + (a_i - a0) / (a11 - a0) x (M - a0), a_i = stock word x 0.000061; stored word = a / 0.000061, truncated.
    //     1.0494, 1.2587, 1.5200, 1.6767, 1.8336, 2.0949, 2.2519, 2.4609, 2.6699, 2.8792, 3.4018, 3.9244

    val KFVPDK_X_NEW = intArrayOf(17203, 20634, 24917, 27486, 30059, 34343, 36916, 40342, 43768, 47199, 55767, 64335)

    /** The same through the 2019 KP, whose axis factor MxT reads as Bosch's 1/16384 (6.1E-5 in the file); M is the same ratio. */
    val KFVPDK_X_NEW_KP = intArrayOf(17203, 20631, 24911, 27478, 30049, 34329, 36901, 40324, 43747, 47176, 55737, 64297)
    val KFVPDK_X_SUGGESTED = listOf("1.05", "1.26", "1.52", "1.68", "1.83", "2.09", "2.25", "2.46", "2.67", "2.88", "3.4", "3.92")

    /**
     * KFVPDKSD z. Raw counts, whatever the definition displays, because the ECU stores 2/65536 per count:
     *  - [THROTTLED] 31129 = 0.949982, the largest count below PSPVDKUG. S4 2017 defines PSPVDKUG (stock 31130 =
     *    0.950012, DAMOS /SPW 77 :22772), so the fill is that word - 1. The 2019 XDF has no PSPVDKUG: the FR's
     *    0.95 (me7-raw.txt ~:142861 "PSPVDKUG (i.d. R. 0.95)") x 32768 = 31129.6, so the largest count below it is
     *    31129 again. FR ~:142847: below the base boost ratio KFVPDKSD must not exceed PSPVDKUG.
     *  - [OPEN] 32768 = 1.0 (#164 / D3): the transition runs from PSPVDKUG "auf 1" (FR ~:142849) and every stock
     *    0002 KFVPDKSD row ends in 32768. It was 32774 (1.00018).
     */
    const val THROTTLED = 31129
    const val OPEN = 32768

    /**
     * Rows 800, 1000 and 1250 rpm have no WOT sample in these logs, so nothing is calculated for them: they keep
     * their current values, resampled onto the new ratio axis by the rule KFVPDKSE gets (linear inside the old
     * range 1.05 .. 1.6, edge value outside it, truncated). Stock rows (`xxd -s 0x1546a -l 72`):
     *   800 and 1000: 31128, 31293, 31785, then 32768 from old point 3 (1.1693) on.
     *   1250:         31128, 31128, 31128, 31293, 31785, then 32768 from old point 5 (1.2493) on.
     * New point 0 is old point 0 (31128). New point 1 = 1.2587 lies past old point 5 (1.2493), and every later new
     * point is past it too, so all three rows are 31128 then 32768. (#162 moved the axis: before it, 1250 rpm held
     * 32278, between two counts.)
     */
    private val UNSAMPLED_ROWS: List<IntArray> = listOf(row(31128), row(31128), row(31128))

    /** The suggestion shows the value before the writer truncates it; every one is an exact count here. */
    fun suggestedText(row: Int, column: Int, factor: Double): String =
        shownText(KFVPDKSD_NEW[row][column].toDouble() * factor)

    /** What the screen says about those rows (#165: they are kept and resampled, not left alone). */
    const val UNSAMPLED_NOTE = "rpm rows 800, 1000, 1250: no WOT samples, current values kept and resampled onto the new ratio axis"

    /** The screen's note when the definitions have no PSPVDKUG (#164): the FR's 0.95 is used. */
    const val NO_PSPVDKUG_NOTE = "PSPVDKUG is not in these definitions: the FR's 0.95 is assumed (stored 31129)."

    /**
     * The rows with samples (1500 rpm up): T where the new axis point is not above that rpm's achieved ratio
     * (column 0 always).
     */
    val KFVPDKSD_PATTERN = listOf(
        "TOOOOOOOOOOO", // 1500  1.1083 < 1.2587
        "TOOOOOOOOOOO", // 1750  1.1685
        "TOOOOOOOOOOO", // 2000  1.2569
        "TTTOOOOOOOOO", // 2500  1.5747 between 1.5200 and 1.6767
        "TTTTTTOOOOOO", // 3500  2.2266 between 2.0949 and 2.2519
        "TTTTTTTTTTOO", // 4000  3.3879 between 2.8792 and 3.4018
        "TTTTTTTTTTTT", // 5000  3.9244 = M
        "TTTTTTTTTTTO", // 6000  3.9176
        "TTTTTTTTTTTO"  // 6500  3.9112
    )

    val KFVPDKSD_NEW: List<IntArray> =
        UNSAMPLED_ROWS + KFVPDKSD_PATTERN.map { r -> IntArray(12) { if (r[it] == 'T') THROTTLED else OPEN } }

    /**
     * Median and maximum achieved ratio (same formula, same rows) of each rpm breakpoint with data. Whatever
     * statistic sits between them, every cell at or below the median must be throttled and every cell above the
     * maximum open.
     */
    val ACHIEVED: Map<Int, Pair<Double, Double>> = mapOf(
        3 to (1.08550 to 1.10834), 4 to (1.12278 to 1.17053), 5 to (1.20820 to 1.25811), 6 to (1.35942 to 1.60047),
        7 to (1.79785 to 2.27681), 8 to (2.76690 to 3.38787), 9 to (3.74625 to 3.92876), 10 to (3.84320 to 3.91760),
        11 to (3.81991 to 3.91117)
    )

    /**
     * KFVPDKSE after "Write anyway": SharedAxisBatch resamples it onto the new breakpoints, linearly inside the
     * old axis range (1.05 .. 1.6) and holding the edge value outside it; the writer truncates. Point 0 is
     * unchanged. Point 1 = 1.258687 lies between old x5 = 1.249280 and x6 = 1.279292,
     * t = 0.31343; point 2 = 1.519997 between old x10 = 1.499136 and x11 = 1.599054,
     * t = 0.20878; points 3 up are past 1.6 and take old column 11 (32768 in every row).
     * SharedAxisBatch is given the calculated points, not the truncated words stored for them.
     */
    val KFVPDKSE_NEW: List<IntArray> = listOf(
        row(31128, 32768),
        row(31128, 32768),
        row(31128, 31559),
        row(31128, 31149),
        row(31128, 31128, 31990),
        row(31128, 31128, 32009),
        row(31128, 31128, 32018),
        row(31128, 31128, 31885),
        row(31128, 31128, 31743),
        row(31128, 31128, 32218),
        row(31128, 31231),
        row(31128, 31662)
    )

    /**
     * The same through the 2019 KP ([KFVPDK_X_NEW_KP]): with 1/16384 per count the old axis runs 1.050 .. 1.6, new
     * point 1 = 1.259247 (t = 0.30795 between old x5 = 1.25 and x6) and new point 2 = 1.520503 (t = 0.20508 past old x10).
     */
    val KFVPDKSE_NEW_KP: List<IntArray> = listOf(
        row(31128, 32768),
        row(31128, 32768),
        row(31128, 31558),
        row(31128, 31148),
        row(31128, 31128, 31986),
        row(31128, 31128, 32005),
        row(31128, 31128, 32015),
        row(31128, 31128, 31881),
        row(31128, 31128, 31738),
        row(31128, 31128, 32215),
        row(31128, 31229),
        row(31128, 31659)
    )

    // ── on-screen texts ──────────────────────────────────────────────────────────────────

    /** Logs with no full-throttle row that reaches past the first ratio breakpoint give no axis to rescale to. */
    const val NO_WOT_REASON = "No suggestion: these logs hold no WOT sample (wdkba above 80) with a pressure ratio above 1.05, " +
        "the first ratio breakpoint of KFVPDKSD."

    const val SHARED_AXIS_WARNING = "Warning: this write changes the x-axis stored at an address shared by 1 other map(s). " +
        "Confirming includes the listed maps in the same write, resampled onto the new breakpoints:"

    // The column names are the MBox profile's log headers; its time column is "TIME" (ME7Logger's alias row).
    private const val NEEDS = "KFVPDKSD needs a log with the columns TIME, nmot, wdkba, pus_w and pvdks_w."

    /** The reason for logs of [source] ("1 log from R0") where [file] lacks the columns [lacks]. */
    fun noColumnsReason(source: String, file: String, lacks: String) =
        "No usable log data in $source. $NEEDS $file lacks $lacks."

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
