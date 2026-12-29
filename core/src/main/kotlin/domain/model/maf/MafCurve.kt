package domain.model.maf

import domain.math.map.Map3d

/** MLHFM read between its voltages, as the ECU linearizes the sensor (ME7 FR me7-raw.txt:50169-50177). */
object MafCurve {
    /** The value of the column [curve] at [voltage]; the end values beyond its ends. */
    fun valueAt(curve: Map3d, voltage: Double): Double {
        val voltages = curve.yAxis
        val found = voltages.binarySearch(voltage)
        if (found >= 0) return curve.zAxis[found][0]
        val next = -found - 1
        if (next == 0) return curve.zAxis.first()[0]
        if (next == voltages.size) return curve.zAxis.last()[0]
        val low = curve.zAxis[next - 1][0]
        val share = (voltage - voltages[next - 1]) / (voltages[next] - voltages[next - 1])
        return low + share * (curve.zAxis[next][0] - low)
    }
}

/**
 * The airflow KFMLDMX is compared with is the reading less MLOFS (ME7 FR me7-raw.txt:51005). [mlofsInCurve] is how
 * much of MLOFS the curve's values still carry.
 */
fun mafAirflow(curve: Map3d, voltage: Double, mlofsInCurve: Double): Double =
    (MafCurve.valueAt(curve, voltage) - mlofsInCurve).coerceAtLeast(0.0)

/** Which axis of a map by load or throttle angle and rpm is the rpm one: the only one with engine speeds on it. */
internal fun rpmOnColumns(map: Map3d): Boolean = map.xAxis.max() > map.yAxis.max()
