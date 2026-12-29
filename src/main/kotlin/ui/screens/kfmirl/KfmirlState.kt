package ui.screens.kfmirl

import data.parser.xdf.TableDefinition
import domain.math.AxisRescaler
import domain.math.CellEdits
import domain.math.RescaleMap
import domain.math.map.Map3d
import domain.math.with
import domain.model.kfmirl.KfmirlInverse
import ui.components.parseDecimalOrNull
import ui.components.valueAboveMaximumText
import ui.screens.kfmiop.KfmiopAxisConvention
import java.util.Locale

/** What the torque page gives its KFMIRL half to work with. Null where there is none. */
data class KfmirlInputs(
    /** The KFMIOP on the page, on (load, rpm): KFMIRL is its inverse. */
    val kfmiop: Map3d?,
    /** The rpm axis the user gave KFMIOP, while the file holds another. */
    val kfmiopRpm: Array<Double>?,
    /** The max load in the file and the one typed on the page, where KFMIOP is a single value. */
    val maxLoad: Double?,
    val typedMaxLoad: String,
    val kfmirl: Pair<TableDefinition, Map3d>?,
    /** The KFMIRL this page wrote last, on (torque, rpm) and as the file stores it. */
    val written: Map3d?,
    val storedRpmOnX: Boolean,
    /** The highest torque KFMIRL's axis can hold. */
    val torqueMaximum: Double?,
    /** The maps MxT reads only by guessing a KP's layout. */
    val guessed: List<String>,
    val storeCells: (TableDefinition, Map3d) -> Map3d = { _, map -> map },
    val refineInverse: ((TableDefinition, Map3d, Map3d, Map3d) -> Map3d)? = null,
)

/** The KFMIRL half of the torque page. */
data class KfmirlUiState(
    val label: String = "KFMIRL",
    /** KFMIRL in the file, on (torque, rpm). */
    val pair: Pair<TableDefinition, Map3d>? = null,
    val storedRpmOnX: Boolean = false,
    val kfmiop: Map3d? = null,
    val kfmiopRpm: Array<Double>? = null,
    val isScalar: Boolean = false,
    val maxLoad: Double = 0.0,
    val targetMaxLoad: String = "",
    val targetTyped: Boolean = false,
    val scaleLoadZValues: Boolean = false,
    val rpmAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    /** The rpm axis the user gave KFMIRL itself, while KFMIOP's does not ask for it. */
    val ownRpmAxis: Array<Double>? = null,
    val rpmRescale: AxisRescaler.RescaleResult? = null,
    /** The inverse of the KFMIOP on the page. */
    val calculated: Map3d? = null,
    /** Load requests the user set. */
    val edits: CellEdits? = null,
    /** [calculated] with [edits]: what is written. */
    val output: Map3d? = null,
    /** An input KFMIRL cannot be worked out from: nothing on the page is written until it is right. */
    val refusal: String? = null,
    /** Why KFMIRL stays as it is while KFMIOP can be written. */
    val leftOut: String? = null
) {
    val mapName: String? get() = pair?.first?.tableName
    val original: Map3d? get() = pair?.second
    val isEdited: Boolean get() = edits != null

    /** Where KFMIOP is a single value, KFMIRL is not its inverse and only goes along once the user changes it. */
    private val touched: Boolean get() = !isScalar || isScaled || ownRpmAxis != null || isEdited
    /** Whether KFMIRL is scaled to a max load, which it is only beside a single-value KFMIOP and when asked. */
    val isScaled: Boolean get() = isScalar && (targetTyped || scaleLoadZValues)
    /** Whether KFMIRL goes into the file with KFMIOP, once nothing on the page stands in the way. */
    val goesAlong: Boolean get() = pair != null && leftOut == null && touched
    val isWritten: Boolean get() = goesAlong && output != null && refusal == null
}

/** Works out the KFMIRL half of the torque page. */
object KfmirlUiMapper {

    fun next(prev: KfmirlUiState, inputs: KfmirlInputs): KfmirlUiState {
        val pair = inputs.kfmirl?.let { (definition, map) -> definition to KfmiopAxisConvention.normalize(map, inputs.storedRpmOnX) }
        val isScalar = inputs.maxLoad != null
        val maxLoad = inputs.maxLoad ?: 0.0

        // KFMIRL takes the rpm axis KFMIOP gets, where it has as many rows.
        val fileRpm = pair?.second?.yAxis ?: emptyArray()
        val ownAxis = inputs.kfmiopRpm?.takeIf { it.size == fileRpm.size } ?: fileRpm
        val rpmAxis = if (pair != prev.pair || !inputs.kfmiopRpm.contentEquals(prev.kfmiopRpm)) arrayOf(ownAxis.copyOf()) else prev.rpmAxis

        val sameMap = pair?.first == prev.pair?.first && inputs.kfmiop == prev.kfmiop
        // What the user set is in the file now. Another KFMIRL there is another program's, and leaves it waiting for its write.
        val nowInFile = sameMap && pair != null && pair.second != prev.pair?.second && pair.second == inputs.written
        val scaledInFile = isScalar && nowInFile
        val typed = prev.targetTyped && maxLoad == prev.maxLoad && !scaledInFile
        val state = prev.copy(
            pair = pair,
            storedRpmOnX = inputs.storedRpmOnX,
            kfmiop = inputs.kfmiop,
            kfmiopRpm = inputs.kfmiopRpm,
            isScalar = isScalar,
            maxLoad = maxLoad,
            targetTyped = typed,
            targetMaxLoad = if (typed) prev.targetMaxLoad else inputs.typedMaxLoad,
            scaleLoadZValues = prev.scaleLoadZValues && !scaledInFile,
            rpmAxis = rpmAxis,
            ownRpmAxis = rpmAxis[0].takeIf { it.isNotEmpty() && !it.contentEquals(ownAxis) },
        )

        val targetRefusal = if (!state.isScaled || pair == null) null else maxLoadRefusal(state.targetMaxLoad, pair.second)
        val (proposal, rpmRescale) = if (targetRefusal != null) null to null else calculate(state)
        val calculated = proposal?.let {
            inputs.written?.takeIf { written ->
                !isScalar && written.xAxis.contentEquals(it.xAxis) && written.yAxis.contentEquals(it.yAxis)
            } ?: run {
                val (definition, file) = checkNotNull(pair)
                val kfmiop = inputs.kfmiop
                val generated = if (kfmiop == null) it else {
                    inputs.refineInverse?.invoke(definition, rpmRescale?.rescaledMap ?: file, it, kfmiop) ?: it
                }
                inputs.storeCells(definition, generated)
            }
        }
        // A load request belongs to the torque scale it was set on.
        val edits = when {
            !sameMap || prev.isScaled && state.isScaled && state.targetMaxLoad != prev.targetMaxLoad -> null
            prev.edits == null || calculated == null || pair == null || !nowInFile || !calculated.yAxis.contentEquals(pair.second.yAxis) -> prev.edits
            // The file rounds: from there on its cells are the ones that were set.
            else -> CellEdits.between(calculated, pair.second)
        }
        val output = calculated?.with(edits)
        return state.copy(
            edits = edits,
            calculated = calculated,
            rpmRescale = rpmRescale,
            output = output,
            refusal = targetRefusal ?: torqueAxisRefusal(output, inputs.torqueMaximum, state.label),
            leftOut = if (pair == null) null else guessedLayoutReason(inputs.guessed, state.label)
        )
    }

    private fun calculate(state: KfmirlUiState): Pair<Map3d?, AxisRescaler.RescaleResult?> {
        val base = state.pair?.second ?: return null to null
        fun onRpmAxis(map: Map3d): AxisRescaler.RescaleResult? = state.rpmAxis[0].takeIf { it.isNotEmpty() }
            ?.let { rpm -> runCatching { AxisRescaler.rescaleMap(map, newYAxis = rpm) }.getOrNull() }
        if (!state.isScalar) {
            val kfmiop = state.kfmiop ?: return null to null
            val rescale = onRpmAxis(base)
            return KfmirlInverse.calculate(kfmiop, rescale?.rescaledMap ?: base) to rescale
        }
        val newMax = state.targetMaxLoad.parseDecimalOrNull() ?: return null to null
        val scaled = if (!state.isScaled) base else if (state.scaleLoadZValues) {
            val currentMax = base.zAxis.maxOfOrNull { row -> row.maxOrNull() ?: 0.0 } ?: 0.0
            if (currentMax <= 0.0) return null to null
            Map3d(base.xAxis.copyOf(), base.yAxis.copyOf(), Array(base.zAxis.size) { r ->
                Array(base.zAxis[r].size) { c -> (base.zAxis[r][c] * newMax / currentMax).coerceAtLeast(0.0) }
            })
        } else RescaleMap.rescaleMapXAxis(base, newMax) ?: return null to null
        val rescale = onRpmAxis(scaled)
        return (rescale?.rescaledMap ?: scaled) to rescale
    }

    private fun maxLoadRefusal(target: String, kfmirl: Map3d): String? {
        val newMax = target.parseDecimalOrNull()
        val start = kfmirl.xAxis.firstOrNull() ?: 0.0
        return if (newMax != null && newMax.isFinite() && newMax > start) null
        else "Target max load must be a finite number greater than ${"%.2f".format(Locale.ROOT, start)}%."
    }

    fun torqueAxisRefusal(output: Map3d?, encodableMax: Double?, kfmirlLabel: String): String? {
        val max = encodableMax ?: return null
        val above = output?.xAxis?.filter { it > max + 1e-9 }.orEmpty()
        return if (above.isEmpty()) null
        else "$kfmirlLabel torque axis exceeds the maximum encodable ${"%.3f".format(Locale.ROOT, max)} %: " +
            "breakpoint(s) ${above.joinToString(", ") { "${valueAboveMaximumText(it, max)} %" }}. " +
            "The torque axis is normalised to MDNORM, which sets the torque scale: " +
            "check MDNORM or reduce the target max load."
    }

    private fun guessedLayoutReason(guessed: List<String>, kfmirlLabel: String): String? = when (guessed.size) {
        0 -> null
        1 -> "MxT reads this KP's ${guessed.single()} only by guessing its layout (the KP " +
            "stores no counted record for it), so its axes can't be trusted, and the $kfmirlLabel it would write " +
            "is calculated from them"
        else -> "MxT reads this KP's ${guessed.joinToString(" and ")} only by guessing their layout (the KP stores no " +
            "counted record for them), so their axes can't be trusted, and the $kfmirlLabel it would write is " +
            "calculated from them"
    }
}
