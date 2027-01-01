package data.repository

import data.logger.CsvExporter
import data.logger.LogSession
import data.logger.LoggerConfig
import data.logger.LoggerManager
import data.logger.LoggerMode
import data.logger.Me7LoggerProcess
import data.logger.kwp2000.Kwp2000NativeLogger
import data.logger.protocol.JSerialCommProvider
import data.logger.protocol.SerialPortEnumerator
import data.logger.uds.CanAdapterType
import data.logger.uds.CanTransport
import data.logger.uds.PcanEnvironmentStatus
import data.logger.uds.PcanTransport
import data.logger.uds.SlcanTransport
import data.logger.uds.UdsDidScanProgress
import data.logger.uds.UdsDidScanResult
import data.logger.uds.UdsNativeLogger
import data.logger.uds.UdsProbeResult
import data.logs.LogChannelCheck
import data.parser.ecu.CfgFileParser
import data.parser.ecu.EcuFile
import data.parser.ecu.EcuFileParser
import data.project.Car
import data.writer.EcuWriter
import domain.port.AppProjectRepository
import domain.port.CarLogLibraryRepository
import domain.port.LoggerGateway
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Pure store-backed [LoggerGateway] using injected [AppProjectRepository] and
 * [CarLogLibraryRepository] instead of `CurrentProject` / `ProjectAccess`.
 */
class StoreLoggerGateway(
    private val project: AppProjectRepository,
    private val logLibrary: CarLogLibraryRepository,
) : LoggerGateway {

    override val openCar: StateFlow<Car?> get() = project.openCar

    /** Every car has somewhere for a recording to go: a revision, or its own log folder. */
    override fun canStartLogging(car: Car?): Boolean = true

    override fun isSerialLibraryAvailable(): Boolean = JSerialCommProvider.isAvailable()

    override fun isPcanAvailable(): Boolean = PcanTransport.isAvailable()

    override fun inspectPcanEnvironment(): PcanEnvironmentStatus =
        PcanTransport.inspectEnvironment()

    override fun listSerialPorts(): List<String> =
        SerialPortEnumerator.listPorts().map { it.displayName }

    override fun createLogger(mode: LoggerMode, adapterType: CanAdapterType): LoggerManager =
        when (mode) {
            LoggerMode.ME7LOGGER_EXE -> Me7LoggerProcess(timeName())
            LoggerMode.NATIVE_KWP2000 -> Kwp2000NativeLogger(JSerialCommProvider())
            LoggerMode.NATIVE_UDS -> {
                val transport: CanTransport = when (adapterType) {
                    CanAdapterType.SLCAN -> SlcanTransport(JSerialCommProvider())
                    CanAdapterType.PCAN -> PcanTransport()
                }
                UdsNativeLogger(transport, littleEndian = true)
            }
        }

    override suspend fun probeUdsEcu(
        activeLogger: LoggerManager?,
        adapterType: CanAdapterType,
        config: LoggerConfig,
    ): UdsProbeResult {
        val uds = activeLogger as? UdsNativeLogger
        return if (uds != null) {
            uds.probeEcu(config)
        } else {
            val tr: CanTransport = when (adapterType) {
                CanAdapterType.SLCAN -> SlcanTransport(JSerialCommProvider())
                CanAdapterType.PCAN -> PcanTransport()
            }
            UdsNativeLogger(tr, littleEndian = true).probeEcu(config)
        }
    }

    override suspend fun scanUdsDidsToCsv(
        activeLogger: LoggerManager?,
        adapterType: CanAdapterType,
        config: LoggerConfig,
        outputFile: File,
        onProgress: (UdsDidScanProgress) -> Unit,
    ): UdsDidScanResult {
        if (activeLogger != null) {
            val activeState = activeLogger.status.value
            if (
                activeState == data.logger.LoggerStatus.CONNECTING ||
                activeState == data.logger.LoggerStatus.CONNECTED ||
                activeState == data.logger.LoggerStatus.LOGGING
            ) {
                return UdsDidScanResult(
                    success = false,
                    summary = "Disconnect the active logger session before scanning UDS 0x22 DIDs.",
                )
            }
        }
        val tr: CanTransport = when (adapterType) {
            CanAdapterType.SLCAN -> SlcanTransport(JSerialCommProvider())
            CanAdapterType.PCAN -> PcanTransport()
        }
        return UdsNativeLogger(tr, littleEndian = true).scanDidsToCsv(config, outputFile = outputFile, onProgress = onProgress)
    }

    override fun parseEcuFile(file: File): EcuFile? =
        if (file.exists()) runCatching { EcuFileParser.parse(file) }.getOrNull() else null

    override fun parseCfgVariables(file: File): Set<String>? =
        if (file.exists()) runCatching { CfgFileParser.parse(file).variables.map { it.name }.toSet() }.getOrNull() else null

    override fun writeCfgFile(
        outputFile: File,
        ecuFilename: String,
        variables: List<Triple<String, String, String>>,
        description: String,
    ) {
        EcuWriter.writeCfgFile(
            outputFile = outputFile,
            ecuFilename = ecuFilename,
            variables = variables,
            description = description,
        )
    }

    override fun basicPresetVariableNames(): Set<String> =
        EcuWriter.BASIC_VARIABLES.map { it.first }.toSet()

    override fun ldrpidPresetVariableNames(): Set<String> =
        EcuWriter.LDRPID_VARIABLES.map { it.first }.toSet()

    override fun parseLogFile(file: File): LogSession =
        Me7LoggerProcess(timeName()).parseLogFile(file)

    private fun timeName(): String? =
        openCar.value?.let { LogChannelCheck.timeNameFor(it, logLibrary.effectiveSettingsFor(it)) }

    override fun exportCsv(session: LogSession, outputFile: File) {
        CsvExporter.export(session, outputFile)
    }
}
