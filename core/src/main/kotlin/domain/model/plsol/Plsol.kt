package domain.model.plsol

import domain.math.Point

/**
 * The requested manifold pressure over load: [points] are (rlsol %, hPa absolute).
 *
 * ME7 curves come from the public constructors ([pssol], which plsol equals under boost with the throttle open:
 * vpsspls_w is KFVPDKSD/E's and 1 there, #299); MED17 curves from [med17], which follows the MED17
 * Funktionsrahmen's psrs_w ([psrs]) and shares nothing of ME7's pirg, fpbrkds and vpsspls constants (#220).
 */
class Plsol private constructor(val points: Array<Point>) {

    /** ME7: 400 points, rlsol 0..399 %. */
    constructor(pu: Double, tans: Double, kfurl: Double) : this(
        Array(400) { i -> Point(i.toDouble(), pssol(pu, pu, tans, 96.0, kfurl, i.toDouble())) }
    )

    /** ME7: one point per entry of [load]. */
    constructor(pu: Double, tans: Double, kfurl: Double, load: List<Double>) : this(
        Array(load.size) { i -> Point(load[i], pssol(pu, pu, tans, 96.0, kfurl, load[i])) }
    )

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
         * @param kfurl Slope KFURL (%/hPa)
         * @param rlsol Target relative load (%)
         * @param kfprg Internal residual gas partial pressure (hPa) at 1013 hPa — from KFPRG or default 70.0
         * @param fpbrkds Combustion chamber pressure correction factor — from KFPBRK or default 1.016
         * @param ftbr Air temperature factor from the car's own KFFWTBR and FWFTBRTA
         *   ([domain.model.simulator.plant.EcuCalibrationSnapshot.ftbrAt]); null for the built-in curve
         */
        @Suppress("UNUSED_PARAMETER")
        fun plsol(
            pu: Double, ps: Double, tans: Double, tmot: Double, kfurl: Double, rlsol: Double,
            kfprg: Double = 70.0,
            fpbrkds: Double = 1.016,
            kffwtbr: Double = KFFWTBR,
            vpsspls: Double = VPSSPLS_THROTTLE_OPEN,
            ftbr: Double? = null
        ): Double {
            val fallback = if (pu.isFinite()) pu.coerceIn(0.0, 6000.0) else 0.0
            // Guard: if fupsrl is zero/near-zero or any input is non-finite, return safe baro
            val pssol = unclampedPssol(pu, tans, tmot, kfurl, rlsol, kfprg, fpbrkds, kffwtbr, ftbr) ?: return fallback
            // Clamp to physically reasonable range (0 to 6000 mBar ≈ 87 PSI abs)
            val safeVps = if (vpsspls.isFinite() && vpsspls > 0.01) vpsspls else VPSSPLS_THROTTLE_OPEN
            return (pssol / safeVps).coerceIn(0.0, 6000.0)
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
            kffwtbr: Double = KFFWTBR,
            ftbr: Double? = null
        ): Double {
            val fallback = if (pu.isFinite()) pu.coerceIn(0.0, 6000.0) else 0.0
            val pssol = unclampedPssol(pu, tans, tmot, kfurl, rlsol, kfprg, fpbrkds, kffwtbr, ftbr) ?: return fallback
            // Clamp to physically reasonable range (0 to 6000 mBar ≈ 87 PSI abs)
            return pssol.coerceIn(0.0, 6000.0)
        }

        /**
         * MED17 curve: [psrs] over rlsol 0..399 % (400 points), or over [load] when given.
         *
         * @param fupsrls fupsrls_w (the logged value; MED17 has no ME7 KFURL map or ftbr)
         * @param pbrints pbrints_w (hPa), the target residual-gas partial pressure
         */
        fun med17(fupsrls: Double, pbrints: Double, load: List<Double>? = null): Plsol {
            val loads = load ?: List(400) { it.toDouble() }
            return Plsol(Array(loads.size) { i -> Point(loads[i], psrs(loads[i], fupsrls, pbrints)) })
        }

        /**
         * MED17 manifold setpoint psrs_w (hPa absolute) for a target load rlsol, from the MED17 Funktionsrahmen
         * (me7-internal med17/Funktionsrahmen_MED17.1.62_audiR5TFSI_EA855EVOSPORT.txt):
         *  - l.181930-181948 (BGRLSOL, Bild PSRS): `psrs_w = rl2psrs(rlsol_w, rlrints_w, fupsrls_w, pbrints_w)`;
         *  - l.48038 (BGLWM): rlrints_w, the air share of the internal residual gas, is split by lambda and is 0 at
         *    lambda <= 1 (full load);
         *  - l.48352 (BGLWM, Sollwerte): pbrints_w, the target residual-gas partial pressure.
         *
         * So at full load psrs_w = rlsol_w / fupsrls_w + pbrints_w. fpbrkds, KFPRG and KFURL do not occur anywhere
         * in the MED17 FR, and the PSRS path has no fho scaling and no division by vpsspls_w: vpsspls_w is
         * the throttle ratio the LDR computes from vpsrsbas_w and psrs_w / pvds_w (l.113746), not a constant. The
         * boost controller's pvds_w = psrsk_w / vpsrsbas_w (LDRPLS, l.113566-113567) divides psrs_w (times the
         * runtime adaptation fkpsrs_w, l.113590) by a ratio of 0.95 .. 1.0 that is not known here, so the curve is
         * psrs_w, the quantity the logged psrg_w (manifold pressure) is compared with.
         *
         * @param fupsrls fupsrls_w (the logged value, already temperature corrected: BGLWM l.48508-48510)
         * @param pbrints pbrints_w (hPa); 0 when the log has none
         * @return hPa absolute clamped to 0..6000; 0 for a zero/near-zero [fupsrls], which can't be inverted
         */
        fun psrs(rlsol: Double, fupsrls: Double, pbrints: Double): Double {
            if (!rlsol.isFinite() || !fupsrls.isFinite() || !pbrints.isFinite() || fupsrls < 1e-6) return 0.0
            val res = rlsol / fupsrls + pbrints
            return if (res.isFinite()) res.coerceIn(0.0, 6000.0) else 0.0
        }

        /** (rlsol / fupsrl + pirg) / fpbrkds, or null when fupsrl is zero/near-zero or inputs are non-finite. */
        private fun unclampedPssol(
            pu: Double, tans: Double, tmot: Double, kfurl: Double, rlsol: Double,
            kfprg: Double, fpbrkds: Double, kffwtbr: Double = KFFWTBR, ftbr: Double? = null
        ): Double? {
            if (!pu.isFinite() || !tans.isFinite() || !tmot.isFinite() ||
                !kfurl.isFinite() || !rlsol.isFinite() || !kfprg.isFinite() || !fpbrkds.isFinite() || !kffwtbr.isFinite()
            ) return null
            val pirg = pu / 1013.0 * kfprg
            val evtmod = tans + (tmot - tans) * kffwtbr
            val tempDenom = evtmod + 273.0
            if (tempDenom <= 1e-6) return null
            val fwft = (tans + 673.425) / 731.334
            val fupsrl = kfurl * (ftbr ?: (273.0 / tempDenom * fwft))
            if (!fupsrl.isFinite() || fupsrl < 1e-6) return null
            val res = (rlsol / fupsrl + pirg) / maxOf(fpbrkds, 0.001)
            return if (res.isFinite()) res else null
        }

        private const val KFFWTBR = 0.02

        /**
         * vpsspls_w, the setpoint ratio across the throttle: KFVPDKSD/E, about 1 with the throttle open under boost,
         * where MxT converts between load and pressure. It is not a constant 1.016 (#299).
         */
        const val VPSSPLS_THROTTLE_OPEN = 1.0
    }
}
