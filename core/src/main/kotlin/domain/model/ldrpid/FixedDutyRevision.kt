package domain.model.ldrpid

import data.parser.xdf.TableDefinition
import data.project.revLabel
import kotlin.math.roundToInt

/** The current file and its parents, read under the same calibration definition. */
object FixedDutyRevision {
    data class Snapshot(val number: Int, val parent: Int?, val maps: BoostRunMaps) {
        val duty: Int? get() = FixedDutyRun.heldDuty(maps.kfldrl.second)?.roundToInt()
    }

    data class Resolution(
        val base: Snapshot?,
        val heldDuty: Int?,
        val retainedCutDuty: Int?,
        val refusal: String? = null,
        val oscillationBase: Snapshot? = null
    ) {
        /** A retained cut from a run overwritten in the same draft has no recoverable duty. */
        val retainedCut: Boolean get() = retainedCutDuty != null
        val holdsOscillationRun: Boolean get() = oscillationBase != null

        fun caution(revision: Int): String? = when {
            heldDuty != null -> "${revLabel(revision)} holds a $heldDuty % run."
            retainedCutDuty == UNKNOWN_RUN_DUTY -> "${revLabel(revision)} still has a run's overboost cut."
            retainedCutDuty != null -> "${revLabel(revision)} still has the $retainedCutDuty % run's overboost cut."
            oscillationBase != null -> "${revLabel(revision)} holds an oscillation run."
            else -> null
        }
    }

    private const val UNKNOWN_RUN_DUTY = -1

    fun resolve(open: Snapshot, draft: Boolean, read: (Int) -> Snapshot?): Resolution =
        resolve(open, draft, read) { null }

    fun resolve(
        open: Snapshot,
        draft: Boolean,
        read: (Int) -> Snapshot?,
        limiterMax: (TableDefinition) -> Double?
    ): Resolution {
        val line = mutableListOf(open)
        val seen = mutableSetOf(open.number)
        var current = open
        while (current.number != 0) {
            val parent = current.parent ?: return unreadable(current.number)
            if (!seen.add(parent)) return unreadable(parent)
            current = read(parent) ?: return unreadable(parent)
            line.add(current)
        }

        var base = current
        var latestRun: Pair<Snapshot, Snapshot>? = null
        var sawNonFlat = current.duty == null
        var sawNonZeroSteadyI = current.maps.steadyGains?.hasNonZeroSteadyI() == true
        var oscillationBase: Snapshot? = null
        val earlier = mutableListOf(current)
        var resolution = Resolution(base, null, null)
        for (revision in line.asReversed().drop(1)) {
            val cut = revision.maps.cut?.table?.second
            val duty = revision.duty
            val flatRun = duty != null && (sawNonFlat || earlier.any { cutHigher(revision, it) })
            val run = latestRun
            val retainsEarlierCut = run != null && cut != null && cut == run.first.maps.cut?.table?.second &&
                cut != run.second.maps.cut?.table?.second
            val draftCutRaised = draft && revision === open && duty == null &&
                cutHigher(revision, base) && cutHigher(revision, earlier.last()) && matchesRunFloor(revision, base)
            val steadyGains = revision.maps.steadyGains
            val oscRun = steadyGains?.looksLikeOscillationRun(limiterMax) == true && sawNonZeroSteadyI
            if (oscRun) {
                if (oscillationBase == null) oscillationBase = earlier.last()
            } else {
                oscillationBase = null
                if (steadyGains?.hasNonZeroSteadyI() == true) sawNonZeroSteadyI = true
            }
            resolution = when {
                flatRun -> {
                    latestRun = revision to base
                    Resolution(base, duty, null, oscillationBase = oscillationBase)
                }
                retainsEarlierCut -> {
                    val (held, runBase) = requireNotNull(run)
                    base = runBase
                    Resolution(runBase, null, held.duty, oscillationBase = oscillationBase)
                }
                draftCutRaised -> Resolution(base, null, UNKNOWN_RUN_DUTY, oscillationBase = oscillationBase)
                else -> {
                    base = revision
                    Resolution(base, null, null, oscillationBase = oscillationBase)
                }
            }
            if (duty == null) sawNonFlat = true
            earlier.add(revision)
        }
        return resolution
    }

    private fun cutHigher(current: Snapshot, previous: Snapshot): Boolean {
        val a = current.maps.cut?.table?.second ?: return false
        val b = previous.maps.cut?.table?.second ?: return false
        return a.zAxis.size == b.zAxis.size && a.zAxis.indices.any { row ->
            a.zAxis[row].size == b.zAxis[row].size && a.zAxis[row].indices.any { cell ->
                a.zAxis[row][cell] > b.zAxis[row][cell]
            }
        }
    }

    /** A fixed-duty run raises cells to one floor and keeps every original cell above it. */
    private fun matchesRunFloor(current: Snapshot, base: Snapshot): Boolean {
        val raised = current.maps.cut?.table?.second?.zAxis ?: return false
        val original = base.maps.cut?.table?.second?.zAxis ?: return false
        val floor = raised.minOfOrNull { it.minOrNull() ?: return false } ?: return false
        return raised.size == original.size && raised.indices.all { row ->
            raised[row].size == original[row].size && raised[row].indices.all { cell ->
                raised[row][cell] == maxOf(original[row][cell], floor)
            }
        }
    }

    private fun unreadable(revision: Int) =
        Resolution(null, null, null, "Cannot read ${revLabel(revision)} to find the sweep's original maps.")
}
