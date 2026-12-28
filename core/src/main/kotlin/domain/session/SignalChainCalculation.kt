package domain.session

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.profile.ConfigurationProfile
import data.project.MapAssignment
import domain.math.map.Map3d
import domain.model.optimizer.FileTargetLookup
import domain.model.optimizer.KfurlSolver
import domain.model.optimizer.OptimizerCalculator
import domain.model.platform.CalibrationPlatform
import domain.model.platform.CalibrationPlatformService
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.PlantLogLoader
import domain.model.simulator.plant.detectDs1MapSwitchLabel
import domain.port.BinWriteGateway
import domain.port.CalibrationMapSlot
import domain.port.OptimizerSettings
import ecu.api.EcuModule
import ecu.api.EcuOptimizerAdapter
import java.io.File

/** Signal Chain uses the selected logs and the same file target lookup on and off screen. */
fun analyzeSignalChain(
    module: EcuModule,
    tables: List<FlowTable>,
    files: List<File>,
    settings: OptimizerSettings,
    in5120: Boolean,
    binaryPlatform: CalibrationPlatform,
    directInjectorFlowCcMin: Double,
    profileName: String?,
    profiles: List<ConfigurationProfile>,
    assignments: Map<String, MapAssignment>,
    parsed: ecu.api.EcuLogAdapter.ParsedOptimizerLogs,
    find: (CalibrationMapSlot) -> FlowTable?,
    writer: BinWriteGateway,
    loggedMapSwitch: (List<File>, Boolean) -> String = { logs, hack5120 -> readLoggedMapSwitch(logs, module.platform, hack5120) },
): OptimizerCalculator.OptimizerResult? {
    val kfurl = KfurlSolver.selectKfurl(tables, find(CalibrationMapSlot.KFURL)).table
    val hack5120 = CalibrationPlatformService.effectiveHack5120(binaryPlatform, car = in5120 || parsed.normalizedFrom5120)
    val normalized = module.mapCatalog.normalizeOptimizerMaps(
        mapList = tables,
        kfldimxPair = find(CalibrationMapSlot.KFLDIMX),
        kfurlPair = kfurl,
        kfldrq0Pair = null,
        kfldrq1Pair = null,
        kfldrq2Pair = null,
        hack5120 = hack5120,
        autoDetect5120FromBin = false,
        preferExplicitPairs = true,
        kfldrlPair = find(CalibrationMapSlot.KFLDRL),
    )
    val kfmiop = find(CalibrationMapSlot.KFMIOP)
    val kfmirl = find(CalibrationMapSlot.KFMIRL)
    val targets = FileTargetLookup.of(module.platform, tables) { fileTables ->
        val mapSwitch = mapSwitchOf(module, fileTables) { loggedMapSwitch(files, hack5120) }
        EcuCalibrationSnapshot.fromMapList(
            mapList = fileTables,
            platform = module.platform,
            label = "file",
            profile = profiles.firstOrNull { it.name == profileName }
                ?: EcuCalibrationSnapshot.defaultProfileFor(module.platform),
            hack5120 = hack5120,
            selectedMaps = assignments,
            ds1MapSwitchLabel = mapSwitch,
        )
    }
    return module.optimizer.analyze(
        EcuOptimizerAdapter.AnalysisRequest(
            values = parsed.me7FormatValues,
            rawMed17Values = parsed.rawMed17Values,
            kfldrlMap = null,
            kfldimxMap = null,
            kfpbrkMap = find(CalibrationMapSlot.KFPBRK)?.second,
            kfmiopMap = kfmiop?.second,
            kfmiopDefinition = kfmiop?.first,
            kfmirlMap = kfmirl?.second,
            kfmirlDefinition = kfmirl?.first,
            kfurl = normalized.normalizeKfurlScalar(
                settings.kfurl, kfurl?.second?.zAxis?.firstOrNull()?.firstOrNull()
            ),
            kfurlMap = normalized.kfurlForAnalysis,
            toleranceMbar = settings.mapToleranceMbar,
            minThrottleAngle = settings.minThrottleAngle,
            logSummaries = parsed.logSummaries,
            kfmiopMaxEncodable = kfmiop?.first?.let { writer.encodableRange(it.zAxis)?.endInclusive },
            directInjectorFlowCcMin = directInjectorFlowCcMin,
            allTables = tables,
            targetAt = targets,
        )
    )?.copy(boostChannel = parsed.boostChannel)
}

/**
 * The DS1 slot the selected logs ran, as Simulate finds it and under its conditions; its own start, Gasoline 0, where
 * the file has no switched maps or the logs name no slot.
 */
private fun mapSwitchOf(module: EcuModule, tables: List<Pair<TableDefinition, Map3d>>, logged: () -> String): String =
    if (module.writeTargetPolicy.supportsMapSwitching && module.mapCatalog.hasActiveMapSwitchCalibration(tables)) logged()
    else DS1_START_SLOT

/** The DS1 slot [files] ran, or the start slot where they name none. Reads every file. */
internal fun readLoggedMapSwitch(files: List<File>, platform: EcuPlatform, hack5120: Boolean): String {
    val samples = files.map { PlantLogLoader.loadFiles(listOf(it), platform, hack5120Fallback = hack5120) }
    return if (samples.all { it.isEmpty() }) DS1_START_SLOT else detectDs1MapSwitchLabel(samples, DS1_START_SLOT)
}

private const val DS1_START_SLOT = "Gasoline 0"
