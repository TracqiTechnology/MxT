package data.adapter

import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.project.revLabel
import domain.math.map.Map3d
import domain.model.simulator.plant.BinComparisonResult
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EngineLogSample
import domain.model.simulator.plant.EnginePlantCalibrator
import domain.model.simulator.plant.PlantLogLoader
import domain.port.SimulationBinChoice
import domain.port.SimulationGateway
import domain.port.SimulationLogRef
import domain.port.SimulationRunRequest
import ecu.registry.EcuModules
import java.io.File
import java.io.FileInputStream

/**
 * Production [SimulationGateway] executing closed-loop plant calibration and 50 Hz
 * Base-vs-Candidate BIN comparison via [EcuCalibrationSnapshot], [PlantLogLoader],
 * [EnginePlantCalibrator], and [ClosedLoopEngineSimulator].
 */
class PlantSimulationGateway : SimulationGateway {

    override fun runComparison(request: SimulationRunRequest): BinComparisonResult {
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
        val activeBin = request.activeBinFile

        val samplesByLog = request.effectiveLogs.map {
            PlantLogLoader.loadFiles(listOf(it.file), request.platform, hack5120Fallback = it.hack5120)
        }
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

        val effectiveDs1Label = if (
            request.ds1SwitchAutoDetect &&
            ecuModule.writeTargetPolicy.supportsMapSwitching &&
            samples.isNotEmpty() &&
            hasSwitchCal
        ) {
            detectDs1MapSwitchLabel(samplesByLog, request.ds1MapSwitchLabel)
        } else {
            request.ds1MapSwitchLabel
        }

        fun snapshotFor(
            choice: SimulationBinChoice?,
            maps: List<Pair<TableDefinition, Map3d>>,
            fallbackLabel: String
        ): EcuCalibrationSnapshot {
            val fileForSnap = choice?.file?.takeIf { it.isFile } ?: activeBin?.takeIf { it.isFile }
            return EcuCalibrationSnapshot.fromMapList(
                mapList = maps,
                platform = request.platform,
                label = choice?.label ?: fallbackLabel,
                binFile = fileForSnap,
                profile = resolvedProfile,
                displacementLiters = disp,
                cylinders = cyl,
                ds1MapSwitchLabel = effectiveDs1Label,
                hack5120 = choice?.hack5120 ?: request.hack5120,
                selectedMaps = request.selectedMaps
            )
        }

        val baseSnap = snapshotFor(request.baseChoice, baseMaps, "Base BIN")
        val candSnap = snapshotFor(request.candidateChoice, candMaps, "Active BIN")

        // If the base revision's logs ran 0% WGDC (e.g. a wastegate-spring tune with KFLDRL zeroed),
        // automatically scan prior same-ECU revisions of this car for active N75 WGDC logs so the
        // turbo boost-vs-WGDC curve is still calibrated from the car's real history.
        var supplementalTurboSamples: List<EngineLogSample> = emptyList()
        var supplementalTurboNote: String? = null
        if (request.allowSupplementalTurboScan && samples.isNotEmpty()) {
            val baseWotWgdc = samples.filter { it.isWot && it.wgdcPct.isFinite() }.map { it.wgdcPct }
            val wgMin = baseWotWgdc.minOrNull() ?: 0.0
            val wgMax = baseWotWgdc.maxOrNull() ?: 0.0
            if (baseWotWgdc.isNotEmpty() && wgMax <= 15.0 && (wgMax - wgMin) < 5.0) {
                val baseRev = request.baseRevisionNumber
                val priorRevs = request.sameEcuLogsByRevision.entries
                    .filter { (rev, list) -> rev != baseRev && list.isNotEmpty() }
                    .sortedWith(
                        compareByDescending<Map.Entry<Int, List<SimulationLogRef>>> { baseRev != null && it.key < baseRev }
                            .thenByDescending { it.key }
                    )
                val collected = mutableListOf<EngineLogSample>()
                val usedRevs = mutableListOf<Int>()
                var activeWotCount = 0
                for ((rev, logs) in priorRevs) {
                    val active = logs.filter { PlantLogLoader.hasActiveWgdc(it.file) }
                    if (active.isEmpty()) continue
                    val loaded = active.take(4).flatMap {
                        PlantLogLoader.loadFiles(listOf(it.file), request.platform, hack5120Fallback = it.hack5120)
                    }
                    val wotWithWgdc = loaded.count { it.isWot && it.wgdcPct.isFinite() && it.wgdcPct > 20.0 }
                    if (wotWithWgdc >= 12) {
                        collected += loaded
                        usedRevs += rev
                        activeWotCount += wotWithWgdc
                    }
                    if (activeWotCount >= 220 || usedRevs.size >= 4) break
                }
                if (collected.isNotEmpty()) {
                    supplementalTurboSamples = collected
                    val revText = usedRevs.joinToString(", ") { revLabel(it) }
                    val baseLabel = baseRev?.let { revLabel(it) } ?: "base"
                    supplementalTurboNote = "Turbo WGDC response calibrated from $revText ($baseLabel logs ran 0% WGDC)."
                }
            }
        }

        val plant = EnginePlantCalibrator.calibrate(
            samples = samples,
            baseCalibration = baseSnap,
            supplementalTurboSamples = supplementalTurboSamples,
            supplementalTurboSourceNote = supplementalTurboNote
        )
        val defaultCond = ClosedLoopEngineSimulator.defaultConditionsFor(plant)
        val cond = defaultCond.copy(
            baroMbar = request.baroOverrideMbar ?: defaultCond.baroMbar,
            iatC = request.iatOverrideC ?: defaultCond.iatC,
            gear = if (request.gear in 1..7) request.gear else defaultCond.gear,
            hardwareInjectorFlowRatio = request.injectorFlowRatio,
            targetLoadOverridePct = request.targetLoadOverridePct
        )

        return ClosedLoopEngineSimulator.compareBins(plant, baseSnap, candSnap, cond)
    }

    private fun sameFile(a: File, b: File): Boolean =
        runCatching { a.canonicalFile == b.canonicalFile }.getOrDefault(a.absolutePath == b.absolutePath)

    /**
     * The DS1 bank and slot most WOT samples ran (all samples when no log has WOT). The two are
     * voted on as one pair, so logs on different fuels never yield a bank and slot that no log ran.
     */
    private fun detectDs1MapSwitchLabel(samplesByLog: List<List<EngineLogSample>>, fallbackLabel: String): String {
        val fallbackBank = if (fallbackLabel.startsWith("Ethanol", ignoreCase = true)) "Ethanol" else "Gasoline"
        val fallbackSlot = fallbackLabel.substringAfterLast(' ').toIntOrNull()?.coerceIn(0, 9) ?: 0
        val overallBank = ds1BankOf(samplesByLog.flatten())

        val slotSamples = samplesByLog.flatMap { log ->
            val bank = ds1BankOf(log) ?: overallBank ?: fallbackBank
            log.filter { it.mapSwitch in 0..9 }.map { sample -> (bank to sample.mapSwitch) to sample.isWot }
        }
        val detected = slotSamples.filter { (_, isWot) -> isWot }.ifEmpty { slotSamples }
            .groupingBy { (bankAndSlot, _) -> bankAndSlot }
            .eachCount()
            .entries
            .maxWithOrNull(compareBy<Map.Entry<Pair<String, Int>, Int>> { it.value }.thenBy { it.key.second })
            ?.key

        if (detected == null && overallBank == null) return fallbackLabel
        val (bank, slot) = detected ?: ((overallBank ?: fallbackBank) to fallbackSlot)
        return "$bank $slot"
    }

    /**
     * Fuel bank of [samples] by median ethanol over every sample, as [EnginePlantCalibrator.calibrate]
     * computes it, so a log's auto-detected bank and its fuel-mismatch diagnostics never disagree.
     */
    private fun ds1BankOf(samples: List<EngineLogSample>): String? {
        val sorted = samples.map { it.ethanolPct }.filter { it.isFinite() && it in 0.0..100.0 }.sorted()
        if (sorted.isEmpty()) return null
        val mid = sorted.size / 2
        val median = if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
        return if (median >= 50.0) "Ethanol" else "Gasoline"
    }
}
