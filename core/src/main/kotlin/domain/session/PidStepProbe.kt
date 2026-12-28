package domain.session

import domain.math.map.Map3d
import domain.model.ldrpid.BoostControlProposal
import domain.model.ldrpid.FixedDutyMeasurements.LogProvenance
import domain.model.pidgains.GainFactors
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
    val logs = inputs.logs("pid-gains")
    val sweepLogs = inputs.logs("ldrpid")
    if (logs.pending || sweepLogs.pending || (logs.logs.isEmpty() && sweepLogs.logs.isEmpty())) return null
    val has5120 = module.workflow.capabilities.has5120Hack
    val carHack = session.settings.hack5120.value
    val hack = has5120 && carHack
    val (entries, normalized) = resolvePidGainMaps(inputs.tables, module.mapCatalog, hack, inputs::map)
    if (entries.isEmpty()) return null
    val factorState = GainFactors.resolve(module.workflow.oscillationRun?.gainFactors, inputs.tables)
    val options = inputs.boostFlowOptions()
    val normalizedKey = normalized.mapValues { (_, map) -> listOf(map.forAnalysis, map.zScale, map.transposed) }
    return StepProposal(listOf(
        drl, imx, entries, normalizedKey, carHack, logs.logs.map(FlowLog::cacheKey), sweepLogs.logs.map(FlowLog::cacheKey),
        logs.pidOptimizerBlocked, inputs.workspace.logHeaders,
        inputs.workspace.med17LogHeaders, inputs.workspace.revisions, inputs.workspace.openCarHack5120, inputs.draft,
        factorState, options,
    )) {
        val history = inputs.boostRevisionReader(drl)
        val (shown, provenance, oscillations) = withContext(session.dispatchers.io) {
            val revisions = (logs.logs + sweepLogs.logs).map(FlowLog::revision).toSet()
            val resolution = inputs.boostRevision(history)
            val provenance = revisions.associateWith { if (it < 0) LogProvenance.Ordinary else history.logProvenance(it) }
            val oscillations = revisions.filter { it >= 0 && history.isOscillationRunRevision(it) }.toSet()
            Triple(resolution, provenance, oscillations)
        }
        if (shown.refusal != null || shown.holdsOscillationRun) return@StepProposal null
        val sweep = if (sweepLogs.logs.any { provenance[it.revision] == LogProvenance.HeldRun(0) }) {
            inputs.analyzeBoostFlow(drl, imx, sweepLogs.logs, shown, oscillations, provenance, options, carHack)?.pidSweep()
        } else null
        val selected = logs.logs.filterNot { it.revision in oscillations || provenance[it.revision] is LogProvenance.HeldRun }
        val values = if (selected.isEmpty()) emptyMap() else {
            inputs.logReader.parseLdrpidLogs(
                module, selected.map(FlowLog::file), "PID gains", null,
                BoostControlProposal.loadAxisSlope(imx), carHack,
            ).me7FormatValues
        }
        fun rowsByRpm(map: Map3d) = if (EcuCalibrationSnapshot.isRpmOnXAxis(map)) Map3d.transpose(map) else map
        val optimizer = if (logs.pidOptimizerBlocked || values.isEmpty()) null else calculateDynamicPidOptimizer(
            values, entries, normalized, rowsByRpm(drl.second), rowsByRpm(imx.second), session.context.family, session.binWriter,
        )
        val proposed = calculateDynamicPid(
            DynamicPidInputs(
                entries, normalized, pidDynamicToReal(entries, normalized, has5120, hack), optimizer,
                sweep, factorState, edited = emptyMap(), declined = emptyMap(), holdsOscillationRun = false,
                lastSuggested = emptyMap(),
            ),
            pidOperatingPoints(values, 1.0 / BoostControlProposal.pressureUnitOf(values)),
            session.binWriter::storedValue,
        )
        entries.mapNotNull { entry ->
            proposed.dynamicSuggestions[entry.symbol]?.let { entry.table.first to Map3d(emptyArray(), emptyArray(), it.zAxis) }
        }
    }
}
