package domain.model.simulator.fuel

import domain.model.mlhfm.MlhfmCurve
import domain.model.simulator.coverage.SimulatorDefaults
import domain.model.simulator.plant.EcuCalibrationSnapshot

/** What one injector is asked for at an operating point; NaN where it is not modelled. */
data class Injection(
    /** Effective injection time (ms) before FKKVS and dead time. */
    val effectiveMs: Double = Double.NaN,
    /** Drive time (ms): the effective time corrected by FKKVS, plus TVUB. */
    val timeMs: Double = Double.NaN,
    /** [timeMs] over the 720° cycle (%). */
    val dutyPct: Double = Double.NaN
)

/**
 * Port injection as ME7's RKTI forms it: the effective time is relative fuel mass × KRKTE, FKKVS corrects it over engine
 * speed and that time, and the battery correction TVUB is added after it (me7-raw.txt:222655-222663, 257427, 257526).
 * MED17's port side is the same with KRKATEPFI and the port's share of the fuel (MED17.1.62 %RKTE 6.8.0).
 *
 * The fuel pressure correction over the injector (FRLFSDP) is taken as 1, and mixture adaptation is taken from the logs:
 * the trim the car measured on the base is the factor on the fuel mass.
 */
object PortInjection {

    /**
     * [loadPct] is the load the ECU measures, [share] the part of the fuel the port injectors carry. Not modelled without
     * KRKTE, or where the port injectors carry nothing.
     */
    fun at(
        calibration: EcuCalibrationSnapshot,
        krkteMsPerPct: Double?,
        rpm: Double,
        loadPct: Double,
        targetLambda: Double,
        trimFactor: Double,
        batteryVolts: Double,
        share: Double = 1.0,
        useFkkvs: Boolean = true
    ): Injection {
        if (krkteMsPerPct == null || krkteMsPerPct <= 0.0 || share <= 0.001 || targetLambda <= 0.0) return Injection()
        val effective = loadPct / targetLambda * trimFactor * share * krkteMsPerPct
        val fkkvs = (if (useFkkvs) fkkvsAt(calibration, rpm, effective) else null) ?: 1.0
        val time = effective * fkkvs + (calibration.tvubAt(batteryVolts) ?: SimulatorDefaults.TVUB_MS)
        return Injection(effective, time, dutyPct(time, rpm))
    }

    /**
     * FKKVS at [rpm] and [effectiveMs], the injection time before FKKVS and TVUB, which is the coordinate the ECU reads
     * it at. Null without the map.
     */
    fun fkkvsAt(calibration: EcuCalibrationSnapshot, rpm: Double, effectiveMs: Double): Double? =
        calibration.fkkvsAt(rpm, effectiveMs)

    /** One injection per 720° of crank, which takes 120000 / rpm ms. */
    fun dutyPct(timeMs: Double, rpm: Double): Double = timeMs * rpm / 1200.0
}

/** The MAF sensor's side of a run: the voltage it puts out, which is the car's hardware and so the base BIN's MLHFM. */
object MafSensor {

    /** The sensor's voltage (V) at [airflowKgH], or NaN without MLHFM. KFKHFM is the ECU's own correction of the reading. */
    fun voltage(base: EcuCalibrationSnapshot, rpm: Double, loadPct: Double, airflowKgH: Double): Double {
        val flow = nativeFlow(base, rpm, loadPct, airflowKgH) ?: return Double.NaN
        return base.mlhfmVoltageForFlow(flow) ?: Double.NaN
    }

    /** True where the air reads at or past the last point of MLHFM: the sensor's scale has run out. */
    fun atCeiling(base: EcuCalibrationSnapshot, rpm: Double, loadPct: Double, airflowKgH: Double): Boolean {
        val flow = nativeFlow(base, rpm, loadPct, airflowKgH) ?: return false
        return flow >= (maxFlow(base) ?: return false)
    }

    private fun maxFlow(base: EcuCalibrationSnapshot): Double? =
        base.mlhfm?.zAxis?.maxOfOrNull { row -> row.maxOrNull() ?: 0.0 }

    /** [airflowKgH] in MLHFM's own unit and offset, as the curve has to show it for the ECU to measure that air. */
    private fun nativeFlow(base: EcuCalibrationSnapshot, rpm: Double, loadPct: Double, airflowKgH: Double): Double? {
        val curve = base.mlhfm ?: return null
        // A curve that tops out at 500 or less is in g/s.
        val gramsPerSecond = (maxFlow(base) ?: return null) in 1.0..500.0
        val offset = MlhfmCurve.detectMlofsKgH(curve).let { if (gramsPerSecond) it / 3.6 else it }
        val measured = airflowKgH / (base.kfkhfmAt(rpm, loadPct) ?: 1.0)
        return (if (gramsPerSecond) measured / 3.6 else measured) + offset
    }
}
