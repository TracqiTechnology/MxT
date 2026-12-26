package domain.model.optimizer

import domain.math.Index
import domain.math.map.Map3d
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Puts the duties the logs need into KFLDRL, as the ECU reads it: between four cells around a row's engine speed
 * and controller duty. See [OptimizerMapSuggesters.suggestKfldrlFeedForwardDelta] for the rules.
 */
internal object FeedForwardKfldrlSolver {

    /** A full-throttle row: where it reads KFLDRL, the duty it needs there, and whether it held its request. */
    data class Sample(val rpm: Double, val duty: Double, val need: Double, val onTarget: Boolean)

    class Result(val values: Array<Array<Double>>, val sampleCounts: Array<IntArray>, val refusal: String?)

    private const val MAX_DUTY = 100.0

    /** How far a cell reading may miss the duty a position needs and still count as met, in %. */
    private const val MET = 0.5

    private const val SWEEPS = 20_000
    private const val SETTLED = 1e-8

    /** One reading of the table: the weight of each cell it lies between, and the duty it should give. */
    private class Reading(val weights: Map<Pair<Int, Int>, Double>, val need: Double)

    /** Breakpoints [low] and [low] + 1 around [value], and the share of the upper one; the ends hold their value. */
    private fun bracket(axis: Array<Double>, value: Double): Pair<Int, Double> {
        if (axis.size == 1 || value <= axis.first()) return 0 to 0.0
        if (value >= axis.last()) return axis.lastIndex to 0.0
        val high = axis.indexOfFirst { it > value }
        val low = high - 1
        return low to (value - axis[low]) / (axis[high] - axis[low])
    }

    fun solve(kfldrl: Map3d, samples: List<Sample>): Result {
        val rpmAxis = kfldrl.yAxis
        val dutyAxis = kfldrl.xAxis
        val stock = kfldrl.zAxis
        val values = Array(rpmAxis.size) { r -> Array(dutyAxis.size) { c -> stock[r][c] } }
        val counts = Array(rpmAxis.size) { IntArray(dutyAxis.size) }

        // Equal breakpoints are one value: every column stands for the first of its run.
        val column = IntArray(dutyAxis.size) { Index.equalBreakpoints(dutyAxis, it).first }
        // The wastegate spring: 0 % controller duty that gives 0 % stays.
        fun anchored(r: Int, c: Int) = dutyAxis[c] <= 0.5 && stock[r][c] <= 0.5

        class Placed(val sample: Sample, val row: Int, val col: Int, val weights: Map<Pair<Int, Int>, Double>)

        val placed = samples.mapNotNull { sample ->
            val (r, rt) = bracket(rpmAxis, sample.rpm)
            val (c, ct) = bracket(dutyAxis, sample.duty)
            val weights = mutableMapOf<Pair<Int, Int>, Double>()
            for ((row, rowShare) in listOf(r to 1.0 - rt, r + 1 to rt)) {
                for ((col, colShare) in listOf(c to 1.0 - ct, c + 1 to ct)) {
                    val share = rowShare * colShare
                    if (share > 1e-9) weights.merge(row to column[col], share, Double::plus)
                }
            }
            // A row that reads the anchor alone says nothing about any other cell.
            if (weights.keys.all { anchored(it.first, it.second) }) null else Placed(sample, r, c, weights)
        }
        if (placed.isEmpty()) return Result(values, counts, null)

        // In each interval the rows on target say what held the boost; the others only where there are none.
        val intervals = placed.groupBy { it.row to it.col }.mapValues { (_, rows) ->
            rows.filter { it.sample.onTarget }.ifEmpty { rows }
        }
        val used = intervals.values.flatten()

        for (p in used) for (cell in p.weights.keys) {
            if (!anchored(cell.first, cell.second)) counts[cell.first][cell.second]++
        }
        for (r in rpmAxis.indices) for (c in dutyAxis.indices) counts[r][c] = counts[r][column[c]]

        fun mean(rows: List<Placed>) = Reading(
            rows.flatMap { it.weights.entries }.groupBy({ it.key }, { it.value })
                .mapValues { (_, shares) -> shares.sum() / rows.size },
            rows.sumOf { it.sample.need } / rows.size
        )

        val positions = used.groupBy { (it.sample.rpm * 10).roundToLong() to (it.sample.duty * 100).roundToLong() }
            .values.map(::mean)
        val rows = used.flatMap { p -> p.weights.keys.map { it.first } }.toSortedSet().toList()

        fun fit(readings: List<Reading>, ceiling: Double) =
            descend(readings, rows, stock, column, ::anchored, ceiling)

        fun worst(readings: List<Reading>, z: Map<Pair<Int, Int>, Double>) =
            readings.maxOf { abs(read(it, z) - it.need) }

        var readings = positions
        var z = fit(readings, MAX_DUTY)
        if (worst(readings, z) > MET) {
            readings = intervals.values.map(::mean)
            z = fit(readings, MAX_DUTY)
        }

        var refusal: String? = null
        if (worst(readings, z) > MET) {
            // Would more than 100 % have met them? Then the logs' duty cannot be stored.
            val open = fit(readings, Double.POSITIVE_INFINITY)
            fun error(of: Map<Pair<Int, Int>, Double>) = readings.sumOf { (read(it, of) - it.need).let { e -> e * e } }
            val over = open.filterValues { it > MAX_DUTY + 0.05 }
            if (over.isNotEmpty() && error(z) > error(open) + 1e-6) {
                refusal = "No feed-forward KFLDRL: the logs need more than 100 % duty at " +
                    over.entries.sortedWith(compareBy({ it.key.first }, { it.key.second }))
                        .groupBy { it.key.first }
                        .entries.joinToString("; ") { (r, cells) ->
                            "${rpmAxis[r].toInt()} rpm (" + cells.joinToString {
                                String.format(Locale.ROOT, "%.0f %% duty needs %.1f %%", dutyAxis[it.key.second], it.value)
                            } + ")"
                        } + "."
            }
        }
        if (refusal != null) return Result(Array(rpmAxis.size) { r -> Array(dutyAxis.size) { c -> stock[r][c] } }, counts, refusal)

        for (r in rows) for (c in dutyAxis.indices) z[r to column[c]]?.let { values[r][c] = it }
        return Result(values, counts, null)
    }

    private fun read(reading: Reading, z: Map<Pair<Int, Int>, Double>): Double =
        reading.weights.entries.sumOf { (cell, weight) -> weight * z.getValue(cell) }

    /**
     * Least squares over [readings] by projected gradient, from the file's values: what no reading says anything
     * about stays where it starts. Each row of [rows] is held non-decreasing, between its anchor and [ceiling].
     */
    private fun descend(
        readings: List<Reading>,
        rows: List<Int>,
        stock: Array<Array<Double>>,
        column: IntArray,
        anchored: (Int, Int) -> Boolean,
        ceiling: Double
    ): Map<Pair<Int, Int>, Double> {
        val cells = rows.flatMap { r -> column.distinct().map { r to it } }
        val index = cells.withIndex().associate { it.value to it.index }
        val width = IntArray(cells.size) { i -> column.count { it == cells[i].second } }
        val free = BooleanArray(cells.size) { !anchored(cells[it].first, cells[it].second) }
        val z = DoubleArray(cells.size) { stock[cells[it].first][cells[it].second] }

        // The normal equations H z = g: a sweep then costs the same for twenty rows of logs as for twenty thousand.
        val h = Array(cells.size) { mutableMapOf<Int, Double>() }
        val g = DoubleArray(cells.size)
        for (reading in readings) {
            val weights = reading.weights.entries.map { index.getValue(it.key) to it.value }
            for ((i, w) in weights) {
                g[i] += w * reading.need
                for ((j, v) in weights) h[i].merge(j, w * v, Double::plus)
            }
        }
        val neighbours = Array(cells.size) { h[it].keys.toIntArray() }
        val products = Array(cells.size) { i -> DoubleArray(neighbours[i].size) { k -> h[i].getValue(neighbours[i][k]) } }
        // The gradient changes no faster than this (no product is negative).
        val bound = products.maxOf { it.sum() }

        // Each speed's movable cells, above its anchor.
        val perRow = column.distinct().size
        val spans = rows.indices.map { r ->
            val span = r * perRow until (r + 1) * perRow
            span.filter { free[it] }.toIntArray() to (span.filterNot { free[it] }.maxOfOrNull { z[it] } ?: 0.0)
        }
        val means = DoubleArray(perRow)
        val weights = IntArray(perRow)
        val sizes = IntArray(perRow)

        fun project(values: DoubleArray) {
            for ((movable, floor) in spans) pool(values, width, movable, floor, ceiling, means, weights, sizes)
        }

        project(z)
        val next = DoubleArray(cells.size)
        repeat(SWEEPS) {
            for (i in cells.indices) {
                var gradient = -g[i]
                for (k in neighbours[i].indices) gradient += products[i][k] * z[neighbours[i][k]]
                next[i] = if (free[i]) z[i] - gradient / bound else z[i]
            }
            project(next)
            var moved = 0.0
            for (i in cells.indices) {
                moved = maxOf(moved, abs(next[i] - z[i]))
                z[i] = next[i]
            }
            if (moved < SETTLED) return cells.indices.associate { i -> cells[i] to z[i] }
        }
        return cells.indices.associate { i -> cells[i] to z[i] }
    }

    /** The closest non-decreasing values within [floor] and [ceiling] (pool adjacent violators). */
    private fun pool(
        values: DoubleArray,
        width: IntArray,
        at: IntArray,
        floor: Double,
        ceiling: Double,
        means: DoubleArray,
        weights: IntArray,
        sizes: IntArray
    ) {
        var blocks = 0
        for (i in at) {
            var mean = values[i]
            var weight = width[i]
            var size = 1
            while (blocks > 0 && means[blocks - 1] > mean) {
                blocks--
                mean = (mean * weight + means[blocks] * weights[blocks]) / (weight + weights[blocks])
                weight += weights[blocks]
                size += sizes[blocks]
            }
            means[blocks] = mean
            weights[blocks] = weight
            sizes[blocks] = size
            blocks++
        }
        var k = 0
        for (block in 0 until blocks) repeat(sizes[block]) {
            values[at[k++]] = means[block].coerceIn(floor, ceiling)
        }
    }
}
