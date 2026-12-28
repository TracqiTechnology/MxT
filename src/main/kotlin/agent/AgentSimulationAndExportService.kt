package agent

import agent.AgentJson.bool
import agent.AgentJson.dbl
import agent.AgentJson.errorObj
import agent.AgentJson.int
import agent.AgentJson.num
import agent.AgentJson.okObj
import agent.AgentJson.reqDbl
import agent.AgentJson.reqStr
import agent.AgentJson.str
import data.writer.XdfPatchWriter
import domain.model.logplotter.PlotterUnits
import domain.model.logplotter.VirtualDynoCalculator
import domain.model.optimizer.OptimizerCalculator
import domain.model.simulator.PidSimulator
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EnginePlantCalibrator
import domain.model.simulator.plant.PlantLogLoader
import domain.model.simulator.plant.PullSimulationResult
import domain.model.simulator.plant.SimulationConditions
import domain.model.simulator.plant.WidebandLog
import ecu.api.EcuPhysicsModel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.util.Locale

/**
 * Closed-loop 50 Hz plant simulation, static 4-link chain simulation, PID step transient
 * simulation, and CSV/XDF-patch export (`mxt_simulate`, `mxt_export`) for [MxTAgentEngine].
 */
internal object AgentSimulationAndExportService {

    fun simulate(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        val mode = args.str("mode")?.lowercase(Locale.ROOT) ?: "plant"
        return when (mode) {
            "plant", "closed_loop" -> {
                require(engine.tableDefs.isNotEmpty() && engine.activeBinFile != null) {
                    "Load an ECU BIN + definition before running the 50 Hz plant simulator."
                }
                val baseBin = args.str("base_bin")?.let { File(it) } ?: engine.baseBinFile ?: engine.activeBinFile!!
                val candBin = args.str("candidate_bin")?.let { File(it) } ?: engine.writableDraftBin() ?: engine.activeBinFile!!
                val selectedMaps = engine.activeCar()?.setup?.maps.orEmpty()
                val mapSwitch = args.str("map_switch") ?: "Gasoline 0"
                val baseSnap = EcuCalibrationSnapshot.fromBin(
                    baseBin, engine.tableDefs, engine.platform,
                    label = baseBin.name, ds1MapSwitchLabel = mapSwitch, hack5120 = engine.hack5120Of(baseBin), selectedMaps = selectedMaps
                )
                val candSnap = EcuCalibrationSnapshot.fromBin(
                    candBin, engine.tableDefs, engine.platform,
                    label = candBin.name, ds1MapSwitchLabel = mapSwitch, hack5120 = engine.hack5120Of(candBin), selectedMaps = selectedMaps
                )

                val samples = if (engine.loadedLogFiles.isNotEmpty()) {
                    val widebands = engine.loadedAfrFiles.mapNotNull(WidebandLog::read)
                    engine.loadedLogFiles.flatMap {
                        PlantLogLoader.loadFiles(listOf(it), engine.platform, hack5120Fallback = engine.hack5120Of(it), widebands = widebands)
                    }
                } else emptyList()

                val activeDynoProfile = engine.currentDynoProfile(reloadStore = true)
                val plantCacheKey = buildString {
                    append(baseBin.canonicalPath).append('|').append(baseBin.lastModified()).append('|').append(baseBin.length())
                    append('|').append(engine.platform.name).append('|').append(engine.hack5120Of(baseBin)).append('|').append(mapSwitch)
                    append('|').append(activeDynoProfile.hashCode())
                    for (lf in engine.loadedLogFiles + engine.loadedAfrFiles) {
                        append(';').append(lf.canonicalPath).append(':').append(lf.lastModified()).append(':').append(lf.length())
                        append(':').append(engine.hack5120Of(lf))
                    }
                }
                val plant = engine.cachedPlant?.takeIf { engine.cachedPlantKey == plantCacheKey }
                    ?: EnginePlantCalibrator.calibrate(samples, baseSnap, dynoProfile = activeDynoProfile).also {
                        engine.cachedPlant = it
                        engine.cachedPlantKey = plantCacheKey
                    }

                val defaults = ClosedLoopEngineSimulator.defaultConditionsFor(plant)
                val cond = SimulationConditions(
                    startRpm = args.dbl("start_rpm") ?: defaults.startRpm,
                    endRpm = args.dbl("end_rpm") ?: defaults.endRpm,
                    baroMbar = args.dbl("baro_mbar") ?: defaults.baroMbar,
                    iatC = args.dbl("iat_c") ?: defaults.iatC,
                    gear = args.int("gear") ?: defaults.gear,
                    hardwareInjectorFlowRatio = args.dbl("injector_flow_ratio") ?: 1.0,
                    targetLoadOverridePct = args.dbl("target_load_pct"),
                    ethanolPctOverride = args.dbl("ethanol_pct"),
                )

                val cmp = ClosedLoopEngineSimulator.compareBins(
                    plant, baseSnap, candSnap, cond,
                    feedForward = engine.activeCar()?.setup?.feedForward == true
                )
                okObj {
                    put("mode", "closed_loop_plant_50hz")
                    put("platform", engine.platform.name)
                    put("calibrated_from_samples", plant.summary.totalSamples)
                    put("calibrated_wot_pulls", plant.summary.wotPullCount)
                    put("base", simMetricsJson(cmp.baseResult))
                    put("candidate", simMetricsJson(cmp.candidateResult))
                    putJsonObject("delta") {
                        put("peak_hp_delta", num(cmp.candidateResult.metrics.peakPowerHp - cmp.baseResult.metrics.peakPowerHp, 1))
                        put("peak_tq_nm_delta", num(cmp.candidateResult.metrics.peakTorqueNm - cmp.baseResult.metrics.peakTorqueNm, 1))
                        put("peak_boost_psi_delta", num(cmp.candidateResult.metrics.peakBoostPsi - cmp.baseResult.metrics.peakBoostPsi, 2))
                        put("pull_time_delta_sec", num(cmp.candidateResult.metrics.pullTimeSec - cmp.baseResult.metrics.pullTimeSec, 3))
                        put("mean_boost_err_delta_mbar", num(cmp.candidateResult.metrics.meanAbsBoostErrorMbar - cmp.baseResult.metrics.meanAbsBoostErrorMbar, 1))
                        put("high_knock_steps_delta", cmp.candidateResult.metrics.highKnockRiskSteps - cmp.baseResult.metrics.highKnockRiskSteps)
                    }
                    put("highlights", JsonArray(cmp.highlights.map { JsonPrimitive(it) }))
                    put("calibration_warnings", JsonArray(plant.summary.warnings.map { JsonPrimitive(it) }))
                    put("calibration_notes", JsonArray(plant.summary.notes.map { JsonPrimitive(it) }))
                    put("changed_maps_count", cmp.mapChanges.size)
                }
            }

            "static", "chain" -> {
                val rpm = args.reqDbl("rpm")
                val load = args.reqDbl("load")
                val baro = args.dbl("baro_mbar") ?: 1013.0
                val iat = args.dbl("iat_c") ?: 25.0
                val gear = args.int("gear") ?: 3
                val mapSwitch = args.str("map_switch") ?: "Gasoline 0"
                val ecuModule = engine.ecuModule
                val selectedMaps = engine.activeCar()?.setup?.maps.orEmpty()
                val snap = EcuCalibrationSnapshot.fromMapList(
                    mapList = engine.mapList,
                    platform = engine.platform,
                    label = engine.activeBinFile?.name ?: "Active BIN",
                    binFile = engine.activeBinFile,
                    ds1MapSwitchLabel = mapSwitch,
                    hack5120 = engine.hack5120,
                    selectedMaps = selectedMaps
                )
                val cal = snap.toMe7CalibrationSet().copy(
                    ldrxn = snap.ldrxnAt(rpm) ?: 191.0
                )
                val res = ecuModule.simulator.simulateStaticPoint(
                    ecu.api.EcuSimulatorAdapter.StaticPointRequest(
                        rpm = rpm,
                        requestedLoadPct = load,
                        baroMbar = baro,
                        iatC = iat,
                        gear = gear,
                        fupsrls = args.dbl("fupsrls") ?: 0.1037,
                        pbrintsMbar = args.dbl("pbrints_mbar") ?: 0.0,
                        useNativeModel = args.bool("use_native_med17_model", default = true),
                        snapshot = snap,
                        me7Calibration = cal,
                        physics = ecuModule.physics
                    )
                )
                okObj {
                    put("mode", "static_4link_chain")
                    put("rpm", num(rpm, 0))
                    put("requested_load_pct", num(load, 1))
                    put("ldrxn_target", num(res.ldrxnTarget, 1))
                    put("torque_limited", res.torqueLimited)
                    put("pssol_mbar", num(res.simulatedPssol, 1))
                    put("plsol_mbar", num(res.simulatedPlsol, 1))
                    put("predicted_wgdc_pct", num(res.predictedWgdc, 1))
                    put("predicted_load_pct", num(res.simulatedRlFromPressure, 1))
                    put("kfpbrk_correction_factor", num(res.kfpbrkCorrectionFactor, 4))
                    put("dominant_error", res.dominantError.name)
                }
            }

            "pid" -> {
                val target = args.reqDbl("target_mbar")
                val start = args.dbl("start_mbar") ?: 1013.0
                val rpm = args.dbl("rpm") ?: 4000.0
                val duration = args.dbl("duration_sec") ?: 2.0
                val sampleIntervalMs = 20.0
                val totalSamples = (duration * 1000.0 / sampleIntervalMs).toInt().coerceAtLeast(10)
                val rampSamples = (500.0 / sampleIntervalMs).toInt().coerceAtLeast(1)
                val pullEntries = (0 until totalSamples).map { i ->
                    val progress = if (i < rampSamples) i.toDouble() / rampSamples else 1.0
                    val currentPressure = start + (target - start) * progress
                    OptimizerCalculator.WotLogEntry(
                        rpm = rpm,
                        requestedLoad = 100.0,
                        actualLoad = 100.0,
                        requestedMap = target,
                        actualMap = currentPressure,
                        barometricPressure = 1013.0,
                        wgdc = 50.0,
                        throttleAngle = 100.0,
                        intakeAirTemp = 25.0,
                    )
                }
                val ecuModule = engine.ecuModule
                val kfldrlPair = engine.findMap("KFLDRL")
                val norm = ecuModule.mapCatalog.normalizeOptimizerMaps(
                    mapList = engine.mapList,
                    kfldimxPair = engine.findMap("KFLDIMX"),
                    kfurlPair = null,
                    kfldrq0Pair = engine.findMap("KFLDRQ0"),
                    kfldrq1Pair = engine.findMap("KFLDRQ1"),
                    kfldrq2Pair = engine.findMap("KFLDRQ2"),
                    hack5120 = engine.hack5120,
                    selectedMaps = engine.activeCar()?.setup?.maps.orEmpty(),
                    kfldrlPair = kfldrlPair,
                )
                val pidRes = PidSimulator.simulate(
                    pullEntries = pullEntries,
                    kfldrq0 = norm.kfldrq0.forAnalysis,
                    kfldrq1 = norm.kfldrq1.forAnalysis,
                    kfldrq2 = norm.kfldrq2.forAnalysis,
                    kfldrl = norm.kfldrlForAnalysis ?: kfldrlPair?.second,
                    kfldimx = norm.kfldimxForAnalysis,
                    sampleIntervalMs = sampleIntervalMs,
                    platform = engine.platform,
                )
                val diag = pidRes.diagnosis
                okObj {
                    put("mode", "pid_step_transient")
                    put("rpm", num(rpm, 0))
                    put("start_mbar", num(start, 1))
                    put("target_mbar", num(target, 1))
                    put("oscillation_detected", diag.oscillationDetected)
                    put("oscillation_count", diag.oscillationCount)
                    put("windup_detected", diag.windupDetected)
                    put("windup_duration_ms", num(diag.windupDurationMs, 0))
                    put("convergence_time_ms", num(diag.convergenceTimeMs, 0))
                    put("overshoot_detected", diag.overshootDetected)
                    put("overshoot_mbar", num(diag.overshootMagnitude, 1))
                    put("avg_abs_lde_mbar", num(diag.avgAbsLde, 1))
                    put("recommendations", JsonArray(diag.recommendations.map { JsonPrimitive(it) }))
                }
            }

            else -> errorObj("Unknown simulate mode '$mode'. Use: plant, static, pid")
        }
    }

    fun export(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        val kind = args.reqStr("kind").lowercase(Locale.ROOT)
        val outFile = File(args.reqStr("output_path"))
        outFile.parentFile?.mkdirs()

        return when (kind) {
            "map_csv" -> {
                val (def, map) = engine.findMap(args.reqStr("map_name"))
                    ?: throw IllegalArgumentException("Map not found: ${args.str("map_name")}")
                val sb = StringBuilder()
                sb.append("Y\\X")
                map.xAxis.forEach { sb.append(",${fmtCsv(it)}") }
                sb.appendLine()
                for (r in map.zAxis.indices) {
                    sb.append(fmtCsv(map.yAxis.getOrNull(r) ?: r.toDouble()))
                    map.zAxis[r].forEach { sb.append(",${fmtCsv(it)}") }
                    sb.appendLine()
                }
                outFile.writeText(sb.toString(), Charsets.UTF_8)
                okObj {
                    put("kind", "map_csv")
                    put("map", def.tableName)
                    put("output_path", outFile.absolutePath)
                    put("bytes", outFile.length())
                }
            }

            "dyno_csv" -> {
                val activeDynoProfile = engine.currentDynoProfile(reloadStore = true)
                val pulls = engine.loadedLogTables.flatMap { t ->
                    VirtualDynoCalculator.segmentAndAnalyzePulls(t, activeDynoProfile, engine.pullFilter, engine.etRanges)
                }
                require(pulls.isNotEmpty()) { "No WOT pulls available to export." }
                val units = if (args.str("units")?.equals("metric", ignoreCase = true) == true) PlotterUnits.METRIC else PlotterUnits.IMPERIAL
                outFile.writeText(VirtualDynoCalculator.formatPullsSummaryCsv(pulls, units, engine.etRanges), Charsets.UTF_8)
                okObj {
                    put("kind", "dyno_csv")
                    put("pulls", pulls.size)
                    put("output_path", outFile.absolutePath)
                    put("bytes", outFile.length())
                }
            }

            "xdf_patch" -> {
                require(engine.latestDeltas.isNotEmpty()) { "No optimizer deltas computed yet; run mxt_optimize first." }
                XdfPatchWriter.write(outFile, engine.latestDeltas.values.toList(), originalXdfTitle = engine.definitionFile?.name ?: "MxT")
                okObj {
                    put("kind", "xdf_patch")
                    put("tables", engine.latestDeltas.size)
                    put("output_path", outFile.absolutePath)
                    put("bytes", outFile.length())
                }
            }

            else -> errorObj("Unknown export kind '$kind'. Use: map_csv, dyno_csv, xdf_patch")
        }
    }

    private fun simMetricsJson(r: PullSimulationResult): JsonObject = buildJsonObject {
        put("label", r.calibrationLabel)
        put("peak_hp", num(r.metrics.peakPowerHp, 1))
        put("peak_hp_rpm", num(r.metrics.peakPowerRpm, 0))
        put("peak_tq_nm", num(r.metrics.peakTorqueNm, 1))
        put("peak_tq_rpm", num(r.metrics.peakTorqueRpm, 0))
        put("peak_boost_psi", num(r.metrics.peakBoostPsi, 2))
        put("peak_boost_mbar", num(r.metrics.peakBoostMbar, 0))
        put("peak_load_pct", num(r.metrics.peakLoadPct, 1))
        put("pull_time_sec", num(r.metrics.pullTimeSec, 3))
        put("max_overshoot_mbar", num(r.metrics.maxOvershootMbar, 1))
        put("mean_abs_boost_error_mbar", num(r.metrics.meanAbsBoostErrorMbar, 1))
        r.metrics.throttleClosesRpm?.let { (from, to) ->
            put("throttle_closes_from_rpm", num(from, 0))
            put("throttle_closes_to_rpm", num(to, 0))
        }
        put("mean_stft_pct", num(r.metrics.meanStftPct, 2))
        put("worst_lean_lambda_error", num(r.metrics.worstLeanLambdaError, 4))
        put("high_knock_risk_steps", r.metrics.highKnockRiskSteps)
        put("moderate_knock_risk_steps", r.metrics.moderateKnockRiskSteps)
        put("torque_capped_steps", r.metrics.torqueCappedSteps)
        put("dominant_bottleneck", r.metrics.dominantBottleneck.name)
    }

    private fun fmtCsv(v: Double): String =
        if (!v.isFinite()) "" else String.format(Locale.ROOT, "%.4f", v).trimEnd('0').trimEnd('.')
}
