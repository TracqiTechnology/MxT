package agent

import agent.AgentJson.bool
import agent.AgentJson.dbl
import agent.AgentJson.doubleArrayJson
import agent.AgentJson.errorObj
import agent.AgentJson.int
import agent.AgentJson.intList
import agent.AgentJson.num
import agent.AgentJson.obj
import agent.AgentJson.objList
import agent.AgentJson.okObj
import agent.AgentJson.reqDbl
import agent.AgentJson.str
import agent.AgentJson.strList
import data.logs.LogChannelCheck
import data.logs.LogDetector
import data.project.Car
import data.logs.LogKind
import data.parser.me7log.Me7LogParser
import data.parser.med17log.Med17LogParser
import data.project.revLabel
import domain.model.logplotter.AggregateSetAnalyzer
import domain.model.logplotter.CanonicalSignal
import domain.model.logplotter.DerivedChannelIds
import domain.model.logplotter.DynoCorrectionStandard
import domain.model.logplotter.DynoSpeedSource
import domain.model.logplotter.EtRangeKind
import domain.model.logplotter.EtRangeSpec
import domain.model.logplotter.LogChannel
import domain.model.logplotter.MetricSummaryStats
import domain.model.logplotter.PlotterUnits
import domain.model.logplotter.UniversalLogLoader
import domain.model.logplotter.VehicleDynoProfile
import domain.model.logplotter.VirtualDynoCalculator
import domain.model.optimizer.OptimizerCalculator
import domain.model.pfi.FuelRailDiagnostics
import domain.model.simulator.MechanicalLimitDetector
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.util.Locale

/**
 * Log ingestion, mechanical/fuel-rail limit detection, Virtual Dyno, and multi-log cohort
 * comparison (`mxt_logs`, `mxt_dyno`, `mxt_aggregate_sets`) for [MxTAgentEngine].
 */
internal object AgentLogAndDynoService {
    private fun timeName(engine: MxTAgentEngine, car: Car? = engine.activeCar()): String? =
        car?.let { LogChannelCheck.timeNameFor(it, engine.effectiveSettings(it)) }


    fun logs(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        val action = args.str("action")?.lowercase(Locale.ROOT) ?: "list"
        return when (action) {
            "load" -> {
                val replace = args.bool("replace", default = true)
                val files = mutableListOf<File>()
                val afrFiles = mutableListOf<File>()

                args.str("path")?.let { p ->
                    val f = File(p)
                    when {
                        f.isDirectory -> files += AggregateSetAnalyzer.scanLogFilesInFolder(f)
                        f.isFile -> files += f
                        else -> throw IllegalArgumentException("Log path not found: $p")
                    }
                }
                args.strList("paths").forEach { p ->
                    val f = File(p)
                    when {
                        f.isDirectory -> files += AggregateSetAnalyzer.scanLogFilesInFolder(f)
                        f.isFile -> files += f
                        else -> throw IllegalArgumentException("Log path not found: $p")
                    }
                }
                args.str("afr_path")?.let { p ->
                    val f = File(p)
                    require(f.isFile) { "AFR/Zeitronix log not found: $p" }
                    afrFiles += f
                }
                args.int("revision")?.let { rev ->
                    val carId = engine.activeCarId
                        ?: throw IllegalArgumentException("No open car to load revision $rev logs from")
                    files += engine.logStore.list(carId, rev).map { it.file }
                }

                // Auto-separate Zeitronix AFR logs from ECU logs
                val ecuLogs = mutableListOf<File>()
                val timeName = timeName(engine)
                for (f in files) {
                    val facts = LogDetector.inspect(f, timeName)
                    if (facts.kind == LogKind.WIDEBAND_CSV) afrFiles += f else ecuLogs += f
                }

                if (ecuLogs.isNotEmpty() || replace) {
                    setLogFiles(engine, ecuLogs, replace = replace)
                }
                // A wideband log loaded on its own picks no ECU log. A load that leaves none picks none.
                val widebandOnly = ecuLogs.isEmpty() && afrFiles.isNotEmpty() && args.int("revision") == null
                if (ecuLogs.isNotEmpty() || (replace && !widebandOnly)) engine.logsPicked = true
                if (afrFiles.isNotEmpty()) {
                    if (replace) engine.loadedAfrFiles.clear()
                    afrFiles.forEach { f ->
                        if (engine.loadedAfrFiles.none { it.canonicalPath == f.canonicalPath }) engine.loadedAfrFiles += f
                    }
                }

                okObj {
                    put("action", "load")
                    put("ecu_logs_loaded", engine.loadedLogFiles.size)
                    put("afr_logs_loaded", engine.loadedAfrFiles.size)
                    putJsonArray("files") {
                        engine.loadedLogTables.forEach { t ->
                            addJsonObject {
                                put("label", t.label)
                                put("rows", t.rowCount)
                                put("channels", t.channels.size)
                                put("has_baro", t.canonical(CanonicalSignal.BARO_MBAR) != null)
                                put("has_ambient", t.canonical(CanonicalSignal.AMBIENT_TEMP_C) != null)
                                put("has_vss", t.canonical(CanonicalSignal.SPEED_KMH) != null)
                                put("has_knock", t.channel(DerivedChannelIds.MAX_KNOCK_DEG) != null)
                            }
                        }
                    }
                }
            }

            "list" -> okObj {
                put("ecu_logs_count", engine.loadedLogFiles.size)
                put("afr_logs_count", engine.loadedAfrFiles.size)
                putJsonArray("logs") {
                    engine.loadedLogTables.forEach { t ->
                        addJsonObject {
                            put("id", t.id)
                            put("label", t.label)
                            put("rows", t.rowCount)
                            put("channels", t.channels.size)
                        }
                    }
                }
                putJsonArray("afr_logs") { engine.loadedAfrFiles.forEach { add(it.absolutePath) } }
            }

            "channels" -> {
                val filter = args.str("filter")?.lowercase(Locale.ROOT)
                val seen = LinkedHashMap<String, LogChannel>()
                engine.loadedLogTables.forEach { t -> t.channels.forEach { ch -> seen.putIfAbsent(ch.id, ch) } }
                val matched = seen.values.filter { ch ->
                    filter == null || ch.name.lowercase(Locale.ROOT).contains(filter) ||
                        ch.alias.lowercase(Locale.ROOT).contains(filter)
                }
                okObj {
                    put("count", matched.size)
                    putJsonArray("channels") {
                        matched.take(150).forEach { ch ->
                            addJsonObject {
                                put("id", ch.id)
                                put("name", ch.name)
                                put("alias", ch.alias)
                                put("unit", ch.unit)
                                put("derived", ch.isDerived)
                            }
                        }
                    }
                }
            }

            "limits" -> analyzeMechanicalAndRailLimits(engine)

            else -> errorObj("Unknown logs action '$action'. Use: load, list, channels, limits")
        }
    }

    fun setLogFiles(engine: MxTAgentEngine, files: List<File>, replace: Boolean) {
        if (replace) engine.loadedLogFiles.clear()
        for (f in files) {
            if (f.isFile && engine.loadedLogFiles.none { it.canonicalPath == f.canonicalPath }) {
                engine.loadedLogFiles += f
            }
        }
        val timeName = timeName(engine)
        engine.loadedLogTables = engine.loadedLogFiles.mapNotNull { f ->
            runCatching { UniversalLogLoader.load(f, id = f.name, label = f.name, hack5120 = engine.hack5120Of(f), timeName = timeName) }
                .getOrNull()?.takeIf { it.rowCount > 0 }
        }
        engine.cachedMe7LogMap = null
        engine.cachedMed17LogMap = null
    }

    fun analyzeMechanicalAndRailLimits(engine: MxTAgentEngine): JsonObject {
        require(engine.loadedLogFiles.isNotEmpty()) { "No logs loaded. Call mxt_logs(action='load', ...) first." }
        return okObj {
            if (ecu.registry.EcuModules.forPlatform(engine.platform).workflow.capabilities.hasDualInjection) {
                val med17 = engine.ensureMed17LogMap(Med17LogParser.LogType.PFI_SPLIT)
                val rail = FuelRailDiagnostics.analyze(med17)
                put("platform", engine.platform.name)
                putJsonObject("fuel_rail_diagnostics") {
                    put("has_any_data", rail.hasAnyData)
                    put("hpfp_samples", rail.hpfpSampleCount)
                    put("hpfp_min_bar", num(rail.hpfpMinBar, 1))
                    put("hpfp_max_bar", num(rail.hpfpMaxBar, 1))
                    put("hpfp_droop_pct", num(rail.hpfpDroopPct, 1))
                    put("hpfp_warning", rail.hpfpWarning)
                    put("lpfp_samples", rail.lpfpSampleCount)
                    put("lpfp_min_bar", num(rail.lpfpMinBar, 2))
                    put("lpfp_max_bar", num(rail.lpfpMaxBar, 2))
                    put("lpfp_droop_pct", num(rail.lpfpDroopPct, 1))
                    put("lpfp_warning", rail.lpfpWarning)
                }
            } else {
                val me7 = engine.ensureMe7LogMap(Me7LogParser.LogType.OPTIMIZER)
                val filtered = OptimizerCalculator.filterWotEntriesWithOptionalData(me7)
                val limits = MechanicalLimitDetector.detect(
                    wotEntries = filtered.wotEntries,
                    mafValues = filtered.mafValues,
                    injectorOnTimes = filtered.injectorOnTimes,
                    rpms = filtered.wotRpms,
                    mafVoltages = filtered.mafVoltages,
                )
                put("platform", engine.platform.name)
                putJsonObject("mechanical_limits") {
                    put("maf_saturated", limits.mafMaxed)
                    put("maf_max_gs", num(limits.mafMaxValue, 1))
                    put("maf_voltage_maxed", limits.mafVoltageMaxed)
                    put("maf_max_voltage", num(limits.mafMaxVoltage, 2))
                    put("injector_maxed", limits.injectorMaxed)
                    put("injector_max_duty_pct", num(limits.injectorMaxDutyCycle, 1))
                    put("turbo_maxed", limits.turboMaxed)
                    put("turbo_max_wgdc_pct", num(limits.turboMaxWgdc, 1))
                    put("map_sensor_maxed", limits.mapSensorMaxed)
                    put("map_sensor_max_mbar", num(limits.mapSensorMaxValue, 1))
                    put("map_sensor_type", limits.mapSensorType)
                    put("data_reliability_compromised", limits.dataReliabilityCompromised)
                    putJsonArray("warnings") {
                        limits.sensorSaturationWarnings.forEach { w ->
                            addJsonObject {
                                put("sensor", w.sensorName)
                                put("recommendation", w.recommendation)
                            }
                        }
                    }
                }
            }
        }
    }

    fun dyno(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        engine.rereadCar()
        val before = engine.dynoProfile
        val profile = withDynoProfileArgs(before, args)
        applyCustomEtArgs(engine, args)
        applyPullFilterArgs(engine, args)

        val inlinePaths = args.strList("log_paths")
        val timeName = timeName(engine)
        val tables = if (inlinePaths.isNotEmpty()) {
            inlinePaths.flatMap { p ->
                val f = File(p)
                if (f.isDirectory) AggregateSetAnalyzer.scanLogFilesInFolder(f) else listOf(f)
            }.mapNotNull { f ->
                runCatching { UniversalLogLoader.load(f, f.name, f.name, hack5120 = engine.hack5120Of(f), timeName = timeName) }
                    .getOrNull()?.takeIf { it.rowCount > 0 }
            }
        } else {
            engine.loadedLogTables
        }
        val includeCurves = args.bool("include_curves", default = false)
        val units = if (args.str("units")?.equals("metric", ignoreCase = true) == true) PlotterUnits.METRIC else PlotterUnits.IMPERIAL

        // Saved only now that every argument has been read, so that a refused call changes nothing. Without a car
        // there is nothing on disk to protect, and the session keeps what was given.
        val hasCar = engine.activeCar() != null
        val keep = !hasCar || (inlinePaths.isEmpty() && args.bool("persist", default = true))
        // Naming a preset is a choice to save even when the car already reads the same.
        val kept = keep && (profile != before || presetNamed(args) != null)
        if (kept) engine.dynoProfile = profile
        require(tables.isNotEmpty()) {
            "No logs loaded for Virtual Dyno. Load logs via mxt_logs or pass log_paths." + when {
                !kept -> ""
                hasCar -> " The dyno settings were saved with the car."
                else -> " The dyno settings are kept for this session."
            }
        }

        val pulls = tables.flatMap { t ->
            VirtualDynoCalculator.segmentAndAnalyzePulls(t, profile, engine.pullFilter, engine.etRanges)
        }

        return okObj {
            put("units", units.name)
            put("correction_standard", profile.correctionStandard.name)
            put("require_logged_data_for_sae", profile.requireLoggedDataForSae)
            put("drivetrain_loss_pct", num(profile.drivetrainLossPct, 1))
            put("tire_size", profile.tireSizeSpec)
            put("tire_diameter_mm", num(profile.tireDiameterMm, 1))
            put("curb_weight_lb", num(profile.curbWeightLb, 1))
            put("drag_cd", num(profile.dragCoefficientCd, 3))
            put("final_drive_ratio", num(profile.finalDriveRatio, 3))
            put("pulls_count", pulls.size)
            putJsonArray("pulls") {
                for (p in pulls) {
                    addJsonObject {
                        put("pull_id", p.pullId)
                        put("label", p.shortLabel)
                        put("log", p.logLabel)
                        put("gear", p.gear)
                        put("quality", p.quality.name)
                        put("rpm_start", num(p.rpmStart, 0))
                        put("rpm_end", num(p.rpmEnd, 0))
                        put("duration_sec", num(p.durationSec, 2))
                        put("peak_whp", num(p.dyno.peakWhp, 1))
                        put("peak_wkw", num(p.dyno.peakWhp * VehicleDynoProfile.HP_TO_KW, 1))
                        put("peak_whp_rpm", num(p.dyno.peakWhpRpm, 0))
                        put("peak_wtq_lbft", num(p.dyno.peakWtqLbFt, 1))
                        put("peak_wtq_nm", num(p.dyno.peakWtqNm, 1))
                        put("peak_wtq_rpm", num(p.dyno.peakWtqRpm, 0))
                        put("peak_crank_hp", num(p.dyno.peakCrankHp, 1))
                        put("peak_crank_tq_lbft", num(p.dyno.peakCrankTqLbFt, 1))
                        put("peak_airflow_hp", num(p.dyno.peakAirflowHp, 1))
                        put("correction_factor", num(p.dyno.correctionFactor, 4))
                        put("sae_applied", p.dyno.correctionApplied)
                        put("sae_availability", p.dyno.saeAvailability.name)
                        put("baro_used_mbar", num(p.dyno.baroUsedMbar, 1))
                        put("temp_used_c", num(p.dyno.tempUsedC, 1))
                        put("speed_source", p.dyno.speedSourceUsed)
                        put("peak_boost_psi", num(p.metrics.peakBoostPsi, 1))
                        put("peak_boost_mbar", num(p.metrics.peakBoostMbar, 0))
                        put("max_knock_deg", num(p.metrics.maxKnockRetardDeg, 2))
                        put("mean_wot_afr", num(p.metrics.meanWotAfr, 2))
                        putJsonObject("ets_sec") {
                            for (spec in engine.etRanges) {
                                put(spec.label, num(p.metrics.customEtsSec[spec.id], 3))
                            }
                        }
                        if (includeCurves) {
                            putJsonObject("curve") {
                                put("rpm", doubleArrayJson(p.dyno.rpm, 0))
                                put("whp", doubleArrayJson(p.dyno.whp, 1))
                                put("wtq_lbft", doubleArrayJson(p.dyno.wtqLbFt, 1))
                                put("crank_hp", doubleArrayJson(p.dyno.crankHp, 1))
                                put("speed_kmh", doubleArrayJson(p.dyno.speedKmh, 1))
                            }
                        }
                    }
                }
            }
            if (pulls.size >= 2) {
                val base = pulls.first()
                putJsonArray("deltas_vs_first") {
                    pulls.drop(1).forEach { cand ->
                        VirtualDynoCalculator.comparePulls(base, cand)?.let { d ->
                            addJsonObject {
                                put("compare", cand.shortLabel)
                                put("peak_whp_delta", num(d.peakWhpDelta, 1))
                                put("avg_overlap_whp_delta", num(d.avgWhpDeltaInOverlap, 1))
                                put("peak_wtq_lbft_delta", num(d.peakWtqLbFtDelta, 1))
                                put("fats_delta_sec", num(d.fatsDeltaSec, 3))
                            }
                        }
                    }
                }
            }
        }
    }

    fun aggregateSets(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        engine.rereadCar()
        val profile = withDynoProfileArgs(engine.dynoProfile, args)
        applyCustomEtArgs(engine, args)
        applyPullFilterArgs(engine, args)

        val cohortSpecs = args.objList("cohorts")
        require(cohortSpecs.isNotEmpty()) {
            "Provide 'cohorts': list of { name, folders?: [...], files?: [...], revisions?: [...], car_id?: '...' }"
        }
        val includeBins = args.bool("include_rpm_bins", default = false)

        val results = cohortSpecs.mapIndexed { idx, spec ->
            val name = spec.str("name") ?: "Set ${'A' + idx}"
            val memberFiles = LinkedHashMap<String, Triple<File, String, String?>>()

            spec.strList("folders").forEach { dirPath ->
                val dir = File(dirPath)
                require(dir.isDirectory) { "Cohort '$name' folder not found: $dirPath" }
                AggregateSetAnalyzer.scanLogFilesInFolder(dir).forEach { f ->
                    memberFiles.putIfAbsent(f.canonicalPath, Triple(f, "${dir.name}/${f.name}", null))
                }
            }
            spec.strList("files").forEach { filePath ->
                val f = File(filePath)
                require(f.isFile) { "Cohort '$name' file not found: $filePath" }
                memberFiles.putIfAbsent(f.canonicalPath, Triple(f, f.name, null))
            }
            val revNums = spec.intList("revisions")
            val cId = spec.str("car_id") ?: engine.activeCarId
            val logCar = engine.store.cars.value.firstOrNull { it.id == cId }
            val timeName = timeName(engine, logCar)
            if (revNums.isNotEmpty() && cId != null) {
                for (r in revNums) {
                    engine.logStore.list(cId, r).forEach { stored ->
                        memberFiles.putIfAbsent(stored.file.canonicalPath, Triple(stored.file, "${revLabel(r)} · ${stored.name}", timeName))
                    }
                }
            } else if (spec.str("car_id") != null && revNums.isEmpty()) {
                if (logCar != null) {
                    engine.logStore.listCar(logCar).forEach { (r, logs) ->
                        logs.forEach { stored ->
                            memberFiles.putIfAbsent(stored.file.canonicalPath, Triple(stored.file, "${logCar.name} ${revLabel(r)} · ${stored.name}", timeName))
                        }
                    }
                }
            }

            val tables = memberFiles.values.mapNotNull { (f, lbl, memberTime) ->
                runCatching { UniversalLogLoader.load(f, f.canonicalPath, lbl, hack5120 = engine.hack5120Of(f), timeName = memberTime) }
                    .getOrNull()?.takeIf { it.rowCount > 0 }
            }

            AggregateSetAnalyzer.aggregateCohort(
                cohortId = "cohort-$idx",
                name = name,
                colorIndex = idx,
                tables = tables,
                profile = profile,
                filter = engine.pullFilter,
                etRanges = engine.etRanges,
            )
        }

        val nonEmpty = results.filter { it.pullCount > 0 }
        val deltas = if (nonEmpty.size >= 2) {
            val base = nonEmpty.first()
            nonEmpty.drop(1).map { AggregateSetAnalyzer.compareCohorts(base, it, engine.etRanges) }
        } else emptyList()

        return okObj {
            put("correction_standard", profile.correctionStandard.name)
            put("require_logged_data_for_sae", profile.requireLoggedDataForSae)
            put("drivetrain_loss_pct", num(profile.drivetrainLossPct, 1))
            putJsonArray("cohorts") {
                for (c in results) {
                    addJsonObject {
                        put("name", c.name)
                        put("logs", c.logCount)
                        put("pulls", c.pullCount)
                        put("sae_applied_pulls", c.saeAppliedCount)
                        put("sae_missing_data_pulls", c.saeSkippedMissingDataCount)
                        put("mean_cf", num(c.correctionFactor?.mean, 4))
                        put("peak_whp", statsJson(c.peakWhp))
                        put("peak_wtq_lbft", statsJson(c.peakWtqLbFt))
                        put("peak_crank_hp", statsJson(c.peakCrankHp))
                        put("peak_boost_psi", statsJson(c.peakBoostPsi))
                        put("max_knock_deg", statsJson(c.maxKnockDeg))
                        putJsonObject("ets_sec") {
                            for (spec in engine.etRanges) {
                                c.etStats[spec.id]?.let { put(spec.label, statsJson(it, decimals = 3)) }
                            }
                        }
                        if (includeBins) {
                            putJsonArray("rpm_bins") {
                                c.rpmBins.forEach { b ->
                                    addJsonObject {
                                        put("rpm", num(b.rpm, 0))
                                        put("n", b.pullCount)
                                        put("whp_mean", num(b.whpMean, 1))
                                        put("whp_std", num(b.whpStd, 1))
                                        put("wtq_lbft_mean", num(b.wtqLbFtMean, 1))
                                        put("crank_hp_mean", num(b.crankHpMean, 1))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            putJsonArray("comparisons_vs_baseline") {
                for (d in deltas) {
                    addJsonObject {
                        put("baseline", nonEmpty.first().name)
                        put("compare", d.compareName)
                        put("peak_whp_delta", num(d.peakWhpMeanDelta, 2))
                        put("peak_whp_pct_delta", num(d.peakWhpPctDelta, 2))
                        put("peak_crank_hp_delta", num(d.peakCrankHpMeanDelta, 2))
                        put("peak_wtq_lbft_delta", num(d.peakWtqLbFtMeanDelta, 2))
                        put("avg_overlap_whp_delta", num(d.avgWhpDeltaInOverlap, 2))
                        val whpP = d.whpWelchPValue
                        put("whp_welch_p_value", num(whpP, 6))
                        put("whp_statistically_significant", whpP != null && whpP < 0.05)
                        putJsonObject("et_deltas") {
                            d.etDeltas.values.forEach { ed ->
                                putJsonObject(ed.label) {
                                    put("base_mean_sec", num(ed.baseMeanSec, 3))
                                    put("compare_mean_sec", num(ed.compareMeanSec, 3))
                                    put("delta_sec", num(ed.deltaSec, 3))
                                    put("delta_pct", num(ed.deltaPct, 2))
                                    put("faster", ed.deltaSec < 0.0)
                                    put("welch_p_value", num(ed.welchPValue, 6))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun presetNamed(args: JsonObject): VehicleDynoProfile? = args.str("vehicle_preset")?.let { name ->
        VehicleDynoProfile.ALL_PRESETS.firstOrNull { it.name.contains(name, ignoreCase = true) }
    }

    /** [before] with the profile arguments of one call; throws, giving the reason, when no car has the result. */
    private fun withDynoProfileArgs(before: VehicleDynoProfile, args: JsonObject): VehicleDynoProfile {
        var p = before
        presetNamed(args)?.let { p = before.withPreset(it) }
        args.dbl("curb_weight_lb")?.let { p = p.copy(curbWeightKg = it * VehicleDynoProfile.LB_TO_KG) }
        args.dbl("curb_weight_kg")?.let { p = p.copy(curbWeightKg = it) }
        args.dbl("occupant_lb")?.let { p = p.copy(occupantCargoKg = it * VehicleDynoProfile.LB_TO_KG) }
        args.dbl("occupant_kg")?.let { p = p.copy(occupantCargoKg = it) }
        args.dbl("drag_cd")?.let { p = p.copy(dragCoefficientCd = it) }
        args.dbl("frontal_area_m2")?.let { p = p.copy(frontalAreaM2 = it) }
        args.dbl("frontal_area_ft2")?.let { p = p.copy(frontalAreaM2 = it * VehicleDynoProfile.FT2_TO_M2) }
        args.dbl("rolling_crr")?.let { p = p.copy(rollingResistanceCrr = it) }
        args.dbl("road_grade_pct")?.let { p = p.copy(roadGradePct = it) }
        args.str("tire_size")?.let { spec ->
            val mm = VehicleDynoProfile.parseTireDiameterMm(spec)
                ?: throw IllegalArgumentException("Unrecognized tire_size '$spec' (e.g. '225/45R17', '25.0 in', '635 mm')")
            p = p.copy(tireSizeSpec = spec.trim(), tireDiameterMm = mm)
        }
        args.dbl("final_drive_ratio")?.let { p = p.copy(finalDriveRatio = it) }
        args.dbl("secondary_final_drive_ratio")?.let { p = p.copy(secondaryFinalDriveRatio = it) }
        args.obj("gear_ratios")?.let { gObj ->
            val merged = p.gearRatios.toMutableMap()
            for ((k, v) in gObj) {
                val gearNum = k.removePrefix("G").removePrefix("g").toIntOrNull() ?: continue
                val ratio = v.jsonPrimitive.doubleOrNull ?: continue
                merged[gearNum] = ratio
            }
            p = p.copy(gearRatios = merged)
        }
        args.int("default_gear")?.let { p = p.copy(defaultGear = it) }
        args.dbl("drivetrain_loss_pct")?.let { p = p.copy(drivetrainLossPct = it) }
        args.int("smoothing_level")?.let { p = p.copy(smoothingLevel = it) }
        args.dbl("baro_mbar")?.let { p = p.copy(baroMbar = it) }
        args.dbl("ambient_temp_c")?.let { p = p.copy(ambientTempC = it) }
        if ("require_logged_data_for_sae" in args) {
            p = p.copy(requireLoggedDataForSae = args.bool("require_logged_data_for_sae", default = true))
        }
        args.str("correction_standard")?.let { std ->
            p = p.copy(
                correctionStandard = when (std.trim().uppercase(Locale.ROOT)) {
                    "SAE", "SAE_J1349" -> DynoCorrectionStandard.SAE_J1349
                    "STD", "STD_J607" -> DynoCorrectionStandard.STD_J607
                    "UNCORRECTED", "NONE", "OFF" -> DynoCorrectionStandard.UNCORRECTED
                    else -> throw IllegalArgumentException("Unknown correction_standard '$std' (use UNCORRECTED, SAE_J1349, STD_J607)")
                }
            )
        }
        args.str("speed_source")?.let { src ->
            p = p.copy(
                speedSource = when (src.trim().uppercase(Locale.ROOT)) {
                    "AUTO", "AUTO_GEAR_OR_VSS" -> DynoSpeedSource.AUTO_GEAR_OR_VSS
                    "RPM", "RPM_AND_GEARING" -> DynoSpeedSource.RPM_AND_GEARING
                    "VSS", "LOGGED_SPEED" -> DynoSpeedSource.LOGGED_SPEED
                    else -> p.speedSource
                }
            )
        }
        p.unusableReason()?.let { throw IllegalArgumentException(it) }
        return p
    }

    private fun applyCustomEtArgs(engine: MxTAgentEngine, args: JsonObject) {
        val custom = args.objList("et_ranges")
        if (custom.isEmpty()) return
        val next = mutableListOf<EtRangeSpec>()
        for (item in custom) {
            val kind = when ((item.str("unit") ?: item.str("kind") ?: "mph").lowercase(Locale.ROOT)) {
                "mph", "speed_mph" -> EtRangeKind.SPEED_MPH
                "kmh", "km/h", "speed_kmh" -> EtRangeKind.SPEED_KMH
                "rpm" -> EtRangeKind.RPM
                else -> EtRangeKind.SPEED_MPH
            }
            val start = item.reqDbl("start")
            val end = item.reqDbl("end")
            val lbl = item.str("label") ?: ""
            next += EtRangeSpec.create(kind, start, end, lbl)
        }
        engine.etRanges = next
    }

    private fun applyPullFilterArgs(engine: MxTAgentEngine, args: JsonObject) {
        var f = engine.pullFilter
        if ("gear_filter" in args) f = f.copy(gearFilter = args.int("gear_filter"))
        if ("good_pulls_only" in args) f = f.copy(goodPullsOnly = args.bool("good_pulls_only", default = false))
        args.dbl("min_throttle_pct")?.let { f = f.copy(minThrottlePct = it) }
        args.dbl("min_rpm_span")?.let { f = f.copy(minRpmSpan = it) }
        engine.pullFilter = f
    }

    private fun statsJson(s: MetricSummaryStats?, decimals: Int = 2): JsonElement {
        if (s == null) return JsonNull
        return buildJsonObject {
            put("n", s.count)
            put("mean", num(s.mean, decimals))
            put("median", num(s.median, decimals))
            put("std_dev", num(s.stdDev, decimals))
            put("min", num(s.min, decimals))
            put("max", num(s.max, decimals))
        }
    }
}
