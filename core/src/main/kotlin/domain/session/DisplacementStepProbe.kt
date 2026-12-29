package domain.session

import domain.model.displacement.DisplacementCalculation
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.DISPLACEMENT

internal fun displacementProbe() = StepProbe(
    stop = FlowStop(DISPLACEMENT),
    maps = { inputs -> DisplacementCalculation.resolve(inputs.tables).values.map { it.first } },
    prepare = { inputs ->
        val tables = DisplacementCalculation.resolve(inputs.tables)
        val session = inputs.session
        val hardware = session.settings.hardware.value
        val displacement = session.settings.loadPrimaryFuelingSettings().displacement
        StepProposal(listOf(hardware.fileDisplacementByIntakeConstants, displacement)) {
            val constants = DisplacementCalculation.propose(tables, hardware, displacement, session.binWriter)
            DisplacementCalculation.changedBatch(inputs.calibration, constants, session.binWriter)
        }
    },
)
