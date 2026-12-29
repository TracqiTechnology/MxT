package domain.model.lambdatarget

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.CalibrationDefaults
import domain.model.boostrequest.Ds1Fuel
import kotlin.math.abs

/**
 * Pure domain calculations for the Lambda Target step on ME7 and MED17.
 *
 * Orientation is always preserved natively; weights saturate to [0, 1] while targets and cell
 * overrides are never clamped (unencodable values are refused at write time under W5/W6).
 */
object LambdaTargetCalculator {

    private const val UNITY_EPS = 1e-4
    private const val WEIGHT_ONE_EPS = 1e-9
    private const val FLOOR_EPS = 1e-9

    /** Full-throttle trace point: `(rpm, lambda)`. */
    data class TracePoint(val rpm: Double, val lambda: Double)

    /** Calculated proposal for one table, along with its hand-override coordinates and changed cells. */
    data class TableProposal(
        val table: LambdaTargetTable,
        /** Table produced by the target formula alone (or the file's cells when no target was typed). */
        val calculated: Map3d,
        /** Final table shown and written: [calculated] with per-cell hand edits applied on top. */
        val proposed: Map3d,
        /** Cells whose encoded stored value differs from the file's cell. */
        val changedCells: Set<Pair<Int, Int>>,
        /** Cells explicitly overridden by hand on this table. */
        val typedCells: Set<Pair<Int, Int>>,
    ) {
        val hasStoredChange: Boolean get() = changedCells.isNotEmpty()
    }

    /** Threshold proposal for MED17 `KLTAIKRBTS`. */
    data class ThresholdProposal(
        val curve: LambdaThresholdCurve,
        val visible: Boolean,
        val proposedValueC: Double,
        val proposedMap: Map3d,
        val includedInWrite: Boolean,
    )

    /** Advisory when any proposed/overridden cell sits strictly below an active MED17 rich limit. */
    data class RichLimitAdvisory(
        val highestFloorLambda: Double,
        val fromHomMinCurve: Boolean,
        val fromKflbtsbg: Boolean,
    )

    /** Complete write/display evaluation for one UI state snapshot. */
    data class Evaluation(
        val fileFullLoadLambda: Double?,
        val tables: Map<LambdaTargetKey, TableProposal>,
        val writes: List<Pair<TableDefinition, Map3d>>,
        val changedTableKeys: List<LambdaTargetKey>,
        val threshold: ThresholdProposal?,
        val richLimitAdvisory: RichLimitAdvisory?,
        val targetUnavailableReason: String?,
    )

    /**
     * Lower median of stored lambda over all fully targeted cells (`f == 1`) in [tables],
     * or null when no cell has `f == 1` (or ME7 LDRXN is unavailable / never above 100%).
     */
    fun fullLoadMedian(
        file: LambdaTargetFile,
        tables: Collection<LambdaTargetTable>,
    ): Double? {
        val values = mutableListOf<Double>()
        for (table in tables) {
            val weights = cellWeights(file, table) ?: continue
            for (r in 0 until table.rowCount) {
                for (c in 0 until table.colCount) {
                    if (weights[r][c] >= 1.0 - WEIGHT_ONE_EPS) {
                        val v = table.map.zAxis[r][c]
                        if (v.isFinite()) values.add(v)
                    }
                }
            }
        }
        if (values.isEmpty()) return null
        values.sort()
        return values[(values.size - 1) / 2]
    }

    /**
     * Ramp weight `f in [0, 1]` for every native cell `(r, c)` of [table], or null on ME7 when
     * LDRXN is missing or never exceeds [CalibrationDefaults.LAMBDA_LOAD_START_PCT].
     */
    fun cellWeights(file: LambdaTargetFile, table: LambdaTargetTable): Array<DoubleArray>? {
        val rows = table.rowCount
        val cols = table.colCount
        if (rows == 0 || cols == 0) return emptyArray()

        return when (file.mode) {
            LambdaTargetMode.ME7_LAMFA -> {
                val loadCurve = file.loadCurve ?: return null
                val peak = loadCurve.peakLoadPct
                val loadStart = CalibrationDefaults.LAMBDA_LOAD_START_PCT
                if (!peak.isFinite() || peak <= loadStart) return null
                val loadFull = minOf(CalibrationDefaults.LAMBDA_LOAD_FULL_PCT, peak)
                val loadSpan = loadFull - loadStart
                val reqStart = CalibrationDefaults.LAMFA_REQUEST_START_PCT
                val reqSpan = CalibrationDefaults.LAMFA_REQUEST_FULL_PCT - reqStart

                Array(rows) { r ->
                    DoubleArray(cols) { c ->
                        val rpm = table.rpmAt(r, c)
                        val reqPct = table.secondaryPctAt(r, c)
                        val runningLoad = loadCurve.runningMaxAt(rpm)
                        val loadWeight = ((runningLoad - loadStart) / loadSpan).coerceIn(0.0, 1.0)
                        val reqWeight = ((reqPct - reqStart) / reqSpan).coerceIn(0.0, 1.0)
                        loadWeight * reqWeight
                    }
                }
            }

            LambdaTargetMode.MED17_DS1, LambdaTargetMode.MED17_STOCK -> {
                val loadStart = CalibrationDefaults.LAMBDA_LOAD_START_PCT
                val loadSpan = CalibrationDefaults.LAMBDA_LOAD_FULL_PCT - loadStart
                val allUnity = isEntireTableUnity(table)

                val rpmCount = table.rpmAxis.size
                val secCount = table.secondaryAxis.size
                val weights = Array(rows) { DoubleArray(cols) }

                for (rpmIdx in 0 until rpmCount) {
                    val skipRow = !allUnity && isRpmRowAllUnity(table, rpmIdx, secCount)
                    for (secIdx in 0 until secCount) {
                        val (r, c) = table.rowColFor(rpmIdx, secIdx)
                        weights[r][c] = if (skipRow) {
                            0.0
                        } else {
                            val loadPct = table.secondaryPctAt(r, c)
                            ((loadPct - loadStart) / loadSpan).coerceIn(0.0, 1.0)
                        }
                    }
                }
                weights
            }
        }
    }

    /**
     * Applies [targetLambda] to [table] using each RPM row's last zero-weight cell as its low-load
     * edge (or `1.0` if absent). Cells with `f == 0` remain byte-identical to the file.
     * When [targetLambda] is null, returns a copy of the file's cells unchanged.
     */
    fun calculateTable(
        file: LambdaTargetFile,
        table: LambdaTargetTable,
        targetLambda: Double?,
    ): Map3d {
        if (targetLambda == null || !targetLambda.isFinite()) return Map3d(table.map)
        val weights = cellWeights(file, table) ?: return Map3d(table.map)

        val z = Array(table.rowCount) { r -> table.map.zAxis[r].clone() }
        val rpmCount = table.rpmAxis.size
        val secCount = table.secondaryAxis.size
        // Order secondary indices by ascending axis breakpoint so "last zero-weight cell" is well-defined.
        val secOrder = (0 until secCount).sortedBy { table.secondaryAxis[it] }

        for (rpmIdx in 0 until rpmCount) {
            var edge = 1.0
            for (secIdx in secOrder) {
                val (r, c) = table.rowColFor(rpmIdx, secIdx)
                if (weights[r][c] <= 0.0) {
                    edge = table.map.zAxis[r][c]
                }
            }
            for (secIdx in secOrder) {
                val (r, c) = table.rowColFor(rpmIdx, secIdx)
                val f = weights[r][c]
                if (f > 0.0) {
                    z[r][c] = edge + f * (targetLambda - edge)
                }
            }
        }
        return Map3d(table.map.xAxis, table.map.yAxis, z)
    }

    /**
     * Evaluates all tables in [file] for the current inputs, switch scope, hand edits, and
     * optional threshold override.
     *
     * @param explicitTargets Explicit typed targets keyed by fuel (for DS1) or single entry
     *   (null key for ME7 / MED17 stock). Absent/null means untouched.
     * @param selectedSwitch Active DS1 map switch (0..9); ignored for ME7 and stock MED17.
     * @param allSwitches When true on DS1, propagates explicit targets of changed fuels across all
     *   10 switches (using each destination's own grid and edges).
     * @param handEdits Per-table map of `(row, col) -> typedValue`.
     * @param explicitThresholdC Explicitly typed threshold value (°C), or null if untouched.
     * @param thresholdVisibleOverride Keeps threshold visible/respects a written override when set.
     * @param storedValue Storage quantization function `(axis, value) -> storedValue` matching `BinWriteGateway.storedValue`.
     */
    fun evaluate(
        file: LambdaTargetFile,
        selectedFuel: Ds1Fuel = Ds1Fuel.GASOLINE,
        selectedSwitch: Int = 0,
        allSwitches: Boolean = false,
        explicitTargets: Map<Ds1Fuel?, Double> = emptyMap(),
        handEdits: Map<LambdaTargetKey, Map<Pair<Int, Int>, Double>> = emptyMap(),
        explicitThresholdC: Double? = null,
        lastWrittenThresholdC: Double? = null,
        storedValue: (AxisDefinition, Double) -> Double = { _, v -> v },
    ): Evaluation {
        val targetUnavailableReason = when (file.mode) {
            LambdaTargetMode.ME7_LAMFA -> {
                val load = file.loadCurve
                when {
                    file.loadCurveIssue != null -> file.loadCurveIssue
                    load == null -> "LDRXN is not in this definition — edit cells by hand"
                    load.peakLoadPct <= CalibrationDefaults.LAMBDA_LOAD_START_PCT ->
                        "LDRXN never exceeds ${CalibrationDefaults.LAMBDA_LOAD_START_PCT.toInt()}% load — edit cells by hand"
                    else -> null
                }
            }
            LambdaTargetMode.MED17_DS1, LambdaTargetMode.MED17_STOCK -> null
        }

        val medianTables: Collection<LambdaTargetTable> = when (file.mode) {
            LambdaTargetMode.ME7_LAMFA -> file.tables.values
            LambdaTargetMode.MED17_STOCK -> file.tables.values
            LambdaTargetMode.MED17_DS1 -> listOfNotNull(file.tables[LambdaTargetKey.Med17Switch(selectedFuel, selectedSwitch)])
        }
        val fileFullLoad = fullLoadMedian(file, medianTables)

        val proposals = linkedMapOf<LambdaTargetKey, TableProposal>()
        val writableScopeKeys = linkedSetOf<LambdaTargetKey>()

        for ((key, table) in file.tables) {
            val inWriteScope = when (key) {
                is LambdaTargetKey.Me7Lamfa -> true
                is LambdaTargetKey.Med17Stock -> true
                is LambdaTargetKey.Med17Switch -> allSwitches || key.mapSwitch == selectedSwitch
            }
            if (inWriteScope) writableScopeKeys.add(key)

            val targetForTable: Double? = when (key) {
                is LambdaTargetKey.Me7Lamfa -> explicitTargets[null]
                is LambdaTargetKey.Med17Stock -> explicitTargets[null]
                is LambdaTargetKey.Med17Switch -> if (inWriteScope) explicitTargets[key.fuel] else null
            }

            val calculated = calculateTable(file, table, targetForTable)
            val edits = handEdits[key].orEmpty()
            val proposed = Map3d(calculated)
            val typedCoords = linkedSetOf<Pair<Int, Int>>()
            for ((coord, value) in edits) {
                val (r, c) = coord
                if (r in 0 until table.rowCount && c in 0 until table.colCount) {
                    proposed.zAxis[r][c] = value
                    typedCoords.add(coord)
                }
            }

            val changed = linkedSetOf<Pair<Int, Int>>()
            for (r in 0 until table.rowCount) {
                for (c in 0 until table.colCount) {
                    val before = table.map.zAxis[r][c]
                    val after = storedValue(table.definition.zAxis, proposed.zAxis[r][c])
                    if (after != before) {
                        changed.add(r to c)
                    }
                }
            }
            proposals[key] = TableProposal(
                table = table,
                calculated = calculated,
                proposed = proposed,
                changedCells = changed,
                typedCells = typedCoords,
            )
        }

        val changedTableKeys = writableScopeKeys.filter { key ->
            proposals[key]?.hasStoredChange == true
        }

        // Threshold (MED17 KLTAIKRBTS): shown when any point > 300 °C.
        // Opening alone does nothing. Writes with changed tables OR alone when explicitly typed.
        val thresholdProposal = file.threshold?.let { curve ->
            val visible = curve.exceedsDefault
            val defaultProposalC = when {
                !visible -> curve.maxC
                lastWrittenThresholdC != null &&
                    curve.tempC.all { abs(it - lastWrittenThresholdC) <= 0.5 } -> lastWrittenThresholdC
                else -> CalibrationDefaults.MED17_LAMBDA_EXHAUST_C
            }
            val chosenC = explicitThresholdC ?: defaultProposalC
            val proposedMap = curve.withConstant(chosenC)
            val hasStoredThresholdChange = curve.map.zAxis.indices.any { r ->
                curve.map.zAxis[r].indices.any { c ->
                    storedValue(curve.definition.zAxis, proposedMap.zAxis[r][c]) != curve.map.zAxis[r][c]
                }
            }
            val included = visible && hasStoredThresholdChange &&
                (changedTableKeys.isNotEmpty() || explicitThresholdC != null)
            ThresholdProposal(
                curve = curve,
                visible = visible,
                proposedValueC = chosenC,
                proposedMap = proposedMap,
                includedInWrite = included,
            )
        }

        val writes = buildList {
            for (key in changedTableKeys) {
                val p = proposals.getValue(key)
                add(p.table.definition to p.proposed)
            }
            if (thresholdProposal?.includedInWrite == true) {
                add(thresholdProposal.curve.definition to thresholdProposal.proposedMap)
            }
        }

        // Rich-limit advisory (MED17 only): compare stored targets and overrides strictly below limits.
        val advisory = computeRichLimitAdvisory(
            file = file,
            proposals = proposals,
            scopeKeys = writableScopeKeys,
            storedValue = storedValue,
        )

        return Evaluation(
            fileFullLoadLambda = fileFullLoad,
            tables = proposals,
            writes = writes,
            changedTableKeys = changedTableKeys,
            threshold = thresholdProposal,
            richLimitAdvisory = advisory,
            targetUnavailableReason = targetUnavailableReason,
        )
    }

    /**
     * Full-throttle trace (highest request/load breakpoint at each RPM) for [table], comparing the
     * file's stored cells against [proposed].
     */
    fun fullThrottleTraces(
        table: LambdaTargetTable,
        proposed: Map3d,
    ): Pair<List<TracePoint>, List<TracePoint>> {
        val rpmCount = table.rpmAxis.size
        val secCount = table.secondaryAxis.size
        if (rpmCount == 0 || secCount == 0) return emptyList<TracePoint>() to emptyList()
        val highestSecIdx = (0 until secCount).maxBy { table.secondaryAxis[it] }

        val fileTrace = mutableListOf<TracePoint>()
        val propTrace = mutableListOf<TracePoint>()
        val rpmOrder = (0 until rpmCount).sortedBy { table.rpmAxis[it] }
        for (rpmIdx in rpmOrder) {
            val rpm = table.rpmAxis[rpmIdx]
            val (r, c) = table.rowColFor(rpmIdx, highestSecIdx)
            val fv = table.map.zAxis[r][c]
            val pv = proposed.zAxis[r][c]
            if (rpm.isFinite() && fv.isFinite()) fileTrace.add(TracePoint(rpm, fv))
            if (rpm.isFinite() && pv.isFinite()) propTrace.add(TracePoint(rpm, pv))
        }
        return fileTrace to propTrace
    }

    private fun computeRichLimitAdvisory(
        file: LambdaTargetFile,
        proposals: Map<LambdaTargetKey, TableProposal>,
        scopeKeys: Set<LambdaTargetKey>,
        storedValue: (AxisDefinition, Double) -> Double,
    ): RichLimitAdvisory? {
        val curve = file.richLimitCurve
        val limitMap = file.richLimitMap
        if (curve == null && limitMap == null) return null

        var highestFloor = Double.NEGATIVE_INFINITY
        var hitCurve = false
        var hitMap = false

        for (key in scopeKeys) {
            val proposal = proposals[key] ?: continue
            val table = proposal.table
            for (r in 0 until table.rowCount) {
                for (c in 0 until table.colCount) {
                    val v = storedValue(table.definition.zAxis, proposal.proposed.zAxis[r][c])
                    if (!v.isFinite()) continue
                    if (curve != null && curve.minLambdaAtHotCoolant.isFinite() &&
                        v < curve.minLambdaAtHotCoolant - FLOOR_EPS
                    ) {
                        hitCurve = true
                        if (curve.minLambdaAtHotCoolant > highestFloor) {
                            highestFloor = curve.minLambdaAtHotCoolant
                        }
                    }
                    if (limitMap != null) {
                        val loadPct = table.secondaryPctAt(r, c)
                        val rpm = table.rpmAt(r, c)
                        val floor = limitMap.floorAt(loadPct, rpm)
                        if (floor.isFinite() && v < floor - FLOOR_EPS) {
                            hitMap = true
                            if (floor > highestFloor) {
                                highestFloor = floor
                            }
                        }
                    }
                }
            }
        }
        if (!hitCurve && !hitMap) return null
        return RichLimitAdvisory(
            highestFloorLambda = highestFloor,
            fromHomMinCurve = hitCurve,
            fromKflbtsbg = hitMap,
        )
    }

    private fun isUnity(value: Double): Boolean = value.isFinite() && abs(value - 1.0) <= UNITY_EPS

    private fun isEntireTableUnity(table: LambdaTargetTable): Boolean =
        table.map.zAxis.all { row -> row.all(::isUnity) }

    private fun isRpmRowAllUnity(table: LambdaTargetTable, rpmIdx: Int, secCount: Int): Boolean {
        for (secIdx in 0 until secCount) {
            val (r, c) = table.rowColFor(rpmIdx, secIdx)
            if (!isUnity(table.map.zAxis[r][c])) return false
        }
        return true
    }
}
