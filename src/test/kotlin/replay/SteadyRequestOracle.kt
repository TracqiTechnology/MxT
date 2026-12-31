package replay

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
                addAll(run.filter { it.value.time == null }.map { it.index })
                val timed = run.filter { it.value.time != null }
                if (timed.isEmpty()) continue
                val context = if (timed.size == 1) {
                    val hit = timed.single()
                    val clocked = pull.filter { it.value.time != null }
                    val at = clocked.indexOf(hit)
                    clocked.subList(maxOf(at - 1, 0), minOf(at + 2, clocked.size))
                } else timed
                val span = context.maxOf { it.value.request } - context.minOf { it.value.request }
                val seconds = context.last().value.time!! - context.first().value.time!!
                // One coarse plsol step plus ambient variation, or the fastest short hold in the public logs.
                if (seconds <= 0.0 || span <= 21.250000001 || span / seconds <= 139.85000001) {
                    addAll(timed.map { it.index })
                }
            }
        }
    }
}
