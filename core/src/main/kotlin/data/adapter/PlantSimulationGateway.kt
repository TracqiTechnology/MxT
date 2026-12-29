package data.adapter

import data.contract.Me7LogFileContract
import data.logs.LogDetector
import data.logs.LogKind
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.project.MapAssignment
import domain.math.map.Map3d
import domain.model.simulator.ConfiguredColumnsGateway
import domain.model.simulator.plant.BinComparisonResult
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EngineLogSample
import domain.model.simulator.plant.EnginePlantCalibrator
import domain.model.simulator.plant.HeldOutAccuracy
import domain.model.simulator.plant.LoggedWotPull
import domain.model.simulator.plant.PlantBacktestValidator
import domain.model.simulator.plant.PlantLogLoader
import domain.model.simulator.plant.RevisionPulls
import domain.model.simulator.plant.TurboDynamics
import domain.model.simulator.plant.detectDs1MapSwitchLabel
import domain.model.simulator.plant.WidebandLog
import domain.port.SimulationBinChoice
import domain.port.SimulationGateway
import domain.port.SimulationLogRef
import domain.port.SimulationRunRequest
import ecu.registry.EcuModules
import java.io.File
import java.io.FileInputStream
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * Production [SimulationGateway] executing closed-loop plant calibration and 50 Hz
 * Base-vs-Candidate BIN comparison via [EcuCalibrationSnapshot], [PlantLogLoader],
 * [EnginePlantCalibrator], and [ClosedLoopEngineSimulator].
 */
class PlantSimulationGateway : ConfiguredColumnsGateway {

    override fun runComparison(request: SimulationRunRequest): BinComparisonResult = runComparison(request, DEFAULT_CAM_COLUMN)

    override fun runComparison(request: SimulationRunRequest, camAngleColumn: String): BinComparisonResult {
        val ecuModule = EcuModules.forPlatform(request.platform)
        val activeBin = request.activeBinFile

        val (widebandLogs, ecuLogs) = request.effectiveLogs.partition { it.isWideband() }
        // A wideband log is filed under any revision: the drive it was recorded on is found by its engine speed.
        val filedElsewhere = if (request.useCarHistory) request.sameEcuLogsByRevision.values.flatten().filter { it.kind == LogKind.WIDEBAND_CSV } else emptyList()
        val widebands = (widebandLogs + filedElsewhere).distinctBy { it.file.absolutePath }.mapNotNull(::widebandIn)
        val samplesByLog = samplesOf(ecuLogs, request.platform, widebands, camAngleColumn)
        val samples = samplesByLog.flatten()

        fun loadMapsFor(
            choice: SimulationBinChoice?,
            reuseOther: Pair<SimulationBinChoice?, List<Pair<TableDefinition, Map3d>>>? = null
        ): List<Pair<TableDefinition, Map3d>> {
            if (choice != null && choice.file.isFile && request.activeDefinitions.isNotEmpty()) {
                if (activeBin != null && activeBin.isFile && sameFile(choice.file, activeBin) && request.activeTables.isNotEmpty()) {
                    return request.activeTables
                }
                val otherChoice = reuseOther?.first
                if (otherChoice != null && otherChoice.file.isFile && sameFile(choice.file, otherChoice.file)) {
                    return reuseOther.second
                }
                return FileInputStream(choice.file).use { BinParser.parseToList(it, request.activeDefinitions) }
            }
            return request.activeTables
        }

        val baseMaps = loadMapsFor(request.baseChoice)
        val candMaps = loadMapsFor(request.candidateChoice, reuseOther = request.baseChoice to baseMaps)
        val hasSwitchCal = (baseMaps.isEmpty() && candMaps.isEmpty()) ||
            ecuModule.mapCatalog.hasActiveMapSwitchCalibration(baseMaps) ||
            ecuModule.mapCatalog.hasActiveMapSwitchCalibration(candMaps)

        // Where no map is switched, the slot changes nothing and is never a what-if.
        val switchesMaps = ecuModule.writeTargetPolicy.supportsMapSwitching && hasSwitchCal
        // A request that leaves the slot to the logs names what to run where they give none; a hand-picked one does not.
        val unlogged = if (request.ds1SwitchAutoDetect) request.ds1MapSwitchLabel else UNLOGGED_DS1_LABEL
        val loggedDs1Label = if (switchesMaps) detectDs1MapSwitchLabel(samplesByLog, unlogged) else null
        val effectiveDs1Label =
            if (request.ds1SwitchAutoDetect && loggedDs1Label != null) loggedDs1Label else request.ds1MapSwitchLabel

        val baseSnap = snapshotOf(request, request.baseChoice, baseMaps, "Base BIN", effectiveDs1Label)
        val candSnap = snapshotOf(request, request.candidateChoice, candMaps, "Active BIN", effectiveDs1Label)

        val history = if (request.useCarHistory && samples.isNotEmpty()) pullsOfOtherRevisions(request, camAngleColumn) else emptyList()
        val plant = EnginePlantCalibrator.calibrate(samples = samples, baseCalibration = baseSnap, history = history, dynoProfile = request.dynoProfile)
        val defaultCond = ClosedLoopEngineSimulator.defaultConditionsFor(plant)
        val cond = defaultCond.copy(
            baroMbar = request.baroOverrideMbar ?: defaultCond.baroMbar,
            iatC = request.iatOverrideC ?: defaultCond.iatC,
            gear = if (request.gear in 1..7) request.gear else defaultCond.gear,
            hardwareInjectorFlowRatio = request.injectorFlowRatio,
            targetLoadOverridePct = request.targetLoadOverridePct
        )

        val asLogged = cond.gear == plant.summary.dominantGear &&
            (loggedDs1Label == null || effectiveDs1Label == loggedDs1Label)
        return ClosedLoopEngineSimulator.compareBins(
            plant, baseSnap, candSnap, cond, feedForward = request.feedForward
        ).copy(asLogged = asLogged)
    }

    private fun snapshotOf(
        request: SimulationRunRequest,
        choice: SimulationBinChoice?,
        maps: List<Pair<TableDefinition, Map3d>>,
        fallbackLabel: String,
        ds1Label: String
    ): EcuCalibrationSnapshot {
        val activeProfile = request.openCarProfileName?.takeIf { it.isNotBlank() }?.let { name ->
            request.allProfiles.firstOrNull { it.name == name }
        } ?: EcuCalibrationSnapshot.defaultProfileFor(request.platform)

        // Prefer the open car's profile displacement/cylinders so an ME7 global preference (2.7L/6-cyl)
        // never leaks into a MED17 RS3 (2.48L/5-cyl) or vice versa.
        val ecuModule = EcuModules.forPlatform(request.platform)
        val disp = activeProfile?.primaryFueling?.displacement?.takeIf { it in 0.5..10.0 }
            ?: request.primaryDisplacementLiters.takeIf { it in 0.5..10.0 && !request.hasOpenCar }
            ?: ecuModule.physics.defaultDisplacementLiters
        val cyl = activeProfile?.primaryFueling?.numCylinders?.takeIf { it in 2..16 }
            ?: request.primaryNumCylinders.takeIf { it in 2..16 && !request.hasOpenCar }
            ?: ecuModule.physics.defaultCylinders

        val resolvedProfile = activeProfile ?: EcuCalibrationSnapshot.defaultProfileFor(request.platform)
        return EcuCalibrationSnapshot.fromMapList(
            mapList = maps,
            platform = request.platform,
            label = choice?.label ?: fallbackLabel,
            binFile = choice?.file?.takeIf { it.isFile } ?: request.activeBinFile?.takeIf { it.isFile },
            profile = resolvedProfile,
            displacementLiters = disp,
            cylinders = cyl,
            ds1MapSwitchLabel = ds1Label,
            hack5120 = choice?.hack5120 ?: request.hack5120,
            selectedMaps = request.selectedMaps
        )
    }

    private data class AccuracyKey(
        val logs: List<Pair<Int, List<LogKey>>>,
        val bins: List<Triple<String, Long, Boolean>>,
        val definitions: List<TableDefinition>,
        val selectedMaps: Map<String, MapAssignment>,
        /** What else a snapshot of a BIN takes from the request. */
        val settings: List<Any?>
    )

    /** One check at a time: a change of the conditions asks for the same one again while the last is still running. */
    private val checking = Any()

    @Volatile
    private var lastAccuracy: Pair<AccuracyKey, HeldOutAccuracy?>? = null

    override fun heldOutAccuracy(request: SimulationRunRequest): HeldOutAccuracy? = heldOutAccuracy(request, DEFAULT_CAM_COLUMN)

    override fun heldOutAccuracy(request: SimulationRunRequest, camAngleColumn: String): HeldOutAccuracy? = synchronized(checking) {
        if (!request.useCarHistory || request.activeDefinitions.isEmpty()) return@synchronized null
        val base = request.baseRevisionNumber
        val revisions = request.sameEcuLogsByRevision.filterValues { it.isNotEmpty() }.keys.filter { base == null || it <= base }.sortedDescending()
        val runs = pullsOf(revisions, request, HELD_OUT_REVISIONS + TurboDynamics.MAX_REVISIONS, camAngleColumn)
        val bins = runs.take(HELD_OUT_REVISIONS + 1).mapNotNull { request.revisionBins[it.revision] }.filter { it.file.isFile }
        val key = AccuracyKey(
            runs.map { run -> run.revision to request.sameEcuLogsByRevision.getValue(run.revision).map { keyOf(it, request.platform, camAngleColumn) } },
            bins.map { Triple(it.file.absolutePath, it.file.lastModified(), it.hack5120) },
            request.activeDefinitions, request.selectedMaps,
            listOf(
                request.platform, request.openCarProfileName, request.allProfiles, request.primaryDisplacementLiters, request.primaryNumCylinders,
                request.hasOpenCar, request.ds1MapSwitchLabel, request.dynoProfile
            )
        )
        lastAccuracy?.let { (of, accuracy) -> if (of == key) return@synchronized accuracy }
        val calibrations = runs.take(HELD_OUT_REVISIONS + 1).parallelStream().map { run ->
            run.revision to request.revisionBins[run.revision]?.takeIf { it.file.isFile }?.let { bin ->
                val maps = FileInputStream(bin.file).use { BinParser.parseToList(it, request.activeDefinitions) }
                snapshotOf(request, bin, maps, "", detectDs1MapSwitchLabel(run.pulls.map { it.samples }, request.ds1MapSwitchLabel))
            }
        }.toList().toMap()
        PlantBacktestValidator.accuracyOf(PlantBacktestValidator.heldOut(runs, HELD_OUT_REVISIONS, request.dynoProfile) { calibrations[it] })
            .also { lastAccuracy = key to it }
    }

    private fun SimulationLogRef.isWideband() = (kind ?: LogDetector.inspect(file).kind) == LogKind.WIDEBAND_CSV

    /** The pulls of the car's other revisions, nearest to the base revision first: older ones before newer ones. */
    private fun pullsOfOtherRevisions(request: SimulationRunRequest, camAngleColumn: String): List<RevisionPulls> {
        val base = request.baseRevisionNumber
        val read = request.effectiveLogs.map { it.revision }
        val (older, newer) = request.sameEcuLogsByRevision.filterValues { it.isNotEmpty() }.keys
            .filter { it != base && it !in read }.partition { base == null || it < base }
        return pullsOf(older.sortedDescending() + newer.sorted(), request, TurboDynamics.MAX_REVISIONS - 1, camAngleColumn)
    }

    /** The first [count] of [revisions] that hold a pull. */
    private fun pullsOf(revisions: List<Int>, request: SimulationRunRequest, count: Int, camAngleColumn: String): List<RevisionPulls> {
        val found = mutableListOf<RevisionPulls>()
        for (some in revisions.chunked(count)) {
            found += some.parallelStream()
                .map { rev -> RevisionPulls(rev, request.sameEcuLogsByRevision[rev].orEmpty().filter { it.kind != LogKind.WIDEBAND_CSV }.flatMap { pullsIn(it, request.platform, camAngleColumn) }) }
                .toList().filter { it.pulls.isNotEmpty() }
            if (found.size >= count) break
        }
        return found.take(count)
    }

    private fun keyOf(log: SimulationLogRef, platform: EcuPlatform, camAngleColumn: String) =
        LogKey(log.file.absolutePath, log.file.lastModified(), log.file.length(), platform, log.hack5120, camAngleColumn)

    private val widebandByLog = ConcurrentHashMap<Pair<String, Long>, Optional<WidebandLog>>()

    private fun widebandIn(log: SimulationLogRef): WidebandLog? =
        widebandByLog.computeIfAbsent(log.file.absolutePath to log.file.lastModified()) { Optional.ofNullable(WidebandLog.read(log.file)) }.orElse(null)

    private data class LogKey(
        val path: String, val modified: Long, val length: Long, val platform: EcuPlatform, val hack5120: Boolean, val camAngleColumn: String
    )

    /** Most of a car's logs hold no pull, and there can be hundreds between two revisions that do. */
    private val logsWithoutPulls: MutableSet<LogKey> = ConcurrentHashMap.newKeySet()

    /** A car's logs are megabytes each and the same ones are read on every run, so their pulls are kept. */
    private val pullsByLog = object : LinkedHashMap<LogKey, List<LoggedWotPull>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<LogKey, List<LoggedWotPull>>) = size > 300
    }

    private data class SamplesKey(val logs: List<LogKey>, val widebands: List<WidebandLog>)

    @Volatile
    private var lastSamples: Pair<SamplesKey, List<List<EngineLogSample>>>? = null

    /** The samples of each of [logs]. A change of the conditions or of a BIN runs on the ones read last. */
    private fun samplesOf(
        logs: List<SimulationLogRef>, platform: EcuPlatform, widebands: List<WidebandLog>, camAngleColumn: String
    ): List<List<EngineLogSample>> {
        val key = SamplesKey(logs.map { keyOf(it, platform, camAngleColumn) }, widebands)
        lastSamples?.let { (of, samples) -> if (of == key) return samples }
        return logs.map {
            PlantLogLoader.loadFiles(
                listOf(it.file), platform, hack5120Fallback = it.hack5120, widebands = widebands, camAngleColumn = camAngleColumn
            )
        }
            .also { lastSamples = key to it }
    }

    private fun pullsIn(log: SimulationLogRef, platform: EcuPlatform, camAngleColumn: String): List<LoggedWotPull> {
        val key = keyOf(log, platform, camAngleColumn)
        if (key in logsWithoutPulls) return emptyList()
        synchronized(pullsByLog) { pullsByLog[key] }?.let { return it }
        val pulls = PlantLogLoader.segmentWotPulls(
            PlantLogLoader.loadFiles(listOf(log.file), platform, hack5120Fallback = log.hack5120, camAngleColumn = camAngleColumn)
        )
        if (pulls.isEmpty()) logsWithoutPulls += key else synchronized(pullsByLog) { pullsByLog[key] = pulls }
        return pulls
    }

    private fun sameFile(a: File, b: File): Boolean =
        runCatching { a.canonicalFile == b.canonicalFile }.getOrDefault(a.absolutePath == b.absolutePath)

    private companion object {
        /** How many revisions the simulator is checked against. */
        const val HELD_OUT_REVISIONS = 6
        const val UNLOGGED_DS1_LABEL = "Gasoline 0"
        val DEFAULT_CAM_COLUMN = Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER.defaultHeader
    }
}
