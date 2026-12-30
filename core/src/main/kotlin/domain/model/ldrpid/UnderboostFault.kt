package domain.model.ldrpid

import data.contract.Me7LogFileContract
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.CalibrationDefaults
import domain.model.me7.Hack5120Mode
import domain.port.BinWriteGateway
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * The four ME7 underboost-fault maps resolved from a definition, in physical units.
 *
 * Strictly excludes `TDLDRA2` (pre-throttle pressure-ratio fault `B_mxldra`).
 */
data class UnderboostFaultMaps(
    val ndldrapu: Pair<TableDefinition, Map3d>?,
    val tdldra: Pair<TableDefinition, Map3d>?,
    val edldrp: Pair<TableDefinition, Map3d>?,
    val sdldrl: Pair<TableDefinition, Map3d>?
) {
    val hasAny: Boolean
        get() = ndldrapu != null || tdldra != null || edldrp != null || sdldrl != null

    companion object {
        val EMPTY = UnderboostFaultMaps(null, null, null, null)

        fun resolve(
            tables: List<Pair<TableDefinition, Map3d>>,
            hack5120: Boolean
        ): UnderboostFaultMaps {
            val ndldrapu = pickCurve(tables.filter { (def, _) -> matchesSymbol(def, "NDLDRAPU") })
            val tdldra = tables.firstOrNull { (def, _) -> matchesSymbol(def, "TDLDRA") }
            val edldrp = pickScaledHpa(tables.filter { (def, _) -> matchesSymbol(def, "EDLDRP") }, hack5120)
            val sdldrl = tables.firstOrNull { (def, _) -> matchesSymbol(def, "SDLDRL") }
            return UnderboostFaultMaps(ndldrapu, tdldra, edldrp, sdldrl)
        }

        private fun matchesSymbol(def: TableDefinition, symbol: String): Boolean {
            val title = def.tableName.trim().uppercase(Locale.ROOT)
            val descFirst = def.tableDescription.trim().substringBefore(' ').uppercase(Locale.ROOT)
            if (title == symbol || descFirst == symbol) return true
            if (title.startsWith("[$symbol]")) return true
            if (title.startsWith(symbol) && title.length > symbol.length) {
                val next = title[symbol.length]
                if (next == ' ' || next == ':' || next == '-' || next == '(') return true
            }
            return false
        }

        private fun pickCurve(candidates: List<Pair<TableDefinition, Map3d>>): Pair<TableDefinition, Map3d>? {
            if (candidates.isEmpty()) return null
            return candidates.firstOrNull { (_, map) -> map.xAxis.size > 1 || map.yAxis.size > 1 }
                ?: candidates.first()
        }

        /**
         * Disambiguate stock vs 5120 views of a pressure constant (e.g. `EDLDRP` 10 hPa/count vs 20 hPa/count)
         * using the same rule as `Me7ProtectionMaps` for `KFDLULS`.
         */
        private fun pickScaledHpa(
            candidates: List<Pair<TableDefinition, Map3d>>,
            hack5120: Boolean
        ): Pair<TableDefinition, Map3d>? {
            if (candidates.isEmpty()) return null
            if (candidates.size == 1) return candidates.first()
            val byDesc = if (hack5120) {
                candidates.filter { (d, _) -> d.tableDescription.contains("1/2") || d.tableName.contains("5120") }
            } else {
                candidates.filterNot { (d, _) -> d.tableDescription.contains("1/2") || d.tableName.contains("5120") }
            }
            if (byDesc.isNotEmpty() && byDesc.size < candidates.size) {
                return byDesc.first()
            }
            return if (hack5120) {
                candidates.maxByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: 0.0 }
            } else {
                candidates.minByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: Double.POSITIVE_INFINITY }
            }
        }
    }
}

/**
 * ME7 underboost-fault (`NDLDRAPU`, `TDLDRA`, `EDLDRP`, `SDLDRL`) analysis and write planning.
 *
 * Computes the worst continuous time boost stays below request by more than `EDLDRP` during full-throttle
 * pulls, then raises `NDLDRAPU` uniformly across all breakpoints to leave [CalibrationDefaults.UNDERBOOST_SPARE_TIME_FRACTION]
 * spare below `TDLDRA` — or lengthens `TDLDRA` when no storable RPM threshold clears the spare limit.
 * `EDLDRP` and `SDLDRL` always stay at the file's values unless edited by hand.
 */
object UnderboostFault {

    private const val MIN_PULL_RPM = 1000.0
    private const val MAX_SAMPLE_GAP_SECONDS = 1.0
    private const val MAX_RPM_DROP_IN_PULL = 400.0
    private const val MIN_PULL_SAMPLES = 3
    private const val MIN_PULL_RPM_SPAN = 200.0
    private const val DEFAULT_BARO_HPA = 1000.0
    private const val DEFAULT_EDLDRP_HPA = 100.0
    private const val CURVE_STEP_RPM = 100.0
    private const val VALUE_EPS = 1e-9

    data class PullSample(
        val timeSeconds: Double,
        val rpm: Double,
        val reqHpa: Double,
        val actHpa: Double
    )

    data class Pull(val samples: List<PullSample>) {
        val minRpm: Double get() = samples.minOf { it.rpm }
        val maxRpm: Double get() = samples.maxOf { it.rpm }
    }

    data class Analysis(
        val pulls: List<Pull>,
        val medianBaroHpa: Double,
        val edldrpUsedHpa: Double,
        val fileThresholdRpm: Double?,
        val fileTdldraSeconds: Double?,
        val curvePoints: List<Pair<Double, Double>>,
        val proposedNdldrapu: Map3d?,
        val proposedTdldraSeconds: Double?,
        val proposedEdldrpHpa: Double?,
        val proposedSdldrlPct: Double?,
        val checkedFromRpm: Double?,
        val worstShortSeconds: Double?,
        val ndldrapuMoved: Boolean,
        val tdldraMoved: Boolean
    ) {
        fun worstDurationAt(rpmThreshold: Double): Double =
            UnderboostFault.worstDurationAt(pulls, rpmThreshold, edldrpUsedHpa)
    }

    sealed interface WritePlan {
        data object Unchanged : WritePlan
        data class Refused(val reason: String) : WritePlan
        data class Ready(
            val names: List<String>,
            val batch: List<Pair<TableDefinition, Map3d>>
        ) : WritePlan
    }

    fun scalarValue(map: Map3d): Double? =
        map.zAxis.firstOrNull()?.firstOrNull()?.takeIf { it.isFinite() }

    fun scalarMap(template: Map3d, value: Double): Map3d {
        val rows = maxOf(template.zAxis.size, 1)
        val cols = maxOf(template.zAxis.firstOrNull()?.size ?: 1, 1)
        val z = Array(rows) { r ->
            Array(cols) { c ->
                if (r == 0 && c == 0) value else template.zAxis.getOrNull(r)?.getOrNull(c) ?: value
            }
        }
        return Map3d(template.xAxis.clone(), template.yAxis.clone(), z)
    }

    /** Linearly interpolate a 1-D baro-indexed table (`1×N` or `N×1`), clamped to axis ends. */
    fun lookupByBaro(map: Map3d, baroHpa: Double): Double {
        val firstRow = map.zAxis.firstOrNull() ?: return 0.0
        val (axis, values) = when {
            map.xAxis.size == firstRow.size && map.xAxis.size >= 2 -> map.xAxis to firstRow
            map.yAxis.size == map.zAxis.size && map.yAxis.size >= 2 ->
                map.yAxis to Array(map.zAxis.size) { r -> map.zAxis[r][0] }
            else -> return firstRow.firstOrNull() ?: 0.0
        }
        val pairs = axis.indices.map { axis[it] to values[it] }.sortedBy { it.first }
        if (baroHpa <= pairs.first().first) return pairs.first().second
        if (baroHpa >= pairs.last().first) return pairs.last().second
        for (i in 0 until pairs.lastIndex) {
            val (x0, y0) = pairs[i]
            val (x1, y1) = pairs[i + 1]
            if (baroHpa in x0..x1) {
                if (x1 == x0) return y0
                val t = (baroHpa - x0) / (x1 - x0)
                return y0 + t * (y1 - y0)
            }
        }
        return pairs.last().second
    }

    /** Shift every breakpoint cell in [map] by [delta] and round each through [gateway.storedValue]. */
    fun shiftMap(map: Map3d, axis: AxisDefinition, delta: Double, gateway: BinWriteGateway): Map3d {
        val z = Array(map.zAxis.size) { r ->
            Array(map.zAxis[r].size) { c ->
                gateway.storedValue(axis, map.zAxis[r][c] + delta)
            }
        }
        return Map3d(map.xAxis.clone(), map.yAxis.clone(), z)
    }

    fun extractPulls(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        minThrottleAngle: Double = 80.0
    ): Pair<List<Pull>, Double> {
        val times = values[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER].orEmpty()
        val rpms = values[Me7LogFileContract.Header.RPM_COLUMN_HEADER].orEmpty()
        val throttles = values[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
        val reqs = values[Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER].orEmpty()
        val acts = values[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER].orEmpty()
        val baros = values[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER]
        val gears = values[Me7LogFileContract.Header.SELECTED_GEAR_HEADER]

        val count = minOf(times.size, rpms.size, throttles.size, reqs.size, acts.size)
        if (count == 0) return emptyList<Pull>() to DEFAULT_BARO_HPA

        val pressureUnit = BoostControlProposal.pressureUnitOf(values)
        val wotBaros = mutableListOf<Double>()
        val allBaros = mutableListOf<Double>()

        val pulls = mutableListOf<Pull>()
        val current = mutableListOf<PullSample>()
        var prevGear: Int? = null

        fun flush() {
            if (current.size >= MIN_PULL_SAMPLES &&
                current.last().timeSeconds > current.first().timeSeconds &&
                (current.maxOf { it.rpm } - current.first().rpm) >= MIN_PULL_RPM_SPAN
            ) {
                pulls.add(Pull(current.toList()))
            }
            current.clear()
            prevGear = null
        }

        for (i in 0 until count) {
            val rawBaro = baros?.getOrNull(i)
            val physBaro = rawBaro?.takeIf { it.isFinite() && it > 0.0 }?.let { it / pressureUnit }
                ?.takeIf { it in 500.0..1200.0 }
            if (physBaro != null) allBaros.add(physBaro)

            val t = times[i]
            val rpm = rpms[i]
            val thr = throttles[i]
            val req = reqs[i]
            val act = acts[i]
            val isWot = t.isFinite() && rpm.isFinite() && rpm >= MIN_PULL_RPM &&
                thr.isFinite() && thr >= minThrottleAngle &&
                req.isFinite() && req > 0.0 && act.isFinite() && act > 0.0
            if (!isWot) {
                flush()
                continue
            }
            if (physBaro != null) wotBaros.add(physBaro)

            val gear = gears?.getOrNull(i)?.takeIf { it.isFinite() && it > 0.0 }?.roundToInt()
            if (current.isNotEmpty()) {
                val prev = current.last()
                val dt = t - prev.timeSeconds
                val gearChanged = prevGear != null && gear != null && gear != prevGear
                if (dt <= 0.0 || dt > MAX_SAMPLE_GAP_SECONDS || rpm < prev.rpm - MAX_RPM_DROP_IN_PULL || gearChanged) {
                    flush()
                }
            }
            current.add(PullSample(t, rpm, req / pressureUnit, act / pressureUnit))
            if (gear != null) prevGear = gear
        }
        flush()

        val baroSource = wotBaros.ifEmpty { allBaros }
        val medianBaro = if (baroSource.isEmpty()) DEFAULT_BARO_HPA else medianOf(baroSource)
        return pulls to medianBaro
    }

    private fun pullShortDuration(pull: Pull, rpmThreshold: Double, edldrpHpa: Double): Pair<Double, Boolean>? {
        val samples = pull.samples
        val startIdx = samples.indexOfFirst { it.rpm >= rpmThreshold }
        if (startIdx < 0) return null
        var anyOnTarget = false
        var runStartTime = Double.NaN
        if (startIdx > 0 && samples[startIdx].rpm > rpmThreshold && samples[startIdx - 1].rpm < rpmThreshold) {
            val prev = samples[startIdx - 1]
            val curr = samples[startIdx]
            if ((prev.reqHpa - prev.actHpa) > edldrpHpa) {
                val frac = (rpmThreshold - prev.rpm) / (curr.rpm - prev.rpm)
                runStartTime = prev.timeSeconds + frac * (curr.timeSeconds - prev.timeSeconds)
            }
        }
        var worst = 0.0
        for (i in startIdx..samples.lastIndex) {
            val isShort = (samples[i].reqHpa - samples[i].actHpa) > edldrpHpa
            if (isShort) {
                if (runStartTime.isNaN()) runStartTime = samples[i].timeSeconds
            } else {
                anyOnTarget = true
                if (!runStartTime.isNaN()) {
                    val dur = samples[i].timeSeconds - runStartTime
                    if (dur > worst) worst = dur
                    runStartTime = Double.NaN
                }
            }
        }
        if (!runStartTime.isNaN()) {
            val dur = samples.last().timeSeconds - runStartTime
            if (dur > worst) worst = dur
        }
        return worst to anyOnTarget
    }

    /**
     * True when at least one pull reaches [rpmThreshold], every pull covering [rpmThreshold] actually comes
     * within [edldrpHpa] of request (is not short for its entire suffix above [rpmThreshold]), and the longest
     * continuous short run from [rpmThreshold] onward is at most [spareLimit].
     */
    fun clearsAt(pulls: List<Pull>, rpmThreshold: Double, edldrpHpa: Double, spareLimit: Double): Boolean {
        var covered = false
        for (pull in pulls) {
            val (worst, anyOnTarget) = pullShortDuration(pull, rpmThreshold, edldrpHpa) ?: continue
            covered = true
            if (!anyOnTarget || worst > spareLimit + VALUE_EPS) return false
        }
        return covered
    }

    /**
     * Longest continuous duration (s) across all [pulls] where `(reqHpa - actHpa) > edldrpHpa`
     * starting from [rpmThreshold] in each pull that reaches it.
     */
    fun worstDurationAt(pulls: List<Pull>, rpmThreshold: Double, edldrpHpa: Double): Double {
        var worst = 0.0
        for (pull in pulls) {
            val (dur, _) = pullShortDuration(pull, rpmThreshold, edldrpHpa) ?: continue
            if (dur > worst) worst = dur
        }
        return worst
    }

    fun analyze(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        maps: UnderboostFaultMaps,
        gateway: BinWriteGateway,
        edldrpOverrideHpa: Double? = null,
        minThrottleAngle: Double = 80.0
    ): Analysis {
        val (pulls, medianBaro) = extractPulls(values, minThrottleAngle)
        val fileNdldrapu = maps.ndldrapu?.second
        val fileTdldra = maps.tdldra?.second?.let(::scalarValue)
        val fileEdldrp = maps.edldrp?.second?.let(::scalarValue)
        val fileSdldrl = maps.sdldrl?.second?.let(::scalarValue)
        val edldrpUsed = edldrpOverrideHpa?.takeIf { it.isFinite() && it >= 0.0 }
            ?: fileEdldrp
            ?: DEFAULT_EDLDRP_HPA
        val fileThreshold = fileNdldrapu?.let { lookupByBaro(it, medianBaro) }

        if (pulls.isEmpty()) {
            return Analysis(
                pulls = emptyList(),
                medianBaroHpa = medianBaro,
                edldrpUsedHpa = edldrpUsed,
                fileThresholdRpm = fileThreshold,
                fileTdldraSeconds = fileTdldra,
                curvePoints = emptyList(),
                proposedNdldrapu = fileNdldrapu,
                proposedTdldraSeconds = fileTdldra,
                proposedEdldrpHpa = fileEdldrp,
                proposedSdldrlPct = fileSdldrl,
                checkedFromRpm = fileThreshold,
                worstShortSeconds = null,
                ndldrapuMoved = false,
                tdldraMoved = false
            )
        }

        val minPullRpm = pulls.minOf { it.minRpm }
        val maxPullRpm = pulls.maxOf { it.maxRpm }
        val lo = kotlin.math.floor(minPullRpm / CURVE_STEP_RPM) * CURVE_STEP_RPM
        val hi = kotlin.math.ceil(maxPullRpm / CURVE_STEP_RPM) * CURVE_STEP_RPM
        val gridRpms = sortedSetOf<Double>().apply {
            var r = maxOf(lo, MIN_PULL_RPM)
            while (r <= hi + VALUE_EPS) {
                if (pulls.any { it.maxRpm >= r }) add(r)
                r += CURVE_STEP_RPM
            }
            if (fileThreshold != null && fileThreshold <= maxPullRpm) add(fileThreshold)
        }
        val curvePoints = gridRpms.map { rpm -> rpm to worstDurationAt(pulls, rpm, edldrpUsed) }

        val spareFactor = 1.0 - CalibrationDefaults.UNDERBOOST_SPARE_TIME_FRACTION
        val spareLimit = fileTdldra?.let { it * spareFactor }
        val baselineRpm = fileThreshold ?: minPullRpm
        val worstAtFile = worstDurationAt(pulls, baselineRpm, edldrpUsed)

        var proposedNdldrapu = fileNdldrapu
        var proposedTdldra = fileTdldra
        var checkedFrom = fileThreshold
        var worstShort = worstAtFile
        var ndldrapuMoved = false
        var tdldraMoved = false

        if (spareLimit != null && worstAtFile > spareLimit + VALUE_EPS) {
            val tdPair = checkNotNull(maps.tdldra)
            val tdFile = checkNotNull(fileTdldra)
            if (maps.ndldrapu != null && fileThreshold != null) {
                val (ndDef, ndMap) = maps.ndldrapu
                val shifted = findSmallestClearingShift(
                    ndDef.zAxis, ndMap, medianBaro, maxPullRpm, pulls, edldrpUsed, spareLimit, gateway
                )
                if (shifted != null) {
                    proposedNdldrapu = shifted
                    checkedFrom = lookupByBaro(shifted, medianBaro)
                    worstShort = worstDurationAt(pulls, checkedFrom, edldrpUsed)
                    ndldrapuMoved = !mapsEqual(ndMap, shifted, ndDef.zAxis, gateway)
                } else {
                    // NDLDRAPU stays at the file's threshold when no storable shift clears the spare limit,
                    // so the ECU still begins timing at fileThreshold; size TDLDRA from worstAtFile there.
                    val needed = worstAtFile / spareFactor
                    val rounded = ceilToStoredStep(tdPair.first.zAxis, needed, gateway)
                    proposedTdldra = maxOf(rounded, tdFile)
                    tdldraMoved = abs(proposedTdldra - tdFile) > VALUE_EPS
                }
            } else {
                val needed = worstAtFile / spareFactor
                val rounded = ceilToStoredStep(tdPair.first.zAxis, needed, gateway)
                proposedTdldra = maxOf(rounded, tdFile)
                tdldraMoved = abs(proposedTdldra - tdFile) > VALUE_EPS
            }
        }

        return Analysis(
            pulls = pulls,
            medianBaroHpa = medianBaro,
            edldrpUsedHpa = edldrpUsed,
            fileThresholdRpm = fileThreshold,
            fileTdldraSeconds = fileTdldra,
            curvePoints = curvePoints,
            proposedNdldrapu = proposedNdldrapu,
            proposedTdldraSeconds = proposedTdldra,
            proposedEdldrpHpa = fileEdldrp,
            proposedSdldrlPct = fileSdldrl,
            checkedFromRpm = checkedFrom,
            worstShortSeconds = worstShort,
            ndldrapuMoved = ndldrapuMoved,
            tdldraMoved = tdldraMoved
        )
    }

    fun planWrite(
        maps: UnderboostFaultMaps,
        analysis: Analysis?,
        editedNdldrapu: Map3d?,
        tdldraText: String?,
        edldrpText: String?,
        sdldrlText: String?,
        gateway: BinWriteGateway,
        binFile: File?
    ): WritePlan {
        val names = mutableListOf<String>()
        val batch = mutableListOf<Pair<TableDefinition, Map3d>>()

        maps.ndldrapu?.let { (def, original) ->
            val target = editedNdldrapu ?: analysis?.proposedNdldrapu ?: original
            val range = gateway.encodableRange(def.zAxis)
            val roundedZ = Array(target.zAxis.size) { r ->
                Array(target.zAxis[r].size) { c ->
                    val v = target.zAxis[r][c]
                    if (!v.isFinite()) return WritePlan.Refused("NDLDRAPU has a non-numeric value.")
                    if (range != null && (v < range.start - VALUE_EPS || v > range.endInclusive + VALUE_EPS)) {
                        return WritePlan.Refused(
                            "NDLDRAPU value ${formatNum(v)} rpm is outside the storable range ${formatNum(range.start)}..${formatNum(range.endInclusive)}."
                        )
                    }
                    gateway.storedValue(def.zAxis, v)
                }
            }
            val rounded = Map3d(original.xAxis.clone(), original.yAxis.clone(), roundedZ)
            if (!mapsEqual(original, rounded, def.zAxis, gateway)) {
                names.add("NDLDRAPU")
                batch.add(def to rounded)
            }
        }

        fun checkScalar(
            symbol: String,
            pair: Pair<TableDefinition, Map3d>?,
            typedText: String?,
            proposed: Double?
        ): WritePlan.Refused? {
            val (def, original) = pair ?: return null
            val origVal = scalarValue(original) ?: return null
            val targetVal = if (typedText != null) {
                parseScalar(typedText) ?: return WritePlan.Refused("$symbol is not a valid number.")
            } else {
                proposed ?: origVal
            }
            val range = gateway.encodableRange(def.zAxis)
            if (range != null && (targetVal < range.start - VALUE_EPS || targetVal > range.endInclusive + VALUE_EPS)) {
                return WritePlan.Refused(
                    "$symbol value ${formatNum(targetVal)} is outside the storable range ${formatNum(range.start)}..${formatNum(range.endInclusive)}."
                )
            }
            val storedTarget = gateway.storedValue(def.zAxis, targetVal)
            val storedOrig = gateway.storedValue(def.zAxis, origVal)
            if (abs(storedTarget - storedOrig) > VALUE_EPS) {
                names.add(symbol)
                batch.add(def to scalarMap(original, storedTarget))
            }
            return null
        }

        checkScalar("TDLDRA", maps.tdldra, tdldraText, analysis?.proposedTdldraSeconds)?.let { return it }
        checkScalar("EDLDRP", maps.edldrp, edldrpText, analysis?.proposedEdldrpHpa)?.let { return it }
        checkScalar("SDLDRL", maps.sdldrl, sdldrlText, analysis?.proposedSdldrlPct)?.let { return it }

        if (batch.isEmpty()) return WritePlan.Unchanged

        if (binFile != null) {
            try {
                gateway.checkBatch(binFile, batch)
            } catch (e: Exception) {
                return WritePlan.Refused(e.message ?: e.javaClass.simpleName)
            }
        }
        return WritePlan.Ready(names, batch)
    }

    fun parseScalar(text: String): Double? =
        text.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }

    private fun findSmallestClearingShift(
        axis: AxisDefinition,
        original: Map3d,
        medianBaroHpa: Double,
        maxPullRpm: Double,
        pulls: List<Pull>,
        edldrpHpa: Double,
        spareLimit: Double,
        gateway: BinWriteGateway
    ): Map3d? {
        val fileThreshold = lookupByBaro(original, medianBaroHpa)
        val step = Hack5120Mode.linearSlope(axis)?.takeIf { it > 0.0 } ?: 40.0
        val range = gateway.encodableRange(axis)
        val maxOrigCell = original.zAxis.maxOf { row -> row.max() }
        val maxAllowedShift = if (range != null) (range.endInclusive - maxOrigCell).coerceAtLeast(0.0) else Double.POSITIVE_INFINITY
        val maxUsefulShift = (maxPullRpm - fileThreshold + step).coerceAtLeast(0.0)
        val upperShift = minOf(maxAllowedShift, maxUsefulShift)
        val maxSteps = floor(upperShift / step + VALUE_EPS).toInt()
        if (maxSteps <= 0) return null

        for (k in 1..maxSteps) {
            val delta = k * step
            if (range != null && original.zAxis.any { row -> row.any { it + delta > range.endInclusive + VALUE_EPS } }) {
                return null
            }
            val candidate = shiftMap(original, axis, delta, gateway)
            val threshold = lookupByBaro(candidate, medianBaroHpa)
            if (pulls.none { it.maxRpm >= threshold }) {
                return null
            }
            if (clearsAt(pulls, threshold, edldrpHpa, spareLimit)) {
                return candidate
            }
        }
        return null
    }

    private fun ceilToStoredStep(axis: AxisDefinition, target: Double, gateway: BinWriteGateway): Double {
        val range = gateway.encodableRange(axis)
        if (range != null && target > range.endInclusive + VALUE_EPS) return target
        val stored = gateway.storedValue(axis, target)
        if (stored >= target - VALUE_EPS) return stored
        val step = Hack5120Mode.linearSlope(axis)?.takeIf { it > 0.0 } ?: 0.05
        var probe = target + step
        repeat(4) {
            if (range != null && probe > range.endInclusive + VALUE_EPS) return target
            val next = gateway.storedValue(axis, probe)
            if (next >= target - VALUE_EPS) return next
            probe += step
        }
        return target
    }

    private fun mapsEqual(a: Map3d, b: Map3d, axis: AxisDefinition, gateway: BinWriteGateway): Boolean {
        if (a.zAxis.size != b.zAxis.size) return false
        for (r in a.zAxis.indices) {
            if (a.zAxis[r].size != b.zAxis[r].size) return false
            for (c in a.zAxis[r].indices) {
                val sa = gateway.storedValue(axis, a.zAxis[r][c])
                val sb = gateway.storedValue(axis, b.zAxis[r][c])
                if (abs(sa - sb) > VALUE_EPS) return false
            }
        }
        return true
    }

    private fun medianOf(values: List<Double>): Double {
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }

    private fun formatNum(v: Double): String =
        if (abs(v - v.roundToInt()) < 1e-6) v.roundToInt().toString()
        else String.format(Locale.ROOT, "%.2f", v)
}
