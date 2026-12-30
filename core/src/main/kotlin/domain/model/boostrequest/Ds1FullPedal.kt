package domain.model.boostrequest

import domain.math.map.Map3d
import domain.model.pedal.otherAxis
import domain.model.simulator.plant.EcuCalibrationSnapshot
import kotlin.math.roundToInt

/**
 * The boost full pedal asks for on a stock MED17 file, whose boost limit only caps it. The torque asked for is the driver
 * map's at the top of the pedal over MDNORM, held to the torque limits; KFMIRL turns it into load and the load into
 * pressure. The gear is not known, so the one that asks most stands. The torque is read by [EcuCalibrationSnapshot].
 */
class Ds1FullPedal private constructor(private val file: EcuCalibrationSnapshot) {

    private val gears: List<Int> = file.kfmdrlmxnmot?.otherAxis()?.map { it.roundToInt() } ?: listOf(1)

    /** The engine speeds at which what it asks for can turn. */
    val rpm: List<Double> = listOfNotNull(file.fullPedalMap, file.kfmirl, file.kfmdrlmxnmot, file.klmdmxnmot)
        .flatMap(::speeds).distinct().sorted()

    /** Mbar absolute at [rpm]; null where the file or the logs' values leave it open. */
    fun mbarAt(rpm: Double, conditions: Ds1Conditions): Double? {
        val torque = gears.mapNotNull { file.med17MaxTorquePctAt(rpm, it) }.maxOrNull() ?: return null
        return file.kfmirlAt(rpm, torque)?.let(conditions::mbarFor)
    }

    private fun speeds(map: Map3d): List<Double> =
        (if ((map.xAxis.maxOrNull() ?: 0.0) > (map.yAxis.maxOrNull() ?: 0.0)) map.xAxis else map.yAxis).toList()

    companion object {
        /** Null where the file has no full-pedal map, MDNORM or KFMIRL: the request is then not known. */
        fun of(file: EcuCalibrationSnapshot): Ds1FullPedal? = Ds1FullPedal(file).takeIf {
            file.fullPedalMap != null && (file.mdnorm ?: 0.0) > 0.0 && file.kfmirl != null
        }
    }
}
