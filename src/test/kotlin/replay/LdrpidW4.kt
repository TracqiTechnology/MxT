package replay

import data.model.EcuPlatform

/**
 * Inputs and the hand oracle of the LDRPID real-app workflow (W4). The per-BIN literals are in
 * [LdrpidW4Literals], printed by `src/test/resources/ldrpid/derive_ldrpid_w4.py` from the raw CSV
 * rows, the XDF text and the BIN bytes; none comes from MxT's parser, writer or math.
 *
 * ── What the Funktionsrahmen fixes ──────────────────────────────────────────
 * MED17.1.62 EA855 EVO, LDRPID 5.3.0 (Funktionsrahmen_MED17.1.62_audiR5TFSI_EA855EVOSPORT.txt):
 *   :108830       "Regelabweichung lde die Differenz von pvds_w und pvd_w (Druck vor Drosselklappe)"
 *   :38861        BGPVD: pvd_w is the pressure before the throttle; DS1 logs it as pvdg1_w
 *   :108901-108910 APP 1.: KFLDRL is calibrated from "pvd_w=f(ldtvm)": a straight line through the
 *                 curve's 0 % and 95 % points, its pressure read at each KFLDRL duty breakpoint, and
 *                 the ldtvm that gives that pressure on the measured curve entered there.
 *   APP 5.        "KFLDIMX: mit den stationären Tastverhältniswerten beschreiben" (ME7 LDRPID APP,
 *                 me7-raw.txt :144472): with a linearized loop the stationary controller duty at
 *                 relative boost x is the line read backwards, TV_last * (x - L0) / (L_last - L0).
 * ME7 LDRPID: the same procedure on pvdkds_w = f(ldtvm) (me7-raw.txt :144430-144442).
 * Relative boost is pvd minus ambient (pus_w, pu_w); a WOT sample has wdkba >= 80 %.
 *
 * ── Rows that cannot be linearized ──────────────────────────────────────────
 * The logs are closed-loop pulls, not the FR's duty sweep, so in many RPM rows boost does not rise
 * with duty (404E, 5500 rpm: 45 % 1835 hPa, 95 % 1583 hPa). Such a row, and a row without data,
 * keeps the BIN's KFLDRL row; its KFLDIMX row is the BIN's row read at the new load axis.
 *
 * ── The tables (file offsets; u16, LSB first) ───────────────────────────────
 * 8D0907551M-20190711.xdf (BASEOFFSET 0):
 *   KFLDRL  z 0x1D7AE (16 x 10, 0.005 * X %), x 0x1D9BC (10, 0.005 * X %), y 0x12AE2 (16, 0.25 * X rpm)
 *   KFLDIMX z 0x1D65C (16 x 8, 0.005 * X %), x 0x12B26 (8, 0.039063 * X hPa), y 0x12AE2
 *   The nyet and (stock MAP 5120) BINs store the KFLDIMX x words for a 5120 hPa sensor; the
 *   20190711 XDF is the one with KFLDRL and KFLDIMX, so values here are in its units (the ECU reads
 *   those columns as twice that; see [OptimizerW9]).
 *   #173: this session reads and writes those 5120 pairs at KFLDIMX's own scale (125..500 hPa), the default the
 *   screen offers; [LdrpidKfldimxScaleReplayTest] has the tuner choose SPL08LDUW's scale (250..1000 hPa).
 * 404E_normal.xdf (BASEOFFSET 0x980000 subtracted):
 *   "KF to linearize boost pressure = fTV" z 0x4D7B8 (16 x 10), x 0x4EBD2 (10), y 0x520F0
 *   "LDR I controller limitation map"      z 0x4D3E2 (16 x 8),  x 0x4EBBC (8, 0.0390625 * X), y 0x520F0
 *
 * 404E KFLDIMX load axis: the XDF declares 8 points at 0x4EBBC, behind the ECU's own count word
 * 08 00 at 0x4EBBA; the eight words rise (stock 0 .. 1600 hPa). 0x4EBCC..0x4EBCF are the XDF's four
 * 8-bit "Supporting point .. for LDR adap char". The XDF's fault is elsewhere: its Launch Control
 * "Q0/Q1/Q2 x lde(hPa)" views at 0x9CEBB4 declare a 6 x 6 8-bit z that runs over this axis.
 */
object LdrpidW4 {

    /** A measured non-linear cell: the mean of its log rows, as the Boost Tables show it (psi). */
    class Measured(val row: Int, val col: Int, val shown: String)

    /** The outlier fix the tuner types into a measured non-linear cell. */
    class Edit(val row: Int, val col: Int, val text: String)

    /** One literal stored word. */
    class Word(val row: Int, val col: Int, val word: Int)

    /**
     * Exact half-count tie from rational interpolation of stored words: the exact value is
     * [low] + 1/2, so both [low] and [low] + 1 are equally near.
     */
    class HalfCount(val row: Int, val col: Int, val low: Int)

    fun row(words: String): List<Int> = words.split(" ").map(String::toInt)

    fun words(vararg rows: String): List<List<Int>> = rows.map(::row)

    /** What the derivation script says about one BIN with its platform's two logs. */
    class Literals(
        val label: String,
        val rpm: List<Int>,
        val tvWords: List<Int>,
        val stockDrl: List<List<Int>>,
        val stockImx: List<List<Int>>,
        val stockImxX: List<Int>,
        val measured: List<Measured>,
        /** Rows whose measured boost rises with duty, as loaded. */
        val computed: List<Int>,
        val notRising: List<Int>,
        val noData: List<Int>,
        val edits: List<Edit>,
        /** The smallest linear-boost row start the new load axis allows, or null when it is measured. */
        val lineStartBelowHpa: Int?,
        val newImxX: List<Int>,
        /** KFLDIMX words of the rows kept after the edit: the BIN's row at the new breakpoints. */
        val keptImx: Map<Int, List<Int>>,
        /** Kept-row cells whose exact rational value lies halfway between [HalfCount.low] and [HalfCount.low] + 1. */
        val keptImxHalves: List<HalfCount> = emptyList(),
        /** KFLDIMX words of the rows measured at both ends of the duty axis. */
        val literalImx: List<Word>
    ) {
        /** The rows computed once the edits are in. */
        val computedAfterEdit: List<Int> get() = (computed + edits.map { it.row }).distinct().sorted()

        /** Acceptable stored words for kept-row cell ([row], [col]): both neighbours on an exact half tie, else exact. */
        fun acceptedKeptImxWords(row: Int, col: Int): IntRange {
            val tie = keptImxHalves.find { it.row == row && it.col == col }
            return if (tie != null) tie.low..(tie.low + 1) else keptImx.getValue(row)[col].let { it..it }
        }
    }

    class Platform(
        val ecu: EcuPlatform,
        val loadButton: String,
        val xdf: String,
        val profile: String,
        val logs: List<String>,
        val drlZ: Int,
        val drlX: Int,
        val imxZ: Int,
        val imxX: Int,
        val rpmAxis: Int,
        val imxXFactor: Double
    )

    class Pair(val platform: Platform, val bin: String, val expected: Literals) {
        override fun toString() = expected.label
    }

    private val me7 = Platform(
        ecu = EcuPlatform.ME7,
        loadButton = "Load ME7 Logs",
        xdf = "example/me7/xdf/8D0907551M-20190711.xdf",
        profile = "/profiles/MBox.mxtprofile.json",
        logs = listOf(
            "example/me7/logs/me7/log_typical_20180722_131032.csv",
            "example/me7/logs/me7/log_typical_20200922_105012.csv"
        ),
        drlZ = 0x1D7AE, drlX = 0x1D9BC, imxZ = 0x1D65C, imxX = 0x12B26, rpmAxis = 0x12AE2,
        imxXFactor = 0.039063
    )

    private val med17 = Platform(
        ecu = EcuPlatform.MED17,
        loadButton = "Load DS1 Logs",
        xdf = "example/med17/404E/404E_normal.xdf",
        profile = "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json",
        logs = listOf(
            "example/med17/logs/2023-05-19_21.31.12_log.csv",
            "example/med17/logs/2024-10-25_17.50.39_log.csv"
        ),
        drlZ = 0x4D7B8, drlX = 0x4EBD2, imxZ = 0x4D3E2, imxX = 0x4EBBC, rpmAxis = 0x520F0,
        imxXFactor = 0.0390625
    )

    const val ROWS = 16
    const val DRL_COLS = 10
    const val IMX_COLS = 8

    /** % duty per stored count, KFLDRL and KFLDIMX z and the KFLDRL x axis. */
    const val DUTY_FACTOR = 0.005
    const val RPM_FACTOR = 0.25

    /** The Boost Tables are in psi; the KFLDIMX load axis in hPa. */
    const val HPA_PER_PSI = 68.9476

    const val CLEARED = "Load log data to generate maps."
    const val NOTHING_TO_WRITE = "no RPM row of these logs can be linearized. A row needs at least " +
        "2 duties, with boost rising from each to the next."
    const val NOT_RISING_NOTE = "Kept from the BIN, boost does not rise with duty in the logs (two rising duty cells needed)"
    const val NO_DATA_NOTE = "Kept from the BIN, no log data"

    private fun full() = System.getProperty("mxt.sweep.scope") == "full"

    private fun pair(platform: Platform, bin: String, label: String) =
        Pair(platform, bin, LdrpidW4Literals.all.single { it.label == label })

    /** Pull requests: the stock and the tuned BIN. Pushes to master add the rest. */
    fun me7Pairs(): List<Pair> = listOfNotNull(
        pair(me7, "example/me7/bin/8D0907551M-0002.bin", "551M stock"),
        pair(me7, "example/me7/bin/8D0907551M-002_5120-stock_map-nyet.bin", "551M nyet 5120"),
        if (full()) pair(me7, "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin", "551M stock MAP 5120") else null
    )

    /** One 551M BIN of the sweep by label, whatever the sweep scope (#173 opens the stock MAP 5120 BIN in every run). */
    fun me7Pair(bin: String, label: String): Pair = pair(me7, bin, label)

    fun med17Pairs(): List<Pair> = listOf(
        pair(med17, "example/med17/404E/MED17_1_62_STOCK.bin", "404E stock"),
        pair(med17, "example/med17/404E/ots/ots-stage-1.bin", "404E OTS stage-1")
    ) + if (!full()) emptyList() else listOf(
        "2-850cc", "2-980cc", "2", "2x-850cc", "2x-980cc", "3-alpha", "4-alpha"
    ).map { pair(med17, "example/med17/404E/ots/ots-stage-$it.bin", "404E OTS stage-$it") }
}
