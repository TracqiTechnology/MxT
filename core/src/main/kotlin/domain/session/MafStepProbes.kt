package domain.session

import data.contract.Me7LogFileContract
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.closedloopfueling.ClosedLoopFuelingCorrectionManager
import domain.model.mlhfm.HousingScaling
import domain.model.mlhfm.MlhfmCurve
import domain.model.openloopfueling.align.AlignedLogs
import domain.model.openloopfueling.align.OpenLoopLogMatcher
import domain.model.openloopfueling.align.OpenLoopPullFilter
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrectionManager
import domain.port.CalibrationMapSlot.MLHFM
import domain.port.ClosedLoopFilterSettings
import domain.port.ClosedLoopLogOutcome
import domain.port.BinWriteGateway
import domain.port.OpenLoopFilterSettings
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.CLOSED_LOOP
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.OPEN_LOOP
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

fun mafCurveDiffers(writer: BinWriteGateway, native: FlowTable?, assumed: Map3d?): Boolean {
    val (definition, current) = native ?: return false
    val curve = assumed ?: return false
    return changesStoredCells(writer, definition, current, MlhfmCurve.forWrite(curve, current))
}

fun calculateClosedLoopMaf(
    table: Map3d,
    logs: Map<Me7LogFileContract.Header, List<Double>>,
    settings: ClosedLoopFilterSettings,
    offset: Double,
) = ClosedLoopFuelingCorrectionManager(
    settings.minThrottleAngle, settings.minRpm, settings.maxDerivative,
    mlofsKgH = offset, useRobustEstimator = settings.useRobustEstimator,
).apply { correct(logs, table) }.closedLoopMlhfmCorrection

fun OpenLoopFilterSettings.mafPullFilter() = OpenLoopPullFilter(
    minThrottleAngle, minRpm, minMe7Points, minAfrPoints, maxAfr, transportLagMs, widebandMe75Mode,
)

fun calculateOpenLoopMaf(
    table: Map3d,
    logs: List<AlignedLogs>,
    settings: OpenLoopFilterSettings,
    offset: Double,
) = OpenLoopMlhfmCorrectionManager(
    settings.minThrottleAngle, settings.minRpm, settings.minMe7Points, settings.minAfrPoints, settings.maxAfr,
    mlofsKgH = offset, stoichAfr = settings.stoichAfr, transportLagMs = settings.transportLagMs,
    widebandMe75Mode = settings.widebandMe75Mode, cleanBinning = settings.cleanBinning,
).apply { correct(logs, table) }.openLoopCorrection

internal fun mafProbe(openLoop: Boolean) = StepProbe(
    stop = FlowStop(if (openLoop) OPEN_LOOP else CLOSED_LOOP, "MLHFM"),
    maps = { inputs -> listOfNotNull(inputs.map(MLHFM)?.first) },
    prepare = { inputs -> prepareMaf(inputs, openLoop) },
)

private fun prepareMaf(inputs: StepInputs, openLoop: Boolean): StepProposal? {
    val (definition, native) = inputs.map(MLHFM) ?: return null
    val settings = inputs.session.settings
    val logs = inputs.logs(if (openLoop) "open-loop" else "closed-loop")
    val afr = if (openLoop) inputs.logs("open-loop-afr") else FlowLogs(emptyList())
    if (logs.pending || afr.pending || (openLoop && logs.logs.isEmpty())) return null
    val diameter = settings.hardware.value.mafHousingMm
    val recordedHousings = settings.mlhfmHousingByCurve.value
    val column = MlhfmCurve.toColumn(native)
    val inFile = recordedHousings[HousingScaling.curveKey(definition, column)]
    if (diameter != null && inFile == null) return null
    val openSettings = settings.loadOpenLoopSettings()
    val closedSettings = settings.loadClosedLoopSettings()
    val manualOffsets = if (openLoop) inputs.session.logs.manualOffsets.value else emptyMap()
    val base = correctionRevision(inputs, logs)
    // Calculate from the revision that produced the correction so a re-read of a successful write
    // cannot apply the same multiplier again.
    if (logs.logs.isNotEmpty() && base == null) return null
    val needsHousingScale = diameter != null && inFile != diameter
    return StepProposal(listOf(
        if (openLoop) openSettings else closedSettings, manualOffsets,
        logs.logs.map(FlowLog::cacheKey), afr.logs.map(FlowLog::cacheKey), diameter, recordedHousings,
        base, base?.lastModified(), base?.length(), inputs.workspace.logHeaders,
    )) {
        val baseMap = if (logs.logs.isEmpty() || needsHousingScale) column else {
            val file = base ?: return@StepProposal null
            withContext(inputs.session.dispatchers.io) {
                inputs.session.calibration.readTablesFromBin(file, listOf(definition)).getOrNull()
                    ?.singleOrNull()?.second?.takeIf { it.zAxis.isNotEmpty() }?.let(MlhfmCurve::toColumn)
            } ?: return@StepProposal null
        }
        val baseDiameter = recordedHousings[HousingScaling.curveKey(definition, baseMap)] ?: inFile
        val differs = baseDiameter != null && diameter != null && baseDiameter != diameter
        val filterOffset = if (openLoop) openSettings.mlofsKgH else closedSettings.mlofsKgH
        val offset = if (differs && filterOffset <= 0.0) MlhfmCurve.detectMlofsKgH(baseMap) else filterOffset
        val starting = if (differs) HousingScaling.scale(baseMap, checkNotNull(baseDiameter), checkNotNull(diameter), offset) else null
        val reader = inputs.logReader
        val proposal = if (openLoop) {
            try {
                val me7 = reader.loadOpenLoopFiles(logs.logs.map { it.file }).logs
                val wideband = reader.loadWidebandFiles(afr.logs.map { it.file }).logs
                val job = currentCoroutineContext()
                val matched = OpenLoopLogMatcher().match(
                    me7, wideband, openSettings.mafPullFilter(), openSettings.stoichAfr,
                    reader::extractEmbeddedAfr, manualOffsets, job::ensureActive,
                )
                if (matched.aligned.isEmpty()) null
                else calculateOpenLoopMaf(starting ?: baseMap, matched.aligned, openSettings, offset)?.let {
                    starting ?: it.fitMlhfm.takeIf { fit -> fit.yAxis.isNotEmpty() } ?: it.correctedMlhfm
                }
            } finally {
                reader.clearOpenLoopLogs()
                reader.clearWidebandLogs()
            }
        } else if (starting != null || logs.logs.isEmpty()) {
            starting
        } else {
            try {
                val data = reader.loadClosedLoopFiles(logs.logs.map { it.file }, "Closed Loop") as? ClosedLoopLogOutcome.Loaded
                data?.let { calculateClosedLoopMaf(baseMap, it.data, closedSettings, offset) }?.let {
                    it.fitMlhfm.takeIf { fit -> fit.yAxis.isNotEmpty() } ?: it.correctedMlhfm
                }
            } finally {
                reader.clearClosedLoopLogs()
            }
        }
        proposal?.let { listOf(definition to MlhfmCurve.forWrite(it, native)) }
    }
}

private fun correctionRevision(inputs: StepInputs, logs: FlowLogs): File? {
    val revisions = logs.logs.map { it.revision }.distinct()
    val parent = when (val target = inputs.target) {
        is WriteTarget.ToDraft -> target.draft.parent
        is WriteTarget.ToNewDraft -> target.parent
        is WriteTarget.Refused -> return null
    }
    // Logs ticked by hand are calculated on the open calibration, as their page does.
    if (logs.customised && logs.logs.isNotEmpty()) return inputs.revisionBin(parent)
    val source = revisions.singleOrNull() ?: return null
    if (source != parent && logs.matchingCorrectionParent != parent) return null
    return inputs.revisionBin(parent)
}
