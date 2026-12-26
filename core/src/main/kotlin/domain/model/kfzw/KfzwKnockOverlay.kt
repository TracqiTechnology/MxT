package domain.model.kfzw

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EngineLogSample
import domain.model.simulator.plant.PlantLogLoader
import ecu.api.MapWriteTargetPolicy
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily
import java.io.File
import kotlin.math.abs
import kotlin.math.ceil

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
 * @property suggestedRetardDeg  Recommended conservative timing pull (°KW, quantized to Bosch 0.75° steps)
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
    val samplesWithoutCam: Int = 0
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

    /** Bosch ME7 / MED17 KFZW resolution step (0.75° KW per raw count). */
    const val BOSCH_TIMING_STEP_DEG = 0.75

    /** Default minimum knock retard magnitude (°KW) treated as an active knock event. */
    const val DEFAULT_KNOCK_THRESHOLD_DEG = 0.75

    /** Hard cap on automatic single-pass retard (°KW) to avoid extreme timing pulls from sensor spikes. */
    const val MAX_AUTO_RETARD_DEG = 12.0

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
        quantizeStepDeg: Double = BOSCH_TIMING_STEP_DEG,
        minLoadPct: Double = 40.0,
        camSwitched: Boolean? = null
    ): KfzwKnockOverlayResult {
        val samples = PlantLogLoader.loadFiles(files, platform)
        return analyzeSamples(
            samples = samples,
            targetMap = targetMap,
            knockThresholdDeg = knockThresholdDeg,
            safetyMarginFactor = safetyMarginFactor,
            quantizeStepDeg = quantizeStepDeg,
            minLoadPct = minLoadPct,
            camSwitched = camSwitched
        )
    }

    /** Both maps of a cam-switched engine from one reading of the logs; [switchedMap] is null where KFZW is alone. */
    fun analyzeFiles(
        files: List<File>, platform: EcuPlatform, targetMap: Map3d, switchedMap: Map3d?, safetyMarginFactor: Double
    ): KfzwKnockOverlays {
        val samples = PlantLogLoader.loadFiles(files, platform)
        return KfzwKnockOverlays(
            analyzeSamples(samples, targetMap, safetyMarginFactor = safetyMarginFactor, camSwitched = if (switchedMap == null) null else false),
            switchedMap?.let { analyzeSamples(samples, it, safetyMarginFactor = safetyMarginFactor, camSwitched = true) }
        )
    }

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
        quantizeStepDeg: Double = BOSCH_TIMING_STEP_DEG,
        minLoadPct: Double = 40.0,
        camSwitched: Boolean? = null
    ): KfzwKnockOverlayResult {
        require(knockThresholdDeg.isFinite() && knockThresholdDeg > 0.0) {
            "knockThresholdDeg must be finite and positive"
        }
        require(safetyMarginFactor.isFinite() && safetyMarginFactor > 0.0) {
            "safetyMarginFactor must be finite and positive"
        }
        require(quantizeStepDeg.isFinite() && quantizeStepDeg > 0.0) {
            "quantizeStepDeg must be finite and positive"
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

        for (s in samples) {
            if (!s.rpm.isFinite() || s.rpm < 600.0) continue
            if (!s.actualLoadPct.isFinite() || s.actualLoadPct < minLoadPct) continue
            if (s.throttlePct.isFinite() && s.throttlePct < 20.0 && s.actualLoadPct < 60.0) continue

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
                    val raw = kMax * safetyMarginFactor
                    val quantized = ceil(raw / quantizeStepDeg - 1e-9) * quantizeStepDeg
                    quantized.coerceIn(quantizeStepDeg, MAX_AUTO_RETARD_DEG)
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
            samplesWithoutCam = withoutCam
        )
    }

    /**
     * Returns a copy of [map] with every cell's ignition advance reduced by [overlay]'s
     * conservative [KfzwKnockCell.suggestedRetardDeg], floored at [minFloorDeg].
     *
     * When [enforceMonotonicHighLoad] is true (default), any higher-load boost cell
     * (`load >= monotonicMinLoadPct`) in an RPM slice that had knock pulled is clamped so it never
     * remains more advanced than its lower-load neighbor — preventing unlogged high-boost columns
     * from jumping back upward past a knocked cell. Untouched RPM slices and lower-load cells
     * remain bit-for-bit unchanged.
     */
    fun applySafeKnockRetard(
        map: Map3d,
        overlay: KfzwKnockOverlayResult,
        minFloorDeg: Double = MIN_TIMING_FLOOR_DEG,
        enforceMonotonicHighLoad: Boolean = true,
        monotonicMinLoadPct: Double = 100.0
    ): Map3d {
        val rows = map.zAxis.size
        val cols = map.zAxis.firstOrNull()?.size ?: 0
        val outZ = Array(rows) { r ->
            Array(cols) { c ->
                val current = map.zAxis[r][c]
                val retard = overlay.cells.getOrNull(r)?.getOrNull(c)?.suggestedRetardDeg ?: 0.0
                if (retard > 0.0 && current.isFinite()) {
                    (current - retard).coerceAtLeast(minOf(minFloorDeg, current))
                } else {
                    current
                }
            }
        }
        if (enforceMonotonicHighLoad && rows > 0 && cols > 0) {
            if (!overlay.rpmOnXAxis) {
                // Standard ME7 orientation: rows = RPM, cols = load (%)
                val loadAxis = overlay.xAxis
                for (r in 0 until rows) {
                    var startCol = -1
                    for (c in 0 until minOf(cols, loadAxis.size)) {
                        val retard = overlay.cells.getOrNull(r)?.getOrNull(c)?.suggestedRetardDeg ?: 0.0
                        if (retard > 0.0 && loadAxis[c] >= monotonicMinLoadPct) {
                            startCol = c
                            break
                        }
                    }
                    if (startCol >= 0) {
                        for (c in (startCol + 1) until cols) {
                            val prev = outZ[r][c - 1]
                            val cur = outZ[r][c]
                            if (prev.isFinite() && cur.isFinite() && cur > prev) {
                                outZ[r][c] = prev.coerceAtLeast(minOf(minFloorDeg, cur))
                            }
                        }
                    }
                }
            } else {
                // Transposed MED17 orientation: rows = load (%), cols = RPM
                val loadAxis = overlay.yAxis
                for (c in 0 until cols) {
                    var startRow = -1
                    for (r in 0 until minOf(rows, loadAxis.size)) {
                        val retard = overlay.cells.getOrNull(r)?.getOrNull(c)?.suggestedRetardDeg ?: 0.0
                        if (retard > 0.0 && loadAxis[r] >= monotonicMinLoadPct) {
                            startRow = r
                            break
                        }
                    }
                    if (startRow >= 0) {
                        for (r in (startRow + 1) until rows) {
                            val prev = outZ[r - 1][c]
                            val cur = outZ[r][c]
                            if (prev.isFinite() && cur.isFinite() && cur > prev) {
                                outZ[r][c] = prev.coerceAtLeast(minOf(minFloorDeg, cur))
                            }
                        }
                    }
                }
            }
        }
        return Map3d(map.xAxis.copyOf(), map.yAxis.copyOf(), outZ)
    }

    /** Sorted distinct DS1 `mapSwitch` indices (`>= 0`) observed in [samples]. */
    fun loggedDs1Switches(samples: List<EngineLogSample>): List<Int> =
        samples.mapNotNull { it.mapSwitch.takeIf { sw -> sw >= 0 } }.distinct().sorted()

    /** Median finite `ethanolPct` of [samples], or `null` when ethanol content is unlogged. */
    fun medianEthanolPct(samples: List<EngineLogSample>): Double? {
        val values = samples.map { it.ethanolPct }.filter { it.isFinite() }.sorted()
        if (values.isEmpty()) return null
        val mid = values.size / 2
        return if (values.size % 2 == 1) values[mid] else (values[mid - 1] + values[mid]) / 2.0
    }

    /**
     * Resolves which DS1 KFZW switch-map entries receive knock retard for [samples],
     * paired with the subset of samples that feed each target table.
     *
     * When [allSwitches] is true, every switch slot in the catalog (filtered by the
     * samples' median ethanol blend when logged) receives the full [samples] set.
     * Otherwise, only [selectedSwitches] (or the switches logged in [samples] when
     * [selectedSwitches] is empty) are targeted, each fed by its own logged samples
     * when `mapSwitch >= 0` is present, or by all samples when `mapSwitch` is absent.
     */
    fun partitionDs1KnockTargets(
        policy: MapWriteTargetPolicy,
        tables: List<Pair<TableDefinition, Map3d>>,
        samples: List<EngineLogSample>,
        selectedSwitches: Set<Int> = emptySet(),
        allSwitches: Boolean = false
    ): List<Pair<Pair<TableDefinition, Map3d>, List<EngineLogSample>>> {
        val catalog = policy.discoverTargets(CalibrationMapFamily.KFZW_MAIN, tables)
        if (!catalog.hasSwitchSlots) {
            return catalog.nativeTables.map { it to samples }
        }
        val result = LinkedHashMap<Int, Pair<Pair<TableDefinition, Map3d>, List<EngineLogSample>>>()
        for (target in ds1SwitchTargets(catalog, samples, selectedSwitches, allSwitches)) {
            val active = policy.resolveActiveTargets(
                family = CalibrationMapFamily.KFZW_MAIN,
                maps = tables,
                mapSwitch = target.switch,
                ethanolPercent = target.ethanolPercent
            )
            // The policy gives a switch or fuel without a table another switch's: knock never goes there.
            val own = (catalog.gasolineSlots + catalog.ethanolSlots)
                .filter { it.mapSwitchIndex == target.switch }
                .map { it.definition.zAxis.address }
            for (pair in active) {
                if (pair.first.zAxis.address in own) result.putIfAbsent(pair.first.zAxis.address, pair to target.samples)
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
        val missing = ds1SwitchTargets(catalog, samples, selectedSwitches, allSwitches).flatMap { target ->
            val banks = mapOf("Gasoline" to catalog.gasolineSlots, "Ethanol" to catalog.ethanolSlots)
            if (banks.values.none { bank -> bank.any { it.mapSwitchIndex == target.switch } }) {
                return@flatMap listOf("KFZW for map switch ${target.switch}")
            }
            // Without a blend in the logs both fuels are written.
            val fuels = if (target.ethanolPercent == null) banks.keys.toList() else policy.resolveFuelSlotWeights(
                CalibrationMapFamily.KFZW_MAIN, tables, null, target.switch, target.ethanolPercent
            ).let { listOfNotNull(it.primaryLabel, it.secondaryLabel) }.map { it.substringBefore(' ') }
            fuels.filter { fuel -> banks[fuel].orEmpty().none { it.mapSwitchIndex == target.switch } }
                .map { fuel -> "$fuel KFZW for map switch ${target.switch}" }
        }
        if (missing.isEmpty()) return null
        return missing.joinToString(", ") + (if (missing.size == 1) " is" else " are") + " not in this definition"
    }

    /** One map switch knock is taken out of, with the samples and the blend that say what and where. */
    private class Ds1SwitchTarget(val switch: Int, val samples: List<EngineLogSample>, val ethanolPercent: Double?)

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
        val overallEth = medianEthanolPct(samples)
        return targetSwitches.map { sw ->
            val swSamples = when {
                allSwitches -> samples
                hasLoggedSwitch -> loggedBySwitch[sw].orEmpty().ifEmpty { samples }
                else -> samples
            }
            Ds1SwitchTarget(sw, swSamples, medianEthanolPct(swSamples) ?: overallEth)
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
        quantizeStepDeg: Double = BOSCH_TIMING_STEP_DEG,
        minLoadPct: Double = 40.0
    ): Map<Int, KfzwKnockOverlayResult> {
        val targets = partitionDs1KnockTargets(policy, tables, samples, selectedSwitches, allSwitches)
        return targets.associate { (pair, swSamples) ->
            pair.first.zAxis.address to analyzeSamples(
                samples = swSamples,
                targetMap = pair.second,
                knockThresholdDeg = knockThresholdDeg,
                safetyMarginFactor = safetyMarginFactor,
                quantizeStepDeg = quantizeStepDeg,
                minLoadPct = minLoadPct,
                camSwitched = null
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
            val from = loggedBySwitch.filterValues { analyzeSamples(it, table.second).affectedCellCount > 0 }.keys.sorted()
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
