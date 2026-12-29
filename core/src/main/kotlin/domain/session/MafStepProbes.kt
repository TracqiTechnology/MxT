package domain.session

import data.contract.Me7LogFileContract
import data.project.draft.DraftCar
import data.project.draft.DraftState
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.CalibrationDefaults
import domain.model.closedloopfueling.ClosedLoopFuelingCorrection
import domain.model.closedloopfueling.ClosedLoopFuelingCorrectionManager
import domain.model.maf.KfkhfmResidual
import domain.model.maf.MafCorrection
import domain.model.maf.MafLimits
import domain.model.maf.MafLoggedRow
import domain.model.maf.MafMaps
import domain.model.maf.mafAirflow
import domain.model.mlhfm.HousingScaling
import domain.model.mlhfm.MlhfmCurve
import domain.model.openloopfueling.align.AlignedLogs
import domain.model.openloopfueling.align.OpenLoopLogMatcher
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.model.openloopfueling.align.OpenLoopPullFilter
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrectionManager
import domain.port.CalibrationMapSlot.MLHFM
import domain.port.ClosedLoopFilterSettings
import domain.port.ClosedLoopLogOutcome
import domain.port.DraftRepository
import domain.port.BinWriteGateway
import domain.port.OpenLoopFilterSettings
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.MAF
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

/** The maps beside MLHFM on the MAF page, those of them a definition holds. */
data class MafTables(
    val kfkhfm: FlowTable? = null,
    val kfmldmx: FlowTable? = null,
    val mlmax: FlowTable? = null,
    val mlofs: FlowTable? = null,
) {
    /** The names of the maps the page writes that the definition lacks. */
    val missing: List<String>
        get() = listOfNotNull("KFKHFM".takeIf { kfkhfm == null }, "KFMLDMX".takeIf { kfmldmx == null }, "MLMAX".takeIf { mlmax == null })
}

fun mafTables(tables: List<FlowTable>): MafTables =
    MafTables(MafMaps.kfkhfm(tables), MafMaps.kfmldmx(tables), MafMaps.mlmax(tables), MafMaps.mlofs(tables))

/**
 * True when the open draft's FKKVS is not its parent's, or that cannot be told. The learned trims were recorded with
 * the parent's: correcting MLHFM from them as well would take the same error out twice.
 */
fun draftChangesFkkvs(drafts: DraftRepository, car: DraftCar, definitions: List<TableDefinition>): Boolean {
    if (drafts.stateOf(car) !is DraftState.Open) return false
    if (definitions.isEmpty()) return true
    val changed = drafts.changedMaps(car, definitions) ?: return true
    return changed.any { name -> FKKVS_NAME.containsMatchIn(name.trim()) }
}

private val FKKVS_NAME = Regex("""^\[?FKKVS(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)

/** The closed- and open-loop corrections of one set of logs, in one curve. Null when neither has logs. */
fun calculateMaf(
    table: Map3d,
    closedLogs: Map<Me7LogFileContract.Header, List<Double>>,
    openLogs: List<AlignedLogs>,
    closedSettings: ClosedLoopFilterSettings,
    openSettings: OpenLoopFilterSettings,
): MafCorrection? {
    val column = MlhfmCurve.toColumn(table)
    val closed = closedLogs.takeIf { !it[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER].isNullOrEmpty() }
        ?.let { calculateClosedLoopMaf(column, it, closedSettings, closedSettings.mlofsKgH) }
    val open = openLogs.takeIf { it.isNotEmpty() }?.let { calculateOpenLoopMaf(column, it, openSettings, openSettings.mlofsKgH) }
    return MafCorrection.combine(column, closed, open, closedSettings.mlofsKgH, openSettings.mlofsKgH)
}

/** The value [axis] holds nearest to [value]; [value] itself where it cannot hold it, so the write refuses it. */
private fun BinWriteGateway.storedNearest(axis: AxisDefinition, value: Double): Double {
    val half = storageStep(axis) / 2
    val up = storedValue(axis, value + half)
    return if (up == value + half) storedValue(axis, value) else up
}

/** The first value [axis] holds that is not below [value]; [value] itself where it cannot hold it. */
private fun BinWriteGateway.storedUp(axis: AxisDefinition, value: Double): Double {
    val stored = storedValue(axis, value)
    if (stored >= value - 1e-9) return stored
    val next = value + storageStep(axis)
    val up = storedValue(axis, next)
    return if (up == next) value else up
}

private fun BinWriteGateway.storageStep(axis: AxisDefinition): Double =
    kotlin.math.abs(decodeRaw(axis, 1) - decodeRaw(axis, 0))

/** What goes into the three maps beside MLHFM, and what the logs show of the two limits. Null maps are absent. */
data class MafMapProposal(
    val kfkhfm: Map3d? = null,
    val kfmldmx: Map3d? = null,
    val mlmax: Map3d? = null,
    /** kg/h; null without logs. */
    val highestAirflow: Double? = null,
) {
    fun liftedCells(file: Map3d?): Int {
        val proposed = kfmldmx ?: return 0
        if (file == null) return 0
        return proposed.zAxis.indices.sumOf { r -> proposed.zAxis[r].indices.count { proposed.zAxis[r][it] != file.zAxis[r][it] } }
    }
}

/**
 * KFKHFM, KFMLDMX and MLMAX for [curve], the MLHFM to be written. [tables] are the maps of the file written into;
 * [recordedCurve] and [recordedKfkhfm] are those of the revision the logs ran with. The limits compare with the file
 * written into, so that neither is ever lowered. [logs] are all rows of every log, whatever loop they ran in. KFKHFM
 * cells [typed] and written from [source] stay as the file has them.
 */
fun proposeMafMaps(
    writer: BinWriteGateway,
    tables: MafTables,
    mlhfm: TableDefinition,
    recordedCurve: Map3d,
    recordedKfkhfm: Map3d?,
    curve: Map3d,
    closed: ClosedLoopFuelingCorrection?,
    logs: List<Map<Me7LogFileContract.Header, List<Double>>>,
    mlofsKgH: Double,
    typed: MafTypedCells,
    source: MafProposalSource?,
): MafMapProposal {
    val rows = mafLoggedRows(writer, tables, mlhfm, curve, logs)
    val kfkhfm = tables.kfkhfm?.let { (definition, map) ->
        val proposed = KfkhfmResidual.propose(
            map, recordedKfkhfm ?: map, closed?.samples.orEmpty(), recordedCurve, curve, mlofsKgH,
            CalibrationDefaults.MAF_KFKHFM_MIN_ROWS,
        ) { writer.storedNearest(definition.zAxis, it) }
        typed.keep(source, definition, map, proposed)
    }
    val kfmldmx = tables.kfmldmx?.let { (definition, map) ->
        MafLimits.kfmldmx(map, rows, CalibrationDefaults.MAF_LIMIT_MARGIN) { writer.storedUp(definition.zAxis, it) }
    }
    val mlmax = tables.mlmax?.let { (definition, map) ->
        scalarProposal(MafLimits.mlmax(map.zAxis[0][0], rows) { writer.storedUp(definition.zAxis, it) })
    }
    return MafMapProposal(kfkhfm, kfmldmx, mlmax, MafLimits.highestAirflow(rows))
}

/** Every logged row with its airflow on [curve], in kg/h less MLOFS. */
private fun mafLoggedRows(
    writer: BinWriteGateway,
    tables: MafTables,
    mlhfm: TableDefinition,
    curve: Map3d,
    logs: List<Map<Me7LogFileContract.Header, List<Double>>>,
): List<MafLoggedRow> {
    // A definition may show MLHFM in g/s; the limits are kg/h.
    val perKgH = if (MafMaps.inGramsPerSecond(mlhfm)) 3.6 else 1.0
    // What the curve's equation has already taken off, such as 0.1 * X - 200, is not taken off again.
    val removed = maxOf(0.0, -writer.decodeRaw(mlhfm.zAxis, 0)) * perKgH
    val mlofs = tables.mlofs?.second?.zAxis?.get(0)?.get(0) ?: (MlhfmCurve.detectMlofsKgH(curve) * perKgH)
    val inCurve = maxOf(0.0, mlofs - removed) / perKgH
    return logs.flatMap { log ->
        val voltage = log[Me7LogFileContract.Header.MAF_VOLTAGE_HEADER].orEmpty()
        val throttle = log[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
        val rpm = log[Me7LogFileContract.Header.RPM_COLUMN_HEADER].orEmpty()
        if (throttle.size != voltage.size || rpm.size != voltage.size) emptyList() else voltage.indices
            .filter { voltage[it].isFinite() }
            .map { MafLoggedRow(throttle[it], rpm[it], mafAirflow(curve, voltage[it], inCurve) * perKgH) }
    }
}

/** The writes of the maps whose stored cells the page or the step would change, MLHFM first. */
fun mafWrites(
    writer: BinWriteGateway,
    tables: MafTables,
    mlhfm: FlowTable,
    curve: Map3d,
    proposal: MafMapProposal,
): List<Pair<TableDefinition, Map3d>> = buildList {
    if (mafCurveDiffers(writer, mlhfm, curve)) add(mlhfm.first to MlhfmCurve.forWrite(curve, mlhfm.second))
    listOf(tables.kfkhfm to proposal.kfkhfm, tables.kfmldmx to proposal.kfmldmx, tables.mlmax to proposal.mlmax)
        .forEach { (table, values) ->
            if (table != null && values != null && changesStoredCells(writer, table.first, table.second, values)) {
                add(table.first to values)
            }
        }
}

internal fun mafProbe(typed: MafTypedCells) = StepProbe(
    stop = FlowStop(MAF, "MLHFM"),
    maps = { inputs ->
        val tables = mafTables(inputs.tables)
        listOfNotNull(inputs.map(MLHFM), tables.kfkhfm, tables.kfmldmx, tables.mlmax).map { it.first }
    },
    prepare = { prepareMaf(it, typed) },
)

private fun prepareMaf(inputs: StepInputs, typed: MafTypedCells): StepProposal? {
    val mlhfm = inputs.map(MLHFM) ?: return null
    val (definition, native) = mlhfm
    val settings = inputs.session.settings
    // One ME7 log set: every log ticked under either of the two names the steps had.
    val selection = inputs.logs("closed-loop")
    val wideband = inputs.logs("open-loop-afr")
    if (selection.pending || wideband.pending) return null
    val logs = selection.logs
    val diameter = settings.hardware.value.mafHousingMm
    val recordedHousings = settings.mlhfmHousingByCurve.value
    val column = MlhfmCurve.toColumn(native)
    val inFile = recordedHousings[HousingScaling.curveKey(definition, column)]
    if (diameter != null && inFile == null) return null
    val openSettings = settings.loadOpenLoopSettings()
    val closedSettings = settings.loadClosedLoopSettings()
    val manualOffsets = inputs.session.logs.manualOffsets.value
    val base = correctionRevision(inputs, selection)
    // Calculate from the revision that produced the correction so a re-read of a successful write
    // cannot apply the same multiplier again.
    if (logs.isNotEmpty() && base == null) return null
    val tables = mafTables(inputs.tables)
    // The same record the page asks, under what this proposal is worked out from.
    val source = (inputs.target as? WriteTarget.ToDraft)?.let { target ->
        MafProposalSource(
            target.draft, logs.mapTo(HashSet()) { MafProposalSource.file(it.file) },
            wideband.logs.mapTo(HashSet()) { MafProposalSource.file(it.file) },
            closedSettings, openSettings, manualOffsets, diameter,
        )
    }
    return StepProposal(listOf(
        closedSettings, openSettings, manualOffsets, logs.map(FlowLog::cacheKey), typed.record.value,
        wideband.logs.map(FlowLog::cacheKey), diameter, recordedHousings,
        base, base?.lastModified(), base?.length(), inputs.workspace.logHeaders,
    )) {
        val writer = inputs.session.binWriter
        if (diameter != null && inFile != null && inFile != diameter) {
            // A new housing has no logs: its first curve is the file's, scaled by area.
            val offset = closedSettings.mlofsKgH.takeIf { it > 0.0 } ?: MlhfmCurve.detectMlofsKgH(column)
            val scaled = HousingScaling.scale(column, inFile, diameter, offset)
            return@StepProposal mafWrites(writer, tables, mlhfm, scaled, MafMapProposal())
        }
        val counted = if (diameter == null) logs else logs.filter { log ->
            val curve = inputs.revisionBin(log.revision)?.let { inputs.readMaps(it, listOf(definition)) }
                ?.firstOrNull()?.takeIf { it.second.zAxis.isNotEmpty() }
            curve != null && recordedHousings[HousingScaling.curveKey(definition, MlhfmCurve.toColumn(curve.second))] == diameter
        }
        if (counted.isEmpty()) return@StepProposal null
        val wanted = listOfNotNull(mlhfm, tables.kfkhfm).map { it.first }
        val read = inputs.readMaps(checkNotNull(base), wanted)?.filter { it.second.zAxis.isNotEmpty() }?.toMap()
            ?: return@StepProposal null
        val baseCurve = read[definition]?.let(MlhfmCurve::toColumn) ?: return@StepProposal null
        // As on the page: no log corrects a parent curve made for another housing than the car's.
        val made = recordedHousings[HousingScaling.curveKey(definition, baseCurve)]
        if (diameter != null && made != null && made != diameter) return@StepProposal null
        val reader = inputs.logReader
        val files = counted.map { it.file }
        try {
            val closedData = (reader.loadClosedLoopFiles(files, "MAF") as? ClosedLoopLogOutcome.Loaded)?.data.orEmpty()
            val me7 = reader.loadOpenLoopFiles(files).logs
            val afr = reader.loadWidebandFiles(wideband.logs.map { it.file }).logs
            val job = currentCoroutineContext()
            val matched = OpenLoopLogMatcher().match(
                me7, afr, openSettings.mafPullFilter(), openSettings.stoichAfr,
                reader::extractEmbeddedAfr, manualOffsets, job::ensureActive,
            )
            val own = calculateMaf(baseCurve, closedData, matched.aligned, closedSettings, openSettings)
                ?: return@StepProposal null
            val correction = typed.fit(source)?.of(own) ?: own
            val curve = typed.keep(source, definition, column, correction.fitMlhfm)
            val proposal = proposeMafMaps(
                writer, tables, definition, baseCurve, tables.kfkhfm?.let { read[it.first] }, curve, correction.closed,
                listOf(closedData) + me7.map { it.data }, correction.mlofsKgH, typed, source,
            )
            mafWrites(writer, tables, mlhfm, curve, proposal)
        } finally {
            reader.clearClosedLoopLogs()
            reader.clearOpenLoopLogs()
            reader.clearWidebandLogs()
        }
    }
}

private suspend fun StepInputs.readMaps(file: File, definitions: List<TableDefinition>): List<FlowTable>? =
    withContext(session.dispatchers.io) { session.calibration.readTablesFromBin(file, definitions).getOrNull() }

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
