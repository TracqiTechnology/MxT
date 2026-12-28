package ecu.api

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.model.platform.CalibrationPlatform
import kotlinx.serialization.Serializable

/**
 * Top-level plug-in SPI implemented once per ECU family (`Me7Module`, `Med17Module`,
 * `Med9Module`, `MotronicModule`).
 *
 * The shared MxT shell (`ui/`, `domain/`, `cli/`, `agent/`) talks to [EcuModule] via
 * [ecu.registry.EcuModules] rather than scattering `if (platform == EcuPlatform.MED17)` checks.
 *
 * Adding a new ECU family (e.g. Simos 18, MG1, 4.0T V8 MED17.1.1) means implementing this
 * module contract and registering it in [ecu.registry.EcuModules].
 */
interface EcuModule {
    /** Null for families with one calibration workflow. */
    val calibrationStrategies: CalibrationStrategies? get() = null
    val platform: EcuPlatform
    val physics: EcuPhysicsModel
    val writeTargetPolicy: MapWriteTargetPolicy
    val workflow: EcuWorkflowDescriptor
    val logs: EcuLogAdapter
    val logger: EcuLoggerAdapter
    val mapCatalog: EcuMapCatalog
    val optimizer: EcuOptimizerAdapter
    val simulator: EcuSimulatorAdapter
}

/** Stored MED17 strategy values used when a binary cannot be identified. */
@Serializable
enum class CalibrationStrategy { DS1, OEM }

interface CalibrationStrategies {
    /** Recognizes an individual map-switch table, including tables outside editor-specific families. */
    fun isSwitchDefinition(definition: TableDefinition): Boolean = false

    fun moduleFor(strategy: CalibrationStrategy): EcuModule
    fun excludedDefinitions(strategy: CalibrationStrategy, definitions: List<TableDefinition>): Set<TableDefinition>
    fun writeRefusal(
        strategy: CalibrationStrategy,
        definitions: List<TableDefinition>,
        targets: List<TableDefinition>,
    ): String?
    fun platformWriteRefusal(
        binary: CalibrationPlatform,
        definitions: List<TableDefinition>,
        targets: List<TableDefinition>,
    ): String? = null

    /** Null when there is no evidence. A definition describes available maps, not installed firmware. */
    fun recommend(definitions: List<TableDefinition>): CalibrationStrategy?
}
