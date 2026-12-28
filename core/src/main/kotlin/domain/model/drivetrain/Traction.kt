package domain.model.drivetrain

import data.parser.xdf.AxisDefinition
import domain.math.map.Map3d
import domain.model.CalibrationDefaults
import domain.model.me7settings.Me7Settings
import domain.model.me7settings.SettingsSnapshot
import domain.port.BinWriteGateway
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Traction control (ASR) mode.
 *
 * [OFF] is read-only: MxT detects an existing ASR Off state (where `NASNOTKL` already sits above the
 * documented 2550 rpm ceiling in ME7 Funktionsrahmen me7/me7-raw.txt:108640) and allows restoring back
 * to [ON] or [IGNITION_ONLY], but never writes [OFF] itself.
 */
enum class AsrMode {
    ON,
    IGNITION_ONLY,
    OFF,
}

/** Traction state read from the open file's constants and curves. */
data class TractionFileState(
    val cwmsrcan: Int?,
    val asr: AsrMode,
    val msrOn: Boolean,
    val leftFootBraking: Boolean,
    val kldmasrlTopped: Boolean,
    val nasnotklAboveBound: Boolean,
    val nwpmbbrTopped: Boolean,
    val vwpmbbrTopped: Boolean,
)

/**
 * Validated restoration sources pulled from the newest compatible earlier revision for each
 * topped curve or constant independently.
 */
data class TractionRestore(
    val kldmasrl: Map3d? = null,
    val nasnotkl: Map3d? = null,
    val nwpmbbr: Double? = null,
    val vwpmbbr: Double? = null,
    val kldmasrlFrom: Int? = null,
    val nasnotklFrom: Int? = null,
    val nwpmbbrFrom: Int? = null,
    val vwpmbbrFrom: Int? = null,
)

/** Unwritten edits on the Traction page. */
data class TractionEdits(
    val asr: AsrMode? = null,
    val msrOn: Boolean? = null,
    val leftFootBraking: Boolean? = null,
    val kldmasrl: Map<Int, Double> = emptyMap(),
    val nasnotkl: Map<Int, Double> = emptyMap(),
    val nwpmbbr: Double? = null,
    val vwpmbbr: Double? = null,
)

/** What the Traction page shows and asks to write. */
data class TractionPlan(
    val file: TractionFileState,
    val asr: AsrMode,
    val msrOn: Boolean,
    val leftFootBraking: Boolean,
    val proposedCwmsrcan: Int?,
    val kldmasrl: Map3d?,
    val nasnotkl: Map3d?,
    val nwpmbbr: Double?,
    val vwpmbbr: Double?,
    val needsManualKldmasrl: Boolean,
    val needsManualNasnotkl: Boolean,
    val needsManualNwpmbbr: Boolean,
    val needsManualVwpmbbr: Boolean,
    val missingRestores: List<String>,
    val values: Map<String, Map3d>,
    val refusal: String? = null,
)

/**
 * Traction control (`CWMSRCAN`, `KLDMASRL`, `NASNOTKL`) and left-foot braking (`NWPMBBR`, `VWPMBBR`) on ME7.
 *
 * - `CWMSRCAN` bit 0 set disables MSR (`B_msrdis`, ME7 Funktionsrahmen me7/me7-raw.txt:280394-280402).
 * - `CWMSRCAN` bit 2 set selects `KLDMASRL` on the ASR throttle path (me7/me7-raw.txt:280295-280309).
 * - `CWMSRCAN` bit 1 and unrelated high bits are preserved untouched (me7/me7-raw.txt:279879-279883).
 * - `NASNOTKL` has a documented 2550 rpm ceiling (me7/me7-raw.txt:108640) and also blocks gearbox shift
 *   torque reductions (me7/me7-raw.txt:108592-108593). MxT therefore never writes ASR Off and rejects any
 *   `NASNOTKL` value above 2550 rpm both before and after encoding.
 * - Left-foot braking tops `NWPMBBR` and `VWPMBBR` (effect depends on `SY_PBRPW = 1`, me7/me7-raw.txt:99708-99713).
 */
object Traction {
    const val CWMSRCAN = "CWMSRCAN"
    const val KLDMASRL = "KLDMASRL"
    const val NASNOTKL = "NASNOTKL"
    const val NWPMBBR = "NWPMBBR"
    const val VWPMBBR = "VWPMBBR"

    private const val BIT_MSR_DISABLE = 0
    private const val BIT_ASR_THROTTLE_RESERVE = 2
    private const val TOLERANCE = 1e-9

    fun isCurveTopped(map: Map3d, axis: AxisDefinition, gateway: BinWriteGateway): Boolean {
        val range = gateway.encodableRange(axis) ?: return false
        val maxStored = gateway.storedValue(axis, range.endInclusive)
        val cells = curveCells(map)
        return cells.isNotEmpty() && cells.all { it.isFinite() && abs(gateway.storedValue(axis, it) - maxStored) <= TOLERANCE }
    }

    fun isScalarTopped(value: Double, axis: AxisDefinition, gateway: BinWriteGateway): Boolean {
        if (!value.isFinite()) return false
        val range = gateway.encodableRange(axis) ?: return false
        val maxStored = gateway.storedValue(axis, range.endInclusive)
        return abs(gateway.storedValue(axis, value) - maxStored) <= TOLERANCE
    }

    fun isNasnotklAboveBound(map: Map3d): Boolean =
        curveCells(map).any { !it.isFinite() || it > CalibrationDefaults.NASNOTKL_MAX_RPM + TOLERANCE }

    /** True when [candidate] matches [current]'s shape and axes so it can safely restore without moving an axis. */
    fun curveMatchesShapeAndAxes(candidate: Map3d, current: Map3d): Boolean =
        candidate.zAxis.size == current.zAxis.size &&
            candidate.zAxis.indices.all { candidate.zAxis[it].size == current.zAxis[it].size } &&
            candidate.xAxis.contentEquals(current.xAxis) &&
            candidate.yAxis.contentEquals(current.yAxis)

    fun state(snapshot: SettingsSnapshot, gateway: BinWriteGateway): TractionFileState {
        val cwRaw = snapshot.value(CWMSRCAN)
        val cwByte = cwRaw?.takeIf { it.isFinite() }?.roundToInt()?.and(0xFF)
        val msrOn = cwByte?.let { (it and (1 shl BIT_MSR_DISABLE)) == 0 } ?: true

        val kldmasrlTopped = snapshot.tables[KLDMASRL]?.let { (def, map) ->
            isCurveTopped(map, def.zAxis, gateway)
        } ?: false
        val nasnotklAboveBound = snapshot.tables[NASNOTKL]?.let { (_, map) ->
            isNasnotklAboveBound(map)
        } ?: false

        val asr = when {
            nasnotklAboveBound -> AsrMode.OFF
            cwByte != null && (cwByte and (1 shl BIT_ASR_THROTTLE_RESERVE)) != 0 -> AsrMode.IGNITION_ONLY
            else -> AsrMode.ON
        }

        val nwTopped = snapshot.tables[NWPMBBR]?.let { (def, map) ->
            map.zAxis.firstOrNull()?.firstOrNull()?.let { isScalarTopped(it, def.zAxis, gateway) }
        } ?: false
        val vwTopped = snapshot.tables[VWPMBBR]?.let { (def, map) ->
            map.zAxis.firstOrNull()?.firstOrNull()?.let { isScalarTopped(it, def.zAxis, gateway) }
        } ?: false
        val presentBraking = listOfNotNull(
            NWPMBBR.takeIf { it in snapshot.tables },
            VWPMBBR.takeIf { it in snapshot.tables },
        )
        val lfb = presentBraking.isNotEmpty() && presentBraking.all { name ->
            if (name == NWPMBBR) nwTopped else vwTopped
        }

        return TractionFileState(
            cwmsrcan = cwByte,
            asr = asr,
            msrOn = msrOn,
            leftFootBraking = lfb,
            kldmasrlTopped = kldmasrlTopped,
            nasnotklAboveBound = nasnotklAboveBound,
            nwpmbbrTopped = nwTopped,
            vwpmbbrTopped = vwTopped,
        )
    }

    /**
     * The ASR states the page offers. Ignition only needs [KLDMASRL] at its top, so a definition without that curve
     * leaves it out; the state the file is in is always listed.
     */
    fun offeredAsr(file: AsrMode, present: Set<String>): List<AsrMode> = AsrMode.entries.filter { mode ->
        mode == file || mode == AsrMode.ON || mode == AsrMode.IGNITION_ONLY && KLDMASRL in present
    }

    fun plan(
        snapshot: SettingsSnapshot,
        edits: TractionEdits,
        restore: TractionRestore,
        gateway: BinWriteGateway,
    ): TractionPlan {
        val file = state(snapshot, gateway)
        val requestedAsr = edits.asr ?: file.asr
        val msrOn = edits.msrOn ?: file.msrOn
        val lfb = edits.leftFootBraking ?: file.leftFootBraking

        val values = LinkedHashMap<String, Map3d>()
        val missingRestores = mutableListOf<String>()
        val refusals = mutableListOf<String>()

        if (requestedAsr == AsrMode.OFF && file.asr != AsrMode.OFF) {
            refusals += "ASR Off is unavailable because $NASNOTKL must not exceed ${CalibrationDefaults.NASNOTKL_MAX_RPM.toInt()} rpm"
        }

        // Compose CWMSRCAN on the file's identity byte, preserving bit 1 and unrelated high bits.
        val proposedCw = file.cwmsrcan?.let { base ->
            var next = Me7Settings.withBit(base, BIT_MSR_DISABLE, !msrOn)
            next = when (requestedAsr) {
                AsrMode.ON -> Me7Settings.withBit(next, BIT_ASR_THROTTLE_RESERVE, false)
                AsrMode.IGNITION_ONLY -> Me7Settings.withBit(next, BIT_ASR_THROTTLE_RESERVE, true)
                AsrMode.OFF -> next
            }
            values[CWMSRCAN] = scalar(next.toDouble())
            next
        }
        if (file.cwmsrcan == null && (edits.msrOn != null || edits.asr != null)) {
            refusals += "$CWMSRCAN is not in this definition"
        }

        // KLDMASRL: topped for Ignition only; restored when returning to On if currently topped.
        var proposedKldmasrl: Map3d? = snapshot.tables[KLDMASRL]?.second
        var needsManualKldmasrl = false
        val kldPair = snapshot.tables[KLDMASRL]
        if (requestedAsr == AsrMode.IGNITION_ONLY && file.asr != AsrMode.IGNITION_ONLY) {
            if (kldPair == null) {
                refusals += "$KLDMASRL is not in this definition"
            } else {
                val top = gateway.encodableRange(kldPair.first.zAxis)?.endInclusive
                if (top == null) {
                    refusals += "$KLDMASRL: cannot determine maximum encodable value"
                } else {
                    proposedKldmasrl = withCurveCells(kldPair.second, List(curveCells(kldPair.second).size) { top })
                    values[KLDMASRL] = proposedKldmasrl
                }
            }
        } else if (requestedAsr == AsrMode.ON && file.asr != AsrMode.ON && file.kldmasrlTopped && kldPair != null) {
            val baseCurve = restore.kldmasrl?.takeIf {
                curveMatchesShapeAndAxes(it, kldPair.second) && !isCurveTopped(it, kldPair.first.zAxis, gateway)
            }
            val baseCells = baseCurve?.let(::curveCells)
            val count = curveCells(kldPair.second).size
            needsManualKldmasrl = baseCurve == null
            if (baseCells == null && (0 until count).any { it !in edits.kldmasrl }) {
                missingRestores += KLDMASRL
                val preview = List(count) { i -> edits.kldmasrl[i] ?: curveCells(kldPair.second)[i] }
                proposedKldmasrl = withCurveCells(kldPair.second, preview)
            } else {
                val merged = List(count) { i -> edits.kldmasrl[i] ?: baseCells!![i] }
                if (merged.any { !it.isFinite() }) {
                    refusals += "$KLDMASRL: enter a finite number"
                } else {
                    proposedKldmasrl = withCurveCells(kldPair.second, merged)
                    values[KLDMASRL] = proposedKldmasrl
                }
            }
        }

        // NASNOTKL: never raised to Off; when file is already Off and switching to On or Ignition only, restore within 2550 rpm.
        var proposedNasnotkl: Map3d? = snapshot.tables[NASNOTKL]?.second
        var needsManualNasnotkl = false
        val nasPair = snapshot.tables[NASNOTKL]
        if (file.nasnotklAboveBound && requestedAsr != AsrMode.OFF && nasPair != null) {
            val baseCurve = restore.nasnotkl?.takeIf {
                curveMatchesShapeAndAxes(it, nasPair.second) && !isNasnotklAboveBound(it)
            }
            val baseCells = baseCurve?.let(::curveCells)
            val count = curveCells(nasPair.second).size
            needsManualNasnotkl = baseCurve == null
            if (baseCells == null && (0 until count).any { it !in edits.nasnotkl }) {
                missingRestores += NASNOTKL
                val preview = List(count) { i -> edits.nasnotkl[i] ?: curveCells(nasPair.second)[i] }
                proposedNasnotkl = withCurveCells(nasPair.second, preview)
            } else {
                val merged = List(count) { i -> edits.nasnotkl[i] ?: baseCells!![i] }
                val boundError = validateNasnotklCells(merged, nasPair.first.zAxis, gateway)
                if (boundError != null) {
                    refusals += boundError
                    proposedNasnotkl = withCurveCells(nasPair.second, merged)
                } else {
                    proposedNasnotkl = withCurveCells(nasPair.second, merged)
                    values[NASNOTKL] = proposedNasnotkl
                }
            }
        }

        // Left-foot braking: NWPMBBR and VWPMBBR.
        var proposedNw = snapshot.value(NWPMBBR)
        var proposedVw = snapshot.value(VWPMBBR)
        var needsManualNw = false
        var needsManualVw = false
        val nwDef = snapshot.definition(NWPMBBR)
        val vwDef = snapshot.definition(VWPMBBR)

        if (lfb && !file.leftFootBraking) {
            if (nwDef == null && vwDef == null) {
                refusals += "$NWPMBBR and $VWPMBBR are not in this definition"
            }
            if (nwDef != null) {
                val top = gateway.encodableRange(nwDef.zAxis)?.endInclusive
                if (top == null) {
                    refusals += "$NWPMBBR: cannot determine maximum encodable value"
                } else {
                    proposedNw = top
                    values[NWPMBBR] = scalar(top)
                }
            }
            if (vwDef != null) {
                val top = gateway.encodableRange(vwDef.zAxis)?.endInclusive
                if (top == null) {
                    refusals += "$VWPMBBR: cannot determine maximum encodable value"
                } else {
                    proposedVw = top
                    values[VWPMBBR] = scalar(top)
                }
            }
        } else if (!lfb && file.leftFootBraking) {
            if (nwDef != null && file.nwpmbbrTopped) {
                val validRestore = restore.nwpmbbr?.takeIf { !isScalarTopped(it, nwDef.zAxis, gateway) }
                needsManualNw = validRestore == null
                val candidate = edits.nwpmbbr ?: validRestore
                when {
                    candidate == null -> missingRestores += NWPMBBR
                    !candidate.isFinite() -> refusals += "$NWPMBBR: enter a finite number"
                    else -> {
                        proposedNw = candidate
                        values[NWPMBBR] = scalar(candidate)
                    }
                }
            }
            if (vwDef != null && file.vwpmbbrTopped) {
                val validRestore = restore.vwpmbbr?.takeIf { !isScalarTopped(it, vwDef.zAxis, gateway) }
                needsManualVw = validRestore == null
                val candidate = edits.vwpmbbr ?: validRestore
                when {
                    candidate == null -> missingRestores += VWPMBBR
                    !candidate.isFinite() -> refusals += "$VWPMBBR: enter a finite number"
                    else -> {
                        proposedVw = candidate
                        values[VWPMBBR] = scalar(candidate)
                    }
                }
            }
        }

        val refusal = when {
            refusals.isNotEmpty() -> refusals.first()
            missingRestores.isNotEmpty() ->
                "No earlier revision to restore ${missingRestores.joinToString(", ")}; enter values above"
            else -> null
        }

        // Prevent partial writes when a refusal or missing restore exists.
        val finalValues = if (refusal != null) emptyMap() else values

        return TractionPlan(
            file = file,
            asr = requestedAsr,
            msrOn = msrOn,
            leftFootBraking = lfb,
            proposedCwmsrcan = proposedCw,
            kldmasrl = proposedKldmasrl,
            nasnotkl = proposedNasnotkl,
            nwpmbbr = proposedNw,
            vwpmbbr = proposedVw,
            needsManualKldmasrl = needsManualKldmasrl,
            needsManualNasnotkl = needsManualNasnotkl,
            needsManualNwpmbbr = needsManualNw,
            needsManualVwpmbbr = needsManualVw,
            missingRestores = missingRestores,
            values = finalValues,
            refusal = refusal,
        )
    }

    /** Rejects `NASNOTKL` values above the documented 2550 rpm bound both before and after encoding. */
    fun validateNasnotklCells(cells: List<Double>, axis: AxisDefinition, gateway: BinWriteGateway): String? {
        val range = gateway.encodableRange(axis)
        for (value in cells) {
            if (!value.isFinite()) return "$NASNOTKL: enter a finite number"
            if (value > CalibrationDefaults.NASNOTKL_MAX_RPM + TOLERANCE) {
                return "$NASNOTKL: ${shown(value)} rpm exceeds the ${CalibrationDefaults.NASNOTKL_MAX_RPM.toInt()} rpm limit"
            }
            if (range != null && (value < range.start - TOLERANCE || value > range.endInclusive + TOLERANCE)) {
                return "$NASNOTKL: ${shown(value)} is outside ${shown(range.start)} to ${shown(range.endInclusive)}"
            }
            val encoded = gateway.storedValue(axis, value)
            if (encoded > CalibrationDefaults.NASNOTKL_MAX_RPM + TOLERANCE) {
                return "$NASNOTKL: ${shown(value)} rpm encodes to ${shown(encoded)} rpm, above the ${CalibrationDefaults.NASNOTKL_MAX_RPM.toInt()} rpm limit"
            }
        }
        return null
    }

    /** Cells of a 1×n or n×1 curve in axis order. */
    fun curveCells(map: Map3d): List<Double> =
        if (map.zAxis.size == 1) map.zAxis[0].toList() else map.zAxis.map { it[0] }

    /** Replaces the cells of a 1×n or n×1 curve while leaving both axes identical. */
    fun withCurveCells(current: Map3d, cells: List<Double>): Map3d {
        val z = if (current.zAxis.size == 1) {
            arrayOf(cells.toTypedArray())
        } else {
            Array(cells.size) { arrayOf(cells[it]) }
        }
        return Map3d(current.xAxis.copyOf(), current.yAxis.copyOf(), z)
    }

    private fun scalar(value: Double) = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(value)))

    private fun shown(value: Double): String = BigDecimal.valueOf(value)
        .setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
}
