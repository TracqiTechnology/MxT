package replay

import data.model.EcuPlatform
import java.io.File

/**
 * Inputs and the hand oracle of the Optimizer real-app workflow (W9). Every
 * expected value is derived here from xxd of the BIN, the XDF's equations and the
 * raw log rows; none comes from MxT's parser, writer or math.
 *
 * ── KFLDIMX, 551M (8D0907551M-20190711.xdf, BASEOFFSET 0) ───────────────────
 * z 0x1D65C, 16 rows x 8 cols, u16 LSB first, 0.005 * X (% duty); cell (r,c) is
 * the two bytes at z + (r*8 + c)*2. y 0x12AE2, 0.25 * X: 1000 1250 1500 1750
 * 2000 2250 2500 2750 3000 3500 4000 4500 5000 5500 6000 6500 rpm (all three
 * BINs). x 0x12B26, 0.039063 * X (hPa):
 *   8D0907551M-0002.bin   words 6400 7680 8960 10240 14080 17920 21760 25600
 *                         = 250 300 350 400 550 700 850 1000 hPa
 *                         DAMOS C22mb31g.dam settles 0002 (axis at $812B24):
 *                         :24524 "3060, /SPZ, SPL08LDUW, {Stützstellenverteilung für
 *                         Ladedruckregelung}, 6, $812B24, $812B24"
 *                         :24526 "/SPX, 191, 2, 0, 2559.961, 103"
 *                         :36422 "191, /REG, p_uw_q0p039, {}, 6, 0, {hPa}, 1, 5, 0,
 *                         2559.9609375", i.e. 16 bit, 0.0390625 hPa per count.
 *   nyet 5120 and (stock MAP 5120)
 *                         words 3200 3840 4480 5120 7040 8960 10880 12800
 *                         = 125 150 175 200 275 350 425 500 hPa as KFLDIMX shows
 *                         them. These are ECU-side columns: the words are stored for
 *                         a 5120 hPa sensor and KFLDIMX's x axis in every 551M XDF
 *                         scales them for 2550 hPa, so the ECU reads them as twice
 *                         that, 250 .. 1000 hPa (the 20190711 XDF's standalone table
 *                         SPL08LDUW reads the same address as 0.078126 * X).
 *                         Boost Control bins KFLDIMX by that linked axis unless
 *                         SPL08LDUW's reading is chosen ([LdrpidKfldimxScaleReplayTest]).
 * The 256 z bytes are identical in the three BINs.
 *
 * ── KFLDIMX, 404E (404E_normal.xdf, BASEOFFSET 0x980000 subtracted) ─────────
 * "LDR I controller limitation map": z 0x4D3E2, 16 x 8, u16 LSB first, X * 0.005.
 * Linked x axis "... x plsolr_w(hPa)" 0x4EBBC, X * 0.0390625, units plsolr_w(hPa):
 *   stock    words 0 2560 10240 15360 20480 25600 33280 40960
 *            = 0 100 400 600 800 1000 1300 1600 hPa
 *   Stage 1..3 words 0 7680 15360 23040 30720 38400 46080 53760
 *            = 0 300 600 900 1200 1500 1800 2100 hPa
 *   Stage 4  words 0 35840 40960 46080 51200 56320 61440 65535
 *            = 0 1400 1600 1800 2000 2200 2400 2560 hPa
 * y 0x520F0, X * 0.25: 1000 1500 1850 2000 2500 3000 3500 3800 4000 4300 4500
 * 5000 5500 6000 6500 7000 rpm (stock and every OTS BIN).
 *
 * ── The axis quantity ───────────────────────────────────────────────────────
 * Funktionsrahmen ME7, LDR block diagram: plsolr_w -> KFLDIMX (SNM16LDUW,
 * SPL08LDUW); APP LDRPID: "KFLDIMX: mit den stationären Tastverhältniswerten
 * beschreiben." (me7-raw.txt :144472). plsolr_w is the relative boost setpoint:
 * the logged plsolr_w on ME7, or plsol_w (else plsol) minus pus_w. On MED17 it is pvds_w - pu_w.
 *
 * ── The oracle (raw CSV rows) ───────────────────────────────────────────────
 * WOT: wdkba >= 80 and every channel the analysis needs present. Tracking:
 * |requested - actual| <= 50 hPa and actual > barometric: the sessions set Setup's
 * MAP tolerance to that ([STEADY_TOLERANCE_HPA]). Row = nearest rpm
 * breakpoint, column = nearest x breakpoint of plsolr_w. Tracking rows count when their pull holds
 * the request within one coarse step or the public hold rate. The steady-state duty of
 * a cell is its largest eligible duty (ldtvm / ldtvm_w) less what the ECU adds
 * in front of KFLDRL (#525, #651): back through the BIN's KFLDRL row, the terms off,
 * and forward again; past the ends of the row a percent stays a percent.
 * raw word = duty * (1 + overhead) / 0.005 rounded to the nearest count (#452);
 * duty is capped at 100 % (word 20000).
 *
 * ── MED17 actual boost ──────────────────────────────────────────────────────
 * The setpoint pvds_w is the pressure before the throttle. MED17 Funktionsrahmen
 * (MED17.1.62 EA855 EVO): pvds_w "Solldruck vor Drosselklappe" (:103515),
 * pvdg1_w "Druck vor Drosselklappe gemessen 1.Bank" (:39510), while psrg_w is
 * "Saugrohr−Absolutdruck gemessen" (:32910), the manifold behind the throttle.
 * Boost control tracking therefore compares pvds_w with pvdg1_w, and with psrg_w
 * only in a log that has no pvdg1_w. The screen names the channel.
 * DS1 headers: "Pres pre throt(pvdg1_w)(hPa)", "Pres intake manifold abs(psrg_w)(hPa)".
 *
 * ── KFMIOP ──────────────────────────────────────────────────────────────────
 * 404E: "Opt eng tq" (KFMIOP) z at file 0x4FCFA (XDF 0x9CFCFA less BASEOFFSET
 * 0x980000), 16 rows x 14, u16 LE, 0.00152587890625 * X, so the largest value it
 * holds is 65535 * 0.00152587890625 = 99.998 %. 551M: z 0x16186 (16 x 11,
 * 0.001526 * X) holds at most 65535 * 0.001526 = 100.00641 %. A row whose new
 * torque the map cannot store stays as the BIN has it (#170). KFPBRK has no
 * independent oracle here.
 *
 * ── KFLDRL ──────────────────────────────────────────────────────────────────
 * Its x axis is the controller duty ldtvr_w in % (551M x units "%", 404E linked
 * axis "ldtvr_w(%)"), not boost pressure. Funktionsrahmen ME7 (me7-raw.txt
 * :144358-144359): "Dies wird mit dem Kennfeld KFLDRL erreicht, welches ein vom
 * Regler eingehendes Tastverhältnis über eine entgegengesetzt applizierte
 * Nichtlinearität so transformiert, daß aus Reglersicht die Regelstrecke linear
 * erscheint." Its calibration (:144430-144442, APP LDRPID 25.10) is a dyno run
 * with the duty steered by CWMDAPP at fully open throttle: pvdkds = f(ldtvm), a
 * line through the 0 % and 95 % points, and the ldtvm read at each grid duty is
 * entered into KFLDRL. A WOT log under closed-loop boost control has no such
 * sweep, so KFLDIMX from steady duty keeps KFLDRL, and a KFLDIMX cell no log row
 * reaches keeps the BIN's value.
 * z: 551M 0x1D7AE (16 x 10), 404E 0x4D7B8 (16 x 10), both 0.005 * X.
 *
 * WOT rows: 551M log_typical_20180722_131032 778 + log_typical_20200922_105012
 * 710 = 1488; log_typical_20190105_094614 has no pssol_w and adds none. 404E
 * 2023-05-19_21.31.12 + 2024-10-25_17.50.39 = 584. The cars that logged these ran
 * tuned BINs; the logs are used as the tuner's input for either BIN of a platform.
 */
object OptimizerW9 {

    /**
     * One asserted KFLDIMX cell: the steady-state [duty] of its log rows, the BIN's
     * [stockRaw] word there, and the word to find after writing with overhead 0 % and 8 %.
     */
    class Cell(
        val row: Int,
        val col: Int,
        val duty: Double,
        val stockRaw: Int,
        val raw0: Int,
        val raw8: Int,
        val logged: Boolean = true
    )

    /** A cell no log row reaches: it shows and keeps the BIN's word, whatever the overhead. */
    private fun unlogged(row: Int, col: Int, stockRaw: Int) =
        Cell(row, col, stockRaw * Z_FACTOR, stockRaw, stockRaw, stockRaw, logged = false)

    /** Words of one KFLDRL row, which no step of the session may change. */
    class KfldrlRow(val z: Int, val row: Int, val words: List<Int>)

    /** The 404E log of rows A..E, and its WOT rows (wdkba >= 80) taken alone. */
    const val PVDG1_LOG = "2023-05-19_21.31.12_log.csv"
    const val PVDG1_LOG_WOT_ROWS = 208

    /** A torque table's z block and equation, from the XDF. */
    class Table(val map: String, val z: Int, val rows: Int, val cols: Int, val factor: Double)

    val ME7_KFMIOP = Table("kfmiop", 0x16186, 16, 11, 0.001526)
    val MED17_KFMIOP = Table("kfmiop", 0x4FCFA, 16, 14, 0.00152587890625)

    /** The smallest row factor the analysis suggests KFMIOP with. */
    const val KFMIOP_MIN_FACTOR = 1.005

    fun written(maps: Int): String = "Written successfully".also { require(maps > 0) }

    const val NO_KFLDRL_SUGGESTION =
        "No KFLDRL suggestion: its x axis is the controller duty ldtvr_w (%), not boost pressure. " +
            "The Funktionsrahmen calibrates KFLDRL from a controlled-duty dyno sweep (CWMDAPP, pvdkds " +
            "over ldtvm, 0 % to 95 %), which closed-loop WOT logs do not contain."

    data class Pair(
        val label: String,
        val platform: EcuPlatform,
        val profile: String,
        val xdf: String,
        val bin: String,
        val logs: List<String>,
        val wotRows: Int,
        /** KFLDIMX z file offset. */
        val z: Int,
        val xAxisAt: Int,
        val xWords: List<Int>,
        val xFactor: Double,
        val yAxisAt: Int,
        val rpm: List<Int>,
        val cells: List<Cell>,
        val kfldrl: KfldrlRow,
        /** True when this BIN's KFLDIMX is uniform across RPM (repurposed Feed-Forward Pre-Control). */
        val isFeedForward: Boolean = false,
        /** The WOT rows Boost Control counts: it needs no pssol_w, so it can read a log the other readers skip. */
        val boostRows: Int = wotRows
    )

    const val ROWS = 16
    const val COLS = 8
    const val Z_BYTES = ROWS * COLS * 2
    const val Z_FACTOR = 0.005

    /** The MAP tolerance the asserted cells are derived with, which their sessions set in Setup; a new car has 30, which leaves cell E no row. */
    const val STEADY_TOLERANCE_HPA = 50.0

    private const val ME7_XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
    private const val ME7_PROFILE = "/profiles/MBox.mxtprofile.json"
    private val ME7_LOGS = listOf(
        "example/me7/logs/me7/log_typical_20180722_131032.csv",
        "example/me7/logs/me7/log_typical_20200922_105012.csv",
        // Lacks pssol_w: Boost Control counts its 422 WOT rows with the 1488 of the two above, other readers do not.
        "example/me7/logs/me7/log_typical_20190105_094614.csv"
    )
    private val ME7_RPM =
        listOf(1000, 1250, 1500, 1750, 2000, 2250, 2500, 2750, 3000, 3500, 4000, 4500, 5000, 5500, 6000, 6500)
    private val ME7_X_2550 = listOf(6400, 7680, 8960, 10240, 14080, 17920, 21760, 25600)
    private val ME7_X_5120 = listOf(3200, 3840, 4480, 5120, 7040, 8960, 10880, 12800)

    /**
     * 551M, 250..1000 hPa columns. T is KFLDIOPU + LDIATA at the row's logged pus_w and tans (#525); KFLDRL's row turns
     * the logged duty into the controller's and what is left back into duty; words to the nearest count (#452):
     * (9,6) 3500 rpm / 850 hPa: the only hit, 20180722 line 3073, is between 1417 and 297 hPa
     *   requests 0.10 s apart. The file keeps its word 9300 (46.50%).
     * (12,7) 5000 / 1000: 20190105 line 6216, duty 71.4844, T 7.036 - 0.517 = 6.519. KFLDRL has 66.82, 71.02 and 80 % at
     *   60, 70 and 80 %: 70 + 10 x 0.4644 / 8.98 = 70.517, less T 63.999, forward 66.82 + 0.3999 x 4.2 = 68.499.
     * (15,7) 6500 / 1000: 20200922 line 14982, duty 85.9375, T 6.516 - 0.295 = 6.221. KFLDRL has 70.48 and 79.92 % at 70
     *   and 80 %: 80 + 15 x 6.0175 / 15.08 = 85.986, less T 79.765, forward 70.48 + 0.9765 x 9.44 = 79.698.
     * At 2750 to 3000 rpm the logs held 250 to 350 hPa at under 7 % controller duty, less than T: 0, as the file has.
     */
    private val ME7_STOCK_CELLS = listOf(
        unlogged(9, 6, 9300),
        Cell(12, 7, 68.4993, 14600, 13700, 14796),
        Cell(15, 7, 79.6981, 18600, 15940, 17215),
        unlogged(12, 6, 11200)                    // 5000 rpm / 850 hPa
    )

    // The detected 5120 BINs halve the stored x units. The same physical log rows
    // meet the same breakpoints as the stock file, so they give the stock duty words.
    private val ME7_5120_CELLS = ME7_STOCK_CELLS + listOf(
        unlogged(7, 5, 6100),
        unlogged(9, 7, 12568),
    )

    private val ME7_KFLDRL =
        KfldrlRow(0x1D7AE, 7, listOf(0, 6160, 8352, 9952, 11300, 12280, 13156, 14044, 16000, 19000))

    private fun me7(label: String, bin: String, xWords: List<Int>, cells: List<Cell>) = Pair(
        label, EcuPlatform.ME7, ME7_PROFILE, ME7_XDF, "example/me7/bin/$bin", ME7_LOGS, 1488,
        0x1D65C, 0x12B26, xWords, 0.039063, 0x12AE2, ME7_RPM, cells, ME7_KFLDRL, boostRows = 1910
    )

    private fun full() = System.getProperty("mxt.sweep.scope") == "full"

    /** Quick scope: stock and the nyet 5120 tune. Full adds the 5120-MAP stock BIN. */
    val me7Pairs: List<Pair>
        get() = listOfNotNull(
            me7("551M stock", "8D0907551M-0002.bin", ME7_X_2550, ME7_STOCK_CELLS),
            me7("551M nyet 5120", "8D0907551M-002_5120-stock_map-nyet.bin", ME7_X_5120, ME7_5120_CELLS),
            if (full()) me7("551M stock MAP 5120", "8D0907551M-0002 (stock MAP 5120).bin", ME7_X_5120, ME7_5120_CELLS)
            else null
        )

    private const val MED17_DIR = "example/med17/404E/"
    private val MED17_RPM =
        listOf(1000, 1500, 1850, 2000, 2500, 3000, 3500, 3800, 4000, 4300, 4500, 5000, 5500, 6000, 6500, 7000)

    private val KFLDRL_404E_STOCK =
        KfldrlRow(0x4D7B8, 3, listOf(0, 6000, 8388, 8900, 9467, 10077, 11031, 14849, 19368, 20000))
    private val KFLDRL_404E_OTS =
        KfldrlRow(0x4D7B8, 3, listOf(0, 6000, 8000, 9000, 10000, 11000, 12000, 20000, 20000, 20000))

    private fun med17(
        label: String,
        bin: String,
        xWords: List<Int>,
        cells: List<Cell>,
        kfldrl: KfldrlRow = KFLDRL_404E_OTS,
        isFeedForward: Boolean = false
    ) = Pair(
        label, EcuPlatform.MED17, "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json",
        MED17_DIR + "404E_normal.xdf", MED17_DIR + bin,
        listOf("example/med17/logs/2023-05-19_21.31.12_log.csv", "example/med17/logs/2024-10-25_17.50.39_log.csv"),
        584, 0x4D3E2, 0x4EBBC, xWords, 0.0390625, 0x520F0, MED17_RPM, cells, kfldrl, isFeedForward
    )

    /*
     * 404E log rows (file line of the CSV; nmot_w, pvds_w - pu_w, ldtvm_w), all from
     * 2023-05-19_21.31.12, and tracking under both psrg_w and pvdg1_w:
     *   A line 381   3884 rpm  1581.7 hPa  40.135   (tvldste_w, one sample later: 53.490)
     *   B line 390   4019      1612.9      53.490   (52.080)
     *     line 3720  4106      1627.5      50.720   (and, under psrg_w, 3712  3937  1592.5)
     *   C line 399   4254      1637.8      52.080   (53.165)
     *     line 3729  4333      1640.6      49.835
     *   D line 407   4434      1632.3      53.165   (53.609)
     *     line 3739  4569      1644.3      51.305
     *
     * These rows are inside the tracking tolerance. A and E belong to moving requests and give no steady duty.
     * Row E tracks only under pvdg1_w: line 417, 4649.5 rpm, pvds_w 2666.17,
     * pu_w 1007.30 (setpoint 1658.9 hPa), ldtvm_w 53.610 (tvldste_w 56.279), pvdg1_w 2623.91
     * (42.3 below the setpoint), psrg_w 2598.44 (67.7 below, over the 50 hPa
     * limit). On the Stage 1..3 axes it is the only tracking row of 4500 rpm /
     * 1800 hPa; under psrg_w that cell has none and keeps its word 12600.
     */
    /** A cell the private 404E logs reach: [withLoggedDuties] works out what they ask of it while the test runs. */
    private fun reached(row: Int, col: Int, stockRaw: Int) = Cell(row, col, Double.NaN, stockRaw, -1, -1)

    private val STOCK_404E_CELLS = listOf(
        unlogged(7, 7, 17043),    // A, 3800 rpm / 1600 hPa, crossed the request
        reached(8, 7, 15105),     // B, 4000 / 1600
        reached(9, 7, 17058),     // C, 4300 / 1600
        unlogged(3, 3, 9304)      // 2000 / 600
    )
    private val STAGE1_CELLS = listOf(
        unlogged(7, 5, 10800),    // A, 3800 / 1500, crossed the request
        reached(8, 5, 10000),     // B, 4000 / 1500
        reached(9, 5, 10400),     // C, 4300 / 1500
        reached(10, 5, 10400),    // D, 4500 / 1500
        unlogged(10, 6, 12600),   // E, 4500 / 1800, crossed the request
        unlogged(3, 3, 9600)      // 2000 / 900
    )
    private val STAGE4_CELLS = listOf(
        unlogged(7, 2, 3000),     // A, 3800 / 1600, crossed the request
        reached(8, 2, 3000),      // B, 4000 / 1600
        reached(9, 2, 3000),      // C, 4300 / 1600
        unlogged(3, 3, 4000)      // 2000 / 1800
    )

    private val STOCK_404E_X = listOf(0, 2560, 10240, 15360, 20480, 25600, 33280, 40960)
    private val STAGE1_X = listOf(0, 7680, 15360, 23040, 30720, 38400, 46080, 53760)
    private val STAGE4_X = listOf(0, 35840, 40960, 46080, 51200, 56320, 61440, 65535)

    /**
     * Quick scope covers both boost control paths: Bosch PID (Stage 1, stock) and Feed-Forward
     * Pre-Control (Stage 4). Full adds every remaining 404E OTS BIN.
     */
    val med17Pairs: List<Pair>
        get() = buildList {
            add(med17("404E Stage 1", "ots/ots-stage-1.bin", STAGE1_X, STAGE1_CELLS))
            add(med17("404E stock", "MED17_1_62_STOCK.bin", STOCK_404E_X, STOCK_404E_CELLS, KFLDRL_404E_STOCK))
            if (full()) {
                for (tune in listOf("2", "2-850cc", "2-980cc", "2x-850cc", "2x-980cc", "3-alpha")) {
                    add(med17("404E Stage $tune", "ots/ots-stage-$tune.bin", STAGE1_X, STAGE1_CELLS))
                }
            }
            add(med17("404E Stage 4", "ots/ots-stage-4-alpha.bin", STAGE4_X, STAGE4_CELLS, isFeedForward = true))
        }

    /** [pair] with the duty and words of its [reached] cells, by [LogOracle] from the CSV text and the BIN's bytes: what the private logs hold is not written here. */
    fun withLoggedDuties(pair: Pair, file: (String) -> File): Pair {
        if (pair.cells.none { it.duty.isNaN() }) return pair
        val definition = file(pair.xdf); val bin = file(pair.bin)
        val xdf = RawXdf(definition); val image = bin.readBytes()
        fun table(address: Int) = xdf.tables.first { it.z.address == address }
        val proof = TuneProof(BinPair(pair.platform.name, pair.label, definition.path, bin.path), Tune.MORE, xdf)
        val duties = LogOracle(proof, pair.logs.map(file), 1.0, STEADY_TOLERANCE_HPA)
            .steadyDuties(table(pair.z), table(pair.kfldrl.z), image, image, throughKfldrl = false)
        fun word(duty: Double) = Math.round(minOf(duty, 100.0) / Z_FACTOR).toInt()
        return pair.copy(cells = pair.cells.map { cell ->
            if (!cell.duty.isNaN()) return@map cell
            val duty = checkNotNull(duties[cell.row to cell.col]) { "${pair.label}: the logs do not reach (${cell.row},${cell.col})" }
            Cell(cell.row, cell.col, duty, cell.stockRaw, word(duty), word(duty * 1.08))
        })
    }

    fun u16(bytes: ByteArray, at: Int): Int = (bytes[at].toInt() and 0xff) or ((bytes[at + 1].toInt() and 0xff) shl 8)

    fun cellAddress(pair: Pair, row: Int, col: Int): Int = pair.z + (row * COLS + col) * 2
}
