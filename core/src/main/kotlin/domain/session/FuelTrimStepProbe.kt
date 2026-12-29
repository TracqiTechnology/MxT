package domain.session

import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.model.fueltrim.FuelTrimBulkApply
import domain.port.CalibrationMapSlot.RKW
import domain.port.FuelTrimLogOutcome
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.FUEL_TRIM
import kotlinx.coroutines.withContext

internal fun fuelTrimProbe() = StepProbe(
    stop = FlowStop(FUEL_TRIM),
    maps = { inputs ->
        (FuelTrimBulkApply.enumerateRkwTables(inputs.tables).map { it.tableDefinition } +
            listOfNotNull(inputs.map(RKW)?.first)).distinct()
    },
    prepare = ::prepareFuelTrim,
)

private fun prepareFuelTrim(inputs: StepInputs): StepProposal? {
    val configured = inputs.map(RKW) ?: return null
    val logs = inputs.logs("fuel-trim")
    if (logs.pending || logs.logs.isEmpty()) return null
    val (draftNumber, parent) = when (val target = inputs.target) {
        is WriteTarget.ToDraft -> target.draft.number to target.draft.parent
        is WriteTarget.ToNewDraft -> target.number to target.parent
        is WriteTarget.Refused -> return null
    }
    val base = FuelTrimBase.resolve(
        logs.logs.map { it.revision }.toSet(), draftNumber, parent, logs.sameFuelRevisions, logs.referenceRevision,
        draftIsOpen = inputs.target is WriteTarget.ToDraft,
    ) as? FuelTrimBase.OfRevision ?: return null
    val source = inputs.revisionBin(base.number) ?: return null
    val settings = inputs.session.settings.loadFuelTrimSettings()
    val headers = inputs.workspace.med17LogHeaders
    return StepProposal(listOf(
        configured, settings, headers, logs.logs.map(FlowLog::cacheKey), source, source.lastModified(), source.length(),
    )) {
        val parsed = inputs.logReader.loadFuelTrimFiles(logs.logs.map { it.file }) as? FuelTrimLogOutcome.Loaded
            ?: return@StepProposal null
        val diag = analyzeFuelTrimData(parsed.mergedData, settings, configured.second)
        val tables = FuelTrimBulkApply.enumerateRkwTables(inputs.tables)
        val switches = tables.filter { it.metadata.isMapSwitch && it.metadata.mapSwitchIndex >= 0 }
            .map { it.metadata.mapSwitchIndex }.distinct().sorted()
        val logged = settings.targetMapSwitch ?: FuelTrimAnalyzer.detectActiveMapSwitchDetailed(parsed.mergedData)?.index
        val selected = logged?.takeIf { it in switches } ?: switches.firstOrNull() ?: 0
        val targets = when {
            tables.isEmpty() -> listOf(configured.first)
            switches.isEmpty() -> tables.map { it.tableDefinition }
            else -> {
                val names = FuelTrimBulkApply.selectByMapSwitchIndex(tables, selected)
                tables.filter { it.metadata.tableName in names }.map { it.tableDefinition }
            }
        }
        val baseTables = withContext(inputs.session.dispatchers.io) {
            inputs.session.calibration.readTablesFromBin(source, targets).getOrNull()?.toMap()
        } ?: return@StepProposal null
        val current = inputs.tables.toMap()
        buildList {
            for (definition in targets) {
                val before = baseTables[definition]?.takeIf { it.zAxis.isNotEmpty() } ?: return@StepProposal null
                if (FuelTrimBulkApply.isUninitializedErasedFlash(definition, before)) continue
                val carried = carryFuelTrimOntoDraftAxes(definition, before, current[definition]) ?: return@StepProposal null
                add(definition to Map3d(emptyArray(), emptyArray(), correctedFuelTrimZ(carried, diag, emptySet())))
            }
        }
    }
}
