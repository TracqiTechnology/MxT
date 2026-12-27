package domain.session

import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import domain.model.ldrpid.BoostControlProposal
import domain.model.ldrpid.FixedDutyMeasurements
import domain.model.ldrpid.FixedDutyMeasurements.LogProvenance
import domain.model.ldrpid.FixedDutyRevision
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.port.CalibrationMapSlot.KFLDIMX
import domain.port.CalibrationMapSlot.KFLDRL
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.BOOST_CONTROL
import kotlinx.coroutines.withContext

internal fun boostLinearizationProbe() = StepProbe(
    stop = FlowStop(BOOST_CONTROL, "Measured"),
    maps = { inputs -> listOfNotNull(inputs.map(KFLDRL)?.first, inputs.map(KFLDIMX)?.first) },
    prepare = ::prepareBoostLinearization,
)

internal fun StepInputs.boostRevisionReader(drl: FlowTable): BoostRevisionReader = BoostRevisionReader(
    session.ecuModule.workflow, session.binWriter, tables, calibration.allTableDefinitions, drl,
    workspace.openCarHack5120, car.revisions.associate { it.number to it.parent },
) { number, definitions ->
    if (workspace.revisions.firstOrNull { it.number == number }?.hasOpenDefinition == false) null
    else revisionBin(number)?.let { session.calibration.readTablesFromBin(it, definitions).getOrNull() }
}

internal fun StepInputs.boostRevision(
    history: BoostRevisionReader,
): FixedDutyRevision.Resolution {
    val number = draft?.number ?: workspace.revisions.firstOrNull { it.file == calibration.binFile }?.number
        ?: (target as? WriteTarget.ToNewDraft)?.parent ?: 0
    val parent = draft?.parent ?: car.revisions.firstOrNull { it.number == number }?.parent
    return history.resolve(FixedDutyRevision.Snapshot(number, parent, history.maps), draft != null)
}

private fun prepareBoostLinearization(inputs: StepInputs): StepProposal? {
    val drl = inputs.map(KFLDRL) ?: return null
    val imx = inputs.map(KFLDIMX) ?: return null
    val session = inputs.session
    if (session.ecuModule.workflow.ldrpidWriteBlockedReason(drl.first, imx.first) != null) return null
    val logs = inputs.logs("ldrpid")
    if (logs.pending || logs.logs.isEmpty()) return null
    val settings = session.settings.optimizerSettings.value
    val feedForward = session.settings.feedForward.value
    val hack5120 = session.settings.hack5120.value
    val logKeys = logs.logs.map(FlowLog::cacheKey)
    return StepProposal(listOf(
        logKeys, settings.mapToleranceMbar, settings.kfldimxOverheadPercent, settings.minThrottleAngle,
        feedForward, hack5120, inputs.workspace.logHeaders, inputs.workspace.med17LogHeaders,
        inputs.workspace.revisions, inputs.draft?.parent, inputs.calibration.allTableDefinitions,
    )) {
        val history = inputs.boostRevisionReader(drl)
        val revisions = logs.logs.map { it.revision }.toSet()
        val (openRun, oscillationRevisions, provenance) = withContext(session.dispatchers.io) {
            val openRun = inputs.boostRevision(history)
            val osc = revisions.filter { it >= 0 && history.isOscillationRunRevision(it) }.toSet()
            val provenance = revisions.associateWith { if (it < 0) LogProvenance.Ordinary else history.logProvenance(it) }
            Triple(openRun, osc, provenance)
        }
        if (openRun.refusal != null || openRun.heldDuty != null || openRun.holdsOscillationRun ||
            openRun.retainedCut
        ) return@StepProposal null
        val selected = logs.logs.filterNot { it.revision in oscillationRevisions }
        if (selected.isEmpty()) return@StepProposal null

        suspend fun read(picked: List<FlowLog>) = inputs.logReader.parseLdrpidLogs(
            session.ecuModule, picked.map { it.file }, "Boost Control", null,
            BoostControlProposal.loadAxisSlope(imx), hack5120,
        ) { _, _ -> }.me7FormatValues

        val values = read(selected)
        val groups = logs.logs.groupBy { provenance.getValue(it.revision) }
        val sweepGroups = groups.mapNotNull { (kind, files) ->
            val group = try {
                if (files == selected) values else read(files)
            } catch (_: IllegalArgumentException) {
                null
            }
            group?.let { FixedDutyMeasurements.LogGroup(kind, it) }
        }
        val proposal = BoostControlProposal.propose(BoostControlProposal.inputs(
            values, drl.second, imx, session.binWriter,
            BoostControlProposal.Options(
                mode = if (feedForward) BoostControlMode.FEED_FORWARD_PRECONTROL else BoostControlMode.BOSCH_LINEARIZED_PID,
                toleranceMbar = settings.mapToleranceMbar,
                overheadPercent = settings.kfldimxOverheadPercent,
                minThrottleAngle = settings.minThrottleAngle,
            ),
        ).copy(sweepLogs = sweepGroups))
        // In sweep mode the normal write is hidden until its required runs are present.
        if (!feedForward && (proposal.sweepCurve?.sweep()?.complete != true)) return@StepProposal null
        buildList {
            if (proposal.proposesKfldrl) add(restoreBoostOrientation(drl, proposal.kfldrl))
            if (proposal.proposesKfldimx) {
                val plan = SharedAxisWritePlanner.planSingleWithSiblings(
                    inputs.calibration.definitionsInBin, inputs.tables, inputs.calibration.binFile,
                    restoreBoostOrientation(imx, proposal.kfldimx), imx.second,
                    checkBatch = session.binWriter::checkBatch,
                )
                addAll(plan.buildBatch())
            }
        }
    }
}

fun restoreBoostOrientation(stored: FlowTable, proposal: Map3d): FlowTable =
    stored.first to if (EcuCalibrationSnapshot.isRpmOnXAxis(stored.second)) Map3d.transpose(proposal) else proposal
