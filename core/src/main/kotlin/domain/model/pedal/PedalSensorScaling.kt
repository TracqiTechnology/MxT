package domain.model.pedal

import domain.model.CalibrationDefaults

/** One logged instant of the pedal sensor: the pedal value (wped_w, %) beside the first potentiometer (upwg1_w, V). */
data class PedalSample(val pedalPct: Double, val volts: Double)

/**
 * The pedal sensor's scaling: a straight line between the voltage at 0 % and at 100 % pedal (PED_NORM,
 * me7-raw.txt l.99693-99697). Both ends are calibration constants no definition here lists, so logs give them.
 */
data class PedalSensorScaling(val voltsAtZero: Double, val voltsAtFull: Double) {
    fun pedalAt(volts: Double): Double =
        ((volts - voltsAtZero) / (voltsAtFull - voltsAtZero) * 100.0).coerceIn(0.0, 100.0)

    companion object {
        /**
         * The line through the samples of [logs] taken while the pedal was steady and between its stops: the two
         * channels are not read at the same instant, so a moving pedal does not line them up. Null where the pedal
         * did not travel far enough to say what the line is.
         */
        fun fit(logs: List<List<PedalSample>>): PedalSensorScaling? {
            val around = CalibrationDefaults.PEDAL_STEADY_SAMPLES_EACH_SIDE
            val steady = logs.flatMap { log ->
                (around until log.size - around).mapNotNull { i ->
                    val sample = log[i]
                    var low = sample.pedalPct
                    var high = sample.pedalPct
                    for (j in i - around..i + around) {
                        low = minOf(low, log[j].pedalPct)
                        high = maxOf(high, log[j].pedalPct)
                    }
                    sample.takeIf {
                        high - low <= CalibrationDefaults.PEDAL_STEADY_RANGE_PCT &&
                            it.pedalPct > 1.0 && it.pedalPct < 99.0
                    }
                }
            }
            if (steady.size < CalibrationDefaults.PEDAL_FIT_MIN_SAMPLES) return null
            val travel = steady.maxOf { it.pedalPct } - steady.minOf { it.pedalPct }
            if (travel < CalibrationDefaults.PEDAL_FIT_MIN_TRAVEL_PCT) return null
            val meanPedal = steady.sumOf { it.pedalPct } / steady.size
            val meanVolts = steady.sumOf { it.volts } / steady.size
            val spread = steady.sumOf { (it.pedalPct - meanPedal) * (it.pedalPct - meanPedal) }
            val slope = steady.sumOf { (it.pedalPct - meanPedal) * (it.volts - meanVolts) } / spread
            if (!(slope > 0.0)) return null
            val zero = meanVolts - slope * meanPedal
            return PedalSensorScaling(zero, zero + 100.0 * slope)
        }
    }
}
