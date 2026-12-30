package domain.model.boostrequest

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.CalibrationDefaults
import java.util.Locale
import kotlin.math.abs

/*
 * Boost Request on a MED17 file: DS1 holds limits for each map switch and for Gasoline and Ethanol, a stock definition
 * one table of each.
 * (MED17 FR: me7-internal med17/Funktionsrahmen_MED17.1.62_audiR5TFSI_EA855EVOSPORT.txt)
 *  - KFVNTUXS, the turbo's speed limit: a pressure ratio over engine speed and ambient pressure
 *    (l.112943-112946, l.112974, l.113013-113016). The boost asked for is this ratio times ambient pressure.
 *  - KFRLXTSRN, the thermal and knock limit of the load over engine speed and intake temperature
 *    (l.180558-180575, l.180693-180695).
 *  - PVDSRXABS, the highest absolute boost allowed at all (l.180650-180674, l.180725-180727).
 *  - KFVVTVATU, the compressor outlet temperature limit, a pressure ratio over engine speed and air temperature
 *    (l.112934-112940).
 * One boost fills the limit; what would cap it is lifted, and nothing is lowered.
 */

enum class Ds1Fuel(val label: String) { GASOLINE("Gasoline"), ETHANOL("Ethanol") }

/** KFVNTUXS of one fuel and map switch: `ratios[rpm][ambient]`, whichever way round the file stores it. */
class Ds1BoostTable(
    val definition: TableDefinition,
    val native: Map3d,
    val rpm: List<Double>,
    val ambientMbar: List<Double>,
    val ratios: List<List<Double>>,
    private val rpmInColumns: Boolean,
) {
    fun withRatios(updated: List<List<Double>>): Map3d {
        val z = if (rpmInColumns) {
            Array(ambientMbar.size) { a -> Array(rpm.size) { r -> updated[r][a] } }
        } else {
            Array(rpm.size) { r -> Array(ambientMbar.size) { a -> updated[r][a] } }
        }
        return Map3d(native.xAxis, native.yAxis, z)
    }

    /** The boost (mbar absolute) row [r] asks for at [baroMbar], held at the table's ambient edges. */
    fun mbarAt(table: List<List<Double>>, r: Int, baroMbar: Double): Double =
        interpolate(ambientMbar, table[r], baroMbar) * baroMbar

    val identity: String get() = identityOf(definition, native)
}

/** A limit over engine speed and a temperature: KFRLXTSRN in % load, or KFVVTVATU as a ratio. `loads[temperature][rpm]`. */
class Ds1LoadTable(
    val definition: TableDefinition,
    val native: Map3d,
    val rpm: List<Double>,
    val intakeC: List<Double>,
    val loads: List<List<Double>>,
    private val rpmInColumns: Boolean,
) {
    fun withLoads(updated: List<List<Double>>): Map3d {
        val z = if (rpmInColumns) {
            Array(intakeC.size) { t -> Array(rpm.size) { r -> updated[t][r] } }
        } else {
            Array(rpm.size) { r -> Array(intakeC.size) { t -> updated[t][r] } }
        }
        return Map3d(native.xAxis, native.yAxis, z)
    }

    val identity: String get() = identityOf(definition, native)
}

class Ds1Ceiling(val definition: TableDefinition, val native: Map3d, val mbar: Double) {
    val identity: String get() = identityOf(definition, native)
}

/** The boost limit maps of the open file, and why any of them cannot be used. */
class Ds1LimitFile(
    val boost: Map<Pair<Ds1Fuel, Int>, Ds1BoostTable>,
    val load: Map<Pair<Ds1Fuel, Int>, Ds1LoadTable>,
    val compressor: Map<Pair<Ds1Fuel, Int>, Ds1LoadTable>,
    private val problems: Map<Slot, String>,
    val ceiling: Resolved<Ds1Ceiling>,
    /** A stock definition: one table of each, no map switches and one fuel. */
    val stock: Boolean,
) {
    data class Slot(val symbol: String, val fuel: Ds1Fuel, val mapSwitch: Int)

    val fuels: List<Ds1Fuel> get() = if (stock) listOf(Ds1Fuel.GASOLINE) else Ds1Fuel.entries

    /** The map switches the file has a boost or load limit for; a stock file's tables stand as switch 0. */
    val switches: List<Int> get() = (boost.keys + load.keys).map { it.second }.distinct().sorted()

    /** Why the [symbol] map of this fuel and switch cannot be used, or null when it can. */
    fun problem(symbol: String, fuel: Ds1Fuel, mapSwitch: Int): String? =
        problems[Slot(symbol, fuel, mapSwitch)]
            ?: (if (stock) "$symbol is not in this definition"
            else "Map switch $mapSwitch ${fuel.label}: $symbol is not in this definition").takeUnless {
                (fuel to mapSwitch) in when (symbol) {
                    BOOST -> boost
                    LOAD -> load
                    else -> compressor
                }
            }

    /** Whether the definition holds [symbol] for any fuel and switch, usable or not. */
    fun holds(symbol: String): Boolean =
        problems.keys.any { it.symbol == symbol } || when (symbol) {
            BOOST -> boost.isNotEmpty()
            LOAD -> load.isNotEmpty()
            else -> compressor.isNotEmpty()
        }

    companion object {
        const val BOOST = "KFVNTUXS"
        const val LOAD = "KFRLXTSRN"
        const val COMPRESSOR = "KFVVTVATU"
        const val CEILING = "PVDSRXABS"
        const val SWITCH_COUNT = 10

        private val SWITCHED = Regex("""^\s*($BOOST|$LOAD|$COMPRESSOR)\s+(Gasoline|Ethanol)\s+([0-9])(?![0-9])""")

        /** A stock table: the symbol its description starts with, with no fuel and switch after it. */
        private val SINGLE = Regex("""^\s*($BOOST|$LOAD|$COMPRESSOR)(?![A-Za-z0-9_])(?!\s+(Gasoline|Ethanol))""")

        /**
         * The switched maps are recognised by the symbol, fuel and switch their description starts with. A definition
         * with no switched boost or load limit is a stock one, and its single tables are taken.
         */
        fun resolve(tables: List<Pair<TableDefinition, Map3d>>): Ds1LimitFile {
            val switched = tables.mapNotNull { pair ->
                val match = SWITCHED.find(pair.first.tableDescription) ?: return@mapNotNull null
                val (symbol, fuel, index) = match.destructured
                Slot(symbol, Ds1Fuel.entries.first { it.label == fuel }, index.toInt()) to pair
            }
            val stock = switched.none { it.first.symbol != COMPRESSOR }
            val found = if (!stock) switched else tables.mapNotNull { pair ->
                val symbol = SINGLE.find(pair.first.tableDescription)?.groupValues?.get(1) ?: return@mapNotNull null
                Slot(symbol, Ds1Fuel.GASOLINE, 0) to pair
            }
            val boost = mutableMapOf<Pair<Ds1Fuel, Int>, Ds1BoostTable>()
            val load = mutableMapOf<Pair<Ds1Fuel, Int>, Ds1LoadTable>()
            val compressor = mutableMapOf<Pair<Ds1Fuel, Int>, Ds1LoadTable>()
            val problems = mutableMapOf<Slot, String>()
            val aliased = found.groupBy { it.second.first.zAxis.address }
                .values.filter { group -> group.map { it.first }.distinct().size > 1 }
                .flatMap { group -> group.map { it.first } }.toSet()
            for ((slot, entries) in found.groupBy({ it.first }, { it.second })) {
                val where = if (stock) slot.symbol else "Map switch ${slot.mapSwitch} ${slot.fuel.label}: ${slot.symbol}"
                if (entries.size > 1) {
                    problems[slot] = "$where is in this definition more than once"
                    continue
                }
                if (slot in aliased) {
                    problems[slot] = "$where shares its bytes with another map switch"
                    continue
                }
                val (definition, map) = entries.single()
                val grid = grid(map)
                val named = stock || definition.tableName.trim().endsWith("${slot.fuel.label} ${slot.mapSwitch}")
                if (!named || grid == null || !hasUnit(slot.symbol, definition)) {
                    problems[slot] = "$where is not the table the definition names"
                    continue
                }
                val key = slot.fuel to slot.mapSwitch
                if (slot.symbol == BOOST) {
                    boost[key] = Ds1BoostTable(
                        definition, map, grid.rpm, grid.other,
                        List(grid.rpm.size) { r -> List(grid.other.size) { a -> grid.value(map, r, a) } },
                        grid.rpmInColumns
                    )
                } else {
                    (if (slot.symbol == LOAD) load else compressor)[key] = Ds1LoadTable(
                        definition, map, grid.rpm, grid.other,
                        List(grid.other.size) { t -> List(grid.rpm.size) { r -> grid.value(map, r, t) } },
                        grid.rpmInColumns
                    )
                }
            }
            return Ds1LimitFile(boost, load, compressor, problems, resolveCeiling(tables), stock)
        }

        private class Grid(val rpm: List<Double>, val other: List<Double>, val rpmInColumns: Boolean) {
            fun value(map: Map3d, rpmIndex: Int, otherIndex: Int): Double =
                if (rpmInColumns) map.zAxis[otherIndex][rpmIndex] else map.zAxis[rpmIndex][otherIndex]
        }

        /** Engine speed on whichever axis reaches higher; the other is a temperature or an ambient pressure. */
        private fun grid(map: Map3d): Grid? {
            if (map.zAxis.size < 2 || map.zAxis[0].size < 2 || map.yAxis.size != map.zAxis.size ||
                map.xAxis.size != map.zAxis[0].size || map.zAxis.any { row -> row.any { !it.isFinite() } }
            ) return null
            val rpmInColumns = map.xAxis.max() > map.yAxis.max()
            val rpm = (if (rpmInColumns) map.xAxis else map.yAxis).toList()
            val other = (if (rpmInColumns) map.yAxis else map.xAxis).toList()
            if (!isAscending(rpm) || !isAscending(other) || rpm.last() < 2000.0) return null
            return Grid(rpm, other, rpmInColumns)
        }

        private fun hasUnit(symbol: String, definition: TableDefinition): Boolean {
            val unit = definition.zAxis.unit.trim()
            return if (symbol == LOAD) unit == "%" else unit == "" || unit == "-" || unit == "--"
        }

        private fun resolveCeiling(tables: List<Pair<TableDefinition, Map3d>>): Resolved<Ds1Ceiling> {
            val found = tables.filter { (d, _) ->
                Regex("""^\s*$CEILING\b""").containsMatchIn(d.tableDescription)
            }
            if (found.isEmpty()) return Resolved.Absent
            if (found.size > 1) return Resolved.Unusable("$CEILING is in this definition more than once")
            val (definition, map) = found.single()
            val value = map.zAxis.singleOrNull()?.singleOrNull()
            if (value == null || !value.isFinite() || !definition.zAxis.unit.equals("hPa", ignoreCase = true)) {
                return Resolved.Unusable("$CEILING in this definition is not a pressure")
            }
            return Resolved.Found(Ds1Ceiling(definition, map, value))
        }
    }
}

/**
 * What the request and load are worked out at. [pbrintsMbar] is null when none is known: no load is shown then.
 */
data class Ds1Conditions(val baroMbar: Double, val fupsrls: Double, val pbrintsMbar: Double?) {
    /** MED17 FR BGRLSOL (l.181930-181948), at full load: rl = (ps - pbrints_w) * fupsrls_w. */
    fun loadAt(absoluteMbar: Double): Double? {
        val pbrints = pbrintsMbar ?: return null
        if (!fupsrls.isFinite() || fupsrls <= 0.0 || !pbrints.isFinite()) return null
        return (absoluteMbar - pbrints) * fupsrls
    }

    /** The boost (mbar absolute) a load takes: [loadAt] turned round. */
    fun mbarFor(loadPct: Double): Double? {
        val pbrints = pbrintsMbar ?: return null
        if (!fupsrls.isFinite() || fupsrls <= 0.0 || !pbrints.isFinite()) return null
        return loadPct / fupsrls + pbrints
    }
}

/** One thing done to a map switch's boost limit, in the order it was done. */
sealed interface BoostStep {
    /** The whole table scaled until its highest sea-level boost is [mbar] absolute: its shape stays. */
    data class Fill(val mbar: Double) : BoostStep

    /** One cell set by hand; a later fill scales it with the rest. */
    data class Cell(val rpm: Double, val ambientMbar: Double, val ratio: Double) : BoostStep
}

/** The tuner's entries for one map switch. */
data class Ds1SwitchEdits(val steps: List<BoostStep> = emptyList()) {
    val isEmpty: Boolean get() = steps.isEmpty()

    /** [mbar] in place of a fill that was the last thing done: a boost being typed fills once. */
    fun filled(mbar: Double?): Ds1SwitchEdits {
        val kept = if (steps.lastOrNull() is BoostStep.Fill) steps.dropLast(1) else steps
        return Ds1SwitchEdits(if (mbar == null) kept else kept + BoostStep.Fill(mbar))
    }
}

/** One fuel of the picked switch as the page shows it. */
data class Ds1FuelView(
    val fuel: Ds1Fuel,
    val boost: Ds1BoostTable?,
    /** The boost limit as it would be written; `[rpm][ambient]` */
    val ratios: List<List<Double>>,
    val changed: Set<Pair<Int, Int>>,
    /** The file's sea-level boost (mbar absolute) over the boost table's engine speeds: what the chart calls the request. */
    val fileMbar: List<Double>,
    /** The same as it would be written. */
    val requestMbar: List<Double>,
)

/**
 * A limit the write lifts, by its highest value before and after. A load or compressor-outlet limit is one fuel's and
 * one map switch's table; the ceiling is nobody's.
 */
data class Ds1Lift(
    val name: String,
    val before: Double,
    val after: Double,
    val fuel: Ds1Fuel? = null,
    val mapSwitch: Int? = null,
)

data class Ds1Proposal(
    val fuels: List<Ds1FuelView>,
    val lifts: List<Ds1Lift>,
    /** PVDSRXABS as it would be written, and whether it was raised by the page rather than typed. */
    val ceilingMbar: Double?,
    val ceilingRaised: Boolean,
    /** The highest boost asked for that PVDSRXABS holds back, or null. */
    val cappedByCeiling: Double?,
    /** The highest sea-level boost of an engine speed the write changes, on any switch it writes. */
    val changedBoostMbar: Double?,
    /**
     * On a stock file, the most full pedal asks for under the limit where the write changes it; null where the file is
     * switched or does not say.
     */
    val fullPedalMbar: Double?,
    /** Limits that could not be checked or lifted. */
    val warnings: List<String>,
    val writes: List<MapWrite>,
    val refusal: String?,
)

object Ds1LimitCalculator {

    const val SEA_LEVEL_MBAR = 1013.0

    /** The sea-level boost (mbar absolute) of each engine speed of [table]'s [ratios]. */
    fun seaLevelMbar(table: Ds1BoostTable, ratios: List<List<Double>> = table.ratios): List<Double> =
        table.rpm.indices.map { table.mbarAt(ratios, it, SEA_LEVEL_MBAR) }

    /** [table]'s ratios with [steps] done to them in order, not yet rounded to what the file stores. */
    fun ratios(table: Ds1BoostTable, steps: List<BoostStep>): List<List<Double>> = steps.fold(table.ratios) { grid, step ->
        when (step) {
            is BoostStep.Fill -> {
                val peak = seaLevelMbar(table, grid).max()
                // A table that already reads this number, to the whole mbar it is shown in, is left as it is.
                if (peak <= 0.0 || !step.mbar.isFinite() || abs(peak - step.mbar) < 0.5) grid else grid.map { row -> row.map { it * step.mbar / peak } }
            }
            is BoostStep.Cell -> {
                val r = table.rpm.indexOf(step.rpm)
                val a = table.ambientMbar.indexOf(step.ambientMbar)
                if (r < 0 || a < 0) grid
                else grid.mapIndexed { i, row -> if (i != r) row else row.mapIndexed { j, value -> if (j == a) step.ratio else value } }
            }
        }
    }

    fun propose(
        file: Ds1LimitFile,
        picked: Int,
        edits: Ds1SwitchEdits,
        ceilingEdit: Double?,
        allSwitches: Boolean,
        conditions: Ds1Conditions,
        storage: ValueStorage,
        fullPedal: Ds1FullPedal? = null,
    ): Ds1Proposal {
        var refusal: String? = null
        fun refuse(reason: String) {
            if (refusal == null) refusal = reason
        }
        val warnings = LinkedHashSet<String>()
        val targets = if (allSwitches && !file.stock) (0 until Ds1LimitFile.SWITCH_COUNT).toList() else listOf(picked)
        val writes = mutableListOf<MapWrite>()
        val lifts = mutableListOf<Ds1Lift>()
        val lead = file.boost[Ds1Fuel.GASOLINE to picked]
        var changedMax: Double? = null
        var raisedMax: Double? = null
        // What leaves the picked switch as it is leaves every switch as it is.
        val changesPicked = file.fuels.any { fuel ->
            val table = file.boost[fuel to picked] ?: return@any true
            stored(table, ratios(table, edits.steps), storage) {} != table.ratios
        }

        for (switch in if (changesPicked) targets else listOf(picked)) {
            for (fuel in file.fuels) {
                if (edits.isEmpty) continue
                val table = file.boost[fuel to switch]
                val problem = file.problem(Ds1LimitFile.BOOST, fuel, switch)
                if (table == null || problem != null) {
                    refuse(problem ?: "${Ds1LimitFile.BOOST} is not in this definition")
                    continue
                }
                if (lead != null && edits.steps.any { it is BoostStep.Cell } &&
                    (table.rpm != lead.rpm || table.ambientMbar != lead.ambientMbar)
                ) {
                    refuse("Map switch $switch ${fuel.label}: ${Ds1LimitFile.BOOST} is on other axes than map switch $picked")
                    continue
                }
                val asked = ratios(table, edits.steps)
                val written = stored(table, asked, storage, ::refuse)
                if (written == table.ratios) continue
                writes += table.definition to table.withRatios(written)
                val before = seaLevelMbar(table)
                val typed = seaLevelMbar(table, asked)
                table.rpm.indices.filter { abs(typed[it] - before[it]) > 1e-6 }.maxOfOrNull { typed[it] }
                    ?.let { changedMax = maxOf(changedMax ?: 0.0, it) }
                // The limits have to hold what the file will ask for, which the storing may round above what was typed.
                val after = seaLevelMbar(table, written)
                // Only an engine speed that asks for more can need a limit lifted.
                val raised = table.rpm.indices.filter { after[it] > before[it] + 1e-6 }
                if (raised.isEmpty()) continue
                raisedMax = maxOf(raisedMax ?: 0.0, raised.maxOf { after[it] })
                lift(file, Ds1LimitFile.LOAD, "Load limit", fuel, switch, table, before, after, storage, writes, lifts, warnings, ::refuse) { mbar ->
                    val load = conditions.loadAt(mbar)
                    if (load == null) warnings += "No pbrints, so the load limit is not checked"
                    load?.let { it to it * CalibrationDefaults.MED17_LOAD_LIMIT_MARGIN }
                }
                lift(file, Ds1LimitFile.COMPRESSOR, "Compressor-outlet limit", fuel, switch, table, before, after, storage, writes, lifts, warnings, ::refuse) { mbar ->
                    val ratio = mbar / SEA_LEVEL_MBAR
                    ratio to ratio + CalibrationDefaults.MED17_COMPRESSOR_RATIO_MARGIN
                }
            }
        }

        val ceiling = file.ceiling.valueOrNull()
        var ceilingMbar = ceiling?.mbar
        var raisedCeiling = false
        if (ceiling != null) {
            val z = ceiling.definition.zAxis
            val range = storage.range(z)
            val asked = raisedMax
            if (ceilingEdit != null) {
                if (!ceilingEdit.isFinite() ||
                    (range != null && (ceilingEdit < range.start || ceilingEdit > range.endInclusive))
                ) {
                    refuse("${Ds1LimitFile.CEILING} stores ${whole(range?.start ?: 0.0)} to ${whole(range?.endInclusive ?: 0.0)} mbar")
                } else {
                    ceilingMbar = storage.stored(z, ceilingEdit)
                }
            } else if (asked != null && asked > ceiling.mbar + 1e-6) {
                val next = firstStorable(ceiling, asked, storage)
                if (next == null) {
                    refuse("${Ds1LimitFile.CEILING} cannot store ${whole(Math.ceil(asked - 1e-6))} mbar")
                } else {
                    ceilingMbar = next
                    raisedCeiling = true
                }
            }
            val value = ceilingMbar!!
            if (differs(value, ceiling.mbar)) {
                writes += ceiling.definition to Map3d(ceiling.native.xAxis, ceiling.native.yAxis, arrayOf(arrayOf(value)))
                if (value > ceiling.mbar) lifts += Ds1Lift("Ceiling", ceiling.mbar, value)
            }
        }
        (file.ceiling as? Resolved.Unusable)?.let { if (ceilingEdit != null) refuse(it.reason) }

        val views = file.fuels.map { fuel ->
            val boost = file.boost[fuel to picked]
            val grid = boost?.let { stored(it, ratios(it, edits.steps), storage) {} }.orEmpty()
            val changed = buildSet {
                grid.forEachIndexed { r, row -> row.forEachIndexed { a, value -> if (value != boost!!.ratios[r][a]) add(r to a) } }
            }
            Ds1FuelView(
                fuel, boost, grid, changed,
                boost?.let { seaLevelMbar(it) }.orEmpty(), boost?.let { seaLevelMbar(it, grid) }.orEmpty(),
            )
        }

        val capped = raisedMax?.takeIf { asked -> ceilingMbar != null && asked > ceilingMbar!! + 1e-6 }
        val underPedal = lead?.takeIf { file.stock && fullPedal != null }
            ?.let { askedAtFullPedal(it, ratios(it, edits.steps), fullPedal!!, conditions) }
        return Ds1Proposal(
            views, lifts, ceilingMbar, raisedCeiling, capped, changedMax, underPedal, warnings.toList(),
            writes, refusal
        )
    }

    /**
     * The most the ECU asks for at full pedal where [ratios] move the limit: the lower of the limit and what full pedal
     * asks, at the engine speeds of both.
     */
    private fun askedAtFullPedal(
        table: Ds1BoostTable,
        ratios: List<List<Double>>,
        fullPedal: Ds1FullPedal,
        conditions: Ds1Conditions,
    ): Double? {
        val before = seaLevelMbar(table)
        val after = seaLevelMbar(table, ratios)
        return (table.rpm + fullPedal.rpm).mapNotNull { rpm ->
            val limit = interpolate(table.rpm, after, rpm)
            if (abs(limit - interpolate(table.rpm, before, rpm)) <= 1e-6) return@mapNotNull null
            // Without the request at that speed the limit stands for it.
            minOf(limit, fullPedal.mbarAt(rpm, conditions) ?: limit)
        }.maxOrNull()
    }

    /** [asked] as the file stores it. A cell nothing was done to keeps its own value. */
    private fun stored(
        table: Ds1BoostTable,
        asked: List<List<Double>>,
        storage: ValueStorage,
        refuse: (String) -> Unit,
    ): List<List<Double>> {
        val z = table.definition.zAxis
        val range = storage.range(z)
        return asked.mapIndexed { r, row ->
            row.mapIndexed { a, ratio ->
                val original = table.ratios[r][a]
                if (abs(ratio - original) <= 1e-9) original
                else if (!ratio.isFinite() || (range != null && (ratio < range.start || ratio > range.endInclusive))) {
                    refuse(
                        "${table.definition.tableName}: ${whole(ratio * SEA_LEVEL_MBAR)} mbar is more than its " +
                            "${whole((range?.endInclusive ?: 0.0) * SEA_LEVEL_MBAR)} mbar"
                    )
                    ratio
                } else storage.stored(z, ratio)
            }
        }
    }

    /**
     * Lifts the [symbol] limit of this fuel and switch where the raised boost needs more than its cool rows allow: every
     * cell by one factor, so the rows that pull back when it is hot keep their distance. An engine speed's cool rows are
     * the ones that allow the most there. [need] gives what a boost needs and what to lift to.
     */
    private fun lift(
        file: Ds1LimitFile,
        symbol: String,
        name: String,
        fuel: Ds1Fuel,
        switch: Int,
        boost: Ds1BoostTable,
        before: List<Double>,
        after: List<Double>,
        storage: ValueStorage,
        writes: MutableList<MapWrite>,
        lifts: MutableList<Ds1Lift>,
        warnings: MutableSet<String>,
        refuse: (String) -> Unit,
        need: (Double) -> Pair<Double, Double>?,
    ) {
        if (!file.holds(symbol)) {
            // Not every engine has a compressor-outlet limit for each switch; a load limit every file has.
            if (symbol == Ds1LimitFile.LOAD) warnings += "${Ds1LimitFile.LOAD} is not in this definition"
            return
        }
        val table = file.load.takeIf { symbol == Ds1LimitFile.LOAD }?.get(fuel to switch)
            ?: file.compressor.takeIf { symbol == Ds1LimitFile.COMPRESSOR }?.get(fuel to switch)
        if (table == null) {
            warnings += file.problem(symbol, fuel, switch) ?: "$symbol is not in this definition"
            return
        }
        var factor = 1.0
        for (rpm in bends(table, boost)) {
            val asked = interpolate(boost.rpm, after, rpm)
            if (asked <= interpolate(boost.rpm, before, rpm) + 1e-6) continue
            val (needed, target) = need(asked) ?: continue
            val cool = table.loads.maxOf { interpolate(table.rpm, it, rpm) }
            if (cool > 0.0 && needed > cool + 1e-9) factor = maxOf(factor, target / cool)
        }
        if (factor <= 1.0) return
        val z = table.definition.zAxis
        val range = storage.range(z)
        val lifted = table.loads.map { row ->
            row.map { value ->
                val scaled = value * factor
                if (range != null && scaled > range.endInclusive) {
                    refuse("${table.definition.tableName} stores up to ${twoDecimals(range.endInclusive)}, the boost needs ${twoDecimals(scaled)}")
                    scaled
                } else maxOf(value, storage.stored(z, scaled))
            }
        }
        writes += table.definition to table.withLoads(lifted)
        lifts += Ds1Lift(name, table.loads.maxOf { it.max() }, lifted.maxOf { it.max() }, fuel, switch)
    }

    /**
     * The engine speeds where the boost or the most [table] allows bends: between two of them both are straight, so a
     * boost over the limit anywhere is over it at one of these. The ECU reads each table on its own axis.
     */
    private fun bends(table: Ds1LoadTable, boost: Ds1BoostTable): List<Double> {
        val crossings = (0 until table.rpm.lastIndex).flatMap { r ->
            table.loads.flatMap { one ->
                table.loads.mapNotNull { other ->
                    val low = one[r] - other[r]
                    val high = one[r + 1] - other[r + 1]
                    if (low * high >= 0.0) null else table.rpm[r] + (table.rpm[r + 1] - table.rpm[r]) * low / (low - high)
                }
            }
        }
        return boost.rpm + table.rpm + crossings
    }

    /** The first value PVDSRXABS can store that is not below [mbar], or null when it cannot store that much. */
    private fun firstStorable(ceiling: Ds1Ceiling, mbar: Double, storage: ValueStorage): Double? {
        val z = ceiling.definition.zAxis
        val range = storage.range(z) ?: return storage.stored(z, mbar)
        if (mbar > range.endInclusive) return null
        val zero = storage.decodeRaw(z, 0)
        val step = storage.decodeRaw(z, 1) - zero
        if (step <= 0.0) return null
        var raw = Math.ceil((mbar - zero) / step - 1e-6).toLong()
        while (storage.decodeRaw(z, raw) < mbar - 1e-9) raw++
        while (raw > 0 && storage.decodeRaw(z, raw - 1) >= mbar - 1e-9) raw--
        return storage.decodeRaw(z, raw).takeIf { it <= range.endInclusive }
    }

    private fun whole(value: Double) = String.format(Locale.ROOT, "%.0f", value)

    private fun twoDecimals(value: Double) = String.format(Locale.ROOT, "%.2f", value)
}
