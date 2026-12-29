package domain.model.kfmiop

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.CarHardware
import domain.math.map.Map3d
import domain.model.me7.MapSensorWizard
import domain.model.me7.knownMapSensorRange
import domain.model.me7.shownMapSensorRange
import domain.port.BinWriteGateway
import domain.port.CalibrationRepository
import domain.port.WorkspaceRevisionBin
import ecu.api.EcuPhysicsModel
import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.MAP_SENSOR
import ecu.api.KfmiopAxisOrientation
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.math.abs

/** The car's sensor range and the one already factored into the open torque scale. */
object Me7TorqueSensorBaseline {
    val pressureParams = EcuPhysicsModel.LoadPressureParams(baroMbar = Kfmiop.AMBIENT_PRESSURE_MBAR)

    fun appliesTo(workflow: EcuWorkflowDescriptor): Boolean = workflow.calibrationGroups.any { MAP_SENSOR in it.steps }

    data class Sensor(val knownRangeMbar: Double?, val rangeOfUnknownSensor: ClosedFloatingPointRange<Double>?)

    data class RevisionZero(val torqueLoad: Double, val sensor: Sensor?)

    data class Target(
        val rangeMbar: Double?,
        val sensorLoad: Double,
        val fileBoostLoad: Double,
        val pending: Boolean,
        val sensorMaximumLoad: Double? = null,
    ) {
        fun boostLoad(requested: Double = fileBoostLoad): Double = when {
            !pending && requested == fileBoostLoad -> fileBoostLoad
            sensorMaximumLoad == null -> requested
            else -> minOf(requested, sensorMaximumLoad)
        }
    }

    /** Rev. 0 stays the reference even if Air Model has already written new sensor constants to the draft. */
    fun readRevisionZero(
        revision: WorkspaceRevisionBin,
        definition: TableDefinition,
        currentTables: List<Pair<TableDefinition, Map3d>>,
        calibration: CalibrationRepository,
        rpmOnX: Boolean,
    ): RevisionZero? {
        if (!revision.hasOpenDefinition) return null
        val (gradient, offset) = MapSensorWizard.resolveDslDefinitions(currentTables)
        val wanted = listOfNotNull(definition, gradient?.first, offset?.first)
        val tables = calibration.readTablesFromBin(revision.file, wanted).getOrNull() ?: return null
        val raw = tables.firstOrNull { it.first == definition }?.second ?: return null
        return RevisionZero(Kfmiop.fullTorqueLoad(KfmiopAxisOrientation.normalize(raw, rpmOnX)), sensor(tables, revision.hack5120))
    }

    fun sensor(tables: List<Pair<TableDefinition, Map3d>>, hack5120: Boolean): Sensor? {
        val (gradient, offset) = MapSensorWizard.resolveDslDefinitions(tables)
        if (gradient == null || offset == null) return null
        val known = MapSensorWizard.matchingPoints(gradient, offset, hack5120)?.let(::knownMapSensorRange)
        if (known != null) return Sensor(known, null)
        val (slope, intercept) = MapSensorWizard.physicalCurveFromBin(gradient, offset, hack5120)
        if (!slope.isFinite() || slope <= 0.0 || !intercept.isFinite()) return null
        return Sensor(null, (4.5 * slope + intercept)..(5.0 * slope + intercept))
    }

    fun target(
        hardware: CarHardware,
        definition: TableDefinition,
        open: Map3d,
        openSensor: Sensor?,
        revisionZero: RevisionZero?,
        physics: EcuPhysicsModel,
        writer: BinWriteGateway,
        rpmOnX: Boolean,
    ): Target {
        val openLoad = Kfmiop.fullTorqueLoad(open)
        val top = open.xAxis.lastOrNull() ?: return Target(null, openLoad, Double.NaN, false)
        val asked = shownMapSensorRange(hardware)
        val pin = hardware.fileMapSensorRangeByKfmiop.takeIf { it.isNotEmpty() }?.get(fingerprint(definition, open))
        val onOriginalScale = revisionZero != null && abs(openLoad - revisionZero.torqueLoad) <= 0.01
        val knownRange = pin ?: if (onOriginalScale) revisionZero?.sensor?.knownRangeMbar else openSensor?.knownRangeMbar
        if (asked == null || !openLoad.isFinite() || openLoad <= 0.0) {
            return Target(asked ?: knownRange, openLoad, top, false)
        }

        fun pressure(load: Double) = physics.loadToPressure(load, pressureParams)
        val countMbar = pressureCount(definition, open, openLoad, writer, rpmOnX, ::pressure)
        val sameRange = when {
            pin != null -> abs(asked - pin) <= countMbar
            onOriginalScale && knownRange != null -> abs(asked - knownRange) <= countMbar
            onOriginalScale -> revisionZero?.sensor?.rangeOfUnknownSensor?.contains(asked) == true
            revisionZero == null -> openSensor?.let {
                it.knownRangeMbar?.let { range -> abs(asked - range) <= countMbar } ?: (it.rangeOfUnknownSensor?.contains(asked) == true)
            } ?: false
            else -> abs(asked - pressure(openLoad)) <= countMbar
        }
        val sensorMaximumLoad = physics.pressureToLoad(asked, pressureParams)
        return Target(asked, if (sameRange) openLoad else sensorMaximumLoad, top, !sameRange, sensorMaximumLoad)
    }

    private fun pressureCount(
        definition: TableDefinition,
        open: Map3d,
        load: Double,
        writer: BinWriteGateway,
        rpmOnX: Boolean,
        pressure: (Double) -> Double,
    ): Double {
        val peak = open.zAxis.maxOf { row -> row.filter(Double::isFinite).maxOrNull() ?: 0.0 }
        fun count(axis: AxisDefinition): Double =
            abs(writer.decodeRaw(axis, 1) - writer.decodeRaw(axis, 0)).takeIf { it.isFinite() } ?: 0.0
        val torqueCount = count(definition.zAxis)
        val loadAxis = if (rpmOnX) definition.yAxis else definition.xAxis
        val loadCount = loadAxis?.let(::count) ?: 0.0
        val byTorque = if (peak > torqueCount) load * torqueCount / (peak - torqueCount) else 0.0
        val quantization = byTorque + 100.0 * loadCount / peak
        return abs(pressure(load + quantization) - pressure(load)).coerceAtLeast(0.01)
    }

    /** Same key for a candidate quantized by the writer and for that grid after readback. */
    fun fingerprint(definition: TableDefinition, stored: Map3d): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = ByteBuffer.allocate(Long.SIZE_BYTES)
        fun add(value: Long) {
            bytes.putLong(0, value)
            digest.update(bytes.array())
        }
        add(definition.zAxis.address.toLong())
        fun axis(values: Array<Double>) {
            add(values.size.toLong())
            values.forEach { add(it.toBits()) }
        }
        axis(stored.xAxis)
        axis(stored.yAxis)
        stored.zAxis.forEach(::axis)
        return HexFormat.of().formatHex(digest.digest())
    }
}
