package domain.model.rlsol

import domain.math.Point
import domain.model.plsol.Plsol

class Rlsol(pu: Double, tans: Double, kfurl: Double, pressure: List<Double>) {
    val points: Array<Point>

    init {
        points = Array(pressure.size) { Point(0.0, 0.0) }
        if (pressure.isNotEmpty()) {
            var ps = pressure[0]
            for (i in points.indices) {
                val x = pressure[i]
                val y = rlsol(pu, ps, tans, 96.0, kfurl, x)
                ps = x
                points[i] = Point(x, y)
            }
        }
    }

    companion object {
        /**
         * Relative load rl (%) at manifold pressure [plsol]: the inverse of [domain.model.plsol.Plsol.plsol],
         * from the ME7 Funktionsrahmen (me7-internal me7/me7-raw.txt l.54322, l.130334-130337, l.130343), without
         * external EGR (rfagr = 0, see Plsol):
         *
         *     rl = (plsol * vpsspls * fpbrkds - pirg) * fupsrl
         *
         * Linear in [plsol] and negative below pirg / (vpsspls * fpbrkds), as the FR relation is; not clamped.
         * [ps] is kept for the callers' signature and unused: only external EGR depends on it.
         *
         * @param pu Barometric pressure (mbar)
         * @param ps Previous manifold pressure estimate (mbar). Unused.
         * @param tans Intake air temperature (°C)
         * @param tmot Coolant temperature (°C)
         * @param kfurl VE slope constant (%/hPa)
         * @param plsol Manifold pressure setpoint (mbar)
         * @param kfprg Internal residual gas partial pressure (hPa) at 1013 hPa — from KFPRG or default 70.0
         * @param fpbrkds Combustion chamber pressure correction factor — from KFPBRK or default 1.016
         * @param ftbr Air temperature factor from the car's own KFFWTBR and FWFTBRTA; null for the built-in curve
         */
        @Suppress("UNUSED_PARAMETER")
        fun rlsol(
            pu: Double, ps: Double, tans: Double, tmot: Double, kfurl: Double, plsol: Double,
            kfprg: Double = 70.0,
            fpbrkds: Double = 1.016,
            kffwtbr: Double = 0.02,
            vpsspls: Double = Plsol.VPSSPLS_THROTTLE_OPEN,
            ftbr: Double? = null
        ): Double {
            val fho = pu / 1013.0
            val pirg = fho * kfprg

            val evtmod = tans + (tmot - tans) * kffwtbr
            val fwft = (tans + 673.425) / 731.334
            val denom = evtmod + 273.0
            if (!denom.isFinite() || denom <= 0.0) return Double.NaN
            val fupsrl = kfurl * (ftbr ?: (273.0 / denom * fwft))

            return (plsol * vpsspls * fpbrkds - pirg) * fupsrl
        }
    }
}
