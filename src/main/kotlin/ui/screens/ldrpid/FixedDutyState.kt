package ui.screens.ldrpid

import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import data.project.revLabel
import domain.math.map.Map3d
import domain.model.ldrpid.BoostRunMaps
import domain.model.ldrpid.FixedDutyRevision
import domain.model.sharedaxis.SharedAxisWritePlan
import domain.session.calculateBoostSweepProducts

enum class FixedDutyMap(val symbol: String) {
    BASE_BOOST("KFDPVDPU"), CUT("KFDLULS");

    fun table(maps: BoostRunMaps?): Pair<TableDefinition, Map3d>? = when (this) {
        BASE_BOOST -> maps?.baseBoost
        CUT -> maps?.cut?.table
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
    val products = calculateBoostSweepProducts(
        context.current, originals, proposal?.sweepCurve, context.pressureHpaPerUnit,
        context.cutHpaPerUnit, context.cutAxisHpaPerUnit, context.forceCut, measuredBaselineEdits,
    )
    return buildMap {
        products.cut?.let { put(FixedDutyMap.CUT, it) }
        products.baseBoost?.let { put(FixedDutyMap.BASE_BOOST, it) }
    }
}

/** What the finishing write can hold: calculated or typed. Base boost needs its 0 % run, also for a map typed earlier. */
internal fun LdrpidUiState.sweepMaps(): Map<FixedDutyMap, Map3d> =
    (sweepProducts() + sweepEdits).filterKeys { it != FixedDutyMap.BASE_BOOST || 0 in sweep.runs }

internal fun heldRunLabel(duty: Int) = "$duty % run"
internal fun heldRunRevision(revision: Int) = "In ${revLabel(revision)}"
