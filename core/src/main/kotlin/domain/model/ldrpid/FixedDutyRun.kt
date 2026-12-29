package domain.model.ldrpid

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.math.storedAtOrBelow
import kotlin.math.abs

object FixedDutyRun {
    sealed interface RunPlan {
        data class Write(val batch: List<Pair<TableDefinition, Map3d>>, val cut: CutChange?) : RunPlan
        data class Refused(val reason: String) : RunPlan
    }

    data class CutChange(val table: Map3d, val beforeHpa: Double, val afterHpa: Double)

    /** Decoded cells from a held run have the same count, and thus the same engineering value. */
    fun heldDuty(kfldrl: Map3d, halfStep: Double = 0.0): Double? {
        val first = kfldrl.zAxis.firstOrNull()?.firstOrNull()?.takeIf { it.isFinite() } ?: return null
        return first.takeIf {
            kfldrl.zAxis.all { row -> row.isNotEmpty() && row.all { it.isFinite() && abs(it - first) <= halfStep } }
        }
    }

    fun plan(
        duty: Int,
        sweep: FixedDutySweep.State,
        maps: BoostRunMaps,
        cutChange: () -> CutChange? = { null },
        storedValue: (AxisDefinition, Double) -> Double = { _, value -> value },
        validate: (List<Pair<TableDefinition, Map3d>>) -> String?
    ): RunPlan {
        if (duty !in 0..95 || duty % FixedDutySweep.DUTY_STEP != 0) {
            return RunPlan.Refused("Choose a run duty from 0 % to 95 % in steps of 5 %.")
        }
        val limit = if (sweep.highestLogged < 0) 0 else minOf(95, sweep.highestLogged + FixedDutySweep.MAX_RUN_GAP)
        if (duty > limit) {
            return RunPlan.Refused(
                if (sweep.highestLogged < 0) "With no logs, only a 0 % run is offered."
                else "A run may be at most 10 % above the ${sweep.highestLogged} % already logged."
            )
        }

        // ME7 Funktionsrahmen 144717–144726; MED17 Funktionsrahmen 111355–111367.
        // Application mode can override KFLDRL, and LDTVMA limits the resulting duty.
        val codeword = maps.cwmdapp?.second?.finiteScalar()
        if (codeword == null && (maps.cwmdapp != null || "CWMDAPP" in maps.unreadableRunScalars)) {
            return RunPlan.Refused("Cannot read CWMDAPP in this file.")
        }
        if (codeword != null && codeword != 0.0) return RunPlan.Refused("CWMDAPP is not 0 in this file.")
        val upperLimit = maps.tvldmx?.second?.finiteScalar()
        if (upperLimit == null && (maps.tvldmx != null || "TVLDMX" in maps.unreadableRunScalars)) {
            return RunPlan.Refused("Cannot read TVLDMX in this file.")
        }
        if (upperLimit != null && duty > upperLimit) return RunPlan.Refused("$duty % is above TVLDMX ($upperLimit %).")

        val cut = if (duty > 0 && maps.cut != null) cutChange() else null
        val batch = buildList {
            val mainAxis = maps.kfldrl.first.zAxis
            val mainDuty = storedAtOrBelow(mainAxis, duty.toDouble()) { storedValue(mainAxis, it) }
            add(maps.kfldrl.first to BoostControlProposal.heldRun(maps.kfldrl.second, mainDuty))
            maps.kfldrlLowLift?.let { (definition, original) ->
                val twinDuty = storedAtOrBelow(definition.zAxis, duty.toDouble()) { storedValue(definition.zAxis, it) }
                add(definition to BoostControlProposal.heldRun(original, twinDuty))
            }
            if (cut != null) add(requireNotNull(maps.cut).table.first to cut.table)
        }
        return validate(batch)?.let { RunPlan.Refused(it) } ?: RunPlan.Write(batch, cut)
    }

    private fun Map3d.finiteScalar(): Double? = zAxis.singleOrNull()?.singleOrNull()?.takeIf { it.isFinite() }
}
