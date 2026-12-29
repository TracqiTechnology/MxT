package replay

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import data.parser.xdf.TableDefinition
import domain.port.CalibrationMapSlot
import replay.TunerSession404e.confirm
import replay.TunerSession404e.listedSharers
import replay.TunerSession404e.textUnder
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** What a write of a new torque target took along: [into] puts those maps' bytes, as written, into an expected image. */
class TimingTaken(private val written: ByteArray, private val regions: List<IntRange>) {
    fun into(expected: ByteArray): ByteArray = expected.copyOf().also { out ->
        for (region in regions) written.copyInto(out, region.first, region.first, region.last + 1)
    }
}

/**
 * Confirms the write of a new torque target, which takes the timing maps along: KFZWOP and KFZW onto KFMIOP's new load
 * ceiling, and every other map on a breakpoint array that moves resampled with them. Held to the definition [xdf], read
 * by the test's own reader: the question lists each of those maps once, they keep the values they had (a timing map
 * only where it had one), and nothing outside them, the timing maps, KFMIOP and KFMIRL changes.
 */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.confirmTorqueWrite(
    xdf: File,
    definition: (CalibrationMapSlot) -> TableDefinition? = { ReplayHarness.currentFixture().findMap(it)?.first },
    bin: () -> ByteArray,
): TimingTaken {
    val before = bin()
    val warning = textUnder("shared-axis-warning")
    val listed = listedSharers().map { it.substringBefore(" (z 0x") }.sorted()
    confirm("Write anyway")
    assertTrue(pageStatus().contains("Written successfully"), "the torque target write: '${pageStatus()}'")
    val after = bin()

    val raw = RawXdf(xdf)
    fun table(slot: CalibrationMapSlot) = definition(slot)?.let { d -> raw.tables.first { it.z.address == d.zAxis.address } }
    val iop = table(CalibrationMapSlot.KFMIOP) ?: fail("no KFMIOP selected")
    val torque = listOfNotNull(iop, table(CalibrationMapSlot.KFMIRL))
    val timing = listOfNotNull(table(CalibrationMapSlot.KFZWOP), table(CalibrationMapSlot.KFZW))
    assertTrue(timing.isNotEmpty(), "the car has a timing map")
    val named = torque + timing
    val moved = named.flatMap { listOfNotNull(it.x, it.y) }
        .filter { it.address != null && it.values(before) != it.values(after) }.map { it.address }.toSet()
    val onMovedAxes = raw.tables.filter { t -> listOfNotNull(t.x, t.y).any { it.address in moved } }
        .distinctBy { it.z.address }
    val copies = unlistedCopies(raw, onMovedAxes.filter { it.isIgnitionAngle }, before)
    val resampled = (onMovedAxes + copies).filter { t -> named.none { it.z.address == t.z.address } }

    assertEquals(resampled.map { it.name }.sorted(), listed, "the maps the question lists as resampled")
    assertTrue(
        "shared by ${resampled.map { it.name }.distinct().size} other map(s)" in warning && "resampled onto the new breakpoints" in warning,
        "the warning: $warning"
    )
    val ceiling = iop.otherAxis(after).values(after).flatten().last()
    for (map in timing) {
        val load = map.otherAxis(after)
        assertTrue(load.address in moved, "${map.name}: the load axis follows the target")
        assertEquals(ceiling, load.values(after).flatten().last(), load.oneCount(after) * 1.01, "${map.name}: top load, KFMIOP's")
        assertKeepsValues(map, before, after, coveredOnly = true)
    }
    val ignitionLoads = med17IgnitionLoadAddresses(raw)
    for (map in resampled) assertKeepsValues(map, before, after, coveredOnly = false, ignitionLoads = ignitionLoads)

    val own = (named + resampled).flatMap { listOfNotNull(it.z.bytes, it.x?.bytes, it.y?.bytes) }
    val outside = SweepOracles.nonChecksumChangedOffsets(before, after).filter { o -> own.none { o in it } }
    assertEquals(emptyList(), outside.take(8).map { "0x" + it.toString(16) }, "${outside.size} bytes changed outside the maps of the write")

    val torqueRegions = torque.flatMap { listOfNotNull(it.z.bytes, it.x?.bytes, it.y?.bytes) }
    val regions = (timing + resampled).flatMap { listOfNotNull(it.z.bytes, it.x?.bytes, it.y?.bytes) }
        .filter { r -> torqueRegions.none { it.first <= r.last && r.first <= it.last } }
    return TimingTaken(after, regions)
}

/**
 * [map] on its new breakpoints holds what it gave there before: a straight line between the old ones, its edge held past
 * them. With [coveredOnly], only where it had values before. A table without two breakpoint arrays says nothing.
 */
private fun assertKeepsValues(map: RawXdf.Table, before: ByteArray, after: ByteArray, coveredOnly: Boolean, ignitionLoads: Set<Int> = emptySet()) {
    val x = map.x?.takeIf { it.address != null } ?: return
    val y = map.y?.takeIf { it.address != null } ?: return
    val old = map.z.values(before)
    val new = map.z.values(after)
    val xOld = x.values(before).flatten()
    val yOld = y.values(before).flatten()
    val xNew = x.values(after).flatten()
    val yNew = y.values(after).flatten()
    if (old.size != yOld.size || old[0].size != xOld.size) return
    if (xOld.zipWithNext().any { (a, b) -> b <= a } || yOld.zipWithNext().any { (a, b) -> b <= a }) return
    val extendsLoadX = x.address in ignitionLoads
    val extendsLoadY = y.address in ignitionLoads
    val timing = map.isIgnitionAngle
    fun place(axis: List<Double>, v: Double, extend: Boolean): Pair<Int, Double> {
        val held = if (extend) v.coerceAtLeast(axis.first()) else v.coerceIn(axis.first(), axis.last())
        val i = axis.indexOfLast { it <= held }.coerceIn(0, maxOf(axis.size - 2, 0))
        return i to if (axis.size == 1) 0.0 else (held - axis[i]) / (axis[i + 1] - axis[i])
    }
    fun at(px: Double, py: Double): Double {
        val (c, u) = place(xOld, px, extendsLoadX)
        val (r, v) = place(yOld, py, extendsLoadY)
        val nextC = minOf(c + 1, xOld.size - 1)
        val nextR = minOf(r + 1, yOld.size - 1)
        fun row(i: Int): Double {
            val value = old[i][c] * (1 - u) + old[i][nextC] * u
            return if (timing && u > 1) maxOf(value, minOf(-13.5, old[i].min())) else value
        }
        if (timing && v > 1) {
            fun col(i: Int): Double {
                val value = old[r][i] * (1 - v) + old[nextR][i] * v
                return maxOf(value, minOf(-13.5, old.minOf { it[i] }))
            }
            return col(c) * (1 - u) + col(nextC) * u
        }
        return row(r) * (1 - v) + row(nextR) * v
    }
    val dx = x.oneCount(after)
    val dy = y.oneCount(after)
    val dz = map.z.oneCount(before)
    for (r in new.indices) for (c in new[r].indices) {
        if (coveredOnly && (xNew[c] !in xOld.first()..xOld.last() || yNew[r] !in yOld.first()..yOld.last())) continue
        val want = at(xNew[c], yNew[r])
        // One count of the value, and what one count of either breakpoint changes.
        val slack = listOf(dx to 0.0, -dx to 0.0, 0.0 to dy, 0.0 to -dy).maxOf { (a, b) -> abs(at(xNew[c] + a, yNew[r] + b) - want) }
        if (abs(want - new[r][c]) > dz * 1.01 + slack + 1e-9) {
            fail("${map.name}[$r][$c] is ${new[r][c]} on the new breakpoints; it gave $want there before")
        }
    }
}

internal fun med17IgnitionLoadAddresses(xdf: RawXdf): Set<Int> = xdf.tables.filter { table ->
    table.isIgnitionAngle && (table.name.contains("(MAIN)", ignoreCase = true) || table.name == "KFZW")
}.mapNotNull { it.x?.address }.toSet()

internal fun kfzwListedFollowers(raw: RawXdf, primary: RawXdf.Table): List<RawXdf.Table> {
    val moved = setOfNotNull(primary.x?.address, primary.y?.address)
    return raw.tables.filter { table ->
        table.z.address != null && listOfNotNull(table.x, table.y).any { it.address in moved }
    }.distinctBy { it.z.address }
}

/** The MED17 KFZW axis edits resample both XDF maps and independently identified copies in the BIN. */
internal fun withKfzwFollowers(raw: RawXdf, primary: RawXdf.Table, before: ByteArray, after: ByteArray, requestedLoad: Double): ByteArray {
    val load = requireNotNull(primary.x)
    val speed = requireNotNull(primary.y)
    val loadAddress = requireNotNull(load.address)
    val rpmAddress = requireNotNull(speed.address)
    val maps = kfzwListedFollowers(raw, primary)
    val followers = (maps + unlistedCopies(raw, maps.filter { it.isIgnitionAngle }, before))
        .filter { it.z.address != primary.z.address }
    for (map in followers) {
        val x = map.x ?: continue
        val y = map.y ?: continue
        val loadMoves = x.address == loadAddress
        val rpmMoves = y.address == rpmAddress
        val base = map.z.values(before)
        val fromX = x.values(before).flatten().toDoubleArray()
        val fromY = y.values(before).flatten().toDoubleArray()
        if (base.size != fromY.size || base.first().size != fromX.size) continue
        val toX = x.values(after).flatten()
        val toY = y.values(after).flatten()
        val rebased = base.map { row ->
            toX.mapIndexed { column, stored ->
                if (!loadMoves || stored == fromX[column]) row[column] else {
                    val asked = requestedLoad.takeIf { x.equation == load.equation } ?: stored
                    val floor = if (map.isIgnitionAngle) minOf(-13.5, row.min()) else Double.NEGATIVE_INFINITY
                    support.SharedAxisResampleOracle.interpolateRow(fromX, row.toDoubleArray(), asked, floor, holdEdges = false)
                }
            }
        }
        val zero = map.z.value(0.0)
        val one = map.z.value(1.0) - zero
        val size = map.z.bits / 8
        val span = 1L shl map.z.bits
        val range = if (map.z.signed) -(span / 2) until span / 2 else 0L until span
        val start = requireNotNull(map.z.address)
        val columns = base.first().size
        for (row in base.indices) for (column in 0 until columns) {
            val value = if (rpmMoves && toY[row] != fromY[row]) {
                val cells = rebased.map { it[column] }.toDoubleArray()
                support.SharedAxisResampleOracle.interpolateRow(fromY, cells, toY[row], Double.NEGATIVE_INFINITY, holdEdges = true)
            } else rebased[row][column]
            val counts = (value - zero) / one
            val nearest = counts.roundToLong()
            val word = (if (abs(counts - nearest) < 1e-6) nearest else counts.toLong()).coerceIn(range.first, range.last)
            val index = if (map.z.byColumn) column * base.size + row else row * columns + column
            repeat(size) { byte ->
                val shift = 8 * if (map.z.lowFirst) byte else size - 1 - byte
                after[start + index * size + byte] = (word shr shift).toByte()
            }
        }
    }
    return after
}
