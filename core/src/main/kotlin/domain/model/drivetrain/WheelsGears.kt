package domain.model.drivetrain

import data.parser.xdf.AxisDefinition
import domain.math.map.Map3d
import domain.model.CalibrationDefaults
import domain.model.logplotter.VehicleDynoProfile
import domain.model.me7settings.SettingsSnapshot
import domain.port.BinWriteGateway
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * How ME7 derives vehicle road speed from `CWGGVFZG` (ME7 Funktionsrahmen me7/me7-raw.txt:103553-103555):
 * - bit 0 set: CAN cluster — `AIMVM` has no effect
 * - bit 1 set (without bit 0): CAN ABS — `AIMVM` has no effect (with bit 2 also set, cluster or ABS over CAN)
 * - bit 2 set alone: runtime-conditional CAN cluster when cluster CAN is received, else hardware pulses
 * - bits 0..2 clear: hardware speed pulses — `AIMVM` applies
 * - `CWGGVFZG` missing from the definition: unknown
 */
enum class RoadSpeedSource {
    PULSES,
    CAN_CLUSTER,
    CAN_ABS,
    CAN_CLUSTER_OR_ABS,
    CAN_CONDITIONAL,
    UNKNOWN;

    val isCanOnly: Boolean
        get() = this == CAN_CLUSTER || this == CAN_ABS || this == CAN_CLUSTER_OR_ABS

    val scalesWithAimvm: Boolean
        get() = this == PULSES
}

/** One log file's parsed gear rows paired with the `AIMVM` stored on the revision that produced it (null if unknown). */
data class GearLogInput(
    val rows: List<GearRow>,
    val revisionAimvm: Double?,
)

/** Result of clustering steady-state `rpm / speedKmh` endpoints and assigning them to gears 1..6. */
data class GearDetectionResult(
    /** Detected median `rpm / km/h` per gear (indices 0..5 = 1st..6th); null when unlogged or disputed. */
    val logged: List<Double?>,
    /** Total steady-state endpoints extracted across all logs. */
    val endpointCount: Int,
    /** Gear indices (0..5) whose assignment was within `ln(1.02)` of another assignment and left blank. */
    val disputedGears: Set<Int>,
)

/** Unwritten edits on the Wheels & Gears page. */
data class WheelsGearsEdits(
    val fileTyre: String? = null,
    val fittedTyre: String? = null,
    /** Typed threshold overrides keyed by map name (`NVQUOT1O`..`NVQUOT6U`). */
    val thresholds: Map<String, Double> = emptyMap(),
)

/** One gear's file, calculated, and proposed (with typed override) thresholds. */
data class GearBandRow(
    val gear: Int,
    val upperName: String,
    val lowerName: String,
    val fileUpper: Double?,
    val fileLower: Double?,
    val calculatedUpper: Double?,
    val calculatedLower: Double?,
    val proposedUpper: Double?,
    val proposedLower: Double?,
    val logged: Double?,
) {
    val isOutside: Boolean
        get() = logged != null && fileUpper != null && fileLower != null &&
            (logged > fileUpper || logged < fileLower)
}

/** What the Wheels & Gears page shows and asks to write. */
data class WheelsGearsPlan(
    val roadSpeedSource: RoadSpeedSource,
    val fileAimvm: Double?,
    val proposedAimvm: Double?,
    val finalStoredAimvm: Double?,
    val fileTyreText: String,
    val fittedTyreText: String,
    val fileCircumferenceMm: Double?,
    val fittedCircumferenceMm: Double?,
    val fileTyreInvalid: Boolean,
    val fittedTyreInvalid: Boolean,
    val hasAllGearThresholds: Boolean,
    val hasAnyGearThresholds: Boolean,
    val missingGearThresholds: List<String>,
    val gears: List<GearBandRow>,
    val detection: GearDetectionResult,
    val outsideCount: Int,
    val values: Map<String, Map3d>,
    val refusal: String? = null,
)

/**
 * Tyre circumference pulse scaling (`AIMVM`, `CWGGVFZG`) and manual gear-detection threshold
 * calibration (`NVQUOT1O`..`NVQUOT6U`) on ME7.
 */
object WheelsGears {
    const val AIMVM = "AIMVM"
    const val CWGGVFZG = "CWGGVFZG"
    const val GEAR_COUNT = 6

    val NVQUOT_NAMES: List<String> = (1..GEAR_COUNT).flatMap { listOf("NVQUOT${it}O", "NVQUOT${it}U") }

    private const val TOLERANCE = 1e-9

    fun upperName(gearIndex: Int): String = "NVQUOT${gearIndex + 1}O"
    fun lowerName(gearIndex: Int): String = "NVQUOT${gearIndex + 1}U"

    fun tyreCircumferenceMm(spec: String): Double? =
        VehicleDynoProfile.parseTireDiameterMm(spec)?.let { PI * it }

    fun aimvmKey(storedAimvm: Double): String = storedAimvm.toString()

    fun roadSpeedSource(snapshot: SettingsSnapshot): RoadSpeedSource {
        val raw = snapshot.value(CWGGVFZG) ?: return RoadSpeedSource.UNKNOWN
        if (!raw.isFinite()) return RoadSpeedSource.UNKNOWN
        val byte = raw.roundToInt() and 0xFF
        val bit0 = (byte and 1) != 0
        val bit1 = (byte and 2) != 0
        val bit2 = (byte and 4) != 0
        return when {
            bit0 -> RoadSpeedSource.CAN_CLUSTER
            bit1 && bit2 -> RoadSpeedSource.CAN_CLUSTER_OR_ABS
            bit1 -> RoadSpeedSource.CAN_ABS
            bit2 -> RoadSpeedSource.CAN_CONDITIONAL
            else -> RoadSpeedSource.PULSES
        }
    }

    /**
     * Pools steady-state `rpm / speedKmh` endpoints from [inputs] in log space, extracts credible
     * gear peaks without forcing six, and assigns them in order to the file's bands.
     */
    fun detectGears(
        inputs: List<GearLogInput>,
        fileBands: List<Pair<Double?, Double?>>,
        roadSpeedSource: RoadSpeedSource,
        preEditAimvm: Double?,
        finalStoredAimvm: Double?,
    ): GearDetectionResult {
        val windowSize = CalibrationDefaults.GEAR_STEADY_WINDOW_ROWS
        val minRpm = CalibrationDefaults.GEAR_MIN_RPM
        val minSpeed = CalibrationDefaults.GEAR_MIN_SPEED_KMH
        val maxMinRatio = CalibrationDefaults.GEAR_STEADY_MAX_MIN_RATIO

        val endpoints = ArrayList<Double>()
        for (input in inputs) {
            val scale = if (roadSpeedSource.scalesWithAimvm && finalStoredAimvm != null && finalStoredAimvm > 0.0) {
                val denom = input.revisionAimvm?.takeIf { it.isFinite() && it > 0.0 } ?: preEditAimvm
                if (denom != null && denom > 0.0) finalStoredAimvm / denom else 1.0
            } else {
                1.0
            }
            val rows = input.rows
            if (rows.size < windowSize) continue
            for (end in (windowSize - 1) until rows.size) {
                val start = end - windowSize + 1
                if (rows[end].rowNumber - rows[start].rowNumber != windowSize - 1) continue
                var ok = true
                var minQ = Double.POSITIVE_INFINITY
                var maxQ = 0.0
                var lastQ = 0.0
                for (i in start..end) {
                    val row = rows[i]
                    if (!row.rpm.isFinite() || !row.speedKmh.isFinite() ||
                        row.rpm < minRpm || row.speedKmh < minSpeed
                    ) {
                        ok = false
                        break
                    }
                    val q = row.rpm / row.speedKmh
                    if (q < minQ) minQ = q
                    if (q > maxQ) maxQ = q
                    if (i == end) lastQ = q
                }
                if (ok && minQ > 0.0 && maxQ / minQ <= maxMinRatio) {
                    endpoints.add(lastQ * scale)
                }
            }
        }

        if (endpoints.size < CalibrationDefaults.GEAR_CLUSTER_MIN_ROWS) {
            return GearDetectionResult(
                logged = List(GEAR_COUNT) { null },
                endpointCount = endpoints.size,
                disputedGears = emptySet(),
            )
        }

        data class Peak(val quotient: Double, val logQuotient: Double, val count: Int)

        val clusterSpan = ln(CalibrationDefaults.GEAR_CLUSTER_WINDOW_RATIO)
        val suppressRadius = ln(CalibrationDefaults.GEAR_DUPLICATE_SUPPRESS_RATIO)
        val minRows = CalibrationDefaults.GEAR_CLUSTER_MIN_ROWS

        var remaining = endpoints.map { ln(it) }.sorted()
        val rawPeaks = ArrayList<Peak>()

        while (remaining.size >= minRows) {
            var bestCount = 0
            var bestLeft = 0
            var bestRight = 0
            var right = 0
            for (left in remaining.indices) {
                while (right < remaining.size && remaining[right] - remaining[left] <= clusterSpan) {
                    right++
                }
                val count = right - left
                if (count > bestCount) {
                    bestCount = count
                    bestLeft = left
                    bestRight = right
                }
            }
            if (bestCount < minRows) break
            val midIdx = bestLeft + bestCount / 2
            val medianLog = if (bestCount % 2 == 1) {
                remaining[midIdx]
            } else {
                0.5 * (remaining[midIdx - 1] + remaining[midIdx])
            }
            rawPeaks.add(Peak(quotient = exp(medianLog), logQuotient = medianLog, count = bestCount))
            remaining = remaining.filter { abs(it - medianLog) > suppressRadius }
        }

        val credible = rawPeaks
            .filter {
                it.quotient in CalibrationDefaults.GEAR_MIN_PLAUSIBLE_QUOTIENT..CalibrationDefaults.GEAR_MAX_PLAUSIBLE_QUOTIENT
            }
            .let { list ->
                if (list.size <= GEAR_COUNT) list
                else list.sortedWith(compareByDescending<Peak> { it.count }.thenByDescending { it.quotient })
                    .take(GEAR_COUNT)
            }
            .sortedByDescending { it.quotient }

        if (credible.isEmpty()) {
            return GearDetectionResult(
                logged = List(GEAR_COUNT) { null },
                endpointCount = endpoints.size,
                disputedGears = emptySet(),
            )
        }

        if (credible.size == GEAR_COUNT) {
            return GearDetectionResult(
                logged = credible.map { it.quotient },
                endpointCount = endpoints.size,
                disputedGears = emptySet(),
            )
        }

        // Fewer than 6 credible peaks: minimize total absolute log distance to file bands in order, one-to-one.
        val bandLogCenters = List(GEAR_COUNT) { g ->
            val (u, l) = fileBands.getOrNull(g) ?: (null to null)
            when {
                u != null && l != null && u > 0.0 && l > 0.0 -> 0.5 * (ln(u) + ln(l))
                u != null && u > 0.0 -> ln(u)
                l != null && l > 0.0 -> ln(l)
                else -> null
            }
        }
        if (bandLogCenters.any { it == null }) {
            return GearDetectionResult(
                logged = List(GEAR_COUNT) { null },
                endpointCount = endpoints.size,
                disputedGears = emptySet(),
            )
        }

        val centers = bandLogCenters.map { it!! }
        val k = credible.size
        val assignments = ArrayList<Pair<IntArray, Double>>()
        val chosen = IntArray(k)

        fun enumerate(peakIdx: Int, startGear: Int, runningCost: Double) {
            if (peakIdx == k) {
                assignments.add(chosen.copyOf() to runningCost)
                return
            }
            val maxStart = GEAR_COUNT - (k - peakIdx)
            for (gear in startGear..maxStart) {
                chosen[peakIdx] = gear
                val stepCost = abs(credible[peakIdx].logQuotient - centers[gear])
                enumerate(peakIdx + 1, gear + 1, runningCost + stepCost)
            }
        }
        enumerate(0, 0, 0.0)

        val bestCost = assignments.minOf { it.second }
        val margin = ln(CalibrationDefaults.GEAR_ASSIGNMENT_AMBIGUITY_RATIO)
        val nearBest = assignments.filter { it.second <= bestCost + margin + TOLERANCE }

        val logged = MutableList<Double?>(GEAR_COUNT) { null }
        val disputed = LinkedHashSet<Int>()
        for (g in 0 until GEAR_COUNT) {
            val assignedPeaks = nearBest.map { (arr, _) ->
                val idx = arr.indexOf(g)
                if (idx >= 0) idx else null
            }.distinct()
            when {
                assignedPeaks.size == 1 && assignedPeaks[0] != null -> logged[g] = credible[assignedPeaks[0]!!].quotient
                assignedPeaks.size > 1 -> disputed += g
            }
        }

        return GearDetectionResult(
            logged = logged,
            endpointCount = endpoints.size,
            disputedGears = disputed,
        )
    }

    fun plan(
        snapshot: SettingsSnapshot,
        edits: WheelsGearsEdits,
        savedFileTyre: String?,
        logInputs: List<GearLogInput>,
        gateway: BinWriteGateway,
    ): WheelsGearsPlan {
        val source = roadSpeedSource(snapshot)
        val fileAimvm = snapshot.value(AIMVM)
        val aimvmDef = snapshot.definition(AIMVM)

        val baselineText = savedFileTyre?.trim().orEmpty()
        val fileTyreText = edits.fileTyre ?: baselineText
        val fittedTyreText = edits.fittedTyre ?: fileTyreText

        val fileCirc = tyreCircumferenceMm(fileTyreText)
        val fittedCirc = tyreCircumferenceMm(fittedTyreText)
        val fileTyreInvalid = fileTyreText.isNotBlank() && fileCirc == null
        val fittedTyreInvalid = fittedTyreText.isNotBlank() && fittedCirc == null

        val proposedAimvm = when {
            fileAimvm == null -> null
            fileCirc != null && fittedCirc != null && abs(fileCirc - fittedCirc) > TOLERANCE ->
                fileAimvm * (fileCirc / fittedCirc)
            else -> fileAimvm
        }
        val finalStoredAimvm = if (proposedAimvm != null && aimvmDef != null && proposedAimvm.isFinite()) {
            val range = gateway.encodableRange(aimvmDef.zAxis)
            if (range == null || proposedAimvm in (range.start - TOLERANCE)..(range.endInclusive + TOLERANCE)) {
                gateway.storedValue(aimvmDef.zAxis, proposedAimvm)
            } else {
                proposedAimvm
            }
        } else {
            proposedAimvm
        }

        val missingGears = NVQUOT_NAMES.filterNot { it in snapshot.tables }
        val hasAllGears = missingGears.isEmpty()
        val hasAnyGears = missingGears.size < NVQUOT_NAMES.size

        val fileUpper = Array<Double?>(GEAR_COUNT) { g -> snapshot.value(upperName(g)) }
        val fileLower = Array<Double?>(GEAR_COUNT) { g -> snapshot.value(lowerName(g)) }
        val fileBands = List(GEAR_COUNT) { g -> fileUpper[g] to fileLower[g] }

        val detection = if (hasAllGears && logInputs.isNotEmpty()) {
            detectGears(
                inputs = logInputs,
                fileBands = fileBands,
                roadSpeedSource = source,
                preEditAimvm = fileAimvm,
                finalStoredAimvm = finalStoredAimvm,
            )
        } else {
            GearDetectionResult(List(GEAR_COUNT) { null }, 0, emptySet())
        }

        val outsideCount = (0 until GEAR_COUNT).count { g ->
            val q = detection.logged[g]
            val u = fileUpper[g]
            val l = fileLower[g]
            q != null && u != null && l != null && (q > u || q < l)
        }

        val calcUpper = fileUpper.copyOf()
        val calcLower = fileLower.copyOf()
        if (hasAllGears && outsideCount > 0) {
            val overlap = CalibrationDefaults.GEAR_BAND_OVERLAP_FRACTION
            for (g in 0 until GEAR_COUNT - 1) {
                val qHi = detection.logged[g]
                val qLo = detection.logged[g + 1]
                if (qHi != null && qLo != null) {
                    val mid = sqrt(qHi * qLo)
                    calcLower[g] = mid * (1.0 - overlap)
                    calcUpper[g + 1] = mid * (1.0 + overlap)
                }
            }
            val q1 = detection.logged[0]
            if (q1 != null && fileUpper[0] != null && q1 > fileUpper[0]!!) {
                calcUpper[0] = extendUpperToInclude(q1, snapshot.definition(upperName(0))?.zAxis, gateway)
            }
            val q6 = detection.logged[GEAR_COUNT - 1]
            if (q6 != null && fileLower[GEAR_COUNT - 1] != null && q6 < fileLower[GEAR_COUNT - 1]!!) {
                calcLower[GEAR_COUNT - 1] = extendLowerToInclude(
                    q6,
                    snapshot.definition(lowerName(GEAR_COUNT - 1))?.zAxis,
                    gateway,
                )
            }
        }

        val gears = List(GEAR_COUNT) { g ->
            val uName = upperName(g)
            val lName = lowerName(g)
            GearBandRow(
                gear = g + 1,
                upperName = uName,
                lowerName = lName,
                fileUpper = fileUpper[g],
                fileLower = fileLower[g],
                calculatedUpper = calcUpper[g],
                calculatedLower = calcLower[g],
                proposedUpper = edits.thresholds[uName] ?: calcUpper[g],
                proposedLower = edits.thresholds[lName] ?: calcLower[g],
                logged = detection.logged[g],
            )
        }

        val values = LinkedHashMap<String, Map3d>()
        var refusal: String? = null
        if (proposedAimvm != null && AIMVM in snapshot.tables) {
            values[AIMVM] = scalar(proposedAimvm)
        }
        for (row in gears) {
            if (row.upperName in snapshot.tables && row.proposedUpper != null) {
                if (!row.proposedUpper.isFinite() && refusal == null) {
                    refusal = "${row.upperName}: enter a finite number"
                }
                values[row.upperName] = scalar(row.proposedUpper)
            }
            if (row.lowerName in snapshot.tables && row.proposedLower != null) {
                if (!row.proposedLower.isFinite() && refusal == null) {
                    refusal = "${row.lowerName}: enter a finite number"
                }
                values[row.lowerName] = scalar(row.proposedLower)
            }
            val gearChanged = row.upperName in edits.thresholds || row.lowerName in edits.thresholds ||
                (row.proposedUpper != row.fileUpper || row.proposedLower != row.fileLower)
            if (gearChanged &&
                row.proposedUpper != null && row.proposedLower != null &&
                row.proposedUpper.isFinite() && row.proposedLower.isFinite() &&
                row.proposedLower >= row.proposedUpper && refusal == null
            ) {
                refusal = "${row.lowerName} must be below ${row.upperName}"
            }
        }

        val finalValues = if (refusal != null) emptyMap() else values

        return WheelsGearsPlan(
            roadSpeedSource = source,
            fileAimvm = fileAimvm,
            proposedAimvm = proposedAimvm,
            finalStoredAimvm = finalStoredAimvm,
            fileTyreText = fileTyreText,
            fittedTyreText = fittedTyreText,
            fileCircumferenceMm = fileCirc,
            fittedCircumferenceMm = fittedCirc,
            fileTyreInvalid = fileTyreInvalid,
            fittedTyreInvalid = fittedTyreInvalid,
            hasAllGearThresholds = hasAllGears,
            hasAnyGearThresholds = hasAnyGears,
            missingGearThresholds = missingGears,
            gears = gears,
            detection = detection,
            outsideCount = outsideCount,
            values = finalValues,
            refusal = refusal,
        )
    }

    private fun extendUpperToInclude(logged: Double, axis: AxisDefinition?, gateway: BinWriteGateway): Double {
        val margin = logged * (1.0 + CalibrationDefaults.GEAR_BAND_OVERLAP_FRACTION)
        if (axis == null) return margin
        val range = gateway.encodableRange(axis) ?: return margin
        if (logged > range.endInclusive + TOLERANCE) return logged
        var candidate = minOf(margin, range.endInclusive)
        if (gateway.storedValue(axis, candidate) >= logged - TOLERANCE) return candidate
        val step = estimateStep(axis, range)
        for (n in 1..8) {
            candidate = minOf(logged + step * n, range.endInclusive)
            if (gateway.storedValue(axis, candidate) >= logged - TOLERANCE) return candidate
        }
        return candidate
    }

    private fun extendLowerToInclude(logged: Double, axis: AxisDefinition?, gateway: BinWriteGateway): Double {
        val margin = logged * (1.0 - CalibrationDefaults.GEAR_BAND_OVERLAP_FRACTION)
        if (axis == null) return margin
        val range = gateway.encodableRange(axis) ?: return margin
        if (logged < range.start - TOLERANCE) return logged
        var candidate = maxOf(margin, range.start)
        if (gateway.storedValue(axis, candidate) <= logged + TOLERANCE) return candidate
        val step = estimateStep(axis, range)
        for (n in 1..8) {
            candidate = maxOf(logged - step * n, range.start)
            if (gateway.storedValue(axis, candidate) <= logged + TOLERANCE) return candidate
        }
        return candidate
    }

    private fun estimateStep(axis: AxisDefinition, range: ClosedFloatingPointRange<Double>): Double {
        val maxCount = ((1L shl axis.sizeBits.coerceIn(1, 31)) - 1L).toDouble()
        val span = (range.endInclusive - range.start).coerceAtLeast(1e-6)
        return span / maxCount
    }

    private fun scalar(value: Double) = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(value)))
}
