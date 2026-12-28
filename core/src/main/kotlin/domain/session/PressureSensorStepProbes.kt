package domain.session

import domain.math.map.Map3d
import domain.model.me7.MapSensorWizard
import domain.model.med17.PressureSensorInterface
import domain.model.med17.pressureSensorPresets
import domain.model.med17.pressureSensorStorageRefusal
import domain.model.med17.resolvePressureSensors
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.MAP_SENSOR
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.PRESSURE_SENSORS
import kotlinx.coroutines.withContext

internal fun mapSensorProbe() = StepProbe(
    FlowStop(MAP_SENSOR),
    maps = { inputs ->
        val (gradient, offset) = MapSensorWizard.resolveDslDefinitions(inputs.tables)
        listOfNotNull(gradient?.first, offset?.first)
    },
    prepare = prepare@{ inputs ->
        val sensor = inputs.session.settings.hardware.value.mapSensor ?: return@prepare null
        val hack = inputs.session.settings.hack5120.value
        val (gradient, offset) = MapSensorWizard.resolveDslDefinitions(inputs.tables)
        if (gradient == null || offset == null) return@prepare null
        StepProposal(listOf(sensor, hack)) {
            val result = MapSensorWizard.calculate(sensor.v1, sensor.p1Hpa, sensor.v2, sensor.p2Hpa, hack)
            val (slope, intercept) = MapSensorWizard.writeValuesForDefinitions(result, gradient.first, offset.first)
            listOf(gradient.first to scalarProposal(slope), offset.first to scalarProposal(intercept))
        }
    },
)

internal fun pressureSensorsProbe() = StepProbe(
    FlowStop(PRESSURE_SENSORS),
    maps = { inputs -> resolvePressureSensors(inputs.tables, inputs.calibration.allTableDefinitions).definitions },
    prepare = prepare@{ inputs ->
        val range = inputs.session.settings.hardware.value.pressureSensorsBar ?: return@prepare null
        val calibration = inputs.calibration
        val sensor = resolvePressureSensors(inputs.tables, calibration.allTableDefinitions)
        if (sensor.issue != null) return@prepare null
        val stock = inputs.revisionBin(0)
        val known = (calibration.definitionsInBin + calibration.allTableDefinitions +
            calibration.xdfDefinitions + calibration.a2lDefinitions).distinct()
        StepProposal(listOf(range, known, stock, stock?.lastModified(), stock?.length())) {
            val original = if (sensor.interfaceType == PressureSensorInterface.Sent && stock != null) {
                withContext(inputs.session.dispatchers.io) {
                    inputs.session.calibration.readTablesFromBin(stock, sensor.definitions)
                        .getOrNull()?.let { resolvePressureSensors(it) }
                }
            } else null
            val presets = pressureSensorPresets(sensor, original)
            val selected = presets.singleOrNull { it.bar == range } ?: return@StepProposal null
            if (selected == sensor.matchedPreset(presets)) return@StepProposal null
            val writes = sensor.writes(selected) ?: return@StepProposal null
            writes.takeIf { pressureSensorStorageRefusal(it.map { entry -> entry.first }, known) == null }
        }
    },
)

internal fun scalarProposal(value: Double) = Map3d().apply { zAxis = arrayOf(arrayOf(value)) }
