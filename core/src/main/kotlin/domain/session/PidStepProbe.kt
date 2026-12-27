package domain.session

import domain.math.map.Map3d
import domain.model.ldrpid.BoostControlProposal
import domain.model.pidgains.SteadyGainMaps
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.port.CalibrationMapSlot.KFLDIMX
import domain.port.CalibrationMapSlot.KFLDRL
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.BOOST_CONTROL
import kotlinx.coroutines.withContext

internal fun pidGainProbe() = StepProbe(
    FlowStop(BOOST_CONTROL, "PID gains"),
    maps = { inputs ->
        val module = inputs.session.ecuModule
        val hack = module.workflow.capabilities.has5120Hack && inputs.session.settings.hack5120.value
        val entries = resolvePidGainMaps(inputs.tables, module.mapCatalog, hack, inputs::map).first
        entries.map { it.table.first } + SteadyGainMaps.resolve(inputs.tables, hack, module.workflow.oscillationRun).definitions
    },
    prepare = ::preparePid,
)

private fun preparePid(inputs: StepInputs): StepProposal? {
    val drl = inputs.map(KFLDRL) ?: return null
    val imx = inputs.map(KFLDIMX) ?: return null
    val session = inputs.session
    val module = session.ecuModule
    if (module.workflow.ldrpidWriteBlockedReason(drl.first, imx.first) != null) return null
    val logs = inputs.logs("ldrpid")
    if (logs.pending || logs.logs.isEmpty()) return null
    val hack = module.workflow.capabilities.has5120Hack && session.settings.hack5120.value
    val (entries, normalized) = resolvePidGainMaps(inputs.tables, module.mapCatalog, hack, inputs::map)
    if (entries.isEmpty()) return null
    return StepProposal(listOf(
        drl, imx, entries, hack, logs.logs.map(FlowLog::cacheKey), inputs.workspace.logHeaders,
        inputs.workspace.med17LogHeaders, inputs.workspace.revisions, inputs.draft?.parent,
    )) {
        val history = inputs.boostRevisionReader(drl)
        val shown = withContext(session.dispatchers.io) { inputs.boostRevision(history) }
        if (shown.refusal != null || shown.holdsOscillationRun) return@StepProposal null
        val excluded = withContext(session.dispatchers.io) {
            logs.logs.map { it.revision }.filter { it >= 0 }.distinct().filter(history::isRunRevision).toSet()
        }
        // A grounded 0 % run lets the page choose the sweep-based P/D calculation.
        // Leave that pair to the sweep path rather than announcing the fallback as its result.
        val hasSweepBaseline = withContext(session.dispatchers.io) {
            excluded.any { history.logProvenance(it) == domain.model.ldrpid.FixedDutyMeasurements.LogProvenance.HeldRun(0) }
        }
        val selected = logs.logs.filterNot { it.revision in excluded }
        if (selected.isEmpty()) return@StepProposal null
        val values = inputs.logReader.parseLdrpidLogs(
            module, selected.map(FlowLog::file), "PID gains", null,
            BoostControlProposal.loadAxisSlope(imx), session.settings.hack5120.value,
        ).me7FormatValues
        fun rowsByRpm(map: Map3d) = if (EcuCalibrationSnapshot.isRpmOnXAxis(map)) Map3d.transpose(map) else map
        val proposed = calculateDynamicPidOptimizer(
            values, entries, normalized, rowsByRpm(drl.second), rowsByRpm(imx.second), inputs.car.family, session.binWriter,
        ) ?: return@StepProposal null
        entries.mapNotNull { entry ->
            val map = when (entry.role) {
                PidGainRole.DYNAMIC_P -> proposed.suggestedKfldrq0.takeUnless { hasSweepBaseline }
                PidGainRole.DYNAMIC_I -> proposed.suggestedKfldrq1
                PidGainRole.DYNAMIC_D -> proposed.suggestedKfldrq2.takeUnless { hasSweepBaseline }
            }
            map?.let { entry.table.first to Map3d(emptyArray(), emptyArray(), it.zAxis) }
        }
    }
}
