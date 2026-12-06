package replay

/**
 * The hand oracle of the Optimizer's Signal chain tab on the W9 inputs. Every number was derived
 * from the raw CSV columns with a throwaway script that shares nothing with MxT (it reads the
 * header row, keeps the rows with wdkba >= 80 whose required columns parse, and counts):
 *
 *   WOT row          wdkba >= 80, every column the Optimizer needs present and numeric
 *   Torque not OK    nmot >= 3500 and rlsol_w < 0.95 * 191            (LDRXN default 191 %)
 *   Boost not OK     ME7:   pssol_w - pvdks_w > 50 mbar
 *                    MED17: |pvds_w - pvdg1_w| > 30 mbar              (psrg_w when the log has no pvdg1_w)
 *   % of rows OK     100 * (rows - not OK) / rows, rounded to a whole number; never 100 while a row
 *                    fails, never 0 while one passes
 *   Headline         mean of rl (ME7 logs that have it) or rl_w (MED17), over the WOT rows
 *
 * ── 551M, log_typical_20180722_131032 (778 WOT rows) + log_typical_20200922_105012 (710) ─────────
 *   1488 rows; log_typical_20190105_094614 has no pssol_w and adds none.
 *   Torque not OK 23 + 46 = 69   -> 1419 / 1488 = 95.36 %  -> 95
 *   Boost  not OK 762 + 625 = 1387 -> 101 / 1488 = 6.79 %  -> 7
 *   mean rl 112.5443 -> "112.5"; mean rl_w would be 121.76, which is not what the checks use
 *   rpm 1320 .. 6640; mean rlsol_w 147.7358, mean pssol_w 1842.9052, mean pvdks_w 1525.7937
 *   first row of 20180722: nmot 1880, rlsol_w 73.7344, pssol_w 980.234, pvdks_w 899.531
 *
 * ── 404E, 2023-05-19_21.31.12 (208 WOT rows) + 2024-10-25_17.50.39 (376) ─────────────────────────
 *   584 rows; both logs have pvdg1_w.
 *   Torque not OK 1 + 2 = 3        -> 581 / 584 = 99.49 %  -> 99
 *   Boost  not OK 118 + 199 = 317  -> 267 / 584 = 45.72 %  -> 46     (|pvds_w - pvdg1_w| > 30)
 *   mean rl_w 226.1270 -> "226.1"; rpm 2365 .. 7841
 *   mean pvds_w 2724.6055, mean pvdg1_w 2544.5929
 *   first row of 2023-05-19_21.31.12: nmot 2583, rlsol_w 234.28, pvds_w 2489.84, pvdg1_w 1158.28
 *
 * ── 404E, the 2023-05-19_21.31.12 log alone, its pvdg1_w column removed (208 WOT rows) ───────────
 *   Torque not OK 1                -> 207 / 208 = 99.52 % rounds to 100, shown 99 because a row fails
 *   Boost  not OK 195 (psrg_w)     -> 13 / 208 = 6.25 %    -> 6
 *   mean rl_w 220.8436 -> "220.8"; mean pvds_w 2619.7446, mean psrg_w 2475.2193
 *   first row: pvds_w 2489.84, psrg_w 1152.66
 *
 * Not hand-derived: the PLSOL and VE cards (ME7). Their per-row verdicts need Plsol.plsol and the
 * KFURL, KFPRG and KFPBRK maps decoded independently; they are asserted only for what follows from
 * the rows alone (the denominator).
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
        val torqueFinding: String,
        val boostPercent: Int,
        val boostFinding: String,
        val torquePlots: List<Plot>,
        val boostPlots: List<Plot>
    )

    private const val TOLERANCE_NOTE = "mbar"

    val ME7 = Expect(
        label = "551M",
        wotRows = 1488,
        headline = "Average load reached 112.5 % of the 191 % target",
        nodes = listOf("LDRXN", "rlsol", "pssol", "pvdks_w", "rl_w"),
        torquePercent = 95,
        torqueFinding = "69 of 1488 WOT rows at or above 3500 rpm have rlsol below 95 % of LDRXN (191 %).",
        boostPercent = 7,
        boostFinding = "1387 of 1488 WOT rows have pvdks_w more than 50 $TOLERANCE_NOTE below pssol_w.",
        torquePlots = listOf(
            Plot("LDRXN target", 2, 191.0, 1320.0 to 191.0),
            Plot("rlsol", 1488, 147.7358, 1880.0 to 73.7344)
        ),
        boostPlots = listOf(
            Plot("pssol_w (requested)", 1488, 1842.9052, 1880.0 to 980.234),
            Plot("pvdks_w (actual)", 1488, 1525.7937, 1880.0 to 899.531)
        )
    )

    val MED17_PVDG1 = Expect(
        label = "404E",
        wotRows = 584,
        headline = "Average load reached 226.1 % of the 191 % target",
        nodes = listOf("LDRXN", "rlsol", "pvds_w", "pvdg1_w", "rl_w"),
        torquePercent = 99,
        torqueFinding = "3 of 584 WOT rows at or above 3500 rpm have rlsol below 95 % of LDRXN (191 %).",
        boostPercent = 46,
        boostFinding = "317 of 584 WOT rows have pvdg1_w more than 30 $TOLERANCE_NOTE from pvds_w.",
        torquePlots = listOf(
            Plot("LDRXN target", 2, 191.0, 2365.0 to 191.0),
            Plot("rlsol", 584, null, 2583.0 to 234.28)
        ),
        boostPlots = listOf(
            Plot("pvds_w (requested)", 584, 2724.6055, 2583.0 to 2489.84),
            Plot("pvdg1_w (actual)", 584, 2544.5929, 2583.0 to 1158.28)
        )
    )

    val MED17_PSRG = Expect(
        label = "404E without pvdg1_w",
        wotRows = PVDG1_ROWS,
        headline = "Average load reached 220.8 % of the 191 % target",
        nodes = listOf("LDRXN", "rlsol", "pvds_w", "psrg_w", "rl_w"),
        torquePercent = 99,
        torqueFinding = "1 of 208 WOT rows at or above 3500 rpm have rlsol below 95 % of LDRXN (191 %).",
        boostPercent = 6,
        boostFinding = "195 of 208 WOT rows have psrg_w more than 30 $TOLERANCE_NOTE from pvds_w.",
        torquePlots = listOf(Plot("rlsol", 208, null, 2583.0 to 234.28)),
        boostPlots = listOf(
            Plot("pvds_w (requested)", 208, 2619.7446, 2583.0 to 2489.84),
            Plot("psrg_w (actual)", 208, 2475.2193, 2583.0 to 1152.66)
        )
    )

    private const val PVDG1_ROWS = 208

    /** The Motronic message, from the plan (B5). */
    const val MOTRONIC = "MxT has no Motronic optimizer chain yet (no MAP sensor; load in ms/rev)."
}
