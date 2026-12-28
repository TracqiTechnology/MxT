package domain.model.range

import data.parser.xdf.AxisDefinition
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

/** A map on the axis being stretched: how its cells are stored, what the file holds, and which side the axis is on. */
data class RangeMapOnAxis(
    val kind: RangeMapKind,
    val z: AxisDefinition,
    val map: Map3d,
    val along: RangeAnchorAxis,
)

/** A proposed row, with the harm it does to each ranked kind of map beside what the plain stretch would do. */
data class RangeProposal(
    val row: List<Double>,
    val isBaseline: Boolean,
    val harm: Map<RangeMapKind, Double>,
    val baselineHarm: Map<RangeMapKind, Double>,
)

/**
 * The breakpoints of a stretched axis.
 *
 * The lower half stays, the old top stays a breakpoint, and the new top is last. Of the other places, at least one
 * goes between the two tops and the rest keep old upper breakpoints: the row is the choice that adds least advance,
 * moves lambda targets least toward lean and changes fuel mass factors least at or below the old top, measured
 * against the plain stretch.
 */
object RangeRow {

    private val RANKED = listOf(RangeMapKind.IGNITION, RangeMapKind.LAMBDA_TARGET, RangeMapKind.FUEL_MASS)

    private const val NO_HARM = 1e-12
    private const val SAME_DISTANCE = 1e-9
    private const val SAME_VALUE = 1e-9

    /** The smallest value [axis] stores at or above [highestLogged]; refused above the axis' maximum, never clamped. */
    fun proposedTop(axis: AxisDefinition, highestLogged: Double, table: String, gateway: BinWriteGateway): Result<Double> =
        runCatching {
            val codec = RangeCodec.of(axis)
            val top = if (axis.isFloat || codec.step == 0.0) highestLogged else {
                val exact = codec.counts(highestLogged)
                val count = if (codec.step > 0) ceil(exact - SAME_VALUE) else floor(exact + SAME_VALUE)
                codec.decode(count.toLong())
            }
            requireStorable(axis, top, table, gateway)
            top
        }

    /**
     * The plain stretch with the old top kept: the lower half as it is, the upper half scaled from the last kept
     * breakpoint to [newTop], then the breakpoint nearest the old top moved onto it.
     */
    fun baseline(old: List<Double>, newTop: Double, axis: AxisDefinition, table: String): Result<List<Double>> =
        runCatching {
            requireStretchable(old, newTop, table)
            val codec = RangeCodec.of(axis)
            val n = old.size
            val kept = n / 2
            val anchor = old[kept - 1]
            val oldTop = old.last()
            val scale = (newTop - anchor) / (oldTop - anchor)
            val row = old.toMutableList()
            for (i in kept until n) row[i] = codec.nearest(anchor + (old[i] - anchor) * scale)
            row[n - 1] = newTop
            val nearestTop = (kept until n - 1).minBy { abs(row[it] - oldTop) }
            row[nearestTop] = oldTop
            require(rises(row)) { "Refusing to write '$table': the stretched axis does not rise" }
            row.toList()
        }

    /** Every row that keeps the lower half and the old top and ends on [newTop]; rows that do not rise are left out. */
    fun candidates(old: List<Double>, newTop: Double, axis: AxisDefinition): List<List<Double>> {
        val n = old.size
        val lower = n / 2
        val upper = n - lower
        if (upper < 3) return emptyList()
        val codec = RangeCodec.of(axis)
        val oldTop = old.last()
        val below = old.subList(lower, n - 1)
        val rows = mutableListOf<List<Double>>()
        for (between in 1..upper - 2) {
            val added = (1..between).map { codec.nearest(oldTop + it * (newTop - oldTop) / (between + 1)) }
            for (kept in subsets(below, upper - 2 - between)) {
                val row = old.subList(0, lower) + kept + oldTop + added + newTop
                if (rises(row)) rows += row
            }
        }
        return rows
    }

    /**
     * The row to propose: the candidate with the lowest share of the plain stretch's harm, or the plain stretch when
     * no map ranks rows or every candidate does more harm than it.
     */
    fun propose(
        old: List<Double>,
        newTop: Double,
        axis: AxisDefinition,
        table: String,
        maps: List<RangeMapOnAxis>,
    ): Result<RangeProposal> = runCatching {
        requireStretchable(old, newTop, table)
        val plain = baseline(old, newTop, axis, table).getOrThrow()
        val ranked = maps.filter { it.kind in RANKED }
        val plainHarm = harm(ranked, plain).orEmpty()
        val fallback = RangeProposal(plain, isBaseline = true, harm = plainHarm, baselineHarm = plainHarm)
        if (ranked.isEmpty()) return@runCatching fallback

        var best: List<Double>? = null
        var bestHarm = plainHarm
        var bestScore = Double.POSITIVE_INFINITY
        var bestDistance = Double.POSITIVE_INFINITY
        for (row in candidates(old, newTop, axis)) {
            // Harm only grows from map to map, so a row that is already worse than the best one needs no further maps.
            val harm = harm(ranked, row) { soFar -> score(soFar, plainHarm).let { it != null && !(it > bestScore + NO_HARM) } }
                ?: continue
            val score = score(harm, plainHarm) ?: continue
            val distance = row.indices.sumOf { abs(row[it] - plain[it]) }
            val better = when {
                score < bestScore - NO_HARM -> true
                score > bestScore + NO_HARM -> false
                distance < bestDistance - SAME_DISTANCE -> true
                distance > bestDistance + SAME_DISTANCE -> false
                else -> isLower(row, best ?: row)
            }
            if (better) {
                best = row
                bestHarm = harm
                bestScore = score
                bestDistance = distance
            }
        }
        val chosen = best
        if (chosen == null || bestScore > 1.0 + NO_HARM) fallback
        else RangeProposal(chosen, isBaseline = false, harm = bestHarm, baselineHarm = plainHarm)
    }

    /** [row] as the axis stores it, or why it cannot replace [old]. */
    fun validate(
        axis: AxisDefinition,
        old: List<Double>,
        row: List<Double>,
        table: String,
        gateway: BinWriteGateway,
    ): Result<List<Double>> = runCatching {
        require(row.size == old.size) { "Refusing to write '$table': the axis has ${old.size} breakpoints" }
        require(row.all { it.isFinite() }) { "Refusing to write '$table': every breakpoint needs a number" }
        val codec = RangeCodec.of(axis)
        val stored = row.map { value ->
            requireStorable(axis, value, table, gateway)
            codec.nearest(value)
        }
        require(rises(stored)) { "Refusing to write '$table': the breakpoints do not rise" }
        require(stored.last() >= old.last() - SAME_VALUE) {
            "Refusing to write '$table': the new top is below the top in the file"
        }
        stored
    }

    /** [value] itself, or why [axis] cannot store it. */
    fun storable(axis: AxisDefinition, value: Double, table: String, gateway: BinWriteGateway): Result<Double> =
        runCatching { value.also { requireStorable(axis, it, table, gateway) } }

    /** True when each value is above the one before it. */
    fun rises(row: List<Double>): Boolean = (1 until row.size).all { row[it] > row[it - 1] }

    private fun requireStorable(axis: AxisDefinition, value: Double, table: String, gateway: BinWriteGateway) {
        val range = gateway.encodableRange(axis) ?: return
        require(value >= range.start - SAME_VALUE && value <= range.endInclusive + SAME_VALUE) {
            "Refusing to write '$table': the axis cannot store ${RangeText.number(value)}, its range is " +
                "${RangeText.number(range.start)} to ${RangeText.number(range.endInclusive)}"
        }
    }

    private fun requireStretchable(old: List<Double>, newTop: Double, table: String) {
        require(old.size >= 3) { "Refusing to write '$table': an axis of ${old.size} breakpoints has no place for the old top" }
        require(rises(old)) { "Refusing to write '$table': the axis in this BIN does not rise" }
        require(newTop > old.last()) { "Refusing to write '$table': the new top is not above the top in the file" }
    }

    /** The largest share of the plain stretch's harm over the kinds, or null when a kind it spares is harmed. */
    private fun score(harm: Map<RangeMapKind, Double>, plain: Map<RangeMapKind, Double>): Double? {
        var score = 0.0
        for ((kind, value) in harm) {
            val reference = plain.getValue(kind)
            if (reference <= NO_HARM) {
                if (value > NO_HARM) return null
            } else {
                score = max(score, value / reference)
            }
        }
        return score
    }

    /** The worst change per kind of map, or null as soon as [goOn] turns down what the maps so far add up to. */
    private fun harm(
        maps: List<RangeMapOnAxis>,
        row: List<Double>,
        goOn: (Map<RangeMapKind, Double>) -> Boolean = { true },
    ): Map<RangeMapKind, Double>? {
        val worst = LinkedHashMap<RangeMapKind, Double>()
        val axis = row.toTypedArray()
        for (entry in maps) {
            val onX = entry.along == RangeAnchorAxis.X
            val resampled = RangeResample.onto(entry.z, entry.map, axis.takeIf { onX }, axis.takeUnless { onX })
            var harm = worst[entry.kind] ?: 0.0
            RangeResample.forEachChange(entry.map, resampled, movedX = onX, movedY = !onX) { delta, _, _ ->
                // More advance and a leaner target harm; a fuel mass factor is wrong either way.
                harm = max(harm, if (entry.kind == RangeMapKind.FUEL_MASS) abs(delta) else delta)
            }
            worst[entry.kind] = harm
            if (!goOn(worst)) return null
        }
        return worst
    }

    private fun isLower(row: List<Double>, other: List<Double>): Boolean {
        val first = row.indices.firstOrNull { abs(row[it] - other[it]) > SAME_DISTANCE } ?: return false
        return row[first] < other[first]
    }

    private fun subsets(values: List<Double>, size: Int): List<List<Double>> = when {
        size == 0 -> listOf(emptyList())
        size > values.size -> emptyList()
        else -> subsets(values.drop(1), size - 1).map { listOf(values.first()) + it } + subsets(values.drop(1), size)
    }
}
