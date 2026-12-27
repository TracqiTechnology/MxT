package ui.screens.ldrpid

import data.parser.xdf.TableDefinition
import data.project.draft.Draft
import data.project.revLabel
import domain.math.map.Map3d
import domain.model.ldrpid.BaseBoostMap
import domain.model.ldrpid.BoostRunMaps
import domain.model.ldrpid.FallbackDuty
import domain.model.ldrpid.FixedDutyRevision
import domain.model.ldrpid.OverboostCut
import domain.model.sharedaxis.SharedAxisWritePlan

enum class FixedDutyMap(val symbol: String) {
    BASE_BOOST("KFDPVDPU"), LOW_LIFT("KFLDRLAVS"), CUT("KFDLULS"), FALLBACK("KFTVLDREW");

    fun table(maps: BoostRunMaps?): Pair<TableDefinition, Map3d>? = when (this) {
        BASE_BOOST -> maps?.baseBoost
        LOW_LIFT -> maps?.kfldrlLowLift
        CUT -> maps?.cut?.table
        FALLBACK -> maps?.fallbackDuty
    }
}

data class FixedDutyContext(
    val current: BoostRunMaps,
    val history: FixedDutyRevision.Resolution,
    val revision: Int?,
    val draft: Boolean,
    val inDraftChanged: Boolean,
    val pressureHpaPerUnit: Double,
    val cutHpaPerUnit: Double
) {
    val originals: BoostRunMaps? get() = history.base?.maps
    val activeDuty: Int? get() = history.heldDuty
    val warning: String? get() = revision?.let(history::caution)
    val forceCut: Boolean get() = activeDuty != null || history.retainedCut
}

data class PendingSweepWrite(
    val draft: Draft,
    val load: Long,
    val commit: Long,
    val duty: Int?,
    val names: List<String>,
    val batch: List<Pair<TableDefinition, Map3d>>,
    val plan: SharedAxisWritePlan?,
    val warnings: List<String>
)

sealed interface FixedDutyBandMode {
    data class Next(val duty: Int) : FixedDutyBandMode
    data class Written(val duty: Int, val revision: Int) : FixedDutyBandMode
    data class Import(val duty: Int, val revision: Int) : FixedDutyBandMode
    data object Finish : FixedDutyBandMode
}

internal fun LdrpidUiState.sweepProducts(): Map<FixedDutyMap, Map3d> {
    val context = fixedDuty ?: return emptyMap()
    val originals = context.originals ?: return emptyMap()
    val curve = proposal?.sweepCurve
    val base = mutableMapOf<Double, Double>()
    val baseAmbient = mutableListOf<Double>()
    if (curve != null) {
        for ((row, rpm) in curve.rpm.withIndex()) {
            val cell = curve.baseline(row) ?: continue
            val typed = measuredBaselineEdits[rpm]
            base[rpm] = (typed ?: cell.boost) * context.pressureHpaPerUnit
            baseAmbient.add(cell.ambient * context.pressureHpaPerUnit)
        }
    }
    val current = context.current
    val ambient = baseAmbient.minOrNull()?.let { it..baseAmbient.max() }
    val baseAbs = base.entries.mapIndexed { index, (rpm, delta) -> rpm to delta + baseAmbient[index] }.toMap()
    return buildMap {
        val cut = originals.cut
        if (cut != null) {
            val pressureAxis = if (cut.table.first.xAxis?.unit.equals("rpm", ignoreCase = true)) {
                cut.table.first.yAxis
            } else cut.table.first.xAxis
            val axisScale = when (pressureAxis?.unit?.lowercase()) {
                "bar" -> 1000.0
                "kpa" -> 10.0
                "psi" -> 68.9476
                else -> context.cutHpaPerUnit
            }
            val calculated = OverboostCut.fromBaseBoost(
                cut.kind, cut.table.second, baseAbs, axisScale, context.cutHpaPerUnit
            )
            if (calculated != null || context.forceCut) put(FixedDutyMap.CUT, calculated ?: cut.table.second)
        }
        val baseBoost = current.baseBoost
        if (baseBoost != null && ambient != null) {
            BaseBoostMap.propose(baseBoost.second, current.baseBoostFactor?.second, base, ambient).map?.let {
                put(FixedDutyMap.BASE_BOOST, it)
            }
        }
        val fallback = current.fallbackDuty
        if (fallback != null && curve != null && base.isNotEmpty()) {
            val measured = curve.measuredOverAmbient(context.pressureHpaPerUnit)
            for (row in measured.yAxis.indices) for (column in measured.xAxis.indices) {
                val cell = curve.cell(column * 5, row) ?: continue
                val typed = measuredBaselineEdits[measured.yAxis[row]].takeIf { column == 0 }
                val delta = typed ?: cell.boost
                measured.zAxis[row][column] = (delta + cell.ambient) * context.pressureHpaPerUnit
            }
            put(FixedDutyMap.FALLBACK, FallbackDuty.propose(fallback.second, measured, curve.counts()))
        }
        if (base.isNotEmpty() || context.forceCut) {
            originals.kfldrlLowLift?.let { put(FixedDutyMap.LOW_LIFT, it.second) }
        }
    }
}

internal fun heldRunLabel(duty: Int) = "$duty % run"
internal fun heldRunRevision(revision: Int) = "In ${revLabel(revision)}"
