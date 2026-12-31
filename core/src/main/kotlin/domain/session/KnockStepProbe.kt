package domain.session

import data.contract.LogHeaderConfig
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.kfzw.CamTiming
import domain.model.kfzw.KfzwKnockOverlay
import domain.model.kfzw.KfzwKnockOverlayResult
import domain.model.kfzw.Me7IatKnockSplit
import domain.model.kfzw.Med17StockIgnition
import domain.model.kfzw.StockIgnitionMaps
import domain.model.simulator.plant.PlantLogLoader
import domain.port.CalibrationMapSlot.KFMIOP
import domain.port.CalibrationMapSlot.KFZW
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.TORQUE_TIMING
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily.KFZW_MAIN
import kotlinx.coroutines.withContext

internal fun knockProbe() = StepProbe(
    stop = FlowStop(TORQUE_TIMING, "Knock"),
    maps = { inputs -> inputs.knockTargets().map { it.first } },
    prepare = ::prepareKnock,
)

/** The stock base ignition maps, on a definition that holds them: the Knock page's own search. */
private fun StepInputs.stockIgnition(): StockIgnitionMaps? =
    Med17StockIgnition.discover(session.ecuModule.writeTargetPolicy, tables, calibration.axisFamilies)

private fun StepInputs.knockTargets(): List<FlowTable> {
    stockIgnition()?.let { stock -> return stock.maps.map { it.definition to it.map } }
    val primary = map(KFZW)
    val module = session.ecuModule
    val capabilities = module.workflow.capabilities
    if (capabilities.hasDs1FlexMapSwitch) {
        val torque = map(KFMIOP)?.second
        val scalar = torque != null && torque.xAxis.isEmpty() && torque.yAxis.isEmpty()
        val assigned = session.calibration.kfzwSwitchMaps().mapNotNull { it.second }
        if (scalar || (capabilities.defaultForceMultiSwitchKfzw && assigned.isNotEmpty())) {
            val catalog = module.writeTargetPolicy.discoverTargets(KFZW_MAIN, tables)
            return (assigned + catalog.nativeTables + catalog.allSwitchPairs).distinctBy { it.first.zAxis.address }
        }
    }
    val alternate = if (capabilities.hasCamSwitchedTiming) CamTiming.switched(primary, tables) else null
    return listOfNotNull(primary, alternate)
}

private fun prepareKnock(inputs: StepInputs): StepProposal? {
    val stock = inputs.stockIgnition()
    val maps = inputs.knockTargets()
    if (maps.isEmpty() || (stock == null && inputs.map(KFMIOP) == null)) return null
    val logs = inputs.logs("kfzw")
    if (logs.pending || logs.logs.isEmpty()) return null
    val target = when (val target = inputs.target) {
        is WriteTarget.ToDraft -> target.draft.parent
        is WriteTarget.ToNewDraft -> target.parent
        is WriteTarget.Refused -> return null
    }
    // Logs ticked by hand are analysed as their page does, whatever revision they are of.
    if (!logs.customised && logs.matchingCorrectionParent != target && logs.logs.any { it.revision != target }) {
        return null
    }
    val original = inputs.revisionBin(target) ?: return null
    val session = inputs.session
    val module = session.ecuModule
    val useDs1 = module.workflow.capabilities.hasDs1FlexMapSwitch && maps.size > 1
    val splits = Me7IatKnockSplit.applies(module.workflow.capabilities.intakeTempWritesKfzwwlnm, inputs.tables)
    val headers = LogHeaderConfig(inputs.workspace.logHeaders, inputs.workspace.med17LogHeaders)
    return StepProposal(listOf(
        logs.logs.map(FlowLog::cacheKey), original, original.lastModified(), original.length(),
        headers,
        inputs.calibration.definitionsInBin,
        Me7IatKnockSplit.inputsOf(inputs.tables).takeIf { splits },
    )) {
        val originals = withContext(session.dispatchers.io) {
            session.calibration.readTablesFromBin(original, maps.map { it.first }).getOrNull()
        } ?: return@StepProposal null
        val onRevision = originals.associate { it.first.zAxis.address to it.second }
        val files = logs.logs.map(FlowLog::file)
        fun pulled(definition: TableDefinition, map: Map3d, overlay: KfzwKnockOverlayResult) =
            KfzwKnockOverlay.applySafeKnockRetard(map, overlay, KfzwKnockOverlay.storable(definition.zAxis, session.binWriter::storedValue))
        val writes = if (stock != null) {
            val samples = withContext(session.dispatchers.io) { PlantLogLoader.loadFiles(files, inputs.car.family, headers = headers) }
            val before = StockIgnitionMaps(
                stock.maps.map { it.copy(map = onRevision[it.definition.zAxis.address] ?: it.map) }, stock.missingCopies
            )
            val knock = Med17StockIgnition.knock(before, samples)
            knock.targets.map { it.definition to pulled(it.definition, it.map, knock.overlays.getValue(it.definition.zAxis.address)) }
        } else if (useDs1) {
            val samples = withContext(session.dispatchers.io) { PlantLogLoader.loadFiles(files, inputs.car.family, headers = headers) }
            val direction = KfzwKnockOverlay.analyzeDs1KnockSamples(
                policy = module.writeTargetPolicy,
                tables = inputs.tables.map { (def, map) -> def to (onRevision[def.zAxis.address] ?: map) },
                samples = samples, selectedSwitches = emptySet(), allSwitches = false, safetyMarginFactor = 1.0,
            )
            maps.mapNotNull { (def, _) ->
                val before = onRevision[def.zAxis.address] ?: return@mapNotNull null
                val overlay = direction[def.zAxis.address]?.takeIf { it.isOn(before) && it.affectedCellCount > 0 }
                    ?: return@mapNotNull null
                def to pulled(def, before, overlay)
            }
        } else {
            val before = originals.firstOrNull()?.second ?: return@StepProposal null
            val switched = originals.getOrNull(1)?.second
            val overlays = if (splits) {
                val samples = withContext(session.dispatchers.io) { PlantLogLoader.loadFiles(files, inputs.car.family, headers = headers) }
                KfzwKnockOverlay.analyzeBoth(Me7IatKnockSplit.split(samples, before, inputs.tables).baseSamples, before, switched, 1.0)
            } else {
                inputs.logReader.analyzeKfzwKnockFiles(files, inputs.car.family, before, switched, 1.0)
                    ?: return@StepProposal null
            }
            listOf(overlays.atRest, overlays.switched).mapIndexedNotNull { index, overlay ->
                if (overlay == null || overlay.affectedCellCount == 0) null else originals.getOrNull(index)?.let {
                    it.first to pulled(it.first, it.second, overlay)
                }
            }
        }
        val live = maps.toMap()
        val usable = writes.mapNotNull { (def, proposed) ->
            val current = live[def] ?: return@mapNotNull null
            if (!current.xAxis.contentEquals(proposed.xAxis) || !current.yAxis.contentEquals(proposed.yAxis)) {
                return@StepProposal null
            }
            val before = onRevision.getValue(def.zAxis.address)
            val z = Array(proposed.zAxis.size) { r ->
                Array(proposed.zAxis[r].size) { c ->
                    if (proposed.zAxis[r][c] < before.zAxis[r][c]) minOf(proposed.zAxis[r][c], current.zAxis[r][c])
                    else current.zAxis[r][c]
                }
            }
            def to domain.math.map.Map3d(emptyArray(), emptyArray(), z)
        }
        usable
    }
}
