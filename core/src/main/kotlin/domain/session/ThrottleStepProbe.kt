package domain.session

import data.contract.Me7LogFileContract
import domain.math.map.Map3d
import domain.model.CalibrationDefaults
import domain.model.kfvpdksd.Kfvpdksd
import domain.model.kfvpdksd.ThrottleHandoff
import domain.model.range.RangeAxes
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.port.CalibrationMapSlot.KFVPDKSD
import domain.port.KfvpdksdLogOutcome
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.THROTTLE_HANDOFF
import kotlinx.coroutines.withContext

internal fun throttleHandoffProbe() = StepProbe(
    FlowStop(THROTTLE_HANDOFF),
    maps = { inputs ->
        val primary = inputs.map(KFVPDKSD)?.first
        if (primary == null) emptyList() else {
            val axis = primary.xAxis?.address?.takeIf { it > 0 }
            val steady = ThrottleHandoff.steadyBeside(primary, inputs.tables)?.first
            inputs.tables.map { it.first }
                .filter { it == primary || it == steady || axis != null && it.xAxis?.address == axis }
        }
    },
    prepare = prepare@{ inputs ->
        val pair = inputs.map(KFVPDKSD) ?: return@prepare null
        val (definition, map) = pair
        val workflow = inputs.session.ecuModule.workflow
        if (workflow.nomenclature.kfvpdksdLabel == "KFVPDKLD" ||
            Kfvpdksd.layoutProblem(definition) != null || map.xAxis.isEmpty() || map.yAxis.isEmpty()
        ) return@prepare null
        val steady = ThrottleHandoff.steadyBeside(definition, inputs.tables)
        if (steady != null && (Kfvpdksd.layoutProblem(steady.first) != null ||
                steady.second.xAxis.isEmpty() || steady.second.yAxis.isEmpty())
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
        // As the page opens: the window written with the file, if any.
        val window = inputs.session.settings.loadHandoffWindowSeconds()
            ?: CalibrationDefaults.THROTTLE_HANDOFF_WINDOW_SECONDS
        StepProposal(listOf(
            pspvdkug, window, logs.logs.map(FlowLog::cacheKey), inputs.workspace.logHeaders,
            inputs.calibration.definitionsInBin,
        )) {
            val reader = inputs.logReader
            val log = try {
                (reader.loadKfvpdksdFiles(logs.logs.map(FlowLog::file), "Throttle Handoff") as? KfvpdksdLogOutcome.Loaded)?.data
            } finally {
                reader.clearKfvpdksdLogs()
            } ?: return@StepProposal null
            val writer = inputs.session.binWriter
            val ceiling = definition.xAxis?.let(writer::encodableRange)?.endInclusive
            val throttle = Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER
            val held = ThrottleHandoff.held(log, (steady ?: pair).second.yAxis, null)
            val problem = Kfvpdksd.ratioAxisProblem(
                held.ratios, map.xAxis, inputs.workspace.logHeaders[throttle] ?: throttle.defaultHeader,
                ceiling, definition.tableName,
            )
            if (problem != null) return@StepProposal null
            val maps = ThrottleHandoff.calculate(pair, steady, log, null, window, pspvdkug, false, writer)
            fun changed(current: FlowTable, proposed: Map3d) =
                if (changesStoredCells(writer, current.first, current.second, proposed)) current.first to proposed else null
            val writes = listOfNotNull(
                changed(pair, maps.primary.map),
                steady?.let { table -> maps.steady?.let { changed(table, it.map) } },
            )
            if (writes.isEmpty()) return@StepProposal emptyList()
            withContext(inputs.session.dispatchers.io) {
                SharedAxisWritePlanner.planBatchWithSiblings(
                    inputs.calibration.definitionsInBin, inputs.tables, inputs.calibration.binFile, writes,
                    families = inputs.calibration.axisFamilies,
                    along = RangeAxes.quantities(workflow.range, inputs.calibration.definitionsInBin, inputs.tables),
                    checkBatch = writer::checkBatch,
                ).buildBatch()
            }
        }
    },
)
