package domain.model.optimizer

import domain.math.Index
import domain.math.map.Map3d
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Puts the duties the logs need into KFLDRL, as the ECU reads it: between four cells around a row's engine speed
 * and controller duty. See [OptimizerMapSuggesters.suggestKfldrlFeedForwardDelta] for the rules.
 */
internal object FeedForwardKfldrlSolver {

    /** A full-throttle row: where it reads KFLDRL, the duty it needs there, and whether it held its request. */
    data class Sample(val rpm: Double, val duty: Double, val need: Double, val onTarget: Boolean)

    class Result(val values: Array<Array<Double>>, val sampleCounts: Array<IntArray>, val refusal: String?, val note: String?)

    private const val MAX_DUTY = 100.0

    /** How far a cell reading may miss the duty the logs need and still count as met, in %. */
    private const val MET = 0.5

    /** How far, in %, a cell is taken to lie from the file's value before its rows say so. */
    private const val PRIOR = 5.0

    /** A row off its request only gives a direction: beside rows that held theirs it counts this much of one. */
    private const val STEPPED_WEIGHT = 0.1

    /** How far, in %, a cell may move from the file's value on less than one row in all, none of them on its request. */
    private const val THIN_STEP = 15.0

    private const val SWEEPS = 20_000
    private const val SETTLED = 1e-8

    /** One reading of the table: the weight of each cell it lies between, the duty it should give and how much it counts. */
    private class Reading(val weights: Map<Pair<Int, Int>, Double>, val need: Double, val weight: Double)

    private class Placed(val sample: Sample, val interval: Pair<Int, Int>, val weights: Map<Pair<Int, Int>, Double>)

    /** The rows that read between the same four cells: their mean reading and what they ask of it. */
    private class Interval(val rows: List<Placed>) {
        val weights: Map<Pair<Int, Int>, Double> = rows.flatMap { it.weights.entries }.groupBy({ it.key }, { it.value })
            .mapValues { (_, shares) -> shares.sum() / rows.size }
        val need = rows.sumOf { it.sample.need } / rows.size
        /** How far the rows' own demands lie from their mean. */
        val scatter = sqrt(rows.sumOf { (it.sample.need - need).let { e -> e * e } } / rows.size)
        /** The engine-speed breakpoint these rows read most. */
        val row = weights.entries.groupBy({ it.key.first }, { it.value }).maxBy { it.value.sum() }.key
    }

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
        fun file() = Array(rpmAxis.size) { r -> Array(dutyAxis.size) { c -> stock[r][c] } }
        val counts = Array(rpmAxis.size) { IntArray(dutyAxis.size) }

        // Equal breakpoints are one value: every column stands for the first of its run.
        val column = IntArray(dutyAxis.size) { Index.equalBreakpoints(dutyAxis, it).first }
        // The wastegate spring: 0 % controller duty that gives 0 % stays.
        fun anchored(r: Int, c: Int) = dutyAxis[c] <= 0.5 && stock[r][c] <= 0.5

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
            if (weights.keys.all { anchored(it.first, it.second) }) null else Placed(sample, r to c, weights)
        }
        if (placed.isEmpty()) return Result(file(), counts, null, null)

        // Between the same four cells the rows on their request say what held the boost; the others only where there are none.
        val (proven, stepped) = placed.groupBy { it.interval }.values
            .map { rows -> Interval(rows.filter { it.sample.onTarget }.ifEmpty { rows }) }
            .partition { it.rows.first().sample.onTarget }

        /** What the interval reads with every movable cell at [duty]. */
        fun Interval.readAt(duty: Double) = weights.entries.sumOf { (cell, weight) ->
            weight * if (anchored(cell.first, cell.second)) stock[cell.first][cell.second] else duty
        }
        fun Interval.movable() = weights.entries.sumOf { (cell, weight) -> if (anchored(cell.first, cell.second)) 0.0 else weight }

        // A step the table cannot hold says nothing about what would: its cells are left to the other rows.
        val (reachable, unreachable) = stepped.partition { it.need <= it.readAt(MAX_DUTY) + MET && it.need >= it.readAt(0.0) - MET }

        fun count(intervals: List<Interval>) {
            for (interval in intervals) for (row in interval.rows) for (cell in row.weights.keys) {
                if (!anchored(cell.first, cell.second)) counts[cell.first][cell.second]++
            }
            for (r in rpmAxis.indices) for (c in dutyAxis.indices) counts[r][c] = counts[r][column[c]]
        }

        // Rows that held their request and read more than 100 % duty cannot be stored.
        val tooHigh = sortedMapOf<Int, MutableMap<Int, Double>>()
        for (interval in proven) {
            if (interval.need <= interval.readAt(MAX_DUTY) + MET) continue
            val duty = (interval.need - interval.readAt(0.0)) / interval.movable()
            for (cell in interval.weights.keys) {
                if (anchored(cell.first, cell.second)) continue
                tooHigh.getOrPut(cell.first) { sortedMapOf() }.merge(cell.second, duty, ::maxOf)
            }
        }
        if (tooHigh.isNotEmpty()) {
            count(proven + reachable)
            val refusal = "No feed-forward KFLDRL: the logs need more than 100 % duty at " +
                tooHigh.entries.joinToString("; ") { (r, cells) ->
                    "${rpmAxis[r].toInt()} rpm (" + cells.entries.joinToString {
                        String.format(Locale.ROOT, "%.0f %% duty needs %.1f %%", dutyAxis[it.key], it.value)
                    } + ")"
                } + "."
            return Result(file(), counts, refusal, null)
        }

        val used = proven + reachable
        count(used)
        val values = file()
        val notes = mutableListOf<String>()
        fun speeds(intervals: List<Interval>) =
            intervals.map { it.row }.distinct().sorted().joinToString { "${rpmAxis[it].toInt()} rpm" }

        if (used.isNotEmpty()) {
            val steppedWeight = if (proven.isEmpty()) 1.0 else STEPPED_WEIGHT
            val readings = used.flatMap { interval ->
                val weight = if (interval.rows.first().sample.onTarget) 1.0 else steppedWeight
                interval.rows.map { Reading(it.weights, it.sample.need, weight) }
            }
            val rows = readings.flatMap { reading -> reading.weights.keys.map { it.first } }.toSortedSet().toList()
            fun fit(hold: Double, bounded: Boolean) = descend(readings, rows, stock, column, ::anchored, hold, bounded)

            // How far the rows scatter: what no table at all explains, falling and past 100 % where it likes. Where
            // rows of two places only disagree with the order of duties, that is not scatter.
            val loose = fit(0.0, bounded = false)
            val judged = proven.ifEmpty { reachable }.flatMap { it.rows }
            val cells = judged.flatMap { it.weights.keys }.filterNot { anchored(it.first, it.second) }.toSet().size
            val positions = judged.map { (it.sample.rpm * 10).roundToLong() to (it.sample.duty * 100).roundToLong() }.toSet().size
            val free = judged.size - minOf(cells, positions)
            val variance = if (free <= 0) 0.0 else judged.sumOf { row ->
                val miss = row.weights.entries.sumOf { (cell, weight) -> weight * loose.getValue(cell) } - row.sample.need
                miss * miss
            } / free
            // The scatter against what a cell is taken to be off: the number of rows the file's value weighs.
            val hold = variance / (PRIOR * PRIOR)
            val z = fit(if (hold > 1e-6) hold else 0.0, bounded = true).toMutableMap()
            val heldCells = proven.flatMap { it.weights.keys }.toSet()
            val rowsRead = used.flatMap { it.rows }.flatMap { it.weights.entries }.groupingBy { it.key }.fold(0.0) { sum, share -> sum + share.value }
            for (r in rows) {
                val cols = column.distinct()
                val kept = keepThinCells(
                    fitted = cols.map { z.getValue(r to it) }, file = cols.map { stock[r][it] },
                    rowsRead = cols.map { if (r to it in heldCells || anchored(r, it)) Double.MAX_VALUE else rowsRead[r to it] ?: 0.0 }
                )
                cols.forEachIndexed { i, c -> z[r to c] = kept[i] }
            }

            for (r in rows) for (c in dutyAxis.indices) z[r to column[c]]?.let { values[r][c] = it }

            val missed = proven.filter { interval ->
                abs(interval.weights.entries.sumOf { (cell, weight) -> weight * z.getValue(cell) } - interval.need) >
                    maxOf(MET, interval.scatter)
            }
            if (missed.isNotEmpty()) notes += "KFLDRL misses the logged duty by more than the logs scatter at ${speeds(missed)}."
        }
        if (unreachable.isNotEmpty()) {
            notes += "KFLDRL cells kept where the step towards the request cannot be stored: ${speeds(unreachable)}."
        }
        return Result(values, counts, null, notes.joinToString(" ").ifEmpty { null })
    }

    /**
     * One speed's duties, with the cells that less than one row reads within [THIN_STEP] of the [file]'s: rows off their
     * request only give a direction. Where that takes a cell back, the cells no row reads go back to the file's too.
     * The order of duties goes before both.
     */
    private fun keepThinCells(fitted: List<Double>, file: List<Double>, rowsRead: List<Double>): List<Double> {
        fun thin(i: Int) = rowsRead[i] > 0.0 && rowsRead[i] < 1.0
        if (fitted.indices.none { thin(it) && abs(fitted[it] - file[it]) > THIN_STEP }) return fitted
        var floor = 0.0
        return fitted.indices.map { i ->
            if (rowsRead[i] < 1.0) {
                val ceiling = (i + 1..fitted.lastIndex).firstOrNull { rowsRead[it] >= 1.0 }?.let(fitted::get) ?: MAX_DUTY
                val near = if (thin(i)) fitted[i].coerceIn(file[i] - THIN_STEP, file[i] + THIN_STEP) else file[i]
                floor = near.coerceIn(floor, maxOf(floor, ceiling))
            } else floor = fitted[i]
            floor
        }
    }

    /**
     * Least squares over [readings] by projected gradient, from the file's values: what no reading says anything
     * about stays where it starts, and a cell a reading touches is held to the file's value with the weight of
     * [hold] rows. Where [bounded], each row of [rows] is held non-decreasing, between its anchor and 100 %.
     */
    private fun descend(
        readings: List<Reading>,
        rows: List<Int>,
        stock: Array<Array<Double>>,
        column: IntArray,
        anchored: (Int, Int) -> Boolean,
        hold: Double,
        bounded: Boolean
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
                g[i] += reading.weight * w * reading.need
                for ((j, v) in weights) h[i].merge(j, reading.weight * w * v, Double::plus)
            }
        }
        // A cell no reading touches is not held: it follows its neighbours where the duty may not fall.
        for (i in cells.indices) if (hold > 0.0 && h[i].isNotEmpty()) {
            g[i] += hold * z[i]
            h[i].merge(i, hold, Double::plus)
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
            if (bounded) for ((movable, floor) in spans) pool(values, width, movable, floor, MAX_DUTY, means, weights, sizes)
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
