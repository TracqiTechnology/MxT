package domain.session

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract.Header
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import domain.model.ldrpid.BaseBoostRatio
import domain.model.ldrpid.BoostControlProposal
import domain.model.ldrpid.BoostTracking
import domain.model.ldrpid.FileBoostRequest
import domain.model.ldrpid.FixedDutyMeasurements
import domain.model.ldrpid.FixedDutyMeasurements.LogProvenance
import domain.model.ldrpid.FixedDutyRevision
import domain.model.ldrpid.IlimitMaps
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.port.CalibrationMapSlot.KFLDIMX
import domain.port.CalibrationMapSlot.KFLDRL
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.BOOST_CONTROL
import kotlinx.coroutines.withContext

internal fun boostLinearizationProbe() = StepProbe(
    stop = FlowStop(BOOST_CONTROL, "Linearization"),
    maps = { inputs ->
        val run = inputs.map(KFLDRL)?.let(inputs::boostRevisionReader)?.maps
        listOfNotNull(
            run?.kfldrl, inputs.map(KFLDIMX), run?.cut?.table,
            run?.kfldrlLowLift, run?.kfldimxLowLift, run?.baseBoost,
        ).map { it.first }
    },
    prepare = { inputs -> prepareBoostLinearization(inputs) },
)

internal fun StepInputs.boostRevisionReader(drl: FlowTable): BoostRevisionReader = boostReaders.getOrPut(drl) {
    BoostRevisionReader(
        session.ecuModule.workflow, session.binWriter, tables, calibration.allTableDefinitions, drl,
        workspace.openCarHack5120, car.revisions.associate { it.number to it.parent },
        revisionHack5120 = { number -> workspace.revisions.firstOrNull { it.number == number }?.hack5120 },
    ) { number, definitions ->
        if (workspace.revisions.firstOrNull { it.number == number }?.hasOpenDefinition == false) null
        else revisionBin(number)?.let { session.calibration.readTablesFromBin(it, definitions).getOrNull() }
    }
}

private fun StepInputs.boostRevisionNumber(): Int = draft?.number
    ?: workspace.revisions.firstOrNull { it.file == calibration.binFile }?.number
    ?: (target as? WriteTarget.ToNewDraft)?.parent ?: 0

internal fun StepInputs.boostRevision(
    history: BoostRevisionReader,
): FixedDutyRevision.Resolution {
    val number = boostRevisionNumber()
    val parent = draft?.parent ?: car.revisions.firstOrNull { it.number == number }?.parent
    return history.resolve(FixedDutyRevision.Snapshot(number, parent, history.maps), draft != null)
}

internal fun prepareBoostLinearization(inputs: StepInputs, runWorkflow: Boolean = true): StepProposal? {
    val drl = inputs.map(KFLDRL) ?: return null
    val imx = inputs.map(KFLDIMX) ?: return null
    val session = inputs.session
    if (session.ecuModule.workflow.ldrpidWriteBlockedReason(drl.first, imx.first) != null) return null
    if (BaseBoostRatio.refusal(inputs.tables, inputs.calibration.allTableDefinitions) != null) return null
    val logs = inputs.logs("ldrpid")
    if (logs.pending || logs.logs.isEmpty()) return null
    val options = inputs.boostFlowOptions()
    val feedForward = session.settings.feedForward.value
    val hack5120 = session.settings.hack5120.value
    val history = inputs.boostRevisionReader(drl)
    val runMaps = history.maps
    val revision = inputs.boostRevisionNumber()
    val logKeys = logs.logs.map(FlowLog::cacheKey)
    return StepProposal(listOf(
        logKeys, options,
        feedForward, hack5120, inputs.workspace.logHeaders, inputs.workspace.med17LogHeaders,
        inputs.workspace.revisions, inputs.draft, inputs.calibration.allTableDefinitions, revision,
        runMaps, logs.availableRevisions, inputs.workspace.openCarHack5120,
    )) {
        val revisions = logs.logs.map { it.revision }.toSet()
        val (openRun, oscillationRevisions, provenance) = withContext(session.dispatchers.io) {
            val openRun = inputs.boostRevision(history)
            val osc = revisions.filter { it >= 0 && history.isOscillationRunRevision(it) }.toSet()
            val provenance = revisions.associateWith { if (it < 0) LogProvenance.Ordinary else history.logProvenance(it) }
            Triple(openRun, osc, provenance)
        }
        if (openRun.refusal != null || openRun.holdsOscillationRun) return@StepProposal null
        if (!runWorkflow && (openRun.heldDuty != null || openRun.retainedCut)) return@StepProposal null
        if (openRun.heldDuty != null) {
            val draft = inputs.draft
            if (draft != null && withContext(session.dispatchers.io) {
                    history.read(draft.parent)?.maps?.kfldrl?.second != drl.second
                }) return@StepProposal null // The band finishes the draft.
            if (draft == null && revision !in logs.availableRevisions) return@StepProposal null // The band imports the run's log.
        }
        val analysis = inputs.analyzeBoostFlow(drl, imx, logs.logs, openRun, oscillationRevisions, provenance, options, hack5120)
            ?: return@StepProposal null
        val pooled = analysis.pooled
        val proposal = analysis.proposal
        val original = openRun.base?.maps
        val curve = proposal.sweepCurve
        val sweep = curve?.sweep()
        val pressureScale = analysis.pressureScale
        val cutScale = boostRunCutScale(runMaps, inputs.workspace.openCarHack5120)
        buildList {
            val drlWritten = if (openRun.heldDuty != null && original != null) {
                val file = original.kfldrl
                val normalized = if (EcuCalibrationSnapshot.isRpmOnXAxis(file.second)) Map3d.transpose(file.second) else file.second
                proposal.kfldrlToWrite(null, normalized, true)?.let { restoreBoostOrientation(file, it) }
            } else if (proposal.proposesKfldrl) {
                restoreBoostOrientation(drl, proposal.kfldrl)
            } else null
            if (drlWritten != null) {
                add(drlWritten)
                copyBoostTwin(drlWritten, runMaps.kfldrlLowLift)?.let(::add)
            }
            if (proposal.proposesKfldimx) {
                val plan = planKfldimxWithTwin(
                    inputs.calibration.definitionsInBin, inputs.tables, inputs.calibration.binFile,
                    restoreBoostOrientation(imx, proposal.kfldimx), imx.second,
                    runMaps.kfldimxLowLift, inputs.calibration.axisFamilies,
                    checkBatch = session.binWriter::checkBatch,
                )
                addAll(plan.buildBatch())
            }
            if (runWorkflow && original != null) {
                val force = openRun.heldDuty != null || openRun.retainedCut
                val hasBaseline = sweep?.runs?.contains(0) == true
                val products = calculateBoostSweepProducts(
                    runMaps, original, curve, pressureScale, cutScale,
                    boostRunCutAxisScale(runMaps, inputs.workspace.openCarHack5120), force, emptyMap(),
                )
                if (hasBaseline || force) {
                    products.cut?.let { add(requireNotNull(runMaps.cut).table.first to it) }
                }
                if (hasBaseline) products.baseBoost?.let { add(requireNotNull(runMaps.baseBoost).first to it) }
            }
        }
    }
}

internal data class BoostFlowAnalysis(
    val pooled: Map<Header, List<Double>>,
    val proposal: BoostControlProposal.Proposal,
    val minThrottleAngle: Double = 80.0,
) {
    val pressureScale: Double get() = 1.0 / BoostControlProposal.pressureUnitOf(pooled)

    fun pidSweep(): PidSweepInputs? = proposal.sweepCurve?.let { curve ->
        val tracking = BoostTracking.perRpm(pooled, proposal.measured.nonLinearOutput.yAxis, minThrottleAngle)
        pidSweepInputs(curve, tracking, pressureScale, 0 in curve.sweep().runs)
    }
}

internal fun StepInputs.boostFlowOptions(): BoostControlProposal.Options {
    val settings = session.settings.optimizerSettings.value
    return BoostControlProposal.Options(
        mode = if (session.settings.feedForward.value) BoostControlMode.FEED_FORWARD_PRECONTROL
        else BoostControlMode.BOSCH_LINEARIZED_PID,
        toleranceMbar = settings.mapToleranceMbar,
        overheadPercent = settings.kfldimxOverheadPercent,
        minThrottleAngle = settings.minThrottleAngle,
    )
}

/** Parse and classify the selected logs exactly as Boost Control does for its sweep. */
internal suspend fun StepInputs.analyzeBoostFlow(
    drl: FlowTable,
    imx: FlowTable,
    logs: List<FlowLog>,
    resolution: FixedDutyRevision.Resolution,
    oscillationRevisions: Set<Int>,
    provenance: Map<Int, LogProvenance>,
    options: BoostControlProposal.Options,
    hack5120: Boolean,
): BoostFlowAnalysis? {
    val selected = logs.filterNot { it.revision in oscillationRevisions }
    if (selected.isEmpty()) return null

    suspend fun read(picked: List<FlowLog>) = logReader.parseLdrpidLogs(
        session.ecuModule, picked.map { it.file }, "Boost Control", null,
        BoostControlProposal.loadAxisSlope(imx), hack5120,
        onProgress = { _, _ -> },
        minThrottleAngle = options.minThrottleAngle,
    ).me7FormatValues

    val pooled = read(logs)
    val values = if (selected == logs) pooled else read(selected)
    val groups = logs.groupBy { provenance.getValue(it.revision) }
    val sweepGroups = groups.mapNotNull { (kind, files) ->
        val group = try {
            if (files == logs) pooled else if (files == selected) values else read(files)
        } catch (_: IllegalArgumentException) {
            null
        }
        group?.let { FixedDutyMeasurements.LogGroup(kind, it) }
    }
    val sourceDrl = resolution.base?.maps?.kfldrl?.second.takeIf { resolution.heldDuty != null } ?: drl.second
    val ilimitMaps = IlimitMaps.resolve(tables)
    val logHeaders = LogHeaderConfig(me7 = workspace.logHeaders, med17 = workspace.med17LogHeaders)
    val ilimitRead = readBoostIlimitChannelsWithFiles(
        session.ecuModule.platform, selected.map { it.file }, logHeaders,
    )
    val revisionByFile = selected.associate { it.file to it.revision }
    val revisionsByNumber = workspace.revisions.associateBy { it.number }
    val imxByRevision = mutableMapOf<Int, Map3d?>()
    val runFileKfldimxByRow = buildList<Map3d?> {
        for ((file, count) in ilimitRead.rowsPerFile) {
            val rev = revisionByFile[file]
            val revImx = if (rev != null && rev >= 0 && revisionsByNumber[rev]?.hasOpenDefinition != false) {
                imxByRevision.getOrPut(rev) {
                    revisionBin(rev)?.let { revBin ->
                        session.calibration.readTablesFromBin(revBin, listOf(imx.first))
                            .getOrNull()?.firstOrNull()?.second?.let { m ->
                                if (EcuCalibrationSnapshot.isRpmOnXAxis(m)) Map3d.transpose(m) else m
                            }
                    }
                }
            } else null
            repeat(count) { add(revImx) }
        }
    }
    val pressureUnit = BoostControlProposal.pressureUnitOf(values)
    val maxFileRequestMbar = FileBoostRequest.maxRelativeMbar(
        platform = session.ecuModule.platform,
        tables = tables,
        selectedMaps = session.calibration.selectedMapAssignments(),
        hack5120 = hack5120,
        pressureUnit = pressureUnit,
    )
    val boost = BoostControlProposal.inputs(
        values = values,
        kfldrl = sourceDrl,
        kfldimx = imx,
        gateway = session.binWriter,
        options = options,
        ilimitMaps = ilimitMaps,
        ilimitChannels = ilimitRead.channels,
        runFileKfldimxByRow = runFileKfldimxByRow,
        maxFileRequestMbar = maxFileRequestMbar,
    )
    return BoostFlowAnalysis(pooled, BoostControlProposal.propose(boost.copy(sweepLogs = sweepGroups)), options.minThrottleAngle)
}

fun restoreBoostOrientation(stored: FlowTable, proposal: Map3d): FlowTable =
    stored.first to if (EcuCalibrationSnapshot.isRpmOnXAxis(stored.second)) Map3d.transpose(proposal) else proposal
