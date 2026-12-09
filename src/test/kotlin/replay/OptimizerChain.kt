package replay

/**
 * The hand oracle of the Optimizer's Signal chain tab on the W9 inputs. Every number was derived
 * from the raw CSV columns with a throwaway script that shares nothing with MxT (it reads the
 * header row, keeps the rows with wdkba >= 80 whose required columns parse, and counts):
 *
 *   WOT row          wdkba >= 80, every column the Optimizer needs present and numeric
 *   Torque           applies at nmot >= 3500 (M rows); not OK: rlsol_w < 0.95 * 191   (LDRXN default 191 %)
 *   Boost            applies on every WOT row (both pressures are numbers);
 *                    ME7:   not OK: pssol_w - pvdks_w > 50 mbar
 *                    MED17: not OK: |pvds_w - pvdg1_w| > 30 mbar                 (psrg_w when the log has no pvdg1_w)
 *   % of M rows OK   100 * (M - not OK) / M, rounded to a whole number; never 100 while a row
 *                    fails, never 0 while one passes. A row a check does not apply to is neither OK nor failing.
 *   Headline         mean of rl_w over the WOT rows
 *
 * ── 551M, log_typical_20180722_131032 (778 WOT rows) + log_typical_20200922_105012 (710) ─────────
 *   1488 rows; log_typical_20190105_094614 has no pssol_w and adds none.
 *   Torque: 456 rows at nmot >= 3500 (of 1488); not OK 23 + 46 = 69 -> 387 / 456 = 84.87 %  -> 85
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
 *   Torque: 540 rows at nmot >= 3500; not OK 1 + 2 = 3              -> 537 / 540 = 99.44 %  -> 99
 *   Boost : 584 rows; not OK 118 + 199 = 317 (|pvds_w - pvdg1_w| > 30) -> 267 / 584 = 45.72 % -> 46
 *   mean rl_w 226.1270 -> "226.1"; rpm 2365 .. 7841
 *   mean pvds_w 2724.6055, mean pvdg1_w 2544.5929
 *   first row of 2023-05-19_21.31.12: nmot 2583, rlsol_w 234.28, pvds_w 2489.84, pvdg1_w 1158.28
 *
 * ── 404E, the 2023-05-19_21.31.12 log alone, its pvdg1_w column removed (208 WOT rows) ───────────
 *   Torque: 189 rows at nmot >= 3500; not OK 1                      -> 188 / 189 = 99.47 %  -> 99
 *   Boost : 208 rows; not OK 195 (psrg_w)                           -> 13 / 208 = 6.25 %    -> 6
 *   mean rl_w 220.8436 -> "220.8"; mean pvds_w 2619.7446, mean psrg_w 2475.2193
 *   first row: pvds_w 2489.84, psrg_w 1152.66
 *
 * ── 551M, PLSOL and VE (bounds, not per-row verdicts) ─────────────────────────────────────────
 *   The logs were recorded on the 5120 hPa BIN (my_8D0907551M-5120.ecu), so the chain sessions open
 *   8D0907551M-002_5120-stock_map-nyet.bin. Its XDF (8D0907551M-20190711.xdf) holds KFURL twice at
 *   0x1BDCA, 6 cam rows x 10 rpm columns, u16 LSB first: "..." scaled 0.000005 * X and "...2x value"
 *   scaled 0.000003 * X. With none named in the car's setup the cards read "Can't check: KFURL is defined
 *   twice in the definition file". The session names the "2x value" table (the BIN stores the words
 *   doubled, 43692 in the first cell, against 21846 in the stock 0002 BIN): the first cam row (2 deg)
 *   at the rpm by linear interpolation on the rpm axis (680 .. 6000), KFURL 0.1258 .. 0.1324 %/hPa.
 *   KFPRG is the 70 hPa scalar, intake air 20 C, coolant 96 C, ftbr = 273 / (20 + 76 * 0.02 + 273)
 *   * (20 + 673.425) / 731.334 = 0.8789. KFPBRK is not decoded; it multiplies the result by fpbrkds,
 *   bounded here to 1.0 .. 1.06 (the BIN's map is 1.0158 .. 1.036). Over all 1488 rows:
 *     VE    : rl_w / ((pvdks_w * 1.016 * fpbrkds - pus_w / 1013 * 70) * KFURL * ftbr) is more than
 *             3 % from 1 on every row for every fpbrkds in 1.0 .. 1.06                  -> 0 / 1488 -> 0
 *     PLSOL : |(rlsol_w / (KFURL * ftbr) + 70) / fpbrkds - pssol_w| is at least 138.4 mbar
 *             on every row for every fpbrkds in 1.0 .. 1.06 (limit 30)                 -> 0 / 1488 -> 0
 *             (#218: pssol_w is the manifold setpoint before vpsspls_w, so the model's pssol is not divided by
 *             1.016; with that divisor the bound was 149.2. Re-derived with a script over the logs and the
 *             XDF/BIN above, fpbrkds in steps of 0.001.)
 *   (With the other table, 0.000005 * X, the nearest row is 391.3 mbar off and no row passes VE either.)
 *   Before the KFURL lookup read the rpm on the cam axis it returned 0 on those rows (the cam rows above
 *   43 deg hold 0), the VE model gave no load, and the VE card had nothing to check.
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
        val vePlots: List<Plot> = emptyList()
    )

    private const val TOLERANCE_NOTE = "mbar"

    val ME7 = Expect(
        label = "551M",
        wotRows = 1488,
        headline = "Average load reached 121.8 % of the 191 % target",
        nodes = listOf("LDRXN", "rlsol", "pssol", "pvdks_w", "rl_w"),
        torquePercent = 85,
        torqueRows = 456,
        torqueFinding = "69 of 456 WOT rows at or above 3500 rpm have rlsol below 95 % of LDRXN (191 %).",
        boostPercent = 7,
        boostRows = 1488,
        firstLimit = "MAF Sensor: OK · 509 g/s peak",
        boostFinding = "1387 of 1488 WOT rows have pvdks_w more than 50 $TOLERANCE_NOTE below pssol_w.",
        torquePlots = listOf(
            Plot("LDRXN target", 2, 191.0, 1320.0 to 191.0),
            Plot("rlsol", 1488, 147.7358, 1880.0 to 73.7344)
        ),
        boostPlots = listOf(
            Plot("pssol_w (requested)", 1488, 1842.9052, 1880.0 to 980.234),
            Plot("pvdks_w (actual)", 1488, 1525.7937, 1880.0 to 899.531)
        ),
        vePlots = listOf(Plot("rl (logged)", 1488, null, 1880.0 to 60.0))
    )

    val MED17_PVDG1 = Expect(
        label = "404E",
        wotRows = 584,
        headline = "Average load reached 226.1 % of the 191 % target",
        nodes = listOf("LDRXN", "rlsol", "pvds_w", "pvdg1_w", "rl_w"),
        torquePercent = 99,
        torqueRows = 540,
        torqueFinding = "3 of 540 WOT rows at or above 3500 rpm have rlsol below 95 % of LDRXN (191 %).",
        boostPercent = 46,
        boostRows = 584,
        firstLimit = null,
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
        torqueRows = 189,
        torqueFinding = "1 of 189 WOT rows at or above 3500 rpm have rlsol below 95 % of LDRXN (191 %).",
        boostPercent = 6,
        boostRows = 208,
        firstLimit = null,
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
