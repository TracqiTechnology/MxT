package domain.model.pedal

import domain.math.map.Map3d

/** A pedal map read as one curve over the pedal for each engine speed, whichever axis the definition puts the speed on. */
class PedalGrid(val map: Map3d) {
    /** Engine speeds reach far higher than any pedal axis, in percent or in volts. */
    val speedOnX: Boolean = (map.xAxis.maxOrNull() ?: 0.0) > (map.yAxis.maxOrNull() ?: 0.0)
    val rpm: DoubleArray = (if (speedOnX) map.xAxis else map.yAxis).toDoubleArray()
    val pedal: DoubleArray = (if (speedOnX) map.yAxis else map.xAxis).toDoubleArray()

    fun value(rpmIndex: Int, pedalIndex: Int): Double =
        if (speedOnX) map.zAxis[pedalIndex][rpmIndex] else map.zAxis[rpmIndex][pedalIndex]

    /** The values over the pedal axis at one engine speed. */
    fun curve(rpmIndex: Int): DoubleArray = DoubleArray(pedal.size) { value(rpmIndex, it) }

    /** Between the breakpoints of both axes, held at their ends. */
    fun at(pedalPosition: Double, speed: Double): Double =
        if (speedOnX) map.lookup(speed, pedalPosition) else map.lookup(pedalPosition, speed)

    /** The map with the same axes and [value] of each engine speed and pedal position. */
    fun replaced(value: (rpmIndex: Int, pedalIndex: Int) -> Double): Map3d = Map3d(
        map.xAxis, map.yAxis,
        Array(map.zAxis.size) { r ->
            Array(map.zAxis[r].size) { c -> if (speedOnX) value(c, r) else value(r, c) }
        },
    )

    /** The engine-speed and pedal index of the cell in this [row] and [column] of the table. */
    fun cellOf(row: Int, column: Int): Pair<Int, Int> = if (speedOnX) column to row else row to column

    /** The row and column of the table that hold this engine speed and pedal position. */
    fun tableCell(rpmIndex: Int, pedalIndex: Int): Pair<Int, Int> =
        if (speedOnX) pedalIndex to rpmIndex else rpmIndex to pedalIndex
}

/** A map by engine speed and one other quantity, read at both, whichever way round the file stores it. */
fun Map3d.bySpeed(speed: Double, other: Double): Double =
    if ((xAxis.maxOrNull() ?: 0.0) > (yAxis.maxOrNull() ?: 0.0)) lookup(speed, other) else lookup(other, speed)

/** The breakpoints of a [bySpeed] map's other axis. */
fun Map3d.otherAxis(): DoubleArray =
    (if ((xAxis.maxOrNull() ?: 0.0) > (yAxis.maxOrNull() ?: 0.0)) yAxis else xAxis).toDoubleArray()
