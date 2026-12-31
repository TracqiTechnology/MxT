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
import data.contract.Me7LogFileContract
import data.logs.LogKind
import data.logs.LogVerdicts
import data.logs.RevisionLogStore
import data.logs.automaticLogExclusions
import data.logs.readPlatformWarnings
import domain.port.CalibrationMapSlot
import data.model.EcuPlatform
import data.project.Car
import data.writer.XdfPatchWriter
import domain.model.logplotter.PlotterUnits
import domain.model.logplotter.VirtualDynoCalculator
import domain.model.optimizer.OptimizerCalculator
import domain.model.simulator.PidSimulator
import domain.model.simulator.coverage.CoverageSource
import domain.model.simulator.coverage.SimulatedFigure
import domain.model.simulator.coverage.SimulatorCoverage
import domain.model.simulator.plant.MapChangeSummary
import domain.model.simulator.plant.PullSimulationResult
import domain.port.SimulationBinChoice
import domain.port.SimulationLogRef
import domain.port.SimulationRunRequest
import domain.port.defaultSimulationLogs
import ecu.api.EcuLogAdapter.LogConsumer
import ecu.api.EcuPhysicsModel
import ecu.registry.EcuModules
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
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

    private const val DEFAULT_DS1_LABEL = "Gasoline 0"

    fun simulate(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        val mode = args.str("mode")?.lowercase(Locale.ROOT) ?: "plant"
        return when (mode) {
            "plant", "closed_loop" -> {
                require(engine.tableDefs.isNotEmpty() && engine.activeBinFile != null) {
                    "Load an ECU BIN + definition before running the 50 Hz plant simulator."
                }
                engine.rereadCar()
                val cmp = engine.simulationGateway.runComparison(plantRequest(engine, args))
                val reasons = engine.withheldMaps.associate { it.name to it.reason }
                val baseCoverage = cmp.baseCoverage.withReasons(reasons)
                val candidateCoverage = cmp.candidateCoverage.withReasons(reasons)
                okObj {
                    put("mode", "closed_loop_plant_50hz")
                    put("platform", engine.platform.name)
                    put("calibrated_from_samples", cmp.plant.summary.totalSamples)
                    put("calibrated_wot_pulls", cmp.plant.summary.wotPullCount)
                    put("base", simMetricsJson(cmp.baseResult))
                    put("candidate", simMetricsJson(cmp.candidateResult))
                    putJsonObject("delta") {
                        put("peak_hp_delta", num(cmp.candidateResult.metrics.peakPowerHp - cmp.baseResult.metrics.peakPowerHp, 1))
                        put("peak_tq_nm_delta", num(cmp.candidateResult.metrics.peakTorqueNm - cmp.baseResult.metrics.peakTorqueNm, 1))
                        put("peak_boost_psi_delta", num(cmp.candidateResult.metrics.peakBoostPsi - cmp.baseResult.metrics.peakBoostPsi, 2))
                        put("pull_time_delta_sec", num(cmp.candidateResult.metrics.pullTimeSec - cmp.baseResult.metrics.pullTimeSec, 3))
                        put("mean_boost_err_delta_mbar", num(cmp.candidateResult.metrics.meanAbsBoostErrorMbar - cmp.baseResult.metrics.meanAbsBoostErrorMbar, 1))
                        put("high_knock_steps_delta", cmp.candidateResult.metrics.highKnockRiskSteps - cmp.baseResult.metrics.highKnockRiskSteps)
                        put("worst_lean_lambda_error_delta", num(cmp.candidateResult.metrics.worstLeanLambdaError - cmp.baseResult.metrics.worstLeanLambdaError, 3))
                    }
                    put("highlights", JsonArray(cmp.highlights.map { JsonPrimitive(it) }))
                    put("calibration_warnings", JsonArray(cmp.plant.summary.warnings.map { JsonPrimitive(it) }))
                    put("calibration_notes", JsonArray(cmp.plant.summary.notes.map { JsonPrimitive(it) }))
                    put("changed_maps_count", cmp.mapChanges.size)
                    put("map_changes", JsonArray(cmp.mapChanges.map { mapChangeJson(it) }))
                    putJsonObject("coverage") {
                        put("base", coverageJson(baseCoverage))
                        put("candidate", coverageJson(candidateCoverage))
                    }
                    put("defaulted_figures", figuresJson((baseCoverage + candidateCoverage.entries).defaultedFigures()))
                    put(
                        "expected_knock_held_as_logged",
                        JsonArray(cmp.candidateResult.knockHeldAsLogged.sortedBy { it.ordinal }.map { JsonPrimitive(it.name.lowercase(Locale.ROOT)) })
                    )
                }
            }

            "static", "chain" -> {
                val rpm = args.reqDbl("rpm")
                val load = args.reqDbl("load")
                val baro = args.dbl("baro_mbar") ?: 1013.0
                val iat = args.dbl("iat_c") ?: 25.0
                val gear = args.int("gear") ?: 3
                engine.rereadCar()
                val ecuModule = engine.ecuModule
                val bin = engine.activeBinFile
                val snap = engine.simulationGateway.calibrationOf(
                    carRequest(engine).copy(ds1MapSwitchLabel = args.str("map_switch") ?: DEFAULT_DS1_LABEL),
                    SimulationBinChoice("active", bin?.name ?: "Active BIN", bin ?: File(""), engine.hack5120),
                    engine.mapList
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
                val kfldrlPair = engine.resolveMap(CalibrationMapSlot.KFLDRL, fallbackSymbols = arrayOf("KFLDRL"))
                val kfldimxPair = engine.resolveMap(CalibrationMapSlot.KFLDIMX, fallbackSymbols = arrayOf("KFLDIMX"))
                ecuModule.workflow.ldrpidWriteBlockedReason(kfldrlPair?.first, kfldimxPair?.first)
                    ?.let { throw IllegalStateException(it) }
                val norm = ecuModule.mapCatalog.normalizeOptimizerMaps(
                    mapList = engine.mapList,
                    kfldimxPair = kfldimxPair,
                    kfurlPair = null,
                    kfldrq0Pair = engine.resolveMap(CalibrationMapSlot.KFLDRQ0, fallbackSymbols = arrayOf("KFLDRQ0")),
                    kfldrq1Pair = engine.resolveMap(CalibrationMapSlot.KFLDRQ1, fallbackSymbols = arrayOf("KFLDRQ1")),
                    kfldrq2Pair = engine.resolveMap(CalibrationMapSlot.KFLDRQ2, fallbackSymbols = arrayOf("KFLDRQ2")),
                    hack5120 = engine.hack5120,
                    preferExplicitPairs = engine.activeCar() != null,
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
                val name = args.reqStr("map_name")
                val (def, map) = engine.findMap(name) ?: throw engine.mapNotFound(name)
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
                engine.rereadCar()
                val pulls = engine.loadedLogTables.flatMap { t ->
                    VirtualDynoCalculator.segmentAndAnalyzePulls(t, engine.dynoProfile, engine.pullFilter, engine.etRanges)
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

    /** What the Simulate page takes from the open car and BIN, before the BINs, logs and conditions of one run. */
    private fun carRequest(engine: MxTAgentEngine): SimulationRunRequest {
        val car = engine.activeCar()
        val profile = car?.profileFrom(MxTAgentEngine.bundledProfiles, engine.store.loadUserProfiles())
        val camHeader = Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER
        return SimulationRunRequest(
            platform = engine.platform,
            hack5120 = engine.hack5120,
            hasOpenCar = car != null,
            openCarProfileName = profile?.name,
            allProfiles = listOfNotNull(profile),
            // An open car's profile decides both, and a bare BIN takes the platform's.
            primaryDisplacementLiters = 0.0,
            primaryNumCylinders = 0,
            activeBinFile = engine.activeBinFile,
            // None, so that every BIN is read from disk: one written outside this session is not read again here.
            activeTables = emptyList(),
            activeDefinitions = engine.tableDefs,
            baseChoice = null,
            candidateChoice = null,
            baseRevisionNumber = null,
            effectiveLogs = emptyList(),
            useCarHistory = false,
            sameEcuLogsByRevision = emptyMap(),
            baroOverrideMbar = null,
            iatOverrideC = null,
            injectorFlowRatio = 1.0,
            targetLoadOverridePct = null,
            gear = 0,
            ds1MapSwitchLabel = DEFAULT_DS1_LABEL,
            selectedMaps = engine.mapAssignments(),
            feedForward = car?.setup?.feedForward == true,
            dynoProfile = engine.dynoProfile,
            // As the page reads it: from the car's own log headers.
            camAngleColumn = engine.effectiveSettings(car)?.logHeaders?.get(camHeader.name) ?: camHeader.defaultHeader
        )
    }

    private fun plantRequest(engine: MxTAgentEngine, args: JsonObject): SimulationRunRequest {
        val car = engine.activeCar()
        val opened = engine.writableDraftBin() ?: engine.activeBinFile!!
        val candidate = args.str("candidate_bin")?.let { File(it) } ?: opened
        val base = args.str("base_bin")?.let { File(it) } ?: defaultBaseBin(engine, car, opened)
        for (bin in listOf(base, candidate)) require(bin.isFile) { "BIN not found: ${bin.path}" }
        val baseRevision = car?.let { engine.store.revisionOpenAs(it, base)?.number }
        val mapSwitch = args.str("map_switch")?.takeIf { it.isNotBlank() }
        return carRequest(engine).withLogs(engine, car, baseRevision).copy(
            baseChoice = SimulationBinChoice("base", base.name, base, engine.hack5120Of(base)),
            candidateChoice = SimulationBinChoice("candidate", candidate.name, candidate, engine.hack5120Of(candidate)),
            baseRevisionNumber = baseRevision,
            baroOverrideMbar = args.dbl("baro_mbar"),
            iatOverrideC = args.dbl("iat_c"),
            injectorFlowRatio = args.dbl("injector_flow_ratio") ?: 1.0,
            targetLoadOverridePct = args.dbl("target_load_pct"),
            gear = args.int("gear") ?: 0,
            startRpmOverride = args.dbl("start_rpm"),
            endRpmOverride = args.dbl("end_rpm"),
            ethanolPctOverride = args.dbl("ethanol_pct"),
            // A slot that is not named comes from the logs.
            ds1MapSwitchLabel = mapSwitch ?: DEFAULT_DS1_LABEL,
            ds1SwitchAutoDetect = mapSwitch == null
        )
    }

    /** The base BIN the page starts on: the open draft's parent, else the revision on the car, else the oldest. */
    private fun defaultBaseBin(engine: MxTAgentEngine, car: Car?, opened: File): File {
        if (car == null) return engine.baseBinFile ?: engine.activeBinFile!!
        fun bin(number: Int) = engine.store.revisionBin(car.id, number).takeIf { it.isFile }
        engine.activeDraft?.let { return bin(it.parent) ?: opened }
        return car.revisions.firstOrNull { it.onTheCar }?.let { bin(it.number) }?.takeUnless { it.canonicalFile == opened.canonicalFile }
            ?: car.revisions.sortedBy { it.number }.firstNotNullOfOrNull { bin(it.number) }
            ?: engine.baseBinFile
            ?: opened
    }

    /**
     * The logs of a run: the ECU logs the session was told to load, else the car's, picked as the page picks them. A
     * wideband log loaded beside the car's own is read with them.
     */
    private fun SimulationRunRequest.withLogs(engine: MxTAgentEngine, car: Car?, baseRevision: Int?): SimulationRunRequest {
        fun ref(file: File, revision: Int, kind: LogKind?) =
            SimulationLogRef(file.path, "", revision, file, engine.hack5120Of(file), kind)
        fun widebands(revision: Int) = engine.loadedAfrFiles.map { ref(it, revision, LogKind.WIDEBAND_CSV) }
        if (car == null || engine.logsPicked) {
            fun revisionOf(file: File) = car?.let { engine.store.revisionHolding(it, file)?.number } ?: engine.activeRevisionNumber ?: 0
            val logs = engine.loadedLogFiles.map { ref(it, revisionOf(it), null) } + widebands(engine.activeRevisionNumber ?: 0)
            return copy(effectiveLogs = logs.distinctBy { it.file.canonicalPath })
        }

        val kinds = EcuModules.forPlatform(car.family).logs.supportedLogKinds(LogConsumer.SIMULATOR)
        val sameEcu = engine.logStore.listCar(car).mapValues { (_, logs) ->
            logs.filter { it.facts.kind in kinds && !LogVerdicts.otherEcu(car, it.facts) }
        }
        val byRevision = sameEcu.mapValues { (_, logs) ->
            logs.map { SimulationLogRef(it.id, it.sha256, it.revision, it.file, engine.hack5120Of(it.file), it.facts.kind) }
        }
        val openRevision = engine.activeRevisionNumber ?: car.resolvedActiveRevision()?.number
        val effective = defaultSimulationLogs(byRevision, baseRevision) {
            val open = byRevision[openRevision].orEmpty()
            if (openRevision == null || open.isEmpty() || car.family != EcuPlatform.ME7) {
                open
            } else {
                // Simulate's picker is scoped to this revision, so there are no date, settling or correction exclusions.
                val warnings = engine.simulationLogAnalyzer.readPlatformWarnings(
                    car = car,
                    logsByRevision = mapOf(openRevision to sameEcu.getValue(openRevision)),
                    revision5120 = mapOf(openRevision to open.first().hack5120),
                    headerConfig = engine.currentLogHeaderConfig(),
                )
                val excluded = automaticLogExclusions(warnings)
                open.filterNot { it.id in excluded }
            }
        }
        val unfiled = RevisionLogStore.UNASSIGNED_REVISION
        return copy(
            effectiveLogs = effective,
            useCarHistory = true,
            sameEcuLogsByRevision = byRevision + (unfiled to byRevision[unfiled].orEmpty() + widebands(unfiled))
        )
    }

    private fun mapChangeJson(change: MapChangeSummary): JsonObject = buildJsonObject {
        put("map", change.mapName)
        // A settings block, or a map with nothing to measure, is only named, as on the page.
        if (change.totalCells == 0) return@buildJsonObject
        put("unit", change.unit)
        put("changed_cells", change.cellsChanged)
        put("total_cells", change.totalCells)
        put("axis_changed", change.axesChanged)
        put("max_signed_delta", num(change.maxSignedDelta, 4))
        put("mean_signed_delta", num(change.meanSignedDelta, 4))
    }

    private fun figuresJson(figures: Set<SimulatedFigure>): JsonArray = JsonArray(figures.sorted().map { JsonPrimitive(it.name) })

    /** Where one BIN's simulated ECU got its maps: from the BIN, from a default, or nowhere. */
    private fun coverageJson(coverage: SimulatorCoverage): JsonObject {
        fun entries(fields: (CoverageSource) -> (JsonObjectBuilder.() -> Unit)?) = JsonArray(
            coverage.entries.mapNotNull { entry ->
                val source = fields(entry.source) ?: return@mapNotNull null
                buildJsonObject {
                    put("name", entry.name)
                    source()
                    put("figures", figuresJson(entry.figures))
                }
            }
        )
        return buildJsonObject {
            put("from_bin_count", coverage.read)
            put("defaulted_count", coverage.defaulted)
            put("not_modelled_count", coverage.notModelled)
            put("defaulted_figures", figuresJson(coverage.defaultedFigures()))
            put("from_bin", entries { source ->
                (source as? CoverageSource.FromBin)?.let { read ->
                    {
                        put("definition_name", read.definitionName)
                        read.address?.let { put("address_hex", "0x${it.toString(16)}") }
                        read.note?.let { put("note", it) }
                    }
                }
            })
            put("defaulted", entries { source ->
                (source as? CoverageSource.Defaulted)?.let { defaulted ->
                    {
                        put("default_value", defaulted.value)
                        defaulted.reason?.let { put("reason", it) }
                    }
                }
            })
            put("not_modelled", entries { source ->
                (source as? CoverageSource.NotModelled)?.let { left -> { left.note?.let { put("note", it) } } }
            })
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
        if (r.steps.isNotEmpty()) {
            put("predicted_lambda_at_peak_hp", num(r.steps.maxBy { it.powerHp }.predictedLambda, 3))
            put("min_predicted_lambda", num(r.steps.minOf { it.predictedLambda }, 3))
            put("mean_predicted_lambda", num(r.steps.map { it.predictedLambda }.average(), 3))
            put("mean_target_lambda", num(r.steps.map { it.targetLambda }.average(), 3))
        }
    }

    private fun fmtCsv(v: Double): String =
        if (!v.isFinite()) "" else String.format(Locale.ROOT, "%.4f", v).trimEnd('0').trimEnd('.')
}
