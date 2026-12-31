package agent

import agent.AgentJson.bool
import agent.AgentJson.dbl
import agent.AgentJson.dblList
import agent.AgentJson.doubleArrayJson
import agent.AgentJson.errorObj
import agent.AgentJson.int
import agent.AgentJson.matrixJson
import agent.AgentJson.num
import agent.AgentJson.okObj
import agent.AgentJson.str
import data.parser.xdf.TableDefinition
import domain.port.CalibrationMapSlot
import domain.math.AxisRescaler
import domain.math.RescaleAxis
import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import domain.model.me7.TorqueReference
import domain.model.kfmirl.KfmirlInverse
import domain.model.kfzw.CamTiming
import domain.model.kfzw.Kfzw
import domain.model.kfzw.KfzwKnockOverlay
import domain.model.kfzw.Me7IatKnockSplit
import domain.model.kfzw.Med17StockIgnition
import domain.model.kfzw.StockKnock
import domain.model.simulator.plant.EngineLogSample
import domain.model.simulator.plant.PlantLogLoader
import ecu.api.EcuPhysicsModel
import ecu.api.MapWriteTargetPolicy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.Locale

/**
 * Shared cross-ECU calibration calculators (`plsol`, `kfmiop`, `kfmirl`, `kfzw`, `kfzwop`)
 * delegating all physics conversions and axis orientation strictly to [ecu.registry.EcuModules].
 */
internal object AgentSharedCalibrators {

    internal const val KFMIOP_KP_REFUSAL =
        "Not applied: MxT reads this KP's KFMIOP only by guessing its layout " +
            "(the KP stores no counted record for it), so its axes can't be trusted"

    private fun rises(axis: Array<Double>): Boolean =
        axis.all { it.isFinite() } && (1 until axis.size).all { axis[it] > axis[it - 1] }

    internal fun requireTimingAxes(map: Map3d, isKfzwop: Boolean, targetMaxLoad: Double? = null) {
        if (isKfzwop) {
            require(map.yAxis.isEmpty() || rises(map.xAxis) && rises(map.yAxis)) {
                "Nothing can be calculated: this KFZWOP map's axes are not strictly increasing."
            }
        } else {
            require(
                map.xAxis.size >= 2 && map.yAxis.isNotEmpty() && rises(map.xAxis) && rises(map.yAxis) &&
                    (targetMaxLoad == null || targetMaxLoad.isFinite() && targetMaxLoad > map.xAxis.first())
            ) { "The target max load or an axis is not valid." }
        }
    }

    fun calcPlsol(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        val ecuModule = engine.ecuModule
        val baro = args.dbl("baro_mbar") ?: 1013.0
        val iat = args.dbl("iat_c") ?: 25.0
        val kfurl = args.dbl("kfurl") ?: 0.106
        val fupsrls = args.dbl("fupsrls") ?: 0.1037
        val pbrintsMbar = args.dbl("pbrints_mbar") ?: 0.0
        val useNativeMed17 = ecuModule.physics.usesAdaptiveVeModel && args.bool("use_native_med17_model", default = true)
        val displacement = args.dbl("displacement_l") ?: ecuModule.physics.defaultDisplacementLiters
        val maxLoad = args.dbl("max_load_pct") ?: 250.0
        val loadSteps = listOf(50.0, 100.0, 150.0, 191.0, 220.0, maxLoad)
            .distinct()
            .filter { it <= maxLoad + 1e-6 }
            .sorted()

        val params = EcuPhysicsModel.LoadPressureParams(
            baroMbar = baro,
            intakeTempC = iat,
            coolantTempC = args.dbl("coolant_c") ?: 96.0,
            kfurl = kfurl,
            fupsrls = fupsrls,
            pbrintsMbar = pbrintsMbar,
            useNativeMed17Model = useNativeMed17,
        )

        return okObj {
            put("calculator", "plsol")
            put("baro_mbar", num(baro, 1))
            put("iat_c", num(iat, 1))
            put("kfurl", num(kfurl, 4))
            if (useNativeMed17) {
                put("fupsrls", num(fupsrls, 5))
                put("pbrints_mbar", num(pbrintsMbar, 1))
            }
            put("displacement_l", num(displacement, 2))
            putJsonArray("points") {
                for (ld in loadSteps) {
                    val pMbar = ecuModule.physics.loadToPressure(ld, params)
                    val relPsi = (pMbar - baro) * 0.0145038
                    addJsonObject {
                        put("load_pct", num(ld, 1))
                        put("abs_pressure_mbar", num(pMbar, 1))
                        put("rel_boost_psi", num(relPsi, 2))
                    }
                }
            }
        }
    }

    fun calcKfmiop(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val ecuModule = engine.ecuModule
        val med17 = ecuModule.physics.supportsMdnormScaling
        if (med17) AgentMed17Torque.requireMaxLoadArguments(args)
        val slot = CalibrationMapSlot.KFMIOP
        val mapName = args.str("map_name")
        val address = args.str("address_hex")
        val pair = engine.resolveMap(slot, mapName, address, "KFMIOP")
            ?: throw engine.missingMap(slot, mapName ?: address)
        val (def, baseMap) = pair
        ecuModule.workflow.kfmiopWriteBlockedReason(def)?.let { throw IllegalStateException(it) }
        if (med17) return AgentMed17Torque.calculate(engine, args, pair, apply, dryRun)
        val targetMapMbar = args.dbl("target_map_mbar")
            ?: args.dbl("max_map_mbar")
            ?: throw IllegalArgumentException("Missing required number parameter: target_map_mbar")
        val targetBoostMbar = args.dbl("target_boost_mbar")
            ?: args.dbl("max_boost_mbar")
            ?: targetMapMbar
        val targetMaxRpm = args.dbl("target_max_rpm")

        val useNativeMed17 = ecuModule.physics.usesAdaptiveVeModel && args.bool("use_native_med17_model", default = true)
        val physicsParams = EcuPhysicsModel.LoadPressureParams(
            baroMbar = args.dbl("baro_mbar") ?: Kfmiop.AMBIENT_PRESSURE_MBAR,
            intakeTempC = args.dbl("iat_c") ?: 0.0,
            coolantTempC = args.dbl("coolant_c") ?: 96.0,
            kfurl = args.dbl("kfurl") ?: 0.106,
            fupsrls = args.dbl("fupsrls") ?: 0.1037,
            pbrintsMbar = args.dbl("pbrints_mbar") ?: 0.0,
            useNativeMed17Model = useNativeMed17,
        )
        val maxMapLoad = ecuModule.physics.pressureToLoad(targetMapMbar, physicsParams)
        val maxBoostLoad = ecuModule.physics.pressureToLoad(targetBoostMbar, physicsParams)

        val baseWorking = Map3d(ecuModule.physics.normalizeKfmiop(baseMap, def))
        val isScalar = baseWorking.xAxis.isEmpty() && baseWorking.yAxis.isEmpty() &&
            baseWorking.zAxis.size == 1 && baseWorking.zAxis[0].size == 1
        if (isScalar) {
            val currentScalar = baseWorking.zAxis[0][0]
            val targetScalar = args.dbl("target_max_load") ?: maxBoostLoad
            require(targetScalar.isFinite() && targetScalar > 0.0) {
                "Target max load ceiling must be a finite positive percentage, got $targetScalar"
            }
            val scalarOut = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(targetScalar)))
            val writeRes = if (apply || dryRun) {
                engine.commitOrPreviewBatch(def to scalarOut, baseMap, dryRun = dryRun)
            } else null
            if (writeRes == null || writeRes["ok"]?.jsonPrimitive?.booleanOrNull == true) {
                engine.pendingProposals["KFMIOP"] = def to scalarOut
            }
            return okObj {
                put("calculator", "kfmiop")
                put("map", def.tableName)
                put("is_scalar", true)
                put("target_map_mbar", num(targetMapMbar, 1))
                put("target_boost_mbar", num(targetBoostMbar, 1))
                put("max_map_load_pct", num(maxMapLoad, 2))
                put("max_boost_load_pct", num(maxBoostLoad, 2))
                put("current_scalar_load_pct", num(currentScalar, 2))
                put("target_scalar_load_pct", num(targetScalar, 2))
                writeRes?.let { put("write_result", it) }
            }
        }

        val calc = Kfmiop.calculateKfmiop(
            baseKfmiop = baseWorking,
            maxMapSensorLoad = maxMapLoad,
            maxBoostPressureLoad = maxBoostLoad,
            loadToPressureFn = { load -> ecuModule.physics.loadToPressure(load, physicsParams) },
        ) ?: throw IllegalStateException("KFMIOP calculation failed for target_map_mbar=$targetMapMbar, target_boost_mbar=$targetBoostMbar")

        var outputKfmiop = calc.outputKfmiop
        if (targetMaxRpm != null && outputKfmiop.yAxis.size >= 2 && targetMaxRpm > outputKfmiop.yAxis.first()) {
            val rpmAxisDef = if (ecuModule.physics.isKfmiopStoredRpmOnX(def)) def.xAxis else def.yAxis
            val rescaledY = snapAxisToStored(engine, rpmAxisDef, RescaleAxis.rescaleAxis(outputKfmiop.yAxis, targetMaxRpm))
            outputKfmiop = AxisRescaler.rescaleMap(outputKfmiop, newYAxis = rescaledY).rescaledMap
        }

        // Share Kfmiop.capSingleCountAtMaximum with KfmiopViewModel: keep outputKfmiop unclamped for
        // display/proposals, cap only the BIN write payload when cells exceed zMax by at most one 16-bit
        // torque count (100/65536% + 1e-6 XDF rounding slack), emit an explicit notice, and leave genuine
        // out-of-range torque unclamped so BinWriter refuses it.
        val zMax = engine.binWriteGateway.encodableRange(def.zAxis)?.endInclusive
        val capResult = zMax?.let { Kfmiop.capSingleCountAtMaximum(outputKfmiop, it) }
        val writableKfmiop = capResult?.writableMap ?: outputKfmiop
        val encodableOverflow = capResult != null && !capResult.withinSingleCount
        val atMaximumNotice = if (zMax != null && capResult != null && capResult.aboveMaxCount > 0 && capResult.withinSingleCount) {
            val peakText = "%.3f".format(Locale.ROOT, capResult.maxExceededValue ?: 100.0).trimEnd('0').trimEnd('.')
            "${capResult.aboveMaxCount} cell(s) at $peakText% written as ${"%.3f".format(Locale.ROOT, zMax)}%, the ${def.zAxis.sizeBits}-bit maximum"
        } else null
        val encodableOverflowWarning = if (zMax != null && encodableOverflow) {
            val peak = capResult.maxExceededValue
            if (peak == null) {
                "KFMIOP calculation produced non-finite value(s); proposal not staged"
            } else {
                val peakText = "%.3f".format(Locale.ROOT, peak).trimEnd('0').trimEnd('.')
                "${capResult.aboveMaxCount} cell(s) peak at $peakText%, exceeding the ${def.zAxis.sizeBits}-bit maximum (${"%.3f".format(Locale.ROOT, zMax)}%); proposal not staged"
            }
        } else null

        if (encodableOverflow) {
            engine.pendingProposals.remove("KFMIOP")
        }
        val writeMap = ecuModule.physics.denormalizeKfmiopForWrite(writableKfmiop, def)
        val reference = if (ecuModule.workflow.capabilities.scalesTorqueReference) {
            TorqueReference.of(calc, engine.mapList, engine.binWriteGateway::storedValue)
        } else null
        val writeRes = if (apply || dryRun) {
            engine.commitOrPreviewBatch(
                def to writeMap, baseMap, dryRun = dryRun,
                complete = { batch -> reference?.addTo(batch) ?: batch },
            )
        } else null
        if (!encodableOverflow && (writeRes == null || writeRes["ok"]?.jsonPrimitive?.booleanOrNull == true)) {
            engine.pendingProposals["KFMIOP"] = def to outputKfmiop

        }

        return okObj {
            put("calculator", "kfmiop")
            put("map", def.tableName)
            put("is_scalar", false)
            put("target_map_mbar", num(targetMapMbar, 1))
            put("target_boost_mbar", num(targetBoostMbar, 1))
            put("max_map_load_pct", num(maxMapLoad, 2))
            put("max_boost_load_pct", num(maxBoostLoad, 2))
            put("current_max_map_mbar", num(calc.maxMapSensorPressure, 1))
            put("current_max_boost_mbar", num(calc.maxBoostPressure, 1))
            reference?.let { put("torque_reference", it.toString()) }
            put("rescaled_load_axis", doubleArrayJson(outputKfmiop.xAxis, 2))
            put("rpm_axis", doubleArrayJson(outputKfmiop.yAxis, 0))
            atMaximumNotice?.let { put("at_maximum_notice", it) }
            encodableOverflowWarning?.let { put("encodable_overflow_warning", it) }
            if (args.bool("include_map", default = false)) {
                put("z_values", matrixJson(outputKfmiop.zAxis, 2))
            }
            writeRes?.let { put("write_result", it) }
            if (apply && !dryRun && ecuModule.workflow.capabilities.hasTorqueMonitor) put("next", "Run torque_monitor: KFMI_UM has to follow KFMIOP.")
        }
    }

    fun calcKfmirl(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val slot = CalibrationMapSlot.KFMIRL
        val mapName = args.str("map_name")
        val address = args.str("address_hex")
        val irlPair = engine.resolveMap(slot, mapName, address, "KFMIRL")
            ?: throw engine.missingMap(slot, mapName ?: address)
        val ecuModule = engine.ecuModule
        val rawKfmiopPair = engine.resolveMap(CalibrationMapSlot.KFMIOP, fallbackSymbols = arrayOf("KFMIOP"))
        val staged = engine.pendingProposals["KFMIOP"]?.takeIf {
            args.bool("use_pending_kfmiop", default = true) &&
                (!engine.hasMapAssignment(CalibrationMapSlot.KFMIOP) || it.first == rawKfmiopPair?.first)
        }
        val (iopDef, iopMap) = staged ?: rawKfmiopPair?.let { (def, map) ->
            def to ecuModule.physics.normalizeKfmiop(map, def)
        } ?: run {
            val missing = engine.missingMap(CalibrationMapSlot.KFMIOP)
            if (missing is IllegalStateException) throw missing
            throw IllegalArgumentException("${missing.message} (run kfmiop first or ensure KFMIOP is in definitions)")
        }
        ecuModule.workflow.kfmiopWriteBlockedReason(iopDef)?.let { throw IllegalStateException(it) }

        val baseWorking = ecuModule.physics.normalizeKfmirl(irlPair.second, irlPair.first)
        val iopIsScalar = iopMap.xAxis.isEmpty() && iopMap.yAxis.isEmpty() &&
            iopMap.zAxis.size == 1 && iopMap.zAxis[0].size == 1
        val nomenclature = ecuModule.workflow.nomenclature
        val guessed = listOfNotNull(
            nomenclature.kfmiopLabel.takeIf { !iopIsScalar && iopDef.kpAddressNote },
            nomenclature.kfmirlLabel.takeIf { irlPair.first.kpAddressNote },
        )
        require(guessed.isEmpty()) {
            val map = nomenclature.kfmirlLabel
            if (guessed.size == 1) {
                "MxT reads this KP's ${guessed.single()} only by guessing its layout (the KP stores no counted record for it), " +
                    "so its axes can't be trusted, and the $map it would write is calculated from them"
            } else {
                "MxT reads this KP's ${guessed.joinToString(" and ")} only by guessing their layout (the KP stores no counted record for them), " +
                    "so their axes can't be trusted, and the $map it would write is calculated from them"
            }
        }
        require(baseWorking.xAxis.size >= 2 && baseWorking.yAxis.isNotEmpty() && rises(baseWorking.xAxis) && rises(baseWorking.yAxis)) {
            "The target max load or an axis is not valid."
        }
        val scalarTopLoad = if (iopIsScalar) (args.dbl("target_max_load") ?: iopMap.zAxis[0][0]) else null
        val computedWorking = if (iopIsScalar) {
            val targetMax = scalarTopLoad ?: throw IllegalStateException("Missing target_max_load for scalar KFMIOP")
            require(targetMax.isFinite() && targetMax > 0.0) {
                "Scalar KFMIOP target max load must be finite and positive, got $targetMax"
            }
            if (args.bool("scale_z_values", default = true)) {
                val currentMaxZ = baseWorking.zAxis.maxOfOrNull { row -> row.maxOfOrNull { it } ?: 0.0 } ?: 0.0
                require(currentMaxZ > 0.0) { "Current KFMIRL peak load must be positive to scale" }
                val ratio = targetMax / currentMaxZ
                val scaledZ = Array(baseWorking.zAxis.size) { r ->
                    Array(baseWorking.zAxis[r].size) { c ->
                        (baseWorking.zAxis[r][c] * ratio).coerceAtLeast(0.0)
                    }
                }
                Map3d(baseWorking.xAxis.copyOf(), baseWorking.yAxis.copyOf(), scaledZ)
            } else {
                val axisStart = baseWorking.xAxis.firstOrNull() ?: 0.0
                if (baseWorking.xAxis.size < 2 || targetMax <= axisStart) {
                    return errorObj("Target max load ($targetMax%) must exceed ${irlPair.first.tableName} X-axis start ($axisStart%)")
                }
                val torqueAxisDef = if (ecuModule.physics.isKfmirlStoredRpmOnX(irlPair.first)) irlPair.first.yAxis else irlPair.first.xAxis
                val encodableMax = torqueAxisDef?.let { engine.binWriteGateway.encodableRange(it)?.endInclusive }
                if (encodableMax != null && targetMax > encodableMax + 1e-9) {
                    return errorObj(
                        "${irlPair.first.tableName} torque X-axis cannot encode ${"%.2f".format(Locale.ROOT, targetMax)}% " +
                            "(maximum encodable ${"%.3f".format(Locale.ROOT, encodableMax)}%); keep scale_z_values=true or adjust MDNORM"
                    )
                }
                val snappedX = snapAxisToStored(engine, torqueAxisDef, RescaleAxis.rescaleAxis(baseWorking.xAxis, targetMax))
                AxisRescaler.rescaleMap(baseWorking, newXAxis = snappedX).rescaledMap
            }
        } else {
            KfmirlInverse.calculate(iopMap, baseWorking)
        }
        val writeMap = ecuModule.physics.denormalizeKfmirlForWrite(computedWorking, irlPair.first)
        val delta = engine.summarizeMapDelta(irlPair.second, writeMap)
        val writeRes = if (apply || dryRun) {
            engine.commitOrPreviewBatch(irlPair.first to writeMap, irlPair.second, dryRun = dryRun)
        } else null
        if (writeRes == null || writeRes["ok"]?.jsonPrimitive?.booleanOrNull == true) {
            engine.pendingProposals["KFMIRL"] = irlPair.first to writeMap
        }

        return okObj {
            put("calculator", "kfmirl")
            put("map", irlPair.first.tableName)
            put("source_kfmiop_top_load", num(scalarTopLoad ?: iopMap.xAxis.lastOrNull(), 2))
            put("changed_cells", delta.changedCells)
            put("min_delta_load", num(delta.minDelta, 2))
            put("max_delta_load", num(delta.maxDelta, 2))
            put("max_requested_load_pct", num(writeMap.zAxis.flatMap { it.asList() }.maxOrNull(), 2))
            if (args.bool("include_map", default = false)) {
                put("z_values", matrixJson(writeMap.zAxis, 2))
            }
            writeRes?.let { put("write_result", it) }
        }
    }

    fun calcKfzw(
        engine: MxTAgentEngine,
        args: JsonObject,
        isKfzwop: Boolean,
        apply: Boolean,
        dryRun: Boolean,
    ): JsonObject {
        val defaultName = if (isKfzwop) "KFZWOP" else "KFZW"
        val ecuModule = engine.ecuModule
        val slot = if (isKfzwop) CalibrationMapSlot.KFZWOP else CalibrationMapSlot.KFZW
        val explicitMapName = args.str("map_name")?.takeUnless { it.isBlank() }
        val address = args.str("address_hex")
        val useFamilyTargets = !isKfzwop && address.isNullOrBlank() &&
            (explicitMapName == null || explicitMapName.equals("KFZW_MAIN", ignoreCase = true) ||
                explicitMapName.equals("KFZW", ignoreCase = true))
        val hasDs1Switches = useFamilyTargets &&
            ecuModule.writeTargetPolicy.discoverTargets(MapWriteTargetPolicy.CalibrationMapFamily.KFZW_MAIN, engine.mapList).hasSwitchSlots
        val applyKnock = args.bool("apply_knock_retard", default = false) && engine.loadedLogFiles.isNotEmpty()
        val knockThreshold = args.dbl("knock_threshold_deg") ?: KfzwKnockOverlay.DEFAULT_KNOCK_THRESHOLD_DEG
        val knockSafety = args.dbl("knock_safety_factor") ?: 1.0
        val knockSamples by lazy { PlantLogLoader.loadFiles(engine.loadedLogFiles, engine.platform, headers = engine.currentLogHeaderConfig()) }

        // A stock file's knock goes where the Knock page puts it: the base maps of the state each row ran in.
        if (applyKnock && useFamilyTargets) {
            Med17StockIgnition.discover(ecuModule.writeTargetPolicy, engine.mapList, engine.axisFamilies)?.let { stock ->
                require(listOf("new_x_axis", "new_load_axis", "new_y_axis", "target_max_load", "target_max_rpm").all { args[it] == null } &&
                    !args.bool("sync_x_from_kfmiop", default = false) && !args.bool("sync_y_from_kfmiop", default = false)) {
                    "apply_knock_retard writes the stock base ignition maps on their own axes: change axes in a separate call."
                }
                return stockKnock(engine, Med17StockIgnition.knock(stock, knockSamples, knockSafety, knockThreshold), apply, dryRun)
            }
        }
        // A DS1 file's knock goes by map switch and ignition blend, as on the Knock page.
        val ds1Knock: List<Pair<Pair<data.parser.xdf.TableDefinition, Map3d>, List<EngineLogSample>>> =
            if (applyKnock && hasDs1Switches) {
                KfzwKnockOverlay.partitionDs1KnockTargets(
                    ecuModule.writeTargetPolicy, engine.mapList, knockSamples,
                    selectedSwitches = setOfNotNull(args.int("map_switch")),
                )
            } else emptyList()

        val configured = if (useFamilyTargets && explicitMapName == null && !applyKnock &&
            args.int("map_switch") == null && args.str("fuel_type") == null && args.dbl("ethanol_pct") == null
        ) {
            val kfmiop = engine.resolveMap(CalibrationMapSlot.KFMIOP, fallbackSymbols = arrayOf("KFMIOP"))
            engine.defaultKfzwSwitchMaps(kfmiop?.second).orEmpty()
        } else emptyList()
        fun selectedMap() = engine.resolveMap(
            slot, explicitMapName.takeUnless { hasDs1Switches }, address, defaultName,
        )
        val targets: List<Pair<TableDefinition, Map3d>> =
            if (ds1Knock.isNotEmpty()) {
                val asked = args.dbl("ethanol_pct") != null || args.str("fuel_type") != null
                val banks = if (!asked) null else ecuModule.writeTargetPolicy.resolveActiveTargets(
                    family = MapWriteTargetPolicy.CalibrationMapFamily.KFZW_MAIN,
                    maps = engine.mapList,
                    mapSwitch = args.int("map_switch"),
                    ethanolPercent = args.dbl("ethanol_pct")
                        ?: if (args.str("fuel_type").equals("GASOLINE", ignoreCase = true)) 0.0 else 100.0,
                ).map { it.first.tableName.substringBeforeLast(' ').substringAfterLast(' ') }.toSet()
                ds1Knock.map { it.first }.filter { banks == null || it.first.tableName.substringBeforeLast(' ').substringAfterLast(' ') in banks }
            } else if (configured.isNotEmpty()) {
                configured
            } else if (hasDs1Switches) {
                val fuelFilter = args.str("fuel_type")?.uppercase(Locale.ROOT)
                val ethanolArg = args.dbl("ethanol_pct") ?: when (fuelFilter) {
                    "ETHANOL" -> 100.0
                    "GASOLINE" -> 0.0
                    else -> null
                }
                ecuModule.writeTargetPolicy.resolveActiveTargets(
                    family = MapWriteTargetPolicy.CalibrationMapFamily.KFZW_MAIN,
                    maps = engine.mapList,
                    mapSwitch = args.int("map_switch"),
                    ethanolPercent = ethanolArg,
                ).ifEmpty { listOfNotNull(selectedMap()) }
            } else {
                listOfNotNull(selectedMap())
            }
        if (targets.isEmpty()) throw engine.missingMap(slot, explicitMapName ?: address)
        // The ECU fires from KFZW2 with the intake cam switched: it takes the same axes, and the knock logged on it.
        val switchedTiming = if (useFamilyTargets && ecuModule.workflow.capabilities.hasCamSwitchedTiming) {
            CamTiming.switched(targets.first(), engine.mapList)
        } else null

        val normalizedKfmiopPair by lazy {
            val assignmentSlot = CalibrationMapSlot.KFMIOP
            val selected = engine.resolveMap(assignmentSlot, fallbackSymbols = arrayOf("KFMIOP"))
            engine.pendingProposals["KFMIOP"]?.takeIf {
                !engine.hasMapAssignment(assignmentSlot) || it.first == selected?.first
            } ?: selected?.let { (iopDef, iopMap) ->
                iopDef to ecuModule.physics.normalizeKfmiop(iopMap, iopDef)
            }
        }

        val explicitX = args.dblList("new_x_axis").takeIf { it.isNotEmpty() }?.toTypedArray()
            ?: args.dblList("new_load_axis").takeIf { it.isNotEmpty() }?.toTypedArray()
        val explicitY = args.dblList("new_y_axis").takeIf { it.isNotEmpty() }?.toTypedArray()
        val targetMaxLoad = args.dbl("target_max_load")
        val targetMaxRpm = args.dbl("target_max_rpm")
        val syncX = args.bool("sync_x_from_kfmiop", default = false)
        val syncY = args.bool("sync_y_from_kfmiop", default = false)

        // ADR 0003 / 0004 (#138): match KfzwViewModel refusal when KFMIOP is a heuristic-scanned legacy KP record.
        if (syncX || syncY) {
            if (normalizedKfmiopPair == null && engine.hasMapAssignment(CalibrationMapSlot.KFMIOP)) {
                throw engine.missingMap(CalibrationMapSlot.KFMIOP)
            }
            if (normalizedKfmiopPair?.first?.kpAddressNote == true) {
                throw IllegalStateException(KFMIOP_KP_REFUSAL)
            }
        }
        val normalizedKfmiop = if (syncX || syncY) normalizedKfmiopPair?.second else null

        data class ComputedKfzwTarget(
            val def: data.parser.xdf.TableDefinition,
            val base: Map3d,
            val result: Map3d,
            val axesChanged: Boolean,
            val loadAxisChanged: Boolean,
            val knockPulled: Int
        )

        fun axisStep(axis: data.parser.xdf.AxisDefinition): Double? = runCatching {
            val s = kotlin.math.abs(engine.binWriteGateway.decodeRaw(axis, 1) - engine.binWriteGateway.decodeRaw(axis, 0))
            if (s.isFinite() && s > 0.0) s else null
        }.getOrNull()

        val computedTargets = (targets + listOfNotNull(switchedTiming)).map { (def, baseMap) ->
            requireTimingAxes(baseMap, isKfzwop, targetMaxLoad)
            var res = Map3d(baseMap)
            var axesChanged = false
            var loadAxisChanged = false
            val zStep = axisStep(def.zAxis) ?: 0.75
            val rawLoadAxis = explicitX
                ?: targetMaxLoad?.let { RescaleAxis.rescaleAxis(baseMap.xAxis, it) }
                ?: if (syncX) normalizedKfmiop?.let { iop ->
                    val iopScalar = iop.xAxis.isEmpty() && iop.yAxis.isEmpty() &&
                        iop.zAxis.size == 1 && iop.zAxis[0].size == 1
                    when {
                        iopScalar -> iop.zAxis[0][0].takeIf { it.isFinite() && it > 0.0 }
                            ?.let { top -> RescaleAxis.rescaleAxis(baseMap.xAxis, top) }
                        iop.xAxis.size == baseMap.xAxis.size -> iop.xAxis
                        else -> iop.xAxis.lastOrNull()?.let { top -> RescaleAxis.rescaleAxis(baseMap.xAxis, top) }
                    }
                } else null
            val newLoadAxis = rawLoadAxis?.let { snapAxisToStored(engine, def.xAxis, it) }
            if (newLoadAxis != null && newLoadAxis.size == baseMap.xAxis.size) {
                val rawNewZ = Kfzw.generateKfzw(baseMap.xAxis, baseMap.zAxis, newLoadAxis)
                val newZ = if (!isKfzwop) {
                    Kfzw.clampNoAdvanceOverBase(
                        xAxisOld = baseMap.xAxis,
                        kfzwOld = baseMap.zAxis,
                        xAxisNew = newLoadAxis,
                        kfzwNew = rawNewZ,
                        quantizeStepDeg = zStep,
                    )
                } else {
                    rawNewZ
                }
                res = Map3d(newLoadAxis, res.yAxis, newZ)
                axesChanged = true
                loadAxisChanged = true
            }
            val rawRpmAxis = explicitY
                ?: targetMaxRpm?.let { RescaleAxis.rescaleAxis(res.yAxis, it) }
                ?: if (syncY) normalizedKfmiop?.yAxis?.let { iopY ->
                    if (iopY.size == res.yAxis.size) {
                        iopY
                    } else {
                        iopY.lastOrNull()?.let { top -> RescaleAxis.rescaleAxis(res.yAxis, top) }
                    }
                } else null
            val newRpmAxis = rawRpmAxis?.let { snapAxisToStored(engine, def.yAxis, it) }
            if (newRpmAxis != null && newRpmAxis.size == res.yAxis.size) {
                res = AxisRescaler.rescaleYAxis(res, newRpmAxis).rescaledMap
                if (!isKfzwop && loadAxisChanged) {
                    val yAlignedBase = AxisRescaler.rescaleYAxis(baseMap, newRpmAxis).rescaledMap
                    val clampedZ = Kfzw.clampNoAdvanceOverBase(
                        xAxisOld = yAlignedBase.xAxis,
                        kfzwOld = yAlignedBase.zAxis,
                        xAxisNew = res.xAxis,
                        kfzwNew = res.zAxis,
                        quantizeStepDeg = zStep,
                    )
                    res = Map3d(res.xAxis, res.yAxis, clampedZ)
                }
                axesChanged = true
            }
            var targetKnockPulled = 0
            if (applyKnock) {
                val samples = ds1Knock.firstOrNull { it.first.first.zAxis.address == def.zAxis.address }?.second
                    ?: Me7IatKnockSplit.knockPageSamples(
                        knockSamples, ecuModule.workflow.capabilities.intakeTempWritesKfzwwlnm, engine.mapList, targets.first().second,
                    )
                val overlay = KfzwKnockOverlay.analyzeSamples(
                    samples = samples,
                    targetMap = res,
                    knockThresholdDeg = knockThreshold,
                    safetyMarginFactor = knockSafety,
                    camSwitched = if (switchedTiming == null) null else def == switchedTiming.first,
                )
                res = KfzwKnockOverlay.applySafeKnockRetard(res, overlay, KfzwKnockOverlay.storable(def.zAxis, engine.binWriteGateway::storedValue))
                targetKnockPulled = overlay.affectedCellCount
            }
            ComputedKfzwTarget(def, baseMap, res, axesChanged, loadAxisChanged, targetKnockPulled)
        }

        // Clamp shared-axis ignition advance siblings (e.g. ME7 KFZW2, MED9 KFZW_1_A..2_A/KFZW2_0_A..2_A, MED17 switch maps)
        // resampled by SharedAxisBatch so no active cam/variant ignition map advances over stock on writeback.
        val siblingClamper: ((data.parser.xdf.TableDefinition, Map3d, Map3d) -> Map3d)? =
            if (!isKfzwop && computedTargets.any { it.loadAxisChanged }) {
                Kfzw.siblingPostProcessor(engine.binWriteGateway)
            } else null

        val primary = computedTargets.first()
        val def = primary.def
        val baseMap = primary.base
        val result = primary.result
        val delta = engine.summarizeMapDelta(baseMap, result)
        val writeRes = if (apply || dryRun) {
            if (computedTargets.size == 1) {
                val writePayload = if (primary.axesChanged) result else Map3d(emptyArray(), emptyArray(), result.zAxis)
                engine.commitOrPreviewBatch(def to writePayload, baseMap, dryRun = dryRun, postProcessSibling = siblingClamper)
            } else {
                val writes = computedTargets.map { t ->
                    val payload = if (t.axesChanged) t.result else Map3d(emptyArray(), emptyArray(), t.result.zAxis)
                    t.def to payload
                }
                engine.commitMultiTableBatch(writes, dryRun = dryRun, postProcessSibling = siblingClamper)
            }
        } else null
        if (writeRes == null || writeRes["ok"]?.jsonPrimitive?.booleanOrNull == true) {
            engine.pendingProposals[defaultName] = def to result
        }

        return okObj {
            put("calculator", defaultName.lowercase(Locale.ROOT))
            put("map", def.tableName)
            putJsonArray("kfzw_targets") {
                computedTargets.forEach { t -> add(t.def.tableName) }
            }
            put("x_axis_bits", def.xAxis?.sizeBits)
            put("x_axis", doubleArrayJson(result.xAxis, 2))
            put("y_axis", doubleArrayJson(result.yAxis, 0))
            put("changed_cells", delta.changedCells)
            put("knock_cells_pulled", primary.knockPulled)
            if (switchedTiming != null) put("knock_cells_pulled_kfzw2", computedTargets.last().knockPulled)
            put("min_delta_deg", num(delta.minDelta, 2))
            put("max_delta_deg", num(delta.maxDelta, 2))
            writeRes?.let { put("write_result", it) }
            if (isKfzwop && apply && !dryRun && ecuModule.workflow.capabilities.hasTorqueMonitor) put("next", "Run torque_monitor: KFZW_UM has to follow KFZWOP and KFZWOP2.")
        }
    }

    private fun stockKnock(
        engine: MxTAgentEngine,
        knock: StockKnock,
        apply: Boolean,
        dryRun: Boolean,
    ): JsonObject {
        val changed = knock.targets.mapNotNull { target ->
            val overlay = knock.overlays.getValue(target.definition.zAxis.address)
            val pulled = KfzwKnockOverlay.applySafeKnockRetard(
                target.map, overlay, KfzwKnockOverlay.storable(target.definition.zAxis, engine.binWriteGateway::storedValue),
            )
            if (pulled.zAxis.indices.all { pulled.zAxis[it].contentEquals(target.map.zAxis[it]) }) null
            else target to (target.definition to pulled)
        }
        val writes = changed.map { it.second }
        val writeRes = if ((apply || dryRun) && writes.isNotEmpty()) {
            engine.commitMultiTableBatch(writes, dryRun = dryRun)
        } else null
        return okObj {
            put("calculator", "kfzw")
            putJsonArray("kfzw_targets") { changed.forEach { add(it.first.name) } }
            put("knock_cells_pulled", changed.sumOf { knock.overlays.getValue(it.first.definition.zAxis.address).affectedCellCount })
            knock.missingLine?.let { put("missing", it) }
            knock.sharesLine?.let { put("shares", it) }
            writeRes?.let { put("write_result", it) }
        }
    }

    internal fun snapAxisToStored(
        engine: MxTAgentEngine,
        axisDef: data.parser.xdf.AxisDefinition?,
        values: Array<Double>
    ): Array<Double> {
        if (axisDef == null || axisDef.address == 0 || axisDef.sizeBits <= 0) return values
        return Array(values.size) { i ->
            runCatching { engine.binWriteGateway.storedValue(axisDef, values[i]) }
                .getOrNull()?.takeIf { it.isFinite() } ?: values[i]
        }
    }
}
