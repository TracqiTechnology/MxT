package domain.session

import data.project.draft.WriteTarget
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.med17.switches.Med17FuelBank
import domain.model.med17.switches.fuelSwitchSelection
import domain.port.CalibrationMapSlot.KFMIOP
import domain.port.CalibrationMapSlot.RKW
import domain.port.FuelTrimLogOutcome
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.FUEL_TRIM
import kotlinx.coroutines.withContext

internal fun fuelTrimProbe() = StepProbe(
    stop = FlowStop(FUEL_TRIM),
    missingMapNames = listOf(StepMapName("rk_w", RKW)),
    maps = { inputs ->
        val families = inputs.calibration.axisFamilies
        val trimTablesAndFollowers = FuelTrimBulkApply.enumerateRkwTables(inputs.tables).flatMap { table ->
            val definition = table.tableDefinition
            listOf(definition) + listOfNotNull(definition.xAxis, definition.yAxis).flatMap { axis ->
                families.on(axis).maps.map { it.definition }
            }
        }
        // A DNWA correction can leave the shared maps alone and write only the minority constants.
        val factors = inputs.session.settings.hardware.value.dnwaFuelTrimFactors
        val activeSlots = Med17FuelBank.entries.flatMap { bank ->
            factors.entry(bank).writtenSlotValues.keys
                .takeIf { factors.activeFactor(bank, inputs.tables) != 1.0 }.orEmpty()
        }.toSet()
        val adjustedConstants = inputs.tables.map { it.first }.filter { it.zAxis.address in activeSlots }
        (trimTablesAndFollowers + adjustedConstants + listOfNotNull(inputs.map(RKW)?.first)).distinct()
    },
    prepare = ::prepareFuelTrimProbe,
)

private fun prepareFuelTrimProbe(inputs: StepInputs): StepProposal? {
    val logs = inputs.logs("fuel-trim")
    if (logs.pending) return null
    val (draftNumber, parent) = when (val target = inputs.target) {
        is WriteTarget.ToDraft -> target.draft.number to target.draft.parent
        is WriteTarget.ToNewDraft -> target.number to target.parent
        is WriteTarget.Refused -> return null
    }
    val base = FuelTrimBase.resolve(
        logs.logs.map { it.revision }.toSet(), draftNumber, parent, logs.sameFuelRevisions, logs.referenceRevision,
        draftIsOpen = inputs.target is WriteTarget.ToDraft,
    )
    if (base is FuelTrimBase.Refused) return null
    val revision = (base as? FuelTrimBase.OfRevision)
    val source = revision?.let { inputs.revisionBin(it.number) }
    val session = inputs.session
    val settings = session.settings.loadFuelTrimSettings()
    val selection = session.settings.fuelSwitchSelection()
    val maxLoad = fuelTrimFileMaxLoad(inputs.map(KFMIOP), session.ecuModule.physics)
    val configured = inputs.map(RKW)?.first
    return StepProposal(listOf(
        configured, settings, selection, maxLoad, inputs.workspace.med17LogHeaders,
        logs.logs.map(FlowLog::cacheKey), source, source?.lastModified(), source?.length(), inputs.calibration.readCommit,
    )) {
        val data = if (logs.logs.isEmpty()) null else {
            val parsed = inputs.logReader.loadFuelTrimFiles(logs.logs.map { it.file }) as? FuelTrimLogOutcome.Loaded
                ?: return@StepProposal null
            parsed.mergedData
        }
        val plan = withContext(session.dispatchers.io) {
            planFuelTrim(
                inputs.calibration, configured, maxLoad, data, settings, selection, session.ecuModule.writeTargetPolicy,
                session.binWriter, source, session.calibration::readTablesFromBin, baseLabel = revision?.label,
            )
        }
        plan.writes.takeIf { plan.problem == null }
    }
}
