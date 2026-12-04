package domain.model.kfmiop

import domain.math.RescaleAxis
import domain.math.map.Map3d
import domain.model.plsol.Plsol

data class Kfmiop(
    val outputKfmiop: Map3d,
    val inputBoost: Map3d,
    val outputBoost: Map3d,
    val maxMapSensorPressure: Double,
    val maxBoostPressure: Double
) {
    companion object {
        /** Ambient pressure used by KfmiopScreen's forward Rlsol.rlsol calls; the
         * reverse conversion below must run under the same conditions. */
        const val AMBIENT_PRESSURE_MBAR = 1030.0
        private const val TANS = 0.0
        private const val TMOT = 96.0
        private const val KFURL = 0.106

        /**
         * Invert the KFMIOP screen's pressure→load conversion
         * `Rlsol.rlsol(AMBIENT_PRESSURE_MBAR, p, TANS, TMOT, KFURL, p)` by
         * fixed-point iteration on plsol's manifold-pressure estimate `ps`, so a
         * pressure entered on the screen round-trips to the same pressure.
         */
        fun loadToPressure(load: Double): Double {
            var p = AMBIENT_PRESSURE_MBAR
            repeat(50) {
                val next = Plsol.plsol(AMBIENT_PRESSURE_MBAR, p, TANS, TMOT, KFURL, load)
                if (kotlin.math.abs(next - p) < 1e-9) return next
                p = next
            }
            return p
        }

        fun calculateKfmiop(baseKfmiop: Map3d, maxMapSensorLoad: Double, maxBoostPressureLoad: Double): Kfmiop? {
            val xAxis = baseKfmiop.xAxis
            val yAxis = baseKfmiop.yAxis
            val zAxis = baseKfmiop.zAxis

            if (xAxis.isEmpty() || yAxis.isEmpty() || zAxis.isEmpty() || zAxis[0].isEmpty()) {
                return null
            }

            val optimalLoad = Array(yAxis.size) { Array(xAxis.size) { 0.0 } }

            var maxTorque = 0.0
            for (i in optimalLoad.indices) {
                for (j in optimalLoad[i].indices) {
                    maxTorque = maxOf(zAxis[i][j], maxTorque)
                }
            }

            val topLoad = xAxis[xAxis.size - 1]
            val currentMaxLoad = (topLoad / maxTorque) * 100
            // The sensor limit is the load of 100 % torque; the pressure limit is where the load axis
            // ends, as a rescale writes them. An axis that ends at no load (blank flash) has none.
            val maxBoost = if (topLoad > 0.0) loadToPressure(topLoad) else Double.NaN

            val rescaledXAxis = RescaleAxis.rescaleAxis(xAxis, maxBoostPressureLoad)

            val kfmiop = Array(yAxis.size) { Array(xAxis.size) { 0.0 } }
            val inputBoost = Array(yAxis.size) { Array(xAxis.size) { 0.0 } }
            val outputBoost = Array(yAxis.size) { Array(xAxis.size) { 0.0 } }

            for (i in optimalLoad.indices) {
                for (j in optimalLoad[i].indices) {
                    val axisRatio = if (xAxis[j] == 0.0) 1.0 else rescaledXAxis[j] / xAxis[j]
                    kfmiop[i][j] = (currentMaxLoad / maxMapSensorLoad * zAxis[i][j]) * axisRatio
                    inputBoost[i][j] = (loadToPressure(zAxis[i][j] / 100 * currentMaxLoad) - 1013) * 0.0145038
                    outputBoost[i][j] = (loadToPressure(kfmiop[i][j] / 100 * maxMapSensorLoad) - 1013) * 0.0145038
                }
            }

            val outputKfmiopMap = Map3d(rescaledXAxis, yAxis, kfmiop)
            val inputBoostMap = Map3d(xAxis, yAxis, inputBoost)
            val outputBoostMap = Map3d(rescaledXAxis, yAxis, outputBoost)
            val maxMap = loadToPressure(currentMaxLoad)

            return Kfmiop(outputKfmiopMap, inputBoostMap, outputBoostMap, maxMap, maxBoost)
        }
    }
}
