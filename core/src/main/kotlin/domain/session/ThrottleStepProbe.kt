package domain.session

import data.contract.Me7LogFileContract
import domain.math.RescaleAxis
import domain.math.map.Map3d
import domain.model.kfvpdksd.Kfvpdksd
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.port.BinWriteGateway
import domain.port.CalibrationMapSlot.KFVPDKSD
import domain.port.KfvpdksdLogOutcome
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.THROTTLE_HANDOFF
import kotlinx.coroutines.withContext

fun calculateThrottleHandoff(
    table: FlowTable,
    achievedRatio: Array<Double>,
    ratioAxis: Array<Double>,
    unsampledRows: List<Int>,
    pspvdkug: Kfvpdksd.Companion.Pspvdkug,
    smoothRamp: Boolean,
    writer: BinWriteGateway,
): Kfvpdksd {
    val (definition, original) = table
    val suggestion = Kfvpdksd.generate(
        achievedRatio,
        original.yAxis,
        ratioAxis,
        throttled = writer.decodeRaw(definition.zAxis, Kfvpdksd.throttledCounts(pspvdkug).toLong()),
        open = writer.decodeRaw(definition.zAxis, Kfvpdksd.OPEN_COUNTS.toLong()),
        smoothTransitionCells = if (smoothRamp) 2 else 0,
    )
    // Nothing is invented for an rpm the logs never reached at full throttle.
    return Kfvpdksd.keepCurrentRows(definition, original, ratioAxis, suggestion, unsampledRows)
}

internal fun throttleHandoffProbe() = StepProbe(
    FlowStop(THROTTLE_HANDOFF),
    maps = { inputs ->
        val primary = inputs.map(KFVPDKSD)?.first
        if (primary == null) emptyList() else {
            val axis = primary.xAxis?.address?.takeIf { it > 0 }
            inputs.tables.map { it.first }.filter { it == primary || axis != null && it.xAxis?.address == axis }
        }
    },
    prepare = prepare@{ inputs ->
        val pair = inputs.map(KFVPDKSD) ?: return@prepare null
        val (definition, map) = pair
        val workflow = inputs.session.ecuModule.workflow
        if (workflow.nomenclature.kfvpdksdLabel == "KFVPDKLD" ||
            Kfvpdksd.layoutProblem(definition) != null || map.xAxis.isEmpty() || map.yAxis.isEmpty()
        ) return@prepare null
        val definitionPspvdkug = Kfvpdksd.readPspvdkug(inputs.tables)
        val pspvdkug = if (definitionPspvdkug is Kfvpdksd.Companion.Pspvdkug.Missing) {
            Kfvpdksd.parseManualPspvdkug(inputs.session.settings.loadManualPspvdkug())
        } else {
            definitionPspvdkug
        }
        if (pspvdkug is Kfvpdksd.Companion.Pspvdkug.Unreadable) return@prepare null
        val logs = inputs.logs("kfvpdksd")
        if (logs.pending || logs.logs.isEmpty()) return@prepare null
        StepProposal(listOf(
            pspvdkug, logs.logs.map(FlowLog::cacheKey), inputs.workspace.logHeaders, inputs.calibration.definitionsInBin,
        )) {
            val reader = inputs.logReader
            val log = try {
                (reader.loadKfvpdksdFiles(logs.logs.map(FlowLog::file), "Throttle Handoff") as? KfvpdksdLogOutcome.Loaded)?.data
            } finally {
                reader.clearKfvpdksdLogs()
            } ?: return@StepProposal null
            val wgdc = Kfvpdksd.analyzeWgdcSafety(log)
            if (wgdc.hasWgdcChannel && wgdc.totalWotSamples > 0 && wgdc.lowWgdcWotSamples == 0) return@StepProposal null
            val ratios = Kfvpdksd.parseRatio(log, map.yAxis, null)
            val writer = inputs.session.binWriter
            val ceiling = definition.xAxis?.let(writer::encodableRange)?.endInclusive
            val throttle = Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER
            val problem = Kfvpdksd.ratioAxisProblem(
                ratios, map.xAxis, inputs.workspace.logHeaders[throttle] ?: throttle.defaultHeader,
                ceiling, definition.tableName,
            )
            if (problem != null) return@StepProposal null
            val rescaled = RescaleAxis.rescaleAxis(map.xAxis, ratios.max())
            val rowsWithoutSamples = Kfvpdksd.rowsWithoutWotSamples(log, map.yAxis, null)
            val result = calculateThrottleHandoff(pair, ratios, rescaled, rowsWithoutSamples, pspvdkug, false, writer)
            val proposed = Map3d(rescaled, map.yAxis, result.kfvpdksd)
            withContext(inputs.session.dispatchers.io) {
                SharedAxisWritePlanner.planSingleWithSiblings(
                    inputs.calibration.definitionsInBin, inputs.tables, inputs.calibration.binFile,
                    definition to proposed, map, checkBatch = writer::checkBatch,
                ).buildBatch()
            }
        }
    },
)
