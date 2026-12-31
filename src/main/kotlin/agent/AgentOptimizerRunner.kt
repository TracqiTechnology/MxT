package agent

import agent.AgentJson.bool
import agent.AgentJson.dbl
import agent.AgentJson.num
import agent.AgentJson.okObj
import agent.AgentJson.str
import agent.AgentJson.strList
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import domain.math.storedAtOrBelow
import domain.math.map.Map3d
import domain.model.ldrpid.BaseBoostRatio
import domain.model.optimizer.KfurlSolver
import domain.port.CalibrationMapSlot
import data.profile.ConfigurationProfile
import data.project.CarHardware
import data.project.withHardware
import domain.model.ldrpid.BoostControlProposal
import domain.model.ldrpid.BoostRunMaps
import domain.model.ldrpid.FileBoostRequest
import domain.model.ldrpid.FixedDutyRevision
import domain.model.ldrpid.IlimitMaps
import domain.model.ldrpid.KfldimxAxisConflict
import domain.model.ldrpid.kfldimxAxisConflicts
import domain.model.optimizer.MapDelta
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.PidGainOptimizer
import domain.model.platform.CalibrationPlatformService
import domain.session.readBoostIlimitChannelsWithFiles
import ecu.api.EcuLogAdapter
import ecu.shared.Me7StyleLogAdapter
import ecu.shared.OptimizerBoostMaps
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.Locale
import kotlin.math.abs

/**
 * 6-phase boost/load optimizer runner (`mxt_optimize`) for [MxTAgentEngine].
 * Delegates platform behavior to [ecu.registry.EcuModules] and binary encoding limits to
 * [MxTAgentEngine.binWriteGateway].
 */
internal object AgentOptimizerRunner {

    /** The strategy [value] asks for; null where it asks for none (not given, empty, or AUTO). */
    private fun requestedBoostMode(value: String?): OptimizerCalculator.BoostControlMode? =
        when (value?.uppercase(Locale.ROOT)) {
            null, "AUTO" -> null
            "FEED_FORWARD", "FEED_FORWARD_PRECONTROL", "KFLDRL" -> OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL
            "BOSCH", "BOSCH_LINEARIZED_PID", "KFLDIMX" -> OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID
            else -> throw IllegalArgumentException(
                "Unknown boost_control_mode \"$value\". Accepted: BOSCH, BOSCH_LINEARIZED_PID, KFLDIMX, " +
                    "FEED_FORWARD, FEED_FORWARD_PRECONTROL, KFLDRL."
            )
        }

    private fun boostRunWarning(engine: MxTAgentEngine, kfldrl: Pair<TableDefinition, Map3d>): String? {
        val car = engine.activeCar() ?: return null
        val draft = engine.activeDraft?.takeIf { it.binFile == engine.activeBinFile }
        val number = draft?.number ?: engine.activeRevisionNumber ?: return null
        val byNumber = car.revisions.associateBy { it.number }
        val openDefinitions = engine.openedDefinitions(car).normalized()
        val oscillationSpec = ecu.registry.EcuModules.forPlatform(engine.platform).workflow.oscillationRun
        val maps = BoostRunMaps.resolve(engine.mapList, kfldrl, engine.hack5120, oscillationSpec = oscillationSpec)
        val definitions = (listOfNotNull(maps.kfldrl.first, maps.cut?.table?.first) +
            maps.steadyGains?.definitions.orEmpty()).distinct()
        val open = FixedDutyRevision.Snapshot(number, draft?.parent ?: byNumber[number]?.parent, maps)
        val history = FixedDutyRevision.resolve(
            open = open,
            draft = draft != null,
            read = { parent ->
                val metadata = byNumber[parent] ?: return@resolve null
                if (car.definitionFor(parent)?.definitions?.normalized() != openDefinitions) return@resolve null
                val file = engine.store.revisionBin(car.id, parent)
                val tables = runCatching { file.inputStream().use { BinParser.parseToList(it, definitions) } }.getOrNull()
                    ?: return@resolve null
                val drl = tables.firstOrNull { it.first == maps.kfldrl.first } ?: return@resolve null
                if (tables.size != definitions.size) return@resolve null
                val parentScale = engine.store.platformOfRevision(car, metadata).hack5120
                FixedDutyRevision.Snapshot(
                    parent, metadata.parent,
                    BoostRunMaps.resolve(tables, drl, parentScale, oscillationSpec = oscillationSpec)
                )
            },
            limiterMax = { def -> engine.binWriteGateway.encodableRange(def.zAxis)?.endInclusive }
        )
        return history.refusal ?: history.caution(number)
    }

    internal data class OptimizerLogs(
        val parsed: EcuLogAdapter.ParsedOptimizerLogs,
        val hack5120: Boolean,
    )

    internal fun readOptimizerLogs(engine: MxTAgentEngine, minThrottleAngle: Double): OptimizerLogs {
        require(engine.loadedLogFiles.isNotEmpty()) { "No log files loaded." }
        val adapter = engine.ecuModule.logs
        val files = engine.loadedLogFiles
        val headers = engine.currentLogHeaderConfig()
        val parsed = if (adapter is Me7StyleLogAdapter) {
            adapter.parseOptimizerLogs(files, files.first().name, minThrottleAngle, { _, _ -> }, headers, engine::hack5120Of)
        } else {
            adapter.parseOptimizerLogs(files, files.first().name, minThrottleAngle, { _, _ -> }, headers)
        }
        return OptimizerLogs(
            parsed,
            CalibrationPlatformService.effectiveHack5120(engine.binaryPlatform, car = engine.hack5120 || parsed.normalizedFrom5120),
        )
    }

    fun optimize(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        val apply = args.bool("apply_to_draft", default = false)
        val dryRun = args.bool("dry_run", default = false)
        // Read before anything is analysed or written: a value that is not known must not fall back to another strategy.
        val requested = requestedBoostMode(args.str("boost_control_mode"))

        val ecuModule = engine.ecuModule
        val car = engine.activeCar()
        val hardware = car?.setup?.hardware
        val settings = engine.effectiveSettings(car)
        val setupOptimizer = settings?.optimizer
        val minThrottleAngle = args.dbl("min_throttle_pct") ?: setupOptimizer?.minThrottleAngle ?: 80.0
        val toleranceMbar = args.dbl("tolerance_mbar") ?: setupOptimizer?.mapToleranceMbar ?: 30.0
        val (parsedLogs, effectiveHack5120) = readOptimizerLogs(engine, minThrottleAngle)
        if (parsedLogs.fatalError != null) {
            throw IllegalStateException(parsedLogs.fatalError)
        }
        val rawMed17 = parsedLogs.rawMed17Values
        val logMap = parsedLogs.me7FormatValues

        val kfldrlPair = engine.resolveMap(CalibrationMapSlot.KFLDRL, fallbackSymbols = arrayOf("KFLDRL"))
        val kfldimxPair = engine.resolveMap(CalibrationMapSlot.KFLDIMX, fallbackSymbols = arrayOf("KFLDIMX"))
        val kfpbrkPair = engine.resolveMap(CalibrationMapSlot.KFPBRK, fallbackSymbols = arrayOf("KFPBRK"))
        val kfmiopPair = engine.resolveMap(CalibrationMapSlot.KFMIOP, fallbackSymbols = arrayOf("KFMIOP"))
        val kfmirlPair = engine.resolveMap(CalibrationMapSlot.KFMIRL, fallbackSymbols = arrayOf("KFMIRL"))
        val kfurlSetup = engine.resolveMap(CalibrationMapSlot.KFURL)
        val kfurlSelection = KfurlSolver.selectKfurl(engine.mapList, kfurlSetup)
        val kfurlWarning = "KFURL is defined twice — select one in Setup".takeIf {
            car != null && kfurlSetup == null && kfurlSelection.definedTwice
        }
        val kfurlPair = when {
            engine.hasMapAssignment(CalibrationMapSlot.KFURL) -> kfurlSetup
            kfurlWarning != null -> null
            else -> engine.resolveMap(CalibrationMapSlot.KFURL, fallbackSymbols = arrayOf("KFURL"))
        }
        val rawKfldrq0Pair = engine.resolveMap(CalibrationMapSlot.KFLDRQ0, fallbackSymbols = arrayOf("KFLDRQ0"))
        val rawKfldrq1Pair = engine.resolveMap(CalibrationMapSlot.KFLDRQ1, fallbackSymbols = arrayOf("KFLDRQ1"))
        val rawKfldrq2Pair = engine.resolveMap(CalibrationMapSlot.KFLDRQ2, fallbackSymbols = arrayOf("KFLDRQ2"))
        val norm = ecuModule.mapCatalog.normalizeOptimizerMaps(
            mapList = engine.mapList,
            kfldimxPair = kfldimxPair,
            kfurlPair = kfurlPair,
            kfldrq0Pair = rawKfldrq0Pair,
            kfldrq1Pair = rawKfldrq1Pair,
            kfldrq2Pair = rawKfldrq2Pair,
            hack5120 = effectiveHack5120,
            autoDetect5120FromBin = false,
            preferExplicitPairs = car != null,
            kfldrlPair = kfldrlPair,
        )
        val kfmiopMaxEncodable = kfmiopPair?.first?.let { engine.binWriteGateway.encodableRange(it.zAxis)?.endInclusive }

        // The strategy is the tuner's: this call's argument, else the car's saved choice, else Bosch PID. It is never
        // read off the maps (a KFLDIMX equal at every rpm only offers feed-forward).
        val saved = engine.activeCar()?.setup?.feedForward?.let {
            if (it) OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL
            else OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID
        }
        val boostMode = requested ?: saved ?: OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID
        val boostModeSource = when {
            requested != null -> "argument"
            saved != null -> "saved_choice"
            else -> "default"
        }
        var boost: BoostControlProposal.Inputs? = null
        var boostUnreadable: String? = null
        val drlPair = norm.kfldrlPair ?: kfldrlPair
        val imxPair = norm.kfldimxPair ?: kfldimxPair
        val boostTargets = setOf("KFLDRL", "KFLDIMX", "KFLDRQ0", "KFLDRQ1", "KFLDRQ2")
        val torqueTargets = setOf("KFMIOP", "KFMIRL")
        val wantedTargets = args.strList("targets").map { it.uppercase(Locale.ROOT) }.toSet()
        if (apply || dryRun) {
            listOf(
                CalibrationMapSlot.KFLDRL to drlPair, CalibrationMapSlot.KFLDIMX to imxPair,
                CalibrationMapSlot.KFPBRK to kfpbrkPair, CalibrationMapSlot.KFMIOP to kfmiopPair,
                CalibrationMapSlot.KFMIRL to kfmirlPair, CalibrationMapSlot.KFLDRQ0 to norm.kfldrq0.pair,
                CalibrationMapSlot.KFLDRQ1 to norm.kfldrq1.pair, CalibrationMapSlot.KFLDRQ2 to norm.kfldrq2.pair,
            ).firstOrNull { (slot, pair) -> pair == null && slot.name in wantedTargets && engine.hasMapAssignment(slot) }
                ?.let { throw engine.missingMap(it.first) }
        }
        val boostRefusal = ecuModule.workflow.ldrpidWriteBlockedReason(drlPair?.first, imxPair?.first)
            ?: BaseBoostRatio.refusal(engine.mapList)
        val torqueRefusal = kfmiopPair?.first?.let { def ->
            ecuModule.workflow.kfmiopWriteBlockedReason(def)
                ?: AgentSharedCalibrators.KFMIOP_KP_REFUSAL.takeIf { def.kpAddressNote }
        }
        val writtenRefusal = boostRefusal?.takeIf { wantedTargets.any { it in boostTargets } }
            ?: torqueRefusal?.takeIf { wantedTargets.any { it in torqueTargets } }
        if ((apply || dryRun) && writtenRefusal != null) throw IllegalStateException(writtenRefusal)

        val boostRunWarning = boostRefusal ?: drlPair?.let { boostRunWarning(engine, it) }
        if (boostRunWarning != null) {
            boostUnreadable = boostRunWarning
            engine.pendingProposals.keys.removeAll(boostTargets)
            engine.latestDeltas.keys.removeAll(boostTargets)
        }
        if (torqueRefusal != null) {
            engine.pendingProposals.keys.removeAll(torqueTargets)
            engine.latestDeltas.keys.removeAll(torqueTargets)
        }
        if (drlPair != null && imxPair != null && boostRunWarning == null) {
            // Boost Control's own parse, so the command and the page propose from the same rows.
            val rows = try {
                ecuModule.logs.parseLdrpidLogs(
                    files = engine.loadedLogFiles,
                    label = engine.loadedLogFiles.first().name,
                    emptyMessage = null,
                    kfldimxXSlope = BoostControlProposal.loadAxisSlope(imxPair),
                    carIs5120 = engine.hack5120,
                    onProgress = { _, _ -> },
                    headers = engine.currentLogHeaderConfig(),
                    minThrottleAngle = minThrottleAngle,
                )
            } catch (e: IllegalArgumentException) {
                boostUnreadable = e.message
                null
            }
            boost = rows?.let {
                val ilimitMaps = IlimitMaps.resolve(engine.mapList)
                val ilimitRead = readBoostIlimitChannelsWithFiles(
                    engine.platform, engine.loadedLogFiles, engine.currentLogHeaderConfig(),
                )
                val pressureUnit = BoostControlProposal.pressureUnitOf(it.me7FormatValues)
                val maxFileRequestMbar = FileBoostRequest.maxRelativeMbar(
                    platform = engine.platform,
                    tables = engine.mapList,
                    selectedMaps = engine.mapAssignments(),
                    hack5120 = engine.hack5120,
                    pressureUnit = pressureUnit,
                )
                BoostControlProposal.inputs(
                    values = it.me7FormatValues,
                    kfldrl = drlPair.second,
                    kfldimx = imxPair,
                    gateway = engine.binWriteGateway,
                    ilimitMaps = ilimitMaps,
                    ilimitChannels = ilimitRead.channels,
                    maxFileRequestMbar = maxFileRequestMbar,
                )
            }
        }
        val result = requireNotNull(
            ecuModule.optimizer.analyze(
                ecu.api.EcuOptimizerAdapter.AnalysisRequest(
                    values = logMap,
                    rawMed17Values = rawMed17,
                    kfldrlMap = norm.kfldrlForAnalysis ?: kfldrlPair?.second,
                    kfldimxMap = norm.kfldimxForAnalysis,
                    kfpbrkMap = kfpbrkPair?.second,
                    kfmiopMap = kfmiopPair?.second?.takeIf { torqueRefusal == null },
                    kfmiopDefinition = kfmiopPair?.first?.takeIf { torqueRefusal == null },
                    kfmirlMap = kfmirlPair?.second?.takeIf { torqueRefusal == null },
                    kfmirlDefinition = kfmirlPair?.first?.takeIf { torqueRefusal == null },
                    ldrxnTarget = args.dbl("ldrxn_target") ?: 191.0,
                    toleranceMbar = toleranceMbar,
                    minThrottleAngle = minThrottleAngle,
                    kfldimxOverheadPercent = args.dbl("kfldimx_overhead_pct") ?: 8.0,
                    kfurlMap = norm.kfurlForAnalysis,
                    kfldrq0Map = norm.kfldrq0.forAnalysis,
                    kfldrq1Map = norm.kfldrq1.forAnalysis,
                    kfldrq2Map = norm.kfldrq2.forAnalysis,
                    kfmiopMaxEncodable = kfmiopMaxEncodable,
                    kfldrq0MaxEncodable = norm.kfldrq0.pair?.first?.let {
                        engine.binWriteGateway.encodableRange(it.zAxis)?.endInclusive?.times(norm.kfldrq0.zScale)
                    },
                    kfldrq1MaxEncodable = norm.kfldrq1.pair?.first?.let {
                        engine.binWriteGateway.encodableRange(it.zAxis)?.endInclusive?.times(norm.kfldrq1.zScale)
                    },
                    kfldrq2MaxEncodable = norm.kfldrq2.pair?.first?.let {
                        engine.binWriteGateway.encodableRange(it.zAxis)?.endInclusive?.times(norm.kfldrq2.zScale)
                    },
                    boostControlMode = boostMode,
                    kfldimxFromSteadyDuty = args.bool("kfldimx_from_steady_duty"),
                    invertThroughKfldrl = args.bool("invert_through_kfldrl"),
                    boost = boost,
                    boostUnreadable = boostUnreadable,
                    directInjectorFlowCcMin = (settings ?: ConfigurationProfile().takeIf { hardware != null && hardware != CarHardware() })
                        ?.withHardware(hardware ?: CarHardware())?.dualInjection?.directInjectorFlowRateCcMin,
                    allTables = engine.mapList,
                )
            )
        ) { "Optimizer is not supported for ECU platform ${engine.platform.name}" }

        val stagedDeltas = mutableMapOf<String, Pair<TableDefinition, MapDelta>>()
        val stagedWriteMaps = mutableMapOf<String, Map3d>()
        val proposedWrites = mutableListOf<Pair<TableDefinition, Map3d>>()
        val stagedProposals = mutableMapOf<String, Pair<TableDefinition, Map3d>>()
        fun registerDelta(name: String, pair: Pair<TableDefinition, Map3d>?, delta: MapDelta?) {
            if (pair == null || delta == null || delta.cellsWithData <= 0) return
            stagedDeltas[name] = pair.first to delta
            val writeMap = when (name) {
                "KFMIOP" -> ecuModule.physics.denormalizeKfmiopForWrite(delta.suggested, pair.first)
                "KFMIRL" -> ecuModule.physics.denormalizeKfmirlForWrite(delta.suggested, pair.first)
                "KFLDRL" -> norm.kfldrlWriteDenormalize(delta.suggested)
                "KFLDIMX" -> norm.kfldimxWriteDenormalize(delta.suggested)
                else -> delta.suggested
            }
            stagedWriteMaps[name] = writeMap
            stagedProposals[name] = pair.first to if (name == "KFLDIMX" || name == "KFMIRL" || name == "KFLDRL") writeMap else delta.suggested
            if (wantedTargets.isEmpty() || name in wantedTargets) {
                proposedWrites += pair.first to writeMap
            }
        }
        if (boostRunWarning == null) {
            registerDelta("KFLDRL", norm.kfldrlPair ?: kfldrlPair, result.suggestedMaps.kfldrl)
            registerDelta("KFLDIMX", norm.kfldimxPair ?: kfldimxPair, result.suggestedMaps.kfldimx)
        }
        registerDelta("KFPBRK", kfpbrkPair, result.suggestedMaps.kfpbrk)
        if (torqueRefusal == null) {
            registerDelta("KFMIOP", kfmiopPair, result.suggestedMaps.kfmiop)
            registerDelta("KFMIRL", kfmirlPair, result.suggestedMaps.kfmirl)
        }
        if (boostRunWarning == null) {
            result.pidOptimization?.let { pid ->
                fun registerPid(
                    name: String,
                    pidNorm: ecu.api.EcuMapCatalog.NormalizedPidMap,
                    suggested: Map3d?,
                    upperLimits: Map3d? = null,
                ) {
                    val pair = pidNorm.pair
                    if (pair == null || suggested == null) return
                    var denormFull = pidNorm.writeDenormalize(suggested)
                    val axis = pair.first.zAxis
                    // The D gain is held at or below 0.6 of the P gain, so it is never stored upwards.
                    if (name == "KFLDRQ2") {
                        denormFull = Map3d(denormFull.xAxis, denormFull.yAxis, denormFull.zAxis.map { row ->
                            Array(row.size) { c -> storedAtOrBelow(axis, row[c]) { engine.binWriteGateway.storedValue(axis, it) } }
                        }.toTypedArray())
                    } else if (name == "KFLDRQ1") {
                        val denormLimits = upperLimits?.let(pidNorm.writeDenormalize)
                        denormFull = PidGainOptimizer.storeWithUpperLimits(
                            axis = axis,
                            suggested = denormFull,
                            upperLimits = denormLimits,
                        ) { engine.binWriteGateway.storedValue(axis, it) }
                    }
                    stagedProposals[name] = pair.first to denormFull
                    if (name in wantedTargets) {
                        proposedWrites += pair.first to Map3d(emptyArray(), emptyArray(), denormFull.zAxis)
                    }
                }
                registerPid("KFLDRQ0", norm.kfldrq0, pid.suggestedKfldrq0)
                registerPid("KFLDRQ1", norm.kfldrq1, pid.suggestedKfldrq1, pid.kfldrq1UpperLimits)
                registerPid("KFLDRQ2", norm.kfldrq2, pid.suggestedKfldrq2)
            }
        }

        val writeRes = if ((apply || dryRun) && proposedWrites.isNotEmpty()) {
            engine.commitMultiTableBatch(proposedWrites, dryRun = dryRun)
        } else null
        if (writeRes == null || writeRes["ok"]?.jsonPrimitive?.booleanOrNull == true) {
            engine.latestDeltas.clear()
            engine.latestDeltas.putAll(stagedDeltas)
            engine.pendingProposals.putAll(stagedProposals)
        }

        val meanAbsBoostErr = result.pressureErrors.map { abs(it.second) }.takeIf { it.isNotEmpty() }?.average()
        val maxAbsBoostErr = result.pressureErrors.maxOfOrNull { abs(it.second) }
        val meanAbsLoadErr = result.loadErrors.map { abs(it.second) }.takeIf { it.isNotEmpty() }?.average()
        val chain = result.chainDiagnosis
        // The proposal bins on KFLDIMX's own axis, the app's default; another definition can read its words otherwise.
        val axisWarnings = imxPair?.takeIf { boost != null && boostMode == OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID }
            ?.let { kfldimxAxisConflicts(engine.mapList, it) }.orEmpty()
            .map {
                "WARNING: ${it.notice} KFLDIMX is binned on its own axis, " +
                    "${KfldimxAxisConflict.range(it.ownReading)} ${it.unit}."
            }
        return okObj {
            put("platform", engine.platform.name)
            put("boost_control_mode", result.boostControlMode.name)
            put("boost_control_mode_source", boostModeSource)
            put("detected_boost_control_mode", result.detectedBoostControlMode.name)
            result.kfldimxNote?.let { put("kfldimx_note", it) }
            put("wot_samples", result.wotEntries.size)
            put("pulls_detected", result.pulls.size)
            put("mean_abs_boost_error_mbar", num(meanAbsBoostErr, 1))
            put("max_boost_error_mbar", num(maxAbsBoostErr, 1))
            put("mean_abs_load_error_pct", num(meanAbsLoadErr, 1))
            put("dominant_error", chain.dominantError.name)
            put("on_target_pct", num(chain.onTargetPercent, 1))
            put("boost_shortfall_pct", num(chain.boostShortfallPercent, 1))
            put("torque_capped_pct", num(chain.torqueCappedPercent, 1))
            putJsonArray("suggested_maps") {
                stagedDeltas.forEach { (name, pair) ->
                    val (_, delta) = pair
                    addJsonObject {
                        put("map", name)
                        put("cells_with_data", delta.cellsWithData)
                        put("total_cells", delta.totalCells)
                        put("avg_samples_per_cell", num(delta.avgSamplesPerModifiedCell, 1))
                        stagedWriteMaps[name]?.let { wm ->
                            putJsonArray("suggested_values") {
                                wm.zAxis.forEach { row ->
                                    add(JsonArray(row.map { v -> num(v, 4) }))
                                }
                            }
                        }
                    }
                }
            }
            put("recommendations", JsonArray(chain.recommendations.map { JsonPrimitive(it) }))
            // Without a linearizable rpm row neither boost map is proposed; the steady duty is there on request.
            val boostWarnings = listOfNotNull(
                "WARNING: Nothing is proposed for KFLDRL and KFLDIMX: no rpm row of these logs could be linearized. " +
                    "kfldimx_from_steady_duty takes KFLDIMX from the steady duty instead."
            ).takeIf { result.kfldrlRefusal == OptimizerBoostMaps.NO_LINEARIZABLE_ROW }.orEmpty()
            val logWarning = parsedLogs.warning?.takeIf { it.isNotBlank() }
            val warnings = result.warnings + boostWarnings + axisWarnings + listOfNotNull(boostRunWarning, torqueRefusal, kfurlWarning, logWarning)
            put("warnings", JsonArray(warnings.distinct().map { JsonPrimitive(it) }))
            writeRes?.let { put("write_result", it) }
        }
    }
}
