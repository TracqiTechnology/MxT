package domain.session

import domain.model.range.RangeAxes
import domain.model.range.RangeCodec
import domain.model.range.RangeMapOnAxis
import domain.model.range.RangeQuantity
import domain.model.range.RangeRow
import domain.model.range.RangeSpec
import domain.model.range.RangeStorage
import domain.model.range.RangeStorageKey
import domain.model.range.RangeWritePlanner
import domain.port.BinWriteGateway
import domain.port.LogSessionRepository
import ecu.api.EcuModule
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.RANGE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.logging.Level
import java.util.logging.Logger

data class RangeLogPeaks(val load: Double?, val rpm: Double?, val unread: List<String>)

suspend fun readRangeLogPeaks(
    reader: LogSessionRepository,
    module: EcuModule,
    files: List<File>,
): RangeLogPeaks {
    var load: Double? = null
    var rpm: Double? = null
    val unread = mutableListOf<String>()
    for (file in files) {
        val summary = try {
            reader.summarizeKfmiopEnvelope(module, listOf(file), null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.getLogger(RangeLogPeaks::class.java.name).log(Level.FINE, "Could not read a Range log", e)
            null
        }
        currentCoroutineContext().ensureActive()
        // A parser gives nothing both for a file it cannot read and for one with nothing to count.
        if (summary == null) {
            unread += file.name
            continue
        }
        load = maxOf(load ?: summary.peakLoadPercent, summary.peakLoadPercent)
        if (summary.peakRpm > 0.0) rpm = maxOf(rpm ?: summary.peakRpm, summary.peakRpm)
    }
    return RangeLogPeaks(load, rpm, unread)
}

fun calculateRangeRow(storage: RangeStorage, top: Double) =
    RangeRow.propose(
        storage.breakpoints, top, storage.axis, storage.owner.first.tableName,
        storage.readers.map { RangeMapOnAxis(it.kind, it.definition.zAxis, it.map, it.along) },
    )

private fun defaultRangeRow(storage: RangeStorage, top: Double, writer: BinWriteGateway): List<Double>? {
    val stored = RangeCodec.nearest(storage.axis, top)
    if (stored <= storage.top) return null
    val table = storage.owner.first.tableName
    RangeRow.storable(storage.axis, top, table, writer).getOrThrow()
    val row = calculateRangeRow(storage, stored).getOrThrow().row
    return RangeRow.validate(storage.axis, storage.breakpoints, row, table, writer).getOrThrow()
}

internal fun rangeProbe(spec: RangeSpec) = StepProbe(
    FlowStop(RANGE),
    maps = { inputs ->
        RangeAxes.find(spec, inputs.calibration.definitionsInBin, inputs.tables, inputs.calibration.axisFamilies).flatMap { axis ->
            axis.storages.flatMap { listOf(it.owner.first) + it.readers.map { reader -> reader.definition } }
        }.distinct()
    },
    prepare = prepare@{ inputs ->
        val logs = inputs.logs("range")
        if (logs.pending || logs.logs.isEmpty()) return@prepare null
        val calibration = inputs.calibration
        val families = calibration.axisFamilies
        val axes = RangeAxes.find(spec, calibration.definitionsInBin, inputs.tables, families)
        // Every read of the BIN makes new families. What they hold on the axes this page writes is what counts here.
        val onOwners = axes.flatMap { it.storages }.flatMap { storage ->
            storage.owner.first.let { listOfNotNull(it.xAxis, it.yAxis) }.map(families::on)
        }
        StepProposal(listOf(
            logs.logs.map(FlowLog::cacheKey), inputs.workspace.med17LogHeaders,
            calibration.allTableDefinitions, calibration.definitionsInBin, calibration.binFile, calibration.platformPair,
            inputs.car.setup.calibrationStrategy, inputs.car.definitions, inputs.car.definitionLibrary, axes, onOwners,
        )) {
            val peaks = readRangeLogPeaks(inputs.logReader, inputs.session.ecuModule, logs.logs.map { it.file })
            val writer = inputs.session.binWriter
            val choices = mutableMapOf<String, Map<RangeStorageKey, List<Double>>>()
            for (axis in axes) {
                val logged = (if (axis.spec.quantity == RangeQuantity.LOAD) peaks.load else peaks.rpm) ?: continue
                val fileTop = axis.fileTop ?: continue
                if (logged <= fileTop) continue
                val first = axis.storages.first()
                val top = RangeRow.proposedTop(first.axis, logged, first.owner.first.tableName, writer).getOrThrow()
                choices[axis.id] = axis.storages.mapNotNull { storage ->
                    defaultRangeRow(storage, top, writer)?.let { storage.key to it }
                }.toMap()
            }
            val plan = withContext(inputs.session.dispatchers.io) {
                RangeWritePlanner.plan(axes, choices, calibration, writer)
            }
            plan.batch.takeIf { plan.refusal == null }
        }
    },
)
