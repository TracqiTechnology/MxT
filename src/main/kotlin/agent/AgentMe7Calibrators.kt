package agent

import agent.AgentJson.bool
import agent.AgentJson.dbl
import agent.AgentJson.doubleArrayJson
import agent.AgentJson.errorObj
import agent.AgentJson.int
import agent.AgentJson.num
import agent.AgentJson.okObj
import agent.AgentJson.reqStr
import agent.AgentJson.str
import agent.AgentJson.strList
import data.contract.Me7LogFileContract
import data.parser.afrlog.AfrLogParser
import data.parser.me7log.Me7LogParser
import data.parser.me7log.WdkugdnLogParser
import data.parser.xdf.TableDefinition
import data.project.draft.DraftCar
import domain.math.RescaleAxis
import domain.math.map.Map3d
import domain.model.closedloopfueling.ClosedLoopFuelingCorrectionManager
import domain.model.fkkvs.FkkvsAnalyzer
import data.parser.bin.BinParser
import domain.model.intaketemp.IntakeTempCalibrator
import domain.model.intaketemp.IntakeTempLogged
import domain.model.intaketemp.IntakeTempLogs
import domain.model.intaketemp.IntakeTempRow
import domain.model.intaketemp.IntakeTempTables
import domain.model.CalibrationDefaults
import domain.session.changesStoredCells
import domain.model.kfvpdksd.Kfvpdksd
import domain.model.kfvpdksd.ThrottleHandoff
import domain.model.krkte.KrkteCalculator
import domain.model.ldrpid.BoostControlProposal
import domain.model.ldrpid.LdrpidCalculator
import domain.model.ldrpid.LdrpidTansCorrection
import domain.model.me7.MapSensorWizard
import domain.model.me7.Me7ProtectionMaps
import domain.model.kfzw.CamTiming
import domain.model.me7.MonitorMap
import domain.model.me7.TorqueMonitor
import domain.model.mlhfm.MlhfmCurve
import domain.model.mlhfm.MlhfmFitter
import domain.model.openloopfueling.align.LogAlignment
import domain.model.openloopfueling.align.OpenLoopLogMatcher
import domain.model.openloopfueling.align.OpenLoopPullFilter
import domain.model.openloopfueling.align.OpenLoopWidebandLog
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrectionManager
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.wdkugdn.Wdkugdn
import domain.model.wdkugdn.WdkugdnCam
import domain.model.wdkugdn.WdkugdnSetup
import domain.port.CalibrationMapSlot
import ecu.api.EcuLogAdapter
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.Locale

/**
 * Bosch ME7 calibration calculators for [MxTAgentEngine].
 * Shared torque/ignition/pressure-load calculators delegate to [AgentSharedCalibrators].
 */
internal object AgentMe7Calibrators {

    fun calibrateMe7(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        val calc = args.reqStr("calculator").lowercase(Locale.ROOT)
        val takesMap = setOf("krkte", "mlhfm", "kfmiop", "kfmirl", "kfzw", "kfzwop", "kfvpdksd", "wdkugdn", "fkkvs")
        if (!args.str("address_hex").isNullOrBlank()) {
            // FKKVS is looked up by name only.
            require(calc in takesMap && calc != "fkkvs") { "address_hex is not used by this calculator." }
        }
        if (!args.str("map_name").isNullOrBlank()) {
            require(calc in takesMap) { "map_name is not used by this calculator." }
        }
        val apply = args.bool("apply_to_draft", default = false)
        val dryRun = args.bool("dry_run", default = false)

        return when (calc) {
            "krkte" -> me7Krkte(engine, args, apply, dryRun)
            "mlhfm" -> me7Mlhfm(engine, args, apply, dryRun)
            "plsol" -> AgentSharedCalibrators.calcPlsol(engine, args)
            "kfmiop" -> AgentSharedCalibrators.calcKfmiop(engine, args, apply, dryRun)
            "kfmirl" -> AgentSharedCalibrators.calcKfmirl(engine, args, apply, dryRun)
            "kfzw", "kfzwop" -> AgentSharedCalibrators.calcKfzw(engine, args, calc == "kfzwop", apply, dryRun)
            "kfvpdksd" -> me7Kfvpdksd(engine, args, apply, dryRun)
            "wdkugdn" -> me7Wdkugdn(engine, args, apply, dryRun)
            "ldrpid" -> me7Ldrpid(engine, args, apply, dryRun)
            "map_5120" -> me7Map5120(engine, args, apply, dryRun)
            "fkkvs" -> me7Fkkvs(engine, args, apply, dryRun)
            "intake_temp" -> me7IntakeTemp(engine, args, apply, dryRun)
            "torque_monitor" -> me7TorqueMonitor(engine, apply, dryRun)
            "protection" -> me7ProtectionAudit(engine)
            else -> errorObj(
                "Unknown ME7 calculator '$calc'. Use: krkte, mlhfm, plsol, kfmiop, kfmirl, kfzw, kfzwop, kfvpdksd, wdkugdn, ldrpid, map_5120, fkkvs, intake_temp, torque_monitor, protection"
            )
        }
    }

    private fun me7Krkte(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val ecuModule = ecu.registry.EcuModules.forPlatform(engine.platform)
        require(!ecuModule.workflow.capabilities.usesFgat0InsteadOfKrkte) { "FGAT0 requires a Motronic calculation." }
        val airDensity = args.dbl("air_density_g_dm3") ?: 1.2929
        val displacement = args.dbl("displacement_cc")
            ?: args.dbl("displacement_l")?.let { it * 1000.0 }
            ?: ecuModule.physics.defaultDisplacementCc
        val cylinders = args.int("cylinders") ?: ecuModule.physics.defaultCylinders
        val injectorCc = args.dbl("injector_cc") ?: 349.0
        val fuelDensity = args.dbl("fuel_density_g_cc") ?: 0.755
        val stoich = args.dbl("stoich_afr") ?: 14.7
        val cylDm3 = (displacement / cylinders.toDouble()) / 1000.0
        val krkte = KrkteCalculator.calculateKrkte(airDensity, cylDm3, injectorCc, fuelDensity, stoich)

        val slot = CalibrationMapSlot.KRKTE
        val explicitName = args.str("map_name")?.takeUnless { it.isBlank() }
        val address = args.str("address_hex")?.takeUnless { it.isBlank() }
        val krktePair = engine.resolveMap(slot, explicitName, address, "KRKTE", "KRKATE")
        if (krktePair == null && (explicitName != null || address != null || engine.hasMapAssignment(slot) || apply || dryRun)) {
            throw engine.missingMap(slot, explicitName ?: address)
        }
        val currentVal = krktePair?.second?.zAxis?.firstOrNull()?.firstOrNull()

        val writeRes = krktePair?.let { (def, base) ->
            val proposal = def to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(krkte)))
            val result = if (apply || dryRun) engine.commitOrPreviewBatch(proposal, base, dryRun = dryRun) else null
            if (result == null || result["ok"]?.jsonPrimitive?.booleanOrNull == true) {
                engine.pendingProposals["KRKTE"] = proposal
            }
            result
        }

        return okObj {
            put("calculator", "me7.krkte")
            krktePair?.let { put("map", it.first.tableName) }
            put("displacement_cc", num(displacement, 1))
            put("cylinders", cylinders)
            put("injector_cc_min", num(injectorCc, 1))
            put("stoich_afr", num(stoich, 2))
            put("calculated_krkte", num(krkte, 6))
            put("current_bin_krkte", num(currentVal, 6))
            writeRes?.let { put("write_result", it) }
        }
    }

    private fun me7Mlhfm(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val mode = args.str("mode")?.lowercase(Locale.ROOT) ?: "closed"
        val slot = CalibrationMapSlot.MLHFM
        val mapName = args.str("map_name")
        val address = args.str("address_hex")
        val mlhfmPair = engine.resolveMap(slot, mapName, address, "MLHFM")
            ?: throw engine.missingMap(slot, mapName ?: address)
        val colBefore = MlhfmCurve.toColumn(mlhfmPair.second)
        val xdfAlreadyNetAirflow = mlhfmPair.first.zAxis.isSigned ||
            engine.binWriteGateway.decodeRaw(mlhfmPair.first.zAxis, 0L).let { it.isFinite() && it < -1.0 }
        val mlofsVal = args.dbl("mlofs_kgh")
            ?: if (xdfAlreadyNetAirflow) 0.0
            else engine.findMap("MLOFS")?.second?.zAxis?.firstOrNull()?.firstOrNull()
                ?.takeIf { it.isFinite() && it >= 0.0 }
                ?: MlhfmCurve.detectMlofsKgH(mlhfmPair.second)
        val polyDegree = args.int("poly_degree")

        val corrected: Map3d = if (mode == "open") {
            val stoichAfr = args.dbl("stoich_afr") ?: 14.7
            val filter = OpenLoopPullFilter(
                minThrottleAngle = args.dbl("min_throttle_pct") ?: 80.0,
                minRpm = args.dbl("min_rpm") ?: 2000.0,
                minPointsMe7 = args.int("min_points_me7") ?: 30,
                minPointsAfr = args.int("min_points_afr") ?: 30,
                maxAfr = args.dbl("max_afr") ?: 16.0,
            )
            val me7Logs = engine.openLoopMe7Logs()
            val widebandLogs = engine.loadedAfrFiles.map { OpenLoopWidebandLog(it.path, it.name, AfrLogParser.parseFile(it)) }
            require(widebandLogs.any { it.data.isNotEmpty() } || me7Logs.any { it.hasOwnWideband }) {
                "Open-loop MLHFM requires either a Zeitronix AFR CSV (load via mxt_logs with afr_path) or wideband O2 in the ME7 log."
            }
            val matches = OpenLoopLogMatcher().match(me7Logs, widebandLogs, filter, stoichAfr, AfrLogParser::parseMe7Log)
            check(matches.aligned.isNotEmpty()) {
                "No open-loop pull has a wideband reading. " + matches.logs.joinToString(" ") { log ->
                    "${log.name}: ${log.openLoopPulls} open-loop pulls" +
                        log.widebands.joinToString("") { w -> ", ${w.name}: ${(w.alignment as? LogAlignment.Refused)?.text ?: "no pull in common"}" } + "."
                }
            }
            val mgr = OpenLoopMlhfmCorrectionManager(
                filter.minThrottleAngle, filter.minRpm, filter.minPointsMe7, filter.minPointsAfr, filter.maxAfr,
                mlofsKgH = mlofsVal,
                stoichAfr = stoichAfr,
            )
            mgr.correct(matches.aligned, mlhfmPair.second)
            mgr.openLoopCorrection?.correctedMlhfm
                ?: throw IllegalStateException("Open-loop MLHFM correction produced no usable WOT pulls.")
        } else {
            val me7Map = engine.ensureMe7LogMap(Me7LogParser.LogType.CLOSED_LOOP)
            val mgr = ClosedLoopFuelingCorrectionManager(
                minThrottleAngle = args.dbl("min_throttle_pct") ?: 0.0,
                minRpm = args.dbl("min_rpm") ?: 0.0,
                maxDerivative = args.dbl("max_derivative") ?: 50.0,
                mlofsKgH = mlofsVal,
                useRobustEstimator = args.bool("robust", default = true),
            )
            mgr.correct(me7Map, mlhfmPair.second)
            mgr.closedLoopMlhfmCorrection?.correctedMlhfm
                ?: throw IllegalStateException("Closed-loop MLHFM correction produced no usable data.")
        }

        val finalMap = if (polyDegree != null && polyDegree in 2..10) {
            MlhfmFitter.fitMlhfm(corrected, degree = polyDegree, enforceMonotone = true, mlofsKgH = mlofsVal)
        } else corrected
        val writeMap = MlhfmCurve.forWrite(finalMap, mlhfmPair.second)

        val delta = engine.summarizeMapDelta(mlhfmPair.second, writeMap)
        val writeRes = if (apply || dryRun) {
            engine.commitOrPreviewBatch(mlhfmPair.first to writeMap, mlhfmPair.second, dryRun = dryRun)
        } else null
        if (writeRes == null || writeRes["ok"]?.jsonPrimitive?.booleanOrNull == true) {
            engine.pendingProposals["MLHFM"] = mlhfmPair.first to writeMap
        }

        val colAfter = MlhfmCurve.toColumn(writeMap)
        return okObj {
            put("calculator", "me7.mlhfm")
            put("map", mlhfmPair.first.tableName)
            put("mode", mode)
            put("mlofs_kgh", num(mlofsVal, 1))
            put("poly_degree", polyDegree)
            put("changed_rows", delta.changedCells)
            put("total_rows", colAfter.zAxis.size)
            put("min_delta_kgh", num(delta.minDelta, 2))
            put("max_delta_kgh", num(delta.maxDelta, 2))
            put("top_flow_before_kgh", num(colBefore.zAxis.lastOrNull()?.firstOrNull(), 1))
            put("top_flow_after_kgh", num(colAfter.zAxis.lastOrNull()?.firstOrNull(), 1))
            writeRes?.let { put("write_result", it) }
        }
    }

    private fun me7Kfvpdksd(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val slot = CalibrationMapSlot.KFVPDKSD
        val mapName = args.str("map_name")
        val address = args.str("address_hex")
        val pair = engine.resolveMap(slot, mapName, address, "KFVPDKSD")
            ?: throw engine.missingMap(slot, mapName ?: address)
        val (def, baseMap) = pair
        Kfvpdksd.layoutProblem(def)?.let { return errorObj(it, code = "invalid_layout") }
        if (engine.ecuModule.workflow.nomenclature.kfvpdksdLabel == "KFVPDKLD") {
            return errorObj(
                "MED9 KFVPDKLD is a boost-pressure diagnostic ratio table, not ME7's PSPVDKUG throttle-body delta switch. " +
                    "ME7 0.95/1.00 fill calibration is disabled on MED9 to protect boost diagnostics.",
                code = "invalid_layout",
            )
        }
        // As on the page: where the definitions do not name PSPVDKUG, the value typed for the car (#293).
        val definitionPspvdkug = Kfvpdksd.readPspvdkug(engine.mapList)
        val pspvdkug = if (definitionPspvdkug is Kfvpdksd.Companion.Pspvdkug.Missing) {
            Kfvpdksd.parseManualPspvdkug(engine.effectiveSettings()?.kfvpdksd?.manualPspvdkug.orEmpty())
        } else definitionPspvdkug
        if (pspvdkug is Kfvpdksd.Companion.Pspvdkug.Unreadable) {
            return errorObj(pspvdkug.reason, code = "unreadable_pspvdkug")
        }

        val steady = if (ThrottleHandoff.isSteady(def)) null else ThrottleHandoff.steadyBeside(def, engine.mapList)
        steady?.let { table -> Kfvpdksd.layoutProblem(table.first)?.let { return errorObj(it, code = "invalid_layout") } }
        if (listOfNotNull(pair, steady).any { (_, map) -> map.xAxis.isEmpty() || map.yAxis.isEmpty() }) {
            return errorObj("Nothing can be calculated: this KFVPDKSD map's rpm or pressure ratio axis has no values.", code = "invalid_layout")
        }
        // The open file's own window, as the page opens it.
        val car = engine.activeCar()
        val draftCar = car?.let { DraftCar(it.id, engine.store.carDir(it.id)) }
        val keptWindow = engine.activeBinFile?.takeIf { car != null }?.let { open ->
            if (draftCar!!.isDraftBin(open)) car!!.draftHandoffWindowSeconds
            else engine.store.revisionOpenAs(car!!, open)?.handoffWindowSeconds
        } ?: CalibrationDefaults.THROTTLE_HANDOFF_WINDOW_SECONDS
        val window = args.dbl("window_s") ?: keptWindow
        if (window !in CalibrationDefaults.THROTTLE_HANDOFF_WINDOW_MIN_SECONDS..CalibrationDefaults.THROTTLE_HANDOFF_WINDOW_MAX_SECONDS) {
            return errorObj(
                "window_s must be ${CalibrationDefaults.THROTTLE_HANDOFF_WINDOW_MIN_SECONDS} to " +
                    "${CalibrationDefaults.THROTTLE_HANDOFF_WINDOW_MAX_SECONDS} seconds.",
                code = "invalid_window",
            )
        }

        val log = engine.ensureMe7LogMap(Me7LogParser.LogType.KFVPDKSD)
        val wgdcSafety = Kfvpdksd.analyzeWgdcSafety(log)
        val maxWgdc = if (args.bool("filter_base_spring_wgdc", default = false)) 5.0 else null
        val smooth = args.bool("smooth_ramp", default = false)

        val held = ThrottleHandoff.held(log, (steady ?: pair).second.yAxis, maxWgdc)
        val throttleCol = engine.currentLogHeaderConfig().me7[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]
            ?: Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER.defaultHeader
        val maxStorableRatio = def.xAxis?.let(engine.binWriteGateway::encodableRange)?.endInclusive
        Kfvpdksd.ratioAxisProblem(held.ratios, baseMap.xAxis, throttleCol, maxStorableRatio, def.tableName)
            ?.let { return errorObj(it, code = "no_wot_ratio") }
        val maps = ThrottleHandoff.calculate(
            pair, steady, log, maxWgdc, window, pspvdkug, smooth, engine.binWriteGateway,
        ) { axis, values -> AgentSharedCalibrators.snapAxisToStored(engine, axis, values) }

        val dynamicName = if (ThrottleHandoff.isSteady(def)) ThrottleHandoff.KFVPDKSE else "KFVPDKSD"
        engine.pendingProposals[dynamicName] = def to maps.primary.map
        if (steady != null) engine.pendingProposals[ThrottleHandoff.KFVPDKSE] = steady.first to maps.steady!!.map
        val writes = listOfNotNull(
            (def to maps.primary.map).takeIf { changesStoredCells(engine.binWriteGateway, def, baseMap, it.second) },
            steady?.let { table ->
                (table.first to maps.steady!!.map)
                    .takeIf { changesStoredCells(engine.binWriteGateway, table.first, table.second, it.second) }
            },
        )
        // Nothing changed writes nothing.
        val writeRes = if ((apply || dryRun) && writes.isNotEmpty()) {
            engine.commitMultiTableBatch(writes, dryRun = dryRun)
        } else null
        // As on the page: a new window is kept with the draft once its write succeeded.
        val written = writeRes == null || writeRes["ok"]?.jsonPrimitive?.booleanOrNull == true
        // KFVPDKSE alone holds no window.
        if (apply && !dryRun && written && window != keptWindow && !ThrottleHandoff.isSteady(def) && draftCar != null &&
            engine.writableDraftBin()?.let(draftCar::isDraftBin) == true
        ) {
            engine.store.updateCar(draftCar.id) { it.copy(draftHandoffWindowSeconds = window) }
        }

        return okObj {
            put("calculator", "me7.kfvpdksd")
            put("map", def.tableName)
            steady?.let { put("steady_map", it.first.tableName) }
            put("window_s", num(window, 2))
            put("rescaled_ratio_axis", doubleArrayJson(maps.primary.map.xAxis, 3))
            put("unsampled_rpm_rows", JsonArray(maps.primary.keptRows.map { JsonPrimitive(baseMap.yAxis[it].toInt()) }))
            maps.tipInRows?.let {
                put("tip_in_rows", it.measured)
                put("rpm_rows", it.rows)
                it.note?.let { note -> put("tip_in_note", note) }
            }
            ThrottleHandoff.cwldrplsNote(ThrottleHandoff.readCwldrpls(engine.mapList))?.let { put("cwldrpls_note", it) }
            put("changed_maps", JsonArray(writes.map { JsonPrimitive(it.first.tableName) }))
            put("avg_wgdc_at_wot_pct", num(wgdcSafety.avgWgdcAtWot, 1))
            writeRes?.let { put("write_result", it) }
        }
    }

    private fun me7Wdkugdn(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val mapName = args.str("map_name")
        val address = args.str("address_hex")
        val wdkPair = engine.resolveMap(CalibrationMapSlot.WDKUGDN, mapName, address, "WDKUGDN")
            ?: throw engine.missingMap(CalibrationMapSlot.WDKUGDN, mapName ?: address)
        val kfwdkmsnPair = engine.resolveMap(CalibrationMapSlot.KFWDKMSN, fallbackSymbols = arrayOf("KFWDKMSN"))
            ?: throw engine.missingMap(CalibrationMapSlot.KFWDKMSN)
        val standalone = engine.activeCar() == null
        fun pressureMap(slot: CalibrationMapSlot) =
            engine.resolveMap(slot, fallbackSymbols = if (standalone) arrayOf(slot.name) else emptyArray())
                .also { if (it == null && engine.hasMapAssignment(slot)) throw engine.missingMap(slot) }
        val setup = WdkugdnSetup.resolve(
            engine.mapList, pressureMap(CalibrationMapSlot.KFURL), pressureMap(CalibrationMapSlot.KFPRG),
        )
        val refusals = setup.refusals + listOfNotNull(
            "KFURL is defined twice — select one in Setup".takeIf { setup.kfurlNeedsChoice },
            "KFPRG is defined twice — select one in Setup".takeIf { setup.kfprgNeedsChoice },
        )
        require(standalone || refusals.isEmpty()) { refusals.joinToString(" ") }
        val baseInputs = setup.inputs(wdkPair.second, kfwdkmsnPair.second, hack5120 = engine.hack5120)
            ?: throw IllegalArgumentException(
                "Could not resolve WDKUGDN inputs (KFURL, KFPRG, KUMSRL, KLAF, or compatible KFURL/KFPRG scale) from loaded BIN/definition."
            )
        val refPvdk = args.dbl("reference_pvdk_hpa") ?: baseInputs.referencePvdkHpa
        val inputs = Wdkugdn.Inputs(
            wdkugdn = baseInputs.wdkugdn,
            kfwdkmsn = baseInputs.kfwdkmsn,
            kfurl = baseInputs.kfurl,
            kfprg = baseInputs.kfprg,
            kumsrl = args.dbl("kumsrl") ?: baseInputs.kumsrl,
            klaf = args.dbl("klaf") ?: baseInputs.klaf,
            referencePvdkHpa = refPvdk,
        )

        val me7Headers = engine.currentLogHeaderConfig().me7
        val camColumn = me7Headers[Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER]
            ?: Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER.defaultHeader
        val parsedLogs = if (engine.loadedLogFiles.isNotEmpty()) {
            WdkugdnLogParser.parse(engine.loadedLogFiles, me7Headers)
        } else null
        val camAngles: List<Double?> = if (parsedLogs != null && parsedLogs.logs.isNotEmpty()) {
            WdkugdnCam.bin(wdkPair.second.xAxis.toList(), parsedLogs.logs, camColumn).angles
        } else {
            List(wdkPair.second.xAxis.size) { null }
        }

        return when (val res = Wdkugdn.calculate(inputs, camAngles)) {
            is Wdkugdn.Calculation.Refused -> errorObj(res.reason, code = "wdkugdn_refused")
            is Wdkugdn.Calculation.Done -> {
                engine.pendingProposals["WDKUGDN"] = wdkPair.first to res.map
                val writeRes = if (apply || dryRun) {
                    engine.commitOrPreviewBatch(wdkPair.first to res.map, wdkPair.second, dryRun = dryRun)
                } else null
                okObj {
                    put("calculator", "me7.wdkugdn")
                    put("map", wdkPair.first.tableName)
                    put("reference_pvdk_hpa", num(refPvdk, 1))
                    put("cam_logs_used", parsedLogs?.logs?.size ?: 0)
                    parsedLogs?.excludedNote(camColumn)?.let { put("excluded_logs_note", it) }
                    put("rpm_axis", doubleArrayJson(res.map.xAxis, 0))
                    put("suggested_wdkugdn", doubleArrayJson(res.map.zAxis.firstOrNull() ?: emptyArray(), 2))
                    writeRes?.let { put("write_result", it) }
                }
            }
        }
    }

    internal fun sharedLdrpid(
        engine: MxTAgentEngine,
        args: JsonObject,
        apply: Boolean,
        dryRun: Boolean,
        calculatorName: String = "me7.ldrpid",
    ): JsonObject {
        val kfldrlPair = engine.resolveMap(CalibrationMapSlot.KFLDRL, fallbackSymbols = arrayOf("KFLDRL"))
            ?: throw engine.missingMap(CalibrationMapSlot.KFLDRL)
        val kfldimxPair = engine.resolveMap(CalibrationMapSlot.KFLDIMX, fallbackSymbols = arrayOf("KFLDIMX"))
            ?: throw engine.missingMap(CalibrationMapSlot.KFLDIMX)
        val ecuModule = ecu.registry.EcuModules.forPlatform(engine.platform)
        (ecuModule.workflow.ldrpidWriteBlockedReason(kfldrlPair.first, kfldimxPair.first)
            ?: domain.model.ldrpid.BaseBoostRatio.refusal(engine.mapList))?.let {
            throw IllegalStateException(it)
        }
        require(engine.loadedLogFiles.isNotEmpty()) { "No log files loaded." }
        val drlStoredRpmOnX = domain.model.simulator.plant.EcuCalibrationSnapshot.isRpmOnXAxis(kfldrlPair.second)
        val imxStoredRpmOnX = domain.model.simulator.plant.EcuCalibrationSnapshot.isRpmOnXAxis(kfldimxPair.second)
        val kfldrlWorking = if (drlStoredRpmOnX) Map3d.transpose(kfldrlPair.second) else kfldrlPair.second
        val kfldimxWorking = if (imxStoredRpmOnX) Map3d.transpose(kfldimxPair.second) else kfldimxPair.second
        val imxPressureAxis = if (imxStoredRpmOnX) kfldimxPair.first.yAxis else kfldimxPair.first.xAxis

        val minThrottleAngle = args.dbl("min_throttle_pct")
            ?: engine.effectiveSettings()?.optimizer?.minThrottleAngle
            ?: 80.0
        val kfldimxSlope = domain.model.me7.Hack5120Mode.linearSlope(imxPressureAxis)
        val log = ecuModule.logs.parseLdrpidLogs(
            files = engine.loadedLogFiles,
            label = engine.loadedLogFiles.joinToString(", ") { it.name },
            kfldimxXSlope = kfldimxSlope,
            carIs5120 = engine.hack5120,
            headers = engine.currentLogHeaderConfig(),
            minThrottleAngle = minThrottleAngle,
        ).me7FormatValues
        val pooled = LdrpidTansCorrection.apply(log, minThrottleAngle = minThrottleAngle)
        val maxEncX = imxPressureAxis?.let { engine.binWriteGateway.encodableRange(it)?.endInclusive }
        val res = LdrpidCalculator.calculateWithCounts(
            pooled.values,
            kfldrlWorking,
            kfldimxWorking,
            storedLoad = { v ->
                if (imxPressureAxis != null && imxPressureAxis.address != 0 && imxPressureAxis.sizeBits > 0) {
                    runCatching { engine.binWriteGateway.storedValue(imxPressureAxis, v) }
                        .getOrNull()?.takeIf { it.isFinite() } ?: v
                } else v
            },
            wastegateSpringPsi = args.dbl("wastegate_spring_psi")?.times(BoostControlProposal.pressureUnitOf(log)),
            filterTransients = args.bool("filter_transients", default = true),
            allowExpandPastNative = args.bool("allow_expand_kfldimx_axis", default = true),
            maxEncodableX = maxEncX,
            minThrottleAngle = minThrottleAngle,
        )
        val diag = LdrpidCalculator.analyzeLogDiagnostics(
            log, res.kfldrl.yAxis, res.nonLinearSampleCounts, minThrottleAngle = minThrottleAngle
        )
        val outKfldrl = if (drlStoredRpmOnX) Map3d.transpose(res.kfldrl) else res.kfldrl
        val outKfldimx = if (imxStoredRpmOnX) Map3d.transpose(res.kfldimx) else res.kfldimx

        val writes = mutableListOf<Pair<TableDefinition, Map3d>>()
        val targets = args.strList("targets").map { it.uppercase(Locale.ROOT) }.ifEmpty { listOf("KFLDRL", "KFLDIMX") }
        if ("KFLDRL" in targets) writes += kfldrlPair.first to outKfldrl
        if ("KFLDIMX" in targets) writes += kfldimxPair.first to outKfldimx

        val writeRes = if (apply || dryRun) {
            engine.commitMultiTableBatch(writes, dryRun = dryRun)
        } else null
        if (writeRes == null || writeRes["ok"]?.jsonPrimitive?.booleanOrNull == true) {
            engine.pendingProposals["KFLDRL"] = kfldrlPair.first to outKfldrl
            engine.pendingProposals["KFLDIMX"] = kfldimxPair.first to outKfldimx
        }

        return okObj {
            put("calculator", calculatorName)
            put("corrected_to_20c", pooled.correctedTo20C)
            put("rows_without_tans", pooled.rowsWithoutTans)
            put("kfldrl_changed_cells", engine.summarizeMapDelta(kfldrlPair.second, outKfldrl).changedCells)
            put("kfldimx_changed_cells", engine.summarizeMapDelta(kfldimxPair.second, outKfldimx).changedCells)
            put("kfldimx_x_axis", doubleArrayJson(res.kfldimx.xAxis, 1))
            putJsonArray("diagnostics") {
                diag.take(12).forEach { row ->
                    addJsonObject {
                        put("rpm", num(row.rpm, 0))
                        put("samples", row.sampleCount)
                        put("measured_duty_cells", row.measuredDutyCells)
                        put("mean_abs_boost_err_mbar", num(row.averageAbsolutePressureErrorMbar, 1))
                        put("max_overshoot_mbar", num(row.maximumOvershootMbar, 1))
                        put("within_tolerance_pct", num(row.percentWithinTolerance, 1))
                    }
                }
            }
            writeRes?.let { put("write_result", it) }
        }
    }

    private fun me7Ldrpid(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject =
        sharedLdrpid(engine, args, apply, dryRun, calculatorName = "me7.ldrpid")

    private fun me7Map5120(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val v1 = args.dbl("v1") ?: 0.4
        val p1 = args.dbl("p1_hpa") ?: 200.0
        val v2 = args.dbl("v2") ?: 4.65
        val p2 = args.dbl("p2_hpa") ?: 4000.0
        val hack = args.bool("hack_5120", default = true)
        val res = MapSensorWizard.calculate(v1, p1, v2, p2, hack5120 = hack)
        val (gradPair, ofsPair) = MapSensorWizard.resolveDslDefinitions(engine.mapList)
        val writeRes = if ((apply || dryRun) && gradPair != null && ofsPair != null) {
            val (gradVal, ofsVal) = MapSensorWizard.writeValuesForDefinitions(res, gradPair.first, ofsPair.first)
            val gradMap = Map3d(gradPair.second).apply { zAxis[0][0] = gradVal }
            val ofsMap = Map3d(ofsPair.second).apply { zAxis[0][0] = ofsVal }
            engine.commitMultiTableBatch(listOf(gradPair.first to gradMap, ofsPair.first to ofsMap), dryRun = dryRun)
        } else null

        return okObj {
            put("calculator", "me7.map_5120")
            put("hack_5120", hack)
            put("physical_dslgrad_hpa_v", num(res.realSlopeHpaPerV, 3))
            put("physical_dslofs_hpa", num(res.realOffsetHpa, 3))
            put("ecu_dslgrad", num(res.ecuDslgradHpaPerV, 3))
            put("ecu_dslofs", num(res.ecuDslofsHpa, 3))
            put("dslgrad_map_found", gradPair?.first?.tableName)
            put("dslofs_map_found", ofsPair?.first?.tableName)
            put("warnings", JsonArray(res.warnings.map { JsonPrimitive(it) }))
            writeRes?.let { put("write_result", it) }
        }
    }

    private fun me7Fkkvs(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val mapName = args.str("map_name") ?: "FKKVS"
        val fkkvsPair = engine.findMap(mapName)
            ?: throw engine.mapNotFound(mapName)
        require(engine.loadedLogFiles.isNotEmpty()) { "Load ME7 logs before running FKKVS analysis." }
        val samples = FkkvsAnalyzer.loadMe7Files(engine.loadedLogFiles, engine.currentLogHeaderConfig())
        val res = FkkvsAnalyzer.analyze(
            samples = samples,
            baseFkkvs = FkkvsAnalyzer.onEcuTimes(fkkvsPair.first, fkkvsPair.second),
            minSamplesPerCell = args.int("min_samples") ?: 5,
            trimThresholdPercent = args.dbl("trim_threshold_pct") ?: 1.5,
            dampingFactor = args.dbl("damping") ?: 1.0,
        )
        val proposed = Map3d(fkkvsPair.second.xAxis, fkkvsPair.second.yAxis, res.proposedFkkvs.zAxis)
        engine.pendingProposals["FKKVS"] = fkkvsPair.first to proposed
        val delta = engine.summarizeMapDelta(fkkvsPair.second, proposed)
        val writeRes = if (apply || dryRun) {
            engine.commitOrPreviewBatch(fkkvsPair.first to proposed, fkkvsPair.second, dryRun = dryRun)
        } else null
        return okObj {
            put("calculator", "me7.fkkvs")
            put("samples_used", res.usedSamples)
            put("changed_cells", delta.changedCells)
            put("min_delta", num(delta.minDelta, 4))
            put("max_delta", num(delta.maxDelta, 4))
            put("warnings", JsonArray(res.warnings.map { JsonPrimitive(it) }))
            writeRes?.let { put("write_result", it) }
        }
    }

    /** KFTARX, KFTARXZK, LDIATA, FWFTBRTA and KFZWWLNM, from the ECU's own model and, when logs are loaded, what they show. */
    private fun me7IntakeTemp(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val logs = ecu.registry.EcuModules.forPlatform(engine.platform).logs
        require(logs.supportsConsumer(EcuLogAdapter.LogConsumer.INTAKE_TEMP)) { "intake_temp is for ME7 only; this is ${engine.platform}." }
        val peak = args.dbl("peak_load_pct")
        require(peak == null || peak in 50.0..480.0) { "peak_load_pct must be a load in percent, 50 to 480." }
        val physics = ecu.registry.EcuModules.forPlatform(engine.platform).physics
        val fueling = engine.effectiveSettings()?.primaryFueling
        val snapshot = EcuCalibrationSnapshot.fromMapList(
            mapList = engine.mapList,
            platform = engine.platform,
            label = engine.activeBinFile?.name ?: "Active BIN",
            binFile = engine.activeBinFile,
            displacementLiters = fueling?.let { data.profile.ProfileCatalog.totalDisplacement(it.displacement, it.numCylinders) } ?: physics.defaultDisplacementLiters,
            cylinders = fueling?.numCylinders ?: physics.defaultCylinders,
            hack5120 = engine.hack5120,
            selectedMaps = engine.mapAssignments()
        )
        val timing = engine.resolveMap(CalibrationMapSlot.KFZW, fallbackSymbols = arrayOf("KFZW"))
        val tables = IntakeTempTables.resolve(
            engine.mapList, timing, requireNotNull(engine.activeBinFile) { "Load a BIN first." }.readBytes(),
        )
        val rows = IntakeTempLogs.load(engine.loadedLogFiles, engine::hack5120Of, engine.currentLogHeaderConfig())
        val res = IntakeTempCalibrator.analyze(
            calibration = snapshot,
            tables = tables,
            rows = rows,
            peakLoadPct = peak,
            logged = intakeTempLogged(engine, rows, tables),
        ) { definition, value -> engine.binWriteGateway.storedValue(definition.zAxis, value) }
        requireNotNull(res.kftarx) { res.notes.first() }
        res.changed.forEach { engine.pendingProposals[it.definition.tableName] = it.definition to it.proposed }
        val writeRes = if ((apply || dryRun) && res.changed.isNotEmpty()) {
            engine.commitMultiTableBatch(res.changed.map { it.definition to it.proposed }, dryRun = dryRun)
        } else null
        return okObj {
            put("calculator", "me7.intake_temp")
            put("reference_iat_c", num(res.referenceC, 2))
            put("cold_iat_c", num(res.coldC, 2))
            put("peak_load_pct", num(res.peakLoadPct, 1))
            put("cold_full_pedal_samples", res.coldRows)
            putJsonArray("cold_requests") {
                res.requests.forEach { q ->
                    addJsonObject {
                        put("rpm", num(q.rpm, 0))
                        put("reference_load_pct", num(q.referenceLoadPct, 1))
                        put("reference_mbar", num(q.referencePressure, 0))
                        put("cold_load_pct", num(q.coldLoadPct, 1))
                        put("cold_mbar", num(q.coldPressure, 0))
                        put("proposed_cold_load_pct", num(q.proposedColdLoadPct, 1))
                        put("proposed_cold_mbar", num(q.proposedColdPressure, 0))
                        put("limited_by", q.limit.label)
                    }
                }
            }
            putJsonArray("tables") {
                res.tables.forEach { t ->
                    addJsonObject {
                        put("map", t.definition.tableName)
                        put("changed_cells", t.changedCells)
                        put("note", t.note)
                    }
                }
            }
            put("notes", JsonArray(res.notes.map { JsonPrimitive(it) }))
            writeRes?.let { put("write_result", it) }
        }
    }

    /**
     * The files the loaded logs were driven on: a log of one of the car's revisions on that one, any other on the file
     * on the car, which is what a draft was made from. So a run after a write takes nothing out again.
     */
    private fun intakeTempLogged(engine: MxTAgentEngine, rows: List<IntakeTempRow>, tables: IntakeTempTables): List<IntakeTempLogged> {
        val car = engine.activeCar()
        val byLog = car?.let { engine.logStore.listCar(it) }.orEmpty().flatMap { (revision, logs) ->
            logs.map { (it.file.absoluteFile.parent.orEmpty() to it.file.name) to revision }
        }.toMap()
        val onCar = car?.let {
            engine.activeDraft?.parent ?: engine.activeRevisionNumber ?: it.revisions.firstOrNull { r -> r.onTheCar }?.number
        }
        val definitions = listOfNotNull(
            tables.fwftbrta?.first, tables.kfzw?.first, tables.kfzwwlnm?.first, tables.fzwwlrln?.first,
        )
        return IntakeTempLogged.byFile(rows, tables, { byLog[it.tune to it.log] ?: onCar }) { revision ->
            val file = if (car != null && revision != null) engine.store.revisionBin(car.id, revision)
            else engine.baseBinFile ?: engine.activeBinFile
            file?.takeIf { it.isFile }?.let { bin ->
                runCatching { bin.inputStream().use { BinParser.parseToList(it, definitions) } }.getOrNull()
            }
        }
    }

    /** KFMI_UM, KFMIZUFIL and KFMIZUOF for the KFMIOP that is in the file, and KFZW_UM for its KFZWOP: it runs after those are written. */
    private fun me7TorqueMonitor(engine: MxTAgentEngine, apply: Boolean, dryRun: Boolean): JsonObject {
        val module = ecu.registry.EcuModules.forPlatform(engine.platform)
        require(module.workflow.capabilities.hasTorqueMonitor) { "torque_monitor is for ME7 only; this is ${engine.platform}." }
        val (definition, stored) = engine.resolveMap(CalibrationMapSlot.KFMIOP, fallbackSymbols = arrayOf("KFMIOP"))
            ?: throw engine.missingMap(CalibrationMapSlot.KFMIOP)
        module.workflow.kfmiopWriteBlockedReason(definition)?.let { throw IllegalStateException(it) }
        require(!definition.kpAddressNote) { AgentSharedCalibrators.KFMIOP_KP_REFUSAL }
        val optimal = engine.resolveMap(CalibrationMapSlot.KFZWOP, fallbackSymbols = arrayOf("KFZWOP"))
        if (optimal != null) AgentSharedCalibrators.requireTimingAxes(optimal.second, isKfzwop = true)
        val iop = module.physics.normalizeKfmiop(stored, definition)
        val torque = if (iop.xAxis.isEmpty() && iop.yAxis.isEmpty()) listOfNotNull(TorqueMonitor.checkOffset(engine.mapList))
            else TorqueMonitor.check(iop, engine.mapList) { engine.binWriteGateway.encodableRange(it.zAxis)?.endInclusive }
        val timing = TorqueMonitor.timing(listOfNotNull(optimal?.second, CamTiming.switched(optimal, engine.mapList)?.second), engine.mapList)
        val tables = torque + listOfNotNull(timing)
        require(tables.isNotEmpty()) { "This definition has none of ${MonitorMap.entries.joinToString()}." }
        val off = tables.filter { it.changedCells > 0 }
        (tables - off.toSet()).forEach { engine.pendingProposals.remove(it.definition.tableName) }
        off.forEach { engine.pendingProposals[it.definition.tableName] = it.definition to it.proposed }
        val writeRes = if ((apply || dryRun) && off.isNotEmpty()) {
            engine.commitMultiTableBatch(off.map { it.definition to it.proposed }, dryRun = dryRun)
        } else null
        return okObj {
            put("calculator", "me7.torque_monitor")
            putJsonArray("tables") {
                tables.forEach { t ->
                    addJsonObject {
                        put("map", t.definition.tableName)
                        put("changed_cells", t.changedCells)
                        put("note", t.note)
                    }
                }
            }
            writeRes?.let { put("write_result", it) }
        }
    }

    private fun me7ProtectionAudit(engine: MxTAgentEngine): JsonObject {
        val slot = CalibrationMapSlot.KFMIOP
        val selected = engine.resolveMap(slot, fallbackSymbols = arrayOf("KFMIOP"))
        val staged = engine.pendingProposals["KFMIOP"]?.takeIf {
            !engine.hasMapAssignment(slot) || it.first == selected?.first
        }
        val iop = (staged ?: selected)
            ?.also { require(!it.first.kpAddressNote) { AgentSharedCalibrators.KFMIOP_KP_REFUSAL } }?.second
        val kfmizufil = engine.findMap("KFMIZUFIL")?.second
        val audit = if (iop != null && kfmizufil != null) Me7ProtectionMaps.checkKfmizufil(iop, kfmizufil) else null
        return okObj {
            put("calculator", "me7.protection")
            putJsonArray("maps_present") {
                listOf("LDRXN", "LDRXNZK", "LAMFA", "TVUB", "TEMIN", "FKKVS", "KFMIZUFIL", "KFLBTS").forEach { n ->
                    if (engine.findMap(n) != null) add(n)
                }
            }
            if (audit != null) {
                putJsonObject("kfmizufil_audit") {
                    put("exceeded_cells", audit.exceededCellCount)
                    put("total_cells", audit.totalCells)
                    put("max_excess_pct", num(audit.maxExceedancePct, 2))
                    put("warning", audit.warning)
                }
            }
        }
    }
}
