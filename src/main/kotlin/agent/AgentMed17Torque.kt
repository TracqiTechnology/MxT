package agent

import agent.AgentJson.bool
import agent.AgentJson.dbl
import agent.AgentJson.doubleArrayJson
import agent.AgentJson.matrixJson
import agent.AgentJson.num
import agent.AgentJson.okObj
import data.parser.xdf.TableDefinition
import domain.math.RescaleAxis
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.math.AxisRescaler
import domain.model.kfmiop.Kfmiop
import domain.model.kfmirl.KfmirlInverse
import domain.model.med17.torque.Med17TorqueAxes
import domain.model.med17.torque.Med17TorqueMaps
import domain.model.med17.torque.Med17TorqueMonitorSource
import domain.model.med17.torque.Med17TorquePlanner
import domain.model.platform.PlatformPair
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.port.CalibrationState
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.Locale

internal object AgentMed17Torque {
    fun requireMaxLoadArguments(args: JsonObject) {
        val obsolete = listOf("target_map_mbar", "target_boost_mbar", "max_map_mbar", "max_boost_mbar", "target_mdnorm_nm")
            .filter(args::containsKey)
        require(obsolete.isEmpty()) { "MED17 KFMIOP takes target_max_load (%). Remove ${obsolete.joinToString()}." }
    }

    fun calculate(
        engine: MxTAgentEngine,
        args: JsonObject,
        primary: Pair<TableDefinition, Map3d>,
        apply: Boolean,
        dryRun: Boolean,
    ): JsonObject {
        val (definition, original) = primary
        val module = engine.ecuModule
        val physics = module.physics
        val gateway = engine.binWriteGateway
        val iop = physics.normalizeKfmiop(original, definition)
        val fileLoad = requireNotNull(Med17TorquePlanner.fileMaximum(iop)) { "KFMIOP has no Max Load" }
        val scalar = iop.xAxis.isEmpty()
        fun clearTorqueProposals() {
            engine.pendingProposals.remove("KFMIOP")
            engine.pendingProposals.remove("KFMIRL")
            engine.pendingProposals.remove("MDNORM")
        }
        val target = runCatching {
            val requested = if ("target_max_load" in args) args.dbl("target_max_load") else fileLoad
            Med17TorquePlanner.storableMaxLoad(definition, iop, physics.isKfmiopStoredRpmOnX(definition), requested, gateway)
        }.onFailure { clearTorqueProposals() }.getOrThrow()
        val cal = CalibrationState(
            tables = engine.mapList, tableDefinitions = engine.definitionsInBin, binFile = engine.activeBinFile,
            axisFamilies = engine.axisFamilies,
            platformPair = engine.resolvedPlatform?.pair ?: PlatformPair(engine.binaryPlatform, engine.binaryPlatform),
        )
        val fileMdnorm = Kfmiop.findMdnormMap(cal.tables)?.second?.zAxis?.single()?.single()
        val targetMdnorm = runCatching {
            Med17TorquePlanner.normalizationTarget(Med17TorqueMaps.normalization(cal.tables), fileLoad, target, gateway)
        }.onFailure { clearTorqueProposals() }.getOrThrow()
        val maxChanged = target != fileLoad
        val mdnormChanged = targetMdnorm != fileMdnorm
        val targetRpm = args.dbl("target_max_rpm")
            ?.takeIf { !scalar && iop.yAxis.size >= 2 && it > iop.yAxis.first() && it != iop.yAxis.last() }
        val unsnapped = when {
            !maxChanged -> iop
            scalar -> Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(target)))
            else -> {
                val scale = if (targetMdnorm != null && fileMdnorm != null) fileMdnorm / targetMdnorm else 1.0
                requireNotNull(Kfmiop.calculateKfmiop(iop, Kfmiop.fullTorqueLoad(iop), target, scale)) {
                    "Refusing to write '${definition.tableName}': KFMIOP cannot be rescaled"
                }.outputKfmiop
            }
        }
        val rescaled = if (targetRpm != null) {
            val rpmAxis = if (physics.isKfmiopStoredRpmOnX(definition)) definition.xAxis else definition.yAxis
            val breakpoints = AgentSharedCalibrators.snapAxisToStored(engine, rpmAxis, RescaleAxis.rescaleAxis(iop.yAxis, targetRpm))
            AxisRescaler.rescaleMap(unsnapped, newYAxis = breakpoints).rescaledMap
        } else unsnapped
        val zMax = gateway.encodableRange(definition.zAxis)?.endInclusive
        val cap = zMax?.takeUnless { scalar || !maxChanged && targetRpm == null }
            ?.let { Kfmiop.capSingleCountAtMaximum(rescaled, it) }
        val capNotice = cap?.maxExceededValue?.let { value ->
            val peak = "%.3f".format(Locale.ROOT, value).trimEnd('0').trimEnd('.')
            val limit = "%.3f".format(Locale.ROOT, zMax)
            if (cap.withinSingleCount) {
                "${cap.aboveMaxCount} cell(s) at $peak% written as $limit%, the ${definition.zAxis.sizeBits}-bit maximum"
            } else {
                "${cap.aboveMaxCount} cell(s) peak at $peak%, outside the ${definition.zAxis.sizeBits}-bit range ending at $limit%. Reduce Max Load."
            }
        }
        if (cap?.withinSingleCount == false) {
            clearTorqueProposals()
            val warning = capNotice ?: "KFMIOP has non-finite torque values."
            require(!apply && !dryRun) { "Refusing to write '${definition.tableName}': $warning" }
            return okObj {
                put("calculator", "kfmiop")
                put("encodable_overflow_warning", warning)
            }
        }
        val iopAfter = cap?.writableMap ?: rescaled
        val storedIop = Kfmiop.asStored(
            physics.denormalizeKfmiopForWrite(iopAfter, definition), definition, gateway::storedValue,
        )
        val normalizedIop = physics.normalizeKfmiop(storedIop, definition)
        val originalInverse = engine.resolveMap(CalibrationMapSlot.KFMIRL, fallbackSymbols = arrayOf("KFMIRL"))
            ?.takeUnless { definition.kpAddressNote || it.first.kpAddressNote }
        val normalizedInverse = originalInverse?.let { physics.normalizeKfmirl(it.second, it.first) }
        val newInverse = if (normalizedInverse != null && !scalar && (maxChanged || targetRpm != null)) {
            val sharedRpm = normalizedIop.yAxis.takeIf { it.size == normalizedInverse.yAxis.size }
            val basis = if (sharedRpm != null && !sharedRpm.contentEquals(normalizedInverse.yAxis)) {
                AxisRescaler.rescaleMap(normalizedInverse, newYAxis = sharedRpm).rescaledMap
            } else normalizedInverse
            val generated = KfmirlInverse.calculate(normalizedIop, basis)
            if (maxChanged) {
                Med17TorquePlanner.limitGeneratedInverse(originalInverse.first, basis, generated, normalizedIop, target, gateway)
            } else generated
        } else normalizedInverse
        val inverse = originalInverse?.let { (def, _) ->
            def to Kfmiop.asStored(physics.denormalizeKfmirlForWrite(checkNotNull(newInverse), def), def, gateway::storedValue)
        }
        val monitorShort = fileMdnorm != null &&
            (Med17TorquePlanner.monitorNormalization(cal.tables, gateway) ?: fileMdnorm) < fileMdnorm
        val monitor = (mdnormChanged || monitorShort) && args.bool("include_monitor", default = mdnormChanged)
        val monitorSource = if (monitor) Med17TorqueMonitorSource.find(cal) else null
        val followers = runCatching {
            Med17TorquePlanner.followers(
                cal.tables, normalizedIop.takeUnless { scalar }, target, maxChanged, targetMdnorm,
                inverse?.let { physics.normalizeKfmirl(it.second, it.first).xAxis.lastOrNull() },
                monitor, monitorSource?.optimum, gateway,
            )
        }.onFailure { clearTorqueProposals() }.getOrThrow()
        val ignition = engine.defaultKfzwSwitchMaps(original) ?: run {
            val slot = CalibrationMapSlot.KFZW
            val selected = engine.resolveMap(slot, fallbackSymbols = arrayOf("KFZW"))
            if (selected == null && engine.hasMapAssignment(slot) && (apply || dryRun) &&
                args.bool("include_ignition", default = false)
            ) throw engine.missingMap(slot)
            listOfNotNull(selected)
        }
        val rows = Med17TorqueAxes.rows(module.workflow.range, cal, ignition)
        val axes = Med17TorqueAxes.plan(
            rows, cal, target, args.bool("include_ignition", default = rows.ignitionDefault(fileLoad, target)),
            args.bool("include_lambda_target", default = false), emptyMap(), gateway,
        )
        axes.refusal?.let {
            clearTorqueProposals()
            throw IllegalArgumentException(it)
        }
        val explicit = buildList {
            if (storedIop != original) add(definition to storedIop)
            if (inverse != null && inverse.second != originalInverse.second) add(inverse)
            addAll(followers.writes)
            addAll(axes.anchors)
        }.distinctBy { it.first.zAxis.address }
        val writeResult = if ((apply || dryRun) && explicit.isNotEmpty()) {
            val plan = SharedAxisWritePlanner.planBatchWithSiblings(
                tableDefinitions = cal.definitionsInBin + listOfNotNull(monitorSource?.extraSource?.first),
                tables = cal.tables + listOfNotNull(monitorSource?.extraSource), binFile = cal.binFile, writes = explicit,
                families = monitorSource?.families ?: cal.axisFamilies, along = axes::along, checkBatch = gateway::checkBatch,
            )
            AgentMapWriteService.commitMultiTableBatch(engine, explicit, dryRun, preparedPlan = plan)
        } else null
        if (writeResult == null || writeResult["ok"]?.jsonPrimitive?.booleanOrNull == true) {
            engine.pendingProposals["KFMIOP"] = definition to storedIop
            inverse?.let { engine.pendingProposals["KFMIRL"] = it }
        }
        return okObj {
            put("calculator", "kfmiop")
            put("map", definition.tableName)
            put("is_scalar", scalar)
            put("file_max_load_pct", num(fileLoad, 2))
            put("target_max_load_pct", num(target, 2))
            if (scalar) {
                put("current_scalar_load_pct", num(fileLoad, 2))
                put("target_scalar_load_pct", num(target, 2))
            } else {
                put("rescaled_load_axis", doubleArrayJson(normalizedIop.xAxis, 2))
                put("rpm_axis", doubleArrayJson(normalizedIop.yAxis, 0))
                if (args.bool("include_map", default = false)) put("z_values", matrixJson(normalizedIop.zAxis, 2))
            }
            fileMdnorm?.let { put("current_mdnorm_nm", num(it, 2)) }
            targetMdnorm?.let { put("target_mdnorm_nm", num(it, 2)) }
            capNotice?.let { put("at_maximum_notice", it) }
            putJsonArray("missing_maps") { followers.missing.forEach { add(it) } }
            if (followers.monitorOffsetHeldCells > 0) put("offset_cells_held_at_limit", followers.monitorOffsetHeldCells)
            writeResult?.let { put("write_result", it) }
        }
    }
}
