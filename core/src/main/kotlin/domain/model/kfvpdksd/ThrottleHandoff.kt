package domain.model.kfvpdksd

import data.contract.Me7LogFileContract.Header
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.Index
import domain.math.RescaleAxis
import domain.math.map.Map3d
import domain.model.CalibrationDefaults
import domain.port.BinWriteGateway

/**
 * Throttle Handoff's maps for two jobs (FR %LDRPLS 2.50): KFVPDKSE, the steady map, takes the boost the turbo
 * holds at each rpm at full throttle; KFVPDKSD, the dynamic one, which the ECU goes to after a fast pedal
 * movement, takes the boost that is there within a window after it is asked for (see [TipIns]).
 */
object ThrottleHandoff {

    /** A definition titled [KFVPDKSE] holds the steady map. */
    const val KFVPDKSE = "KFVPDKSE"

    fun isSteady(definition: TableDefinition): Boolean = definition.tableName.equals(KFVPDKSE, ignoreCase = true)

    /**
     * The steady map beside [primary], or null when the definition has none that can be calculated. A KP map read only
     * by guessing its layout is none: it stays a map on the ratio axis, which the write refuses to resample.
     */
    fun steadyBeside(primary: TableDefinition, tables: List<Pair<TableDefinition, Map3d>>): Pair<TableDefinition, Map3d>? =
        tables.firstOrNull { (definition, _) ->
            isSteady(definition) && !definition.kpAddressNote && definition.zAxis.address != primary.zAxis.address
        }

    /** [tipIns] by the row of [rpmAxis] nearest to their rpm. */
    fun tipInsByRow(tipIns: List<TipIn>, rpmAxis: Array<Double>): List<List<TipIn>> {
        val rows = List(rpmAxis.size) { mutableListOf<TipIn>() }
        if (rpmAxis.isEmpty()) return rows
        for (tipIn in tipIns) rows[Index.getInsertIndex(rpmAxis.toList(), tipIn.rpm)].add(tipIn)
        return rows
    }

    /** The rows with enough tip-ins to say what is there within the window. */
    fun measuredRows(byRow: List<List<TipIn>>): List<Int> =
        byRow.indices.filter { byRow[it].size >= CalibrationDefaults.TIP_IN_MIN_PER_ROW }

    /**
     * What is there within the window per rpm row: the median of a measured row's [value]s, linear by rpm between
     * two measured rows, and [held] below the first or above the last one. Never above [held], and NaN where [held]
     * is (the logs never reached that row at full throttle).
     */
    fun within(
        rpmAxis: Array<Double>,
        byRow: List<List<TipIn>>,
        value: (TipIn) -> Double,
        held: Array<Double>,
    ): Array<Double> {
        val measured = measuredRows(byRow).associateWith { median(byRow[it].map(value)) }
        return Array(rpmAxis.size) { row ->
            val own = measured[row] ?: run {
                val below = measured.keys.filter { it < row }.maxOrNull()
                val above = measured.keys.filter { it > row }.minOrNull()
                if (below == null || above == null) null else {
                    val part = (rpmAxis[row] - rpmAxis[below]) / (rpmAxis[above] - rpmAxis[below])
                    measured.getValue(below) + part * (measured.getValue(above) - measured.getValue(below))
                }
            }
            when {
                held[row].isNaN() -> Double.NaN
                own == null -> held[row]
                else -> minOf(own, held[row])
            }
        }
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2.0
    }

    /** The lowest rpm row of [rpmAxis]. */
    fun lowestRow(rpmAxis: Array<Double>): Int = rpmAxis.indices.minByOrNull { rpmAxis[it] } ?: -1

    /**
     * The value from which a cell of [definition] reaches PSPVDKUG: PSPVDKUG itself, or the FR's 0.95 where the
     * definitions do not name it. In [definition]'s own unit.
     */
    fun pspvdkugValue(definition: TableDefinition, pspvdkug: Kfvpdksd.Companion.Pspvdkug, writer: BinWriteGateway): Double {
        val counts = (pspvdkug as? Kfvpdksd.Companion.Pspvdkug.Found)?.counts ?: (Kfvpdksd.FR_THROTTLED_COUNTS + 1)
        return writer.decodeRaw(definition.zAxis, counts.toLong())
    }

    /** Whether [value] reaches [limit] once [definition] stores it: the count it lands on may lie above it. */
    private fun reaches(definition: TableDefinition, value: Double, limit: Double, writer: BinWriteGateway): Boolean =
        writer.storedValue(definition.zAxis, value) >= limit - LIMIT_EPSILON

    /** The cells of the lowest rpm row of [map] stored at or above PSPVDKUG: there the ECU's start functions are disturbed. */
    fun lowestRowReaching(definition: TableDefinition, map: Map3d, pspvdkug: Kfvpdksd.Companion.Pspvdkug, writer: BinWriteGateway): Int {
        val limit = pspvdkugValue(definition, pspvdkug, writer)
        return map.zAxis.getOrNull(lowestRow(map.yAxis))?.count { reaches(definition, it, limit, writer) } ?: 0
    }

    /** One map's suggestion and the rows kept from the file. */
    data class Suggestion(val map: Map3d, val keptRows: List<Int>)

    /**
     * The map for [table] on [ratioAxis], from [ratios] per row. The rows [keptRows] the logs never reached at full
     * throttle keep the file's values. FR %LDRPLS: at the lowest rpm row no value may reach PSPVDKUG (me7-raw.txt:142861),
     * so there a calculated row is throttled throughout and a kept row has only the cells that reach it throttled.
     */
    fun suggest(
        table: Pair<TableDefinition, Map3d>,
        ratioAxis: Array<Double>,
        ratios: Array<Double>,
        keptRows: List<Int>,
        pspvdkug: Kfvpdksd.Companion.Pspvdkug,
        smoothRamp: Boolean,
        writer: BinWriteGateway,
    ): Suggestion {
        val (definition, current) = table
        val throttled = writer.decodeRaw(definition.zAxis, Kfvpdksd.throttledCounts(pspvdkug).toLong())
        val generated = Kfvpdksd.generate(
            ratios,
            current.yAxis,
            ratioAxis,
            throttled = throttled,
            open = writer.decodeRaw(definition.zAxis, Kfvpdksd.OPEN_COUNTS.toLong()),
            smoothTransitionCells = if (smoothRamp) 2 else 0,
        )
        // Nothing is invented for an rpm the logs never reached at full throttle.
        val kept = Kfvpdksd.keepCurrentRows(definition, current, ratioAxis, generated, keptRows).kfvpdksd
        val lowest = lowestRow(current.yAxis)
        val limit = pspvdkugValue(definition, pspvdkug, writer)
        val z = Array(kept.size) { row ->
            when {
                row != lowest -> kept[row]
                row in keptRows -> Array(kept[row].size) {
                    if (reaches(definition, kept[row][it], limit, writer)) throttled else kept[row][it]
                }
                else -> Array(kept[row].size) { throttled }
            }
        }
        return Suggestion(Map3d(ratioAxis, current.yAxis, z), keptRows)
    }

    /** What the logs say for one rpm axis: the ratio the turbo holds and the rows without a full-throttle sample. */
    class Held(val ratios: Array<Double>, val unsampled: List<Int>)

    fun held(log: Map<Header, List<Double>>, rpmAxis: Array<Double>, maxWgdcPercent: Double?): Held = Held(
        Kfvpdksd.parseRatio(log, rpmAxis, maxWgdcPercent),
        Kfvpdksd.rowsWithoutWotSamples(log, rpmAxis, maxWgdcPercent),
    )

    /** How many rpm rows of the dynamic map the tip-ins speak for. */
    data class TipInRows(val measured: Int, val rows: Int, val tipIns: Int) {
        /** What the page says when tip-ins are missing, or null when none are. */
        val note: String?
            get() = when {
                tipIns == 0 -> "No tip-ins in these logs"
                measured < rows -> "Tip-ins at $measured of $rows rpm rows"
                else -> null
            }
    }

    data class Maps(
        /** For the map picked as KFVPDKSD (the dynamic map, unless it is the steady one itself). */
        val primary: Suggestion,
        /** For KFVPDKSE beside it. */
        val steady: Suggestion?,
        /** null when [primary] is the steady map. */
        val tipInRows: TipInRows?,
    )

    /**
     * Both maps, or the reason there are none. The ratio axis ends at the highest ratio the logs hold; each map's own
     * axis is rescaled (they share one on every definition seen).
     */
    fun calculate(
        primary: Pair<TableDefinition, Map3d>,
        steady: Pair<TableDefinition, Map3d>?,
        log: Map<Header, List<Double>>,
        maxWgdcPercent: Double?,
        windowSeconds: Double,
        pspvdkug: Kfvpdksd.Companion.Pspvdkug,
        smoothRamp: Boolean,
        writer: BinWriteGateway,
        snapAxis: (AxisDefinition?, Array<Double>) -> Array<Double> = { _, axis -> axis },
    ): Maps {
        val primaryIsSteady = isSteady(primary.first)
        val primaryHeld = held(log, primary.second.yAxis, maxWgdcPercent)
        val steadyHeld = steady?.let { held(log, it.second.yAxis, maxWgdcPercent) }
        val highest = (steadyHeld ?: primaryHeld).ratios.max()

        fun axisOf(table: Pair<TableDefinition, Map3d>) =
            snapAxis(table.first.xAxis, RescaleAxis.rescaleAxis(table.second.xAxis, highest))

        // The last breakpoint is the highest ratio held, and the count it is stored as may lie just above that: a row
        // that holds it is throttled there all the same.
        fun reachingLast(axis: Array<Double>, ratios: Array<Double>) =
            Array(ratios.size) { if (ratios[it] >= highest) maxOf(ratios[it], axis.last()) else ratios[it] }

        val primaryAxis = axisOf(primary)
        var tipInRows: TipInRows? = null
        val primaryRatios = if (primaryIsSteady) primaryHeld.ratios else {
            val found = TipIns.find(log, windowSeconds, maxWgdcPercent)
            val byRow = tipInsByRow(found, primary.second.yAxis)
            tipInRows = TipInRows(measuredRows(byRow).size, primary.second.yAxis.size, found.size)
            within(primary.second.yAxis, byRow, TipIn::ratio, primaryHeld.ratios)
        }
        val primaryMap = suggest(
            primary, primaryAxis, reachingLast(primaryAxis, primaryRatios), primaryHeld.unsampled, pspvdkug, smoothRamp, writer,
        )
        val steadyMap = steady?.let { table ->
            val shared = table.first.xAxis?.address == primary.first.xAxis?.address
            val axis = if (shared) primaryAxis else axisOf(table)
            suggest(
                table, axis, reachingLast(axis, steadyHeld!!.ratios), steadyHeld.unsampled, pspvdkug, smoothRamp, writer,
            )
        }
        return Maps(primaryMap, steadyMap, tipInRows)
    }

    private const val LIMIT_EPSILON = 1e-9

    /** CWLDRPLS: three bits (1, 2, 4), each stops the change to the dynamic map on one condition (me7-raw.txt:142866-142868). */
    fun readCwldrpls(tables: List<Pair<TableDefinition, Map3d>>): Int? {
        val (_, map) = tables.firstOrNull { it.first.tableName == "CWLDRPLS" } ?: return null
        val value = map.zAxis.singleOrNull()?.singleOrNull()?.takeIf { it.isFinite() } ?: return null
        return value.toInt()
    }

    /** The line by KFVPDKSD for a CWLDRPLS of [value], or null when it does not switch anything off. */
    fun cwldrplsNote(value: Int?): String? = when {
        value == null || value == 0 -> null
        value and 7 == 7 -> "CWLDRPLS $value: KFVPDKSD not used"
        else -> "CWLDRPLS $value: KFVPDKSD partly off"
    }
}
