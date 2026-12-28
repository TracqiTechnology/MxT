package data.adapter

import data.generator.A2lToXdfGenerator
import data.model.EcuPlatform
import data.parser.a2l.A2lParser
import data.parser.a2l.EcuEntry
import data.parser.xdf.TableDefinition
import data.sniffer.RamSnifferEngine
import data.sniffer.SignatureDatabase
import data.sniffer.SniffResult
import data.sniffer.SnifferState
import data.writer.EcuWriter
import data.writer.ReportExporter
import data.writer.XdfPatchWriter
import domain.model.optimizer.MapDelta
import domain.model.optimizer.OptimizerCalculator
import domain.port.A2lToolsGateway
import domain.port.CalibrationExportGateway
import domain.port.RamSnifferGateway
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** Concrete data-layer adapter implementing [A2lToolsGateway]. */
class DefaultA2lToolsGateway : A2lToolsGateway {
    override fun parseA2lForEcu(file: File): A2lToolsGateway.A2lEcuBuildResult {
        val parseResult = A2lParser.parse(file)
        val entries = A2lParser.buildEcuEntries(parseResult.measurements, parseResult.compuMethods)
        return A2lToolsGateway.A2lEcuBuildResult(
            compuMethodCount = parseResult.compuMethods.size,
            measurementCount = parseResult.measurements.size,
            entries = entries,
            measurementsWithoutAddress = parseResult.measurementsWithoutAddress,
        )
    }

    override fun writeEcuAndDefaultCfgs(
        entries: List<EcuEntry>,
        ecuFile: File,
        partNumber: String,
        swNumber: String,
        engineId: String,
    ): Triple<File, File, Pair<Int, Int>> {
        EcuWriter.writeEcuFile(
            entries,
            ecuFile,
            partNumber = partNumber,
            swNumber = swNumber,
            engineId = engineId,
        )
        val baseName = ecuFile.nameWithoutExtension
        val ecuFilename = ecuFile.name
        val cfgBasic = File(ecuFile.parentFile, "${baseName}_basic.cfg")
        EcuWriter.writeCfgFile(
            cfgBasic,
            ecuFilename,
            EcuWriter.BASIC_VARIABLES,
            description = "Basic tuning log config",
        )
        val cfgLdrpid = File(ecuFile.parentFile, "${baseName}_ldrpid.cfg")
        EcuWriter.writeCfgFile(
            cfgLdrpid,
            ecuFilename,
            EcuWriter.LDRPID_VARIABLES,
            description = "LDRPID/boost tuning log config",
        )
        return Triple(cfgBasic, cfgLdrpid, EcuWriter.BASIC_VARIABLES.size to EcuWriter.LDRPID_VARIABLES.size)
    }

    override fun generateXdf(tableDefinitions: List<TableDefinition>, title: String): String =
        A2lToXdfGenerator.generate(tableDefinitions = tableDefinitions, title = title)
}

/** Concrete data-layer adapter implementing [RamSnifferGateway]. */
class DefaultRamSnifferGateway(
    private val engine: RamSnifferEngine = RamSnifferEngine(),
) : RamSnifferGateway {
    override val state: StateFlow<SnifferState> get() = engine.state

    override suspend fun buildFromDamos(ref: File, bin: File, platform: EcuPlatform): SignatureDatabase =
        engine.buildFromDamos(ref, bin, platform)

    override suspend fun buildFromEcu(ref: File, bin: File, platform: EcuPlatform): SignatureDatabase =
        engine.buildFromEcu(ref, bin, platform)

    override suspend fun buildFromA2l(ref: File, bin: File, platform: EcuPlatform): SignatureDatabase =
        engine.buildFromA2l(ref, bin, platform)

    override suspend fun sniff(targetBin: File, db: SignatureDatabase): List<SniffResult> =
        engine.sniff(targetBin, db)

    override fun exportToEcuAndCfg(
        results: List<SniffResult>,
        db: SignatureDatabase,
        ecuFile: File,
        partNumber: String,
        swNumber: String,
        engineId: String,
    ): Pair<Int, File> {
        val ecuEntries = engine.exportToEcuEntries(results, db)
        EcuWriter.writeEcuFile(
            ecuEntries,
            ecuFile,
            partNumber = partNumber,
            swNumber = swNumber,
            engineId = engineId,
        )
        val cfgBasic = File(ecuFile.parentFile, "${ecuFile.nameWithoutExtension}_basic.cfg")
        EcuWriter.writeCfgFile(
            cfgBasic,
            ecuFile.name,
            EcuWriter.BASIC_VARIABLES,
            description = "Sniffed basic log config",
        )
        return ecuEntries.size to cfgBasic
    }
}

/** Concrete data-layer adapter implementing [CalibrationExportGateway]. */
class DefaultCalibrationExportGateway : CalibrationExportGateway {
    override fun writeXdfPatch(target: File, corrections: List<Pair<TableDefinition, MapDelta>>) {
        XdfPatchWriter.write(target, corrections)
    }

    override fun exportOptimizerHtmlReport(
        outputFile: File,
        result: OptimizerCalculator.OptimizerResult,
    ) {
        ReportExporter.export(
            outputFile = outputFile,
            result = result,
            pulls = result.pulls,
            transients = result.transients,
            safetyModes = result.safetyModes,
            convergence = result.convergenceHistory,
            kfurlResult = result.kfurlSolverResult,
        )
    }
}
