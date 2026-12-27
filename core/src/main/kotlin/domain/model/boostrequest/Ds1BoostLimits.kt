package domain.model.boostrequest

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import java.util.Locale

/*
 * Boost Request on a DS1 (MED17) file: each map switch holds its own limits for Gasoline and Ethanol.
 * (MED17 FR: me7-internal med17/Funktionsrahmen_MED17.1.62_audiR5TFSI_EA855EVOSPORT.txt)
 *  - KFVNTUXS, the turbo's speed limit: a pressure ratio over engine speed and ambient pressure
 *    (l.112943-112946, l.112974, l.113013-113016). The boost asked for is this ratio times ambient pressure.
 *  - KFRLXTSRN, the thermal and knock limit of the load over engine speed and intake temperature
 *    (l.180558-180575, l.180693-180695).
 *  - PVDSRXABS, the highest absolute boost allowed at all (l.180650-180674, l.180725-180727).
 * KFVVTVATU, the compressor outlet temperature limit (l.112934-112940), can still hold boost below all
 * three; the page never writes it.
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

/** KFRLXTSRN of one fuel and map switch: `loads[intake][rpm]`. */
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

/** The switched limit maps of the open file, and why any of them cannot be used. */
class Ds1LimitFile(
    val boost: Map<Pair<Ds1Fuel, Int>, Ds1BoostTable>,
    val load: Map<Pair<Ds1Fuel, Int>, Ds1LoadTable>,
    private val problems: Map<Slot, String>,
    val ceiling: Resolved<Ds1Ceiling>,
) {
    data class Slot(val symbol: String, val fuel: Ds1Fuel, val mapSwitch: Int)

    /** The map switches the file has a boost or load limit for. */
    val switches: List<Int> get() = (boost.keys + load.keys).map { it.second }.distinct().sorted()

    /** Why the [symbol] map of this fuel and switch cannot be used, or null when it can. */
    fun problem(symbol: String, fuel: Ds1Fuel, mapSwitch: Int): String? =
        problems[Slot(symbol, fuel, mapSwitch)]
            ?: "Map switch $mapSwitch ${fuel.label}: $symbol is not in this definition".takeUnless {
                if (symbol == BOOST) (fuel to mapSwitch) in boost else (fuel to mapSwitch) in load
            }

    companion object {
        const val BOOST = "KFVNTUXS"
        const val LOAD = "KFRLXTSRN"
        const val CEILING = "PVDSRXABS"
        const val SWITCH_COUNT = 10

        private val SWITCHED = Regex("""^\s*($BOOST|$LOAD)\s+(Gasoline|Ethanol)\s+([0-9])(?![0-9])""")

        /** The switched maps are recognised by the symbol, fuel and switch their description starts with. */
        fun resolve(tables: List<Pair<TableDefinition, Map3d>>): Ds1LimitFile {
            val found = tables.mapNotNull { pair ->
                val match = SWITCHED.find(pair.first.tableDescription) ?: return@mapNotNull null
                val (symbol, fuel, index) = match.destructured
                Slot(symbol, Ds1Fuel.entries.first { it.label == fuel }, index.toInt()) to pair
            }
            val boost = mutableMapOf<Pair<Ds1Fuel, Int>, Ds1BoostTable>()
            val load = mutableMapOf<Pair<Ds1Fuel, Int>, Ds1LoadTable>()
            val problems = mutableMapOf<Slot, String>()
            val aliased = found.groupBy { it.second.first.zAxis.address }
                .values.filter { group -> group.map { it.first }.distinct().size > 1 }
                .flatMap { group -> group.map { it.first } }.toSet()
            for ((slot, entries) in found.groupBy({ it.first }, { it.second })) {
                val where = "Map switch ${slot.mapSwitch} ${slot.fuel.label}: ${slot.symbol}"
                if (entries.size > 1) {
                    problems[slot] = "$where is in this definition more than once"
                    continue
                }
                if (slot in aliased) {
                    problems[slot] = "$where shares its bytes with another map switch"
                    continue
                }
                val (definition, map) = entries.single()
                val title = "${slot.fuel.label} ${slot.mapSwitch}"
                val grid = grid(map)
                if (!definition.tableName.trim().endsWith(title) || grid == null || !hasUnit(slot.symbol, definition)) {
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
                    load[key] = Ds1LoadTable(
                        definition, map, grid.rpm, grid.other,
                        List(grid.other.size) { t -> List(grid.rpm.size) { r -> grid.value(map, r, t) } },
                        grid.rpmInColumns
                    )
                }
            }
            return Ds1LimitFile(boost, load, problems, resolveCeiling(tables))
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
}

/** The tuner's entries for one map switch: boost by engine speed, load limit by intake temperature and speed. */
data class Ds1SwitchEdits(
    val boost: Map<Double, Double> = emptyMap(),
    val load: Map<Pair<Double, Double>, Double> = emptyMap(),
) {
    val isEmpty: Boolean get() = boost.isEmpty() && load.isEmpty()
}

/** One fuel of the picked switch as the page shows it. */
data class Ds1FuelView(
    val fuel: Ds1Fuel,
    val boost: Ds1BoostTable?,
    val load: Ds1LoadTable?,
    /** The boost the file asks for at this ambient pressure, over the boost table's engine speeds. */
    val fileMbar: List<Double>,
    /** The same with the entries in it. */
    val requestMbar: List<Double>,
    /** Load limit as it would be written; `[intake][rpm]` */
    val loads: List<List<Double>>,
    val changedLoads: Set<Pair<Int, Int>>,
    /** Load limit cells below the load the request takes; empty when that load is unknown. */
    val cappingLoads: Set<Pair<Int, Int>>,
)

data class Ds1Proposal(
    val fuels: List<Ds1FuelView>,
    val changedBoostRows: Set<Int>,
    /** The ratio stored for each engine speed of the picked switch: the entry's, else the gasoline file's at ambient. */
    val ratios: List<Double>,
    /** PVDSRXABS as it would be written, and whether it was raised by the page rather than typed. */
    val ceilingMbar: Double?,
    val ceilingRaised: Boolean,
    /** The highest boost asked for that PVDSRXABS holds back, or null. */
    val cappedByCeiling: Double?,
    /** The highest boost in a cell the write changes, on any switch it writes, at this ambient pressure. */
    val changedBoostMbar: Double?,
    val writes: List<MapWrite>,
    val refusal: String?,
)

object Ds1LimitCalculator {

    /** Whether [mbar] typed at [rpm] changes either fuel of [mapSwitch] at this ambient pressure. */
    fun changesBoost(
        file: Ds1LimitFile,
        mapSwitch: Int,
        rpm: Double,
        mbar: Double,
        baroMbar: Double,
        storage: ValueStorage,
    ): Boolean = Ds1Fuel.entries.any { fuel ->
        val table = file.boost[fuel to mapSwitch] ?: return@any false
        val r = table.rpm.indexOf(rpm)
        r >= 0 && rowWith(table, r, mbar, baroMbar, storage) {} != table.ratios[r]
    }

    fun propose(
        file: Ds1LimitFile,
        picked: Int,
        entries: Ds1SwitchEdits,
        ceilingEdit: Double?,
        allSwitches: Boolean,
        conditions: Ds1Conditions,
        storage: ValueStorage,
    ): Ds1Proposal {
        var refusal: String? = null
        fun refuse(reason: String) {
            if (refusal == null) refusal = reason
        }
        val baroOk = conditions.baroMbar.isFinite() && conditions.baroMbar > 0.0
        if (!baroOk) refuse("Enter the ambient pressure as a number")
        val baro = if (baroOk) conditions.baroMbar else 1.0
        // An entry that changes neither fuel of the picked switch asks for nothing, on no map switch.
        val edits = entries.copy(
            boost = entries.boost.filter { (rpm, mbar) -> changesBoost(file, picked, rpm, mbar, baro, storage) }
        )

        val targets = if (allSwitches) (0 until Ds1LimitFile.SWITCH_COUNT).toList() else listOf(picked)
        val writes = mutableListOf<MapWrite>()

        val leadBoost = file.boost[Ds1Fuel.GASOLINE to picked]
        val leadLoad = file.load[Ds1Fuel.GASOLINE to picked]
        // Every target must be there, on the same axes as the switch the entries were made on.
        for (switch in targets) {
            for (fuel in Ds1Fuel.entries) {
                if (edits.boost.isNotEmpty()) {
                    val table = file.boost[fuel to switch]
                    val problem = file.problem(Ds1LimitFile.BOOST, fuel, switch)
                    if (problem != null) refuse(problem)
                    else if (leadBoost != null && (table!!.rpm != leadBoost.rpm || table.ambientMbar != leadBoost.ambientMbar)) {
                        refuse("Map switch $switch ${fuel.label}: ${Ds1LimitFile.BOOST} is on other axes than map switch $picked")
                    }
                }
                if (edits.load.isNotEmpty()) {
                    val table = file.load[fuel to switch]
                    val problem = file.problem(Ds1LimitFile.LOAD, fuel, switch)
                    if (problem != null) refuse(problem)
                    else if (leadLoad != null && (table!!.rpm != leadLoad.rpm || table.intakeC != leadLoad.intakeC)) {
                        refuse("Map switch $switch ${fuel.label}: ${Ds1LimitFile.LOAD} is on other axes than map switch $picked")
                    }
                }
            }
        }

        var requestedMax: Double? = null
        var changedMax: Double? = null
        for (switch in targets) {
            for (fuel in Ds1Fuel.entries) {
                val boost = file.boost[fuel to switch]
                if (boost != null && edits.boost.isNotEmpty()) {
                    val ratios = boost.ratios.mapIndexed { r, row ->
                        val typed = edits.boost[boost.rpm[r]] ?: return@mapIndexed row
                        rowWith(boost, r, typed, baro, storage, ::refuse).also {
                            if (it != row) {
                                requestedMax = maxOf(requestedMax ?: typed, typed)
                                // A changed row is flat: one ratio over every ambient pressure. The file's count may
                                // lie just under what was typed.
                                val mbar = maxOf(typed, it.first() * baro)
                                changedMax = maxOf(changedMax ?: mbar, mbar)
                            }
                        }
                    }
                    if (ratios != boost.ratios) writes += boost.definition to boost.withRatios(ratios)
                }
                val load = file.load[fuel to switch]
                if (load != null && edits.load.isNotEmpty()) {
                    val (loads, changed) = loadsWith(load, edits, storage, ::refuse)
                    if (changed.isNotEmpty()) writes += load.definition to load.withLoads(loads)
                }
            }
        }

        val ceiling = file.ceiling.valueOrNull()
        var ceilingMbar = ceiling?.mbar
        var raised = false
        if (ceiling != null) {
            val z = ceiling.definition.zAxis
            val range = storage.range(z)
            val asked = requestedMax
            if (ceilingEdit != null) {
                if (!ceilingEdit.isFinite() ||
                    (range != null && (ceilingEdit < range.start || ceilingEdit > range.endInclusive))
                ) {
                    refuse("${Ds1LimitFile.CEILING} stores ${whole(range?.start ?: 0.0)} to ${whole(range?.endInclusive ?: 0.0)} mbar")
                } else {
                    ceilingMbar = storage.stored(z, ceilingEdit)
                }
            } else if (asked != null && asked > ceiling.mbar) {
                val next = firstStorable(ceiling, asked, storage)
                if (next == null) {
                    refuse("${Ds1LimitFile.CEILING} cannot store ${whole(asked)} mbar")
                } else {
                    ceilingMbar = next
                    raised = true
                }
            }
            val value = ceilingMbar!!
            if (differs(value, ceiling.mbar)) {
                writes += ceiling.definition to Map3d(ceiling.native.xAxis, ceiling.native.yAxis, arrayOf(arrayOf(value)))
            }
        }
        (file.ceiling as? Resolved.Unusable)?.let { if (ceilingEdit != null) refuse(it.reason) }

        val views = Ds1Fuel.entries.map { fuel ->
            val boost = file.boost[fuel to picked]
            val fileMbar = boost?.rpm?.indices?.map { boost.mbarAt(boost.ratios, it, baro) }.orEmpty()
            val request = boost?.rpm?.indices?.map { edits.boost[boost.rpm[it]] ?: fileMbar[it] }.orEmpty()
            val load = file.load[fuel to picked]
            val (loads, changed) = load?.let { loadsWith(it, edits, storage) {} } ?: (emptyList<List<Double>>() to emptySet())
            val capping = if (load == null || boost == null) emptySet() else {
                val needed = load.rpm.map { rpm -> conditions.loadAt(interpolate(boost.rpm, request, rpm)) }
                buildSet {
                    loads.forEachIndexed { t, row ->
                        row.forEachIndexed { r, limit ->
                            val asked = needed[r]
                            if (asked != null && limit < asked - 1e-9) add(t to r)
                        }
                    }
                }
            }
            Ds1FuelView(fuel, boost, load, fileMbar, request, loads, changed, capping)
        }

        val lead = leadBoost
        val ratios = lead?.rpm?.indices?.map { r ->
            val typed = edits.boost[lead.rpm[r]] ?: return@map views.first().fileMbar[r] / baro
            interpolate(lead.ambientMbar, rowWith(lead, r, typed, baro, storage) {}, baro)
        }.orEmpty()
        val changedRows = lead?.rpm?.indices?.filter { r -> lead.rpm[r] in edits.boost }?.toSet().orEmpty()

        val capped = requestedMax?.takeIf { asked -> ceilingMbar != null && asked > ceilingMbar!! }
        return Ds1Proposal(views, changedRows, ratios, ceilingMbar, raised, capped, changedMax, writes, refusal)
    }

    /**
     * Row [r] of [table] once [mbar] is typed for it. A table that already asks for that boost, to the whole mbar
     * the page shows, keeps its bytes, also where its ratio leans over ambient pressure.
     */
    private fun rowWith(
        table: Ds1BoostTable,
        r: Int,
        mbar: Double,
        baro: Double,
        storage: ValueStorage,
        refuse: (String) -> Unit,
    ): List<Double> {
        val row = table.ratios[r]
        if (Math.round(table.mbarAt(table.ratios, r, baro)).toDouble() == mbar) return row
        val stored = storedRatio(table, mbar, baro, storage, refuse)
        return if (row.any { differs(it, stored) }) List(row.size) { stored } else row
    }

    private fun storedRatio(
        table: Ds1BoostTable,
        mbar: Double,
        baro: Double,
        storage: ValueStorage,
        refuse: (String) -> Unit,
    ): Double {
        val z = table.definition.zAxis
        val ratio = mbar / baro
        val range = storage.range(z)
        if (!ratio.isFinite() || (range != null && (ratio < range.start || ratio > range.endInclusive))) {
            refuse(
                "${table.definition.tableName}: ${whole(mbar)} mbar is more than its " +
                    "${whole((range?.endInclusive ?: 0.0) * baro)} mbar at this ambient pressure"
            )
            return ratio
        }
        return storage.stored(z, ratio)
    }

    /** [table] with the typed load limits in it, and which cells that changes. */
    private fun loadsWith(
        table: Ds1LoadTable,
        edits: Ds1SwitchEdits,
        storage: ValueStorage,
        refuse: (String) -> Unit,
    ): Pair<List<List<Double>>, Set<Pair<Int, Int>>> {
        val z = table.definition.zAxis
        val range = storage.range(z)
        val changed = mutableSetOf<Pair<Int, Int>>()
        val loads = table.loads.mapIndexed { t, row ->
            row.mapIndexed { r, original ->
                val typed = edits.load[table.intakeC[t] to table.rpm[r]] ?: return@mapIndexed original
                if (!typed.isFinite() || (range != null && (typed < range.start || typed > range.endInclusive))) {
                    refuse(
                        "${table.definition.tableName} stores ${whole(range?.start ?: 0.0)} to " +
                            "${whole(range?.endInclusive ?: 0.0)} % load"
                    )
                    changed += t to r
                    return@mapIndexed typed
                }
                val stored = storage.stored(z, typed)
                if (differs(stored, original)) {
                    changed += t to r
                    stored
                } else original
            }
        }
        return loads to changed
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
}
