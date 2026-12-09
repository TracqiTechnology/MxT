package domain.model.plsol

import domain.math.Point

class Plsol {
    val points: Array<Point>

    /**
     * @param fupsrlIsFinal [kfurl] already is the fupsrl_w the ECU computes (MED17 logs fupsrls_w; its function
     *   applies only the fresh-gas temperature, BGLWM in the MED17 Funktionsrahmen), so the ME7 ftbr is not applied.
     */
    constructor(pu: Double, tans: Double, kfurl: Double, fupsrlIsFinal: Boolean = false) {
        points = Array(400) { i ->
            val x = i.toDouble()
            Point(x, plsol(pu, pu, tans, 96.0, kfurl, x, fupsrlIsFinal = fupsrlIsFinal))
        }
    }

    constructor(pu: Double, tans: Double, kfurl: Double, load: List<Double>, fupsrlIsFinal: Boolean = false) {
        points = Array(load.size) { i ->
            Point(load[i], plsol(pu, pu, tans, 96.0, kfurl, load[i], fupsrlIsFinal = fupsrlIsFinal))
        }
    }

    companion object {
        /**
         * Target manifold pressure plsol (hPa absolute) for a target load rlsol, from the ME7 Funktionsrahmen
         * (me7-internal me7/me7-raw.txt):
         *  - l.54322: rl and ps are linearly related, offset KFPIRG (pirg_w, corrected by fho_w), slope KFPSURL
         *    (fupsrl_w, corrected by ftbr);
         *  - l.54329-54330: rfagr_w = psagr_w / ps_w, where psagr_w is the EXTERNAL EGR partial pressure (l.54305);
         *  - l.130334-130337: pssol_w from (rlsol + rfagr) / fupsrl_w, "durch Korrektur mit dem internen
         *    AGR-Partialdruck pirg_w";
         *  - l.130343: plsol = pssol / vpsspls_w.
         *
         * No platform MxT supports has external EGR (SY_AGR 0 in the ME7 1.8T, MED9 2.0 TFSI and MED17 RS3 A2Ls; the
         * 8D0907551M DAMOS has no psagr), so psagr = rfagr = 0 and
         *
         *     plsol = (rlsol / fupsrl + pirg) / fpbrkds / vpsspls
         *
         * [ps] is kept so the many callers keep their signature, but without external EGR the result does not
         * depend on it.
         *
         * @param pu Barometric pressure (mbar)
         * @param ps Manifold pressure estimate (mbar). Unused: only external EGR (rfagr = psagr / ps) depends on it.
         * @param tans Intake air temperature (°C)
         * @param tmot Coolant temperature (°C)
         * @param kfurl Slope KFURL (%/hPa), or fupsrl_w itself when [fupsrlIsFinal]
         * @param rlsol Target relative load (%)
         * @param kfprg Internal residual gas partial pressure (hPa) at 1013 hPa — from KFPRG or default 70.0
         * @param fpbrkds Combustion chamber pressure correction factor — from KFPBRK or default 1.016
         * @param fupsrlIsFinal [kfurl] is fupsrl_w as the ECU computes it, so ftbr is not applied (MED17)
         */
        @Suppress("UNUSED_PARAMETER")
        fun plsol(
            pu: Double, ps: Double, tans: Double, tmot: Double, kfurl: Double, rlsol: Double,
            kfprg: Double = 70.0,
            fpbrkds: Double = 1.016,
            fupsrlIsFinal: Boolean = false
        ): Double {
            // Guard: if fupsrl is zero/near-zero, the VE model can't invert — return baro
            val pssol = unclampedPssol(pu, tans, tmot, kfurl, rlsol, kfprg, fpbrkds, fupsrlIsFinal) ?: return pu
            // Clamp to physically reasonable range (0 to 6000 mBar ≈ 87 PSI abs)
            return (pssol / VPSSPLS).coerceIn(0.0, 6000.0)
        }

        /**
         * Manifold setpoint pssol (hPa absolute) BRLPSSOL computes from rlsol (me7-raw.txt l.130334-130337), the
         * quantity ME7Logger logs as pssol_w ("Sollsaugrohrdruck"), before the division by vpsspls_w that gives
         * plsol (l.130343):
         *
         *     pssol = (rlsol / fupsrl + pirg) / fpbrkds
         *
         * Compare this, not [plsol], with the logged pssol_w (#218). Parameters as in [plsol].
         */
        @Suppress("UNUSED_PARAMETER")
        fun pssol(
            pu: Double, ps: Double, tans: Double, tmot: Double, kfurl: Double, rlsol: Double,
            kfprg: Double = 70.0,
            fpbrkds: Double = 1.016,
            fupsrlIsFinal: Boolean = false
        ): Double {
            val pssol = unclampedPssol(pu, tans, tmot, kfurl, rlsol, kfprg, fpbrkds, fupsrlIsFinal) ?: return pu
            // Clamp to physically reasonable range (0 to 6000 mBar ≈ 87 PSI abs)
            return pssol.coerceIn(0.0, 6000.0)
        }

        /** (rlsol / fupsrl + pirg) / fpbrkds, or null when fupsrl is zero/near-zero (the VE model can't invert). */
        private fun unclampedPssol(
            pu: Double, tans: Double, tmot: Double, kfurl: Double, rlsol: Double,
            kfprg: Double, fpbrkds: Double, fupsrlIsFinal: Boolean
        ): Double? {
            val pirg = pu / 1013.0 * kfprg
            val fupsrl = if (fupsrlIsFinal) kfurl else {
                val evtmod = tans + (tmot - tans) * KFFWTBR
                val fwft = (tans + 673.425) / 731.334
                kfurl * (273.0 / (evtmod + 273.0) * fwft)
            }
            if (fupsrl < 1e-6) return null
            return (rlsol / fupsrl + pirg) / maxOf(fpbrkds, 0.001)
        }

        private const val KFFWTBR = 0.02
        private const val VPSSPLS = 1.016
    }
}
