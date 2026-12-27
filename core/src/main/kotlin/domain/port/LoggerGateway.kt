package domain.port

import data.logger.LogSession
import data.logger.LoggerConfig
import data.logger.LoggerManager
import data.logger.LoggerMode
import data.logger.uds.CanAdapterType
import data.logger.uds.PcanEnvironmentStatus
import data.logger.uds.UdsDidScanProgress
import data.logger.uds.UdsDidScanResult
import data.logger.uds.UdsProbeResult
import data.parser.ecu.EcuFile
import data.project.Car
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Domain port encapsulating hardware transport discovery, logger process creation, UDS probing,
 * `.ecu`/`.cfg` file parsing & export, and open-car logging eligibility so `LoggerViewModel`
 * and `LoggerScreen` never touch hardware/singleton APIs directly.
 */
interface LoggerGateway {
    val openCar: StateFlow<Car?>

    fun canStartLogging(car: Car?): Boolean
    fun isSerialLibraryAvailable(): Boolean = true
    fun isPcanAvailable(): Boolean
    fun inspectPcanEnvironment(): PcanEnvironmentStatus
    fun listSerialPorts(): List<String>

    fun createLogger(mode: LoggerMode, adapterType: CanAdapterType): LoggerManager
    suspend fun probeUdsEcu(activeLogger: LoggerManager?, adapterType: CanAdapterType, config: LoggerConfig): UdsProbeResult
    suspend fun scanUdsDidsToCsv(
        activeLogger: LoggerManager?,
        adapterType: CanAdapterType,
        config: LoggerConfig,
        outputFile: File,
        onProgress: (UdsDidScanProgress) -> Unit = {},
    ): UdsDidScanResult

    fun parseEcuFile(file: File): EcuFile?
    fun parseCfgVariables(file: File): Set<String>?
    fun writeCfgFile(
        outputFile: File,
        ecuFilename: String,
        variables: List<Triple<String, String, String>>,
        description: String
    )
    fun basicPresetVariableNames(): Set<String>
    fun ldrpidPresetVariableNames(): Set<String>

    fun parseLogFile(file: File): LogSession
    fun exportCsv(session: LogSession, outputFile: File)
}
