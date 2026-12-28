package domain.model.me7settings

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.CalibrationDefaults
import domain.port.BinWriteGateway
import kotlin.math.roundToInt

/** How the rev limit is enforced: the limiter's torque intervention, or no dwell above it. */
enum class CutBy { TORQUE, IGNITION }

/**
 * What the file says, never kept beside it. The ECU's raised limit applies over VNMX and TMOTNMX for TNMXH
 * (me7-raw.txt:127495-127505), so launch control is NMAX below NMAXOG.
 */
data class RevLimitState(
    /** The dwell map's last engine speed with an ignition cut, else NMAXOG with launch control, else NMAX. */
    val rev: Double?,
    val cutBy: CutBy,
    val launch: Boolean,
    val launchAt: Double?,
) {
    companion object {
        fun of(snapshot: SettingsSnapshot): RevLimitState {
            val nmax = snapshot.value("NMAX")
            val raised = snapshot.value("NMAXOG")
            val timer = snapshot.value("TNMXH")
            val launch = nmax != null && raised != null && timer != null && raised > nmax && timer > 0.0
            val dwell = snapshot.tables["KFTSRL"]?.second
            // The ECU multiplies the dwell lookup, then applies the FTOMN floor. Both must be zero for a cut.
            // See public 8D0907551M-0002.bin, file offsets 0x8B352 to 0x8B463.
            val ignition = dwell != null && endsInZero(dwell) && snapshot.value("FTOMN") == 0.0
            return RevLimitState(
                rev = when {
                    ignition -> dwell!!.yAxis.last()
                    launch -> raised
                    else -> nmax
                },
                cutBy = if (ignition) CutBy.IGNITION else CutBy.TORQUE,
                launch = launch,
                launchAt = nmax.takeIf { launch },
            )
        }

        fun endsInZero(dwell: Map3d): Boolean = dwell.zAxis.lastOrNull()?.all { it == 0.0 } == true
    }
}

/** What the tuner has typed or picked; null is as the file has it. */
data class RevLimitEdits(
    val rev: Double? = null,
    val cutBy: CutBy? = null,
    val launch: Boolean? = null,
    val launchAt: Double? = null,
    val releasedAbove: Double? = null,
    val overspeed: Double? = null,
    val fuelCutAbove: Double? = null,
    /** Typed cells of the dwell map, by row and column. */
    val dwell: Map<Pair<Int, Int>, Double> = emptyMap(),
)

/** A dwell map that ends in dwell, with the floor beside it, as an earlier revision held them. */
class DwellRestore(val dwell: Map3d, val floor: Double?)

class RevLimitPlan(
    /** The values the rules give, by name; those equal to the file's store nothing. */
    val values: Map<String, Map3d>,
    /** Why nothing can be written from these edits. */
    val refusal: String?,
    val file: RevLimitState,
    val cutBy: CutBy,
    /** Whether the launch switch is on, with or without a speed yet. */
    val launchOn: Boolean,
    /** The speed the launch rows show: typed, else the file's when it already launches. */
    val launchAt: Double?,
    val rev: Double?,
    val dwell: Map3d?,
) {
    /** The ignition cut is being turned on by this write. */
    val turnsIgnitionOn: Boolean get() = cutBy == CutBy.IGNITION && file.cutBy != CutBy.IGNITION
}

object RevLimit {
    /** The rev limit, launch control and ignition cut as the handoff of December 27 states them. */
    fun plan(
        snapshot: SettingsSnapshot,
        edits: RevLimitEdits,
        restore: DwellRestore?,
        gateway: BinWriteGateway,
    ): RevLimitPlan {
        val file = RevLimitState.of(snapshot)
        val dwellTable = snapshot.tables["KFTSRL"]
        val cutBy = if (dwellTable == null) CutBy.TORQUE else edits.cutBy ?: file.cutBy
        val ignition = cutBy == CutBy.IGNITION
        val launchOn = edits.launch ?: file.launch
        val launchAt = if (launchOn) edits.launchAt ?: file.launchAt else null
        val launching = launchOn && launchAt != null && "NMAXOG" in snapshot.tables

        // A map that already ends in zero says where the cut is, even while the floor beside it does not.
        val fileCut = dwellTable?.second?.takeIf(RevLimitState::endsInZero)?.yAxis?.last()
        val typedRev = edits.rev ?: fileCut.takeIf { ignition } ?: file.rev
        val step = CalibrationDefaults.IGNITION_CUT_STEP_RPM
        val rev = if (ignition && typedRev != null && typedRev.isFinite()) (typedRev / step).roundToInt() * step
        else typedRev

        val cutChanged = cutBy != file.cutBy
        val revChanged = edits.rev != null && rev != file.rev
        val limitsChanged = cutChanged || revChanged || launching != file.launch ||
            (launching && launchAt != file.launchAt)

        val values = LinkedHashMap<String, Map3d>()
        fun set(name: String, value: Double) {
            if (name in snapshot.tables) values[name] = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(value)))
        }
        var refusal: String? = null

        if ((edits.rev != null && !(edits.rev.isFinite() && edits.rev > 0)) ||
            (launchOn && edits.launchAt != null && !(edits.launchAt.isFinite() && edits.launchAt > 0))
        ) {
            refusal = "Enter engine speeds above 0"
        }

        if (refusal == null && limitsChanged && rev != null) {
            val upper = if (ignition) rev + CalibrationDefaults.IGNITION_BACKSTOP_ABOVE_RPM else rev
            if (launching) {
                val limit = snapshot.definition("NMAX")?.zAxis
                val at = limit?.let { gateway.storedValue(it, launchAt!!) } ?: launchAt!!
                val top = limit?.let { gateway.storedValue(it, rev) } ?: rev
                if (at >= top) refusal = "Launch at must be below the rev limit"
            }
            set("NMAXOG", upper)
            set("NMAX", if (launching) launchAt!! else upper)
            val fault = snapshot.value("NMAXF")
            if (fault != null && fault < upper + CalibrationDefaults.OVERSPEED_FAULT_ABOVE_RPM) {
                set("NMAXF", upper + CalibrationDefaults.OVERSPEED_FAULT_ABOVE_RPM)
            }
        }

        val turnsLaunchOn = launching && !file.launch
        if (turnsLaunchOn || (ignition && cutChanged)) set("DNMAXH", CalibrationDefaults.FUEL_CUT_ABOVE_LIMIT_RPM)
        if (turnsLaunchOn) {
            set("VNMX", CalibrationDefaults.LAUNCH_RELEASE_SPEED_KMH)
            set("ITNMXH", CalibrationDefaults.LAUNCH_REARM_SECONDS)
            snapshot.definition("TNMXH")?.let { timer ->
                gateway.encodableRange(timer.zAxis)?.let { set("TNMXH", it.endInclusive) }
            }
            snapshot.definition("TMOTNMX")?.let { set("TMOTNMX", gateway.decodeRaw(it.zAxis, 0)) }
            // CWNMAXMD bit 0 turns the raised limit on (me7-raw.txt:127560-127575).
            snapshot.value("CWNMAXMD")?.let { word ->
                val signed = snapshot.definition("CWNMAXMD")!!.zAxis.isSigned
                val byte = Me7Settings.withBit(word.toInt() and 0xFF, 0, true)
                set("CWNMAXMD", (if (signed && byte > 127) byte - 256 else byte).toDouble())
            }
        }
        if (launching) edits.releasedAbove?.let { set("VNMX", it) }
        edits.overspeed?.let { set("NMAXF", it) }
        edits.fuelCutAbove?.let { set("DNMAXH", it) }

        var dwell = dwellTable?.second
        if (dwellTable != null && (ignition || file.cutBy == CutBy.IGNITION || fileCut != null)) {
            val current = dwellTable.second
            var rpm = current.yAxis.copyOf()
            var cells = Array(current.zAxis.size) { current.zAxis[it].copyOf() }
            if (ignition && (cutChanged || revChanged) && rev != null) {
                val last = rpm.lastIndex
                rpm[last - 1] = rev - step
                rpm[last] = rev
                if (rpm[last - 2] >= rpm[last - 1]) refusal = refusal ?: "The cut is below KFTSRL's engine-speed axis"
                cells[last - 1] = dwellAt(current, rpm[last - 1], dwellTable.first, gateway)
                cells[last] = Array(cells[last].size) { 0.0 }
                if (cutChanged) set("FTOMN", 0.0)
            } else if (!ignition && restore != null) {
                rpm = restore.dwell.yAxis.copyOf()
                cells = Array(restore.dwell.zAxis.size) { restore.dwell.zAxis[it].copyOf() }
                restore.floor?.let { set("FTOMN", it) }
            }
            edits.dwell.forEach { (cell, value) ->
                cells.getOrNull(cell.first)?.takeIf { cell.second in it.indices }?.set(cell.second, value)
            }
            dwell = Map3d(current.xAxis, rpm, cells)
            values["KFTSRL"] = dwell
        }

        return RevLimitPlan(
            values = values,
            refusal = refusal,
            file = file,
            cutBy = cutBy,
            launchOn = launchOn,
            launchAt = launchAt,
            rev = rev,
            dwell = dwell,
        )
    }

    /**
     * The dwell [map] gives at [rpm], by load column: interpolated over engine speed, its end rows held beyond the
     * axis, and to the nearest step the file stores. An all-zero last row is a cut, not dwell, and is left out.
     */
    private fun dwellAt(
        map: Map3d,
        rpm: Double,
        definition: TableDefinition,
        gateway: BinWriteGateway,
    ): Array<Double> {
        val rows = if (RevLimitState.endsInZero(map)) map.zAxis.size - 1 else map.zAxis.size
        val upper = (0 until rows).firstOrNull { map.yAxis[it] >= rpm } ?: (rows - 1)
        val lower = if (upper > 0 && map.yAxis[upper] > rpm) upper - 1 else upper
        val span = map.yAxis[upper] - map.yAxis[lower]
        val share = if (span == 0.0) 0.0 else (rpm - map.yAxis[lower]) / span
        val zero = gateway.decodeRaw(definition.zAxis, 0)
        val step = gateway.decodeRaw(definition.zAxis, 1) - zero
        return Array(map.zAxis[upper].size) { column ->
            val value = map.zAxis[lower][column] + share * (map.zAxis[upper][column] - map.zAxis[lower][column])
            zero + Math.rint((value - zero) / step) * step
        }
    }
}
