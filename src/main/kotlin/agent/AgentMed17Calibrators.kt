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
import data.contract.Med17LogFileContract.Header
import data.parser.bin.BinParser
import data.parser.med17log.Med17LogParser
import data.parser.xdf.TableDefinition
import data.profile.ConfigurationProfile
import data.project.CarHardware
import data.project.withHardware
import data.writer.SharedAxisBatch
import domain.math.map.Map3d
import domain.model.calibration.MapSlotResolver
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.model.fueltrim.FuelTrimAxes
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.fueltrim.FuelTrimSettings
import domain.model.injector.InjectorScalingSolver
import domain.model.injector.InjectorSpec
import domain.model.krkte.KrkteCalculator
import domain.model.med17.rows.BlendCurve
import domain.model.med17.rows.BlendKind
import domain.model.med17.rows.Ds1BlendCurves
import domain.model.med17.rows.FuelWeights
import domain.model.med17.rows.Med17LogRow
import domain.model.med17.rows.Med17RowWeights
import domain.model.med17.switches.Med17FuelBank
import domain.model.med17.switches.Med17FuelSwitchSelection
import domain.model.platform.PlatformPair
import domain.model.pfi.FuelRailDiagnostics
import domain.model.pfi.InjectionPressureContext
import domain.model.pfi.Med17InjectorCalculator
import domain.model.pfi.PfiShareCalculator
import domain.model.pfi.PressureCompensationMode
import domain.model.presets.FuelPresets
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.port.BinWriteGateway
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.session.analyzeFuelTrimData
import domain.session.carryFuelTrimOntoDraftAxes
import domain.session.formatInjectorInput
import domain.model.krkte.krkateValue
import domain.session.injectorSharedBytesRefusal
import domain.session.normalizeReferenceGdiPressureBar
import domain.session.planFuelTrim
import domain.session.planPfiShareWriteBatch
import ecu.api.MapWriteTargetPolicy
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Bosch MED17 / DS1 calibration calculators (`fuel_trim`, `dual_injection`, `krkate`/`krkte`,
 * `ldrpid`, plus shared torque / ignition / pressure-load calculators via [AgentSharedCalibrators]).
 */
internal object AgentMed17Calibrators {

    fun calibrateMed17(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        val calc = args.reqStr("calculator").lowercase(Locale.ROOT)
        val takesMap = calc in setOf("krkate", "krkte", "kfmiop", "kfmirl", "kfzw", "kfzwop") ||
            calc in setOf("dual_injection", "pfi_split") && args.str("sub_action").equals("scale_injector", ignoreCase = true)
        if (!args.str("address_hex").isNullOrBlank()) {
            require(takesMap) { "address_hex is not used by this calculator." }
        }
        if (!args.str("map_name").isNullOrBlank()) {
            require(takesMap) { "map_name is not used by this calculator." }
        }
        val apply = args.bool("apply_to_draft", default = false)
        val dryRun = args.bool("dry_run", default = false)

        return when (calc) {
            "fuel_trim" -> med17FuelTrim(engine, args, apply, dryRun)
            "dual_injection", "pfi_split" -> med17DualInjection(engine, args, apply, dryRun)
            "krkate", "krkte" -> med17Krkate(engine, args, apply, dryRun)
            "ldrpid" -> AgentMe7Calibrators.sharedLdrpid(engine, args, apply, dryRun, calculatorName = "med17.ldrpid")
            "kfmiop" -> AgentSharedCalibrators.calcKfmiop(engine, args, apply, dryRun)
            "kfmirl" -> AgentSharedCalibrators.calcKfmirl(engine, args, apply, dryRun)
            "kfzw", "kfzwop" -> AgentSharedCalibrators.calcKfzw(engine, args, calc == "kfzwop", apply, dryRun)
            "plsol" -> AgentSharedCalibrators.calcPlsol(engine, args)
            else -> errorObj(
                "Unknown MED17 calculator '$calc'. Use: fuel_trim, dual_injection, krkate, ldrpid, kfmiop, kfmirl, kfzw, kfzwop, plsol"
            )
        }
    }

    private enum class RequestedFuelKind {
        GASOLINE,
        E85,
        E100;

        /** Which DS1 fuel tables naming the fuel asks for: its own, whatever the blend curve gives at its content. */
        val bankEthanolPct: Double get() = if (this == GASOLINE) 0.0 else 100.0
    }

    /** A numeric share for ranking banks. Unknown row weights still count in full for each bank. */
    private fun ethanolShare(row: Med17LogRow, curve: BlendCurve?): Double? {
        val weights = Med17RowWeights.fuelWeights(BlendKind.FUEL, row, curve)
        return if (weights.source != FuelWeights.Source.UNKNOWN) weights.ethanol
        else row.ethanolPct.takeIf { it in 0.0..100.0 }?.div(100.0)
    }

    /** The ethanol share of the picked switches' logs, including rows that did not log a switch. */
    private fun loggedEthanolShare(logData: Map<Header, List<Double>>, curve: BlendCurve?, switches: Set<Int>?): Double? {
        val throttle = logData[Header.THROTTLE_PLATE_ANGLE_HEADER]
        val rows = Med17LogRow.rows(logData).mapIndexed { i, row -> i to row }.filter { (_, row) ->
            val logged = Med17RowWeights.mapSwitch(row)
            switches == null || logged == null || logged in switches
        }
        val wide = rows.filter { (i, _) -> (throttle?.getOrNull(i) ?: Double.NaN) >= 80.0 }
        val shares = wide.ifEmpty { rows }.mapNotNull { (_, row) -> ethanolShare(row, curve) }
        return shares.takeIf { it.isNotEmpty() }?.average()
    }

    private fun parseRequestedFuelKind(raw: String?): Result<RequestedFuelKind?> {
        val norm = raw?.trim()?.takeIf { it.isNotEmpty() }?.uppercase(Locale.ROOT) ?: return Result.success(null)
        return when (norm) {
            "GASOLINE", "E0" -> Result.success(RequestedFuelKind.GASOLINE)
            "E85" -> Result.success(RequestedFuelKind.E85)
            "ETHANOL", "E100" -> Result.success(RequestedFuelKind.E100)
            else -> Result.failure(
                IllegalArgumentException("Unsupported fuel_type '$raw'. Use GASOLINE (E0), E85, or ETHANOL (E100).")
            )
        }
    }

    private fun nativeInjectorTargets(
        engine: MxTAgentEngine,
        args: JsonObject,
        isGdi: Boolean,
        nativeTables: List<Pair<TableDefinition, Map3d>>,
        allowSymbolFallback: Boolean,
    ): List<Pair<TableDefinition, Map3d>> {
        val slot = if (isGdi) CalibrationMapSlot.KRKTE_GDI else CalibrationMapSlot.KRKTE_PFI
        val name = args.str("map_name")?.takeUnless { it.isBlank() }
        val address = args.str("address_hex")?.takeUnless { it.isBlank() }
        if (name != null || address != null) {
            return listOf(engine.resolveMap(slot, name, address) ?: throw engine.missingMap(slot, name ?: address))
        }
        if (engine.hasMapAssignment(slot)) {
            return listOfNotNull(engine.resolveMap(slot, reportUnavailable = true) ?: nativeTables.firstOrNull())
        }
        if (!allowSymbolFallback) return nativeTables
        return nativeTables.ifEmpty {
            listOfNotNull(engine.resolveMap(slot, fallbackSymbols = arrayOf(if (isGdi) "KRKATE" else "KRKATEPFI")))
        }
    }

    private fun med17Krkate(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val ecuModule = engine.ecuModule
        val targetKind = (args.str("target") ?: args.str("injector") ?: "GDI").uppercase(Locale.ROOT)
        val isGdi = targetKind != "PFI"
        val airDensity = args.dbl("air_density_g_dm3") ?: 1.2929
        val displacement = args.dbl("displacement_cc")
            ?: args.dbl("displacement_l")?.let { it * 1000.0 }
            ?: ecuModule.physics.defaultDisplacementCc
        val cylinders = args.int("cylinders") ?: ecuModule.physics.defaultCylinders
        val baseInjectorCc = args.dbl("injector_cc") ?: if (isGdi) 1077.0 else 145.0
        val ratedBar = args.dbl("rated_pressure_bar")
        val operatingBar = args.dbl("operating_pressure_bar")
        if ((ratedBar != null && (!ratedBar.isFinite() || ratedBar <= 0.0)) ||
            (operatingBar != null && (!operatingBar.isFinite() || operatingBar <= 0.0))
        ) {
            return errorObj("rated_pressure_bar and operating_pressure_bar must be finite and positive")
        }
        val effectiveInjectorCc = if (ratedBar != null && operatingBar != null) {
            baseInjectorCc * sqrt(operatingBar / ratedBar)
        } else baseInjectorCc
        val offsetPct = args.dbl("offset_pct") ?: 0.0
        if (cylinders <= 0 ||
            !displacement.isFinite() || displacement <= 0.0 ||
            !airDensity.isFinite() || airDensity <= 0.0 ||
            !effectiveInjectorCc.isFinite() || effectiveInjectorCc <= 0.0 ||
            !offsetPct.isFinite()
        ) {
            return errorObj("cylinders, displacement_cc, air_density_g_dm3, and injector_cc must be finite and positive")
        }
        val cylDm3 = (displacement / cylinders.toDouble()) / 1000.0

        val fuelKind = parseRequestedFuelKind(args.str("fuel_type")).getOrElse {
            return errorObj(it.message ?: "Invalid fuel_type")
        }
        val isEthanolOnly = fuelKind == RequestedFuelKind.E85 || fuelKind == RequestedFuelKind.E100
        val isGasolineOnly = fuelKind == RequestedFuelKind.GASOLINE
        val defaultEthPreset = if (fuelKind == RequestedFuelKind.E85) FuelPresets.E85 else FuelPresets.E100

        val e0Density = args.dbl("e0_fuel_density_g_cc")
            ?: (if (!isEthanolOnly) args.dbl("fuel_density_g_cc") else null)
            ?: domain.model.CalibrationDefaults.MED17_UNPROFILED_GASOLINE_DENSITY_G_PER_CC
        val e0Stoich = args.dbl("e0_stoich_afr")
            ?: (if (!isEthanolOnly) args.dbl("stoich_afr") else null)
            ?: FuelPresets.E0.stoichAfr
        val e100Density = args.dbl("e100_fuel_density_g_cc")
            ?: (if (isEthanolOnly) args.dbl("fuel_density_g_cc") else null)
            ?: defaultEthPreset.densityGPerCc
        val e100Stoich = args.dbl("e100_stoich_afr")
            ?: (if (isEthanolOnly) args.dbl("stoich_afr") else null)
            ?: defaultEthPreset.stoichAfr
        if (!e0Density.isFinite() || e0Density <= 0.0 || !e0Stoich.isFinite() || e0Stoich <= 0.0 ||
            !e100Density.isFinite() || e100Density <= 0.0 || !e100Stoich.isFinite() || e100Stoich <= 0.0
        ) {
            return errorObj("fuel_density_g_cc and stoich_afr must be finite and positive")
        }

        val e0Krkte = KrkteCalculator.calculateKrkte(airDensity, cylDm3, effectiveInjectorCc, e0Density, e0Stoich) *
            (1.0 + offsetPct / 100.0)
        val e100Krkte = KrkteCalculator.calculateKrkte(airDensity, cylDm3, effectiveInjectorCc, e100Density, e100Stoich) *
            (1.0 + offsetPct / 100.0)
        if (!e0Krkte.isFinite() || e0Krkte <= 0.0 || !e100Krkte.isFinite() || e100Krkte <= 0.0) {
            return errorObj("Calculated KRKATE must be finite and strictly positive (check offset_pct and injector parameters)")
        }

        val family = if (isGdi) CalibrationMapFamily.KRKATE_GDI else CalibrationMapFamily.KRKATE_PFI
        val catalog = ecuModule.writeTargetPolicy.discoverTargets(family, engine.mapList)
        val dualFuel = args.bool("dual_fuel", default = catalog.totalSwitchSlots > 0 && fuelKind == null)
        val explicitTarget = !args.str("map_name").isNullOrBlank() || !args.str("address_hex").isNullOrBlank()
        val writeDs1Slots = !explicitTarget && catalog.hasSwitchSlots &&
            args.bool("write_ds1_slots", default = dualFuel || fuelKind != null)
        val includeNative = !writeDs1Slots || args.bool("include_native", default = false)
        val nativeSlot = if (isGdi) CalibrationMapSlot.KRKTE_GDI else CalibrationMapSlot.KRKTE_PFI
        val nativeTargets = if (includeNative) {
            nativeInjectorTargets(engine, args, isGdi, catalog.nativeTables, allowSymbolFallback = !writeDs1Slots)
        } else emptyList()
        val hasNativePick = engine.hasMapAssignment(nativeSlot)
        if (includeNative && hasNativePick && nativeTargets.isEmpty()) throw engine.missingMap(nativeSlot)
        val nativeCurrent = when {
            includeNative -> nativeTargets.firstNotNullOfOrNull(::krkateValue)
            // A switch-only write can still report a readable native value.
            hasNativePick -> engine.resolveMap(nativeSlot)?.let(::krkateValue)
            else -> catalog.nativeTables.firstNotNullOfOrNull(::krkateValue)
        }

        val scalarE0 = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(e0Krkte)))
        val scalarE100 = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(e100Krkte)))

        val writes = mutableListOf<Pair<TableDefinition, Map3d>>()
        if (writeDs1Slots) {
            if (!isEthanolOnly) {
                catalog.gasolineSlots.forEach { writes += it.definition to scalarE0 }
            }
            if (!isGasolineOnly) {
                val ethMap = if (dualFuel || isEthanolOnly) scalarE100 else scalarE0
                catalog.ethanolSlots.forEach { writes += it.definition to ethMap }
            }
            if (includeNative) {
                val nativeMap = if (isEthanolOnly) scalarE100 else scalarE0
                nativeTargets.forEach { (def, _) ->
                    if (writes.none { it.first.zAxis.address == def.zAxis.address }) {
                        writes += def to nativeMap
                    }
                }
            }
        } else {
            val singlePair = nativeTargets.firstOrNull()
            if (singlePair != null) {
                val valMap = if (isEthanolOnly) scalarE100 else scalarE0
                writes += singlePair.first to valMap
            }
        }

        if (writes.isEmpty() && (apply || dryRun)) {
            return errorObj("No ${if (isGdi) "KRKATE (GDI)" else "KRKATEPFI (PFI)"} scalar maps found in loaded definitions")
        }
        injectorSharedBytesRefusal(writes)?.let { return errorObj(it) }
        val writeRes = if ((apply || dryRun) && writes.isNotEmpty()) {
            if (writes.size == 1) {
                val targetDef = writes.first().first
                val current = engine.mapList.firstOrNull { it.first == targetDef }?.second
                engine.commitOrPreviewBatch(writes.first(), current, dryRun = dryRun)
            } else {
                engine.commitMultiTableBatch(writes, dryRun = dryRun)
            }
        } else null

        val primaryCalculated = if (isEthanolOnly) e100Krkte else e0Krkte
        return okObj {
            put("calculator", "med17.krkate")
            put("target", if (isGdi) "GDI" else "PFI")
            put("displacement_cc", num(displacement, 1))
            put("cylinders", cylinders)
            put("injector_cc_min", num(effectiveInjectorCc, 1))
            put("dual_fuel", dualFuel)
            put("e0_krkate", num(e0Krkte, 6))
            put("e100_krkate", num(e100Krkte, 6))
            put("calculated_krkate", num(primaryCalculated, 6))
            nativeCurrent?.let { put("current_native_krkate", num(it, 6)) }
            put("ds1_gasoline_slots", catalog.gasolineSlots.size)
            put("ds1_ethanol_slots", catalog.ethanolSlots.size)
            put("slots_written", if (apply || dryRun) writes.size else 0)
            putJsonArray("target_maps") { writes.forEach { (d, _) -> add(d.tableName) } }
            writeRes?.let { put("write_result", it) }
        }
    }

    private fun med17FuelTrim(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val logData = engine.ensureMed17LogMap(Med17LogParser.LogType.FUEL_TRIM)
        val activeSwitch = FuelTrimAnalyzer.detectActiveMapSwitchDetailed(logData)
        val ethDetection = FuelTrimAnalyzer.detectLoggedEthanol(logData)
        val policy = engine.ecuModule.writeTargetPolicy
        val rkwCatalog = policy.discoverTargets(CalibrationMapFamily.RKW_TRIM, engine.mapList)
        val nativeWarning = policy.nativeWriteOverwriteWarning(CalibrationMapFamily.RKW_TRIM, engine.mapList)

        val fuelKind = parseRequestedFuelKind(args.str("fuel_type")).getOrElse {
            return errorObj(it.message ?: "Invalid fuel_type")
        }
        val mapSwitchArg = args.int("map_switch") ?: activeSwitch?.index
        // A request names a fuel, or the whole log is one; a blend goes by each row's share.
        val oneFuel = args.dbl("ethanol_pct") ?: fuelKind?.bankEthanolPct ?: ethDetection?.let {
            when {
                it.maxPercent <= 0.0 -> 0.0
                it.minPercent >= 100.0 -> 100.0
                else -> null
            }
        }
        val selectedRkw = policy.resolveActiveTargets(
            family = CalibrationMapFamily.RKW_TRIM,
            maps = engine.mapList,
            mapSwitch = mapSwitchArg,
            ethanolPercent = oneFuel,
        )
        val (erasedRkw, initializedRkw) = selectedRkw.partition { (def, map) ->
            FuelTrimBulkApply.isUninitializedErasedFlash(def, map)
        }

        val settings = FuelTrimSettings(
            trimThresholdPercent = args.dbl("trim_threshold_pct") ?: 3.0,
            minimumSamples = args.int("min_samples") ?: 3,
            outlierTolerancePercent = args.dbl("outlier_tolerance_pct") ?: 5.0,
            includeWotWideband = args.bool("include_wot_wideband", default = false),
        )

        // The Fuel Trim page's own plan, over the rk_w tables asked for. The agent writes those tables alone: it moves
        // no axis, and leaves the injector constants the page scales for the second fuel, naming them instead. In
        // those tables it changes only the cells the log corrects.
        val maxTables = args.int("max_tables")
        val asked = initializedRkw.take(maxTables ?: initializedRkw.size)
        val targets = asked.mapTo(HashSet()) { it.first.zAxis.address }
        val rkw = FuelTrimBulkApply.enumerateRkwTables(engine.mapList)
        val constantSlots = listOf(CalibrationMapFamily.KRKATE_GDI, CalibrationMapFamily.KRKATE_PFI).flatMap {
            val catalog = policy.discoverTargets(it, engine.mapList)
            catalog.gasolineSlots + catalog.ethanolSlots
        }
        val constants = constantSlots.mapTo(HashSet()) { it.definition.zAxis.address }
        // A constant of 0 cannot be scaled, and the plan would fail over a table the agent does not write.
        val unused = constantSlots.filter { slot -> slot.map.zAxis.any { row -> row.any { it <= 0.0 } } }
            .map { it.definition.zAxis.address } +
            rkw.map { it.tableDefinition.zAxis.address }.filterNot { it in targets }
        val gateway = engine.binWriteGateway
        val rkwOnly = object : BinWriteGateway by gateway {
            override fun changedCellCount(file: File, definition: TableDefinition, values: Map3d): Result<Int> {
                val address = definition.zAxis.address
                if (address in constants) return Result.success(1)
                // The plan then holds every table asked for, the unchanged ones too, to compare below.
                return gateway.changedCellCount(file, definition, values)
                    .map { if (address in targets) maxOf(it, 1) else it }
            }
        }
        val calibration = CalibrationState(
            tables = engine.mapList.filterNot { it.first.zAxis.address in unused },
            tableDefinitions = engine.definitionsInBin,
            binFile = engine.writableDraftBin() ?: engine.activeBinFile,
            axisFamilies = engine.axisFamilies,
            platformPair = engine.resolvedPlatform?.pair ?: PlatformPair(engine.binaryPlatform, engine.binaryPlatform),
        )
        val baseBin = engine.baseBinFile ?: engine.activeBinFile
        val readBase = { file: File, definitions: List<TableDefinition> ->
            runCatching {
                if (file == engine.activeBinFile) {
                    val read = engine.mapList.associateBy { it.first.zAxis.address }
                    definitions.mapNotNull { def -> read[def.zAxis.address]?.let { def to it.second } }
                } else {
                    file.inputStream().use { BinParser.parseToList(it, definitions) }
                }
            }
        }
        // As on the page, a file whose rk_w tables are not per map switch is not narrowed to one.
        val switch = (mapSwitchArg ?: 0).takeIf { rkw.any { it.metadata.isMapSwitch } }
        val plan = planFuelTrim(
            calibration = calibration,
            configured = asked.firstOrNull()?.first,
            fileMaxLoad = null,
            logData = logData,
            settings = settings,
            selection = switch?.let { Med17FuelSwitchSelection(all = false, selected = setOf(it)) }
                ?: Med17FuelSwitchSelection(),
            policy = policy,
            gateway = rkwOnly,
            baseBin = baseBin,
            readBase = readBase,
            axisPlan = FuelTrimAxes(emptyList(), emptyList()),
        )
        // A value the draft cannot store stops the call, as it did at the write. Anything else is said and not written.
        plan.problem?.let { if ((apply || dryRun) && it.startsWith("Refusing to write")) return errorObj(it) }
        val diag = plan.grid?.diagnostics ?: analyzeFuelTrimData(logData, settings, null)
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

        // The plan starts every table from the opened BIN. A cell it left at that value takes what the draft holds.
        val planned = plan.writes.filter { it.first.zAxis.address in targets }
        val opened = if (planned.isEmpty()) emptyMap()
            else readBase(checkNotNull(baseBin), planned.map { it.first }).getOrThrow().toMap()
        val inDraft = asked.associate { it.first.zAxis.address to it.second }
        val uncorrected = mutableListOf<String>()
        val writes = planned.mapNotNull { (def, patch) ->
            val draft = inDraft.getValue(def.zAxis.address)
            val base = checkNotNull(carryFuelTrimOntoDraftAxes(def, opened.getValue(def), draft))
            val held = SharedAxisBatch.atStorageLimit(def, base).first
            var corrected = false
            val z = Array(patch.zAxis.size) { r ->
                Array(patch.zAxis[r].size) { c ->
                    val value = patch.zAxis[r][c]
                    if (value == base.zAxis[r][c] || value == held.zAxis[r][c]) draft.zAxis[r][c]
                    else value.also { corrected = true }
                }
            }
            val merged = Map3d(patch.xAxis, patch.yAxis, z)
            if (!corrected) uncorrected += def.tableName
            (def to merged).takeIf {
                corrected && gateway.changedCellCount(checkNotNull(calibration.binFile), def, merged).getOrThrow() > 0
            }
        }
        val warnings = res.warnings.toMutableList()
        // Tables left out of this request are not missing ones, and the erased slots are named below.
        val narrowed = oneFuel != null || maxTables != null
        // Only uncorrected cells are held at a storage limit, and those keep the draft's value here.
        warnings += plan.notes.filterNot {
            "erased flash" in it || "storage limit" in it || narrowed && "fuel trim table" in it
        }
        warnings += listOfNotNull(plan.problem)
        val namedFuel = fuelKind?.bankEthanolPct ?: args.dbl("ethanol_pct")
        val fuelName = namedFuel?.let { if (it <= 0.0) "gasoline" else if (it >= 100.0) "ethanol" else null }
        val enoughRows = diag.diagnostics.any { row -> row.any { it.effectiveSampleWeight > 0.0 && !it.rejected } }
        if (fuelName != null && plan.problem == null && asked.isNotEmpty() && writes.isEmpty() && !enoughRows) {
            warnings += "Too few $fuelName rows in the log for the $fuelName rk_w tables; nothing written"
        } else if (uncorrected.isNotEmpty()) {
            warnings += "No correction from this log for ${uncorrected.joinToString(", ")} " +
                "(too few rows or within the threshold); left as ${if (uncorrected.size == 1) "it is" else "they are"}"
        }
        val constantsLeft = plan.constants?.scalars.orEmpty().map { it.first.tableName }
        if (constantsLeft.isNotEmpty()) {
            warnings += "Injector constants left as they are (the Fuel Trim page also scales them): " +
                constantsLeft.joinToString(", ")
        }
        if (erasedRkw.isNotEmpty()) {
            warnings += "Skipped ${erasedRkw.size} uninitialized erased-flash (0xFFFF) rk_w slot(s): " +
                erasedRkw.joinToString(", ") { it.first.tableName }
        }

        var writeRes: JsonObject? = null
        if ((apply || dryRun) && writes.isNotEmpty()) {
            writeRes = engine.commitMultiTableBatch(writes, dryRun = dryRun)
        }

        return okObj {
            put("calculator", "med17.fuel_trim")
            put("include_wot_wideband", settings.includeWotWideband)
            put("detected_map_switch", activeSwitch?.index)
            ethDetection?.let { put("detected_ethanol_pct", num(it.medianPercent, 1)) }
            put("rkw_tables_found", rkwCatalog.nativeTables.size + rkwCatalog.totalSwitchSlots)
            put("rkw_tables_selected", initializedRkw.size)
            if (erasedRkw.isNotEmpty()) {
                put("rkw_tables_skipped_uninitialized", erasedRkw.size)
            }
            putJsonArray("rkw_targets") { initializedRkw.forEach { (def, _) -> add(def.tableName) } }
            nativeWarning?.let { put("native_overwrite_warning", it) }
            if (constantsLeft.isNotEmpty()) {
                putJsonArray("injector_constants_not_written") { constantsLeft.forEach { add(it) } }
            }
            put("modified_bins_count", modifiedBins.size)
            put("modified_bins", JsonArray(modifiedBins.take(40)))
            put("warnings", JsonArray(warnings.map { JsonPrimitive(it) }))
            writeRes?.let { put("write_result", it) }
        }
    }

    private fun buildPressureContext(args: JsonObject): InjectionPressureContext {
        val alreadyComp = args.bool(
            "pressure_compensated",
            default = args.dbl("operating_manifold_bar") == null &&
                args.dbl("operating_pfi_rail_bar") == null &&
                args.dbl("operating_gdi_bar") == null
        )
        return InjectionPressureContext(
            mode = if (alreadyComp) PressureCompensationMode.ALREADY_COMPENSATED else PressureCompensationMode.REFERENCE_TO_OPERATING,
            referencePfiDifferentialBar = args.dbl("reference_pfi_bar") ?: Med17InjectorCalculator.DEFAULT_PFI_REFERENCE_PRESSURE_BAR,
            operatingPfiRailGaugeBar = args.dbl("operating_pfi_rail_bar") ?: 4.0,
            operatingManifoldGaugeBar = args.dbl("operating_manifold_bar") ?: 0.0,
            referenceGdiRailBarAbsolute = args.dbl("reference_gdi_bar") ?: Med17InjectorCalculator.DEFAULT_GDI_REFERENCE_PRESSURE_BAR,
            operatingGdiRailBarAbsolute = args.dbl("operating_gdi_bar") ?: 240.0,
        )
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
                val targetKind = (args.str("target") ?: args.str("injector") ?: "PFI").uppercase(Locale.ROOT)
                val isGdi = targetKind == "GDI"
                val family = if (isGdi) CalibrationMapFamily.KRKATE_GDI else CalibrationMapFamily.KRKATE_PFI
                val catalog = engine.ecuModule.writeTargetPolicy.discoverTargets(family, engine.mapList)
                val explicit = !args.str("map_name").isNullOrBlank() || !args.str("address_hex").isNullOrBlank()
                val includeSwitches = !explicit && catalog.hasSwitchSlots && args.bool("write_ds1_slots", default = true)
                val nativeTargets = nativeInjectorTargets(engine, args, isGdi, catalog.nativeTables, allowSymbolFallback = !includeSwitches)
                val slot = if (isGdi) CalibrationMapSlot.KRKTE_GDI else CalibrationMapSlot.KRKTE_PFI
                val setupPick = engine.hasMapAssignment(slot)
                if (setupPick && nativeTargets.isEmpty()) throw engine.missingMap(slot)
                val switchTargets = if (includeSwitches) catalog.allSwitchPairs else emptyList()
                val targets = (switchTargets + nativeTargets).distinctBy { it.first.zAxis.address }
                val writes = targets.mapNotNull { (definition, map) ->
                    val current = krkateValue(definition to map)
                    val symbol = if (isGdi) "KRKATE" else "KRKATEPFI"
                    if (current == null && nativeTargets.any { it.first == definition } &&
                        (explicit || setupPick)
                    ) {
                        throw IllegalArgumentException("Refusing to write '${definition.tableName}': $symbol needs a positive scalar value")
                    }
                    current?.let { definition to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(it * res.scaleFactor))) }
                }
                if ((apply || dryRun) && writes.isEmpty()) {
                    return errorObj("No ${if (isGdi) "KRKATE" else "KRKATEPFI"} maps found to scale in loaded definitions")
                }
                injectorSharedBytesRefusal(writes)?.let { return errorObj(it) }
                val writeRes = if (!apply && !dryRun) null else if (writes.size == 1) {
                    val current = targets.firstOrNull { it.first == writes.first().first }?.second
                    engine.commitOrPreviewBatch(writes.first(), current, dryRun = dryRun)
                } else {
                    engine.commitMultiTableBatch(writes, dryRun = dryRun)
                }
                okObj {
                    put("calculator", "med17.dual_injection.scale_injector")
                    put("target", if (isGdi) "GDI" else "PFI")
                    put("scale_factor", num(res.scaleFactor, 5))
                    put("flow_ratio", num(res.flowRatio, 5))
                    put("pressure_correction", num(res.pressureCorrection, 5))
                    if (apply || dryRun) put("slots_scaled", writes.size)
                    putJsonArray("target_maps") { writes.forEach { (def, _) -> add(def.tableName) } }
                    put("warnings", JsonArray(res.warnings.map { JsonPrimitive(it) }))
                    writeRes?.let { put("write_result", it) }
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

            "reverse_pfi_split", "auto_tune_from_log" -> {
                val isLogDriven = action != "reverse_pfi_split"
                val explicitMapSwitch = args.int("map_switch")
                val logData = if (isLogDriven) engine.ensureMed17LogMap(Med17LogParser.LogType.PFI_SPLIT) else null
                val fuelKind = parseRequestedFuelKind(args.str("fuel_type")).getOrElse {
                    return errorObj(it.message ?: "Invalid fuel_type")
                }

                val ethanolOverride = args.dbl("ethanol_pct")
                if (ethanolOverride != null && ethanolOverride !in 0.0..100.0) {
                    return errorObj("ethanol_pct must be between 0 and 100")
                }
                val fuelCurve = Ds1BlendCurves.from(engine.mapList)[BlendKind.FUEL]
                val requestedShare = ethanolOverride?.let { ethanolShare(Med17LogRow(ethanolPct = it), fuelCurve) }
                    ?: fuelKind?.let { it.bankEthanolPct / 100.0 }

                if (explicitMapSwitch == null) {
                    val catalog = PfiShareCalculator.enumerateDs1PfiShareTables(engine.mapList)
                    val policy = engine.ecuModule.writeTargetPolicy
                    val car = engine.activeCar()
                    val hardware = car?.setup?.hardware ?: CarHardware()
                    val dualSettings = (engine.effectiveSettings(car) ?: ConfigurationProfile()).withHardware(hardware).dualInjection
                    val detectedSwitch = logData?.let { PfiShareCalculator.extractLoggedMapSwitch(it) }
                    val switches = (catalog.warmGasoline + catalog.warmEthanol).map { it.mapSwitchIndex }.distinct().sorted()
                    val targetSwitches = hardware.fuelSwitchSelection.targetSwitches(
                        available = switches,
                        loggedFallback = setOfNotNull(detectedSwitch),
                    )
                    val rowSwitches = targetSwitches.toSet().takeIf { catalog.hasDs1Slots && it.isNotEmpty() }
                    val detectedEthanol = logData?.let {
                        PfiShareCalculator.extractLoggedEthanolPercent(it, rowSwitches = rowSwitches)
                    }
                    val loggedShare = logData?.let { loggedEthanolShare(it, fuelCurve, rowSwitches) }
                    val displayBank = when {
                        !catalog.hasDs1Slots -> null
                        (requestedShare ?: loggedShare ?: 0.0) > 0.5 -> Med17FuelBank.ETHANOL
                        else -> Med17FuelBank.GASOLINE
                    }
                    val allowedFuelBanks = when {
                        displayBank == null || requestedShare == null -> null
                        requestedShare == 0.0 || requestedShare == 1.0 -> setOf(displayBank)
                        isLogDriven && loggedShare == null -> setOf(displayBank)
                        else -> null
                    }
                    val displaySwitch = when {
                        switches.isEmpty() -> null
                        detectedSwitch != null && detectedSwitch in targetSwitches -> detectedSwitch
                        targetSwitches.isNotEmpty() -> targetSwitches.first()
                        else -> switches.first()
                    }

                    val assignments = engine.mapAssignments()
                    fun assigned(slot: CalibrationMapSlot) =
                        MapSlotResolver.resolve(assignments[slot.storageKey], engine.mapList)
                    val portCatalog = policy.discoverTargets(CalibrationMapFamily.KRKATE_PFI, engine.mapList)
                    val directCatalog = policy.discoverTargets(CalibrationMapFamily.KRKATE_GDI, engine.mapList)
                    val ctx = PfiShareCalculator.resolveBinKrkateContext(
                        engine.mapList,
                        logData,
                        selectedSwitch = targetSwitches.firstOrNull(),
                        rowSwitches = rowSwitches,
                        namedPortKrkate = krkateValue(assigned(CalibrationMapSlot.KRKTE_PFI))
                            ?: portCatalog.nativeTables.firstNotNullOfOrNull(::krkateValue),
                        namedDirectKrkate = krkateValue(assigned(CalibrationMapSlot.KRKTE_GDI))
                            ?: directCatalog.nativeTables.firstNotNullOfOrNull(::krkateValue),
                    )
                    val fallbackPortKrkte = ctx?.blendedPfiKrkate?.let { String.format(Locale.ROOT, "%.6f", it).toDouble() }
                        ?: args.dbl("krkte_pfi")
                        ?: 0.032
                    val fallbackDirectKrkte = ctx?.blendedGdiKrkate?.let { String.format(Locale.ROOT, "%.6f", it).toDouble() }
                        ?: args.dbl("krkte_gdi")
                        ?: 0.015

                    val targetDiMs = args.dbl("target_di_ms") ?: String.format(
                        Locale.ROOT,
                        "%.1f",
                        Med17InjectorCalculator.defaultTargetDiOnTimeMs(
                            binFileName = engine.activeBinFile?.name,
                            tables = engine.mapList,
                            directInjectorFlowCcMin = dualSettings.directInjectorFlowRateCcMin,
                            gdiKrkateMsPerPct = fallbackDirectKrkte,
                        ),
                    ).toDouble()
                    val targetLambda = args.dbl("target_lambda") ?: 1.0
                    val portDeadTimeMs = args.dbl("port_dead_time_ms") ?: 0.0
                    val diWindowCrankDeg = args.dbl("di_window_crank_deg")
                    val loadBins = if ("extended_load_bins" in args) {
                        if (args.bool("extended_load_bins", default = false)) {
                            PfiShareCalculator.EXTENDED_2D_LOAD_BINS
                        } else {
                            PfiShareCalculator.DEFAULT_2D_LOAD_BINS
                        }
                    } else {
                        logData?.let { PfiShareCalculator.selectLoadBinsForLog(it, rowSwitches = rowSwitches) }
                            ?: PfiShareCalculator.DEFAULT_2D_LOAD_BINS
                    }
                    val hasExplicitPressure = listOf(
                        "pressure_compensated",
                        "reference_pfi_bar",
                        "operating_pfi_rail_bar",
                        "operating_manifold_bar",
                        "reference_gdi_bar",
                        "operating_gdi_bar",
                    ).any { it in args }
                    val pressureCtx = if (hasExplicitPressure || car == null) {
                        buildPressureContext(args)
                    } else {
                        fun displayed(value: Double) = formatInjectorInput(value).toDouble()
                        if (dualSettings.krkateAlreadyPressureCompensated) {
                            InjectionPressureContext(mode = PressureCompensationMode.ALREADY_COMPENSATED)
                        } else {
                            InjectionPressureContext(
                                mode = PressureCompensationMode.REFERENCE_TO_OPERATING,
                                referencePfiDifferentialBar = displayed(
                                    dualSettings.referencePortDifferentialPressureBar.takeIf { it > 0 }
                                        ?: Med17InjectorCalculator.DEFAULT_PFI_REFERENCE_PRESSURE_BAR
                                ),
                                operatingPfiRailGaugeBar = displayed(dualSettings.portInjectorFuelPressureBar),
                                operatingManifoldGaugeBar = displayed(dualSettings.operatingManifoldPressureBarGauge),
                                referenceGdiRailBarAbsolute = displayed(
                                    normalizeReferenceGdiPressureBar(dualSettings.referenceDirectPressureBarAbsolute)
                                ),
                                operatingGdiRailBarAbsolute = displayed(dualSettings.directInjectorFuelPressureBar),
                            ).also { it.validate() }
                        }
                    }
                    val fallbackNativeWarm = catalog.nativeWarm ?: engine.mapList.firstOrNull { (d, m) ->
                        (d.tableDescription.contains("InjSys_facPrtnPfiGdiHomNrmWrm_GM", ignoreCase = true) ||
                            d.tableName.equals("PFI_SPLIT_WARM", ignoreCase = true) ||
                            d.tableName.equals("PFI share normal op HOM warm", ignoreCase = true)) &&
                            m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2
                    }
                    val plan = planPfiShareWriteBatch(
                        catalog = catalog,
                        tables = engine.mapList,
                        policy = policy,
                        targetSwitches = targetSwitches,
                        logData = logData,
                        useLoggedDi = isLogDriven,
                        targetDi = targetDiMs,
                        loadBins = loadBins,
                        fallbackPortKrkte = fallbackPortKrkte,
                        fallbackDirectKrkte = fallbackDirectKrkte,
                        pressure = pressureCtx,
                        lambda = targetLambda,
                        deadTime = portDeadTimeMs,
                        diWindowDeg = diWindowCrankDeg,
                        fallbackNativeWarm = fallbackNativeWarm,
                        fallbackNativeAvg = catalog.nativeAvgTemp,
                        allowedFuelBanks = allowedFuelBanks,
                    )
                    if ((apply || dryRun) && plan.writes.isEmpty()) {
                        return errorObj("No PFI_SHARE_WARM map found in loaded definitions")
                    }
                    val previewSolve = plan.solveFor(displaySwitch, displayBank)
                    val previewWarm = when (previewSolve?.fuelBank) {
                        Med17FuelBank.GASOLINE -> catalog.warmGasoline.firstOrNull { it.mapSwitchIndex == previewSolve.mapSwitch }?.definition
                        Med17FuelBank.ETHANOL -> catalog.warmEthanol.firstOrNull { it.mapSwitchIndex == previewSolve.mapSwitch }?.definition
                        null -> fallbackNativeWarm?.first
                    }
                    val logDrivenPreview = previewSolve?.logDriven
                    if (isLogDriven && (logDrivenPreview == null || logDrivenPreview.measuredCells <= 0)) {
                        return errorObj(
                            "auto_tune_from_log found 0 measured DI on-time cells in loaded log(s) " +
                                "(requires RPM, load rl_w, PFI split factor, and DI pulsewidth ti_l)"
                        )
                    }
                    val rev = previewSolve?.reverse ?: PfiShareCalculator.reverseCalculate(
                        targetDiOnTimeMs = targetDiMs,
                        rpmBins = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
                        loadBins = loadBins,
                        portKrkte = fallbackPortKrkte,
                        directKrkte = fallbackDirectKrkte,
                        pressureContext = pressureCtx,
                        targetLambda = targetLambda,
                        portDeadTimeMs = portDeadTimeMs,
                        diWindowCrankDeg = diWindowCrankDeg,
                    )
                    val portKrkte = previewSolve?.portKrkte ?: fallbackPortKrkte
                    val directKrkte = previewSolve?.directKrkte ?: fallbackDirectKrkte

                    var writeRes: JsonObject? = null
                    if ((apply || dryRun) && plan.writes.isNotEmpty()) {
                        val writes = plan.writes
                        writeRes = if (writes.size == 1) {
                            val currentMap = engine.mapList.firstOrNull {
                                it.first.zAxis.address == writes.first().first.zAxis.address
                            }?.second
                            engine.commitOrPreviewBatch(writes.first(), currentMap, dryRun = dryRun)
                        } else {
                            engine.commitMultiTableBatch(writes, dryRun = dryRun)
                        }
                        if (writeRes["ok"]?.jsonPrimitive?.booleanOrNull == true) {
                            engine.pendingProposals["PFI_SPLIT_WARM"] = writes.first()
                        }
                    }

                    return okObj {
                        put(
                            "calculator",
                            if (isLogDriven) "med17.dual_injection.auto_tune_from_log" else "med17.dual_injection.reverse_pfi_split"
                        )
                        put("target_di_ms", num(targetDiMs, 2))
                        put("krkte_pfi", num(portKrkte, 5))
                        put("krkte_gdi", num(directKrkte, 5))
                        detectedSwitch?.let { put("detected_map_switch", it) }
                        detectedEthanol?.let { put("detected_ethanol_pct", num(it, 1)) }
                        logDrivenPreview?.let { ld ->
                            put("measured_cells", ld.measuredCells)
                            put("over_target_cells", ld.overTargetCells)
                            put("max_logged_di_ms", num(ld.maxLoggedDiMs, 2))
                        }
                        put("pfi_warm_map_found", previewWarm?.tableName)
                        allowedFuelBanks?.singleOrNull()?.let { bank ->
                            val omitted = if (bank == Med17FuelBank.ETHANOL) "Gasoline" else "Ethanol"
                            put("warning", "$omitted tables omitted")
                        }
                        putJsonArray("pfi_warm_targets") {
                            plan.writes.forEach { (def, _) -> add(def.tableName) }
                        }
                        put("rpm_bins", doubleArrayJson(rev.rpmAxis, 0))
                        put("load_bins", doubleArrayJson(rev.loadAxis, 0))
                        put("required_pfi_pct", matrixJson(rev.suggestedPfiShare, 1))
                        writeRes?.let { put("write_result", it) }
                    }
                }

                val detectedSwitch = logData?.let { PfiShareCalculator.extractLoggedMapSwitch(it) }
                val mapSwitchArg = explicitMapSwitch
                val detectedEthanol = logData?.let {
                    PfiShareCalculator.extractLoggedEthanolPercent(it, targetMapSwitch = mapSwitchArg)
                }

                val explicitEthanol = ethanolOverride ?: fuelKind?.bankEthanolPct
                val explicitPortKrkte = args.dbl("krkte_pfi")
                val explicitDirectKrkte = args.dbl("krkte_gdi")
                val targetLambda = args.dbl("target_lambda") ?: 0.80
                val portDeadTimeMs = args.dbl("port_dead_time_ms") ?: 0.0
                val diWindowCrankDeg = args.dbl("di_window_crank_deg")
                val extendedLoad = args.bool("extended_load_bins", default = true)
                val pressureCtx = buildPressureContext(args)
                val loadBins = if (extendedLoad) PfiShareCalculator.EXTENDED_2D_LOAD_BINS else PfiShareCalculator.DEFAULT_2D_LOAD_BINS

                val ecuModule = engine.ecuModule
                val pfiCatalog = ecuModule.writeTargetPolicy.discoverTargets(
                    MapWriteTargetPolicy.CalibrationMapFamily.PFI_SHARE_WARM,
                    engine.mapList,
                )
                // Measured DI on-times are one fuel's, so a tune from the log goes to one bank: the larger share's.
                val mainBankShare = if (isLogDriven && logData != null && pfiCatalog.hasSwitchSlots) {
                    requestedShare ?: loggedEthanolShare(logData, fuelCurve, setOf(mapSwitchArg))
                } else null
                val ethanolArg = mainBankShare?.let { if (it > 0.5) 100.0 else 0.0 } ?: explicitEthanol ?: detectedEthanol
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

                if ((apply || dryRun) && targets.isEmpty()) {
                    return errorObj("No PFI_SHARE_WARM map found in loaded definitions")
                }
                if (isLogDriven) {
                    val gasAddrs = pfiCatalog.gasolineSlots.mapTo(HashSet()) { it.definition.zAxis.address }
                    val ethAddrs = pfiCatalog.ethanolSlots.mapTo(HashSet()) { it.definition.zAxis.address }
                    val touchesGas = targets.any { it.first.zAxis.address in gasAddrs }
                    val touchesEth = targets.any { it.first.zAxis.address in ethAddrs }
                    if (touchesGas && touchesEth) {
                        return errorObj(
                            "auto_tune_from_log requires a single fuel bank (pass fuel_type='GASOLINE' or 'ETHANOL', " +
                                "as these logs carry no ethanol content or fuel blend) so measured DI on-times from one fuel do not overwrite both DS1 fuel banks"
                        )
                    }
                }

                // Only scalar candidates can supply either injector constant in this lookup.
                val scalarMaps = engine.mapList.filter { krkateValue(it) != null }
                val snapCache = HashMap<String, EcuCalibrationSnapshot>()
                fun snapshotFor(switchLabel: String): EcuCalibrationSnapshot? {
                    if (scalarMaps.isEmpty()) return null
                    return snapCache.getOrPut(switchLabel) {
                        EcuCalibrationSnapshot.fromMapList(
                            mapList = scalarMaps,
                            platform = engine.platform,
                            label = engine.activeBinFile?.name ?: "Active BIN",
                            binFile = engine.activeBinFile,
                            ds1MapSwitchLabel = switchLabel,
                            selectedMaps = engine.mapAssignments(),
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
                val targetDiMs = args.dbl("target_di_ms") ?: String.format(
                    Locale.ROOT,
                    "%.1f",
                    Med17InjectorCalculator.defaultTargetDiOnTimeMs(
                        binFileName = engine.activeBinFile?.name,
                        tables = engine.mapList,
                        directInjectorFlowCcMin = (engine.effectiveSettings() ?: ConfigurationProfile())
                            .withHardware(engine.activeCar()?.setup?.hardware ?: CarHardware())
                            .dualInjection.directInjectorFlowRateCcMin,
                        gdiKrkateMsPerPct = directKrkte,
                    ),
                ).toDouble()

                fun computeReverse(pKrkte: Double, dKrkte: Double) =
                    if (isLogDriven && logData != null) {
                        PfiShareCalculator.autoTunePfiFromLog(
                            logData = logData,
                            targetDiOnTimeMs = targetDiMs,
                            rpmBins = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
                            loadBins = loadBins,
                            portKrkte = pKrkte,
                            directKrkte = dKrkte,
                            diMaxOnTimeMs = targetDiMs,
                            pressureContext = pressureCtx,
                            targetLambda = targetLambda,
                            portDeadTimeMs = portDeadTimeMs,
                            diWindowCrankDeg = diWindowCrankDeg,
                            targetMapSwitch = mapSwitchArg,
                        ) to null
                    } else {
                        null to PfiShareCalculator.reverseCalculate(
                            targetDiOnTimeMs = targetDiMs,
                            rpmBins = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
                            loadBins = loadBins,
                            portKrkte = pKrkte,
                            directKrkte = dKrkte,
                            pressureContext = pressureCtx,
                            targetLambda = targetLambda,
                            portDeadTimeMs = portDeadTimeMs,
                            diWindowCrankDeg = diWindowCrankDeg,
                        )
                    }

                val (logDrivenPreview, analyticalPreview) = computeReverse(portKrkte, directKrkte)
                if (isLogDriven && (logDrivenPreview == null || logDrivenPreview.measuredCells <= 0)) {
                    return errorObj(
                        "auto_tune_from_log found 0 measured DI on-time cells in loaded log(s)" +
                            (mapSwitchArg?.let { " for map_switch=$it" } ?: "") +
                            " (requires RPM, load rl_w, PFI split factor, and DI pulsewidth ti_l)"
                    )
                }
                val rev = logDrivenPreview?.reverseResult ?: analyticalPreview!!

                var writeRes: JsonObject? = null
                if ((apply || dryRun) && targets.isNotEmpty()) {
                    val writes = targets.map { (def, currentMap) ->
                        val (tPort, tDirect) = krktePairForTarget(def)
                        val tRev = if (abs(tPort - portKrkte) < 1e-9 && abs(tDirect - directKrkte) < 1e-9) {
                            rev
                        } else {
                            val (ld, an) = computeReverse(tPort, tDirect)
                            ld?.reverseResult ?: an!!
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
                    put(
                        "calculator",
                        if (isLogDriven) "med17.dual_injection.auto_tune_from_log" else "med17.dual_injection.reverse_pfi_split"
                    )
                    put("target_di_ms", num(targetDiMs, 2))
                    put("krkte_pfi", num(portKrkte, 5))
                    put("krkte_gdi", num(directKrkte, 5))
                    detectedSwitch?.let { put("detected_map_switch", it) }
                    detectedEthanol?.let { put("detected_ethanol_pct", num(it, 1)) }
                    mainBankShare?.takeIf { it > 0.0 && it < 1.0 }?.let { ethanol ->
                        val taken = if (ethanol > 0.5) "ethanol" else "gasoline"
                        val other = if (ethanol > 0.5) "GASOLINE" else "ETHANOL"
                        val percent = ((if (ethanol > 0.5) ethanol else 1.0 - ethanol) * 100.0).roundToInt()
                        put("fuel_bank", taken.uppercase(Locale.ROOT))
                        put("fuel_bank_share_pct", percent)
                        put("warning", "Tuned the $taken tables, $percent % of the fuel blend. fuel_type='$other' picks the other bank.")
                    }
                    logDrivenPreview?.let { ld ->
                        put("measured_cells", ld.measuredCells)
                        put("over_target_cells", ld.overTargetCells)
                        put("max_logged_di_ms", num(ld.maxLoggedDiMs, 2))
                    }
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

            else -> errorObj(
                "Unknown dual_injection sub_action '$action'. Use: reverse_pfi_split, auto_tune_from_log, scale_injector, rail_health"
            )
        }
    }
}
