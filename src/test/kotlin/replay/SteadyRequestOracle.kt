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
                val cuts = crossingEdges(timed)
                if (cuts.isEmpty()) {
                    if (holds(context)) addAll(timed.map { it.index })
                } else {
                    for ((start, end) in (listOf(0) + cuts.sorted() + timed.size).zipWithNext()) {
                        val piece = timed.subList(start, end)
                        if (piece.size >= 2 && holds(piece)) addAll(piece.map { it.index })
                    }
                }
            }
        }
    }

    private fun holds(rows: List<Clocked>): Boolean {
        val span = rows.maxOf { it.value.request } - rows.minOf { it.value.request }
        val seconds = rows.last().value.time!! - rows.first().value.time!!
        return seconds <= 0.0 || span <= 21.250000001 || span / seconds <= 139.85000001
    }

    private fun crossingEdges(rows: List<Clocked>): Set<Int> {
        // Even the shortest local window allows nearly 42 hPa. Most holds need no window search.
        val pressures = rows.map { it.value.request }
        if (pressures.max() - pressures.min() < 41.95) return emptySet()
        val clocks = rows.map { it.value.time!! }
        val firstEnds = buildList {
            for (start in clocks.indices) {
                var bounds = pressures[start]..pressures[start]
                for (end in start + 1 until clocks.size) {
                    val value = pressures[end]
                    bounds = minOf(bounds.start, value)..maxOf(bounds.endInclusive, value)
                    val elapsed = clocks[end] - clocks[start]
                    if (elapsed >= 0.299999999 && (bounds.endInclusive - bounds.start) / elapsed > 139.85000001) {
                        add(start..end)
                        break
                    }
                }
            }
        }
        // Remove windows containing another witness. Allow one count of noise at either side.
        var earliestEnd = rows.size
        val minimal = firstEnds.asReversed().filter {
            (it.last < earliestEnd).also { selected -> if (selected) earliestEnd = it.last }
        }
        return minimal.flatMap { window ->
            fun span(from: Int, to: Int): Double {
                val values = pressures.subList(from, to + 1)
                return values.max() - values.min()
            }
            var left = window.last { span(window.first, it) <= 21.250000001 }
            var right = window.first { span(it, window.last) <= 21.250000001 }
            if (right <= left) {
                right = (window.first + 1..window.last).maxBy { span(it - 1, it) }
                left = right - 1
            }

            fun movingPrefix(ordered: List<Int>): Int {
                // Read outward from inside the crossing. A chord across two successive
                // steps can establish motion even when the outer step alone is slow.
                val rates = ordered.zipWithNext { a, b ->
                    (pressures[b] - pressures[a]) / kotlin.math.abs(clocks[b] - clocks[a])
                }
                val direction = kotlin.math.sign(pressures[ordered[1]] - pressures[ordered[0]])
                val speeds = rates.map { it * direction }
                val limit = 139.85000001
                return (1 until ordered.lastIndex).takeWhile { edge ->
                    if (speeds[edge] <= 0.0 || !speeds[edge].isFinite()) return@takeWhile false
                    val from = ordered[edge]
                    val to = ordered[edge + 1]
                    val outside = to + (to - from)
                    if (outside in pressures.indices && direction * (pressures[outside] - pressures[from]) <= 0.0) {
                        return@takeWhile false
                    }
                    if (speeds[edge] > limit) return@takeWhile true
                    val outwardSpeed = if (outside in pressures.indices) {
                        direction * (pressures[outside] - pressures[to]) / kotlin.math.abs(clocks[outside] - clocks[to])
                    } else 0.0
                    val inside = ordered[edge - 1]
                    val chord = direction * (pressures[to] - pressures[inside]) / kotlin.math.abs(clocks[to] - clocks[inside])
                    chord > limit && !(outwardSpeed > 0.0 && outwardSpeed <= limit)
                }.count()
            }
            val leftCut = left - movingPrefix((left + 1 downTo window.first).toList())
            val rightCut = right + movingPrefix((right - 1..window.last).toList())
            (leftCut + 1)..rightCut
        }.toSet()
    }
}
