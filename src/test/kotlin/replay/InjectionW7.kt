package replay

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import ui.components.ChartSeries
import ui.components.ChartSeriesKey
import java.io.File
import java.nio.file.Files
import kotlin.test.assertTrue

/**
 * W7 (KFZWOP, PLSOL, KRKTE, Dual Injection) on MED17 404E: the files, and every expected value with its
 * derivation. Nothing here calls MxT's parser, writer or math.
 *
 * `404E_normal.xdf`: `<BASEOFFSET offset="9961472" subtract="1">`, so file offset = mmedaddress - 0x980000;
 * every value is little endian. Bytes read with `xxd`. The OTS tunes differ from the stock BIN, but not at
 * any address used here (checked by [premise]).
 */
object InjectionW7 {

    const val XDF = "example/med17/404E/404E_normal.xdf"
    const val PROFILE = "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json"
    private const val STOCK = "example/med17/404E/MED17_1_62_STOCK.bin"
    private const val STAGE1 = "example/med17/404E/ots/ots-stage-1.bin"
    private const val STAGE2 = "example/med17/404E/ots/ots-stage-2-980cc.bin"

    class Pair404E(val label: String, val bin: String, private val quick: Boolean) {
        val inScope get() = quick || BinSweepPairs.full
        override fun toString() = label
    }

    /** Pull requests run the stock BIN and OTS Stage 1; the full scope adds Stage 2. */
    val pairs: List<Pair404E>
        get() = listOf(
            Pair404E("404E stock", STOCK, quick = true),
            Pair404E("404E OTS Stage 1", STAGE1, quick = true),
            Pair404E("404E OTS Stage 2 980cc", STAGE2, quick = false)
        ).filter { it.inScope }

    // ── bytes ─────────────────────────────────────────────────────────────

    fun u8(b: ByteArray, at: Int): Int = b[at].toInt() and 0xff
    fun u16(b: ByteArray, at: Int): Int = u8(b, at) or (u8(b, at + 1) shl 8)
    fun bytes(b: ByteArray, at: Int, count: Int): List<Int> = List(count) { u8(b, at + it) }

    // ── KRKATE (the two scalars) ──────────────────────────────────────────

    /**
     * KRKTE_PFI "Conv rel fuel mass rk to effective inj time te or intake man inj PFI" (XDF line 12655):
     * mmedaddress 0x9D16C2, u16, `X*0.000010416666666666666` (X/96000), ms/%.
     * `xxd -s 0x516c2 -l 2` = `66 59` = 22886 -> 22886/96000 = 0.2383958 ms/%.
     */
    const val KRKTE_PFI = 0x516C2

    /**
     * KRKTE_GDI "Conv rel fuel mass rk into effective inj time te" (XDF line 28615): 0x9D1A7A, u16, X/96000.
     * `xxd -s 0x51a7a -l 2` = `0f 0c` = 3087 -> 3087/96000 = 0.0321563 ms/%.
     */
    const val KRKTE_GDI = 0x51A7A

    val PFI_STOCK = listOf(0x66, 0x59)
    val GDI_STOCK = listOf(0x0f, 0x0c)

    /*
     * Anchor: the stock decode above, on screen and in bytes, on stock and tuned BINs.
     *
     * The independent side of that anchor, FR Formel 158 evaluated with the factory injectors' Qstat, is OPEN:
     * the FR names no Qstat for this software (it gives the formula, "Qstat (bei Kalibrierdruck z.B. 10 MPa)
     * des HDEV", FR .txt:1407668) and me7-internal has no EA855 injector part number or flow.
     * CIRCULAR — consistency figure only: solved backwards from the bytes, Qstat = 50.2624 x 0.496 / KRKATE
     * = 104.57 g/min (PFI) and 775.28 g/min (GDI). Neither is an expected value.
     *
     * KRKATE for entered injectors. MED17 FR (Funktionsrahmen_MED17.1.62_audiR5TFSI_EA855EVOSPORT.txt),
     * lines 1401251-1401266, verbatim:
     *     100[%] · Lst · N ormmk[min/ms] · 1.05 · Qstat[g/min]
     *     ...
     *     rho0Luft = 1.293 g/dmˆ3 Luftdichte (0 °C und 1013 hPa)
     *     Vhzyl [dmˆ3] Hubvolumen eines Zylinders in dmˆ3
     *     Qstat [g/min] Ventilkonstante bei n−Heptan
     *     1.05
     *
     *     Ventilkorrektur für Benzin
     * (numerator rho0Luft · Vhzyl; Normmk = 1/60000 min/ms; Lst = 14.7).
     *
     * Convention: 1.05·Qstat := entered cc/min × entered gasoline density.
     *
     * RS3: Vhzyl = 2.48 dm3 / 5 = 0.496; density 0.755 g/cc; Lst 14.7.
     *   220 cc/min: 1.293 x 0.496 / (100 x 14.7 x (1/60000) x 220 x 0.755) = 0.1575957 ms/% (15129.19 counts)
     *   440 cc/min: half, 0.0787979 ms/% (7564.60 counts)
     * The app prints rho0 as 1.2929 and Normmk as 1.6667e-5: x (1.2929/1.293) x ((1/60000)/1.6667e-5)
     * = 1 - 0.97e-4, i.e. 0.1575804 (15127.72) and 0.0787902 (7563.86). Hence the 0.02 % tolerance against
     * the FR value, and the literal words below: the writer rounds value x 96000 to the nearest count (#452;
     * 15128 = `18 3b`, 7564 = `8c 1d`).
     */
    const val FR_KRKATE_145 = 0.2391107
    const val FR_KRKATE_220 = 0.1575957
    const val FR_KRKATE_440 = 0.0787979
    const val FR_TOLERANCE = 0.0002
    val PFI_145 = listOf(0xa8, 0x59)
    val PFI_220 = listOf(0x18, 0x3b)
    val PFI_440 = listOf(0x8c, 0x1d)

    /*
     * Injector change at equal fuel pressure. MED17 FR Formel 158/162 (FR .txt:1401244, 1407666):
     * KRKATE = 50.2624 x Vhzyl / Qstat, so KRKATE is proportional to 1/Qstat and new = old x Qold/Qnew.
     *  PFI 220 -> 440 cc/min: 22886 x 1/2 = 11443 = `b3 2c`  (0.1191979 ms/%)
     *  PFI 440 -> 220 cc/min, on that: 11443 x 2 = 22886 = `66 59`  (from the stale stock value: 45772)
     *  PFI 220 -> 440 cc/min, on that: `b3 2c` again
     *  GDI 380 -> 570 cc/min: 3087 x 2/3 = 2058 = `0a 08`  (0.0214375 ms/%; shown with the XDF's factor
     *  0.000010416666666666666, a hair under 1/96000: 0.021437499999999998 -> "0.021437")
     */
    val PFI_HALVED = listOf(0xb3, 0x2c)
    val GDI_TWO_THIRDS = listOf(0x0a, 0x08)

    // ── KFZWOP ────────────────────────────────────────────────────────────

    /**
     * KFZWOP "Opt model ref ignition" (XDF line 44307): z 0x9DDCC0, 16 rpm rows x 12 load columns, signed 8 bit,
     * `X*0.75` deg KW. Load axis SRLOPUW (shared), 12 x u16 at 0x35260, x 0.0234375 %:
     * `xxd -s 0x35260 -l 24` = 0, 427, 853, 1280, 1707, 2560, 3413, 4267, 5547, 6827, 8107, 9387
     * (... 160.0078, 190.0078125, 220.0078125 %). rpm axis 16 x u16 at 0x3523E.
     */
    const val KFZWOP_Z = 0x5DCC0
    const val LOAD_AXIS = 0x35260
    const val RPM_AXIS = 0x3523E
    const val ROWS = 16
    const val COLS = 12
    val LOAD_RAW = listOf(0, 427, 853, 1280, 1707, 2560, 3413, 4267, 5547, 6827, 8107, 9387)
    const val LOAD_SCALE = 0.0234375

    /** Stock words of columns 9, 10 and 11, rows 0..15 (`xxd -s 0x5dcc0 -l 192 -c 12`). */
    val COL9 = listOf(18, 23, 26, 27, 27, 27, 27, 29, 31, 33, 34, 36, 39, 41, 44, 47)
    val COL10 = listOf(17, 22, 25, 26, 25, 24, 23, 24, 26, 28, 31, 34, 36, 39, 42, 45)
    val COL11 = listOf(16, 21, 24, 25, 23, 19, 17, 19, 22, 25, 28, 32, 34, 37, 40, 43)

    /*
     * Between two breakpoints a Bosch map reads linearly (MED17 FR .txt:928769 "zwischen den Stützstellen wird
     * durch lineare Interpolation errechnet"; .txt:1018626 names the exception, a map that is not interpolated).
     *
     * Edit 1: last load breakpoint 220.0078125 -> 205.0078125 % = raw 8747 = (8107 + 9387)/2, `2b 22` at
     * 0x35276. Column 11 becomes the mean of columns 10 and 11:
     *   r4 (25+23)/2 = 24, r6 (23+17)/2 = 20, r11 (34+32)/2 = 33, r15 (45+43)/2 = 44.
     * Edit 2, on that: breakpoint 10, 190.0078125 -> 175.0078125 % = raw 7467 = (6827 + 8107)/2, `2b 1d` at
     * 0x35274. Column 10 becomes the mean of columns 9 and 10:
     *   r4 (27+25)/2 = 26, r6 (27+23)/2 = 25, r11 (36+34)/2 = 35, r15 (47+45)/2 = 46.
     * Where the sum is odd the exact value lies between two words and only that is asserted.
     */
    const val EDIT1 = "205.0078125"
    const val EDIT2 = "175.0078125"
    val AXIS_WORD_11 = listOf(0x2b, 0x22)
    val AXIS_WORD_10 = listOf(0x2b, 0x1d)
    val EXACT1 = mapOf(4 to 24, 6 to 20, 11 to 33, 15 to 44)
    val EXACT2 = mapOf(4 to 26, 6 to 25, 11 to 35, 15 to 46)

    /**
     * One map that shares SRLOPUW, picked from the XDF by hand: "Opt ignition A2", z 0x9DDD80, same layout.
     * `xxd` at 0x5ddb0, 0x5ddc8 and 0x5de34: its rows 4, 6 and 15 hold KFZWOP's words, so the same means apply.
     */
    const val SHARER = "Opt ignition A2"
    const val SHARER_Z = 0x5DD80
    val SHARER_ROWS = listOf(4, 6, 15)

    /**
     * Every map on SRLOPUW in this XDF (x axis linked to 0x9D5260): two 16 x 12 x 16 bit maps at
     * 0x3BA12 and 0x3BB92, and sixteen 16 x 12 x 8 bit maps from 0x5D540 to 0x5E13F, KFZWOP among them.
     */
    val FAMILY16 = 0x3BA12 until 0x3BD12
    val FAMILY8 = 0x5D540 until 0x5E140

    /** Problems with a KFZWOP write that moved load breakpoint [col] ([before] -> [after]). */
    fun loadEditProblems(before: ByteArray, after: ByteArray, col: Int): List<String> {
        val axisAt = LOAD_AXIS + 2 * col
        return ReplayOracles.changedOffsets(before, after).filterNot { o ->
            o in axisAt..axisAt + 1 ||
                (o in FAMILY8 && (o - FAMILY8.first) % COLS == col) ||
                (o in FAMILY16 && ((o - FAMILY16.first) / 2) % COLS == col)
        }.map { "0x${it.toString(16)} changed outside load column $col of the SRLOPUW maps" }
    }

    /** A MapTable cell for a stored signed byte: `X*0.75`, at most two decimals. */
    fun degrees(raw: Int): String = AxisRescalerKfzwSession.table(raw * 0.75)

    // ── the BIN premise ───────────────────────────────────────────────────

    fun premise(b: ByteArray): List<String> = buildList {
        fun check(what: String, expected: Any, actual: Any) {
            if (expected != actual) add("$what: expected $expected, the BIN holds $actual")
        }
        check("KRKTE_PFI", PFI_STOCK, bytes(b, KRKTE_PFI, 2))
        check("KRKTE_GDI", GDI_STOCK, bytes(b, KRKTE_GDI, 2))
        check("KFZWOP load axis", LOAD_RAW, List(COLS) { u16(b, LOAD_AXIS + 2 * it) })
        for ((col, words) in listOf(9 to COL9, 10 to COL10, 11 to COL11)) {
            check("KFZWOP column $col", words, List(ROWS) { b[KFZWOP_Z + it * COLS + col].toInt() })
        }
        for (r in SHARER_ROWS) {
            check(
                "$SHARER row $r", listOf(COL9[r], COL10[r], COL11[r]),
                listOf(9, 10, 11).map { b[SHARER_Z + r * COLS + it].toInt() }
            )
        }
    }

    // ── PLSOL logs ────────────────────────────────────────────────────────

    /** Two Dyno Spectrum logs of an 8V0907404E (private test data). */
    val LOGS = listOf(
        "example/med17/logs/stock-moderate/2023-05-19_21.31.12_log.csv",
        "example/med17/logs/stock-moderate/2024-10-25_17.50.39_log.csv"
    )

    class WotRow(
        val load: Double, val manifoldHpa: Double, val baroHpa: Double, val fupsrl: Double, val tans: Double,
        val pbrints: Double
    )

    /**
     * The rows with throttle `wdkba` > 90 %, which is MxT's wide-open-throttle rule (not an FR one), read by
     * splitting the CSV lines: line 1 is the DS1 banner, line 2 names each column's signal in the last but one
     * bracket, e.g. `Pres atmo(pu_w)(hPa)`. These logs quote nothing.
     */
    fun wotRows(files: List<File>): List<WotRow> = files.flatMap { file ->
        val lines = file.readLines()
        val signals = lines[1].split(',').map { column ->
            Regex("\\(([^)]+)\\)").findAll(column).map { it.groupValues[1] }.toList().let { it.getOrNull(it.size - 2) }
        }
        fun column(name: String) = signals.indexOf(name).also { assertTrue(it >= 0, "${file.name} has no $name") }
        val throttle = column("wdkba")
        val wanted = listOf("rl_w", "psrg_w", "pu_w", "fupsrls_w", "tans", "pbrints_w").map(::column)
        lines.drop(2).mapNotNull { line ->
            val cells = line.split(',')
            if ((cells.getOrNull(throttle)?.toDoubleOrNull() ?: 0.0) <= 90.0) return@mapNotNull null
            val v = wanted.map { cells[it].toDouble() }
            WotRow(v[0], v[1], v[2], v[3], v[4], v[5])
        }
    }

    /*
     * Means of those rows (581 of them), worked with Python's csv module as well:
     *   pu_w 1002.3924 hPa -> "1002.4"; tans 30.1811 degC -> "30.2"; fupsrls_w 0.1045319 %/hPa -> "0.1045";
     *   pbrints_w 336.0673 hPa -> "336.1" (#220).
     */
    const val WOT_COUNT = 581
    const val MEAN_BARO = "1002.4"
    const val MEAN_TANS = "30.2"
    const val MEAN_FUPSRL = "0.1045"
    const val MEAN_PBRINTS = "336.1"

    /** 1 psi = 68.94757293 hPa. The app's rounded factor 0.0145038 is within 2e-6 of this (< 1e-4 psi here). */
    const val PSI_PER_HPA = 1.0 / 68.94757293
    const val PSI_TOLERANCE = 1e-4

    fun logDirectory(): File {
        val dir = Files.createTempDirectory("mxt-w7-logs").toFile().also { it.deleteOnExit() }
        for (path in LOGS) {
            val source = File(path)
            ReplayFixtures.require(source)
            source.copyTo(File(dir, source.name)).deleteOnExit()
        }
        return dir
    }

    // ── the screen ────────────────────────────────────────────────────────

    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.chartSeries(): List<ChartSeries> =
        onNode(SemanticsMatcher.keyIsDefined(ChartSeriesKey), useUnmergedTree = true)
            .fetchSemanticsNode().config[ChartSeriesKey]

    /**
     * Cuts the DS1 boost limit and what lifts it out of [definition], a copy of 404E's. Boost Request then draws boost
     * for the load against load, with the logged points, as on any file that defines no limit.
     */
    fun withoutBoostLimit(definition: File): File {
        val limits = Regex("<description>(KFVNTUXS|KFRLXTSRN|KFVVTVATU|PVDSRXABS)\\b")
        definition.writeText(
            Regex("<XDFTABLE.*?</XDFTABLE>", RegexOption.DOT_MATCHES_ALL)
                .replace(definition.readText(Charsets.ISO_8859_1)) { if (limits.containsMatchIn(it.value)) "" else it.value },
            Charsets.ISO_8859_1,
        )
        return definition
    }

    /** The series of MED17 Boost Request's chart of boost against load, drawn where the file has no boost limit. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.loadChartSeries(): List<ChartSeries> = onNode(
        SemanticsMatcher.keyIsDefined(ChartSeriesKey) and hasAnyAncestor(hasTestTag("plsol-load-chart")),
        useUnmergedTree = true,
    ).fetchSemanticsNode().config[ChartSeriesKey]

    /** The series of MED17 Boost Request's chart of the boost limit over engine speed; empty before it is drawn. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.limitChartSeries(): List<ChartSeries> = onAllNodes(
        SemanticsMatcher.keyIsDefined(ChartSeriesKey) and hasAnyAncestor(hasTestTag("plsol-limit-chart")),
        useUnmergedTree = true,
    ).fetchSemanticsNodes().flatMap { it.config[ChartSeriesKey] }

    /** The [index]th text field labelled [label], in screen order. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.field(label: String, index: Int): androidx.compose.ui.test.SemanticsNodeInteraction {
        val labeled = onAllNodes(hasSetTextAction() and hasText(label)).fetchSemanticsNodes()
        if (labeled.size > index) return onAllNodes(hasSetTextAction() and hasText(label))[index]
        return onAllNodes(hasSetTextAction() and androidx.compose.ui.test.hasContentDescription(label))[index]
    }

    /** The one text field that holds [value] (these screens' fields carry no tag; their values differ). */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.fieldHolding(value: String) = onNode(hasSetTextAction() and hasText(value))
}
