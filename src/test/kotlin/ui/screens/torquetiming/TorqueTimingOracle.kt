package ui.screens.torquetiming

import replay.RawXdf
import replay.SweepOracles
import java.io.File
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToLong
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The file a new torque target has to leave behind, worked out from the definition's text and the BIN's bytes. It shares
 * no code with MxT's parser, calculators, write planner or writer: it chooses the maps itself, by the axis addresses the
 * definition gives them, and works their cells out from the relations below (the same ones
 * `src/test/resources/me7session/derive_me7_session.py` states, with their sources).
 *
 * A map is rows of engine speed by columns of load here, whichever way the file stores it.
 */
internal class TorqueTimingOracle(definition: File, private val before: ByteArray) {

    private val xdf = RawXdf(definition)

    /** The file as the write must leave it, but for the checksums. */
    private val image = before.copyOf()

    /** What the oracle wrote, by the address of its values. */
    private val written = LinkedHashMap<Int, RawXdf.Table>()

    /** One map by engine speed and load (or torque), with both sets of breakpoints. */
    class Grid(val rpm: List<Double>, val load: List<Double>, val z: List<List<Double>>) {
        fun on(load: List<Double>, z: List<List<Double>>) = Grid(rpm, load, z)
    }

    fun table(name: String): RawXdf.Table = xdf.tables.first { it.name == name }

    fun tables(match: (RawXdf.Table) -> Boolean): List<RawXdf.Table> = xdf.tables.filter(match).distinctBy { it.z.address }

    private fun sideways(t: RawXdf.Table) = t.speedAxis(before) === t.x

    /** [t] as [bin] holds it. */
    fun read(t: RawXdf.Table, bin: ByteArray = before): Grid {
        val cells = t.z.values(bin)
        val z = if (sideways(t)) List(cells[0].size) { r -> List(cells.size) { c -> cells[c][r] } } else cells
        return Grid(t.speedAxis(before).values(bin).flatten(), t.otherAxis(before).values(bin).flatten(), z)
    }

    /** [t] as the oracle's image holds it now. */
    fun now(t: RawXdf.Table): Grid = read(t, image)

    // ── Storing ──────────────────────────────────────────────────────────

    /** A value between two counts keeps the count toward zero; one within 1e-6 count of a whole count is that count. */
    private fun truncated(raw: Double): Long = if (abs(raw - raw.roundToLong()) <= 1e-6) raw.roundToLong() else raw.toLong()

    /** The count nearest to the value, as the torques in percent of MDNORM are stored. */
    private fun nearest(raw: Double): Long = floor(raw + 0.5 + 1e-9).toLong()

    private fun put(axis: RawXdf.Axis, r: Int, c: Int, value: Double, round: (Double) -> Long) {
        val zero = axis.value(0.0)
        val count = axis.value(1.0) - zero
        assertTrue(abs(axis.value(100.0) - zero - 100 * count) < 1e-9, "only linear equations are stored here: ${axis.equation}")
        val raw = round((value - zero) / count)
        val range = if (axis.signed) -(1L shl (axis.bits - 1))..<(1L shl (axis.bits - 1)) else 0L..<(1L shl axis.bits)
        assertTrue(raw in range, "$value does not fit ${axis.bits} bits at 0x${axis.address!!.toString(16)}")
        val size = axis.bits / 8
        val at = axis.address!! + size * if (axis.byColumn) c * axis.rows + r else r * axis.cols + c
        repeat(size) { k -> image[at + k] = (raw shr (8 * if (axis.lowFirst) k else size - 1 - k)).toByte() }
    }

    private fun cells(t: RawXdf.Table, z: List<List<Double>>, round: (Double) -> Long = ::truncated) {
        written[t.z.address!!] = t
        for (r in z.indices) for (c in z[r].indices) {
            if (sideways(t)) put(t.z, c, r, z[r][c], round) else put(t.z, r, c, z[r][c], round)
        }
    }

    private fun breakpoints(axis: RawXdf.Axis, values: List<Double>) = values.forEachIndexed { i, v -> put(axis, 0, i, v, ::truncated) }

    /** A single value, such as MDNORM. */
    fun scalar(t: RawXdf.Table, value: Double, round: (Double) -> Long = ::truncated) {
        written[t.z.address!!] = t
        put(t.z, 0, 0, value, round)
    }

    // ── Relations ────────────────────────────────────────────────────────

    /**
     * The load a pressure fills, the Funktionsrahmen's rlsol (me7-raw.txt l.54322, l.130334-130343) without external EGR:
     * pu 1030 mbar, tans 0, tmot 96, KFURL 0.106, KFPRG 70, FPBRKDS 1.016, VPSSPLS 1, KFFWTBR 0.02.
     */
    fun load(pressure: Double): Double {
        val temperature = 0.0 + (96.0 - 0.0) * 0.02
        val ftbr = 273.0 / (temperature + 273.0) * (0.0 + 673.425) / 731.334
        return (pressure * 1.016 - 1030.0 / 1013.0 * 70.0) * 0.106 * ftbr
    }

    /** [axis] stretched so that it ends at [top], its first breakpoint kept. */
    fun stretched(axis: List<Double>, top: Double): List<Double> = axis.mapIndexed { i, v ->
        when (i) {
            0 -> v
            axis.lastIndex -> top
            else -> axis.first() + (v - axis.first()) / (axis.last() - axis.first()) * (top - axis.first())
        }
    }

    /** The ECU's own lookup: linear between breakpoints, the edge value outside them. */
    private fun lookup(axis: List<Double>, values: List<Double>, point: Double): Double {
        if (point <= axis.first()) return values.first()
        if (point >= axis.last()) return values.last()
        val i = (0 until axis.size - 1).first { point <= axis[it + 1] }
        return values[i] + (values[i + 1] - values[i]) * (point - axis[i]) / (axis[i + 1] - axis[i])
    }

    /** A timing row on its own new load axis: linear along load from the nearest two points, floored at -13.5° or at the row's lowest. */
    private fun calculated(axis: List<Double>, row: List<Double>, point: Double): Double {
        val i = if (point <= axis.first()) 0 else (0 until axis.size - 1).firstOrNull { point <= axis[it + 1] } ?: (axis.size - 2)
        val value = row[i] + (row[i + 1] - row[i]) * (point - axis[i]) / (axis[i + 1] - axis[i])
        return maxOf(value, minOf(-13.5, row.min()))
    }

    // ── What a torque target writes ──────────────────────────────────────

    class Torque(val before: Grid, val after: Grid, val factor: Double)

    /**
     * The torque map for a sensor of [sensor] mbar and boost up to [boost]: load axis stretched to the boost's load,
     * z_new = z * ceiling_old / rl(sensor) * x_new / x_old [* MDNORM old/new] (calibration guide, "KFMIOP").
     */
    fun torque(map: RawXdf.Table, sensor: Double, boost: Double, mdnormScale: Double = 1.0): Torque {
        val old = read(map)
        val ceiling = old.load.last() / old.z.maxOf { it.max() } * 100.0
        val factor = ceiling / load(sensor)
        val axis = stretched(old.load, load(boost))
        val z = old.z.map { row -> row.mapIndexed { c, t -> t * factor * (if (old.load[c] == 0.0) 1.0 else axis[c] / old.load[c]) * mdnormScale } }
        breakpoints(map.otherAxis(before), axis)
        cells(map, z)
        return Torque(old, old.on(axis, z), factor)
    }

    /**
     * KFMIRL, the inverse of the new torque map: linear per torque segment, rows paired by rpm. The 0 % column, rpm outside
     * the torque map and torques above a row's largest keep the file's cell, floored at the row's computed cells.
     */
    fun inverse(map: RawXdf.Table, torqueMap: RawXdf.Table) {
        val old = read(map)
        // The KFMIOP the file holds after the write, rounded as it is stored.
        val from = now(torqueMap)
        val z = old.z.mapIndexed { r, base ->
            val rpm = old.rpm[r]
            if (rpm < from.rpm.first() || rpm > from.rpm.last()) return@mapIndexed base
            val row = List(from.load.size) { c -> lookup(from.rpm, from.z.map { it[c] }, rpm) }
            var computed = Double.NEGATIVE_INFINITY
            base.mapIndexed { c, kept ->
                val asked = old.load[c]
                when {
                    c == 0 -> kept
                    asked > row.max() -> maxOf(kept, computed)
                    else -> {
                        val load = if (asked <= row.first()) from.load.first() else {
                            val i = (0 until row.size - 1).first { row[it] != row[it + 1] && asked in minOf(row[it], row[it + 1])..maxOf(row[it], row[it + 1]) }
                            from.load[i] + (asked - row[i]) / (row[i + 1] - row[i]) * (from.load[i + 1] - from.load[i])
                        }
                        load.also { computed = maxOf(computed, it) }
                    }
                }
            }
        }
        cells(map, z)
    }

    /**
     * A timing map with its own load axis, which follows the target to [top] by its own calculation: [maps] stand on the
     * same axis storage and are calculated alike.
     */
    fun follows(maps: List<RawXdf.Table>, top: Double): List<Double> {
        val axis = maps.first().otherAxis(before)
        val new = stretched(axis.values(before).flatten(), top)
        breakpoints(axis, new)
        for (map in maps) {
            val old = read(map)
            cells(map, old.z.map { row -> new.map { calculated(old.load, row, it) } })
        }
        return new
    }

    /**
     * Every other map that stands on the load axis at [address], now [new]: it holds what the ECU read from the old map at
     * the new breakpoints, linear inside the old range and the edge past it (#136). Call after the maps written by name.
     */
    fun sharers(address: Int, new: List<Double>, scaledBy: Map<String, Double> = emptyMap(), extendLoad: Boolean = false) {
        val standing = tables { t ->
            t.z.address != address && t.z.address !in written && listOfNotNull(t.x, t.y).any { it.address == address }
        }
        for (map in standing) {
            val old = read(map)
            val scale = scaledBy[map.name]
            val at = asRead(listOfNotNull(map.x, map.y).first { it.address == address }, new)
            val z = old.z.map { row ->
                at.map { load ->
                    val next = if (extendLoad && load > old.load.last()) {
                        val end = old.load.lastIndex
                        val lower = (0 until end).last { old.load[it] < old.load[end] }
                        val counts = (load - old.load[end]) / (old.load[end] - old.load[lower])
                        row[end] + counts * (row[end] - row[lower])
                    } else lookup(old.load, row, load)
                    next * (scale ?: 1.0)
                }
            }
            cells(map, z, if (scale == null) ::truncated else ::nearest)
        }
    }

    /**
     * The breakpoints [new] as a map reads them through [axis], its own definition of the storage they were written to.
     * The same counts may be scaled a little differently there: a breakpoint whose count did not move is the one the map
     * had, and otherwise the one asked for where this scale stores it as the count in the file (#216).
     */
    private fun asRead(axis: RawXdf.Axis, new: List<Double>): List<Double> = new.mapIndexed { i, asked ->
        val zero = axis.value(0.0)
        val count = axis.value(1.0) - zero
        val stored = axis.raw(image, 0, i)
        when {
            stored == axis.raw(before, 0, i) -> axis.value(stored.toDouble())
            truncated((asked - zero) / count) == stored -> asked
            else -> axis.value(stored.toDouble())
        }
    }

    /** A torque in percent of MDNORM keeps its Nm on the new scale: [factor] times what it was, to the nearest count. */
    fun scaled(map: RawXdf.Table, factor: Double) {
        written[map.z.address!!] = map
        val old = map.z.values(before)
        for (r in old.indices) for (c in old[r].indices) put(map.z, r, c, old[r][c] * factor, ::nearest)
    }

    /** KFMI_UM: a cell more than 1 % of torque off the new KFMIOP takes its value; the others stay. */
    fun torqueMonitor(monitor: RawXdf.Table, torqueMap: RawXdf.Table) {
        val old = read(monitor)
        val z = old.z.mapIndexed { r, row ->
            row.mapIndexed { c, was ->
                val torque = minOf(torqueMap.at(image, old.load[c], old.rpm[r]), 100.0)
                if (abs(was - torque) > 1.0) torque else was
            }
        }
        cells(monitor, z)
    }

    /** KFZW_UM: a cell below optimal timing by more than 0.75°, or above it by more than 4.5°, goes to the next step at or above it. */
    fun timingMonitor(monitor: RawXdf.Table, optimal: List<RawXdf.Table>) {
        val old = read(monitor)
        val z = old.z.mapIndexed { r, row ->
            row.mapIndexed { c, was ->
                val best = optimal.maxOf { it.at(image, old.load[c], old.rpm[r]) }
                if (was - best in -0.80..4.55) was else ceil((best - 0.05) / 0.75) * 0.75
            }
        }
        cells(monitor, z)
    }

    // ── The proof ────────────────────────────────────────────────────────

    /** Every byte of [after] is the oracle's, checksums aside. Returns the names of the maps whose bytes changed. */
    fun assertWritten(after: ByteArray, what: String): List<String> {
        val wrong = SweepOracles.nonChecksumChangedOffsets(image, after)
        val named = xdf.tables.filter { t -> wrong.any { t.z.bytes?.contains(it) == true || listOfNotNull(t.x, t.y).any { a -> a.bytes?.contains(it) == true } } }.map { it.name }
        assertEquals(
            emptyList(), wrong.take(20).map { "0x" + it.toString(16) },
            "$what: ${wrong.size} byte(s) are not what the definition asks for, in ${named.distinct()} (${written.size} maps expected)",
        )
        return written.values.filter { t -> t.z.bytes!!.any { before[it] != after[it] } }.map { it.name }
    }
}
