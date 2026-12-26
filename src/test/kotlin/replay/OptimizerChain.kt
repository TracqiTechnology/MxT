package replay

/**
 * The hand oracle of the Optimizer's Signal chain tab on the W9 inputs. Every number was derived
 * from the raw CSV columns with a throwaway script that shares nothing with MxT (it reads the
 * header row, keeps the rows with wdkba >= 80 whose required columns parse, and counts):
 *
 *   WOT row          wdkba >= 80, every column the Optimizer needs present and numeric
 *   Torque           applies at nmot >= 3500 (M rows); not OK: rlsol_w < 0.95 * the row's target
 *                    (ME7: the file's LDRXN at the row's rpm, 137.2185 % on average over the 1488 rows)
 *   Boost            applies on every WOT row (both pressures are numbers);
 *                    ME7:   not OK: pssol_w - pvdks_w > 50 mbar
 *                    MED17: not OK: |pvds_w - pvdg1_w| > 30 mbar                 (psrg_w when the log has no pvdg1_w)
 *   % of M rows OK   100 * (M - not OK) / M, rounded to a whole number; never 100 while a row
 *                    fails, never 0 while one passes. A row a check does not apply to is neither OK nor failing.
 *   Headline         mean of rl_w over the WOT rows
 *
 * ── 551M, log_typical_20180722_131032 (778 WOT rows) + log_typical_20200922_105012 (710) ─────────
 *   1488 rows; log_typical_20190105_094614 has no pssol_w and adds none.
 *   Torque: 456 rows at nmot >= 3500 (of 1488); not OK 6             -> 450 / 456 = 98.68 %  -> 99
 *   Boost : 1488 rows; not OK 762 + 625 = 1387                      -> 101 / 1488 = 6.79 %  -> 7
 *   mean rl_w 121.7568 -> "121.8"  (mean rl, which the other checks use, is 112.54)
 *   These logs carry both rl and rl_w, so the VE card's logged series and finding name rl, the column
 *   the simulator reads; the first row (1880 rpm) has rl 60 and rl_w 60.1875, so the series holds (1880, 60.0).
 *   rpm 1320 .. 6640; mean rlsol_w 147.7358, mean pssol_w 1842.9052, mean pvdks_w 1525.7937
 *   first row of 20180722: nmot 1880, rlsol_w 73.7344, pssol_w 980.234, pvdks_w 899.531
 *   max mshfm_w over the WOT rows 509.223 g/s -> "509 g/s peak"
 *
 * ── 404E, 2023-05-19_21.31.12 (208 WOT rows) + 2024-10-25_17.50.39 (376) ─────────────────────────
 *   584 rows; both logs have pvdg1_w.
 *   Torque and headline target: per tune, see MED17_STOCK, MED17_TUNED and MED17_STAGE4 below.
 *   Boost : 584 rows; not OK 118 + 199 = 317 (|pvds_w - pvdg1_w| > 30) -> 267 / 584 = 45.72 % -> 46
 *   mean rl_w 226.1270 -> "226.1"; rpm 2365 .. 7841
 *   mean pvds_w 2724.6055, mean pvdg1_w 2544.5929
 *   first row of 2023-05-19_21.31.12: nmot 2583, rlsol_w 234.28, pvds_w 2489.84, pvdg1_w 1158.28
 *
 * ── 404E, the 2023-05-19_21.31.12 log alone, its pvdg1_w column removed (208 WOT rows) ───────────
 *   Torque: see MED17_PSRG below.
 *   Boost : 208 rows; not OK 195 (psrg_w)                           -> 13 / 208 = 6.25 %    -> 6
 *   mean rl_w 220.8436 -> "220.8"; mean pvds_w 2619.7446, mean psrg_w 2475.2193
 *   first row: pvds_w 2489.84, psrg_w 1152.66
 *
 * ── 551M, PLSOL and VE ───────────────────────────────────────────────────────────────────────
 *   The logs were recorded on the 5120 hPa BIN (my_8D0907551M-5120.ecu), so the chain sessions open
 *   8D0907551M-002_5120-stock_map-nyet.bin. Its XDF (8D0907551M-20190711.xdf) holds KFURL twice at
 *   0x1BDCA, 6 cam rows x 10 rpm columns, u16 LSB first: Bosch's 0.3 / 65536, and "...2x value" for a
 *   5120 hPa sensor, which is half of that (the file rounds it to 0.000003). With none named in the car's
 *   setup the cards read "Can't check: KFURL is defined twice in the definition file". The session names the
 *   "2x value" table (the BIN stores the words doubled, 43692 in the first cell, against 21846 in the stock
 *   0002 BIN). From the BIN's words, linear between breakpoints and held at the ends:
 *     KFURL   first cam row (0x1BDCA) x 0.15 / 65536 over rpm (0x1BDB6, / 4): 0.0950 .. 0.1010 %/hPa
 *     KFPBRK  0x1BB4E / 32768 over load (0x1BB3A x 0.0234375) and rpm (0x1BB26 / 4): 1.0 .. 1.0234
 *     KFPRG   the 70 hPa scalar at 1013 hPa, x pus_w / 1013
 *     ftbr    273 / (tans + (96 - tans) * 0.02 + 273) * (tans + 673.425) / 731.334, tans from the log
 *   Over all 1488 rows:
 *     PLSOL : |(rlsol_w / (KFURL * ftbr) + KFPRG) / KFPBRK(rlsol_w) - pssol_w| > 30 mbar on 1060
 *             -> 428 / 1488 = 28.76 % -> 29     (#218: pssol_w is before vpsspls_w, so not divided by it)
 *     VE    : rl / ((pvdks_w * KFPBRK(load) - KFPRG) * KFURL * ftbr) is more than 3 % from 1 on 984,
 *             load being the same formula with 1.016 for KFPBRK
 *             -> 504 / 1488 = 33.87 % -> 34     (#299: no vpsspls_w either; these logs record it at 1.0001 to 1.0002)
 *   (With the other table no row passes either check.)
 */
object OptimizerChain {

    /** One link chart series the screen must draw: its [name], row count, mean y and one named point. */
    class Plot(val name: String, val points: Int, val meanY: Double?, val point: Pair<Double, Double>? = null)

    class Expect(
        val label: String,
        val wotRows: Int,
        val headline: String,
        val nodes: List<String>,
        val torquePercent: Int,
        val torqueRows: Int,
        val torqueFinding: String,
        val boostPercent: Int,
        val boostRows: Int,
        val boostFinding: String,
        val firstLimit: String?,
        val torquePlots: List<Plot>,
        val boostPlots: List<Plot>,
        /** The VE card's logged-load series: the simulator reads rl where the log has it, so it is named rl. */
        val vePlots: List<Plot> = emptyList(),
        /** % of the WOT rows that pass, and how many do not. */
        val plsolPercent: Int = 0,
        val plsolOff: Int = 0,
        val vePercent: Int = 0,
        val veOff: Int = 0,
        /** The rows the Torque card counts apart: they ask for less than another limit than torque's allows. */
        val torqueBesides: String? = null
    ) {
        val plsolCard get() = "$plsolPercent % of $wotRows rows OK"
        val plsolFinding get() = "$plsolOff of $wotRows WOT rows have a simulated pssol more than 30 mbar from the logged one."
        val veCard get() = "$vePercent % of $wotRows rows OK"
        val veFinding get() = "$veOff of $wotRows WOT rows have a logged rl more than 3 % off the VE model's load."
    }

    private const val TOLERANCE_NOTE = "mbar"

    val ME7 = Expect(
        label = "551M",
        wotRows = 1488,
        headline = "Average load reached 121.8 % of the 137.2 % target",
        nodes = listOf("LDRXN", "rlsol", "pssol", "pvdks_w", "rl_w"),
        torquePercent = 99,
        torqueRows = 456,
        torqueFinding = "6 of 456 WOT rows at or above 3500 rpm have rlsol below 95 % of LDRXN.",
        boostPercent = 7,
        boostRows = 1488,
        firstLimit = "MAF Sensor: OK · 509 g/s peak",
        boostFinding = "1387 of 1488 WOT rows have pvdks_w more than 50 $TOLERANCE_NOTE below pssol_w.",
        torquePlots = listOf(
            Plot("LDRXN target", 1488, 137.2185),
            Plot("rlsol", 1488, 147.7358, 1880.0 to 73.7344)
        ),
        boostPlots = listOf(
            Plot("pssol_w (requested)", 1488, 1842.9052, 1880.0 to 980.234),
            Plot("pvdks_w (actual)", 1488, 1525.7937, 1880.0 to 899.531)
        ),
        vePlots = listOf(Plot("rl (logged)", 1488, null, 1880.0 to 60.0)),
        plsolPercent = 29,
        plsolOff = 1060,
        vePercent = 34,
        veOff = 984
    )

    /**
     * MED17 judges torque against the map slot the logs ran (Gasoline 2 for both logs together, 376 of 584 rows):
     * per row the lower of KFRLXTSRN and the torque limit through KFMIRL, at the row's rpm, gear and intake
     * temperature. Below KFRLXTSRN alone a row is counted apart, not held back.
     */
    val MED17_STOCK = Expect(
        label = "404E stock",
        wotRows = 584,
        headline = "Average load reached 226.1 % of the 188.1 % target",
        nodes = listOf("Target", "rlsol", "pvds_w", "pvdg1_w", "rl_w"),
        torquePercent = 99,
        torqueRows = 540,
        torqueFinding = "3 of 540 WOT rows at or above 3500 rpm have rlsol below 95 % of the target load.",
        boostPercent = 46,
        boostRows = 584,
        firstLimit = null,
        boostFinding = "317 of 584 WOT rows have pvdg1_w more than 30 $TOLERANCE_NOTE from pvds_w.",
        torquePlots = listOf(
            Plot("Target load", 584, 188.1161, 2583.0 to 204.1769012240259),
            Plot("rlsol", 584, null, 2583.0 to 234.28)
        ),
        boostPlots = listOf(
            Plot("pvds_w (requested)", 584, 2724.6055, 2583.0 to 2489.84),
            Plot("pvdg1_w (actual)", 584, 2544.5929, 2583.0 to 1158.28)
        )
    )

    /** Stages 1 to 3: every row from 3500 rpm asks for less than KFRLXTSRN allows, so torque has no row to check. */
    val MED17_TUNED = Expect(
        label = "404E tuned",
        wotRows = 584,
        headline = "Average load reached 226.1 % of the 300 % target",
        nodes = MED17_STOCK.nodes,
        torquePercent = 0,
        torqueRows = 0,
        torqueFinding = "",
        torqueBesides = "540 of 540 WOT rows ask for less than KFRLXTSRN allows",
        boostPercent = 46,
        boostRows = 584,
        firstLimit = null,
        boostFinding = MED17_STOCK.boostFinding,
        torquePlots = emptyList(),
        boostPlots = MED17_STOCK.boostPlots
    )

    val MED17_STAGE4 = Expect(
        label = "404E Stage 4",
        wotRows = 584,
        headline = "Average load reached 226.1 % of the 400.0 % target",
        nodes = MED17_STOCK.nodes,
        torquePercent = 0,
        torqueRows = 0,
        torqueFinding = "",
        torqueBesides = MED17_TUNED.torqueBesides,
        boostPercent = 46,
        boostRows = 584,
        firstLimit = null,
        boostFinding = MED17_STOCK.boostFinding,
        torquePlots = emptyList(),
        boostPlots = MED17_STOCK.boostPlots
    )

    fun med17(pair: OptimizerW9.Pair) = when (pair.label) {
        "404E stock" -> MED17_STOCK
        "404E Stage 4" -> MED17_STAGE4
        else -> MED17_TUNED
    }

    /** The first log alone ran Ethanol 1: 208 rows, 189 of them from 3500 rpm, 10 below KFRLXTSRN alone. */
    val MED17_PSRG = Expect(
        label = "404E without pvdg1_w",
        wotRows = PVDG1_ROWS,
        headline = "Average load reached 220.8 % of the 213.3 % target",
        nodes = listOf("Target", "rlsol", "pvds_w", "psrg_w", "rl_w"),
        torquePercent = 100,
        torqueRows = 179,
        torqueFinding = "No other WOT row at or above 3500 rpm has rlsol below 95 % of the target load.",
        torqueBesides = "10 of 189 WOT rows ask for less than KFRLXTSRN allows",
        boostPercent = 6,
        boostRows = 208,
        firstLimit = null,
        boostFinding = "195 of 208 WOT rows have psrg_w more than 30 $TOLERANCE_NOTE from pvds_w.",
        torquePlots = listOf(
            Plot("Target load", 208, 213.2909, 2583.0 to 300.0),
            Plot("rlsol", 208, null, 2583.0 to 234.28)
        ),
        boostPlots = listOf(
            Plot("pvds_w (requested)", 208, 2619.7446, 2583.0 to 2489.84),
            Plot("psrg_w (actual)", 208, 2475.2193, 2583.0 to 1152.66)
        )
    )

    private const val PVDG1_ROWS = 208

    /** The Motronic message, from the plan (B5). */
    const val MOTRONIC = "MxT has no Motronic optimizer chain yet (no MAP sensor; load in ms/rev)."
}
