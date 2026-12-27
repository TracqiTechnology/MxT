package domain.model.range

import data.parser.xdf.AxisDefinition
import data.writer.BinWriter
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sign

/**
 * The values one integer axis (or table body) can store, rounded half away from zero.
 *
 * [BinWriter] cuts a fraction of a count toward zero, which on a negative ignition angle is toward advance, so
 * every breakpoint and cell of a stretch is rounded here before the writer sees it.
 */
class RangeCodec private constructor(private val axis: AxisDefinition) {

    private val decoded = HashMap<Long, Double>()

    private val zero: Double = if (axis.isFloat) 0.0 else BinWriter.decodeRaw(axis, 0)

    /** Engineering units of one count; 0 for a float axis, which stores any value. */
    val step: Double = if (axis.isFloat) 0.0 else BinWriter.decodeRaw(axis, 1) - zero

    private val countable: Boolean = !axis.isFloat && step.isFinite() && step != 0.0

    /** The raw number [value] sits at, with its fraction. */
    fun counts(value: Double): Double = (value - zero) / step

    fun decode(count: Long): Double = decoded.getOrPut(count) { BinWriter.decodeRaw(axis, count) }

    /** The stored value nearest to [value]; [value] itself where the axis stores any number. */
    fun nearest(value: Double): Double {
        if (!countable || !value.isFinite()) return value
        val exact = counts(value)
        // The guard is for a half count that the division landed a hair under.
        val count = sign(exact) * floor(abs(exact) + 0.5 + HALF_COUNT_NOISE)
        return decode(count.toLong())
    }

    companion object {
        private const val HALF_COUNT_NOISE = 1e-9

        fun of(axis: AxisDefinition): RangeCodec = RangeCodec(axis)

        fun nearest(axis: AxisDefinition, value: Double): Double = of(axis).nearest(value)
    }
}
