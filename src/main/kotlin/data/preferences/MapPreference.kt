package data.preferences

import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.prefs.Preferences

open class MapPreference(
    private val tableTitlePreference: String,
    private val tableDescriptionPreference: String,
    private val tableUnitPreference: String
) {
    internal data class State(
        val title: String?,
        val description: String?,
        val unit: String?
    )

    private val prefs = Preferences.userNodeForPackage(MapPreference::class.java)

    /** The slot's stable id: its title-pref key. A car's record keys its assignments by it. */
    internal val id: String get() = tableTitlePreference

    private val _mapChanged = MutableSharedFlow<Pair<TableDefinition, Map3d>?>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val mapChanged: SharedFlow<Pair<TableDefinition, Map3d>?> = _mapChanged.asSharedFlow()

    init { MapPreferenceManager.add(this) }

    fun clear() {
        runCatching {
            prefs.remove(tableTitlePreference)
            prefs.remove(tableDescriptionPreference)
            prefs.remove(tableUnitPreference)
        }
        _mapChanged.tryEmit(null)
        MapPreferenceManager.notifyChanged()
    }

    fun getSelectedMap(): Pair<TableDefinition, Map3d>? {
        val mapList = BinParser.mapList.value
        val mapTitle = prefs.get(tableTitlePreference, "")
        val mapDescription = prefs.get(tableDescriptionPreference, "")
        val mapUnit = prefs.get(tableUnitPreference, "")

        if (mapTitle.isEmpty() && mapDescription.isEmpty()) return null

        val named = mapList.firstOrNull { (def, _) ->
            mapTitle == def.tableName && mapDescription == def.tableDescription && mapUnit == def.zAxis.unit
        } ?: return null
        return liveVariant(named, mapList)
    }

    fun setSelectedMap(tableDefinition: TableDefinition?) {
        if (tableDefinition != null) {
            prefs.put(tableTitlePreference, tableDefinition.tableName)
            prefs.put(tableDescriptionPreference, tableDefinition.tableDescription)
            prefs.put(tableUnitPreference, tableDefinition.zAxis.unit)
        } else {
            prefs.put(tableTitlePreference, "")
            prefs.put(tableDescriptionPreference, "")
            prefs.put(tableUnitPreference, "")
        }
        _mapChanged.tryEmit(getSelectedMap())
        MapPreferenceManager.notifyChanged()
    }

    internal fun snapshotState(): State = State(
        prefs.get(tableTitlePreference, null),
        prefs.get(tableDescriptionPreference, null),
        prefs.get(tableUnitPreference, null)
    )

    internal fun restoreState(state: State) {
        fun restore(key: String, value: String?) {
            if (value == null) prefs.remove(key) else prefs.put(key, value)
        }
        restore(tableTitlePreference, state.title)
        restore(tableDescriptionPreference, state.description)
        restore(tableUnitPreference, state.unit)
        _mapChanged.tryEmit(getSelectedMap())
        MapPreferenceManager.notifyChanged()
    }
}

/**
 * The table a selection shows in the loaded BIN.
 *
 * A selection names one table by (title, description, unit). Some XDFs define several
 * tables under one title over different storage, of which only one holds a real axis
 * in a given BIN: the 2019 551M XDF's 8-bit KFZW (load axis @0x100FF) and 16-bit KFZW
 * (@0x10032, 12 x 0xFFFF unused flash in the stock BIN). When the named table's
 * breakpoint axes are not usable in the BIN parsed now and a same-titled table of the
 * same unit has usable ones, the slot shows that variant. Deciding this when the map
 * is read, not when it is selected, keeps it right when a profile is applied before
 * the BIN's parse lands and when the user switches BIN afterwards.
 */
internal fun liveVariant(
    named: Pair<TableDefinition, Map3d>,
    mapList: List<Pair<TableDefinition, Map3d>>
): Pair<TableDefinition, Map3d> {
    if (hasUsableBreakpoints(named)) return named
    return mapList.firstOrNull { candidate ->
        candidate !== named &&
            candidate.first.tableName == named.first.tableName &&
            candidate.first.zAxis.unit.equals(named.first.zAxis.unit, ignoreCase = true) &&
            hasUsableBreakpoints(candidate)
    } ?: named
}

/**
 * True when every stored breakpoint axis of the table parsed non-empty, finite and
 * non-decreasing with a usable range (BinWriter accepts repeated native breakpoints,
 * so ties are allowed; all-equal values such as unused 0xFFFF flash are not).
 * Axes without storage or with a single point always count as usable.
 */
internal fun hasUsableBreakpoints(entry: Pair<TableDefinition, Map3d>): Boolean {
    val (def, map) = entry
    fun usable(axis: AxisDefinition?, values: Array<Double>): Boolean {
        if (axis == null || axis.address == 0 || axis.indexCount <= 1) return true
        if (values.isEmpty() || !values.all { it.isFinite() }) return false
        return (1 until values.size).all { values[it] >= values[it - 1] } && values.any { it > values[0] }
    }
    return usable(def.xAxis, map.xAxis) && usable(def.yAxis, map.yAxis)
}
