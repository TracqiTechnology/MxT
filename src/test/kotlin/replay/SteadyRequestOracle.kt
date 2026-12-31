package replay

private typealias Clocked = IndexedValue<SteadyRequestOracle.Sample>

/** Raw CSV evidence for KFLDIMX. Requests are in physical hPa and time is in seconds. */
internal object SteadyRequestOracle {
    data class Sample(val pull: Int, val time: Double?, val request: Double, val tracking: Boolean)

    fun heldIndices(samples: List<Sample>): Set<Int> = buildSet {
        for (pull in samples.withIndex().groupBy { it.value.pull }.values) {
            val hits = pull.filter { it.value.tracking }
            val starts = listOf(0) + hits.zipWithNext().mapIndexedNotNull { i, (a, b) ->
                (i + 1).takeIf { b.index - a.index > 2 }
            }
            for ((from, until) in (starts + hits.size).zipWithNext()) {
                val run = hits.subList(from, until)
                addAll(run.filterNot { it.value.time?.isFinite() == true }.map { it.index })
                val timed = run.filter { it.value.time?.isFinite() == true }
                if (timed.isEmpty()) continue
                val context = if (timed.size == 1) {
                    val hit = timed.single()
                    val clocked = pull.filter { it.value.time?.isFinite() == true }
                    val at = clocked.indexOf(hit)
                    clocked.subList(maxOf(at - 1, 0), minOf(at + 2, clocked.size))
                } else timed
                if (hasFastStretch(timed)) {
                    addAll(heldPieces(timed).flatten().map { it.index })
                } else if (holds(context)) {
                    addAll(timed.map { it.index })
                }
            }
        }
    }

    private fun holds(rows: List<Clocked>): Boolean {
        val span = rows.maxOf { it.value.request } - rows.minOf { it.value.request }
        val seconds = rows.last().value.time!! - rows.first().value.time!!
        return seconds <= 0.0 || span <= 21.250000001 || span / seconds <= 139.85000001
    }

    private const val BAROMETER_STEP = 1.25
    private const val STEP = 20.0 + BAROMETER_STEP
    private const val RATE = 139.85
    private const val WINDOW = 0.30
    private const val EPSILON = 1e-9

    private fun elapsed(start: Clocked, end: Clocked) = end.value.time!! - start.value.time!!

    private fun hasFastStretch(rows: List<Clocked>): Boolean {
        if (rows.size < 2 || elapsed(rows.first(), rows.last()) < WINDOW - EPSILON) return false
        val totalRange = rows.maxOf { it.value.request } - rows.minOf { it.value.request }
        if (totalRange <= RATE * (WINDOW - EPSILON) + EPSILON) return false
        val monotonic = rows.zipWithNext().all { (a, b) -> elapsed(a, b) >= 0.0 }
        return rows.indices.any { start ->
            var min = rows[start].value.request
            var max = min
            (start + 1 until rows.size).asSequence()
                .takeWhile { !monotonic || elapsed(rows[start], rows[it]) * RATE + EPSILON < totalRange }
                .any { end ->
                    val request = rows[end].value.request
                    min = minOf(min, request)
                    max = maxOf(max, request)
                    val seconds = elapsed(rows[start], rows[end])
                    seconds >= WINDOW - EPSILON && max - min > RATE * seconds + EPSILON
                }
        }
    }

    private fun heldPieces(rows: List<Clocked>): List<List<Clocked>> {
        val narrow = supportedBoundaries(rows, 0..rows.lastIndex)
        val unsupported = (1 until rows.size).filterNot { narrow[it] }
        val cutStretches = unsupported.withIndex().groupBy({ it.value - it.index }, { it.value }).values
        val wide = cutStretches.flatMap { cuts ->
            val section = cuts.first() - 1..cuts.last()
            val eligible = supportedBoundaries(rows, section, latestFastStarts(rows, section))
            cuts.filter { eligible[it - section.first] }
        }.toSet()
        val boundaries = listOf(0) + unsupported.filterNot { it in wide } + rows.size
        return boundaries.zipWithNext().mapNotNull { (start, end) ->
            if (end - start < 2) return@mapNotNull null
            val piece = rows.subList(start, end)
            val left = if (start > 0) withoutTail(piece) else piece
            val both = if (end < rows.size) withoutTail(left.asReversed()).asReversed() else left
            both.takeIf { it.size >= 2 && holds(it) }
        }
    }

    private fun latestFastStarts(rows: List<Clocked>, section: IntRange): List<Int> {
        var latest = section.first - 1
        return section.map { end ->
            var low = rows[end].value.request
            var high = low
            for (start in end - 1 downTo latest + 1) {
                val request = rows[start].value.request
                low = minOf(low, request)
                high = maxOf(high, request)
                val seconds = elapsed(rows[start], rows[end])
                if (seconds >= WINDOW - EPSILON && high - low > RATE * seconds + EPSILON) {
                    latest = start
                    break
                }
            }
            latest
        }
    }

    private fun supportedBoundaries(
        rows: List<Clocked>,
        section: IntRange,
        latestFastStarts: List<Int>? = null,
    ): BooleanArray {
        // Count qualifying intervals across each boundary with a sweep over their endpoints.
        val length = section.last - section.first + 1
        val intervalEnds = IntArray(length + 1)
        for (start in section) {
            val origin = rows[start]
            var low = origin.value.request
            var high = low
            var furthestEnd = start
            for (end in start + 1..section.last) {
                val request = rows[end].value.request
                low = minOf(low, request)
                high = maxOf(high, request)
                if (latestFastStarts != null) {
                    if (latestFastStarts[end - section.first] >= start) break
                } else if (high - low > STEP + EPSILON) break
                val availableTravel = RATE * (elapsed(origin, rows[end]) + EPSILON) - STEP
                if (kotlin.math.abs(request - origin.value.request) <= availableTravel) {
                    furthestEnd = end
                }
            }
            intervalEnds[start + 1 - section.first]++
            intervalEnds[furthestEnd + 1 - section.first]--
        }
        var covering = 0
        return BooleanArray(length) { boundary ->
            covering += intervalEnds[boundary]
            covering > 0
        }
    }

    private tailrec fun withoutTail(rows: List<Clocked>): List<Clocked> {
        val crossingTime = STEP / RATE
        val timeFromEdge = rows.map { kotlin.math.abs(elapsed(rows.first(), it)) }
        val pressures = rows.zip(timeFromEdge)
            .takeWhile { (_, seconds) -> seconds <= WINDOW + crossingTime + EPSILON }
            .map { (row, _) -> row.value.request }
        val count = (1 until pressures.size).lastOrNull { split ->
            val boundary = timeFromEdge[split]
            if (boundary > crossingTime + EPSILON) return@lastOrNull false
            val remainingTime = kotlin.math.abs(elapsed(rows[split], rows[pressures.lastIndex]))
            if (remainingTime < crossingTime - EPSILON) return@lastOrNull false

            val inside = pressures.drop(split)
            val outside = pressures.take(split)
            val spread = maxOf(inside.max() - inside.min(), BAROMETER_STEP)
            outside.all { it > inside.max() + spread + EPSILON } ||
                outside.all { it < inside.min() - spread - EPSILON }
        } ?: return rows
        return withoutTail(rows.drop(count))
    }
}
