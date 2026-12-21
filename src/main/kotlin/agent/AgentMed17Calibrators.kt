package agent

import agent.AgentJson.bool
import agent.AgentJson.dbl
import agent.AgentJson.doubleArrayJson
import agent.AgentJson.errorObj
import agent.AgentJson.int
import agent.AgentJson.matrixJson
import agent.AgentJson.num
import agent.AgentJson.okObj
import agent.AgentJson.reqDbl
import agent.AgentJson.reqStr
import agent.AgentJson.str
import data.parser.med17log.Med17LogParser
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.fueltrim.FuelTrimSettings
import domain.model.injector.InjectorScalingSolver
import domain.model.injector.InjectorSpec
import domain.model.pfi.FuelRailDiagnostics
import domain.model.pfi.InjectionPressureContext
import domain.model.pfi.PfiShareCalculator
import domain.model.pfi.PressureCompensationMode
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ecu.api.MapWriteTargetPolicy
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily
import ecu.registry.EcuModules
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.Locale
import kotlin.math.abs

/**
 * Bosch MED17 / DS1 calibration calculators (`fuel_trim`, `dual_injection`, plus shared torque /
 * ignition / pressure-load calculators via [AgentSharedCalibrators]).
 */
internal object AgentMed17Calibrators {

    fun calibrateMed17(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        val calc = args.reqStr("calculator").lowercase(Locale.ROOT)
        val apply = args.bool("apply_to_draft", default = false)
        val dryRun = args.bool("dry_run", default = false)

        return when (calc) {
            "fuel_trim" -> med17FuelTrim(engine, args, apply, dryRun)
            "dual_injection", "pfi_split" -> med17DualInjection(engine, args, apply, dryRun)
            "kfmiop" -> AgentSharedCalibrators.calcKfmiop(engine, args, apply, dryRun)
            "kfmirl" -> AgentSharedCalibrators.calcKfmirl(engine, args, apply, dryRun)
            "kfzw", "kfzwop" -> AgentSharedCalibrators.calcKfzw(engine, args, calc == "kfzwop", apply, dryRun)
            "plsol" -> AgentSharedCalibrators.calcPlsol(engine, args)
            else -> errorObj(
                "Unknown MED17 calculator '$calc'. Use: fuel_trim, dual_injection, kfmiop, kfmirl, kfzw, kfzwop, plsol"
            )
        }
    }

    private fun med17FuelTrim(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val logData = engine.ensureMed17LogMap(Med17LogParser.LogType.FUEL_TRIM)
        val activeSwitch = FuelTrimAnalyzer.detectActiveMapSwitchDetailed(logData)
        val ethDetection = FuelTrimAnalyzer.detectLoggedEthanol(logData)
        val autoEthanolPct = ethDetection?.takeIf { it.maxPercent - it.minPercent <= 25.0 }?.medianPercent
        val policy = EcuModules.forPlatform(engine.platform).writeTargetPolicy
        val rkwCatalog = policy.discoverTargets(CalibrationMapFamily.RKW_TRIM, engine.mapList)
        val nativeWarning = policy.nativeWriteOverwriteWarning(CalibrationMapFamily.RKW_TRIM, engine.mapList)

        val fuelFilter = args.str("fuel_type")?.uppercase(Locale.ROOT)
        val mapSwitchArg = args.int("map_switch") ?: activeSwitch?.index
        val ethanolArg = args.dbl("ethanol_pct") ?: when (fuelFilter) {
            "ETHANOL" -> 85.0
            "GASOLINE" -> 0.0
            else -> autoEthanolPct
        }
        val selectedRkw = policy.resolveActiveTargets(
            family = CalibrationMapFamily.RKW_TRIM,
            maps = engine.mapList,
            mapSwitch = mapSwitchArg,
            ethanolPercent = ethanolArg,
        )
        val refMap = selectedRkw.firstOrNull()?.second
        val rpmBins = refMap?.yAxis?.takeIf { it.size >= 2 }?.toDoubleArray() ?: FuelTrimAnalyzer.DEFAULT_RPM_BINS
        val loadBins = refMap?.xAxis?.takeIf { it.size >= 2 }?.toDoubleArray() ?: FuelTrimAnalyzer.DEFAULT_LOAD_BINS

        val settings = FuelTrimSettings(
            trimThresholdPercent = args.dbl("trim_threshold_pct") ?: 3.0,
            minimumSamples = args.int("min_samples") ?: 3,
            outlierTolerancePercent = args.dbl("outlier_tolerance_pct") ?: 5.0,
            includeWotWideband = args.bool("include_wot_wideband", default = false),
        )
        val diag = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(logData, rpmBins, loadBins, settings)
        val res = diag.toFuelTrimResult()

        val modifiedBins = mutableListOf<JsonObject>()
        for (r in res.rpmBins.indices) {
            for (c in res.loadBins.indices) {
                val corr = res.corrections[r][c]
                if (corr.isFinite() && abs(corr) > 1e-6) {
                    modifiedBins += buildJsonObject {
                        put("rpm", num(res.rpmBins[r], 0))
                        put("load_pct", num(res.loadBins[c], 1))
                        put("avg_trim_pct", num(res.avgTrims[r][c], 2))
                        put("correction_pct", num(corr, 2))
                    }
                }
            }
        }

        var writeRes: JsonObject? = null
        if ((apply || dryRun) && selectedRkw.isNotEmpty() && modifiedBins.isNotEmpty()) {
            val maxTables = args.int("max_tables") ?: selectedRkw.size
            val writes = selectedRkw.take(maxTables).map { (def, map) ->
                def to FuelTrimBulkApply.applyCorrections(map, res.corrections, res.rpmBins, res.loadBins)
            }
            writeRes = engine.commitMultiTableBatch(writes, dryRun = dryRun)
        }

        return okObj {
            put("calculator", "med17.fuel_trim")
            put("include_wot_wideband", settings.includeWotWideband)
            put("detected_map_switch", activeSwitch?.index)
            ethDetection?.let { put("detected_ethanol_pct", num(it.medianPercent, 1)) }
            put("rkw_tables_found", rkwCatalog.nativeTables.size + rkwCatalog.totalSwitchSlots)
            put("rkw_tables_selected", selectedRkw.size)
            putJsonArray("rkw_targets") { selectedRkw.forEach { (def, _) -> add(def.tableName) } }
            nativeWarning?.let { put("native_overwrite_warning", it) }
            put("modified_bins_count", modifiedBins.size)
            put("modified_bins", JsonArray(modifiedBins.take(40)))
            put("warnings", JsonArray(res.warnings.map { JsonPrimitive(it) }))
            writeRes?.let { put("write_result", it) }
        }
    }

    private fun med17DualInjection(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val action = args.str("sub_action")?.lowercase(Locale.ROOT) ?: "reverse_pfi_split"
        return when (action) {
            "scale_injector" -> {
                val oldFlow = args.reqDbl("old_flow_cc")
                val newFlow = args.reqDbl("new_flow_cc")
                val oldBar = args.dbl("old_pressure_bar") ?: 3.0
                val newBar = args.dbl("new_pressure_bar") ?: oldBar
                val res = InjectorScalingSolver.computeKrkteScaling(
                    oldSpec = InjectorSpec(flowRateCcPerMin = oldFlow, fuelPressureBar = oldBar),
                    newSpec = InjectorSpec(flowRateCcPerMin = newFlow, fuelPressureBar = newBar),
                )
                okObj {
                    put("calculator", "med17.dual_injection.scale_injector")
                    put("scale_factor", num(res.scaleFactor, 5))
                    put("flow_ratio", num(res.flowRatio, 5))
                    put("pressure_correction", num(res.pressureCorrection, 5))
                    put("warnings", JsonArray(res.warnings.map { JsonPrimitive(it) }))
                }
            }

            "rail_health" -> {
                val logData = engine.ensureMed17LogMap(Med17LogParser.LogType.PFI_SPLIT)
                val rail = FuelRailDiagnostics.analyze(logData)
                okObj {
                    put("calculator", "med17.dual_injection.rail_health")
                    put("has_any_data", rail.hasAnyData)
                    put("hpfp_min_bar", num(rail.hpfpMinBar, 1))
                    put("hpfp_max_bar", num(rail.hpfpMaxBar, 1))
                    put("hpfp_droop_pct", num(rail.hpfpDroopPct, 1))
                    put("hpfp_warning", rail.hpfpWarning)
                    put("lpfp_min_bar", num(rail.lpfpMinBar, 2))
                    put("lpfp_max_bar", num(rail.lpfpMaxBar, 2))
                    put("lpfp_droop_pct", num(rail.lpfpDroopPct, 1))
                    put("lpfp_warning", rail.lpfpWarning)
                }
            }

            "reverse_pfi_split" -> {
                val mapSwitchArg = args.int("map_switch")
                val fuelFilter = args.str("fuel_type")?.uppercase(Locale.ROOT)
                val ethanolArg = args.dbl("ethanol_pct") ?: when (fuelFilter) {
                    "ETHANOL" -> 85.0
                    "GASOLINE" -> 0.0
                    else -> null
                }
                val explicitPortKrkte = args.dbl("krkte_pfi")
                val explicitDirectKrkte = args.dbl("krkte_gdi")
                val targetDiMs = args.dbl("target_di_ms") ?: 5.0
                val targetLambda = args.dbl("target_lambda") ?: 0.80
                val extendedLoad = args.bool("extended_load_bins", default = true)
                val pressureCtx = InjectionPressureContext(mode = PressureCompensationMode.ALREADY_COMPENSATED)
                val loadBins = if (extendedLoad) PfiShareCalculator.EXTENDED_2D_LOAD_BINS else PfiShareCalculator.DEFAULT_2D_LOAD_BINS

                val ecuModule = ecu.registry.EcuModules.forPlatform(engine.platform)
                val policyTargets = ecuModule.writeTargetPolicy.resolveActiveTargets(
                    family = MapWriteTargetPolicy.CalibrationMapFamily.PFI_SHARE_WARM,
                    maps = engine.mapList,
                    mapSwitch = mapSwitchArg,
                    ethanolPercent = ethanolArg,
                )
                val targets: List<Pair<TableDefinition, Map3d>> = policyTargets.ifEmpty {
                    listOfNotNull(
                        engine.mapList.firstOrNull { (d, m) ->
                            (d.tableDescription.contains("InjSys_facPrtnPfiGdiHomNrmWrm_GM", ignoreCase = true) ||
                                d.tableName.equals("PFI_SPLIT_WARM", ignoreCase = true) ||
                                d.tableName.equals("PFI share normal op HOM warm", ignoreCase = true)) &&
                                m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2
                        }
                    )
                }

                val snapCache = HashMap<String, EcuCalibrationSnapshot>()
                fun snapshotFor(switchLabel: String): EcuCalibrationSnapshot? {
                    if (engine.mapList.isEmpty()) return null
                    return snapCache.getOrPut(switchLabel) {
                        EcuCalibrationSnapshot.fromMapList(
                            mapList = engine.mapList,
                            platform = engine.platform,
                            label = engine.activeBinFile?.name ?: "Active BIN",
                            binFile = engine.activeBinFile,
                            ds1MapSwitchLabel = switchLabel,
                            selectedMaps = engine.activeCar()?.setup?.maps.orEmpty(),
                        )
                    }
                }
                fun krktePairForLabel(switchLabel: String): Pair<Double, Double> {
                    val snap = snapshotFor(switchLabel)
                    val port = explicitPortKrkte ?: snap?.krktePfi ?: 0.032
                    val direct = explicitDirectKrkte ?: snap?.krkteGdi ?: 0.015
                    return port to direct
                }
                fun krktePairForTarget(def: TableDefinition?): Pair<Double, Double> {
                    val weights = ecuModule.writeTargetPolicy.resolveFuelSlotWeights(
                        family = MapWriteTargetPolicy.CalibrationMapFamily.PFI_SHARE_WARM,
                        maps = engine.mapList,
                        targetDef = def,
                        mapSwitch = mapSwitchArg,
                        ethanolPercent = ethanolArg,
                    )
                    val (p1, g1) = krktePairForLabel(weights.primaryLabel)
                    val sec = weights.secondaryLabel
                    if (sec != null && (explicitPortKrkte == null || explicitDirectKrkte == null)) {
                        val (p2, g2) = krktePairForLabel(sec)
                        val w = weights.secondaryWeight
                        return (p1 + (p2 - p1) * w) to (g1 + (g2 - g1) * w)
                    }
                    return p1 to g1
                }

                // When caller passes an explicit ethanol_pct across dual-fuel DS1 targets, compute preview
                // KRKATE/matrix for that requested blend while still writing fuel-specific curves per slot.
                val previewTargetDef = if (targets.size > 1 && ethanolArg != null) null else targets.firstOrNull()?.first
                val (portKrkte, directKrkte) = krktePairForTarget(previewTargetDef)

                fun computeReverse(pKrkte: Double, dKrkte: Double) = PfiShareCalculator.reverseCalculate(
                    targetDiOnTimeMs = targetDiMs,
                    rpmBins = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
                    loadBins = loadBins,
                    portKrkte = pKrkte,
                    directKrkte = dKrkte,
                    pressureContext = pressureCtx,
                    targetLambda = targetLambda,
                )

                val rev = computeReverse(portKrkte, directKrkte)

                var writeRes: JsonObject? = null
                if ((apply || dryRun) && targets.isNotEmpty()) {
                    val writes = targets.map { (def, currentMap) ->
                        val (tPort, tDirect) = krktePairForTarget(def)
                        val tRev = if (abs(tPort - portKrkte) < 1e-9 && abs(tDirect - directKrkte) < 1e-9) {
                            rev
                        } else {
                            computeReverse(tPort, tDirect)
                        }
                        def to PfiShareCalculator.resampleForPfiSplitMap(tRev, currentMap, zOnly = true)
                    }
                    writeRes = if (writes.size == 1) {
                        engine.commitOrPreviewBatch(writes.first(), targets.first().second, dryRun = dryRun)
                    } else {
                        engine.commitMultiTableBatch(writes, dryRun = dryRun)
                    }
                    if (writeRes["ok"]?.jsonPrimitive?.booleanOrNull == true) {
                        engine.pendingProposals["PFI_SPLIT_WARM"] = writes.first()
                    }
                }

                okObj {
                    put("calculator", "med17.dual_injection.reverse_pfi_split")
                    put("target_di_ms", num(targetDiMs, 2))
                    put("krkte_pfi", num(portKrkte, 5))
                    put("krkte_gdi", num(directKrkte, 5))
                    put("pfi_warm_map_found", targets.firstOrNull()?.first?.tableName)
                    putJsonArray("pfi_warm_targets") {
                        targets.forEach { (def, _) -> add(def.tableName) }
                    }
                    put("rpm_bins", doubleArrayJson(rev.rpmAxis, 0))
                    put("load_bins", doubleArrayJson(rev.loadAxis, 0))
                    put("required_pfi_pct", matrixJson(rev.suggestedPfiShare, 1))
                    writeRes?.let { put("write_result", it) }
                }
            }

            else -> errorObj("Unknown dual_injection sub_action '$action'. Use: reverse_pfi_split, scale_injector, rail_health")
        }
    }
}
