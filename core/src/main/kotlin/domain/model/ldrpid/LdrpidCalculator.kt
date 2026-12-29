package domain.model.ldrpid

import data.contract.Me7LogFileContract
import domain.math.Index
import domain.math.MonotoneCubicInterpolator
import domain.math.map.Map3d
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

object LdrpidCalculator {

    data class LdrpidResult(
        val nonLinearOutput: Map3d,
        val linearOutput: Map3d,
        val kfldrl: Map3d,
        val kfldimx: Map3d,
        /** Per-cell sample count for the non-linear table [rpmIdx][dutyIdx]. Cells with 0 were interpolated. */
        val nonLinearSampleCounts: Array<IntArray> = emptyArray(),
        /** Per-cell sample count for KFLDRL [rpmIdx][pressureIdx]. Derived from non-linear table. */
        val kfldrlSampleCounts: Array<IntArray> = emptyArray(),
        /** Per-cell sample count for KFLDIMX [rpmIdx][pressureIdx]. Derived from KFLDRL. */
        val kfldimxSampleCounts: Array<IntArray> = emptyArray(),
        val logDiagnostics: List<LogDiagnosticRow> = emptyList(),
        /** Per RPM row: whether it was computed from the logs or kept from the BIN, and why. */
        val rowOutcomes: List<RowOutcome> = emptyList(),
        /**
         * Mean ambient pressure (mbar) of the rows pooled into each cell of the non-linear table [rpmIdx][dutyIdx],
         * NaN where none was. Boost over ambient plus this is the absolute pressure the cell's rows measured.
         */
        val nonLinearAmbient: Array<DoubleArray> = emptyArray()
    )

    /** What became of one RPM row of KFLDRL / KFLDIMX. */
    enum class RowOutcome {
        /** Linearized from the row's own measured boost. */
        COMPUTED,
        /** No log data of its own; interpolated between two rows that are [COMPUTED]. */
        INTERPOLATED,
        /** Kept from the BIN: boost does not rise with duty, or fewer than two duty cells were measured. */
        KEPT_NOT_RISING,
        /** Kept from the BIN: no log data at this RPM or around it. */
        KEPT_NO_DATA;

        val isKept: Boolean get() = this == KEPT_NOT_RISING || this == KEPT_NO_DATA
    }

    data class LogDiagnosticRow(
        val rpm: Double,
        val sampleCount: Int,
        val measuredDutyCells: Int,
        val averageAbsolutePressureErrorMbar: Double?,
        val maximumOvershootMbar: Double?,
        val percentWithinTolerance: Double?
    )

    private const val DEFAULT_RPM_ROWS = 8
    private const val DEFAULT_DUTY_COLS = 10

    /**
     * Derive a sensible RPM axis from log data when the map's axis is degenerate.
     * A degenerate axis is one with ≤1 rows, or one where <30% of WOT log RPM samples
     * fall within its range.
     */
    internal fun deriveRpmAxis(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        existingAxis: Array<Double>,
        numRows: Int = DEFAULT_RPM_ROWS
    ): Array<Double> {
        val rpms = values[Me7LogFileContract.Header.RPM_COLUMN_HEADER] ?: return existingAxis
        val throttles = values[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] ?: return existingAxis

        // Collect WOT RPM samples (throttle >= 80%)
        val wotRpms = rpms.zip(throttles).filter { it.second >= 80.0 }.map { it.first }
        if (wotRpms.isEmpty()) return existingAxis

        val minRpm = wotRpms.min()
        val maxRpm = wotRpms.max()

        // Check if existing axis is adequate: ≥2 rows and covers ≥30% of WOT data range
        if (existingAxis.size >= 2) {
            val axisMin = existingAxis.first()
            val axisMax = existingAxis.last()
            val coveredSamples = wotRpms.count { it in axisMin..axisMax }
            val coverage = coveredSamples.toDouble() / wotRpms.size
            if (coverage >= 0.3) return existingAxis
        }

        // Build a new RPM axis covering the WOT data range
        // Round to nearest 500 RPM for clean breakpoints
        val roundedMin = (floor(minRpm / 500.0) * 500).coerceAtLeast(1000.0)
        val roundedMax = (ceil(maxRpm / 500.0) * 500).coerceAtMost(9000.0)
        if (roundedMax <= roundedMin) return arrayOf(roundedMin)
        val rowCount = minOf(
            numRows,
            ((roundedMax - roundedMin) / 500.0).toInt() + 1
        ).coerceAtLeast(2)
        val step = (roundedMax - roundedMin) / (rowCount - 1)

        return Array(rowCount) { i -> roundedMin + step * i }
    }

    /**
     * Derive a sensible duty cycle axis when the map's X axis is degenerate.
     */
    internal fun deriveDutyAxis(
        existingAxis: Array<Double>,
        numCols: Int = DEFAULT_DUTY_COLS
    ): Array<Double> {
        if (existingAxis.size >= 2) return existingAxis
        // Standard duty cycle breakpoints from 0 to 95%
        val step = 95.0 / (numCols - 1)
        return Array(numCols) { i -> (step * i).roundToInt().toDouble() }
    }

    fun calculateNonLinearTable(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        kfldrlMap: Map3d,
        wastegateSpringPsi: Double? = null,
        filterTransients: Boolean = false
    ): Map3d = calculateNonLinearTableWithCounts(
        values = values,
        kfldrlMap = kfldrlMap,
        wastegateSpringPsi = wastegateSpringPsi,
        filterTransients = filterTransients
    ).first

    /**
     * Calculate the non-linear boost table and return per-cell sample counts.
     * Cells with count=0 were interpolated rather than measured.
     */
    fun calculateNonLinearTableWithCounts(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        kfldrlMap: Map3d,
        wastegateSpringPsi: Double? = null,
        filterTransients: Boolean = false
    ): Pair<Map3d, Array<IntArray>> =
        pool(values, kfldrlMap, wastegateSpringPsi, filterTransients).let { it.table to it.counts }

    private class Pooled(val table: Map3d, val counts: Array<IntArray>, val ambient: Array<DoubleArray>)

    internal fun isSpoolTransient(
        row: Int,
        pressure: List<Double>,
        duty: List<Double>,
        timestamps: List<Double>?
    ): Boolean {
        if (row == 0) return false
        val previousTime = timestamps?.getOrNull(row - 1)
        val time = timestamps?.getOrNull(row)
        val interval = if (previousTime != null && time != null && previousTime.isFinite() &&
            time.isFinite() && time > previousTime && time - previousTime < 2.0
        ) time - previousTime else null
        val deltaPressure = kotlin.math.abs(pressure[row] - pressure[row - 1])
        val deltaDuty = kotlin.math.abs(duty[row] - duty[row - 1])
        return (if (interval != null) deltaPressure / interval > 1500.0 else deltaPressure > 120.0) || deltaDuty > 15.0
    }

    private fun pool(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        kfldrlMap: Map3d,
        wastegateSpringPsi: Double?,
        filterTransients: Boolean,
        sweepCurve: FixedDutyMeasurements.Curve? = null
    ): Pooled {
        val throttlePlateAngles = values[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]!!
        val rpms = values[Me7LogFileContract.Header.RPM_COLUMN_HEADER]!!
        val dutyCycles = values[Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER]!!
        val barometricPressures = values[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER]!!
        val absoluteBoostPressures = values[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!
        val timestamps = values[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]

        val rpmAxis = sweepCurve?.rpm ?: deriveRpmAxis(values, kfldrlMap.yAxis)
        val dutyAxis = deriveDutyAxis(kfldrlMap.xAxis)

        val nonLinearTable = Array(rpmAxis.size) { Array(dutyAxis.size) { 0.0 } }
        val pressure = Array(rpmAxis.size) { DoubleArray(dutyAxis.size) }
        val count = Array(rpmAxis.size) { DoubleArray(dutyAxis.size) }
        val sampleCounts = Array(rpmAxis.size) { IntArray(dutyAxis.size) }
        val ambient = Array(rpmAxis.size) { DoubleArray(dutyAxis.size) }

        val n = minOf(
            throttlePlateAngles.size,
            rpms.size,
            dutyCycles.size,
            barometricPressures.size,
            absoluteBoostPressures.size
        )
        for (i in 0 until n) {
            val tps = throttlePlateAngles[i]
            val rpm = rpms[i]
            val dutyCycle = dutyCycles[i]
            val barometricPressure = barometricPressures[i]
            val absoluteBoostPressure = absoluteBoostPressures[i]
            if (!tps.isFinite() || !rpm.isFinite() || !dutyCycle.isFinite() ||
                !barometricPressure.isFinite() || !absoluteBoostPressure.isFinite()
            ) continue
            if (tps >= 80) {
                if (filterTransients && isSpoolTransient(i, absoluteBoostPressures, dutyCycles, timestamps)) continue
                val relativeBoostPressure = absoluteBoostPressure - barometricPressure

                val rpmIndex = Index.getInsertIndex(rpmAxis.toList(), rpm)
                val dutyCycleIndex = Index.getInsertIndex(dutyAxis.toList(), dutyCycle)

                if (relativeBoostPressure.isFinite() && relativeBoostPressure > 0) {
                    pressure[rpmIndex][dutyCycleIndex] += relativeBoostPressure
                    count[rpmIndex][dutyCycleIndex] += 1
                    ambient[rpmIndex][dutyCycleIndex] += barometricPressure
                    sampleCounts[rpmIndex][dutyCycleIndex]++
                }
            }
        }

        for (j in nonLinearTable.indices) {
            for (k in nonLinearTable[j].indices) {
                nonLinearTable[j][k] = if (count[j][k] != 0.0) {
                    (pressure[j][k] / count[j][k]) * 0.0145038
                } else {
                    pressure[j][k] * 0.0145038
                }
            }
        }

        val measuredRuns = sweepCurve?.sweep()?.runs.orEmpty()
        for (row in ambient.indices) {
            for (column in ambient[row].indices) {
                ambient[row][column] /= count[row][column]
                if (sampleCounts[row][column] != 0) continue
                val interpolation = sweepCurve?.interpolated(dutyAxis[column], row, measuredRuns) ?: continue
                nonLinearTable[row][column] = interpolation.boost * 0.0145038
                ambient[row][column] = interpolation.ambient
                sampleCounts[row][column] = interpolation.count
            }
            fillUnmeasuredCells(nonLinearTable[row], sampleCounts[row], dutyAxis, wastegateSpringPsi)
        }
        return Pooled(Map3d(dutyAxis, rpmAxis, nonLinearTable), sampleCounts, ambient)
    }

    /**
     * Fills the duty cells a row has no samples for (they hold 0) from its measured cells:
     * interior gaps by monotone cubic (linear below three points), the ends by extrapolation.
     * A row without a measured cell is left alone.
     */
    private fun fillUnmeasuredCells(
        row: Array<Double>,
        counts: IntArray,
        dutyAxis: Array<Double>,
        wastegateSpringPsi: Double? = null
    ) {
        val filledIndices = row.indices.filter { counts[it] > 0 }
        if (filledIndices.isEmpty()) return
        val firstFilled = filledIndices.first()
        val lastFilled = filledIndices.last()

        // Interior gaps: monotone cubic if enough data
        if (filledIndices.size >= 3) {
            val knownX = filledIndices.map { dutyAxis[it] }.toDoubleArray()
            val knownY = filledIndices.map { row[it] }.toDoubleArray()
            for (i in (firstFilled + 1) until lastFilled) {
                if (row[i] == 0.0) {
                    row[i] = MonotoneCubicInterpolator.interpolate(knownX, knownY, dutyAxis[i])
                }
            }
        } else {
            for (i in (firstFilled + 1) until lastFilled) {
                if (row[i] == 0.0) {
                    val left = filledIndices.lastOrNull { it < i }
                    val right = filledIndices.firstOrNull { it > i }
                    if (left != null && right != null) {
                        val span = dutyAxis[right] - dutyAxis[left]
                        val t = if (span == 0.0) 0.0 else
                            (dutyAxis[i] - dutyAxis[left]) / span
                        row[i] = row[left] + t * (row[right] - row[left])
                    }
                }
            }
        }

        // Hold rightmost measured boost beyond the highest logged duty (never extrapolate above logged duties)
        for (i in (lastFilled + 1) until row.size) {
            if (row[i] == 0.0) {
                row[i] = row[lastFilled]
            }
        }

        // Below leftmost measured duty:
        // When wastegateSpringPsi is provided, anchor 0% duty at cracking/spring pressure;
        // otherwise hold the lowest logged duty's boost (never extrapolate below logged duties).
        for (i in 0 until firstFilled) {
            if (row[i] == 0.0) {
                row[i] = if (wastegateSpringPsi != null && wastegateSpringPsi > 0.0) {
                    val dutyThere = dutyAxis[firstFilled].coerceAtLeast(1.0)
                    val spring = minOf(wastegateSpringPsi, row[firstFilled] * 0.95).coerceAtLeast(0.1)
                    val t = (dutyAxis[i] / dutyThere).coerceIn(0.0, 1.0)
                    (spring + t * (row[firstFilled] - spring)).coerceAtLeast(0.1)
                } else {
                    row[firstFilled]
                }
            }
        }

        // Enforce minimum and monotonicity on the filled cells
        for (i in row.indices) {
            if (counts[i] == 0 && (row[i] <= 0.0 || !row[i].isFinite())) {
                row[i] = 0.1
            }
        }
        for (i in 1 until row.size) {
            if (counts[i] == 0 && row[i] < row[i - 1]) {
                row[i] = row[i - 1] + 0.01
            }
        }
    }

    /**
     * Whether one row of the non-linear table is a curve KFLDRL can linearize. Linearizing inverts
     * pvd = f(ldtvm) (FR LDRPID, APP 1.), which needs boost to rise with duty: at least two measured
     * duty cells, each above the one before, and no cell of the row below its left neighbour.
     * A row that fails keeps the BIN's KFLDRL and KFLDIMX rows.
     */
    fun isLinearizable(row: Array<Double>, counts: IntArray): Boolean {
        val measured = row.indices.filter { counts.getOrElse(it) { 0 } > 0 }
        return measured.size >= 2 &&
            measured.zipWithNext().all { (lower, higher) -> row[higher] > row[lower] } &&
            neverFalls(row)
    }

    private fun neverFalls(row: Array<Double>): Boolean =
        (1 until row.size).all { row[it] >= row[it - 1] }

    /**
     * The linear table, KFLDRL and KFLDIMX of a non-linear table with [counts] samples per cell.
     * Only rows that pass [isLinearizable], and rows without data lying between two such rows, are
     * computed. Every other row keeps the BIN's, and has no linear boost line.
     */
    private fun deriveTables(
        nonLinear: Map3d,
        counts: Array<IntArray>,
        kfldrlMap: Map3d,
        kfldimxMap: Map3d,
        storedLoad: (Double) -> Double,
        wastegateSpringPsi: Double? = null,
        allowExpandPastNative: Boolean = false,
        maxEncodableX: Double? = null,
        maxRequestMbar: Double? = null,
        baseBoostOverAmbientByRpm: List<Double>? = null
    ): LdrpidResult {
        val measuredRows = counts.indices.filter { counts[it].sum() > 0 }
        val rising = measuredRows.filter { isLinearizable(nonLinear.zAxis[it], counts[it]) }.toSet()
        val betweenRising = counts.indices.filter { row ->
            row !in measuredRows &&
                measuredRows.lastOrNull { it < row }?.let { it in rising } == true &&
                measuredRows.firstOrNull { it > row }?.let { it in rising } == true
        }
        // A row between two computed rows that holds nothing yet is read off them.
        val interpolated = interpolateUnsupportedRpmRows(nonLinear.zAxis, nonLinear.yAxis, rising.sorted())
        val shown = Array(nonLinear.zAxis.size) { row ->
            if (row in betweenRising && nonLinear.zAxis[row].all { it == 0.0 }) interpolated[row]
            else nonLinear.zAxis[row].copyOf()
        }
        val outcomes = shown.indices.map { row ->
            when {
                row in rising -> RowOutcome.COMPUTED
                row in measuredRows -> RowOutcome.KEPT_NOT_RISING
                row !in betweenRising -> RowOutcome.KEPT_NO_DATA
                neverFalls(shown[row]) -> RowOutcome.INTERPOLATED
                else -> RowOutcome.KEPT_NOT_RISING
            }
        }
        val useSpring = wastegateSpringPsi != null && wastegateSpringPsi > 0.0
        val risingSpans = rising.associateWith { row ->
            val measured = counts[row].indices.filter { counts[row][it] > 0 }
            val lo = if (useSpring) 0 else measured.first()
            lo..measured.last()
        }
        val spans = shown.indices.map { row ->
            when {
                outcomes[row].isKept -> null
                row in risingSpans -> risingSpans.getValue(row)
                else -> {
                    val lower = rising.filter { it < row }.maxOrNull()?.let { risingSpans[it] }
                    val upper = rising.filter { it > row }.minOrNull()?.let { risingSpans[it] }
                    if (lower != null && upper != null) {
                        minOf(lower.first, upper.first)..maxOf(lower.last, upper.last)
                    } else null
                }
            }
        }
        // A kept row is empty to the calculations below, which then take the BIN's row for it.
        val curves = Array(shown.size) { row ->
            if (outcomes[row].isKept) Array(shown[row].size) { 0.0 } else shown[row]
        }
        val linear = calculateLinearTable(curves, kfldrlMap, nonLinear.xAxis, nonLinear.yAxis, spans = spans)
        val kfldrl = calculateKfldrl(curves, linear.zAxis, kfldrlMap, nonLinear.xAxis, nonLinear.yAxis, spans = spans)
        val kfldimx = calculateKfldimx(
            curves, linear.zAxis, kfldrlMap, kfldimxMap, nonLinear.xAxis, nonLinear.yAxis, storedLoad,
            allowExpandPastNative = allowExpandPastNative,
            maxEncodableX = maxEncodableX,
            spans = spans,
            maxRequestMbar = maxRequestMbar,
            baseBoostOverAmbientByRpm = baseBoostOverAmbientByRpm
        )

        val sourceCounts = Array(counts.size) { row ->
            if (outcomes[row].isKept) IntArray(counts[row].size) else counts[row]
        }
        val kfldrlCounts = deriveKfldrlSampleCounts(shown, linear.zAxis, sourceCounts, kfldrlMap)
        val kfldimxCounts = deriveKfldimxSampleCounts(kfldrlCounts, kfldrl, kfldimx, linear, baseBoostOverAmbientByRpm)

        return LdrpidResult(
            nonLinearOutput = Map3d(nonLinear.xAxis, nonLinear.yAxis, shown),
            linearOutput = linear,
            kfldrl = kfldrl,
            kfldimx = kfldimx,
            nonLinearSampleCounts = counts,
            kfldrlSampleCounts = kfldrlCounts,
            kfldimxSampleCounts = kfldimxCounts,
            rowOutcomes = outcomes
        )
    }

    /**
     * The tables after the user edited the non-linear table from [previous] to [edited]. Where a
     * measured cell changed, the row's filled cells follow it (a filled cell the user had typed
     * over stays), so that correcting an outlier gives the curve the correction describes.
     */
    fun recompute(
        previous: Map3d,
        edited: Map3d,
        counts: Array<IntArray>,
        kfldrlMap: Map3d,
        kfldimxMap: Map3d,
        storedLoad: (Double) -> Double = { it },
        wastegateSpringPsi: Double? = null,
        allowExpandPastNative: Boolean = false,
        maxEncodableX: Double? = null,
        maxRequestMbar: Double? = null,
        baseBoostOverAmbientByRpm: List<Double>? = null
    ): LdrpidResult {
        val z = Array(edited.zAxis.size) { edited.zAxis[it].copyOf() }
        for (row in z.indices) {
            val before = previous.zAxis[row]
            if (z[row].indices.none { counts[row][it] > 0 && z[row][it] != before[it] }) continue
            fun filledFrom(source: Array<Double>) =
                Array(source.size) { if (counts[row][it] > 0) source[it] else 0.0 }
                    .also { fillUnmeasuredCells(it, counts[row], edited.xAxis, wastegateSpringPsi) }
            val oldFill = filledFrom(before)
            val newFill = filledFrom(z[row])
            for (column in z[row].indices) {
                if (counts[row][column] == 0 && z[row][column] == oldFill[column]) {
                    z[row][column] = newFill[column]
                }
            }
        }
        return deriveTables(
            Map3d(edited.xAxis, edited.yAxis, z), counts, kfldrlMap, kfldimxMap, storedLoad,
            wastegateSpringPsi = wastegateSpringPsi,
            allowExpandPastNative = allowExpandPastNative,
            maxEncodableX = maxEncodableX,
            maxRequestMbar = maxRequestMbar,
            baseBoostOverAmbientByRpm = baseBoostOverAmbientByRpm
        )
    }

    /**
     * The linearised boost of each RPM row: the straight line through the row's lowest and highest
     * logged duty points (or 0 % when a wastegate spring anchors it), read at each duty breakpoint
     * of [xAxis] (FR LDRPID, APP 1.). Cells outside [spans] hold the end boost of the span.
     */
    fun calculateLinearTable(
        nonLinearTable: Array<Array<Double>>,
        kfldrlMap: Map3d,
        xAxis: Array<Double> = kfldrlMap.xAxis,
        yAxis: Array<Double> = kfldrlMap.yAxis,
        spans: List<IntRange?>? = null
    ): Map3d {
        if (nonLinearTable.isEmpty() || nonLinearTable[0].isEmpty()) {
            return Map3d(xAxis, yAxis, emptyArray())
        }
        val linearTable = Array(nonLinearTable.size) { Array(nonLinearTable[0].size) { 0.0 } }

        for (rowIndex in nonLinearTable.indices) {
            val row = nonLinearTable[rowIndex]
            if (spans != null) {
                val span = spans.getOrNull(rowIndex) ?: continue
                val lo = span.first.coerceIn(0, row.lastIndex)
                val hi = span.last.coerceIn(0, row.lastIndex)
                if (hi <= lo) continue
                val min = row[lo]
                val max = row[hi]
                if (!min.isFinite() || !max.isFinite() || min <= 0.0 || max <= min) continue
                val usableAxis = xAxis.size == row.size && xAxis[hi] > xAxis[lo] &&
                    (lo + 1..hi).all { xAxis[it] >= xAxis[it - 1] }
                for (columnIndex in row.indices) {
                    val t = when {
                        columnIndex <= lo -> 0.0
                        columnIndex >= hi -> 1.0
                        usableAxis -> ((xAxis[columnIndex] - xAxis[lo]) / (xAxis[hi] - xAxis[lo])).coerceIn(0.0, 1.0)
                        else -> (columnIndex - lo).toDouble() / (hi - lo)
                    }
                    linearTable[rowIndex][columnIndex] = min + (max - min) * t
                }
            } else {
                val supported = row.filter { it > 0.0 && it.isFinite() }
                if (supported.isEmpty()) continue
                val min = supported.min()
                val max = supported.max()
                val fractions = dutyFractions(xAxis, row.size)
                for (columnIndex in row.indices) {
                    linearTable[rowIndex][columnIndex] = min + (max - min) * fractions[columnIndex]
                }
            }
        }

        return Map3d(xAxis, yAxis, linearTable)
    }

    /**
     * Where each of the [columns] duty breakpoints lies between the first and the last one. A duty
     * axis that cannot place them (wrong size, not strictly increasing) spreads them evenly.
     */
    private fun dutyFractions(dutyAxis: Array<Double>, columns: Int): DoubleArray {
        val usable = columns > 1 && dutyAxis.size == columns &&
            dutyAxis.last() > dutyAxis.first() &&
            (1 until columns).all { dutyAxis[it] >= dutyAxis[it - 1] }
        return DoubleArray(columns) { column ->
            when {
                columns <= 1 -> 0.0
                usable -> (dutyAxis[column] - dutyAxis.first()) / (dutyAxis.last() - dutyAxis.first())
                else -> column.toDouble() / (columns - 1)
            }
        }
    }

    fun calculateKfldrl(
        nonLinearTable: Array<Array<Double>>,
        linearTable: Array<Array<Double>>,
        kfldrlMap: Map3d,
        dutyAxis: Array<Double> =
            if (kfldrlMap.xAxis.size >= 2) kfldrlMap.xAxis else deriveDutyAxis(kfldrlMap.xAxis),
        rpmAxis: Array<Double> = kfldrlMap.yAxis,
        spans: List<IntRange?>? = null
    ): Map3d {
        val kfldrl = Array(nonLinearTable.size) { i ->
            val span = spans?.getOrNull(i)
            if (spans != null && (span == null || span.last <= span.first)) {
                return@Array Array(linearTable[i].size) { column ->
                    kfldrlMap.zAxis.getOrNull(i)?.getOrNull(column) ?: 0.0
                }
            }
            val indices = if (span != null) {
                span.first.coerceIn(0, nonLinearTable[i].lastIndex)..span.last.coerceIn(0, nonLinearTable[i].lastIndex)
            } else {
                nonLinearTable[i].indices
            }
            // Pair boost→duty and sort by boost so interpolation x-axis is ascending
            val pairs = indices.map { c -> nonLinearTable[i][c] to dutyAxis[c] }
                .filter { it.first > 0.0 && it.first.isFinite() }
                .sortedBy { it.first }
            if (pairs.size < 2) {
                return@Array Array(linearTable[i].size) { column ->
                    kfldrlMap.zAxis.getOrNull(i)?.getOrNull(column) ?: 0.0
                }
            }
            val sortedBoost = pairs.map { it.first }.toDoubleArray()
            val sortedDuty = pairs.map { it.second }.toDoubleArray()
            Array(nonLinearTable[i].size) { j ->
                when {
                    span != null && j <= span.first -> dutyAxis[span.first]
                    span != null && j >= span.last -> dutyAxis[span.last]
                    else -> {
                        val result = MonotoneCubicInterpolator.interpolate(sortedBoost, sortedDuty, linearTable[i][j])
                        if (result.isNaN()) 0.0 else result
                    }
                }
            }
        }
        return Map3d(dutyAxis, rpmAxis, kfldrl)
    }

    fun calculateKfldimx(
        nonLinearTable: Array<Array<Double>>,
        linearTable: Array<Array<Double>>,
        kfldrlMap: Map3d,
        kfldimxMap: Map3d,
        dutyAxis: Array<Double> =
            if (kfldrlMap.xAxis.size >= 2) kfldrlMap.xAxis else deriveDutyAxis(kfldrlMap.xAxis),
        rpmAxis: Array<Double> = kfldimxMap.yAxis,
        storedLoad: (Double) -> Double = { it },
        allowExpandPastNative: Boolean = false,
        maxEncodableX: Double? = null,
        spans: List<IntRange?>? = null,
        maxRequestMbar: Double? = null,
        baseBoostOverAmbientByRpm: List<Double>? = null
    ): Map3d {
        if (linearTable.isEmpty() || linearTable[0].isEmpty() || nonLinearTable.isEmpty()) {
            return Map3d(kfldimxMap.xAxis, kfldimxMap.yAxis, emptyArray())
        }
        if (kfldimxMap.xAxis.size < 2 && dutyAxis.size < 2) {
            return Map3d(kfldimxMap.xAxis, kfldimxMap.yAxis, emptyArray())
        }
        val supportedBoost = linearTable.indices.flatMap { i ->
            val shift = baseBoostOverAmbientByRpm?.getOrNull(i)?.takeIf { it.isFinite() } ?: 0.0
            linearTable[i].filter { it > 0.0 && it.isFinite() }.map { (it * 68.9476 - shift).coerceAtLeast(0.0) }
        }
        if (supportedBoost.isEmpty()) {
            return Map3d(kfldimxMap.xAxis, kfldimxMap.yAxis, kfldimxMap.zAxis)
        }

        val targetXAxisSize = if (kfldimxMap.xAxis.size >= 2) kfldimxMap.xAxis.size else DEFAULT_DUTY_COLS
        val kfldimxXAxis = Array(targetXAxisSize) { 0.0 }
        val observedMin = floor(supportedBoost.min() / 100.0) * 100
        val observedMax = ceil(supportedBoost.max() / 100.0) * 100
        // The linked KFLDIMX pressure axis has a fixed binary representation.
        // Keep log-derived breakpoints inside the existing calibration envelope
        // so high-boost logs cannot generate an axis the ECU cannot encode.
        val nativeMin = kfldimxMap.xAxis.minOrNull()
        val nativeMax = kfldimxMap.xAxis.maxOrNull()
        val nativeEnvelopeIsUsable = nativeMin != null && nativeMax != null && nativeMax > nativeMin
        val nativeHasRepeatedBreakpoint = kfldimxMap.xAxis.size == kfldimxXAxis.size &&
            nativeEnvelopeIsUsable &&
            (1 until kfldimxMap.xAxis.size).all { kfldimxMap.xAxis[it] >= kfldimxMap.xAxis[it - 1] } &&
            (1 until kfldimxMap.xAxis.size).any { kfldimxMap.xAxis[it] == kfldimxMap.xAxis[it - 1] }
        val observedRangeOverlapsNative = nativeEnvelopeIsUsable &&
            observedMax > nativeMin && observedMin < nativeMax
        val requestMax = maxRequestMbar?.takeIf { it.isFinite() && it > 0.0 }?.let { ceil(it / 100.0) * 100.0 }
        val min = if (observedRangeOverlapsNative) maxOf(observedMin, nativeMin) else observedMin
        val rawMax = when {
            allowExpandPastNative && nativeEnvelopeIsUsable ->
                maxOf(observedMax, nativeMax, requestMax ?: Double.NEGATIVE_INFINITY)
            requestMax != null && nativeEnvelopeIsUsable && requestMax > nativeMax ->
                requestMax
            observedRangeOverlapsNative ->
                maxOf(minOf(observedMax, nativeMax), minOf(requestMax ?: Double.NEGATIVE_INFINITY, nativeMax))
            else ->
                maxOf(observedMax, requestMax ?: Double.NEGATIVE_INFINITY)
        }
        val max = if (maxEncodableX != null && maxEncodableX.isFinite() && maxEncodableX > min) {
            minOf(rawMax, maxEncodableX)
        } else rawMax
        val requestExceedsNative = requestMax != null && nativeEnvelopeIsUsable && requestMax > nativeMax
        if ((nativeHasRepeatedBreakpoint && !requestExceedsNative) ||
            (nativeEnvelopeIsUsable && !observedRangeOverlapsNative && !requestExceedsNative)
        ) {
            for (i in kfldimxXAxis.indices) {
                kfldimxXAxis[i] = kfldimxMap.xAxis[i]
            }
        } else {
            val minStored = storedLoad(min)
            val maxStored = storedLoad(max)
            val interval = if (kfldimxXAxis.size > 1) (maxStored - minStored) / (kfldimxXAxis.size - 1) else 0.0
            for (i in kfldimxXAxis.indices) {
                kfldimxXAxis[i] = storedLoad(minStored + interval * i)
            }
        }

        val kfldimx = Array(nonLinearTable.size) { i ->
            val span = spans?.getOrNull(i)
            if (spans != null && (span == null || span.last <= span.first)) {
                return@Array keptKfldimxRow(kfldimxMap, i, kfldimxXAxis)
            }
            val indices = if (span != null) {
                span.first.coerceIn(0, linearTable[i].lastIndex)..span.last.coerceIn(0, linearTable[i].lastIndex)
            } else {
                linearTable[i].indices
            }
            // Each RPM row uses its own boost→duty relationship strictly over its fit span.
            // When CWLDIMX > 0, KFLDIMX columns measure boost over base boost rather than ambient.
            val shift = baseBoostOverAmbientByRpm?.getOrNull(i)?.takeIf { it.isFinite() } ?: 0.0
            val pairs = indices.mapNotNull { c ->
                val raw = linearTable[i][c]
                if (!raw.isFinite() || raw <= 0.0 || !dutyAxis[c].isFinite()) return@mapNotNull null
                (raw * 68.9476 - shift) to dutyAxis[c]
            }.sortedBy { it.first }
            if (pairs.size < 2) {
                return@Array keptKfldimxRow(kfldimxMap, i, kfldimxXAxis)
            }
            val sortedBoost = pairs.map { it.first }.toDoubleArray()
            val sortedDuty = pairs.map { it.second }.toDoubleArray()
            Array(kfldimxXAxis.size) { j ->
                val v = MonotoneCubicInterpolator.interpolate(sortedBoost, sortedDuty, kfldimxXAxis[j])
                if (v.isFinite()) v else 0.0
            }
        }

        return Map3d(kfldimxXAxis, rpmAxis, kfldimx)
    }

    /**
     * A KFLDIMX row that is not recomputed: the BIN's row read at the breakpoints [xAxis] being
     * written, the way the ECU looks the map up (linear between breakpoints, held at the ends).
     * Keeping the stored numbers instead would move each of them to a different boost pressure.
     */
    private fun keptKfldimxRow(kfldimxMap: Map3d, row: Int, xAxis: Array<Double>): Array<Double> {
        val stored = kfldimxMap.zAxis.getOrNull(row) ?: return Array(xAxis.size) { 0.0 }
        val from = kfldimxMap.xAxis
        if (from.size == stored.size && from.size == xAxis.size && xAxis.indices.all { xAxis[it] == from[it] }) {
            return stored.copyOf()
        }
        val readable = from.size == stored.size && from.size >= 2 &&
            from.last() > from.first() &&
            (1 until from.size).all { from[it] > from[it - 1] }
        if (!readable) return Array(xAxis.size) { stored.getOrNull(it) ?: 0.0 }
        return Array(xAxis.size) { column ->
            val x = xAxis[column]
            val upper = from.indexOfFirst { it > x }
            when {
                x <= from.first() -> stored.first()
                upper < 0 -> stored.last()
                else -> {
                    val lower = upper - 1
                    val fraction = (x - from[lower]) / (from[upper] - from[lower])
                    stored[lower] + fraction * (stored[upper] - stored[lower])
                }
            }
        }
    }

    /**
     * Derive KFLDRL sample counts from the non-linear table counts.
     * For each KFLDRL cell (RPM × pressure), find the non-linear duty column
     * whose boost contributed via interpolation and copy its count.
     */
    fun deriveKfldrlSampleCounts(
        nonLinearTable: Array<Array<Double>>,
        linearTable: Array<Array<Double>>,
        nonLinearCounts: Array<IntArray>,
        kfldrlMap: Map3d
    ): Array<IntArray> {
        if (nonLinearTable.isEmpty() || nonLinearTable[0].isEmpty()) {
            return Array(kfldrlMap.yAxis.size) { IntArray(kfldrlMap.xAxis.size) }
        }
        return Array(nonLinearTable.size) { rpmIdx ->
            val boostValues = nonLinearTable[rpmIdx]
            IntArray(linearTable[rpmIdx].size) { colIdx ->
                val targetBoost = linearTable[rpmIdx][colIdx]
                val nearestDutyIdx = boostValues.indices.minByOrNull {
                    kotlin.math.abs(boostValues[it] - targetBoost)
                } ?: 0
                if (rpmIdx < nonLinearCounts.size && nearestDutyIdx < nonLinearCounts[rpmIdx].size) {
                    nonLinearCounts[rpmIdx][nearestDutyIdx]
                } else 0
            }
        }
    }

    /**
     * Derive KFLDIMX sample counts from KFLDRL counts.
     * For each KFLDIMX cell, find the corresponding KFLDRL column via index lookup.
     */
    fun deriveKfldimxSampleCounts(
        kfldrlCounts: Array<IntArray>,
        kfldrlMap: Map3d,
        kfldimxMap: Map3d,
        linearTable: Map3d? = null,
        baseBoostOverAmbientByRpm: List<Double>? = null
    ): Array<IntArray> {
        if (kfldrlCounts.isEmpty()) {
            return Array(kfldimxMap.yAxis.size) { IntArray(kfldimxMap.xAxis.size) }
        }
        return Array(kfldimxMap.yAxis.size) { rpmIdx ->
            val kfldrlRpmIdx = if (kfldrlMap.yAxis.isNotEmpty()) {
                Index.getInsertIndex(kfldrlMap.yAxis.toList(), kfldimxMap.yAxis.getOrElse(rpmIdx) { 0.0 })
            } else rpmIdx
            val shift = baseBoostOverAmbientByRpm?.getOrNull(kfldrlRpmIdx)?.takeIf { it.isFinite() } ?: 0.0
            IntArray(kfldimxMap.xAxis.size) { colIdx ->
                val targetPressureMbar = kfldimxMap.xAxis.getOrElse(colIdx) { 0.0 }
                val pressureRow = linearTable?.zAxis?.getOrNull(kfldrlRpmIdx)
                val kfldrlColIdx = if (!pressureRow.isNullOrEmpty()) {
                    pressureRow.indices.minByOrNull { index ->
                        kotlin.math.abs((pressureRow[index] * 68.9476 - shift) - targetPressureMbar)
                    } ?: 0
                } else if (kfldrlMap.xAxis.isNotEmpty()) {
                    Index.getInsertIndex(kfldrlMap.xAxis.toList(), targetPressureMbar)
                } else {
                    colIdx
                }
                if (kfldrlRpmIdx < kfldrlCounts.size && kfldrlColIdx < kfldrlCounts[kfldrlRpmIdx].size) {
                    kfldrlCounts[kfldrlRpmIdx][kfldrlColIdx]
                } else 0
            }
        }
    }

    /**
     * Calculate all LDRPID tables with per-cell sample counts for confidence display.
     * [storedLoad] gives the load breakpoint KFLDIMX's x axis reads back after storing a value.
     */
    fun calculateWithCounts(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        kfldrlMap: Map3d,
        kfldimxMap: Map3d,
        storedLoad: (Double) -> Double = { it },
        wastegateSpringPsi: Double? = null,
        filterTransients: Boolean = false,
        allowExpandPastNative: Boolean = false,
        maxEncodableX: Double? = null,
        sweepCurve: FixedDutyMeasurements.Curve? = null,
        maxRequestMbar: Double? = null,
        baseBoostOverAmbientByRpm: List<Double>? = null
    ): LdrpidResult {
        val pooled = pool(values, kfldrlMap, wastegateSpringPsi, filterTransients, sweepCurve)
        val measuredNonLinear = pooled.table
        val nonLinearCounts = pooled.counts
        val result = deriveTables(
            measuredNonLinear, nonLinearCounts, kfldrlMap, kfldimxMap, storedLoad,
            wastegateSpringPsi = wastegateSpringPsi,
            allowExpandPastNative = allowExpandPastNative,
            maxEncodableX = maxEncodableX,
            maxRequestMbar = maxRequestMbar,
            baseBoostOverAmbientByRpm = baseBoostOverAmbientByRpm
        )
        return result.copy(
            logDiagnostics = analyzeLogDiagnostics(values, result.nonLinearOutput.yAxis, nonLinearCounts),
            nonLinearAmbient = pooled.ambient
        )
    }

    private fun interpolateUnsupportedRpmRows(
        source: Array<Array<Double>>,
        rpmAxis: Array<Double>,
        supportedRows: List<Int>
    ): Array<Array<Double>> {
        val result = Array(source.size) { row -> source[row].copyOf() }
        if (supportedRows.size < 2) return result

        for (row in source.indices) {
            if (row in supportedRows) continue
            val lower = supportedRows.lastOrNull { it < row } ?: continue
            val upper = supportedRows.firstOrNull { it > row } ?: continue
            val span = rpmAxis[upper] - rpmAxis[lower]
            val fraction = if (span == 0.0) 0.0 else (rpmAxis[row] - rpmAxis[lower]) / span
            for (column in result[row].indices) {
                result[row][column] =
                    result[lower][column] + fraction * (result[upper][column] - result[lower][column])
            }
        }
        return result
    }

    fun analyzeLogDiagnostics(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        rpmAxis: Array<Double>,
        nonLinearCounts: Array<IntArray> = emptyArray(),
        pressureUnit: Double = BoostControlProposal.pressureUnitOf(values),
    ): List<LogDiagnosticRow> {
        val rpm = values[Me7LogFileContract.Header.RPM_COLUMN_HEADER].orEmpty()
        val throttle = values[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
        val actual = values[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER].orEmpty()
        val requested = values[Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER].orEmpty()
        if (rpmAxis.isEmpty() || rpm.isEmpty() || throttle.isEmpty() || actual.isEmpty()) return emptyList()

        data class Accumulator(
            var samples: Int = 0,
            var absoluteError: Double = 0.0,
            var overshoot: Double = 0.0,
            var withinTolerance: Int = 0,
            var targetSamples: Int = 0
        )

        val accumulators = Array(rpmAxis.size) { Accumulator() }
        val rowCount = minOf(rpm.size, throttle.size, actual.size)
        for (index in 0 until rowCount) {
            if (throttle[index] < 80.0) continue
            val rpmIndex = Index.getInsertIndex(rpmAxis.toList(), rpm[index])
            val accumulator = accumulators[rpmIndex]
            accumulator.samples++
            val target = requested.getOrNull(index)?.takeIf { it.isFinite() } ?: continue
            val error = (actual[index] - target) / pressureUnit
            accumulator.targetSamples++
            accumulator.absoluteError += kotlin.math.abs(error)
            accumulator.overshoot = maxOf(accumulator.overshoot, error)
            if (kotlin.math.abs(error) <= 50.0) accumulator.withinTolerance++
        }

        return rpmAxis.indices.map { index ->
            val accumulator = accumulators[index]
            val hasTarget = accumulator.targetSamples > 0
            LogDiagnosticRow(
                rpm = rpmAxis[index],
                sampleCount = accumulator.samples,
                measuredDutyCells = nonLinearCounts.getOrNull(index)?.count { it > 0 } ?: 0,
                averageAbsolutePressureErrorMbar = if (hasTarget) {
                    accumulator.absoluteError / accumulator.targetSamples
                } else null,
                maximumOvershootMbar = if (hasTarget) accumulator.overshoot.coerceAtLeast(0.0) else null,
                percentWithinTolerance = if (hasTarget) {
                    accumulator.withinTolerance * 100.0 / accumulator.targetSamples
                } else null
            )
        }
    }

    fun calculateLdrpid(values: Map<Me7LogFileContract.Header, List<Double>>, kfldrlMap: Map3d, kfldimxMap: Map3d): LdrpidResult {
        val nonLinearTable = calculateNonLinearTable(values, kfldrlMap)
        val linearTable = calculateLinearTable(
            nonLinearTable.zAxis,
            kfldrlMap,
            nonLinearTable.xAxis,
            nonLinearTable.yAxis
        )
        val kfldrl = calculateKfldrl(
            nonLinearTable.zAxis,
            linearTable.zAxis,
            kfldrlMap,
            nonLinearTable.xAxis,
            nonLinearTable.yAxis
        )
        val kfldimxMap3d = calculateKfldimx(
            nonLinearTable.zAxis,
            linearTable.zAxis,
            kfldrlMap,
            kfldimxMap,
            nonLinearTable.xAxis,
            nonLinearTable.yAxis
        )

        return LdrpidResult(nonLinearTable, linearTable, kfldrl, kfldimxMap3d)
    }

    /**
     * Check whether multiple log files have consistent boost/duty relationships.
     * Returns a warning message if files appear to be from different tune stages,
     * or null if the data looks consistent (or there's only one file).
     *
     * The check computes a "tune signature" per file: the median relative boost
     * pressure observed during WOT. If the signatures differ by more than 50%
     * (ratio of max to min), the logs likely come from different calibrations
     * and will produce unreliable KFLDRL output.
     */
    fun checkLogConsistency(
        perFileData: List<Map<Me7LogFileContract.Header, List<Double>>>
    ): String? {
        if (perFileData.size <= 1) return null

        val signatures = perFileData.mapNotNull { fileData ->
            val throttles = fileData[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] ?: return@mapNotNull null
            val boosts = fileData[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] ?: return@mapNotNull null
            val baros = fileData[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER] ?: return@mapNotNull null

            val wotBoosts = throttles.indices
                .filter { throttles[it] >= 80.0 }
                .map { boosts[it] - baros[it] }
                .filter { it > 0 }

            if (wotBoosts.isEmpty()) return@mapNotNull null
            wotBoosts.sorted()[wotBoosts.size / 2]  // median relative boost
        }

        if (signatures.size <= 1) return null

        val minSig = signatures.min()
        val maxSig = signatures.max()

        if (minSig <= 0) return null

        val ratio = maxSig / minSig
        return if (ratio > 2.0) {
            "Warning: Loaded log files appear to be from different tune stages " +
                "(boost levels vary by %.0f%%). ".format(java.util.Locale.ROOT, (ratio - 1) * 100) +
                "Mixing logs from different calibrations may produce unreliable " +
                "KFLDRL/KFLDIMX output. Use logs from a single tune stage for best results."
        } else null
    }
}
