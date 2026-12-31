package domain.model.optimizer

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import domain.math.Index
import domain.math.MonotoneCubicInterpolator
import domain.math.map.Map3d
import domain.model.ldrpid.KfldimxAxisConflict
import domain.model.simulator.Me7Simulator
import domain.model.simulator.MechanicalLimitDetector
import domain.model.simulator.PidSimulator
import domain.model.simulator.SafetyModeDetector
import domain.model.simulator.TransientDetector
import domain.model.simulator.EnvironmentalCorrector
import domain.model.simulator.ThrottleBodyChecker
import kotlin.math.abs

import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import domain.model.optimizer.OptimizerCalculator.ChainDiagnosis
import domain.model.optimizer.OptimizerCalculator.FilteredLogData
import domain.model.optimizer.OptimizerCalculator.KfmiopSuggestion
import domain.model.optimizer.OptimizerCalculator.Med17FuelingHealthSummary
import domain.model.optimizer.OptimizerCalculator.WotLogEntry

internal object OptimizerMapSuggesters {
    private const val MBAR_TO_PSI = 0.0145038
    private const val FEED_FORWARD_ERROR_GAIN_PCT_PER_MBAR = 0.04
    private const val FEED_FORWARD_MAX_STEP_PCT = 25.0

    /** Gives every column of a repeated breakpoint the value its samples, binned in the first of them, produced. */
    private fun copyToRepeatedBreakpoints(axis: Array<Double>, row: Array<Double>, counts: IntArray) {
        for (c in axis.indices) {
            val first = Index.equalBreakpoints(axis, c).first
            if (first == c || counts[first] == 0) continue
            row[c] = row[first]
            counts[c] = counts[first]
        }
    }

    /**
     * Suggest KFLDRL feed-forward corrections. Each full-throttle row asks KFLDIMX for the controller duty
     * `ldtvr_w` of its requested boost (`plsolr_w`, hPa), and the ECU reads KFLDRL there between its
     * breakpoints, in both directions. The cells are solved so that this reading gives the duty the row needs:
     *
     * - Rows on their request (`|actual - requested| <= toleranceMbar`, in the entries' own pressures, of which
     *   [pressureUnit] make a real hPa) need the duty they held (`ldtvm`).
     *   Where an engine-speed and duty interval holds none, the other rows take a bounded proportional step
     *   (`±0.04 %/mbar`, clamped to `±25%`) towards the request. A step the table cannot hold leaves its cells
     *   as the file has them and names the speed ([MapDelta.note]).
     * - The whole proposal is refused ([MapDelta.refusal]) only where rows on their request read more than
     *   0.5 % less than they held even with every cell they read at 100 %.
     * - The cells fit the rows in the least squares. Each is held to the file's value as strongly as the rows
     *   scatter, so that noise cannot throw a cell few rows read. An interval missed by more than its rows
     *   scatter names the speed.
     * - A cell that no row on its request reads, and the others with less than one row in all, moves at most 15 %
     *   from the file's value unless the order of duties takes it further.
     * - The `0% -> 0%` spring anchor stays, equal breakpoints hold one value, and no duty falls along a
     *   speed the logs reach. Cells the logs do not reach keep the file's values where that allows.
     */
    fun suggestKfldrlFeedForwardDelta(
        wotEntries: List<WotLogEntry>,
        kfldrlMap: Map3d,
        kfldimxMap: Map3d,
        toleranceMbar: Double = 30.0,
        pressureUnit: Double = 1.0
    ): MapDelta {
        val samples = wotEntries.filter { it.relativeBoostPsi > 0.0 }.map { entry ->
            val ldtvr = OptimizerLogFilter.lookupMap2d(kfldimxMap, entry.rpm, entry.relativeRequestedMbar).coerceIn(0.0, 100.0)
            val errorMbar = entry.requestedMap - entry.actualMap
            val onTarget = abs(errorMbar) <= toleranceMbar
            val duty = if (onTarget) entry.wgdc.coerceIn(0.0, 100.0) else {
                // The gain is per hPa of real pressure, the entries' own are [pressureUnit] of one.
                val step = (errorMbar / pressureUnit * FEED_FORWARD_ERROR_GAIN_PCT_PER_MBAR)
                    .coerceIn(-FEED_FORWARD_MAX_STEP_PCT, FEED_FORWARD_MAX_STEP_PCT)
                entry.wgdc + step
            }
            FeedForwardKfldrlSolver.Sample(entry.rpm, ldtvr, duty, onTarget)
        }
        val solved = FeedForwardKfldrlSolver.solve(kfldrlMap, samples)
        val suggested = Map3d(kfldrlMap.xAxis, kfldrlMap.yAxis, solved.values)
        return MapDelta.build("KFLDRL", kfldrlMap, suggested, solved.sampleCounts).copy(refusal = solved.refusal, note = solved.note)
    }


    /**
     * Suggest KFLDRL corrections and return a MapDelta with per-cell confidence.
     */
    fun suggestKfldrlDelta(
        wotEntries: List<WotLogEntry>,
        kfldrlMap: Map3d,
        toleranceMbar: Double = 30.0
    ): MapDelta {
        val rpmAxis = kfldrlMap.yAxis
        val pressureAxis = kfldrlMap.xAxis
        val suggested = Array(rpmAxis.size) { Array(pressureAxis.size) { 0.0 } }
        val sampleCounts = Array(rpmAxis.size) { IntArray(pressureAxis.size) }

        val wgdcSum = Array(rpmAxis.size) { DoubleArray(pressureAxis.size) }

        val boostEntries = wotEntries.filter { it.relativeBoostPsi > 0 }

        for (entry in boostEntries) {
            val rpmIdx = Index.getInsertIndex(rpmAxis.toList(), entry.rpm)
            val pressureIdx = Index.equalBreakpoints(pressureAxis, Index.getInsertIndex(pressureAxis.toList(), entry.relativeBoostPsi)).first

            wgdcSum[rpmIdx][pressureIdx] += entry.wgdc
            sampleCounts[rpmIdx][pressureIdx]++
        }

        for (rpmIdx in rpmAxis.indices) {
            // Compute raw averages for bins with data
            for (pIdx in pressureAxis.indices) {
                if (sampleCounts[rpmIdx][pIdx] > 0) {
                    suggested[rpmIdx][pIdx] = wgdcSum[rpmIdx][pIdx] / sampleCounts[rpmIdx][pIdx]
                } else {
                    suggested[rpmIdx][pIdx] = kfldrlMap.zAxis[rpmIdx][pIdx]
                }
            }

            // Apply monotone cubic smoothing across measured bins
            val measuredIndices = pressureAxis.indices.filter { sampleCounts[rpmIdx][it] > 0 }
            if (measuredIndices.size >= 3) {
                val knownX = measuredIndices.map { pressureAxis[it] }.toDoubleArray()
                val knownY = measuredIndices.map { suggested[rpmIdx][it] }.toDoubleArray()
                for (pIdx in pressureAxis.indices) {
                    if (sampleCounts[rpmIdx][pIdx] > 0) {
                        // Re-evaluate measured bins through smooth curve
                        suggested[rpmIdx][pIdx] = MonotoneCubicInterpolator.interpolate(knownX, knownY, pressureAxis[pIdx])
                    }
                }
            }

            copyToRepeatedBreakpoints(pressureAxis, suggested[rpmIdx], sampleCounts[rpmIdx])

            // Enforce monotonicity for unmeasured bins
            for (pIdx in 1 until pressureAxis.size) {
                if (suggested[rpmIdx][pIdx] < suggested[rpmIdx][pIdx - 1] && sampleCounts[rpmIdx][pIdx] == 0) {
                    suggested[rpmIdx][pIdx] = suggested[rpmIdx][pIdx - 1]
                }
            }
        }

        val suggestedMap = Map3d(pressureAxis, rpmAxis, suggested)
        return MapDelta.build("KFLDRL", kfldrlMap, suggestedMap, sampleCounts)
    }

    /**
     * Legacy suggestKfldrl that returns just the Map3d.
     */
    fun suggestKfldrl(
        wotEntries: List<WotLogEntry>,
        kfldrlMap: Map3d,
        toleranceMbar: Double = 30.0,
        rpmTolerance: Double = 200.0
    ): Map3d {
        return suggestKfldrlDelta(wotEntries, kfldrlMap, toleranceMbar).suggested
    }

    private const val THIN_STEADY_DUTY_ROWS = 4
    private const val STEADY_DUTY_GAP_POINTS = 6.0
    private const val BAROMETER_STEP_HPA = 1.25
    // One 20 hPa plsol step plus a barometer step, and the fastest short hold in the public logs.
    private const val STEADY_REQUEST_STEP_HPA = 20.0 + BAROMETER_STEP_HPA
    private const val STEADY_REQUEST_RATE_HPA_PER_SEC = 139.85
    private const val REQUEST_ROUNDOFF_HPA = 1e-9
    // The first public log interval beyond the accepted 0.25 s stretch that moves 40 hPa.
    private const val LOCAL_REQUEST_WINDOW_SEC = 0.30
    private const val TIME_ROUNDOFF_SEC = 1e-9
    // Same RPM reset as PullSegmenter, including short or flat runs that it omits from pull analysis.
    private const val PULL_RPM_DROP = 400.0

    private class SteadyDutyBin {
        var maximum = 0.0
            private set
        var samples = 0
            private set
        var pulls = 0
            private set
        private var lastPull = -1

        fun add(duty: Double, pull: Int) {
            if (duty > maximum) maximum = duty
            samples++
            if (pull != lastPull) {
                pulls++
                lastPull = pull
            }
        }
    }

    /**
     * Suggest the I limiter from the highest duty holding the boost request in each RPM and pressure bin.
     * Keep the file limit where ECU corrections leave no positive duty, or where a thinly supported drop
     * below the file also sits well below the nearest measured RPM cells on both sides. A bin with no
     * steady rows can still use the legacy KFLDRL fallback. With fewer than ten steady rows globally,
     * the entire suggestion uses that fallback.
     */
    fun suggestKfldimxDelta(
        wotEntries: List<WotLogEntry>,
        suggestedKfldrlDelta: MapDelta?,
        kfldimxMap: Map3d,
        overheadPercent: Double = 8.0,
        trackingToleranceMbar: Double = 50.0,
        @Suppress("UNUSED_PARAMETER") kfldimxXUnit: String = "hPa", // ignored (#174): the axis is plsolr_w in hPa
        currentKfldrl: Map3d? = null,
        invertThroughKfldrl: Boolean = false,
        pressureUnit: Double = 1.0,
    ): MapDelta {
        val rpm = kfldimxMap.yAxis.toList()
        val pressure = kfldimxMap.xAxis.toList()
        val firstCol = pressure.indices.map { Index.equalBreakpoints(kfldimxMap.xAxis, it).first }
        val steady = steadyDutyRows(wotEntries, trackingToleranceMbar, pressureUnit)
        val useSteady = steady.size >= 10
        val bins = Array(rpm.size) { Array(pressure.size) { SteadyDutyBin() } }
        if (useSteady) {
            for ((entry, pull) in steady) {
                val r = Index.getInsertIndex(rpm, entry.rpm)
                val c = firstCol[Index.getInsertIndex(pressure, entry.relativeRequestedMbar)]
                val controllerDuty = if (invertThroughKfldrl && currentKfldrl != null) {
                    invertKfldrlDuty(currentKfldrl, entry.rpm, entry.wgdc)
                } else {
                    entry.wgdc
                }
                val corrected = if (entry.ilimitOffsetPct != 0.0) {
                    (controllerDuty - entry.ilimitOffsetPct).coerceIn(0.0, 100.0)
                } else {
                    controllerDuty
                }
                bins[r][c].add(corrected, pull)
            }
        }

        val margin = 1.0 + overheadPercent / 100.0
        val measured = Array(rpm.size) { r ->
            DoubleArray(pressure.size) { c -> (bins[r][c].maximum * margin).coerceIn(0.0, 100.0) }
        }
        val holes = if (useSteady) steadyDutyHoles(bins, measured, kfldimxMap) else emptyArray()
        val sampleCounts = Array(rpm.size) { IntArray(pressure.size) }
        val suggestedZ = Array(rpm.size) { r ->
            Array(pressure.size) { c ->
                val first = firstCol[c]
                val bin = bins[r][first]
                val fileDuty = kfldimxMap.zAxis[r][c]
                if (useSteady && bin.samples > 0) {
                    when {
                        bin.maximum <= 0.0 || holes[r][first] -> fileDuty
                        c == first -> {
                            sampleCounts[r][c] = bin.samples
                            measured[r][c]
                        }
                        else -> fileDuty // copied from the accepted first column below
                    }
                } else {
                    if (!useSteady) {
                        sampleCounts[r][c] = suggestedKfldrlDelta
                            ?.let { interpolateKfldrlSamples(it, kfldimxMap, r, c) } ?: 0
                    }
                    val fallbackDuty = suggestedKfldrlDelta
                        ?.let { interpolateKfldrlValue(it.suggested, kfldimxMap, r, c) } ?: 0.0
                    if (fallbackDuty > 0.0) (fallbackDuty * margin).coerceIn(0.0, 100.0) else fileDuty
                }
            }
        }

        for (r in rpm.indices) copyToRepeatedBreakpoints(kfldimxMap.xAxis, suggestedZ[r], sampleCounts[r])
        return MapDelta.build("KFLDIMX", kfldimxMap, Map3d(kfldimxMap.xAxis, kfldimxMap.yAxis, suggestedZ), sampleCounts)
    }

    private data class SteadyDutyRow(val entry: WotLogEntry, val pull: Int)

    /** Assign pulls before removing crossings: discarded rows can still mark a pull boundary. */
    private fun steadyDutyRows(
        entries: List<WotLogEntry>,
        tolerance: Double,
        pressureUnit: Double,
    ): List<SteadyDutyRow> = buildList {
        var pull = 0
        var start = 0
        for (end in 1..entries.size) {
            if (end < entries.size && !entries[end].startsNewPull && !startsPullAfter(entries[end - 1], entries[end])) {
                continue
            }

            val hits = mutableListOf<Int>()
            fun finishRun() {
                if (hits.isEmpty()) return
                val timed = hits.filter { entries[it].loggedTime() != null }
                val held = heldTimedHits(entries, timed, start, end, pressureUnit).toHashSet()
                for (index in hits) {
                    val entry = entries[index]
                    if (index in held || entry.loggedTime() == null) add(SteadyDutyRow(entry, pull))
                }
                hits.clear()
            }

            for (index in start until end) {
                val row = entries[index]
                if (!(row.isTracking(tolerance) && row.relativeBoostPsi > 0.0)) continue
                if (hits.isNotEmpty() && index - hits.last() > 2) finishRun()
                hits.add(index)
            }
            finishRun()
            start = end
            pull++
        }
    }

    private fun WotLogEntry.loggedTime(): Double? = timestampSec?.takeIf { it.isFinite() }

    private fun heldTimedHits(
        entries: List<WotLogEntry>,
        timed: List<Int>,
        pullStart: Int,
        pullEnd: Int,
        pressureUnit: Double,
    ): List<Int> {
        val times = DoubleArray(timed.size) { entries[timed[it]].loggedTime()!! }
        val requests = DoubleArray(timed.size) { entries[timed[it]].relativeRequestedMbar }
        val orderedTimes = (1 until times.size).all { times[it] >= times[it - 1] }
        if (!hasFastRequestStretch(requests, times, pressureUnit, orderedTimes)) {
            return if (holdsSteadyRequest(entries, timed, pullStart, pullEnd, pressureUnit)) timed else emptyList()
        }
        val step = STEADY_REQUEST_STEP_HPA * pressureUnit
        val rate = STEADY_REQUEST_RATE_HPA_PER_SEC * pressureUnit
        val steady = BooleanArray(times.lastIndex)
        markSteadyRequestEdges(steady, requests, times, times.indices, step, rate)
        var cutStart = 0
        while (cutStart < steady.size) {
            if (steady[cutStart]) {
                cutStart++
                continue
            }
            var cutEnd = cutStart + 1
            while (cutEnd < steady.size && !steady[cutEnd]) cutEnd++
            val cutRows = cutStart..cutEnd
            val fastEnds = firstFastEndsInCut(requests, times, cutRows, pressureUnit, orderedTimes)
            markSteadyRequestEdges(steady, requests, times, cutRows, step, rate, fastEnds)
            cutStart = cutEnd
        }
        val stepSeconds = step / rate
        val barometerStep = BAROMETER_STEP_HPA * pressureUnit
        return buildList {
            var first = 0
            for (last in timed.indices) {
                if (last < steady.size && steady[last]) continue
                val left = if (first > 0) {
                    trimRequestTail(requests, times, first, last, stepSeconds, barometerStep)
                } else first
                val right = if (last < timed.lastIndex) {
                    trimRequestTail(requests, times, last, left, stepSeconds, barometerStep)
                } else last
                if (right > left) {
                    val piece = timed.subList(left, right + 1)
                    if (holdsSteadyRequest(entries, piece, pullStart, pullEnd, pressureUnit)) addAll(piece)
                }
                first = last + 1
            }
        }
    }

    private fun hasFastRequestStretch(
        requests: DoubleArray,
        times: DoubleArray,
        pressureUnit: Double,
        orderedTimes: Boolean,
    ): Boolean {
        val minimumWindow = LOCAL_REQUEST_WINDOW_SEC - TIME_ROUNDOFF_SEC
        if (times.size < 2 || times.last() - times.first() < minimumWindow) return false
        val span = requests.max() - requests.min()
        if (span <= requestAllowance(minimumWindow, pressureUnit)) return false

        for (first in times.lastIndex - 1 downTo 0) {
            if (firstFastRequestEnd(requests, times, first, times.size, span, pressureUnit, orderedTimes) < times.size) return true
        }
        return false
    }

    private fun firstFastEndsInCut(
        requests: DoubleArray,
        times: DoubleArray,
        rows: IntRange,
        pressureUnit: Double,
        orderedTimes: Boolean,
    ): IntArray {
        val span = rows.maxOf { requests[it] } - rows.minOf { requests[it] }
        var earliestEnd = rows.last + 1
        val ends = IntArray(rows.last - rows.first + 1) { earliestEnd }
        for (first in rows.last - 1 downTo rows.first) {
            earliestEnd = firstFastRequestEnd(requests, times, first, earliestEnd, span, pressureUnit, orderedTimes)
            ends[first - rows.first] = earliestEnd
        }
        return ends
    }

    private fun firstFastRequestEnd(
        requests: DoubleArray,
        times: DoubleArray,
        first: Int,
        before: Int,
        span: Double,
        pressureUnit: Double,
        orderedTimes: Boolean,
    ): Int {
        var low = requests[first]
        var high = low
        for (last in first + 1 until before) {
            val elapsed = times[last] - times[first]
            val allowance = requestAllowance(elapsed, pressureUnit)
            if (orderedTimes && span <= allowance) break
            low = minOf(low, requests[last])
            high = maxOf(high, requests[last])
            if (elapsed >= LOCAL_REQUEST_WINDOW_SEC - TIME_ROUNDOFF_SEC && high - low > allowance) return last
        }
        return before
    }

    // An edge is steady when the request stays within one coarse step around it for longer than a ramp at the limit would need.
    private fun markSteadyRequestEdges(
        steady: BooleanArray,
        requests: DoubleArray,
        times: DoubleArray,
        rows: IntRange,
        step: Double,
        rate: Double,
        firstFastEnds: IntArray? = null,
    ) {
        var coveredThrough = rows.first
        for (first in rows.first until rows.last) {
            var low = requests[first]
            var high = low
            val before = firstFastEnds?.get(first - rows.first) ?: (rows.last + 1)
            for (last in first + 1 until before) {
                if (firstFastEnds == null) {
                    low = minOf(low, requests[last])
                    high = maxOf(high, requests[last])
                    if (high - low > step + REQUEST_ROUNDOFF_HPA) break
                }
                if (last <= coveredThrough) continue
                val travel = kotlin.math.abs(requests[last] - requests[first])
                if (times[last] - times[first] + TIME_ROUNDOFF_SEC >= (travel + step) / rate) {
                    steady.fill(true, maxOf(first, coveredThrough), last)
                    coveredThrough = last
                }
            }
            if (coveredThrough == rows.last) break
        }
    }

    private fun trimRequestTail(
        requests: DoubleArray,
        times: DoubleArray,
        from: Int,
        to: Int,
        stepSeconds: Double,
        barometerStep: Double,
    ): Int {
        val direction = if (from < to) 1 else -1
        var edge = from
        while (edge != to) {
            val window = generateSequence(edge) { if (it == to) null else it + direction }
                .takeWhile { kotlin.math.abs(times[it] - times[edge]) <= LOCAL_REQUEST_WINDOW_SEC + stepSeconds + TIME_ROUNDOFF_SEC }
                .toList()
            var trimTo = edge
            var low = requests[edge]
            var high = low
            for (split in 1 until window.size) {
                val next = window[split]
                if (kotlin.math.abs(times[next] - times[edge]) > stepSeconds + TIME_ROUNDOFF_SEC ||
                    kotlin.math.abs(times[window.last()] - times[next]) < stepSeconds - TIME_ROUNDOFF_SEC
                ) break
                val rest = window.subList(split, window.size)
                val restLow = rest.minOf { requests[it] }
                val restHigh = rest.maxOf { requests[it] }
                val gap = maxOf(restLow - high, low - restHigh)
                if (gap > maxOf(restHigh - restLow, barometerStep) + REQUEST_ROUNDOFF_HPA) trimTo = next
                low = minOf(low, requests[next])
                high = maxOf(high, requests[next])
            }
            if (trimTo == edge) break
            edge = trimTo
        }
        return edge
    }

    private fun holdsSteadyRequest(
        entries: List<WotLogEntry>,
        timedHits: List<Int>,
        pullStart: Int,
        pullEnd: Int,
        pressureUnit: Double,
    ): Boolean {
        if (timedHits.isEmpty()) return true
        val basis = if (timedHits.size == 1) {
            // A single timed hit can still be a crossing. Its timed neighbours need only be WOT.
            val hit = timedHits.single()
            val before = (hit - 1 downTo pullStart).firstOrNull { entries[it].loggedTime() != null }
            val after = (hit + 1 until pullEnd).firstOrNull { entries[it].loggedTime() != null }
            listOfNotNull(before, hit, after)
        } else timedHits
        val elapsed = entries[basis.last()].loggedTime()!! - entries[basis.first()].loggedTime()!!
        if (elapsed <= 0.0) return true
        val span = basis.maxOf { entries[it].relativeRequestedMbar } - basis.minOf { entries[it].relativeRequestedMbar }
        return span <= requestAllowance(elapsed, pressureUnit)
    }

    private fun requestAllowance(elapsed: Double, pressureUnit: Double): Double =
        maxOf(STEADY_REQUEST_STEP_HPA, STEADY_REQUEST_RATE_HPA_PER_SEC * elapsed) * pressureUnit + REQUEST_ROUNDOFF_HPA

    private fun startsPullAfter(previous: WotLogEntry, entry: WotLogEntry): Boolean {
        val oldTime = previous.timestampSec
        val time = entry.timestampSec
        val oldGear = previous.gear
        val gear = entry.gear
        return previous.rpm - entry.rpm > PULL_RPM_DROP ||
            (oldTime != null && time != null && time < oldTime) ||
            (oldGear != null && oldGear > 0 && gear != null && gear > 0 && gear != oldGear)
    }

    private fun steadyDutyHoles(
        bins: Array<Array<SteadyDutyBin>>,
        measured: Array<DoubleArray>,
        file: Map3d,
    ): Array<BooleanArray> {
        val holes = Array(bins.size) { BooleanArray(file.xAxis.size) }
        for (c in file.xAxis.indices) {
            val supported = bins.indices.filter { measured[it][c] > 0.0 }
            // Take both neighbours from the original observations, even across unmeasured rows.
            for ((left, r, right) in supported.windowed(3)) {
                val bin = bins[r][c]
                val duty = measured[r][c]
                holes[r][c] = bin.samples <= THIN_STEADY_DUTY_ROWS && bin.pulls == 1 &&
                    duty < file.zAxis[r][c] &&
                    minOf(measured[left][c], measured[right][c]) - duty >= STEADY_DUTY_GAP_POINTS
            }
        }
        return holes
    }

    /**
     * Invert post-linearization WGDC (ldtvm / tvldste_w) back through KFLDRL(rpm, ldtvr_w) -> ldtvm
     * to recover the pre-KFLDRL controller duty (ldtvr_w) that KFLDIMX actually clamps.
     */
    fun invertKfldrlDuty(kfldrl: Map3d, rpm: Double, measuredActuatorDuty: Double): Double {
        if (kfldrl.xAxis.size < 2 || kfldrl.yAxis.isEmpty() || kfldrl.zAxis.isEmpty()) return measuredActuatorDuty
        val rpmIdx = Index.getInsertIndex(kfldrl.yAxis.toList(), rpm).coerceIn(0, kfldrl.zAxis.lastIndex)
        val outRow = kfldrl.zAxis[rpmIdx]
        val inAxis = kfldrl.xAxis
        if (outRow.size != inAxis.size) return measuredActuatorDuty
        if (measuredActuatorDuty <= outRow.first()) return inAxis.first().coerceIn(0.0, 100.0)
        if (measuredActuatorDuty >= outRow.last()) return inAxis.last().coerceIn(0.0, 100.0)
        for (i in 0 until outRow.size - 1) {
            val y0 = outRow[i]
            val y1 = outRow[i + 1]
            if (y1 > y0 && measuredActuatorDuty in y0..y1) {
                val t = (measuredActuatorDuty - y0) / (y1 - y0)
                return (inAxis[i] + t * (inAxis[i + 1] - inAxis[i])).coerceIn(0.0, 100.0)
            }
        }
        return measuredActuatorDuty.coerceIn(0.0, 100.0)
    }

    /** Look up KFLDRL value for a KFLDIMX bin, handling axis mismatch. */
    private fun interpolateKfldrlValue(
        suggestedKfldrl: Map3d, kfldimxMap: Map3d, rpmIdx: Int, pIdx: Int
    ): Double {
        return if (kfldimxMap.yAxis.size == suggestedKfldrl.yAxis.size &&
            kfldimxMap.xAxis.size == suggestedKfldrl.xAxis.size
        ) {
            suggestedKfldrl.zAxis[rpmIdx][pIdx]
        } else {
            val kfldrlRpmIdx = Index.getInsertIndex(suggestedKfldrl.yAxis.toList(), kfldimxMap.yAxis[rpmIdx])
            val kfldrlPIdx = Index.getInsertIndex(suggestedKfldrl.xAxis.toList(),
                kfldimxMap.xAxis[pIdx] * MBAR_TO_PSI)
            suggestedKfldrl.zAxis[kfldrlRpmIdx][kfldrlPIdx]
        }
    }

    /** Look up KFLDRL sample count for a KFLDIMX bin, handling axis mismatch. */
    private fun interpolateKfldrlSamples(
        kfldrlDelta: MapDelta, kfldimxMap: Map3d, rpmIdx: Int, pIdx: Int
    ): Int {
        return if (kfldimxMap.yAxis.size == kfldrlDelta.suggested.yAxis.size &&
            kfldimxMap.xAxis.size == kfldrlDelta.suggested.xAxis.size
        ) {
            kfldrlDelta.sampleCounts[rpmIdx][pIdx]
        } else {
            val kfldrlRpmIdx = Index.getInsertIndex(kfldrlDelta.suggested.yAxis.toList(), kfldimxMap.yAxis[rpmIdx])
            val kfldrlPIdx = Index.getInsertIndex(kfldrlDelta.suggested.xAxis.toList(),
                kfldimxMap.xAxis[pIdx] * MBAR_TO_PSI)
            if (kfldrlRpmIdx < kfldrlDelta.sampleCounts.size &&
                kfldrlPIdx < kfldrlDelta.sampleCounts[0].size)
                kfldrlDelta.sampleCounts[kfldrlRpmIdx][kfldrlPIdx] else 0
        }
    }

    /**
     * Legacy suggestKfldimx that returns just the Map3d.
     */
    fun suggestKfldimx(
        suggestedKfldrl: Map3d,
        kfldimxMap: Map3d,
        overheadPercent: Double = 8.0,
        @Suppress("UNUSED_PARAMETER") kfldimxXUnit: String = "hPa" // ignored (#174)
    ): Map3d {
        val multiplier = 1.0 + overheadPercent / 100.0
        if (kfldimxMap.yAxis.size == suggestedKfldrl.yAxis.size &&
            kfldimxMap.xAxis.size == suggestedKfldrl.xAxis.size
        ) {
            val suggested = Array(kfldimxMap.yAxis.size) { rpmIdx ->
                Array(kfldimxMap.xAxis.size) { pIdx ->
                    val v = suggestedKfldrl.zAxis[rpmIdx][pIdx]
                    if (v > 0) v * multiplier else kfldimxMap.zAxis[rpmIdx][pIdx]
                }
            }
            return Map3d(kfldimxMap.xAxis, kfldimxMap.yAxis, suggested)
        }
        val suggested = Array(kfldimxMap.yAxis.size) { rpmIdx ->
            val kfldrlRpmIdx = Index.getInsertIndex(suggestedKfldrl.yAxis.toList(), kfldimxMap.yAxis[rpmIdx])
            Array(kfldimxMap.xAxis.size) { pIdx ->
                val pressurePsi = kfldimxMap.xAxis[pIdx] * MBAR_TO_PSI
                val kfldrlPIdx = Index.getInsertIndex(suggestedKfldrl.xAxis.toList(), pressurePsi)
                val v = suggestedKfldrl.zAxis[kfldrlRpmIdx][kfldrlPIdx]
                if (v > 0) v * multiplier else kfldimxMap.zAxis[rpmIdx][pIdx]
            }
        }
        return Map3d(kfldimxMap.xAxis, kfldimxMap.yAxis, suggested)
    }

    // ── Phase 2 : VE Model (KFPBRK) with MapDelta ─────────────────────

    /**
     * Suggest KFPBRK corrections and return a MapDelta with per-cell confidence.
     */
    fun suggestKfpbrkDelta(
        wotEntries: List<WotLogEntry>,
        kfpbrkMap: Map3d,
        toleranceMbar: Double = 30.0,
        rpmTolerance: Double = 200.0,
        simulationResults: List<Me7Simulator.SimulationResult>? = null
    ): MapDelta? {
        val rpmAxis = kfpbrkMap.yAxis
        val xAxis = kfpbrkMap.xAxis
        val suggested = Array(rpmAxis.size) { Array(xAxis.size) { 0.0 } }
        val sampleCounts = Array(rpmAxis.size) { IntArray(xAxis.size) }
        var hasData = false

        for (rpmIdx in rpmAxis.indices) {
            val rpmTarget = rpmAxis[rpmIdx]

            if (simulationResults != null) {
                val simValid = simulationResults.filter { sr ->
                    abs(sr.rpm - rpmTarget) < rpmTolerance &&
                        abs(sr.actualPvdks - sr.actualPssol) <= toleranceMbar &&
                        sr.actualRl > 0 &&
                        sr.kfpbrkCorrectionFactor.isFinite() &&
                        sr.kfpbrkCorrectionFactor > 0
                }

                if (simValid.isNotEmpty()) {
                    hasData = true
                    val avgCorrection = simValid.map { it.kfpbrkCorrectionFactor }.average()
                    val safeCorrection = if (avgCorrection.isFinite()) avgCorrection else 1.0
                    for (xIdx in xAxis.indices) {
                        suggested[rpmIdx][xIdx] = kfpbrkMap.zAxis[rpmIdx][xIdx] * safeCorrection
                        sampleCounts[rpmIdx][xIdx] = simValid.size
                    }
                    continue
                }
            }

            val valid = wotEntries.filter { e ->
                abs(e.rpm - rpmTarget) < rpmTolerance &&
                    abs(e.actualMap - e.requestedMap) <= toleranceMbar &&
                    e.actualLoad > 0
            }

            if (valid.isEmpty()) {
                for (xIdx in xAxis.indices) {
                    suggested[rpmIdx][xIdx] = kfpbrkMap.zAxis[rpmIdx][xIdx]
                }
                continue
            }

            hasData = true
            val avgRatio = valid.map { e -> e.requestedLoad / e.actualLoad }.average()
            val safeRatio = if (avgRatio.isFinite()) avgRatio else 1.0

            for (xIdx in xAxis.indices) {
                suggested[rpmIdx][xIdx] = kfpbrkMap.zAxis[rpmIdx][xIdx] * safeRatio
                sampleCounts[rpmIdx][xIdx] = valid.size
            }
        }

        if (!hasData) return null
        val suggestedMap = Map3d(xAxis, rpmAxis, suggested)
        return MapDelta.build("KFPBRK", kfpbrkMap, suggestedMap, sampleCounts)
    }

    /**
     * Legacy suggestKfpbrk that returns just the Map3d.
     */
    fun suggestKfpbrk(
        wotEntries: List<WotLogEntry>,
        kfpbrkMap: Map3d,
        toleranceMbar: Double = 30.0,
        rpmTolerance: Double = 200.0,
        simulationResults: List<Me7Simulator.SimulationResult>? = null
    ): Map3d? {
        return suggestKfpbrkDelta(wotEntries, kfpbrkMap, toleranceMbar, rpmTolerance, simulationResults)?.suggested
    }

    // ── Phase 2b : KFMIOP/KFMIRL Suggestions (Link 1 Fix) ──────────────

    /**
     * Suggest KFMIOP corrections for RPMs where the torque structure caps rlsol.
     *
     * KFMIOP maps (load%, RPM) → torque. If at a given RPM rlsol < LDRXN * 0.95,
     * the torque structure is limiting load. We scale the maximum torque output at
     * that RPM so that the load request can reach LDRXN.
     *
     * Algorithm: for each RPM row, find the peak torque value. If samples at that
     * RPM are torque-limited, compute the ratio (LDRXN / avg_rlsol) and scale
     * all torque cells in that row proportionally.
     */
    fun suggestKfmiopDelta(
        simulationResults: List<Me7Simulator.SimulationResult>,
        kfmiopMap: Map3d,
        ldrxnTarget: Double,
        rpmTolerance: Double = 250.0,
        maxEncodable: Double? = null
    ): MapDelta? =
        suggestKfmiopRows(simulationResults, kfmiopMap, ldrxnTarget, rpmTolerance, maxEncodable).delta

    private fun torqueRowAboveMaximum(rpm: Double, factor: Double, peak: Double, max: Double): String {
        val rpmText = if (rpm % 1.0 == 0.0) rpm.toLong().toString() else "%.2f".format(java.util.Locale.ROOT, rpm)
        return "WARNING: KFMIOP row $rpmText rpm left unchanged: the logs ask for x${"%.3f".format(java.util.Locale.ROOT, factor)}, " +
            "which would take its largest torque to ${"%.1f".format(java.util.Locale.ROOT, peak)} %, above the maximum encodable " +
            "${"%.3f".format(java.util.Locale.ROOT, max)} %. KFMIOP torque is normalised to MDNORM, which sets the torque scale: " +
            "check MDNORM, or rescale KFMIOP with the KFMIOP tool, then run the Optimizer again."
    }

    /** KFMIOP suggestion plus the rows it left as they are (see [suggestKfmiopRows]). */

    fun suggestKfmiopRows(
        simulationResults: List<Me7Simulator.SimulationResult>,
        kfmiopMap: Map3d,
        ldrxnTarget: Double,
        rpmTolerance: Double = 250.0,
        maxEncodable: Double? = null
    ): KfmiopSuggestion {
        val leftUnchanged = mutableListOf<String>()
        val rpmAxis = kfmiopMap.yAxis
        val xAxis = kfmiopMap.xAxis
        val suggested = Array(rpmAxis.size) { r -> Array(xAxis.size) { c -> kfmiopMap.zAxis[r][c] } }
        val sampleCounts = Array(rpmAxis.size) { IntArray(xAxis.size) }
        var hasChanges = false

        for (rpmIdx in rpmAxis.indices) {
            val rpmTarget = rpmAxis[rpmIdx]
            val nearBy = simulationResults.filter { abs(it.rpm - rpmTarget) < rpmTolerance }
            if (nearBy.isEmpty()) continue

            val capped = nearBy.filter { it.torqueLimited }
            if (capped.isEmpty()) {
                // Not torque-limited at this RPM — keep original values
                for (xIdx in xAxis.indices) {
                    sampleCounts[rpmIdx][xIdx] = nearBy.size
                }
                continue
            }

            // Compute scale factor: how much we need to expand the torque range
            val avgRlsol = capped.map { it.rlsol }.average()
            if (avgRlsol <= 0) continue

            // Scale so the peak torque supports LDRXN instead of just avgRlsol
            val scaleFactor = ldrxnTarget / avgRlsol
            // Safety cap: don't scale more than 30%
            val safeFactor = scaleFactor.coerceAtMost(1.30)

            val peak = kfmiopMap.zAxis[rpmIdx].maxOrNull() ?: 0.0
            if (safeFactor > 1.005 && maxEncodable != null && peak * safeFactor > maxEncodable + 1e-9) {
                // #170: the scaled row would pass the largest value the map stores. Never clamp (#145) and
                // never scale down to fit: the row stays as it is and the tuner is told why.
                leftUnchanged += torqueRowAboveMaximum(rpmTarget, safeFactor, peak * safeFactor, maxEncodable)
                for (xIdx in xAxis.indices) {
                    sampleCounts[rpmIdx][xIdx] = nearBy.size
                }
            } else if (safeFactor > 1.005) {
                hasChanges = true
                for (xIdx in xAxis.indices) {
                    suggested[rpmIdx][xIdx] = kfmiopMap.zAxis[rpmIdx][xIdx] * safeFactor
                    sampleCounts[rpmIdx][xIdx] = capped.size
                }
            } else {
                for (xIdx in xAxis.indices) {
                    sampleCounts[rpmIdx][xIdx] = nearBy.size
                }
            }
        }

        if (!hasChanges) return KfmiopSuggestion(null, leftUnchanged)
        val suggestedMap = Map3d(xAxis, rpmAxis, suggested)
        return KfmiopSuggestion(MapDelta.build("KFMIOP", kfmiopMap, suggestedMap, sampleCounts), leftUnchanged)
    }

    /**
     * Suggest KFMIRL as the inverse of the suggested KFMIOP.
     *
     * KFMIRL maps (torque, RPM) -> load %. The Funktionsrahmen has it "invers zum Kennfeld KFMIOP"
     * (me7-raw.txt:128517). It is built with [domain.model.kfmirl.KfmirlInverse], the inverse the KFMIRL
     * screen uses (#171): linear per torque segment, rows paired by rpm value, column 0 and the cells KFMIOP
     * carries no information for kept from the base KFMIRL.
     */
    fun suggestKfmirlDelta(
        suggestedKfmiop: Map3d,
        kfmirlMap: Map3d
    ): MapDelta {
        val inverse = domain.model.kfmirl.KfmirlInverse.calculate(suggestedKfmiop, kfmirlMap)
        // Sample counts: use uniform count since inverse is a mathematical operation
        val sampleCounts = Array(kfmirlMap.yAxis.size) { IntArray(kfmirlMap.xAxis.size) { 100 } }
        return MapDelta.build("KFMIRL", kfmirlMap, inverse, sampleCounts)
    }

}
