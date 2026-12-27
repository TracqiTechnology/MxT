package domain.model.ldrpid

import data.contract.Me7LogFileContract.Header
import domain.model.intaketemp.IntakeTempCalibrator

/**
 * Brings the logged boost to 20 °C before it is pooled into the duty-by-rpm table.
 *
 * The same duty makes more boost in cold air, which the ME7 Funktionsrahmen corrects in the integrator limit over
 * tans (LDRPID 25.10, APP 5.: "LDIATA : Korrekturbedarf als Funktion von tans festlegen", me7-raw.txt l.144474).
 * The size of the effect is the square root of the temperature ratio the FR uses for mass flow ("Wurzel tnorm/tans",
 * me7-raw.txt l.54883), as [IntakeTempCalibrator.turboResponse] has it for the Intake Temp page.
 *
 * Only boost over ambient is divided; ambient is added back, so an absolute reading stays absolute.
 */
object LdrpidTansCorrection {

    const val REFERENCE_C = 20.0

    data class Result(
        /** The log columns, boost brought to [REFERENCE_C] where [correctedTo20C]. */
        val values: Map<Header, List<Double>>,
        /** Full-throttle rows left out of the pooled table because they have no intake temperature. */
        val rowsWithoutTans: Int,
        val correctedTo20C: Boolean
    )

    /**
     * Rows without tans are pooled as they are only when no row has it. Once one does, they are left out (their
     * throttle angle is blanked, so no table counts them) and counted.
     */
    fun apply(
        values: Map<Header, List<Double>>,
        minThrottleAngle: Double = 80.0,
        pooledLogHasTans: Boolean = false
    ): Result {
        val tans = values[Header.INTAKE_TEMPERATURE_HEADER].orEmpty()
        val throttle = values[Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
        val boost = values[Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER].orEmpty()
        val baro = values[Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()
        fun temperature(row: Int): Double? = tans.getOrNull(row)?.takeIf { it.isFinite() && it > -273.15 }
        if (!pooledLogHasTans && tans.indices.none { temperature(it) != null }) return Result(values, 0, false)

        val correctedBoost = boost.toMutableList()
        val usedThrottle = throttle.toMutableList()
        var without = 0
        for (row in throttle.indices) {
            val temperature = temperature(row)
            if (temperature == null) {
                if (throttle[row] >= minThrottleAngle) without++
                usedThrottle[row] = Double.NaN
                continue
            }
            val absolute = boost.getOrNull(row) ?: continue
            val ambient = baro.getOrNull(row) ?: continue
            correctedBoost[row] =
                ambient + (absolute - ambient) / IntakeTempCalibrator.turboResponse(temperature, REFERENCE_C)
        }
        return Result(
            values + mapOf(
                Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to correctedBoost,
                Header.THROTTLE_PLATE_ANGLE_HEADER to usedThrottle
            ),
            without,
            true
        )
    }
}
