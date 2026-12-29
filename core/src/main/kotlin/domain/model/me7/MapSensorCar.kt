package domain.model.me7

import data.project.CarHardware
import data.project.MapSensorConstants
import data.project.MapSensorPoints
import kotlin.math.round

/*
 * What a car says about its ME7 MAP sensor, in three levels: the range, the two data sheet points, and the two
 * constants. A level typed over wins over the one above it; a change higher up resets what is below.
 */

/** The points of the sensor MxT knows for [rangeMbar] (mbar absolute), or null: no line is invented for another. */
fun mapSensorPointsForRange(rangeMbar: Double): MapSensorPoints? =
    MapSensorWizard.PRESETS.firstOrNull { it.maxPressureBar * 1000.0 == rangeMbar }?.points()

private fun MapSensorPreset.points() = MapSensorPoints(v1, p1Hpa, v2, p2Hpa)

/** The range of the sensor MxT knows with exactly these points, the unchanged stock file's included. */
fun knownMapSensorRange(points: MapSensorPoints): Double? =
    if (points == MapSensorWizard.STOCK_FILE_POINTS) 2500.0
    else MapSensorWizard.PRESETS.firstOrNull { it.points() == points }?.let { it.maxPressureBar * 1000.0 }

/** The range Setup and MAP Sensor show for this car: a known sensor's points say it, else what was saved, else P2. */
fun shownMapSensorRange(hardware: CarHardware): Double? {
    val points = hardware.mapSensor ?: return hardware.mapSensorRangeMbar
    return knownMapSensorRange(points) ?: hardware.mapSensorRangeMbar ?: round(points.p2Hpa)
}

/** A MAP sensor reads past the air around it: a smaller number is a range still being typed. */
const val LOWEST_MAP_SENSOR_RANGE_MBAR = 1000.0

/** A new range: typed points and constants go. */
fun CarHardware.withMapSensorRange(rangeMbar: Double?): CarHardware =
    if (rangeMbar != null && (rangeMbar == mapSensorRangeMbar || rangeMbar < LOWEST_MAP_SENSOR_RANGE_MBAR)) this
    else copy(mapSensorRangeMbar = rangeMbar, mapSensor = rangeMbar?.let(::mapSensorPointsForRange), mapSensorConstants = null)

/**
 * Typed points: typed constants go, and the range is saved with them. The range stays where it was set, on the car or
 * ([fileRange]) by the file's sensor, unless the points are a known sensor's. A range that only ever followed the
 * points keeps following them.
 */
fun CarHardware.withMapSensorPoints(points: MapSensorPoints, fileRange: Double? = null): CarHardware {
    val set = (mapSensorRangeMbar ?: fileRange)?.takeUnless { range ->
        mapSensor?.let { range == round(it.p2Hpa) && it != mapSensorPointsForRange(range) } == true
    }
    return copy(
        mapSensor = points,
        mapSensorConstants = null,
        mapSensorRangeMbar = knownMapSensorRange(points) ?: set ?: round(points.p2Hpa),
    )
}

/**
 * The `DSLGRAD` and `DSLOFS` the car asks for, as a BIN read as [hack5120] keeps them: each the typed one, else that
 * of its points, else null. MAP Sensor and its dot both read this.
 */
fun carMapSensorConstants(hardware: CarHardware, hack5120: Boolean): MapSensorConstants {
    val points = hardware.mapSensor?.let {
        MapSensorWizard.calculate(it.v1, it.p1Hpa, it.v2, it.p2Hpa, hack5120)
    }
    val typed = hardware.mapSensorConstants
    val scale = 1.0 / sensorUnitsPerEcuUnit(hack5120)
    return MapSensorConstants(
        typed?.dslgradHpaPerV?.times(scale) ?: points?.ecuDslgradHpaPerV,
        typed?.dslofsHpa?.times(scale) ?: points?.ecuDslofsHpa,
    )
}

/** A 5120 BIN keeps half of the sensor's own constants. */
fun sensorUnitsPerEcuUnit(hack5120: Boolean): Double = if (hack5120) 2.0 else 1.0
