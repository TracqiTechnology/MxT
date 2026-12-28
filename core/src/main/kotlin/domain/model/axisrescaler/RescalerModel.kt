package domain.model.axisrescaler

import data.parser.xdf.TableDefinition
import domain.math.AxisRescaler
import domain.math.EdgeMode
import domain.math.ResamplingMethod
import domain.math.map.Map3d

/** The most breakpoints an axis of the Axis Rescaler can have. */
const val RESCALER_MAX_SIZE = 50

/** The size of the empty map the Axis Rescaler opens on. */
const val RESCALER_EMPTY_SIZE = 8

enum class RescalerAxis { X, Y }

/** What the map is past its old axis: its last value held, or its slope followed. */
enum class PastAxis { HOLD, SLOPE }

/** The map the Axis Rescaler works from. Only a map of the car is not typed over. */
sealed interface RescalerSource {
    val map: Map3d

    /** The cells entered by hand, as row and column. */
    val typed: Set<Pair<Int, Int>> get() = emptySet()

    data class Typed(override val map: Map3d, override val typed: Set<Pair<Int, Int>> = emptySet()) : RescalerSource

    data class Pasted(override val map: Map3d, override val typed: Set<Pair<Int, Int>> = emptySet()) : RescalerSource

    data class FromCar(val definition: TableDefinition, override val map: Map3d) : RescalerSource

    companion object {
        fun empty(): RescalerSource {
            val axis = Array(RESCALER_EMPTY_SIZE) { it + 1.0 }
            return Typed(Map3d(axis, axis, Array(RESCALER_EMPTY_SIZE) { Array(RESCALER_EMPTY_SIZE) { 0.0 } }))
        }
    }
}

/**
 * One new axis. It is the source's until breakpoints are given ([values]). A typed [count] spreads that many evenly
 * between the ends of those, also the count they already have; the ends are kept, so a size typed digit by digit does
 * not lose them.
 */
data class NewAxis(val values: List<Double>? = null, val count: Int? = null) {
    fun on(source: Array<Double>): List<Double> {
        val axis = values ?: source.toList()
        return if (axis.isEmpty() || count == null) axis else evenly(axis.first(), axis.last(), count)
    }
}

/** [count] breakpoints from [first] to [last], both ends exact. Ends that do not rise count up from [first] by one. */
fun evenly(first: Double, last: Double, count: Int): List<Double> {
    if (count <= 1) return listOf(first)
    if (!(last > first)) return List(count) { first + it }
    return List(count) { if (it == count - 1) last else first + it * (last - first) / (count - 1) }
}

/** The whole state of the Axis Rescaler. The result is worked out from it and is held nowhere else. */
data class Rescaler(
    val source: RescalerSource = RescalerSource.empty(),
    val newX: NewAxis = NewAxis(),
    val newY: NewAxis = NewAxis(),
    val method: ResamplingMethod = ResamplingMethod.BILINEAR,
    val past: PastAxis = PastAxis.HOLD,
    /** A followed slope stays between the source's lowest and highest value. */
    val cap: Boolean = true,
) {
    val xAxis: List<Double> get() = newX.on(source.map.xAxis)
    val yAxis: List<Double> get() = newY.on(source.map.yAxis)

    val edgeMode: EdgeMode
        get() = when {
            past == PastAxis.HOLD -> EdgeMode.CLAMP
            cap -> EdgeMode.LINEAR_BOUNDED
            else -> EdgeMode.LINEAR_UNBOUNDED
        }

    /** The source on the new axes. A failure's message says why there is none. */
    fun result(): Result<AxisRescaler.RescaleResult> = runCatching {
        val map = source.map
        // A map of one axis has a single row or column and no breakpoint for it.
        val noX = map.xAxis.isEmpty()
        val noY = map.yAxis.isEmpty()
        val single = arrayOf(0.0)
        val result = AxisRescaler.rescaleMap(
            original = Map3d(if (noX) single else map.xAxis, if (noY) single else map.yAxis, map.zAxis),
            newXAxis = if (noX) single else xAxis.toTypedArray(),
            newYAxis = if (noY) single else yAxis.toTypedArray(),
            method = method,
            edgeMode = edgeMode,
        )
        if (!noX && !noY) result else result.copy(
            rescaledMap = Map3d(
                if (noX) emptyArray() else result.rescaledMap.xAxis,
                if (noY) emptyArray() else result.rescaledMap.yAxis,
                result.rescaledMap.zAxis,
            )
        )
    }

    /** A new source: the new axes start as its axes. */
    fun withSource(source: RescalerSource): Rescaler = copy(source = source, newX = NewAxis(), newY = NewAxis())

    /** The source as typed over. A map of the car is not; another size starts the new axes over. */
    fun withSourceMap(map: Map3d): Rescaler {
        val typed = typedAfter(map)
        val edited = when (source) {
            is RescalerSource.FromCar -> return this
            is RescalerSource.Typed -> RescalerSource.Typed(map, typed)
            is RescalerSource.Pasted -> RescalerSource.Pasted(map, typed)
        }
        val resized = map.xAxis.size != source.map.xAxis.size || map.yAxis.size != source.map.yAxis.size
        return if (resized) withSource(edited) else copy(source = edited)
    }

    fun isTyped(row: Int, column: Int): Boolean = row to column in source.typed

    private fun typedAfter(map: Map3d): Set<Pair<Int, Int>> = buildSet {
        addAll(source.typed)
        map.zAxis.forEachIndexed { row, values ->
            values.forEachIndexed { column, value ->
                val before = source.map.zAxis.getOrNull(row)?.getOrNull(column)
                if (before != null && before != value) add(row to column)
            }
        }
    }.filterTo(HashSet()) { (row, column) -> row < map.zAxis.size && column < map.zAxis[row].size }

    /** A typed or pasted source cut, or padded with zeros and its axes extended by their last step. */
    fun withSourceSize(rows: Int, columns: Int): Rescaler {
        val map = source.map
        val r = if (map.yAxis.isEmpty()) map.zAxis.size else rows.coerceIn(1, RESCALER_MAX_SIZE)
        val c = if (map.xAxis.isEmpty()) map.zAxis.firstOrNull()?.size ?: 0 else columns.coerceIn(1, RESCALER_MAX_SIZE)
        return withSourceMap(
            Map3d(
                extended(map.xAxis, c),
                extended(map.yAxis, r),
                Array(r) { row -> Array(c) { map.zAxis.getOrNull(row)?.getOrNull(it) ?: 0.0 } },
            )
        )
    }

    fun withNewAxis(axis: RescalerAxis, values: List<Double>): Rescaler {
        if (values == axisOf(axis)) return this
        return with(axis, NewAxis(values = values))
    }

    /** Another number of breakpoints runs the axis evenly between the ends it has. */
    fun withNewCount(axis: RescalerAxis, count: Int): Rescaler {
        val shown = axisOf(axis)
        val wanted = count.coerceIn(1, RESCALER_MAX_SIZE)
        if (shown.isEmpty() || wanted == shown.size) return this
        val inFile = if (axis == RescalerAxis.X) source.map.xAxis.size else source.map.yAxis.size
        // Back at the file's size nothing is left to write: the axis is the file's again.
        if (source is RescalerSource.FromCar && wanted == inFile) return with(axis, NewAxis())
        return with(axis, (if (axis == RescalerAxis.X) newX else newY).copy(count = wanted))
    }

    private fun axisOf(axis: RescalerAxis) = if (axis == RescalerAxis.X) xAxis else yAxis

    private fun with(axis: RescalerAxis, new: NewAxis) =
        if (axis == RescalerAxis.X) copy(newX = new) else copy(newY = new)
}

private fun extended(axis: Array<Double>, size: Int): Array<Double> {
    if (axis.isEmpty()) return axis
    val step = if (axis.size >= 2) axis.last() - axis[axis.size - 2] else 1.0
    return Array(size) { if (it < axis.size) axis[it] else axis.last() + step * (it - axis.size + 1) }
}

/** Why [map] is too large for the Axis Rescaler, with both sizes; null when it is not. */
fun tooLargeToRescale(what: String, map: Map3d): String? {
    val rows = map.zAxis.size
    val columns = map.zAxis.firstOrNull()?.size ?: 0
    if (rows <= RESCALER_MAX_SIZE && columns <= RESCALER_MAX_SIZE) return null
    return "$what ($rows×$columns) exceeds maximum Axis Rescaler dimension ($RESCALER_MAX_SIZE×$RESCALER_MAX_SIZE)"
}
