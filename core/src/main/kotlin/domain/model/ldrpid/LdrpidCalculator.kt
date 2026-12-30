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
    /** Tolerance (hPa) for comparing breakpoints against a row's lowest logged boost (absorbs psi↔hPa round-trip). */
    private const val LOW_PRESSURE_EPS_HPA = 1e-2
    /** Default stored duty resolution (%) for KFLDIMX when the caller does not supply a table definition. */
    const val DEFAULT_KFLDIMX_DUTY_STEP = 0.005
    private const val AXIS_DEDUP_EPS_HPA = 1e-12
    private const val ERROR_TIE_EPS = 1e-9

    /**
     * Derive a sensible RPM axis from log data when the map's axis is degenerate.
     * A degenerate axis is one with ≤1 rows, or one where <30% of WOT log RPM samples
     * fall within its range.
     */
    internal fun deriveRpmAxis(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        existingAxis: Array<Double>,
        numRows: Int = DEFAULT_RPM_ROWS,
        minThrottleAngle: Double = 80.0
    ): Array<Double> {
        val rpms = values[Me7LogFileContract.Header.RPM_COLUMN_HEADER] ?: return existingAxis
        val throttles = values[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] ?: return existingAxis

        // Collect WOT RPM samples (throttle >= minThrottleAngle)
        val wotRpms = rpms.zip(throttles).filter { it.second >= minThrottleAngle }.map { it.first }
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
        filterTransients: Boolean = false,
        minThrottleAngle: Double = 80.0
    ): Map3d = calculateNonLinearTableWithCounts(
        values = values,
        kfldrlMap = kfldrlMap,
        wastegateSpringPsi = wastegateSpringPsi,
        filterTransients = filterTransients,
        minThrottleAngle = minThrottleAngle
    ).first

    /**
     * Calculate the non-linear boost table and return per-cell sample counts.
     * Cells with count=0 were interpolated rather than measured.
     */
    fun calculateNonLinearTableWithCounts(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        kfldrlMap: Map3d,
        wastegateSpringPsi: Double? = null,
        filterTransients: Boolean = false,
        minThrottleAngle: Double = 80.0
    ): Pair<Map3d, Array<IntArray>> =
        pool(values, kfldrlMap, wastegateSpringPsi, filterTransients, minThrottleAngle = minThrottleAngle).let { it.table to it.counts }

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
        sweepCurve: FixedDutyMeasurements.Curve? = null,
        minThrottleAngle: Double = 80.0
    ): Pooled {
        val throttlePlateAngles = values[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]!!
        val rpms = values[Me7LogFileContract.Header.RPM_COLUMN_HEADER]!!
        val dutyCycles = values[Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER]!!
        val barometricPressures = values[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER]!!
        val absoluteBoostPressures = values[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!
        val timestamps = values[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]

        val rpmAxis = sweepCurve?.rpm ?: deriveRpmAxis(values, kfldrlMap.yAxis, minThrottleAngle = minThrottleAngle)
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
            if (tps >= minThrottleAngle) {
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
     * Fills interior unmeasured duty gaps of a row from its measured cells (monotone cubic with
     * three or more points, linear with two). Cells outside the logged duty span are left empty
     * ([Double.NaN]) so boost is never extrapolated beyond logged duties, except below the lowest
     * logged duty when [wastegateSpringPsi] explicitly anchors 0 % duty.
     */
    private fun fillUnmeasuredCells(
        row: Array<Double>,
        counts: IntArray,
        dutyAxis: Array<Double>,
        wastegateSpringPsi: Double? = null
    ) {
        val filledIndices = row.indices.filter { counts[it] > 0 }
        if (filledIndices.isEmpty()) {
            for (i in row.indices) row[i] = Double.NaN
            return
        }
        val firstFilled = filledIndices.first()
        val lastFilled = filledIndices.last()

        // Interior gaps: monotone cubic if enough data
        if (filledIndices.size >= 3) {
            val knownX = filledIndices.map { dutyAxis[it] }.toDoubleArray()
            val knownY = filledIndices.map { row[it] }.toDoubleArray()
            for (i in (firstFilled + 1) until lastFilled) {
                if (counts[i] == 0) {
                    row[i] = MonotoneCubicInterpolator.interpolate(knownX, knownY, dutyAxis[i])
                }
            }
        } else {
            for (i in (firstFilled + 1) until lastFilled) {
                if (counts[i] == 0) {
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

        // Above the highest logged duty: leave empty (NaN) — never extrapolate above logged duties.
        for (i in (lastFilled + 1) until row.size) {
            if (counts[i] == 0) row[i] = Double.NaN
        }

        // Below the lowest logged duty: anchor 0% at wastegate spring when provided, else leave empty (NaN).
        val useSpring = wastegateSpringPsi != null && wastegateSpringPsi > 0.0
        for (i in 0 until firstFilled) {
            if (counts[i] == 0) {
                row[i] = if (useSpring) {
                    val dutyThere = dutyAxis[firstFilled].coerceAtLeast(1.0)
                    val spring = minOf(wastegateSpringPsi!!, row[firstFilled] * 0.95).coerceAtLeast(0.1)
                    val t = (dutyAxis[i] / dutyThere).coerceIn(0.0, 1.0)
                    (spring + t * (row[firstFilled] - spring)).coerceAtLeast(0.1)
                } else {
                    Double.NaN
                }
            }
        }

        // Enforce minimum and monotonicity strictly on the filled interior/spring cells.
        val fillStart = if (useSpring) 0 else firstFilled
        for (i in fillStart..lastFilled) {
            if (counts[i] == 0 && (row[i] <= 0.0 || !row[i].isFinite())) {
                row[i] = 0.1
            }
        }
        for (i in (fillStart + 1)..lastFilled) {
            if (counts[i] == 0 && row[i - 1].isFinite() && row[i] < row[i - 1]) {
                row[i] = row[i - 1] + 0.01
            }
        }
    }

    /**
     * Whether one row of the non-linear table is a curve KFLDRL can linearize. Linearizing inverts
     * pvd = f(ldtvm) (ME7 LDRPID 25.10, APP 1., me7-raw.txt:144436-144440), which needs boost to
     * rise with duty: at least two measured duty cells, each above the one before, and no finite
     * cell of the row below its left finite neighbour. A row that fails keeps the BIN's KFLDRL
     * and KFLDIMX rows.
     */
    fun isLinearizable(row: Array<Double>, counts: IntArray): Boolean {
        val measured = row.indices.filter { counts.getOrElse(it) { 0 } > 0 }
        return measured.size >= 2 &&
            measured.all { row[it].isFinite() && row[it] > 0.0 } &&
            measured.zipWithNext().all { (lower, higher) -> row[higher] > row[lower] } &&
            neverFalls(row)
    }

    private fun neverFalls(row: Array<Double>): Boolean {
        var previous = Double.NaN
        for (value in row) {
            if (!value.isFinite()) continue
            if (previous.isFinite() && value < previous) return false
            previous = value
        }
        return true
    }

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
        baseBoostOverAmbientByRpm: List<Double>? = null,
        ilimitOffsetByRpm: List<Double> = emptyList(),
        dutyStep: Double = DEFAULT_KFLDIMX_DUTY_STEP,
    ): LdrpidResult {
        val measuredRows = counts.indices.filter { counts[it].sum() > 0 }
        val rising = measuredRows.filter { isLinearizable(nonLinear.zAxis[it], counts[it]) }.toSet()
        val useSpring = wastegateSpringPsi != null && wastegateSpringPsi > 0.0
        val risingSpans = rising.associateWith { row ->
            val measured = counts[row].indices.filter { counts[row][it] > 0 }
            val lo = if (useSpring) 0 else measured.first()
            lo..measured.last()
        }
        val betweenRising = counts.indices.filter { row ->
            if (row in measuredRows) return@filter false
            val lowerRow = measuredRows.lastOrNull { it < row }?.takeIf { it in rising } ?: return@filter false
            val upperRow = measuredRows.firstOrNull { it > row }?.takeIf { it in rising } ?: return@filter false
            val lowerSpan = risingSpans.getValue(lowerRow)
            val upperSpan = risingSpans.getValue(upperRow)
            maxOf(lowerSpan.first, upperSpan.first) < minOf(lowerSpan.last, upperSpan.last)
        }
        // A row between two computed rows that holds nothing yet is read off them over their overlapping span.
        val interpolated = interpolateUnsupportedRpmRows(nonLinear.zAxis, nonLinear.yAxis, rising.sorted())
        val shown = Array(nonLinear.zAxis.size) { row ->
            if (row in betweenRising && nonLinear.zAxis[row].all { !it.isFinite() || it == 0.0 }) interpolated[row]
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
        val spans = shown.indices.map { row ->
            when {
                outcomes[row].isKept -> null
                row in risingSpans -> risingSpans.getValue(row)
                else -> {
                    val lower = rising.filter { it < row }.maxOrNull()?.let { risingSpans[it] }
                    val upper = rising.filter { it > row }.minOrNull()?.let { risingSpans[it] }
                    if (lower != null && upper != null) {
                        val lo = maxOf(lower.first, upper.first)
                        val hi = minOf(lower.last, upper.last)
                        if (hi > lo) lo..hi else null
                    } else null
                }
            }
        }
        // A kept row is empty to the calculations below, which then take the BIN's row for it.
        val curves = Array(shown.size) { row ->
            if (outcomes[row].isKept) Array(shown[row].size) { Double.NaN } else shown[row]
        }
        val linear = calculateLinearTable(curves, kfldrlMap, nonLinear.xAxis, nonLinear.yAxis, spans = spans)
        val kfldrl = calculateKfldrl(curves, linear.zAxis, kfldrlMap, nonLinear.xAxis, nonLinear.yAxis, spans = spans)
        val kfldimx = calculateKfldimx(
            curves, linear.zAxis, kfldrlMap, kfldimxMap, nonLinear.xAxis, nonLinear.yAxis, storedLoad,
            allowExpandPastNative = allowExpandPastNative,
            maxEncodableX = maxEncodableX,
            spans = spans,
            maxRequestMbar = maxRequestMbar,
            baseBoostOverAmbientByRpm = baseBoostOverAmbientByRpm,
            ilimitOffsetByRpm = ilimitOffsetByRpm,
            dutyStep = dutyStep,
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
     * The tables after the user edited the non-linear table from [previous] to [edited].
     * A finite positive value typed into an empty cell counts as a duty of that row so the line
     * runs to it; where a measured cell changed, interior filled cells follow it while any filled
     * cell the user had typed over stays.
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
        baseBoostOverAmbientByRpm: List<Double>? = null,
        ilimitOffsetByRpm: List<Double> = emptyList(),
        dutyStep: Double = DEFAULT_KFLDIMX_DUTY_STEP,
    ): LdrpidResult {
        val z = Array(edited.zAxis.size) { edited.zAxis[it].copyOf() }
        val updatedCounts = Array(counts.size) { counts[it].copyOf() }
        for (row in z.indices) {
            val before = previous.zAxis[row]
            var newlyTyped = false
            for (column in z[row].indices) {
                if (updatedCounts[row][column] == 0 &&
                    (!before[column].isFinite() || before[column] == 0.0) &&
                    z[row][column].isFinite() && z[row][column] > 0.0
                ) {
                    updatedCounts[row][column] = 1
                    newlyTyped = true
                }
            }
            val measuredChanged = z[row].indices.any {
                counts[row][it] > 0 && z[row][it] != before[it] &&
                    (z[row][it].isFinite() || before[it].isFinite())
            }
            if (!newlyTyped && !measuredChanged) continue
            fun filledFrom(source: Array<Double>, rowCounts: IntArray) =
                Array(source.size) { if (rowCounts[it] > 0) source[it] else Double.NaN }
                    .also { fillUnmeasuredCells(it, rowCounts, edited.xAxis, wastegateSpringPsi) }
            val oldFill = filledFrom(before, counts[row])
            val newFill = filledFrom(z[row], updatedCounts[row])
            for (column in z[row].indices) {
                if (updatedCounts[row][column] == 0) {
                    val unchangedFill = (!z[row][column].isFinite() && !oldFill[column].isFinite()) ||
                        z[row][column] == oldFill[column]
                    if (unchangedFill) {
                        z[row][column] = newFill[column]
                    }
                }
            }
        }
        return deriveTables(
            Map3d(edited.xAxis, edited.yAxis, z), updatedCounts, kfldrlMap, kfldimxMap, storedLoad,
            wastegateSpringPsi = wastegateSpringPsi,
            allowExpandPastNative = allowExpandPastNative,
            maxEncodableX = maxEncodableX,
            maxRequestMbar = maxRequestMbar,
            baseBoostOverAmbientByRpm = baseBoostOverAmbientByRpm,
            ilimitOffsetByRpm = ilimitOffsetByRpm,
            dutyStep = dutyStep,
        )
    }

    /**
     * The linearised boost of each RPM row: the straight line through the row's lowest and highest
     * logged duty points (or 0 % when a wastegate spring anchors it), read at each duty breakpoint
     * of [xAxis] (ME7 LDRPID 25.10, APP 1., me7-raw.txt:144436-144440). Cells outside [spans] are
     * left empty ([Double.NaN]).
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
        val linearTable = Array(nonLinearTable.size) { Array(nonLinearTable[0].size) { Double.NaN } }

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
                for (columnIndex in lo..hi) {
                    val t = when {
                        columnIndex == lo -> 0.0
                        columnIndex == hi -> 1.0
                        usableAxis -> ((xAxis[columnIndex] - xAxis[lo]) / (xAxis[hi] - xAxis[lo])).coerceIn(0.0, 1.0)
                        else -> (columnIndex - lo).toDouble() / (hi - lo)
                    }
                    linearTable[rowIndex][columnIndex] = min + (max - min) * t
                }
            } else {
                val lo = row.indexOfFirst { it > 0.0 && it.isFinite() }
                val hi = row.indexOfLast { it > 0.0 && it.isFinite() }
                if (lo < 0) continue
                if (lo == 0 && hi == row.lastIndex) {
                    val supported = row.filter { it > 0.0 && it.isFinite() }
                    val min = supported.min()
                    val max = supported.max()
                    val fractions = dutyFractions(xAxis, row.size)
                    for (columnIndex in row.indices) {
                        linearTable[rowIndex][columnIndex] = min + (max - min) * fractions[columnIndex]
                    }
                } else if (hi > lo) {
                    val supported = (lo..hi).map { row[it] }.filter { it > 0.0 && it.isFinite() }
                    if (supported.size < 2) continue
                    val min = row[lo]
                    val max = row[hi]
                    if (!min.isFinite() || !max.isFinite() || max <= min) continue
                    val usableAxis = xAxis.size == row.size && xAxis[hi] > xAxis[lo] &&
                        (lo + 1..hi).all { xAxis[it] >= xAxis[it - 1] }
                    for (columnIndex in lo..hi) {
                        val t = when {
                            columnIndex == lo -> 0.0
                            columnIndex == hi -> 1.0
                            usableAxis -> ((xAxis[columnIndex] - xAxis[lo]) / (xAxis[hi] - xAxis[lo])).coerceIn(0.0, 1.0)
                            else -> (columnIndex - lo).toDouble() / (hi - lo)
                        }
                        linearTable[rowIndex][columnIndex] = min + (max - min) * t
                    }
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

    /**
     * Linearized KFLDRL per RPM row (ME7 LDRPID 25.10, APP 1., me7-raw.txt:144436-144440).
     * Inside a row's logged duty span, maps linear controller duty to actuator duty through the
     * inverted measured curve; outside the span, passes controller duty straight through
     * (`cell = dutyAxis[j]`), joining at both ends with no column falling below the one before.
     */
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
            val explicitSpan = spans?.getOrNull(i)
            if (spans != null && (explicitSpan == null || explicitSpan.last <= explicitSpan.first)) {
                return@Array Array(linearTable[i].size) { column ->
                    kfldrlMap.zAxis.getOrNull(i)?.getOrNull(column) ?: 0.0
                }
            }
            val span = explicitSpan ?: run {
                val lo = linearTable[i].indexOfFirst { it > 0.0 && it.isFinite() }
                val hi = linearTable[i].indexOfLast { it > 0.0 && it.isFinite() }
                if (lo >= 0 && hi > lo) lo..hi else null
            }
            if (span == null) {
                return@Array Array(linearTable[i].size) { column ->
                    kfldrlMap.zAxis.getOrNull(i)?.getOrNull(column) ?: 0.0
                }
            }
            val lo = span.first.coerceIn(0, nonLinearTable[i].lastIndex)
            val hi = span.last.coerceIn(0, nonLinearTable[i].lastIndex)
            // Pair boost→duty and sort by boost so interpolation x-axis is ascending
            val pairs = (lo..hi).map { c -> nonLinearTable[i][c] to dutyAxis[c] }
                .filter { it.first > 0.0 && it.first.isFinite() }
                .sortedBy { it.first }
            if (pairs.size < 2) {
                return@Array Array(linearTable[i].size) { column ->
                    kfldrlMap.zAxis.getOrNull(i)?.getOrNull(column) ?: 0.0
                }
            }
            val sortedBoost = pairs.map { it.first }.toDoubleArray()
            val sortedDuty = pairs.map { it.second }.toDoubleArray()
            val rowOut = Array(nonLinearTable[i].size) { j ->
                when {
                    j <= lo || j >= hi -> dutyAxis[j]
                    else -> {
                        val result = MonotoneCubicInterpolator.interpolate(sortedBoost, sortedDuty, linearTable[i][j])
                        if (result.isFinite()) result.coerceIn(dutyAxis[lo], dutyAxis[hi]) else dutyAxis[j]
                    }
                }
            }
            for (j in 1 until rowOut.size) {
                if (rowOut[j] < rowOut[j - 1]) rowOut[j] = rowOut[j - 1]
            }
            rowOut
        }
        return Map3d(dutyAxis, rpmAxis, kfldrl)
    }

    /**
     * KFLDIMX over the new pressure breakpoints (ME7 LDRPID 25.10, APP 1., me7-raw.txt:144436-144440).
     *
     * Axis: fixed anchors are the file's flat-prefix end (when the logs start above it), the lowest
     * and highest logged boost (rounded out to 100 hPa), and the file's highest boost request. Each
     * remaining column is placed one at a time at the candidate point (file breakpoints between
     * start and top, plus each computed row's line start and end) where the rows' desired values
     * differ most from linear interpolation over the breakpoints chosen so far (lower pressure wins
     * ties; when no candidate differs by a stored count or more, the widest gap is halved).
     *
     * Cells: below a row's lowest logged boost, takes the file's value read at the new breakpoint,
     * capped at the line's start (never subtracting I-limit corrections from a file cell). Inside
     * and above the logged boost, applies [ilimitOffsetByRpm] to the line and holds above the end.
     */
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
        baseBoostOverAmbientByRpm: List<Double>? = null,
        ilimitOffsetByRpm: List<Double> = emptyList(),
        dutyStep: Double = DEFAULT_KFLDIMX_DUTY_STEP,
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
        val observedMin = floor(supportedBoost.min() / 100.0) * 100.0
        val observedMax = ceil(supportedBoost.max() / 100.0) * 100.0
        // The linked KFLDIMX pressure axis has a fixed binary representation.
        // Keep log-derived breakpoints inside the existing calibration envelope
        // so high-boost logs cannot generate an axis the ECU cannot encode.
        val nativeMin = kfldimxMap.xAxis.minOrNull()
        val nativeMax = kfldimxMap.xAxis.maxOrNull()
        val nativeEnvelopeIsUsable = nativeMin != null && nativeMax != null && nativeMax > nativeMin
        val nativeHasRepeatedBreakpoint = kfldimxMap.xAxis.size == targetXAxisSize &&
            nativeEnvelopeIsUsable &&
            (1 until kfldimxMap.xAxis.size).all { kfldimxMap.xAxis[it] >= kfldimxMap.xAxis[it - 1] } &&
            (1 until kfldimxMap.xAxis.size).any { kfldimxMap.xAxis[it] == kfldimxMap.xAxis[it - 1] }
        val observedRangeOverlapsNative = nativeEnvelopeIsUsable &&
            observedMax > nativeMin && observedMin < nativeMax
        val requestMax = maxRequestMbar?.takeIf { it.isFinite() && it > 0.0 }?.let { ceil(it / 100.0) * 100.0 }
        val loggedLowRaw = if (observedRangeOverlapsNative) maxOf(observedMin, nativeMin) else observedMin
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
        val topRaw = if (maxEncodableX != null && maxEncodableX.isFinite() && maxEncodableX > loggedLowRaw) {
            minOf(rawMax, maxEncodableX)
        } else rawMax
        val loggedHighRaw = observedMax.coerceIn(loggedLowRaw, topRaw)
        val requestExceedsNative = requestMax != null && nativeEnvelopeIsUsable && requestMax > nativeMax

        val rowSpecs = List(nonLinearTable.size) { i ->
            buildKfldimxRowSpec(
                row = i,
                linearRow = linearTable[i],
                kfldimxMap = kfldimxMap,
                dutyAxis = dutyAxis,
                spans = spans,
                baseBoostOverAmbientByRpm = baseBoostOverAmbientByRpm,
                ilimitOffsetByRpm = ilimitOffsetByRpm,
            )
        }

        val kfldimxXAxis = if ((nativeHasRepeatedBreakpoint && !requestExceedsNative) ||
            (nativeEnvelopeIsUsable && !observedRangeOverlapsNative && !requestExceedsNative)
        ) {
            Array(targetXAxisSize) { kfldimxMap.xAxis[it] }
        } else {
            val flatPrefixEnd = if (nativeEnvelopeIsUsable) flatPrefixEndBreakpoint(kfldimxMap) else null
            buildKfldimxXAxis(
                size = targetXAxisSize,
                flatPrefixEnd = flatPrefixEnd,
                loggedLowRaw = loggedLowRaw,
                loggedHighRaw = loggedHighRaw,
                topRaw = topRaw,
                storedLoad = storedLoad,
                fileBreakpoints = kfldimxMap.xAxis,
                rowSpecs = rowSpecs,
                dutyStep = dutyStep,
            )
        }

        val kfldimx = Array(nonLinearTable.size) { i ->
            when (val spec = rowSpecs[i]) {
                is KfldimxRowSpec.Kept -> keptKfldimxRow(kfldimxMap, i, kfldimxXAxis)
                is KfldimxRowSpec.Computed -> {
                    val keptRow = keptKfldimxRow(kfldimxMap, i, kfldimxXAxis)
                    Array(kfldimxXAxis.size) { j ->
                        spec.evaluateAt(kfldimxXAxis[j], keptRow[j])
                    }
                }
            }
        }

        return Map3d(kfldimxXAxis, rpmAxis, kfldimx)
    }

    private sealed interface KfldimxRowSpec {
        fun desiredAt(x: Double): Double

        class Kept(
            private val fileX: Array<Double>,
            private val fileZ: Array<Double>?,
            private val fileReadable: Boolean,
        ) : KfldimxRowSpec {
            override fun desiredAt(x: Double): Double =
                if (fileReadable && fileZ != null) lookupFileRow(fileX, fileZ, x) else 0.0
        }

        class Computed(
            private val fileX: Array<Double>,
            private val fileZ: Array<Double>?,
            private val fileReadable: Boolean,
            private val sortedBoost: DoubleArray,
            private val sortedDuty: DoubleArray,
            val lowPressure: Double,
            val highPressure: Double,
            private val lineStart: Double,
            private val offset: Double,
        ) : KfldimxRowSpec {
            override fun desiredAt(x: Double): Double {
                val fileValue = if (fileReadable && fileZ != null) lookupFileRow(fileX, fileZ, x) else 0.0
                return evaluateAt(x, fileValue)
            }

            fun evaluateAt(x: Double, fileValue: Double): Double =
                if (x < lowPressure - LOW_PRESSURE_EPS_HPA) {
                    minOf(fileValue, lineStart).coerceIn(0.0, 100.0)
                } else {
                    val v = MonotoneCubicInterpolator.interpolate(sortedBoost, sortedDuty, x)
                    if (v.isFinite()) (v - offset).coerceIn(0.0, 100.0) else 0.0
                }
        }
    }

    private fun buildKfldimxRowSpec(
        row: Int,
        linearRow: Array<Double>,
        kfldimxMap: Map3d,
        dutyAxis: Array<Double>,
        spans: List<IntRange?>?,
        baseBoostOverAmbientByRpm: List<Double>?,
        ilimitOffsetByRpm: List<Double>,
    ): KfldimxRowSpec {
        val fileX = kfldimxMap.xAxis
        val fileZ = kfldimxMap.zAxis.getOrNull(row)
        val fileReadable = fileZ != null && isStrictlyRisingFileAxis(fileX, fileZ.size)
        val explicitSpan = spans?.getOrNull(row)
        if (spans != null && (explicitSpan == null || explicitSpan.last <= explicitSpan.first)) {
            return KfldimxRowSpec.Kept(fileX, fileZ, fileReadable)
        }
        val span = explicitSpan ?: run {
            val lo = linearRow.indexOfFirst { it > 0.0 && it.isFinite() }
            val hi = linearRow.indexOfLast { it > 0.0 && it.isFinite() }
            if (lo >= 0 && hi > lo) lo..hi else null
        } ?: return KfldimxRowSpec.Kept(fileX, fileZ, fileReadable)

        val indices = span.first.coerceIn(0, linearRow.lastIndex)..span.last.coerceIn(0, linearRow.lastIndex)
        // Each RPM row uses its own boost→duty relationship strictly over its fit span.
        // When CWLDIMX > 0, KFLDIMX columns measure boost over base boost rather than ambient.
        val shift = baseBoostOverAmbientByRpm?.getOrNull(row)?.takeIf { it.isFinite() } ?: 0.0
        val offset = ilimitOffsetByRpm.getOrNull(row)?.takeIf { it.isFinite() } ?: 0.0
        val pairs = indices.mapNotNull { c ->
            val raw = linearRow[c]
            if (!raw.isFinite() || raw <= 0.0 || !dutyAxis[c].isFinite()) return@mapNotNull null
            (raw * 68.9476 - shift) to dutyAxis[c]
        }.sortedBy { it.first }
        if (pairs.size < 2) {
            return KfldimxRowSpec.Kept(fileX, fileZ, fileReadable)
        }
        val sortedBoost = pairs.map { it.first }.toDoubleArray()
        val sortedDuty = pairs.map { it.second }.toDoubleArray()
        val lowPressure = sortedBoost.first()
        val highPressure = sortedBoost.last()
        val lineStart = (sortedDuty.first() - offset).coerceIn(0.0, 100.0)
        return KfldimxRowSpec.Computed(
            fileX = fileX,
            fileZ = fileZ,
            fileReadable = fileReadable,
            sortedBoost = sortedBoost,
            sortedDuty = sortedDuty,
            lowPressure = lowPressure,
            highPressure = highPressure,
            lineStart = lineStart,
            offset = offset,
        )
    }

    /**
     * The last file breakpoint up to which every row of [kfldimxMap] still holds its first value.
     * The ECU holds column 0 below the first breakpoint, so starting the new axis here keeps every
     * row's low-request limit identical to the file's when the logs start above it.
     */
    private fun flatPrefixEndBreakpoint(kfldimxMap: Map3d): Double? {
        val x = kfldimxMap.xAxis
        val z = kfldimxMap.zAxis
        if (x.size < 2 || z.isEmpty() || z.any { it.size != x.size }) return null
        var lastFlat = 0
        for (col in 1 until x.size) {
            val allMatchFirst = z.all { row -> kotlin.math.abs(row[col] - row[0]) <= 1e-9 }
            if (allMatchFirst) lastFlat = col else break
        }
        return x[lastFlat]
    }

    /**
     * Places [size] strictly rising KFLDIMX breakpoints in stored values:
     * - Fixed anchors: [flatPrefixEnd] (when the logs start above it), [loggedLowRaw], [loggedHighRaw],
     *   and [topRaw]. Equal anchors count once; with too few columns start, lowest logged boost, and top win.
     * - Spare columns are added one at a time where the rows' desired values differ most from linear
     *   interpolation over the breakpoints chosen so far (held at the ends). Candidates are the file's
     *   breakpoints between the first and last anchor plus each computed row's line start and end.
     *   Lower pressure wins ties; when no candidate differs by at least [dutyStep], the widest gap is
     *   halved.
     */
    private fun buildKfldimxXAxis(
        size: Int,
        flatPrefixEnd: Double?,
        loggedLowRaw: Double,
        loggedHighRaw: Double,
        topRaw: Double,
        storedLoad: (Double) -> Double,
        fileBreakpoints: Array<Double>,
        rowSpecs: List<KfldimxRowSpec>,
        dutyStep: Double = DEFAULT_KFLDIMX_DUTY_STEP,
    ): Array<Double> {
        val low = storedLoad(loggedLowRaw)
        val top = storedLoad(topRaw)
        val high = storedLoad(loggedHighRaw).coerceIn(low, top)
        val start = flatPrefixEnd
            ?.takeIf { it < loggedLowRaw }
            ?.let(storedLoad)
            ?.takeIf { it < low }

        if (size <= 1) return arrayOf(start ?: low)
        if (size == 2) return arrayOf(start ?: low, top)

        val hasStart = start != null
        val hasDistinctHigh = high > low
        val hasTopAboveHigh = top > high

        // Too few columns for 4 distinct anchors: start, lowest logged boost, and top win.
        if (size == 3 && hasStart && hasDistinctHigh && hasTopAboveHigh) {
            return arrayOf(start!!, low, top)
        }

        val axis = mutableListOf<Double>()
        if (hasStart) axis += start!!
        axis += low
        if (hasDistinctHigh) axis += high
        if (hasTopAboveHigh) axis += top

        if (axis.size < 2 || axis.last() <= axis.first()) {
            while (axis.size < size) axis += top
            return axis.toTypedArray()
        }

        val loBound = axis.first()
        val hiBound = axis.last()
        val rawCandidates = mutableListOf<Double>()
        for (x in fileBreakpoints) {
            if (x.isFinite()) rawCandidates += x
        }
        for (spec in rowSpecs) {
            if (spec is KfldimxRowSpec.Computed) {
                if (spec.lowPressure.isFinite()) rawCandidates += spec.lowPressure
                if (spec.highPressure.isFinite()) rawCandidates += spec.highPressure
            }
        }
        val candidates = mutableListOf<Double>()
        for (stored in rawCandidates.map(storedLoad).sorted()) {
            if (!stored.isFinite()) continue
            if (stored <= loBound + AXIS_DEDUP_EPS_HPA || stored >= hiBound - AXIS_DEDUP_EPS_HPA) continue
            if (candidates.isEmpty() || stored - candidates.last() > AXIS_DEDUP_EPS_HPA) {
                candidates += stored
            }
        }

        val minSignificantError = dutyStep.takeIf { it.isFinite() && it > 0.0 } ?: DEFAULT_KFLDIMX_DUTY_STEP
        while (axis.size < size) {
            val axisValues = Array(rowSpecs.size) { r ->
                DoubleArray(axis.size) { k -> rowSpecs[r].desiredAt(axis[k]) }
            }
            var bestCandidate: Double? = null
            var bestError = -1.0
            for (cand in candidates) {
                if (axis.any { kotlin.math.abs(it - cand) <= AXIS_DEDUP_EPS_HPA }) continue
                var maxErr = 0.0
                for (r in rowSpecs.indices) {
                    val desired = rowSpecs[r].desiredAt(cand)
                    val approx = linearInterpolateClamped(axis, axisValues[r], cand)
                    val err = kotlin.math.abs(desired - approx)
                    if (err > maxErr) maxErr = err
                }
                if (maxErr > bestError + ERROR_TIE_EPS) {
                    bestError = maxErr
                    bestCandidate = cand
                }
            }
            val nextPoint = if (bestCandidate != null && bestError >= minSignificantError - ERROR_TIE_EPS) {
                bestCandidate
            } else {
                halveWidestGap(axis, storedLoad)
            }
            if (nextPoint == null) {
                while (axis.size < size) axis += top
                break
            }
            val insertAt = axis.indexOfFirst { it > nextPoint }.let { if (it < 0) axis.size else it }
            axis.add(insertAt, nextPoint)
        }
        return axis.toTypedArray()
    }

    private fun halveWidestGap(axis: List<Double>, storedLoad: (Double) -> Double): Double? {
        var bestGap = -1.0
        var bestMid: Double? = null
        for (i in 0 until axis.lastIndex) {
            val lo = axis[i]
            val hi = axis[i + 1]
            val mid = storedLoad((lo + hi) / 2.0)
            if (mid.isFinite() && mid > lo + AXIS_DEDUP_EPS_HPA && mid < hi - AXIS_DEDUP_EPS_HPA) {
                val width = hi - lo
                if (width > bestGap + AXIS_DEDUP_EPS_HPA) {
                    bestGap = width
                    bestMid = mid
                }
            }
        }
        return bestMid
    }

    private fun linearInterpolateClamped(xs: List<Double>, ys: DoubleArray, x: Double): Double {
        if (x <= xs.first()) return ys.first()
        if (x >= xs.last()) return ys.last()
        val upper = xs.indexOfFirst { it > x }
        if (upper <= 0) return ys.last()
        val lower = upper - 1
        val fraction = (x - xs[lower]) / (xs[upper] - xs[lower])
        return ys[lower] + fraction * (ys[upper] - ys[lower])
    }

    private fun isStrictlyRisingFileAxis(from: Array<Double>, storedSize: Int): Boolean =
        from.size == storedSize && from.size >= 2 &&
            from.last() > from.first() &&
            (1 until from.size).all { from[it] > from[it - 1] }

    private fun lookupFileRow(from: Array<Double>, stored: Array<Double>, x: Double): Double {
        val upper = from.indexOfFirst { it > x }
        return when {
            x <= from.first() -> stored.first()
            upper < 0 -> stored.last()
            else -> {
                val lower = upper - 1
                val fraction = (x - from[lower]) / (from[upper] - from[lower])
                stored[lower] + fraction * (stored[upper] - stored[lower])
            }
        }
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
        if (!isStrictlyRisingFileAxis(from, stored.size)) return Array(xAxis.size) { stored.getOrNull(it) ?: 0.0 }
        return Array(xAxis.size) { column -> lookupFileRow(from, stored, xAxis[column]) }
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
            val finiteCols = boostValues.indices.filter { boostValues[it].isFinite() && boostValues[it] > 0.0 }
            IntArray(linearTable[rpmIdx].size) { colIdx ->
                val targetBoost = linearTable[rpmIdx][colIdx]
                if (!targetBoost.isFinite() || targetBoost <= 0.0 || finiteCols.isEmpty()) return@IntArray 0
                val nearestDutyIdx = finiteCols.minByOrNull {
                    kotlin.math.abs(boostValues[it] - targetBoost)
                } ?: return@IntArray 0
                if (rpmIdx < nonLinearCounts.size && nearestDutyIdx < nonLinearCounts[rpmIdx].size) {
                    nonLinearCounts[rpmIdx][nearestDutyIdx]
                } else 0
            }
        }
    }

    /**
     * Derive KFLDIMX sample counts from KFLDRL counts.
     * Cells outside a row's logged boost span (below the line's start or above its end) carry count 0.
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
            val pressureRow = linearTable?.zAxis?.getOrNull(kfldrlRpmIdx)
            val finiteCols = pressureRow?.indices?.filter { pressureRow[it].isFinite() && pressureRow[it] > 0.0 }.orEmpty()
            val spanPressures = finiteCols.map { pressureRow!![it] * 68.9476 - shift }
            val lowP = spanPressures.minOrNull()
            val highP = spanPressures.maxOrNull()
            val loggedFiniteCols = finiteCols.filter { index ->
                kfldrlRpmIdx < kfldrlCounts.size &&
                    index < kfldrlCounts[kfldrlRpmIdx].size &&
                    kfldrlCounts[kfldrlRpmIdx][index] > 0
            }
            IntArray(kfldimxMap.xAxis.size) { colIdx ->
                val targetPressureMbar = kfldimxMap.xAxis.getOrElse(colIdx) { 0.0 }
                val kfldrlColIdx = if (pressureRow != null) {
                    if (lowP == null || highP == null ||
                        targetPressureMbar < lowP - LOW_PRESSURE_EPS_HPA ||
                        targetPressureMbar > highP + LOW_PRESSURE_EPS_HPA
                    ) return@IntArray 0
                    loggedFiniteCols.minByOrNull { index ->
                        kotlin.math.abs((pressureRow[index] * 68.9476 - shift) - targetPressureMbar)
                    } ?: return@IntArray 0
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
        baseBoostOverAmbientByRpm: List<Double>? = null,
        ilimitOffsetByRpm: List<Double> = emptyList(),
        dutyStep: Double = DEFAULT_KFLDIMX_DUTY_STEP,
        minThrottleAngle: Double = 80.0,
    ): LdrpidResult {
        val pooled = pool(values, kfldrlMap, wastegateSpringPsi, filterTransients, sweepCurve, minThrottleAngle)
        val measuredNonLinear = pooled.table
        val nonLinearCounts = pooled.counts
        val result = deriveTables(
            measuredNonLinear, nonLinearCounts, kfldrlMap, kfldimxMap, storedLoad,
            wastegateSpringPsi = wastegateSpringPsi,
            allowExpandPastNative = allowExpandPastNative,
            maxEncodableX = maxEncodableX,
            maxRequestMbar = maxRequestMbar,
            baseBoostOverAmbientByRpm = baseBoostOverAmbientByRpm,
            ilimitOffsetByRpm = ilimitOffsetByRpm,
            dutyStep = dutyStep,
        )
        return result.copy(
            logDiagnostics = analyzeLogDiagnostics(
                values, result.nonLinearOutput.yAxis, nonLinearCounts, minThrottleAngle = minThrottleAngle
            ),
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

    /** Reported tracking band (hPa) for diagnostic `percentWithinTolerance` / `within_tolerance_pct`; filters no write. */
    private const val DIAGNOSTIC_TRACKING_TOLERANCE_MBAR = 50.0

    fun analyzeLogDiagnostics(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        rpmAxis: Array<Double>,
        nonLinearCounts: Array<IntArray> = emptyArray(),
        pressureUnit: Double = BoostControlProposal.pressureUnitOf(values),
        minThrottleAngle: Double = 80.0,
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
            if (throttle[index] < minThrottleAngle) continue
            val rpmIndex = Index.getInsertIndex(rpmAxis.toList(), rpm[index])
            val accumulator = accumulators[rpmIndex]
            accumulator.samples++
            val target = requested.getOrNull(index)?.takeIf { it.isFinite() } ?: continue
            val error = (actual[index] - target) / pressureUnit
            accumulator.targetSamples++
            accumulator.absoluteError += kotlin.math.abs(error)
            accumulator.overshoot = maxOf(accumulator.overshoot, error)
            if (kotlin.math.abs(error) <= DIAGNOSTIC_TRACKING_TOLERANCE_MBAR) accumulator.withinTolerance++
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
        perFileData: List<Map<Me7LogFileContract.Header, List<Double>>>,
        minThrottleAngle: Double = 80.0,
    ): String? {
        if (perFileData.size <= 1) return null

        val signatures = perFileData.mapNotNull { fileData ->
            val throttles = fileData[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] ?: return@mapNotNull null
            val boosts = fileData[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] ?: return@mapNotNull null
            val baros = fileData[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER] ?: return@mapNotNull null

            val wotBoosts = throttles.indices
                .filter { throttles[it] >= minThrottleAngle }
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
