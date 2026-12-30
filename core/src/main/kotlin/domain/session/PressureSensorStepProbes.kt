package domain.session

import domain.math.map.Map3d
import domain.model.me7.MapSensorWizard
import domain.model.me7.carMapSensorConstants
import domain.model.med17.resolvePressureSensors
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.MAP_SENSOR
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.PRESSURE_SENSORS

internal fun mapSensorProbe() = StepProbe(
    FlowStop(MAP_SENSOR),
    missingMapNames = listOf(StepMapName("DSLGRAD"), StepMapName("DSLOFS")),
    maps = { inputs ->
        val (gradient, offset) = MapSensorWizard.resolveDslDefinitions(inputs.tables)
        listOfNotNull(gradient?.first, offset?.first)
    },
    prepare = prepare@{ inputs ->
        val hardware = inputs.session.settings.hardware.value
        val hack = inputs.session.settings.hack5120.value
        val (slope, intercept) = carMapSensorConstants(hardware, hack)
        val (gradient, offset) = MapSensorWizard.resolveDslDefinitions(inputs.tables)
        val grad = gradient?.first?.takeIf { slope != null }
        val ofs = offset?.first?.takeIf { intercept != null }
        if (grad == null && ofs == null) return@prepare null
        StepProposal(listOf(hardware.mapSensorRangeMbar, hardware.mapSensor, hardware.mapSensorConstants, hack)) {
            // Each write reads its own constant of the two, so an unused zero stands in for one the car does not say.
            val result = MapSensorWizard.ofEcuConstants(slope ?: 0.0, intercept ?: 0.0, hack)
            val gradientValue = grad?.let { MapSensorWizard.writeDslgrad(result, it) }
            // The page refuses a gradient the file would hold as zero, so nothing is proposed.
            if (grad != null && gradientValue != null &&
                inputs.session.binWriter.storedValue(grad.zAxis, gradientValue) <= 0.0
            ) return@StepProposal null
            listOfNotNull(
                grad?.let { it to scalarProposal(checkNotNull(gradientValue)) },
                ofs?.let { it to scalarProposal(MapSensorWizard.writeDslofs(result, it)) },
            )
        }
    },
)

// Nothing on the car proposes a sensor's constants: they are typed on the page, so the stop has its maps and no proposal.
internal fun pressureSensorsProbe() = StepProbe(
    FlowStop(PRESSURE_SENSORS),
    missingMapNames = listOf(StepMapName("Pressure Sensors")),
    maps = { inputs -> pressureSensorMaps(inputs).maps },
    inspectMaps = ::pressureSensorMaps,
)

private fun pressureSensorMaps(inputs: StepInputs): StepMapAvailability {
    val definition = resolvePressureSensors(
        inputs.tables, inputs.calibration.allTableDefinitions, inputs.calibration.withheldDefinitions,
    )
    return StepMapAvailability(
        definition.definitions,
        holdsUnusable = definition.definitions.isEmpty() &&
            (definition.interfaceType != null || definition.issue == "This definition names both analog and SENT pressure sensor constants"),
    )
}

internal fun scalarProposal(value: Double) = Map3d().apply { zAxis = arrayOf(arrayOf(value)) }
