package domain.model.kfzw

import data.contract.LogHeaderConfig
import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.math.storedAtOrAbove
import domain.model.med17.rows.BlendCurve
import domain.model.med17.rows.BlendKind
import domain.model.med17.rows.Ds1BlendCurves
import domain.model.med17.rows.Med17LogRow
import domain.model.med17.rows.Med17RowWeights
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EngineLogSample
import domain.model.simulator.plant.PlantLogLoader
import ecu.api.MapWriteTargetPolicy
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily
import java.io.File
import kotlin.math.abs

/**
 * Aggregated knock-retard evidence mapped directly onto a single cell of a KFZW table.
 *
 * @property rpm                 KFZW RPM breakpoint for this cell
 * @property load                KFZW load (%) breakpoint for this cell
 * @property sampleCount         Total logged samples binned into this cell
 * @property knockEventCount     Samples in this cell where peak cylinder KR >= threshold
 * @property maxKrDeg            Maximum observed knock retard magnitude (°KW, positive = pulled)
 * @property meanKrDeg           Mean knock retard magnitude across knock-active samples (°KW)
 * @property meanLoggedTimingDeg Mean logged ignition timing (`zwout`/`zwist`) in this cell, if logged
 * @property suggestedRetardDeg  The logged retard times the margin (°KW); what is written rounds toward less retard
 */
data class KfzwKnockCell(
    val rpm: Double,
    val load: Double,
    val sampleCount: Int,
    val knockEventCount: Int,
    val maxKrDeg: Double,
    val meanKrDeg: Double,
    val meanLoggedTimingDeg: Double?,
    val suggestedRetardDeg: Double
)

/**
 * Full knock-retard overlay aligned 1:1 with the displayed KFZW table's `[row][col]` layout.
 */
data class KfzwKnockOverlayResult(
    val rpmOnXAxis: Boolean,
    val xAxis: DoubleArray,
    val yAxis: DoubleArray,
    val cells: Array<Array<KfzwKnockCell>>,
    val totalSamples: Int,
    val knockEventSamples: Int,
    val maxKrObservedDeg: Double,
    val affectedCellCount: Int,
    /** Samples counted for this map only because the log does not say where the cam was. */
    val samplesWithoutCam: Int = 0,
    val mixedWithoutCurve: Boolean = false,
) {
    /** Whether the cells stand on [map]'s breakpoints. */
    fun isOn(map: Map3d?): Boolean = map != null && xAxis.contentEquals(map.xAxis.toDoubleArray()) && yAxis.contentEquals(map.yAxis.toDoubleArray())

    /** Builds a [Map3d] holding `maxKrDeg` at each `(row, col)` on the exact same axes as KFZW. */
    fun toMaxKrMap3d(): Map3d = Map3d(
        xAxis.toTypedArray(),
        yAxis.toTypedArray(),
        Array(cells.size) { r ->
            Array(cells[r].size) { c -> cells[r][c].maxKrDeg }
        }
    )

    /** Builds a [Map3d] holding `suggestedRetardDeg` (positive °KW to pull) at each `(row, col)`. */
    fun toSuggestedRetardMap3d(): Map3d = Map3d(
        xAxis.toTypedArray(),
        yAxis.toTypedArray(),
        Array(cells.size) { r ->
            Array(cells[r].size) { c -> cells[r][c].suggestedRetardDeg }
        }
    )
}

/** The overlay of the shown KFZW and, on an engine whose cam switches the timing map, the one of KFZW2. */
data class KfzwKnockOverlays(val atRest: KfzwKnockOverlayResult, val switched: KfzwKnockOverlayResult?)

/**
 * Parses ME7 (`dwkrz_0..5`, `dwkrz_1..6`, `wkrdya`) and MED17 (`wkrv_0..4`, `wkrmav`)
 * knock-retard channels from revision logs and bins them directly onto a KFZW table's
 * RPM × Load grid so tuners can inspect knock hotspots and apply conservative timing pulls
 * in one click before writing to the Draft BIN.
 */
object KfzwKnockOverlay {

    /** Default minimum knock retard magnitude (°KW) treated as an active knock event. */
    const val DEFAULT_KNOCK_THRESHOLD_DEG = 0.75

    /** Hard cap on automatic single-pass retard (°KW) to avoid extreme timing pulls from sensor spikes. */
    const val MAX_AUTO_RETARD_DEG = 12.0

    /** Samples below this load (%) are not counted. */
    const val DEFAULT_MIN_LOAD_PCT = 40.0

    /** Minimum allowable KFZW timing floor (°BTDC) when applying automatic knock retard. */
    const val MIN_TIMING_FLOOR_DEG = -13.5

    /**
     * Load [files] for [platform] and project all knock-retard events onto [targetMap]'s grid.
     */
    fun analyzeFiles(
        files: List<File>,
        platform: EcuPlatform,
        targetMap: Map3d,
        knockThresholdDeg: Double = DEFAULT_KNOCK_THRESHOLD_DEG,
        safetyMarginFactor: Double = 1.0,
        minLoadPct: Double = DEFAULT_MIN_LOAD_PCT,
        camSwitched: Boolean? = null,
        headers: LogHeaderConfig,
    ): KfzwKnockOverlayResult {
        val samples = PlantLogLoader.loadFiles(files, platform, headers = headers)
        return analyzeSamples(
            samples = samples,
            targetMap = targetMap,
            knockThresholdDeg = knockThresholdDeg,
            safetyMarginFactor = safetyMarginFactor,
            minLoadPct = minLoadPct,
            camSwitched = camSwitched
        )
    }

    /** Both maps of a cam-switched engine from one reading of the logs; [switchedMap] is null where KFZW is alone. */
    fun analyzeFiles(
        files: List<File>, platform: EcuPlatform, targetMap: Map3d, switchedMap: Map3d?, safetyMarginFactor: Double,
        headers: LogHeaderConfig,
    ): KfzwKnockOverlays {
        return analyzeBoth(PlantLogLoader.loadFiles(files, platform, headers = headers), targetMap, switchedMap, safetyMarginFactor)
    }

    /** [analyzeSamples] for KFZW and, where [switchedMap] is given, for KFZW2. */
    fun analyzeBoth(
        samples: List<EngineLogSample>, targetMap: Map3d, switchedMap: Map3d?, safetyMarginFactor: Double
    ): KfzwKnockOverlays = KfzwKnockOverlays(
        analyzeSamples(samples, targetMap, safetyMarginFactor = safetyMarginFactor, camSwitched = if (switchedMap == null) null else false),
        switchedMap?.let { analyzeSamples(samples, it, safetyMarginFactor = safetyMarginFactor, camSwitched = true) }
    )

    /** Whether a sample is one knock is read from: running, under load and not coasting. */
    fun isEligible(s: EngineLogSample, minLoadPct: Double = DEFAULT_MIN_LOAD_PCT): Boolean =
        s.rpm.isFinite() && s.rpm >= 600.0 &&
            s.actualLoadPct.isFinite() && s.actualLoadPct >= minLoadPct &&
            !(s.throttlePct.isFinite() && s.throttlePct < 20.0 && s.actualLoadPct < 60.0)

    /**
     * Bin in-memory [samples] onto [targetMap]'s exact `[row][col]` layout.
     *
     * [camSwitched] says which of the two maps of a cam-switched engine [targetMap] is ([CamTiming]): only the samples
     * that ran on it count. Null for a map that is alone.
     */
    fun analyzeSamples(
        samples: List<EngineLogSample>,
        targetMap: Map3d,
        knockThresholdDeg: Double = DEFAULT_KNOCK_THRESHOLD_DEG,
        safetyMarginFactor: Double = 1.0,
        minLoadPct: Double = DEFAULT_MIN_LOAD_PCT,
        camSwitched: Boolean? = null,
        mixedFuelRow: ((EngineLogSample) -> Boolean)? = null,
    ): KfzwKnockOverlayResult {
        require(knockThresholdDeg.isFinite() && knockThresholdDeg > 0.0) {
            "knockThresholdDeg must be finite and positive"
        }
        require(safetyMarginFactor.isFinite() && safetyMarginFactor > 0.0) {
            "safetyMarginFactor must be finite and positive"
        }

        val rows = targetMap.zAxis.size
        val cols = targetMap.zAxis.firstOrNull()?.size ?: 0
        val xAxis = DoubleArray(targetMap.xAxis.size) { targetMap.xAxis[it] }
        val yAxis = DoubleArray(targetMap.yAxis.size) { targetMap.yAxis[it] }
        if (rows == 0 || cols == 0 || xAxis.isEmpty() || yAxis.isEmpty()) {
            return KfzwKnockOverlayResult(
                rpmOnXAxis = false,
                xAxis = xAxis,
                yAxis = yAxis,
                cells = emptyArray(),
                totalSamples = 0,
                knockEventSamples = 0,
                maxKrObservedDeg = 0.0,
                affectedCellCount = 0
            )
        }

        val rpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(targetMap)
        val rpmAxis = if (rpmOnX) xAxis else yAxis
        val loadAxis = if (rpmOnX) yAxis else xAxis

        val sampleCounts = Array(rows) { IntArray(cols) }
        val knockCounts = Array(rows) { IntArray(cols) }
        val maxKr = Array(rows) { DoubleArray(cols) }
        val sumKr = Array(rows) { DoubleArray(cols) }
        val sumTiming = Array(rows) { DoubleArray(cols) }
        val timingCounts = Array(rows) { IntArray(cols) }

        var totalUsed = 0
        var totalKnockEvents = 0
        var peakKr = 0.0
        var withoutCam = 0
        var mixedWithoutCurve = false

        for (s in samples) {
            if (!isEligible(s, minLoadPct)) continue

            val rIdx = nearestIndex(rpmAxis, s.rpm)
            val lIdx = nearestIndex(loadAxis, s.actualLoadPct)
            val row = if (rpmOnX) lIdx else rIdx
            val col = if (rpmOnX) rIdx else lIdx
            if (row !in 0 until rows || col !in 0 until cols) continue
            if (camSwitched != null) {
                if (!CamTiming.counts(s.camFactor, camSwitched)) continue
                if (!s.camFactor.isFinite()) withoutCam++
            }

            totalUsed++
            if (!mixedWithoutCurve && mixedFuelRow?.invoke(s) == true) mixedWithoutCurve = true
            sampleCounts[row][col]++
            val kr = if (s.maxKnockRetardDeg.isFinite()) abs(s.maxKnockRetardDeg) else 0.0
            if (kr >= knockThresholdDeg) {
                knockCounts[row][col]++
                sumKr[row][col] += kr
                totalKnockEvents++
            }
            if (kr > maxKr[row][col]) maxKr[row][col] = kr
            if (kr > peakKr) peakKr = kr

            if (s.timingDeg.isFinite()) {
                sumTiming[row][col] += s.timingDeg
                timingCounts[row][col]++
            }
        }

        var affectedCells = 0
        val cells = Array(rows) { r ->
            Array(cols) { c ->
                val rpmVal = if (rpmOnX) xAxis[c] else yAxis[r]
                val loadVal = if (rpmOnX) yAxis[r] else xAxis[c]
                val kMax = maxKr[r][c]
                val kCnt = knockCounts[r][c]
                val kMean = if (kCnt > 0) sumKr[r][c] / kCnt else 0.0
                val tMean = if (timingCounts[r][c] > 0) sumTiming[r][c] / timingCounts[r][c] else null
                val suggested = if (kMax >= knockThresholdDeg) {
                    (kMax * safetyMarginFactor).coerceAtMost(MAX_AUTO_RETARD_DEG)
                } else 0.0
                if (suggested > 0.0) affectedCells++
                KfzwKnockCell(
                    rpm = rpmVal,
                    load = loadVal,
                    sampleCount = sampleCounts[r][c],
                    knockEventCount = kCnt,
                    maxKrDeg = kMax,
                    meanKrDeg = kMean,
                    meanLoggedTimingDeg = tMean,
                    suggestedRetardDeg = suggested
                )
            }
        }

        return KfzwKnockOverlayResult(
            rpmOnXAxis = rpmOnX,
            xAxis = xAxis,
            yAxis = yAxis,
            cells = cells,
            totalSamples = totalUsed,
            knockEventSamples = totalKnockEvents,
            maxKrObservedDeg = peakKr,
            affectedCellCount = affectedCells,
            samplesWithoutCam = withoutCam,
            mixedWithoutCurve = mixedWithoutCurve,
        )
    }

    /**
     * Returns a copy of [map] with every knocking cell's ignition advance reduced by [overlay]'s
     * [KfzwKnockCell.suggestedRetardDeg], floored at [minFloorDeg]; no other cell changes. [atOrAbove] gives the lowest
     * value the map can store at or above the one asked for ([storable]), so a cell never loses more than its pull.
     */
    fun applySafeKnockRetard(
        map: Map3d,
        overlay: KfzwKnockOverlayResult,
        atOrAbove: (Double) -> Double = { it },
        minFloorDeg: Double = MIN_TIMING_FLOOR_DEG
    ): Map3d {
        val outZ = Array(map.zAxis.size) { r ->
            Array(map.zAxis[r].size) { c ->
                val current = map.zAxis[r][c]
                val retard = overlay.cells.getOrNull(r)?.getOrNull(c)?.suggestedRetardDeg ?: 0.0
                if (retard > 0.0 && current.isFinite()) {
                    atOrAbove((current - retard).coerceAtLeast(minOf(minFloorDeg, current))).coerceAtMost(current)
                } else {
                    current
                }
            }
        }
        return Map3d(map.xAxis.copyOf(), map.yAxis.copyOf(), outZ)
    }

    /** [applySafeKnockRetard]'s rounding for a map stored on [axis], by what [storedValue] reads back. */
    fun storable(axis: AxisDefinition, storedValue: (AxisDefinition, Double) -> Double): (Double) -> Double =
        { value -> storedAtOrAbove(axis, value) { storedValue(axis, it) } }

    /** Sorted distinct DS1 `mapSwitch` indices (`>= 0`) observed in [samples]. */
    fun loggedDs1Switches(samples: List<EngineLogSample>): List<Int> =
        samples.mapNotNull { it.mapSwitch.takeIf { sw -> sw >= 0 } }.distinct().sorted()

    /**
     * Resolves which DS1 KFZW switch-map entries receive knock retard for [samples],
     * paired with the subset of samples that feed each target table.
     *
     * A row counts for the gasoline and for the ethanol table of its switch by the ignition blend
     * ([Med17RowWeights.fuelWeights]: the logged blend, else the file's curve at the logged ethanol content, else both):
     * a table with a weight above 0 takes the row in full.
     *
     * When [allSwitches] is true, every switch slot in the catalog receives the full [samples] set. Otherwise only
     * [selectedSwitches] (or the switches logged in [samples] when [selectedSwitches] is empty) are targeted, each fed
     * by its own logged samples, by all of them where it has none of its own.
     */
    fun partitionDs1KnockTargets(
        policy: MapWriteTargetPolicy,
        tables: List<Pair<TableDefinition, Map3d>>,
        samples: List<EngineLogSample>,
        selectedSwitches: Set<Int> = emptySet(),
        allSwitches: Boolean = false
    ): List<Pair<Pair<TableDefinition, Map3d>, List<EngineLogSample>>> {
        val catalog = policy.discoverTargets(CalibrationMapFamily.KFZW_MAIN, tables)
        val curve = Ds1BlendCurves.from(tables)[BlendKind.IGNITION]
        return partitionDs1KnockTargets(catalog, curve, samples, selectedSwitches, allSwitches)
    }

    private fun partitionDs1KnockTargets(
        catalog: MapWriteTargetPolicy.SwitchCatalog,
        curve: BlendCurve?,
        samples: List<EngineLogSample>,
        selectedSwitches: Set<Int>,
        allSwitches: Boolean,
    ): List<Pair<Pair<TableDefinition, Map3d>, List<EngineLogSample>>> {
        if (!catalog.hasSwitchSlots) return catalog.nativeTables.map { it to samples }
        val result = LinkedHashMap<Int, Pair<Pair<TableDefinition, Map3d>, List<EngineLogSample>>>()
        for (target in ds1SwitchTargets(catalog, samples, selectedSwitches, allSwitches)) {
            for ((fuel, slots) in listOf(Fuel.GASOLINE to catalog.gasolineSlots, Fuel.ETHANOL to catalog.ethanolSlots)) {
                val ran = target.samples.filter { fuel.weight(it, curve) > 0.0 }
                if (ran.isEmpty()) continue
                for (slot in slots.filter { it.mapSwitchIndex == target.switch }) {
                    result.putIfAbsent(slot.definition.zAxis.address, (slot.definition to slot.map) to ran)
                }
            }
        }
        return result.values.toList()
    }

    /**
     * The switches and fuels [partitionDs1KnockTargets] has samples for and the definition has no table for, in one
     * line for the tuner. Null when every one of them has its table.
     */
    fun missingDs1KnockTables(
        policy: MapWriteTargetPolicy,
        tables: List<Pair<TableDefinition, Map3d>>,
        samples: List<EngineLogSample>,
        selectedSwitches: Set<Int> = emptySet(),
        allSwitches: Boolean = false
    ): String? {
        val catalog = policy.discoverTargets(CalibrationMapFamily.KFZW_MAIN, tables)
        if (!catalog.hasSwitchSlots) return null
        val curve = Ds1BlendCurves.from(tables)[BlendKind.IGNITION]
        val missing = ds1SwitchTargets(catalog, samples, selectedSwitches, allSwitches).flatMap { target ->
            val banks = listOf(Fuel.GASOLINE to catalog.gasolineSlots, Fuel.ETHANOL to catalog.ethanolSlots)
            if (banks.none { (_, bank) -> bank.any { it.mapSwitchIndex == target.switch } }) {
                return@flatMap listOf("KFZW for map switch ${target.switch}")
            }
            banks.filter { (fuel, bank) ->
                bank.none { it.mapSwitchIndex == target.switch } && target.samples.any { fuel.weight(it, curve) > 0.0 }
            }.map { (fuel, _) -> "${fuel.label} KFZW for map switch ${target.switch}" }
        }
        if (missing.isEmpty()) return null
        return missing.joinToString(", ") + (if (missing.size == 1) " is" else " are") + " not in this definition"
    }

    private enum class Fuel(val label: String) {
        GASOLINE("Gasoline"), ETHANOL("Ethanol");

        fun weight(sample: EngineLogSample, curve: BlendCurve?): Double =
            Med17RowWeights.fuelWeights(BlendKind.IGNITION, Med17LogRow.of(sample), curve)
                .let { if (this == GASOLINE) it.gasoline else it.ethanol }
    }

    /** One map switch knock is taken out of, with the samples that say where. */
    private class Ds1SwitchTarget(val switch: Int, val samples: List<EngineLogSample>)

    private fun ds1SwitchTargets(
        catalog: MapWriteTargetPolicy.SwitchCatalog,
        samples: List<EngineLogSample>,
        selectedSwitches: Set<Int>,
        allSwitches: Boolean
    ): List<Ds1SwitchTarget> {
        val loggedBySwitch = samples.filter { it.mapSwitch >= 0 }.groupBy { it.mapSwitch }
        val hasLoggedSwitch = loggedBySwitch.isNotEmpty()
        val targetSwitches = when {
            allSwitches -> (catalog.gasolineSlots + catalog.ethanolSlots).map { it.mapSwitchIndex }.distinct().sorted()
            selectedSwitches.isNotEmpty() -> selectedSwitches.toList().sorted()
            hasLoggedSwitch -> loggedBySwitch.keys.sorted()
            else -> listOf(0)
        }
        return targetSwitches.map { sw ->
            val swSamples = when {
                allSwitches -> samples
                hasLoggedSwitch -> loggedBySwitch[sw].orEmpty().ifEmpty { samples }
                else -> samples
            }
            Ds1SwitchTarget(sw, swSamples)
        }
    }

    /**
     * Computes knock retard overlays per DS1 target table address using [partitionDs1KnockTargets].
     */
    fun analyzeDs1KnockSamples(
        policy: MapWriteTargetPolicy,
        tables: List<Pair<TableDefinition, Map3d>>,
        samples: List<EngineLogSample>,
        selectedSwitches: Set<Int> = emptySet(),
        allSwitches: Boolean = false,
        safetyMarginFactor: Double = 1.0,
        knockThresholdDeg: Double = DEFAULT_KNOCK_THRESHOLD_DEG,
        minLoadPct: Double = DEFAULT_MIN_LOAD_PCT
    ): Map<Int, KfzwKnockOverlayResult> {
        val catalog = policy.discoverTargets(CalibrationMapFamily.KFZW_MAIN, tables)
        val curve = Ds1BlendCurves.from(tables)[BlendKind.IGNITION]
        val targets = partitionDs1KnockTargets(catalog, curve, samples, selectedSwitches, allSwitches)
        val mixedFuelRow: ((EngineLogSample) -> Boolean)? = if (catalog.hasSwitchSlots) {
            { sample -> Med17RowWeights.fuelWeights(BlendKind.IGNITION, Med17LogRow.of(sample), curve).mixedWithoutCurve }
        } else null
        return targets.associate { (pair, swSamples) ->
            pair.first.zAxis.address to analyzeSamples(
                samples = swSamples,
                targetMap = pair.second,
                knockThresholdDeg = knockThresholdDeg,
                safetyMarginFactor = safetyMarginFactor,
                minLoadPct = minLoadPct,
                camSwitched = null,
                mixedFuelRow = mixedFuelRow,
            )
        }
    }

    /**
     * The switches whose knock [analyzeDs1KnockSamples] takes out of a table, by table address, for the tables whose own
     * switch the logs did not run on. Empty where the logs don't say which switch they ran on.
     */
    fun borrowedDs1Knock(
        policy: MapWriteTargetPolicy,
        tables: List<Pair<TableDefinition, Map3d>>,
        samples: List<EngineLogSample>,
        selectedSwitches: Set<Int> = emptySet(),
        allSwitches: Boolean = false
    ): Map<Int, List<Int>> {
        val loggedBySwitch = samples.filter { it.mapSwitch >= 0 }.groupBy { it.mapSwitch }
        if (loggedBySwitch.isEmpty()) return emptyMap()
        val catalog = policy.discoverTargets(CalibrationMapFamily.KFZW_MAIN, tables)
        val ownSwitch = (catalog.gasolineSlots + catalog.ethanolSlots).associate { it.definition.zAxis.address to it.mapSwitchIndex }
        return partitionDs1KnockTargets(policy, tables, samples, selectedSwitches, allSwitches).mapNotNull { (table, _) ->
            val address = table.first.zAxis.address
            if (ownSwitch[address] in loggedBySwitch) return@mapNotNull null
            val curve = Ds1BlendCurves.from(tables)[BlendKind.IGNITION]
            val fuel = if (catalog.ethanolSlots.any { it.definition.zAxis.address == address }) Fuel.ETHANOL else Fuel.GASOLINE
            val from = loggedBySwitch.filterValues { rows ->
                analyzeSamples(rows.filter { fuel.weight(it, curve) > 0.0 }, table.second).affectedCellCount > 0
            }.keys.sorted()
            if (from.isEmpty()) null else address to from
        }.toMap()
    }

    private fun nearestIndex(axis: DoubleArray, query: Double): Int {
        if (axis.isEmpty()) return 0
        var best = 0
        var bestDist = abs(axis[0] - query)
        for (i in 1 until axis.size) {
            val d = abs(axis[i] - query)
            if (d < bestDist) {
                bestDist = d
                best = i
            }
        }
        return best
    }
}
