package domain.session

import domain.model.kfmiop.Kfmiop
import domain.model.kfmiop.Me7KfmiopMonitor
import domain.model.kfmiop.Me7TorqueSensorBaseline
import domain.model.kfmirl.KfmirlInverse
import domain.model.me7.TorqueReference
import domain.model.med17.torque.Med17TorqueMaps
import domain.model.med17.torque.Med17TorqueMonitorSource
import domain.model.med17.torque.Med17TorquePlanner
import data.model.EcuPlatform
import domain.model.range.RangeAxes
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.port.CalibrationMapSlot.KFMIOP
import domain.port.CalibrationMapSlot.KFMIRL
import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.TORQUE_TIMING
import kotlinx.coroutines.withContext

internal fun torqueTimingProbe(workflow: EcuWorkflowDescriptor): StepProbe {
    if (workflow.platform == EcuPlatform.MED17) {
        return StepProbe(FlowStop(TORQUE_TIMING, "KFMIOP"), maps = { inputs ->
            val tables = inputs.tables
            val monitor = Med17TorqueMonitorSource.find(inputs.calibration)
            val monitorAxis = monitor.optimum?.first?.yAxis
            (listOfNotNull(inputs.map(KFMIOP), inputs.map(KFMIRL), monitor.optimum) +
                Med17TorqueMaps.normalization(tables) + Med17TorqueMaps.driverPedals(tables) +
                Med17TorqueMaps.torqueLimits(tables) + Med17TorquePlanner.monitorTables(tables))
                .map { it.first }
                .plus(monitorAxis?.let { monitor.families.on(it).maps.map { reader -> reader.definition } }.orEmpty())
                .distinctBy { it.zAxis.address }
        })
    }
    val owned = ownership(TORQUE_TIMING, "KFMIOP", listOf(KFMIOP), "MDNORM", "KFMDS", "KFMI_UM")
    if (!Me7TorqueSensorBaseline.appliesTo(workflow)) return owned

    return StepProbe(owned.stop, owned.maps, prepare = prepare@{ inputs ->
        val (definition, source) = inputs.map(KFMIOP) ?: return@prepare null
        if (definition.kpAddressNote || workflow.kfmiopWriteBlockedReason(definition) != null) return@prepare null
        val session = inputs.session
        val physics = session.ecuModule.physics
        val writer = session.binWriter
        val hardware = inputs.car.setup.hardware
        val revZero = inputs.workspace.revisions.firstOrNull { it.number == 0 }
        val openHack = inputs.workspace.openCarHack5120
        val calibration = inputs.calibration
        StepProposal(listOf(hardware, revZero, openHack, calibration.readCommit, inputs.map(KFMIRL))) {
            val open = physics.normalizeKfmiop(source, definition)
            val rpmOnX = physics.isKfmiopStoredRpmOnX(definition)
            val reference = revZero?.let {
                withContext(session.dispatchers.io) {
                    Me7TorqueSensorBaseline.readRevisionZero(it, definition, inputs.tables, session.calibration, rpmOnX)
                }
            }
            val target = Me7TorqueSensorBaseline.target(
                hardware, definition, open, Me7TorqueSensorBaseline.sensor(inputs.tables, openHack), reference, physics, writer, rpmOnX,
            )
            val result = if (target.pending) Kfmiop.calculateKfmiop(open, target.sensorLoad, target.boostLoad()) else null
            val writes = mutableListOf<FlowTable>()
            val after = if (result == null) open else {
                val output = result.outputKfmiop
                val maximum = writer.encodableRange(definition.zAxis)?.endInclusive
                val candidate = maximum?.let { Kfmiop.capSingleCountAtMaximum(output, it).writableMap } ?: output
                val raw = physics.denormalizeKfmiopForWrite(candidate, definition)
                writes += definition to raw
                physics.normalizeKfmiop(Kfmiop.asStored(raw, definition, writer::storedValue), definition)
            }
            if (result != null) {
                val inverse = inputs.map(KFMIRL)?.takeUnless { it.first.kpAddressNote }
                if (inverse != null) {
                    val (irlDef, irlMap) = inverse
                    val calculated = KfmirlInverse.calculate(after, physics.normalizeKfmirl(irlMap, irlDef))
                    writes += irlDef to physics.denormalizeKfmirlForWrite(calculated, irlDef)
                }
            }
            val siblings = if (writes.isEmpty()) emptyList() else SharedAxisWritePlanner.planBatchWithSiblings(
                tableDefinitions = calibration.definitionsInBin,
                tables = inputs.tables,
                binFile = calibration.binFile,
                writes = writes,
                families = calibration.axisFamilies,
                along = RangeAxes.quantities(workflow.range, calibration.definitionsInBin, inputs.tables),
                checkBatch = { _, _ -> }, // CarFlowService validates the final batch, including the monitor and torque references.
            ).buildBatch()
            val scaled = result?.let { TorqueReference.of(it, inputs.tables, writer::storedValue) }?.addTo(siblings) ?: siblings
            val monitor = Me7KfmiopMonitor.proposal(after, definition, rpmOnX, inputs.tables, writer)
            if (monitor == null) scaled else scaled.filterNot { it.first.zAxis.address == monitor.definition.zAxis.address } +
                (monitor.definition to monitor.proposed)
        }
    })
}
