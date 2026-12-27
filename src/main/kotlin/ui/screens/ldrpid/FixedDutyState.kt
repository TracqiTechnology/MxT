package ui.screens.ldrpid

import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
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
    val cutHpaPerUnit: Double,
    val cutAxisHpaPerUnit: Double? = cutHpaPerUnit,
    /** Selected log revisions that hold a fixed-duty or oscillation run (from [LdrpidViewModel]'s `SweepRead`). */
    val runLogRevisions: Set<Int> = emptySet(),
    /** Selected log revisions checked for [runLogRevisions]; null until `SweepRead` has classified them. */
    val checkedLogRevisions: Set<Int>? = null
) {
    val originals: BoostRunMaps? get() = history.base?.maps
    val activeDuty: Int? get() = history.heldDuty
    val warning: String? get() = revision?.let(history::caution)
    val forceCut: Boolean get() = activeDuty != null || history.retainedCut
    val holdsOscillationRun: Boolean get() = history.holdsOscillationRun
    val isFixedDutyBlocked: Boolean get() = activeDuty != null || history.retainedCut
}

data class PendingSweepWrite(
    val target: WriteTarget,
    val load: Long,
    val commit: Long,
    val duty: Int?,
    val names: List<String>,
    val batch: List<Pair<TableDefinition, Map3d>>,
    val plan: SharedAxisWritePlan?,
    val warnings: List<String>
) {
    val revision: Int get() = when (target) {
        is WriteTarget.ToDraft -> target.draft.number
        is WriteTarget.ToNewDraft -> target.number
        is WriteTarget.Refused -> error(target.reason)
    }
}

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
    val baseline = curve?.rpm?.mapIndexedNotNull { row, rpm ->
        val cell = curve.baseline(row) ?: return@mapIndexedNotNull null
        BaselinePressure(
            rpm,
            (measuredBaselineEdits[rpm] ?: cell.boost) * context.pressureHpaPerUnit,
            cell.ambient * context.pressureHpaPerUnit
        )
    }.orEmpty()
    val base = baseline.associate { it.rpm to it.overAmbient }
    val baseAbs = baseline.associate { it.rpm to it.overAmbient + it.ambient }
    val ambient = baseline.minOfOrNull { it.ambient }?.let { it..baseline.maxOf { sample -> sample.ambient } }
    val current = context.current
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
                else -> context.cutAxisHpaPerUnit
            }
            val calculated = if (context.cutHpaPerUnit.isFinite() && axisScale != null && axisScale.isFinite()) {
                OverboostCut.fromBaseBoost(
                    cut.kind, cut.table.second, baseAbs, axisScale, context.cutHpaPerUnit
                )
            } else null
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

private data class BaselinePressure(val rpm: Double, val overAmbient: Double, val ambient: Double)

internal fun heldRunLabel(duty: Int) = "$duty % run"
internal fun heldRunRevision(revision: Int) = "In ${revLabel(revision)}"
