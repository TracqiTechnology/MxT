package domain.model.ldrpid

import domain.math.map.Map3d
import domain.model.simulator.plant.EcuCalibrationSnapshot

object FallbackDuty {
    /** MED17 Funktionsrahmen lines 111515–111519. The target is 85 % of absolute requested pressure. */
    fun propose(kftvldrew: Map3d, measuredAbs: Map3d, counts: Array<IntArray>): Map3d {
        val rpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(kftvldrew)
        val normalized = if (rpmOnX) Map3d.transpose(kftvldrew) else Map3d(kftvldrew)
        val measuredRows = measuredAbs.yAxis.indices.associate { row ->
            measuredAbs.yAxis[row] to measuredAbs.xAxis.indices.mapNotNull { column ->
                val absolute = measuredAbs.zAxis[row][column]
                if (counts[row][column] > 0 && absolute.isFinite()) measuredAbs.xAxis[column] to absolute else null
            }.sortedBy { it.first }
        }
        for (column in normalized.xAxis.indices) {
            val target = normalized.xAxis[column] * 0.85
            val solved = measuredRows.filterValues { it.isNotEmpty() }.mapValues { (_, points) -> dutyAt(points, target) }
            for (row in normalized.yAxis.indices) {
                val rpm = normalized.yAxis[row]
                val duty = if (rpm in solved) solved[rpm] else {
                    val lo = solved.keys.filter { it < rpm }.maxOrNull() ?: continue
                    val hi = solved.keys.filter { it > rpm }.minOrNull() ?: continue
                    val lowDuty = solved[lo] ?: continue
                    val highDuty = solved[hi] ?: continue
                    lowDuty + (highDuty - lowDuty) * (rpm - lo) / (hi - lo)
                } ?: continue
                normalized.zAxis[row][column] = duty.coerceIn(1.2, 98.8)
            }
        }
        return if (rpmOnX) Map3d.transpose(normalized) else normalized
    }

    private fun dutyAt(points: List<Pair<Double, Double>>, target: Double): Double? {
        val (baseDuty, baseBoost) = points.firstOrNull() ?: return null
        if (baseDuty == 0.0 && target <= baseBoost) return 1.2
        points.firstOrNull { it.second == target }?.let { return it.first }
        val (lower, upper) = points.zipWithNext().firstOrNull { (a, b) ->
            a.second < target && target < b.second
        } ?: return null
        return lower.first + (upper.first - lower.first) * (target - lower.second) / (upper.second - lower.second)
    }
}
