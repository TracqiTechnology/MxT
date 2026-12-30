package data.adapter

import data.logs.LogDetector
import data.logs.LogKind
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.me7log.PedalSensorLogReader
import data.parser.xdf.TableDefinition
import data.project.MapAssignment
import data.project.draft.changedMaps
import domain.math.map.Map3d
import domain.model.pedal.PedalSample
import domain.model.pedal.PedalSensorScaling
import domain.model.simulator.checks.ConditionChecks
import domain.model.simulator.checks.ConditionChecksGateway
import domain.model.simulator.checks.ConditionSweep
import domain.model.simulator.checks.Me7TorqueMonitorCheck
import domain.model.simulator.checks.Me7TorqueMonitorSupport
import domain.model.simulator.plant.BinComparisonResult
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EngineLogSample
import domain.model.simulator.plant.EnginePlantCalibrator
import domain.model.simulator.plant.EnginePlantModel
import domain.model.simulator.plant.SimulationConditions
import domain.model.simulator.plant.HeldOutAccuracy
import domain.model.simulator.plant.LoggedWotPull
import domain.model.simulator.plant.MapChangeSummary
import domain.model.simulator.plant.PlantBacktestValidator
import domain.model.simulator.plant.PlantLogLoader
import domain.model.simulator.plant.RevisionPulls
import domain.model.simulator.plant.TurboDynamics
import domain.model.simulator.plant.detectDs1MapSwitchLabel
import domain.model.simulator.replay.ReplayReport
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
import kotlin.math.abs

/**
 * Production [SimulationGateway] executing closed-loop plant calibration and 50 Hz
 * Base-vs-Candidate BIN comparison via [EcuCalibrationSnapshot], [PlantLogLoader],
 * [EnginePlantCalibrator], and [ClosedLoopEngineSimulator].
 */
class PlantSimulationGateway : SimulationGateway, ConditionChecksGateway {

    override fun runComparison(request: SimulationRunRequest): BinComparisonResult {
        val prepared = prepare(request)
        val cond = conditionsFor(prepared.plant, request)
        val asLogged = cond.gear == prepared.plant.summary.dominantGear &&
            (prepared.loggedDs1Label == null || prepared.effectiveDs1Label == prepared.loggedDs1Label)
        val comparison = ClosedLoopEngineSimulator.compareBins(
            prepared.plant, prepared.plant.baseCalibration, prepared.candidate, cond, feedForward = request.feedForward
        )
        return comparison.copy(
            asLogged = asLogged,
            mapSwitchAvailable = prepared.switchesMaps,
            mapChanges = draftMapChanges(request, prepared, comparison.mapChanges)
        )
    }

    override fun runChecks(
        request: SimulationRunRequest,
        gears: List<Int>,
        isActive: () -> Boolean
    ): ConditionChecks? {
        if (!isActive()) return null
        val prepared = prepare(request)
        val monitor = if (
            EcuModules.forPlatform(request.platform).simulator is Me7TorqueMonitorSupport &&
            Me7TorqueMonitorCheck.hasMonitorMaps(prepared.candidateMaps)
        ) {
            Me7TorqueMonitorCheck.fromMaps(prepared.candidateMaps, pedalScalingFor(request))
        } else null
        return ConditionSweep.run(
            prepared.plant, prepared.candidate, gears, conditionsFor(prepared.plant, request), monitor, isActive
        )
    }

    private data class PreparedComparison(
        val plant: EnginePlantModel,
        val candidate: EcuCalibrationSnapshot,
        val baseMaps: List<Pair<TableDefinition, Map3d>>,
        val candidateMaps: List<Pair<TableDefinition, Map3d>>,
        val switchesMaps: Boolean,
        val loggedDs1Label: String?,
        val effectiveDs1Label: String
    )

    private fun prepare(request: SimulationRunRequest): PreparedComparison {
        val ecuModule = EcuModules.forPlatform(request.platform)
        val activeBin = request.activeBinFile

        val (widebandLogs, ecuLogs) = request.effectiveLogs.partition { it.isWideband() }
        // A wideband log is filed under any revision: the drive it was recorded on is found by its engine speed.
        val widebands = (widebandLogs + historyWidebandLogs(request)).distinctBy { it.file.absolutePath }.mapNotNull(::widebandIn)
        val samplesByLog = samplesOf(ecuLogs, request.platform, widebands, request.camAngleColumn)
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
        val switchesMaps = ecuModule.writeTargetPolicy.supportsMapSwitching && (
            ecuModule.mapCatalog.hasActiveMapSwitchCalibration(baseMaps) ||
                ecuModule.mapCatalog.hasActiveMapSwitchCalibration(candMaps)
        )

        // Where no map is switched, the slot changes nothing and is never a what-if.
        val mapsUnknown = baseMaps.isEmpty() && candMaps.isEmpty()
        val canInferLoggedSlot = switchesMaps || (mapsUnknown && ecuModule.writeTargetPolicy.supportsMapSwitching)
        // A request that leaves the slot to the logs names what to run where they give none; a hand-picked one does not.
        val unlogged = if (request.ds1SwitchAutoDetect) request.ds1MapSwitchLabel else UNLOGGED_DS1_LABEL
        val loggedDs1Label = if (canInferLoggedSlot) detectDs1MapSwitchLabel(samplesByLog, unlogged) else null
        val effectiveDs1Label =
            if (request.ds1SwitchAutoDetect && loggedDs1Label != null) loggedDs1Label else request.ds1MapSwitchLabel

        val baseSnap = snapshotOf(request, request.baseChoice, baseMaps, "Base BIN", effectiveDs1Label)
        val candSnap = snapshotOf(request, request.candidateChoice, candMaps, "Active BIN", effectiveDs1Label)

        val history = if (request.useCarHistory && samples.isNotEmpty()) pullsOfOtherRevisions(request) else emptyList()
        val plant = EnginePlantCalibrator.calibrate(samples = samples, baseCalibration = baseSnap, history = history, dynoProfile = request.dynoProfile)
        return PreparedComparison(plant, candSnap, baseMaps, candMaps, switchesMaps, loggedDs1Label, effectiveDs1Label)
    }

    private fun draftMapChanges(
        request: SimulationRunRequest,
        prepared: PreparedComparison,
        snapshotChanges: List<MapChangeSummary>
    ): List<MapChangeSummary> {
        val base = prepared.plant.baseCalibration.binFile?.takeIf { it.isFile } ?: return snapshotChanges
        val candidate = prepared.candidate.binFile?.takeIf { it.isFile } ?: return snapshotChanges
        if (request.activeDefinitions.isEmpty()) return snapshotChanges
        if (sameFile(base, candidate)) return emptyList()

        val pages = EcuModules.forPlatform(request.platform).workflow.settingsPages
        val names = changedMaps(base.readBytes(), candidate.readBytes(), request.activeDefinitions, pages)
        val baseByDefinition = prepared.baseMaps.toMap()
        val candidateByName = prepared.candidateMaps.groupBy { it.first.tableName }
        val measured = snapshotChanges.associateBy { it.mapName }
        return names.map { name ->
            measured[name] ?: candidateByName[name].orEmpty().firstNotNullOfOrNull { (definition, after) ->
                val before = baseByDefinition[definition] ?: return@firstNotNullOfOrNull null
                measureMapChange(definition, before, after)
            } ?: MapChangeSummary(name, "", 0, 0, 0.0, 0.0, axesChanged = false)
        }
    }

    private fun measureMapChange(definition: TableDefinition, before: Map3d, after: Map3d): MapChangeSummary? {
        var count = 0
        var total = 0
        var sum = 0.0
        var maxDelta = 0.0
        for ((beforeRow, afterRow) in before.zAxis.zip(after.zAxis)) {
            for ((a, b) in beforeRow.zip(afterRow)) {
                if (!a.isFinite() || !b.isFinite()) continue
                total++
                val delta = b - a
                if (delta != 0.0) {
                    count++
                    sum += delta
                    if (abs(delta) > abs(maxDelta)) maxDelta = delta
                }
            }
        }
        val axesChanged = !before.xAxis.contentEquals(after.xAxis) || !before.yAxis.contentEquals(after.yAxis)
        if (count == 0 && !axesChanged) return null
        return MapChangeSummary(
            definition.tableName, definition.zAxis.unit, count, total, maxDelta,
            if (count == 0) 0.0 else sum / count, axesChanged
        )
    }

    private fun conditionsFor(plant: EnginePlantModel, request: SimulationRunRequest): SimulationConditions {
        val defaults = ClosedLoopEngineSimulator.defaultConditionsFor(plant)
        return defaults.copy(
            startRpm = request.startRpmOverride ?: defaults.startRpm,
            endRpm = request.endRpmOverride ?: defaults.endRpm,
            ethanolPctOverride = request.ethanolPctOverride,
            baroMbar = request.baroOverrideMbar ?: defaults.baroMbar,
            iatC = request.iatOverrideC ?: defaults.iatC,
            gear = if (request.gear in 1..7) request.gear else defaults.gear,
            hardwareInjectorFlowRatio = request.injectorFlowRatio,
            targetLoadOverridePct = request.targetLoadOverridePct
        )
    }

    /** The simulated ECU of [maps] on [request]'s car, for a question about one point with no pull to run. */
    fun calibrationOf(
        request: SimulationRunRequest,
        choice: SimulationBinChoice,
        maps: List<Pair<TableDefinition, Map3d>>
    ): EcuCalibrationSnapshot = snapshotOf(request, choice, maps, choice.label, request.ds1MapSwitchLabel)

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
        val widebandLogs: List<LogKey>,
        val bins: List<Triple<String, Long, Boolean>>,
        val definitions: List<TableDefinition>,
        val selectedMaps: Map<String, MapAssignment>,
        /** What else a snapshot of a BIN takes from the request. */
        val settings: List<Any?>
    )

    /** One check at a time: a change of the conditions asks for the same one again while the last is still running. */
    private val checking = Any()

    @Volatile
    private var lastReport: Pair<AccuracyKey, ReplayReport>? = null

    override fun heldOutAccuracy(request: SimulationRunRequest): HeldOutAccuracy? = replayReport(request).closedLoop

    override fun replayReport(request: SimulationRunRequest): ReplayReport = synchronized(checking) {
        if (!request.useCarHistory || request.activeDefinitions.isEmpty()) return@synchronized ReplayReport(null)
        val base = request.baseRevisionNumber
        val logs = withoutRepeats(request.sameEcuLogsByRevision)
        val revisions = logs.filterValues { it.isNotEmpty() }.keys.filter { base == null || it <= base }.sortedDescending()
        val widebandLogs = historyWidebandLogs(request).distinctBy { it.file.absolutePath }
        val runs = pullsOf(
            revisions, request.copy(sameEcuLogsByRevision = logs), HELD_OUT_REVISIONS + TurboDynamics.MAX_REVISIONS,
            widebandLogs.mapNotNull(::widebandIn)
        )
        val bins = runs.take(HELD_OUT_REVISIONS + 1).mapNotNull { request.revisionBins[it.revision] }.filter { it.file.isFile }
        val key = AccuracyKey(
            runs.map { run -> run.revision to logs.getValue(run.revision).map { keyOf(it, request.platform, request.camAngleColumn) } },
            widebandLogs.map { keyOf(it, request.platform, request.camAngleColumn) },
            bins.map { Triple(it.file.absolutePath, it.file.lastModified(), it.hack5120) },
            request.activeDefinitions, request.selectedMaps,
            listOf(
                request.platform, request.openCarProfileName, request.allProfiles, request.primaryDisplacementLiters, request.primaryNumCylinders,
                request.hasOpenCar, request.ds1MapSwitchLabel, request.dynoProfile
            )
        )
        lastReport?.let { (of, report) -> if (of == key) return@synchronized report }
        val calibrations = runs.take(HELD_OUT_REVISIONS + 1).parallelStream().map { run ->
            run.revision to request.revisionBins[run.revision]?.takeIf { it.file.isFile }?.let { bin ->
                val maps = FileInputStream(bin.file).use { BinParser.parseToList(it, request.activeDefinitions) }
                snapshotOf(request, bin, maps, "", detectDs1MapSwitchLabel(run.pulls.map { it.samples }, request.ds1MapSwitchLabel))
            }
        }.toList().toMap()
        val pulls = PlantBacktestValidator.heldOut(runs, HELD_OUT_REVISIONS, request.dynoProfile) { calibrations[it] }
        ReplayReport.of(pulls, PlantBacktestValidator.accuracyOf(pulls)).also { lastReport = key to it }
    }

    /**
     * [logs] with a drive filed twice kept only under its oldest revision, so that no revision is predicted from its own
     * pulls. Told by the log's digest; a reference without one is kept.
     */
    private fun withoutRepeats(logs: Map<Int, List<SimulationLogRef>>): Map<Int, List<SimulationLogRef>> {
        val seen = mutableSetOf<String>()
        return logs.keys.sorted().associateWith { revision ->
            logs.getValue(revision).filter { it.sha256.length != SHA256_LENGTH || seen.add(it.sha256) }
        }
    }

    private fun historyWidebandLogs(request: SimulationRunRequest): List<SimulationLogRef> =
        if (request.useCarHistory) request.sameEcuLogsByRevision.values.flatten().filter { it.kind == LogKind.WIDEBAND_CSV }
        else emptyList()

    private fun SimulationLogRef.isWideband() = (kind ?: LogDetector.inspect(file).kind) == LogKind.WIDEBAND_CSV

    /** The pulls of the car's other revisions, nearest to the base revision first: older ones before newer ones. */
    private fun pullsOfOtherRevisions(request: SimulationRunRequest): List<RevisionPulls> {
        val base = request.baseRevisionNumber
        val read = request.effectiveLogs.map { it.revision }
        val (older, newer) = request.sameEcuLogsByRevision.filterValues { it.isNotEmpty() }.keys
            .filter { it != base && it !in read }.partition { base == null || it < base }
        return pullsOf(older.sortedDescending() + newer.sorted(), request, TurboDynamics.MAX_REVISIONS - 1)
    }

    /** The first [count] of [revisions] that hold a pull. */
    private fun pullsOf(
        revisions: List<Int>, request: SimulationRunRequest, count: Int,
        widebands: List<WidebandLog> = emptyList()
    ): List<RevisionPulls> {
        val found = mutableListOf<RevisionPulls>()
        for (some in revisions.chunked(count)) {
            found += some.parallelStream()
                .map { revision ->
                    val pulls = request.sameEcuLogsByRevision[revision].orEmpty().filter { it.kind != LogKind.WIDEBAND_CSV }
                        .flatMap { pullsIn(it, request.platform, request.camAngleColumn, widebands) }
                    RevisionPulls(revision, pulls)
                }
                .toList().filter { it.pulls.isNotEmpty() }
            if (found.size >= count) break
        }
        return found.take(count)
    }

    private fun keyOf(log: SimulationLogRef, platform: EcuPlatform, camAngleColumn: String) =
        LogKey(log.file.absolutePath, log.file.lastModified(), log.file.length(), platform, log.hack5120, camAngleColumn, log.sha256)

    private val widebandByLog = ConcurrentHashMap<Triple<String, Long, Long>, Optional<WidebandLog>>()

    private fun widebandIn(log: SimulationLogRef): WidebandLog? =
        widebandByLog.computeIfAbsent(Triple(log.file.absolutePath, log.file.lastModified(), log.file.length())) {
            Optional.ofNullable(WidebandLog.read(log.file))
        }.orElse(null)

    private val pedalSamplesByLog = ConcurrentHashMap<Triple<String, Long, Long>, List<PedalSample>>()

    private fun pedalSamplesIn(log: SimulationLogRef): List<PedalSample> =
        pedalSamplesByLog.computeIfAbsent(Triple(log.file.absolutePath, log.file.lastModified(), log.file.length())) {
            PedalSensorLogReader.read(log.file)
        }

    private fun pedalScalingFor(request: SimulationRunRequest): PedalSensorScaling? {
        val logs = (
            request.effectiveLogs +
                if (request.useCarHistory) request.sameEcuLogsByRevision.values.flatten() else emptyList()
            ).filterNot { it.isWideband() }.distinctBy { it.file.absolutePath }
        if (logs.isEmpty()) return null
        return PedalSensorScaling.fit(logs.map(::pedalSamplesIn))
    }

    private data class LogKey(
        val path: String, val modified: Long, val length: Long, val platform: EcuPlatform, val hack5120: Boolean, val camAngleColumn: String,
        val sha256: String
    )

    /** Most of a car's logs hold no pull, and there can be hundreds between two revisions that do. */
    private val logsWithoutPulls: MutableSet<LogKey> = ConcurrentHashMap.newKeySet()

    /** A car's logs are megabytes each and the same ones are read on every run, so their pulls are kept. */
    private val pullsByLog = object : LinkedHashMap<PullKey, List<LoggedWotPull>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<PullKey, List<LoggedWotPull>>) = size > 300
    }

    private data class PullKey(val log: LogKey, val widebands: List<WidebandLog>)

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

    private fun pullsIn(
        log: SimulationLogRef, platform: EcuPlatform, camAngleColumn: String, widebands: List<WidebandLog>
    ): List<LoggedWotPull> {
        val logKey = keyOf(log, platform, camAngleColumn)
        if (logKey in logsWithoutPulls) return emptyList()
        val key = PullKey(logKey, widebands)
        synchronized(pullsByLog) { pullsByLog[key] }?.let { return it }
        val pulls = PlantLogLoader.segmentWotPulls(
            PlantLogLoader.loadFiles(
                listOf(log.file), platform, hack5120Fallback = log.hack5120, widebands = widebands, camAngleColumn = camAngleColumn
            )
        )
        if (pulls.isEmpty()) logsWithoutPulls += logKey else synchronized(pullsByLog) { pullsByLog[key] = pulls }
        return pulls
    }

    private fun sameFile(a: File, b: File): Boolean =
        runCatching { a.canonicalFile == b.canonicalFile }.getOrDefault(a.absolutePath == b.absolutePath)

    private companion object {
        /** How many revisions the simulator is checked against. */
        const val HELD_OUT_REVISIONS = 6
        const val UNLOGGED_DS1_LABEL = "Gasoline 0"
        const val SHA256_LENGTH = 64
    }
}
