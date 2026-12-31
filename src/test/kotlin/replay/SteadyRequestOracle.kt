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

            fun rampwardEdges(from: Int, to: Int, direction: Int): Int {
                val candidates = IntProgression.fromClosedRange(from, to - direction, direction)
                return candidates.takeWhile { at ->
                    val outer = at + direction
                    val inner = at - direction
                    val elapsed = direction * (clocks[outer] - clocks[at])
                    val change = pressures[outer] - pressures[at]
                    val sign = kotlin.math.sign(change)
                    val next = pressures.getOrNull(outer + direction) ?: pressures[outer]
                    elapsed > 0.0 && kotlin.math.abs(change) / elapsed > 139.85000001 &&
                        kotlin.math.sign(pressures[at] - pressures[inner]) == sign &&
                        sign * (next - pressures[outer]) >= 0.0
                }.count()
            }
            (left - rampwardEdges(left, window.first, -1) + 1)..(right + rampwardEdges(right, window.last, 1))
        }.toSet()
    }
}
