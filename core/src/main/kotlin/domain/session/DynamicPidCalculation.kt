package domain.session

import data.contract.Me7LogFileContract.Header
import data.parser.bin.EquationEvaluator
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.ldrpid.BoostTracking
import domain.model.ldrpid.FixedDutyMeasurements
import domain.model.me7.Hack5120Mode
import domain.model.optimizer.PidGainOptimizer
import domain.model.pidgains.DynamicGains
import domain.model.pidgains.GainFactors
import domain.model.pidgains.SteadyGainMaps
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ecu.api.EcuMapCatalog
import java.util.Locale
import kotlin.math.abs

/** How a dynamic gain row's suggestion was computed. */
enum class PidGainMethod { FR_SWEEP, OPTIMIZER, FILE_ONLY }

/** Boost sweep pressures in hPa, used for the factory dynamic gain calculation. */
data class PidSweepInputs(
    val baseOverAmbientHpa: Map<Double, Double>,
    val fullLoadOverAmbientHpa: Map<Double, Double>,
    val hasBaselineRun: Boolean,
    val pressureHpaPerUnit: Double = 1.0
)

/** A suggestion the tuner typed back to the file's values and then wrote past, so it is not offered again. */
data class PidDeclinedSuggestion(val method: PidGainMethod, val suggestion: Map3d)

data class DynamicPidInputs(
    val entries: List<PidGainEntry>,
    val normalizedPidMaps: Map<String, EcuMapCatalog.NormalizedPidMap>,
    val dynamicToReal: Map<String, Double>,
    val optimization: PidGainOptimizer.PidOptimizationResult?,
    val sweepInputs: PidSweepInputs?,
    val factorState: GainFactors.State,
    val edited: Map<String, Map3d>,
    val declined: Map<String, PidDeclinedSuggestion>,
    val holdsOscillationRun: Boolean,
    val lastSuggested: Map<String, PidDeclinedSuggestion>,
)

data class DynamicPidResult(
    val dynamicSuggestions: Map<String, Map3d>,
    val dynamicMethods: Map<String, PidGainMethod>,
    val edited: Map<String, Map3d>,
    val declined: Map<String, PidDeclinedSuggestion>,
    val lastSuggested: Map<String, PidDeclinedSuggestion>,
)

fun calculateDynamicPid(
    state: DynamicPidInputs,
    operatingPoints: List<GainFactors.OperatingPoint>,
    storedValue: (AxisDefinition, Double) -> Double,
): DynamicPidResult {
    fun stored(entry: PidGainEntry, map: Map3d): Map3d = storedPidGain(entry, map, storedValue)
    fun floored(entry: PidGainEntry, map: Map3d): Map3d = flooredPidGain(entry, map, storedValue)
    fun is2d(map: Map3d): Boolean = map.xAxis.size > 1 && map.yAxis.size > 1
    if (state.holdsOscillationRun) {
        return DynamicPidResult(emptyMap(), emptyMap(), state.edited, state.declined, state.lastSuggested)
    }
    val sweep = state.sweepInputs
    val hasBaseline = sweep?.hasBaselineRun == true
    val emax = if (sweep != null && hasBaseline) {
        DynamicGains.emaxHpa(sweep.fullLoadOverAmbientHpa, sweep.baseOverAmbientHpa)
    } else null
    val frPBase = emax?.let { DynamicGains.pGain(it) }
    val factorsOk = GainFactors.canApplyDynamicFr(state.factorState, operatingPoints)
    val frP = if (hasBaseline && factorsOk) frPBase else null

    val suggestions = mutableMapOf<String, Map3d>()
    val methods = mutableMapOf<String, PidGainMethod>()
    var edited = state.edited
    var declined = state.declined
    val lastSuggested = state.lastSuggested.toMutableMap()

    // A declined suggestion that comes out differently has new inputs, so it is offered again. This is decided
    // here, before the D limit reads the P gain.
    fun suggest(symbol: String, map: Map3d, method: PidGainMethod) {
        suggestions[symbol] = map
        methods[symbol] = method
        // The optimizer only stands in while Boost Control reads its sweep again.
        if (method != PidGainMethod.OPTIMIZER || lastSuggested[symbol]?.method != PidGainMethod.FR_SWEEP) {
            lastSuggested[symbol] = PidDeclinedSuggestion(method, map)
        }
        val past = declined[symbol] ?: return
        // A decline made under FR_SWEEP holds while the optimizer or nothing stands in, as right after a write,
        // before Boost Control has read the sweep again.
        val comparable = method == past.method ||
            (past.method == PidGainMethod.OPTIMIZER && method == PidGainMethod.FR_SWEEP)
        if (comparable && !map.zAxis.contentDeepEquals(past.suggestion.zAxis)) {
            edited = edited - symbol
            declined = declined - symbol
        }
    }

    val pEntry = state.entries.firstOrNull { it.role == PidGainRole.DYNAMIC_P }
    val pScale = pEntry?.let { state.dynamicToReal[it.symbol] } ?: 1.0
    var pMapForD: Map3d? = pEntry?.table?.second?.let { scaleZ(it, pScale) }
    var pIs2d = pEntry?.let { is2d(it.table.second) } == true
    var pRpmOnX = pEntry?.let { EcuCalibrationSnapshot.isRpmOnXAxis(it.table.second) } == true
    var pDevScale = pEntry?.let { deviationHpaPerUnit(it.table.first) } ?: 1.0

    for (entry in state.entries) {
        when (entry.role) {
            PidGainRole.DYNAMIC_P -> {
                val is2dMap = is2d(entry.table.second)
                if (frP != null) {
                    val realFileP = scaleZ(entry.table.second, pScale)
                    val realLowered = lowerDynamicP(realFileP, frP, state.factorState, operatingPoints, pRpmOnX)
                    val suggestion = floored(entry, scaleZ(realLowered, 1.0 / pScale))
                    suggest(entry.symbol, suggestion, PidGainMethod.FR_SWEEP)
                    // The D limit follows the P gain the same write stores.
                    pMapForD = scaleZ(edited[entry.symbol]?.let { stored(entry, it) } ?: suggestion, pScale)
                } else if (is2dMap && state.optimization?.suggestedKfldrq0 != null) {
                    suggest(entry.symbol, stored(entry, state.optimization.suggestedKfldrq0!!), PidGainMethod.OPTIMIZER)
                } else {
                    methods[entry.symbol] = PidGainMethod.FILE_ONLY
                }
            }
            PidGainRole.DYNAMIC_I -> {
                val is2dMap = is2d(entry.table.second)
                if (is2dMap && state.optimization?.suggestedKfldrq1 != null) {
                    suggest(entry.symbol, stored(entry, state.optimization.suggestedKfldrq1!!), PidGainMethod.OPTIMIZER)
                } else {
                    // 1D LDRQ1DY has no FR formula: file-only, never suggested or written.
                    methods[entry.symbol] = PidGainMethod.FILE_ONLY
                }
            }
            PidGainRole.DYNAMIC_D -> {
                if (frP != null) {
                    val dDef = entry.table.first
                    val normD = state.normalizedPidMaps[entry.symbol]
                    val dScale = state.dynamicToReal[entry.symbol] ?: 1.0
                    val normZScale = normD?.zScale ?: 1.0
                    val baseDMap = normD?.forAnalysis ?: entry.table.second
                    val dMap = scaleZ(baseDMap, dScale / normZScale)
                    val dRpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(dMap)
                    val devScale = deviationHpaPerUnit(dDef)
                    // Captain point 1: KFLDRQ2 with a 0 % baseline uses min(file, FR cap) directly,
                    // NOT starting from PidGainOptimizer.
                    val capped = DynamicGains.dGainCap(
                        kfldrq2 = dMap,
                        pGainAtRpm = { rpm, devHpa ->
                            val baseP = when {
                                pMapForD != null && pIs2d -> DynamicGains.interpolate2d(pMapForD, rpm, devHpa, pDevScale, pRpmOnX)
                                pMapForD != null -> DynamicGains.interpolate1d(pMapForD, rpm, pRpmOnX)
                                else -> frP
                            }
                            val ratio = GainFactors.minF0OverF2(state.factorState, operatingPoints, rpm) ?: 1.0
                            baseP * ratio
                        },
                        deviationHpaPerUnit = devScale,
                        rpmOnXAxis = dRpmOnX
                    )
                    val cappedInNormScale = scaleZ(capped, normZScale / dScale)
                    val suggestion = floored(entry, normD?.writeDenormalize(cappedInNormScale) ?: cappedInNormScale)
                    suggest(entry.symbol, suggestion, PidGainMethod.FR_SWEEP)
                } else if (state.optimization?.suggestedKfldrq2 != null) {
                    suggest(entry.symbol, stored(entry, state.optimization.suggestedKfldrq2!!), PidGainMethod.OPTIMIZER)
                } else {
                    methods[entry.symbol] = PidGainMethod.FILE_ONLY
                }
            }
        }
    }
    return DynamicPidResult(
        dynamicSuggestions = suggestions,
        dynamicMethods = methods,
        edited = edited,
        declined = declined,
        lastSuggested = lastSuggested.filterKeys(edited::containsKey),
    )
}

/**
 * [map] as the BIN reads it back once written, rounded to the nearest storable step of the definition in use.
 */
fun storedPidGain(
    entry: PidGainEntry,
    map: Map3d,
    storedValue: (AxisDefinition, Double) -> Double,
): Map3d {
    val axis = entry.table.first.zAxis
    return Map3d(
        map.xAxis.clone(),
        map.yAxis.clone(),
        Array(map.zAxis.size) { r -> Array(map.zAxis[r].size) { c -> storedValue(axis, map.zAxis[r][c]) } }
    )
}

/**
 * Floors each cell to the highest storable count at or below it so an FR stability cap
 * (`LDRQ0DY <= frP`, `KFLDRQ2 <= 0.6 * LDRQ0DY`) is never exceeded when [BinWriter] rounds to nearest.
 */
private fun flooredPidGain(
    entry: PidGainEntry,
    map: Map3d,
    storedValue: (AxisDefinition, Double) -> Double,
): Map3d {
    val axis = entry.table.first.zAxis
    val step = if (axis.isFloat) 0.0 else runCatching {
        abs(
            EquationEvaluator.evaluate(1.0, axis.equation, axis.varId) -
                EquationEvaluator.evaluate(0.0, axis.equation, axis.varId)
        )
    }.getOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
    return Map3d(
        map.xAxis.clone(),
        map.yAxis.clone(),
        Array(map.zAxis.size) { r ->
            Array(map.zAxis[r].size) { c ->
                val v = map.zAxis[r][c]
                val s = storedValue(axis, v)
                if (step > 0.0 && s > v + step * 1e-6) storedValue(axis, v - step * 0.5) else s
            }
        }
    )
}

private fun scaleZ(map: Map3d, factor: Double): Map3d {
    if (factor == 1.0) return map
    return Map3d(
        map.xAxis.clone(),
        map.yAxis.clone(),
        Array(map.zAxis.size) { r -> Array(map.zAxis[r].size) { c -> map.zAxis[r][c] * factor } }
    )
}

private fun lowerDynamicP(
    file: Map3d,
    frPBase: Double,
    factorState: GainFactors.State,
    points: List<GainFactors.OperatingPoint>,
    rpmOnXAxis: Boolean
): Map3d {
    if (factorState is GainFactors.State.None) {
        return DynamicGains.lowered(file, frPBase)
    }
    val nextZ = Array(file.zAxis.size) { row ->
        val src = file.zAxis[row]
        Array(src.size) { col ->
            val current = src[col]
            if (!current.isFinite() || current <= 0.0) return@Array current
            val rpm = if (rpmOnXAxis) file.xAxis.getOrNull(col) else file.yAxis.getOrNull(row)
            val maxF0 = rpm?.let { GainFactors.maxF0(factorState, points, it) } ?: return@Array current
            minOf(current, frPBase / maxF0)
        }
    }
    return Map3d(file.xAxis.clone(), file.yAxis.clone(), nextZ)
}

fun pidOperatingPoints(
    values: Map<Header, List<Double>>,
    pressureScale: Double
): List<GainFactors.OperatingPoint> {
    val rpm = values[Header.RPM_COLUMN_HEADER].orEmpty()
    val throttle = values[Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
    val gear = values[Header.SELECTED_GEAR_HEADER].orEmpty()
    val baro = values[Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()
    val n = minOf(rpm.size, throttle.size)
    return buildList {
        for (i in 0 until n) {
            if (throttle[i] < 80.0 || !rpm[i].isFinite()) continue
            val g = gear.getOrNull(i)?.takeIf { it.isFinite() }
            val b = baro.getOrNull(i)?.takeIf { it.isFinite() && it > 0.0 }?.times(pressureScale)
            add(GainFactors.OperatingPoint(rpm[i], g, b))
        }
    }
}

private fun deviationHpaPerUnit(def: TableDefinition): Double {
    val unit = if (def.xAxis?.unit.equals("rpm", ignoreCase = true) ||
        def.xAxis?.unit.equals("upm", ignoreCase = true) ||
        def.xAxis?.unit.equals("1/min", ignoreCase = true)
    ) def.yAxis?.unit else def.xAxis?.unit
    return when (unit?.trim()?.lowercase(Locale.ROOT)) {
        "bar" -> 1000.0
        "kpa" -> 10.0
        "psi" -> 68.9476
        else -> 1.0
    }
}

fun pidDynamicToReal(
    entries: List<PidGainEntry>,
    normalizedPidMaps: Map<String, EcuMapCatalog.NormalizedPidMap>,
    has5120: Boolean,
    hack5120: Boolean,
): Map<String, Double> {
    val pDefForScale = entries.firstOrNull { it.role == PidGainRole.DYNAMIC_P }?.table?.first
    val pSlopeForScale = pDefForScale?.let { Hack5120Mode.linearSlope(it.zAxis) }
    return buildMap {
        for (entry in entries) {
            val scale = when (entry.role) {
                PidGainRole.DYNAMIC_P, PidGainRole.DYNAMIC_I ->
                    if (has5120) SteadyGainMaps.toRealScale(entry.table.first, hack5120) else 1.0
                PidGainRole.DYNAMIC_D -> {
                    val dSlope = Hack5120Mode.linearSlope(entry.table.first.zAxis)
                    when {
                        !has5120 -> 1.0
                        hack5120 -> normalizedPidMaps[entry.symbol]?.zScale ?: SteadyGainMaps.toRealScale(entry.table.first, true)
                        pSlopeForScale != null && dSlope != null && pSlopeForScale > 0.035 &&
                            abs(dSlope * 2.0 - pSlopeForScale) <= pSlopeForScale * 0.1 -> 2.0
                        else -> 1.0
                    }
                }
            }
            put(entry.symbol, scale)
        }
    }
}

fun pidSweepInputs(
    curve: FixedDutyMeasurements.Curve,
    tracking: List<BoostTracking.Row>,
    pressureScale: Double,
    hasBaselineRun: Boolean,
    baselineEdits: Map<Double, Double> = emptyMap(),
): PidSweepInputs {
    val base = if (!hasBaselineRun) emptyMap() else buildMap {
        curve.rpm.forEachIndexed { row, rpm ->
            val cell = curve.baseline(row) ?: return@forEachIndexed
            val boost = baselineEdits[rpm] ?: cell.boost
            put(rpm, boost * pressureScale)
        }
    }
    val full = buildMap {
        for (row in tracking) {
            val req = row.requested ?: continue
            if (req.isFinite()) put(row.rpm, req * pressureScale)
        }
    }
    return PidSweepInputs(
        baseOverAmbientHpa = base,
        fullLoadOverAmbientHpa = full,
        hasBaselineRun = hasBaselineRun,
        pressureHpaPerUnit = pressureScale
    )
}
