package domain.model.ldrpid

import domain.math.map.Map3d
import domain.model.simulator.plant.EcuCalibrationSnapshot

object BaseBoostMap {
    data class Proposal(val map: Map3d?, val refusal: String? = null)

    /** MED17 Funktionsrahmen lines 112600–112656, figure 582. */
    fun propose(
        kfdpvdpu: Map3d,
        factor: Map3d?,
        baseOverAmbientByRpm: Map<Double, Double>,
        loggedAmbient: ClosedFloatingPointRange<Double>
    ): Proposal {
        if (factor != null && factor.zAxis.any { row -> row.any { it != 1.0 } }) {
            return Proposal(null, "KLFKTAVV is not 1 in this file.")
        }
        if (baseOverAmbientByRpm.isEmpty()) return Proposal(null)
        val rpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(kfdpvdpu)
        val normalized = if (rpmOnX) Map3d.transpose(kfdpvdpu) else Map3d(kfdpvdpu)
        val pu = normalized.xAxis
        val lo = pu.filter { it <= loggedAmbient.start }.maxOrNull() ?: return Proposal(null)
        val hi = pu.filter { it >= loggedAmbient.endInclusive }.minOrNull() ?: return Proposal(null)
        for (row in normalized.yAxis.indices) {
            val value = interpolateSweepRpm(baseOverAmbientByRpm, normalized.yAxis[row]) ?: continue
            for (column in pu.indices) if (pu[column] in lo..hi) normalized.zAxis[row][column] = value
        }
        return Proposal(if (rpmOnX) Map3d.transpose(normalized) else normalized)
    }
}
