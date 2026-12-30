package domain.model.simulator.checks

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.me7.TorqueMonitor
import domain.model.pedal.PedalSensorScaling
import domain.model.simulator.plant.EcuCalibrationSnapshot.Companion.lookup1d
import domain.model.simulator.plant.EcuCalibrationSnapshot.Companion.lookupByRpmAndSecondary
import domain.model.simulator.plant.PullSimulationResult

/** Declared by the ME7 simulator. The check is available when the BIN has the monitor maps. */
interface Me7TorqueMonitorSupport

/**
 * The ME7 monitor's steady-pedal envelope. %UFRLC supplies load (me7-raw.txt:241305–241310), %UFMIST
 * weights indicated torque by ignition efficiency (243776–243964), and %UFMVER compares it with
 * the pedal limit plus tolerance over the monitor's response time (244136–244155).
 */
class Me7TorqueMonitorCheck private constructor(
    private val indicated: Map3d,
    private val pedal: Map3d,
    private val tolerance: Map3d?,
    private val driverRequest: Map3d?,
    private val loadRequest: Map3d?,
    private val requestFilter: Map3d?,
    private val requestOffset: Map3d?,
    private val optimumTiming: Map3d?,
    private val efficiency: Map3d?,
    private val delaySec: Double?,
    scaling: PedalSensorScaling? = null
) {
    private val validScaling = scaling?.takeIf {
        it.voltsAtZero.isFinite() && it.voltsAtFull.isFinite() && it.voltsAtFull > it.voltsAtZero
    }
    private val pedalSpeeds = TorqueMonitor.Speeds(pedal)
    private val sensorAxis = pedalSpeeds.others
    private val maxSensor = sensorAxis.max()
    private val minSensor = sensorAxis.min()
    private val dynamicMissing = buildList {
        if (efficiency == null) add("KLETAZW_UM")
        if (optimumTiming == null) add("KFZW_UM")
        if (delaySec == null) add("MVER_T_UM")
    }
    private val staticMissing = buildList {
        if (driverRequest == null) add("KFPED")
        if (loadRequest == null) add("KFMIRL")
        if (tolerance == null) add("KFMDZOF_UM")
        if (requestFilter == null) add("KFMIZUFIL")
        if (requestOffset == null) add("KFMIZUOF")
        if (validScaling == null) add(MISSING_PEDAL_SCALING)
    }

    internal fun missingInputs(hasPulls: Boolean): List<String> =
        if (hasPulls) staticMissing + dynamicMissing else staticMissing

    fun staticPoints(): Sequence<Pair<Double, CheckLocation>> {
        val requestMap = driverRequest ?: return emptySequence()
        val loadMap = loadRequest ?: return emptySequence()
        if (tolerance == null) return emptySequence()
        val requestAxis = TorqueMonitor.Speeds(requestMap).others
        val filterAxis = requestFilter?.let { TorqueMonitor.Speeds(it).others }
        val maxEfficiency = efficiency?.zAxis?.flatMap { it.asList() }?.maxOrNull()?.coerceAtLeast(1.0) ?: 1.0
        val scaling = validScaling
        if (scaling == null) {
            if (maxSensor <= minSensor) return emptySequence()
            return sequence {
                for (sensor in sensorAxis) {
                    // Without a logged sensor fit, fall back to assuming the sensor axis spans 0..100 % pedal.
                    val fraction = (sensor - minSensor) / (maxSensor - minSensor)
                    for (rpm in pedalSpeeds.rpms) {
                        val requested = lookupByRpmAndSecondary(requestMap, rpm, position(requestAxis, fraction))
                        // %MDZUL: the level-1 request is capped before conversion to load (109187–109205).
                        val filtered = if (requestFilter != null && filterAxis != null) {
                            lookupByRpmAndSecondary(requestFilter, rpm, position(filterAxis, fraction))
                        } else null
                        val capped = if (filtered != null && requestOffset != null) {
                            minOf(requested, filtered + lookupByRpmAndSecondary(requestOffset, rpm, filtered))
                        } else requested
                        val load = lookupByRpmAndSecondary(loadMap, rpm, capped)
                        val torque = lookupByRpmAndSecondary(indicated, rpm, load) * maxEfficiency
                        yield(torque - permitted(rpm, sensor) to CheckLocation(rpm, pedalPct = fraction * 100.0))
                    }
                }
            }
        }
        val span = scaling.voltsAtFull - scaling.voltsAtZero
        val voltages = buildList {
            add(scaling.voltsAtZero)
            add(scaling.voltsAtFull)
            for (u in sensorAxis) if (u in scaling.voltsAtZero..scaling.voltsAtFull) add(u)
            for (p in requestAxis) if (p in 0.0..100.0) add(scaling.voltsAtZero + (p / 100.0) * span)
            if (filterAxis != null) {
                for (p in filterAxis) if (p in 0.0..100.0) add(scaling.voltsAtZero + (p / 100.0) * span)
            }
        }.distinct().sorted()
        return sequence {
            for (sensor in voltages) {
                val pedalPct = scaling.pedalAt(sensor)
                for (rpm in pedalSpeeds.rpms) {
                    val requested = lookupByRpmAndSecondary(requestMap, rpm, pedalPct)
                    // %MDZUL: the level-1 request is capped before conversion to load (109187–109205).
                    val filtered = requestFilter?.let { lookupByRpmAndSecondary(it, rpm, pedalPct) }
                    val capped = if (filtered != null && requestOffset != null) {
                        minOf(requested, filtered + lookupByRpmAndSecondary(requestOffset, rpm, filtered))
                    } else requested
                    val load = lookupByRpmAndSecondary(loadMap, rpm, capped)
                    val torque = lookupByRpmAndSecondary(indicated, rpm, load) * maxEfficiency
                    yield(torque - permitted(rpm, sensor) to CheckLocation(rpm, pedalPct = pedalPct))
                }
            }
        }
    }

    fun staticWorst(case: ConditionCase): CheckResult {
        val worst = staticPoints().filter { it.first.isFinite() }.maxByOrNull { it.first }
        return result(case, worst?.first ?: Double.NaN, worst?.second ?: CheckLocation(), staticMissing)
    }

    internal fun worstIn(case: ConditionCase, pull: PullSimulationResult): CheckResult? {
        if (tolerance == null) return null
        val fullSensor = validScaling?.voltsAtFull ?: maxSensor
        var start: Double? = null
        var worstInStretch: Pair<Double, CheckLocation>? = null
        var worstOver: Pair<Double, CheckLocation>? = null
        var worstClear: Pair<Double, CheckLocation>? = null
        for (step in pull.steps) {
            val torque = lookupByRpmAndSecondary(indicated, step.rpm, step.rlEcuPct)
            val timing = step.actualTimingDeg
            val weight = if (optimumTiming != null && efficiency != null) {
                val optimal = lookupByRpmAndSecondary(optimumTiming, step.rpm, step.rlEcuPct)
                lookup1d(efficiency, optimal - timing) ?: 1.0
            } else 1.0
            val margin = torque * weight - permitted(step.rpm, fullSensor)
            if (!margin.isFinite()) continue
            val point = margin to CheckLocation(step.rpm, pedalPct = 100.0)
            if (margin > 0.0) {
                val since = start ?: step.timeSec.also { start = it }
                if (margin > (worstInStretch?.first ?: 0.0)) worstInStretch = point
                val peak = worstInStretch ?: point
                if ((delaySec == null || step.timeSec - since > delaySec) && peak.first > (worstOver?.first ?: 0.0)) {
                    worstOver = peak
                }
            } else {
                start = null
                worstInStretch = null
                if (margin > (worstClear?.first ?: Double.NEGATIVE_INFINITY)) worstClear = point
            }
        }
        val worst = worstOver ?: worstClear ?: return null
        return result(case, worst.first, worst.second, missingInputs(hasPulls = true))
    }

    private fun permitted(rpm: Double, sensor: Double): Double {
        val pedalLimit = lookupByRpmAndSecondary(pedal, rpm, sensor)
        return pedalLimit + lookupByRpmAndSecondary(requireNotNull(tolerance), rpm, pedalLimit)
    }

    private fun result(case: ConditionCase, margin: Double, location: CheckLocation, missing: List<String>) =
        CheckResult(CheckId.TORQUE_MONITOR, margin > 0.0, margin, case, location, missing)

    companion object {
        const val MISSING_PEDAL_SCALING = "Pedal sensor scaling"

        internal fun hasMonitorMaps(tables: List<Pair<TableDefinition, Map3d>>): Boolean =
            TorqueMonitor.table(tables, "KFMI_UM") != null && TorqueMonitor.table(tables, "KFMPED_UM") != null

        fun fromMaps(
            tables: List<Pair<TableDefinition, Map3d>>,
            scaling: PedalSensorScaling? = null
        ): Me7TorqueMonitorCheck? {
            fun named(name: String): List<Pair<TableDefinition, Map3d>> {
                val (exact, qualified) = tables.partition { it.first.tableName.trim().equals(name, ignoreCase = true) }
                return exact + qualified.filter {
                    val title = it.first.tableName.trim()
                    title.startsWith("$name ", ignoreCase = true) || title.startsWith("[$name]", ignoreCase = true)
                }
            }
            fun grid(vararg names: String): Map3d? =
                names.firstNotNullOfOrNull { TorqueMonitor.table(tables, it)?.second }
            val indicated = grid("KFMI_UM") ?: return null
            val pedal = grid("KFMPED_UM") ?: return null
            val eta = named("KLETAZW_UM").firstOrNull { (_, map) ->
                hasCells(map) && ((map.xAxis.size == 1) != (map.yAxis.size == 1))
            }?.second
            val delay = named("MVER_T_UM").firstNotNullOfOrNull { (definition, map) ->
                map.zAxis.singleOrNull()?.singleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
                    ?.let { if (definition.zAxis.unit.equals("ms", ignoreCase = true)) it / 1000.0 else it }
            }

            return Me7TorqueMonitorCheck(
                indicated, pedal, grid("KFMDZOF_UM"), grid("KFPED", "KFPED_0_A", "KFPED_0"),
                grid("KFMIRL"), grid("KFMIZUFIL"), grid("KFMIZUOF"), grid("KFZW_UM"), eta, delay, scaling
            )
        }

        private fun hasCells(map: Map3d): Boolean =
            map.xAxis.isNotEmpty() && map.yAxis.isNotEmpty() && map.zAxis.size == map.yAxis.size &&
                map.zAxis.all { it.size == map.xAxis.size }

        private fun position(axis: Array<Double>, fraction: Double): Double =
            axis.min() + fraction * (axis.max() - axis.min())
    }
}
