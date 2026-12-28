package domain.model.pidgains

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.simulator.plant.EcuCalibrationSnapshot

/**
 * Gear and altitude multiplier maps applied by the boost controller (MED17 `F0/F1/F2`).
 *
 * Citations:
 * - MED17 `med17/Funktionsrahmen_MED17.1.62_audiR5TFSI_EA855EVOSPORT.txt` 108847-108849:
 *   `P = (KFLDRQ0 or LDRQ0ST) * KLLDRQ0GANG(gear) * KFLDRQ0H(fho, rpm)`
 *   `I = (KFLDRQ1 or LDRQ1ST) * KLLDRQ1GANG(gear) * KFLDRQ1H(fho, rpm)`
 *   `D = KFLDRQ2 * KLLDRQ2GANG(gear) * KFLDRQ2H(fho, rpm)`
 * - MED17 `med17/Funktionsrahmen_MED17.1.62_audiR5TFSI_EA855EVOSPORT.txt` 143148: `fho = ambient / 1013 hPa`
 */
data class GainFactorSpec(
    val pGear: String,
    val pAltitude: String,
    val iGear: String,
    val iAltitude: String,
    val dGear: String,
    val dAltitude: String
) {
    val allSymbols: List<String> get() = listOf(pGear, pAltitude, iGear, iAltitude, dGear, dAltitude)
}

object GainFactors {
    const val REF_AMBIENT_HPA = 1013.0

    /** One logged WOT operating point used to evaluate gear and altitude factors. */
    data class OperatingPoint(val rpm: Double, val gear: Double?, val ambientHpa: Double?)

    data class Resolved(
        val pGear: Map3d,
        val pAltitude: Map3d,
        val iGear: Map3d,
        val iAltitude: Map3d,
        val dGear: Map3d,
        val dAltitude: Map3d
    ) {
        fun f0(gear: Double, ambientHpa: Double, rpm: Double): Double? =
            product(pGear, pAltitude, gear, ambientHpa, rpm)

        fun f1(gear: Double, ambientHpa: Double, rpm: Double): Double? =
            product(iGear, iAltitude, gear, ambientHpa, rpm)

        fun f2(gear: Double, ambientHpa: Double, rpm: Double): Double? =
            product(dGear, dAltitude, gear, ambientHpa, rpm)

        private fun product(gearMap: Map3d, altMap: Map3d, gear: Double, ambientHpa: Double, rpm: Double): Double? {
            if (!gear.isFinite() || !ambientHpa.isFinite() || ambientHpa <= 0.0 || !rpm.isFinite()) return null
            val g = DynamicGains.interpolate1d(gearMap, gear)
            val fho = ambientHpa / REF_AMBIENT_HPA
            val alt = interpolateAltitude(altMap, fho, rpm)
            val p = g * alt
            return p.takeIf { it.isFinite() && it > 0.0 }
        }
    }

    sealed interface State {
        /** The ECU family has no gain factor maps (ME7, MED9): every factor is 1. */
        data object None : State
        data class Available(val factors: Resolved) : State
        data class Missing(val symbols: List<String>) : State
    }

    fun resolve(spec: GainFactorSpec?, tables: List<Pair<TableDefinition, Map3d>>): State {
        if (spec == null) return State.None
        fun find(symbol: String): Map3d? = tables.firstOrNull { (def, map) ->
            SteadyGainMaps.matchesSymbol(def, symbol) && map.zAxis.any { it.isNotEmpty() }
        }?.second

        val pG = find(spec.pGear)
        val pH = find(spec.pAltitude)
        val iG = find(spec.iGear)
        val iH = find(spec.iAltitude)
        val dG = find(spec.dGear)
        val dH = find(spec.dAltitude)
        val missing = buildList {
            if (pG == null) add(spec.pGear)
            if (pH == null) add(spec.pAltitude)
            if (iG == null) add(spec.iGear)
            if (iH == null) add(spec.iAltitude)
            if (dG == null) add(spec.dGear)
            if (dH == null) add(spec.dAltitude)
        }
        return if (missing.isEmpty()) {
            State.Available(Resolved(pG!!, pH!!, iG!!, iH!!, dG!!, dH!!))
        } else {
            State.Missing(missing)
        }
    }

    /**
     * Steady-state gains accounting for `F0` and `F1`.
     *
     * - `steadyP = 0.4 * criticalGain` (`F0` cancels).
     * - `steadyI = 0.5 * criticalGain * (F0 / F1) * sampleTimeSec / periodSec`.
     * - When a factor map is missing, gear/ambient is missing, or gear changes during the oscillation,
     *   returns `steadyI = null` so the caller restores `LDRQ1ST` to the base revision's value (never assumes 1).
     */
    fun steadyFromOscillation(
        criticalGain: Double,
        periodSec: Double,
        sampleTimeSec: Double,
        factorState: State,
        oscillationPoints: List<OperatingPoint> = emptyList()
    ): SteadyGains.Result? {
        if (!criticalGain.isFinite() || criticalGain <= 0.0) return null
        if (!periodSec.isFinite() || periodSec <= 0.0) return null
        if (!sampleTimeSec.isFinite() || sampleTimeSec <= 0.0) return null
        val steadyP = 0.4 * criticalGain
        val ratio: Double? = when (factorState) {
            State.None -> 1.0
            is State.Missing -> null
            is State.Available -> steadyRatio(factorState.factors, oscillationPoints)
        }
        val steadyI = ratio?.let { 0.5 * criticalGain * it * sampleTimeSec / periodSec }
            ?.takeIf { it.isFinite() && it >= 0.0 }
        return SteadyGains.Result(steadyP = steadyP, steadyI = steadyI)
    }

    private fun steadyRatio(factors: Resolved, points: List<OperatingPoint>): Double? {
        if (points.isEmpty()) return null
        val gears = points.map { it.gear ?: return null }
        if (gears.any { !it.isFinite() }) return null
        val gear = gears.first()
        // Gear change inside the oscillation invalidates F0/F1 lookup.
        if (gears.any { it != gear }) return null
        val ambients = points.map { it.ambientHpa ?: return null }
        if (ambients.any { !it.isFinite() || it <= 0.0 }) return null
        val rpms = points.map { it.rpm }
        if (rpms.any { !it.isFinite() }) return null
        val meanAmbient = ambients.average()
        val meanRpm = rpms.average()
        val f0 = factors.f0(gear, meanAmbient, meanRpm) ?: return null
        val f1 = factors.f1(gear, meanAmbient, meanRpm) ?: return null
        return (f0 / f1).takeIf { it.isFinite() && it > 0.0 }
    }

    /**
     * Worst-case (largest) `F0` at [rpm] across [points].
     * Returns null when factors are missing or any required log point lacks gear/ambient.
     */
    fun maxF0(factorState: State, points: List<OperatingPoint>, rpm: Double): Double? {
        return when (factorState) {
            State.None -> 1.0
            is State.Missing -> null
            is State.Available -> {
                if (points.isEmpty()) return null
                var best = Double.NEGATIVE_INFINITY
                for (pt in points) {
                    val gear = pt.gear ?: return null
                    val ambient = pt.ambientHpa ?: return null
                    val f0 = factorState.factors.f0(gear, ambient, rpm) ?: return null
                    if (f0 > best) best = f0
                }
                best.takeIf { it.isFinite() && it > 0.0 }
            }
        }
    }

    /**
     * Worst-case (smallest) `F0 / F2` at [rpm] across [points].
     * Returns null when factors are missing or any required log point lacks gear/ambient.
     */
    fun minF0OverF2(factorState: State, points: List<OperatingPoint>, rpm: Double): Double? {
        return when (factorState) {
            State.None -> 1.0
            is State.Missing -> null
            is State.Available -> {
                if (points.isEmpty()) return null
                var best = Double.POSITIVE_INFINITY
                for (pt in points) {
                    val gear = pt.gear ?: return null
                    val ambient = pt.ambientHpa ?: return null
                    val f0 = factorState.factors.f0(gear, ambient, rpm) ?: return null
                    val f2 = factorState.factors.f2(gear, ambient, rpm) ?: return null
                    val ratio = f0 / f2
                    if (!ratio.isFinite() || ratio <= 0.0) return null
                    if (ratio < best) best = ratio
                }
                best.takeIf { it.isFinite() && it > 0.0 }
            }
        }
    }

    /**
     * True when dynamic FR calculation can apply given [factorState] and full-load [points].
     * On families with factors, every point must carry finite gear and positive ambient pressure.
     */
    fun canApplyDynamicFr(factorState: State, points: List<OperatingPoint>): Boolean {
        return when (factorState) {
            State.None -> true
            is State.Missing -> false
            is State.Available -> points.isNotEmpty() && points.all {
                val g = it.gear
                val a = it.ambientHpa
                g != null && g.isFinite() && a != null && a.isFinite() && a > 0.0 && it.rpm.isFinite()
            }
        }
    }

    private fun interpolateAltitude(map: Map3d, fho: Double, rpm: Double): Double {
        if (map.xAxis.size <= 1 && map.yAxis.size <= 1) {
            return map.zAxis.firstOrNull()?.firstOrNull() ?: 1.0
        }
        val rpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(map)
        return DynamicGains.interpolate2d(
            map = map,
            rpm = rpm,
            deviationHpa = fho,
            deviationHpaPerUnit = 1.0,
            rpmOnXAxis = rpmOnX
        )
    }
}
