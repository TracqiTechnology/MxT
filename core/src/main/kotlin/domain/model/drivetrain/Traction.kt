package domain.model.drivetrain

import data.parser.xdf.AxisDefinition
import domain.math.map.Map3d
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
 * [OFF] deliberately uses the active definition's maximum for the `NASNOTKL` stall guard.
 * Bosch specifies a 2550 rpm ceiling without giving a reason. Below the threshold the ECU blocks
 * ASR and gearbox torque reductions, so the page warns about lost shift torque reduction before writing.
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
    val nasnotklTopped: Boolean,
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
 * - ASR Off sets bit 2 and tops both curves using the active definition. Bosch specifies a 2550 rpm
 *   ceiling for `NASNOTKL` without giving a reason (me7/me7-raw.txt:108640). Off deliberately uses the
 *   definition maximum to suppress ASR torque reduction. The stall guard also blocks gearbox torque
 *   requests below the threshold on both ignition and charge paths, including shift torque reduction
 *   and gearbox protection (me7/me7-raw.txt:107685-107687,108592-108593).
 * - Left-foot braking tops `NWPMBBR` and `VWPMBBR` (effect depends on `SY_PBRPW = 1`, me7/me7-raw.txt:99708-99713).
 */
object Traction {
    const val CWMSRCAN = "CWMSRCAN"
    const val KLDMASRL = "KLDMASRL"
    const val NASNOTKL = "NASNOTKL"
    const val NWPMBBR = "NWPMBBR"
    const val VWPMBBR = "VWPMBBR"

    private val offMaps = listOf(CWMSRCAN, KLDMASRL, NASNOTKL)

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

    /** A restore source matches the current shape and axes, has finite cells, and is untopped. */
    fun canRestoreCurve(candidate: Map3d, current: Map3d, axis: AxisDefinition, gateway: BinWriteGateway): Boolean {
        if (candidate.zAxis.size != current.zAxis.size ||
            candidate.zAxis.indices.any { candidate.zAxis[it].size != current.zAxis[it].size } ||
            !candidate.xAxis.contentEquals(current.xAxis) || !candidate.yAxis.contentEquals(current.yAxis)
        ) return false
        val cells = curveCells(candidate)
        return cells.isNotEmpty() && cells.all(Double::isFinite) && !isCurveTopped(candidate, axis, gateway)
    }

    fun state(snapshot: SettingsSnapshot, gateway: BinWriteGateway): TractionFileState {
        val cwRaw = snapshot.value(CWMSRCAN)
        val cwByte = cwRaw?.takeIf { it.isFinite() }?.roundToInt()?.and(0xFF)
        val msrOn = cwByte?.let { (it and (1 shl BIT_MSR_DISABLE)) == 0 } ?: true

        val kldmasrlTopped = snapshot.tables[KLDMASRL]?.let { (def, map) ->
            isCurveTopped(map, def.zAxis, gateway)
        } ?: false
        val nasnotklTopped = snapshot.tables[NASNOTKL]?.let { (def, map) ->
            isCurveTopped(map, def.zAxis, gateway)
        } ?: false

        val asr = when {
            nasnotklTopped -> AsrMode.OFF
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
            nasnotklTopped = nasnotklTopped,
            nwpmbbrTopped = nwTopped,
            vwpmbbrTopped = vwTopped,
        )
    }

    /** Modes supported by the definition, plus the mode already read from the file. */
    fun offeredAsr(file: AsrMode, present: Set<String>): List<AsrMode> = AsrMode.entries.filter { mode ->
        mode == file || when (mode) {
            AsrMode.ON -> true
            AsrMode.IGNITION_ONLY -> KLDMASRL in present
            AsrMode.OFF -> present.containsAll(offMaps)
        }
    }

    fun plan(
        snapshot: SettingsSnapshot,
        edits: TractionEdits,
        restore: TractionRestore,
        gateway: BinWriteGateway,
    ): TractionPlan {
        val file = state(snapshot, gateway)
        val requestedAsr = edits.asr ?: file.asr
        val asrChanged = requestedAsr != file.asr
        val msrOn = edits.msrOn ?: file.msrOn
        val lfb = edits.leftFootBraking ?: file.leftFootBraking

        val values = LinkedHashMap<String, Map3d>()
        val missingRestores = mutableListOf<String>()
        val refusals = mutableListOf<String>()

        val requiredAsrMaps = when {
            asrChanged && requestedAsr == AsrMode.OFF -> offMaps
            asrChanged && requestedAsr == AsrMode.IGNITION_ONLY -> listOf(CWMSRCAN, KLDMASRL)
            edits.asr != null || edits.msrOn != null -> listOf(CWMSRCAN)
            else -> emptyList()
        }
        val missingAsrMap = requiredAsrMaps.firstOrNull { name ->
            if (name == CWMSRCAN) file.cwmsrcan == null else name !in snapshot.tables
        }
        if (missingAsrMap != null) refusals += "$missingAsrMap is not in this definition"

        fun topCurve(name: String): Map3d? {
            val (definition, curve) = snapshot.tables.getValue(name)
            val top = gateway.encodableRange(definition.zAxis)?.endInclusive?.takeIf(Double::isFinite)
            if (top == null) {
                refusals += "$name: cannot determine maximum encodable value"
                return null
            }
            return withCurveCells(curve, List(curveCells(curve).size) { top }).also { values[name] = it }
        }

        // Compose CWMSRCAN on the file's byte. An existing Off file can have bit 2 clear.
        val proposedCw = file.cwmsrcan?.let { base ->
            val msrByte = Me7Settings.withBit(base, BIT_MSR_DISABLE, !msrOn)
            val next = if (asrChanged) {
                Me7Settings.withBit(msrByte, BIT_ASR_THROTTLE_RESERVE, requestedAsr != AsrMode.ON)
            } else msrByte
            values[CWMSRCAN] = scalar(next.toDouble())
            next
        }

        // Both Off and Ignition only use the topped ASR throttle reserve.
        val kldPair = snapshot.tables[KLDMASRL]
        var proposedKldmasrl = kldPair?.second
        var needsManualKldmasrl = false
        if (asrChanged && requestedAsr != AsrMode.ON && missingAsrMap == null) {
            proposedKldmasrl = topCurve(KLDMASRL) ?: proposedKldmasrl
        } else if (asrChanged && requestedAsr == AsrMode.ON && file.kldmasrlTopped && kldPair != null) {
            val baseCurve = restore.kldmasrl?.takeIf {
                canRestoreCurve(it, kldPair.second, kldPair.first.zAxis, gateway)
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

        // Leaving Off restores the stall guard for either destination.
        val nasPair = snapshot.tables[NASNOTKL]
        var proposedNasnotkl = nasPair?.second
        var needsManualNasnotkl = false
        if (asrChanged && requestedAsr == AsrMode.OFF && missingAsrMap == null) {
            proposedNasnotkl = topCurve(NASNOTKL) ?: proposedNasnotkl
        } else if (file.nasnotklTopped && requestedAsr != AsrMode.OFF && nasPair != null) {
            val baseCurve = restore.nasnotkl?.takeIf {
                canRestoreCurve(it, nasPair.second, nasPair.first.zAxis, gateway)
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
                val invalidCells = validateNasnotklCells(merged, nasPair.first.zAxis, gateway)
                proposedNasnotkl = withCurveCells(nasPair.second, merged)
                if (invalidCells != null) refusals += invalidCells else values[NASNOTKL] = proposedNasnotkl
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

    /** Rejects nonfinite values and rpm outside the active definition's encodable range. */
    fun validateNasnotklCells(cells: List<Double>, axis: AxisDefinition, gateway: BinWriteGateway): String? {
        val range = gateway.encodableRange(axis)
        for (value in cells) {
            if (!value.isFinite()) return "$NASNOTKL: enter a finite number"
            if (range != null && (value < range.start - TOLERANCE || value > range.endInclusive + TOLERANCE)) {
                return "$NASNOTKL: ${shown(value)} is outside ${shown(range.start)} to ${shown(range.endInclusive)}"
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
