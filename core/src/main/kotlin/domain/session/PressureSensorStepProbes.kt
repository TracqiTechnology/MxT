package domain.session

import domain.math.map.Map3d
import domain.model.me7.MapSensorWizard
import domain.model.me7.carMapSensorConstants
import domain.model.med17.resolvePressureSensors
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.MAP_SENSOR
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.PRESSURE_SENSORS

internal fun mapSensorProbe() = StepProbe(
    FlowStop(MAP_SENSOR),
    maps = { inputs ->
        val (gradient, offset) = MapSensorWizard.resolveDslDefinitions(inputs.tables)
        listOfNotNull(gradient?.first, offset?.first)
    },
    prepare = prepare@{ inputs ->
        val hardware = inputs.session.settings.hardware.value
        val hack = inputs.session.settings.hack5120.value
        val constants = carMapSensorConstants(hardware, hack) ?: return@prepare null
        val (gradient, offset) = MapSensorWizard.resolveDslDefinitions(inputs.tables)
        if (gradient == null && offset == null) return@prepare null
        StepProposal(listOf(hardware.mapSensorRangeMbar, hardware.mapSensor, hardware.mapSensorConstants, hack)) {
            val result = MapSensorWizard.ofEcuConstants(constants.dslgradHpaPerV, constants.dslofsHpa, hack)
            listOfNotNull(
                gradient?.let { it.first to scalarProposal(MapSensorWizard.writeDslgrad(result, it.first)) },
                offset?.let { it.first to scalarProposal(MapSensorWizard.writeDslofs(result, it.first)) },
            )
        }
    },
)

// Nothing on the car proposes a sensor's constants: they are typed on the page, so the stop has its maps and no proposal.
internal fun pressureSensorsProbe() = StepProbe(
    FlowStop(PRESSURE_SENSORS),
    maps = { inputs -> resolvePressureSensors(inputs.tables, inputs.calibration.allTableDefinitions).definitions },
)

internal fun scalarProposal(value: Double) = Map3d().apply { zAxis = arrayOf(arrayOf(value)) }
