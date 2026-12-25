package ui.screens.dualinjection

import data.contract.Med17LogFileContract
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.krkte.KrkteCalculator
import domain.model.pfi.InjectionPressureContext
import domain.model.pfi.LogDrivenPfiTuneResult
import domain.model.pfi.Med17FuelSpec
import domain.model.pfi.Med17InjectorCalculator
import domain.model.pfi.Med17InjectorInput
import domain.model.pfi.Med17InjectorResult
import domain.model.pfi.PfiShareCalculator
import domain.model.pfi.PressureCompensationMode
import domain.model.pfi.ReversePfiResult
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.DualInjectionSettings
import domain.port.PrimaryFuelingSettings
import ecu.api.MapWriteTargetPolicy
import ui.components.resolveDefaultMapSwitch
import java.util.Locale
import kotlin.math.abs

/**
 * Pure state-projection, calculator evaluation, and PFI-share resampling helpers for
 * [DualInjectionViewModel].
 */
internal object DualInjectionHelpers {

    fun applySettings(
        state: DualInjectionUiState,
        primary: PrimaryFuelingSettings,
        dual: DualInjectionSettings,
    ): DualInjectionUiState {
        val engineFuel = Med17EngineFuelInputs(
            airDensity = formatCompact(primary.airDensity),
            displacement = formatCompact(primary.displacement),
            cylinders = primary.numCylinders.toString(),
            e0Density = formatCompact(primary.e0Density),
            e0Afr = formatCompact(primary.e0Afr),
            e100Density = formatCompact(primary.e100Density),
            e100Afr = formatCompact(primary.e100Afr),
        )
        val pfiRef = dual.referencePortDifferentialPressureBar.takeIf { it > 0.0 }
            ?: Med17InjectorCalculator.DEFAULT_PFI_REFERENCE_PRESSURE_BAR
        val gdiRef = dual.referenceDirectPressureBarAbsolute.takeIf { it > 0.0 }
            ?: Med17InjectorCalculator.DEFAULT_GDI_REFERENCE_PRESSURE_BAR
        val pfiFlow = dual.portInjectorFlowRateCcMin.takeIf { it > 0.0 } ?: 145.0
        val gdiFlow = dual.directInjectorFlowRateCcMin.takeIf { it > 0.0 } ?: 1077.0

        val seeded = state.copy(
            engineFuel = engineFuel,
            port = state.port.copy(
                flowRate = formatCompact(pfiFlow),
                ratedPressure = formatCompact(pfiRef),
                ecuReferencePressure = formatCompact(pfiRef),
                oldFlowRate = formatCompact(pfiFlow),
                oldPressure = formatCompact(pfiRef),
                newPressure = formatCompact(pfiRef),
                tvubDeadTime14v = if (dual.portInjectorDeadTimeMs > 0.0) formatCompact(dual.portInjectorDeadTimeMs) else state.port.tvubDeadTime14v,
            ),
            direct = state.direct.copy(
                flowRate = formatCompact(gdiFlow),
                ratedPressure = formatCompact(gdiRef),
                ecuReferencePressure = formatCompact(gdiRef),
            ),
            split = state.split.copy(
                pressureAlreadyCompensated = dual.krkateAlreadyPressureCompensated,
                referencePfiPressure = formatCompact(pfiRef),
                operatingPfiRailPressure = formatCompact(dual.portInjectorFuelPressureBar),
                operatingManifoldPressure = formatCompact(dual.operatingManifoldPressureBarGauge),
                referenceGdiPressure = formatCompact(gdiRef),
                operatingGdiPressure = formatCompact(dual.directInjectorFuelPressureBar),
            ),
        )
        return recomputeInjectorCalculations(seeded)
    }

    fun projectCalibration(
        state: DualInjectionUiState,
        calibration: CalibrationRepository,
        policy: MapWriteTargetPolicy,
        loadedLogData: Map<Med17LogFileContract.Header, List<Double>>?,
        directInjectorFlowCcMin: Double?,
    ): DualInjectionUiState {
        val cal = calibration.state.value
        val tables = cal.tables

        val pfiCatalog = policy.discoverTargets(MapWriteTargetPolicy.CalibrationMapFamily.KRKATE_PFI, tables)
        val gdiCatalog = policy.discoverTargets(MapWriteTargetPolicy.CalibrationMapFamily.KRKATE_GDI, tables)
        val pfiMap = calibration.findMap(CalibrationMapSlot.KRKTE_PFI) ?: pfiCatalog.nativeTables.firstOrNull()
        val gdiMap = calibration.findMap(CalibrationMapSlot.KRKTE_GDI) ?: gdiCatalog.nativeTables.firstOrNull()
        val ds1PfiSlots = KrkteCalculator.enumerateDs1Slots(tables, isGdi = false)
        val tvubPfiMap = calibration.findMap(CalibrationMapSlot.TVUB_PFI) ?: tables.firstOrNull { (d, m) ->
            (d.tableName.contains("TVUB", ignoreCase = true) || d.tableDescription.contains("TVUBAT", ignoreCase = true)) &&
                m.zAxis.isNotEmpty()
        }

        val pfiSplitCatalog = PfiShareCalculator.enumerateDs1PfiShareTables(tables)
        val pfiSplitWarmMap = pfiSplitCatalog.nativeWarm ?: tables.firstOrNull { (d, m) ->
            (d.tableDescription.contains("InjSys_facPrtnPfiGdiHomNrmWrm_GM", ignoreCase = true) ||
                d.tableName.equals("PFI share normal op HOM warm", ignoreCase = true)) &&
                m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2
        }

        val hasPortInjection = pfiCatalog.hasSwitchSlots ||
            pfiMap != null ||
            tvubPfiMap != null ||
            pfiSplitCatalog.hasDs1Slots ||
            pfiSplitWarmMap != null

        val pfiSwitches = extractSwitches(pfiCatalog)
        val gdiSwitches = extractSwitches(gdiCatalog)
        val splitSwitches = extractPfiSplitSwitches(pfiSplitCatalog)
        val loggedSwitch = loadedLogData?.let { PfiShareCalculator.extractLoggedMapSwitch(it) }

        val selectedPortSwitch = if (state.port.selectedSwitch in pfiSwitches) {
            state.port.selectedSwitch
        } else {
            resolveDefaultMapSwitch(pfiSwitches, loggedSwitch)
        }
        val selectedDirectSwitch = if (state.direct.selectedSwitch in gdiSwitches) {
            state.direct.selectedSwitch
        } else {
            resolveDefaultMapSwitch(gdiSwitches, loggedSwitch)
        }
        val selectedSplitSwitch = when {
            !state.split.userOverrodeSwitch && loggedSwitch != null && loggedSwitch in splitSwitches -> loggedSwitch
            state.split.selectedSwitch in splitSwitches -> state.split.selectedSwitch
            else -> resolveDefaultMapSwitch(splitSwitches, loggedSwitch)
        }

        val (portBeforeE0, portBeforeE100) = resolveSlotBeforeValues(pfiCatalog, pfiMap, selectedPortSwitch)
        val (directBeforeE0, directBeforeE100) = resolveSlotBeforeValues(gdiCatalog, gdiMap, selectedDirectSwitch)

        val binKrkateContext = PfiShareCalculator.resolveBinKrkateContext(tables, loadedLogData)
        val prevAutoPort = state.split.lastAutoPortKrkte
            ?: state.split.binKrkateContext?.blendedPfiKrkate?.let { format6(it) }
        val prevAutoDi = state.split.lastAutoDiKrkte
            ?: state.split.binKrkateContext?.blendedGdiKrkate?.let { format6(it) }
        val autoPortFormatted = binKrkateContext?.blendedPfiKrkate?.let { format6(it) }
            ?: portBeforeE0?.let { format6(it) }
        val autoDiFormatted = binKrkateContext?.blendedGdiKrkate?.let { format6(it) }
            ?: directBeforeE0?.let { format6(it) }

        val refreshPort = (state.split.portKrkte.isBlank() || state.split.portKrkte == prevAutoPort) &&
            autoPortFormatted != null
        val refreshDi = (state.split.diKrkte.isBlank() || state.split.diKrkte == prevAutoDi) &&
            autoDiFormatted != null
        val nextPortKrkte = if (refreshPort) autoPortFormatted!! else state.split.portKrkte
        val nextDiKrkte = if (refreshDi) autoDiFormatted!! else state.split.diKrkte

        val targetDiText = if (!state.split.targetDiUserEdited) {
            val defaultMs = Med17InjectorCalculator.defaultTargetDiOnTimeMs(
                binFileName = cal.binFile?.name,
                tables = tables,
                directInjectorFlowCcMin = directInjectorFlowCcMin,
                gdiKrkateMsPerPct = binKrkateContext?.blendedGdiKrkate ?: directBeforeE0,
            )
            String.format(Locale.ROOT, "%.1f", defaultMs)
        } else {
            state.split.targetDiOnTimeMs
        }

        val updated = state.copy(
            binLoaded = cal.binLoaded,
            binFileName = if (cal.binLoaded) cal.binFile?.name else null,
            binReading = cal.isReading,
            rereadPending = cal.isRereadPending,
            hasPortInjection = hasPortInjection,
            port = state.port.copy(
                pfiMap = pfiMap,
                catalog = pfiCatalog,
                switches = pfiSwitches,
                selectedSwitch = selectedPortSwitch,
                beforeE0 = portBeforeE0,
                beforeE100 = portBeforeE100,
                tvubPfiMap = tvubPfiMap,
                ds1Slots = ds1PfiSlots,
            ),
            direct = state.direct.copy(
                gdiMap = gdiMap,
                catalog = gdiCatalog,
                switches = gdiSwitches,
                selectedSwitch = selectedDirectSwitch,
                beforeE0 = directBeforeE0,
                beforeE100 = directBeforeE100,
            ),
            split = state.split.copy(
                targetDiOnTimeMs = targetDiText,
                portKrkte = nextPortKrkte,
                diKrkte = nextDiKrkte,
                lastAutoPortKrkte = if (refreshPort) autoPortFormatted else prevAutoPort,
                lastAutoDiKrkte = if (refreshDi) autoDiFormatted else prevAutoDi,
                pfiSplitCatalog = pfiSplitCatalog,
                pfiSplitWarmMap = pfiSplitWarmMap,
                switches = splitSwitches,
                selectedSwitch = selectedSplitSwitch,
                loggedSwitch = loggedSwitch,
                binKrkateContext = binKrkateContext,
            ),
        )
        return recomputePfiShare(recomputeTvub(recomputeInjectorCalculations(updated)), loadedLogData)
    }

    fun recomputeInjectorCalculations(state: DualInjectionUiState): DualInjectionUiState {
        val ef = state.engineFuel
        val portEval = evaluateInjector(
            ef = ef,
            flowText = state.port.flowRate,
            ratedPressureText = state.port.ratedPressure,
            ecuRefPressureText = state.port.ecuReferencePressure,
        )
        val directEval = evaluateInjector(
            ef = ef,
            flowText = state.direct.flowRate,
            ratedPressureText = state.direct.ratedPressure,
            ecuRefPressureText = state.direct.ecuReferencePressure,
        )
        return state.copy(
            port = state.port.copy(
                result = portEval.first,
                errorMessage = portEval.second,
            ),
            direct = state.direct.copy(
                result = directEval.first,
                errorMessage = directEval.second,
            ),
        )
    }

    fun recomputeTvub(state: DualInjectionUiState, forceRecalc: Boolean = false): DualInjectionUiState {
        val port = state.port
        val binTvub = port.tvubPfiMap?.second
        if (binTvub == null) {
            return state.copy(port = port.copy(tvubCalculatedMap = null, tvubError = null))
        }
        if (port.tvubEdited && !forceRecalc && port.tvubCalculatedMap != null && sameDimensions(port.tvubCalculatedMap, binTvub)) {
            return state
        }
        return try {
            val pairs = DualInjectionUiMapper.parseTvubPairs(port.tvubPairs)
            val deadTime14v = DualInjectionUiMapper.parseOptionalNonNegativeDouble(port.tvubDeadTime14v, "Dead time at 14 V")
            val calculated = if (pairs.isNotEmpty() || deadTime14v > 0.0) {
                Med17InjectorCalculator.computePortTvub(
                    deadTimeAt14vMs = deadTime14v,
                    voltageTableMs = pairs,
                    targetMap = binTvub,
                )
            } else {
                Map3d(binTvub)
            }
            state.copy(
                port = port.copy(
                    tvubCalculatedMap = calculated,
                    tvubEdited = if (forceRecalc) false else port.tvubEdited,
                    tvubError = null,
                ),
            )
        } catch (e: Exception) {
            state.copy(
                port = port.copy(
                    tvubCalculatedMap = null,
                    tvubError = e.message ?: "Invalid dead time input",
                ),
            )
        }
    }

    fun recomputePfiShare(
        state: DualInjectionUiState,
        loadedLogData: Map<Med17LogFileContract.Header, List<Double>>?,
        preserveEditedGrid: Boolean = true,
    ): DualInjectionUiState {
        val split = state.split
        val activeTarget = resolveDisplayedPfiTable(split)
        val currentPctMap = activeTarget?.second?.let { toPercentMap(it) }
        if (!split.hasDefinition || activeTarget == null || currentPctMap == null) {
            return state.copy(
                split = split.copy(
                    currentTableMap = currentPctMap,
                    suggestedTableMap = null,
                    changeTableMap = null,
                    loggedDiPoints = emptyList(),
                    suggestedDiPoints = emptyList(),
                ),
            )
        }

        return try {
            val targetDi = DualInjectionUiMapper.parseRequiredPositiveDouble(split.targetDiOnTimeMs, "Target DI on-time")
            val pKrkte = DualInjectionUiMapper.parseRequiredPositiveDouble(
                split.portKrkte.ifBlank { state.port.beforeE0?.let(::format6) ?: "" },
                "KRKATE_PFI",
            )
            val dKrkte = DualInjectionUiMapper.parseRequiredPositiveDouble(
                split.diKrkte.ifBlank { state.direct.beforeE0?.let(::format6) ?: "" },
                "KRKATE_GDI",
            )
            val pressureCtx = buildPressureContext(split)
            val loadBins = loadedLogData?.let { PfiShareCalculator.selectLoadBinsForLog(it) }
                ?: PfiShareCalculator.DEFAULT_2D_LOAD_BINS

            val hasLogDi = loadedLogData?.get(Med17LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER)
                ?.any { it.isFinite() && it > 0.05 } == true

            val (logDriven, reverse) = if (loadedLogData != null && hasLogDi) {
                val tuned = PfiShareCalculator.autoTunePfiFromLog(
                    logData = loadedLogData,
                    targetDiOnTimeMs = targetDi,
                    rpmBins = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
                    loadBins = loadBins,
                    portKrkte = pKrkte,
                    directKrkte = dKrkte,
                    diMaxOnTimeMs = targetDi,
                    pressureContext = pressureCtx,
                    targetMapSwitch = split.selectedSwitch.takeIf { split.switches.isNotEmpty() },
                )
                tuned to tuned.reverseResult
            } else {
                null to PfiShareCalculator.reverseCalculate(
                    targetDiOnTimeMs = targetDi,
                    rpmBins = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
                    loadBins = loadBins,
                    portKrkte = pKrkte,
                    directKrkte = dKrkte,
                    diMaxOnTimeMs = targetDi,
                    pressureContext = pressureCtx,
                )
            }

            val autoResampledPct = toPercentMap(
                PfiShareCalculator.resampleForPfiSplitMap(reverse, activeTarget.second, zOnly = false),
            )
            val suggestedPct = if (preserveEditedGrid && split.suggestedEdited &&
                split.suggestedTableMap != null && sameDimensions(split.suggestedTableMap, currentPctMap)
            ) {
                split.suggestedTableMap
            } else {
                autoResampledPct
            }
            val changeMap = computeDeltaMap(suggestedPct, currentPctMap)
            val (loggedPts, suggestedPts) = extractFullLoadDiCurves(
                logDriven = logDriven,
                reverse = reverse,
                portKrkte = pKrkte,
                directKrkte = dKrkte,
                pressureCtx = pressureCtx,
            )
            val legacyTargets = PfiShareCalculator.resolvePfiWriteTargets(
                catalog = split.pfiSplitCatalog,
                scope = if (split.pfiSplitCatalog.hasDs1Slots) PfiShareCalculator.PfiWriteScope.ACTIVE_SWITCH else PfiShareCalculator.PfiWriteScope.NATIVE_ONLY,
                mapSwitch = logDriven?.mapSwitch ?: split.binKrkateContext?.mapSwitchIndex ?: split.selectedSwitch,
                ethanolPercent = logDriven?.ethanolPercent ?: split.binKrkateContext?.ethanolPercent,
                includeNative = false,
                fallbackNative = split.pfiSplitWarmMap,
            )

            state.copy(
                split = split.copy(
                    hasLogDiTime = hasLogDi,
                    reverseResult = reverse,
                    logDrivenResult = logDriven,
                    currentTableMap = currentPctMap,
                    suggestedTableMap = suggestedPct,
                    changeTableMap = changeMap,
                    suggestedEdited = if (preserveEditedGrid) split.suggestedEdited else false,
                    loggedDiPoints = loggedPts,
                    suggestedDiPoints = suggestedPts,
                    resolvedPfiTargets = legacyTargets,
                    errorMessage = null,
                ),
            )
        } catch (e: Exception) {
            state.copy(
                split = split.copy(
                    currentTableMap = currentPctMap,
                    suggestedTableMap = null,
                    changeTableMap = null,
                    reverseResult = null,
                    logDrivenResult = null,
                    loggedDiPoints = emptyList(),
                    suggestedDiPoints = emptyList(),
                    errorMessage = e.message ?: "Calculation error",
                ),
            )
        }
    }

    fun resolveInjectorWriteBatch(
        catalog: MapWriteTargetPolicy.SwitchCatalog,
        nativeMap: Pair<TableDefinition, Map3d>?,
        selectedSwitch: Int,
        allSwitches: Boolean,
        result: Med17InjectorResult,
    ): List<Pair<TableDefinition, Map3d>> {
        val writes = mutableListOf<Pair<TableDefinition, Map3d>>()
        val seen = HashSet<Int>()
        fun addScalar(def: TableDefinition?, value: Double) {
            if (def != null && seen.add(def.zAxis.address)) {
                writes += def to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(value)))
            }
        }
        if (catalog.hasSwitchSlots) {
            if (allSwitches) {
                catalog.gasolineSlots.forEach { addScalar(it.definition, result.krkteE0MsPerPct) }
                catalog.ethanolSlots.forEach { addScalar(it.definition, result.krkteE100MsPerPct) }
                addScalar(nativeMap?.first ?: catalog.nativeTables.firstOrNull()?.first, result.krkteE0MsPerPct)
            } else {
                val gas = catalog.gasolineSlots.firstOrNull { it.mapSwitchIndex == selectedSwitch }
                val eth = catalog.ethanolSlots.firstOrNull { it.mapSwitchIndex == selectedSwitch }
                addScalar(gas?.definition, result.krkteE0MsPerPct)
                addScalar(eth?.definition, result.krkteE100MsPerPct)
            }
        } else {
            addScalar(nativeMap?.first ?: catalog.nativeTables.firstOrNull()?.first, result.krkteE0MsPerPct)
        }
        return writes
    }

    fun resolvePfiShareWriteBatch(split: SplitCalculatorTabState): List<Pair<TableDefinition, Map3d>> {
        val catalog = split.pfiSplitCatalog
        val scope = when {
            !catalog.hasDs1Slots -> PfiShareCalculator.PfiWriteScope.NATIVE_ONLY
            split.allSwitches -> PfiShareCalculator.PfiWriteScope.ALL_WARM_AND_AVG_TEMP
            else -> PfiShareCalculator.PfiWriteScope.ACTIVE_SWITCH
        }
        // Pass ethanolPercent = null on ACTIVE_SWITCH so "Map switch n" writes BOTH Gasoline n and Ethanol n.
        val targets = PfiShareCalculator.resolvePfiWriteTargets(
            catalog = catalog,
            scope = scope,
            mapSwitch = split.selectedSwitch,
            ethanolPercent = null,
            includeNative = false,
            fallbackNative = split.pfiSplitWarmMap,
        )
        val reverse = split.reverseResult
        val edited = split.suggestedTableMap
        return targets.mapNotNull { (def, binMap) ->
            val zOnly = when {
                split.suggestedEdited && edited != null -> resampleEditedPercentGrid(edited, binMap)
                reverse != null -> PfiShareCalculator.resampleForPfiSplitMap(reverse, binMap, zOnly = true)
                edited != null -> resampleEditedPercentGrid(edited, binMap)
                else -> return@mapNotNull null
            }
            def to zOnly
        }
    }

    fun computeDeltaMap(suggested: Map3d, current: Map3d): Map3d {
        val rows = minOf(suggested.zAxis.size, current.zAxis.size)
        val cols = if (rows > 0) minOf(suggested.zAxis[0].size, current.zAxis[0].size) else 0
        val deltaZ = Array(rows) { r ->
            Array(cols) { c ->
                suggested.zAxis[r][c] - current.zAxis[r][c]
            }
        }
        return Map3d(current.xAxis.copyOf(), current.yAxis.copyOf(), deltaZ)
    }

    fun resolveDisplayedPfiTable(split: SplitCalculatorTabState): Pair<TableDefinition, Map3d>? {
        val cat = split.pfiSplitCatalog
        if (!cat.hasDs1Slots) return cat.nativeWarm ?: split.pfiSplitWarmMap
        val gas = cat.warmGasoline.firstOrNull { it.mapSwitchIndex == split.selectedSwitch }
            ?: cat.warmGasoline.firstOrNull()
        val eth = cat.warmEthanol.firstOrNull { it.mapSwitchIndex == split.selectedSwitch }
            ?: cat.warmEthanol.firstOrNull()
        val ethPct = split.binKrkateContext?.ethanolPercent
        val chosen = if (ethPct != null && ethPct >= 60.0) (eth ?: gas) else (gas ?: eth)
        return chosen?.let { it.definition to it.map } ?: cat.nativeWarm ?: split.pfiSplitWarmMap
    }

    fun format6(value: Double): String = String.format(Locale.ROOT, "%.6f", value)

    fun format4(value: Double): String = String.format(Locale.ROOT, "%.4f", value)

    fun formatDeltaPercent(before: Double?, after: Double?): String? {
        if (before == null || after == null || !before.isFinite() || !after.isFinite() || abs(before) < 1e-12) {
            return null
        }
        val pct = ((after - before) / before) * 100.0
        val raw = String.format(Locale.ROOT, "%+.1f %%", pct)
        return if (raw.startsWith("-")) "−" + raw.substring(1) else raw
    }

    fun formatCompact(value: Double): String {
        if (!value.isFinite()) return ""
        val s = String.format(Locale.ROOT, "%.4f", value).trimEnd('0')
        return if (s.endsWith('.')) "${s}0" else s
    }

    private fun evaluateInjector(
        ef: Med17EngineFuelInputs,
        flowText: String,
        ratedPressureText: String,
        ecuRefPressureText: String,
    ): Pair<Med17InjectorResult?, String?> = try {
        val input = Med17InjectorInput(
            airDensityGramsPerDm3 = DualInjectionUiMapper.parseRequiredPositiveDouble(ef.airDensity, "Air density"),
            engineDisplacementLiters = DualInjectionUiMapper.parseRequiredPositiveDouble(ef.displacement, "Engine displacement"),
            cylinderCount = DualInjectionUiMapper.parseRequiredPositiveInt(ef.cylinders, "Number of cylinders"),
            ratedFlowCcPerMin = DualInjectionUiMapper.parseRequiredPositiveDouble(flowText, "Injector size"),
            ratedPressureBar = DualInjectionUiMapper.parseRequiredPositiveDouble(ratedPressureText, "Rated pressure"),
            ecuReferencePressureBar = DualInjectionUiMapper.parseRequiredPositiveDouble(ecuRefPressureText, "ECU reference pressure"),
            e0Fuel = Med17FuelSpec(
                densityGramsPerCm3 = DualInjectionUiMapper.parseRequiredPositiveDouble(ef.e0Density, "E0 density"),
                stoichAfr = DualInjectionUiMapper.parseRequiredPositiveDouble(ef.e0Afr, "E0 stoichiometric AFR"),
            ),
            e100Fuel = Med17FuelSpec(
                densityGramsPerCm3 = DualInjectionUiMapper.parseRequiredPositiveDouble(ef.e100Density, "E100 density"),
                stoichAfr = DualInjectionUiMapper.parseRequiredPositiveDouble(ef.e100Afr, "E100 stoichiometric AFR"),
            ),
        )
        Med17InjectorCalculator.calculate(input) to null
    } catch (e: Exception) {
        null to (e.message ?: "Invalid injector input")
    }

    private fun extractSwitches(catalog: MapWriteTargetPolicy.SwitchCatalog): List<Int> =
        (catalog.gasolineSlots.map { it.mapSwitchIndex } + catalog.ethanolSlots.map { it.mapSwitchIndex })
            .distinct()
            .sorted()

    private fun extractPfiSplitSwitches(catalog: PfiShareCalculator.Ds1PfiShareCatalog): List<Int> =
        (catalog.warmGasoline.map { it.mapSwitchIndex } + catalog.warmEthanol.map { it.mapSwitchIndex })
            .distinct()
            .sorted()

    private fun resolveSlotBeforeValues(
        catalog: MapWriteTargetPolicy.SwitchCatalog,
        nativeMap: Pair<TableDefinition, Map3d>?,
        selectedSwitch: Int,
    ): Pair<Double?, Double?> {
        val nativeVal = nativeMap?.second?.zAxis?.firstOrNull()?.firstOrNull()
        if (!catalog.hasSwitchSlots) return nativeVal to null
        val gasVal = catalog.gasolineSlots.firstOrNull { it.mapSwitchIndex == selectedSwitch }
            ?.map?.zAxis?.firstOrNull()?.firstOrNull() ?: nativeVal
        val ethVal = catalog.ethanolSlots.firstOrNull { it.mapSwitchIndex == selectedSwitch }
            ?.map?.zAxis?.firstOrNull()?.firstOrNull()
        return gasVal to ethVal
    }

    private fun buildPressureContext(split: SplitCalculatorTabState): InjectionPressureContext {
        if (split.pressureAlreadyCompensated) {
            return InjectionPressureContext(mode = PressureCompensationMode.ALREADY_COMPENSATED)
        }
        val refPfi = split.referencePfiPressure.toDoubleOrNull() ?: 3.0
        val opPfi = split.operatingPfiRailPressure.toDoubleOrNull() ?: 4.0
        val opMan = split.operatingManifoldPressure.toDoubleOrNull() ?: 0.0
        val refGdi = split.referenceGdiPressure.toDoubleOrNull() ?: 240.0
        val opGdi = split.operatingGdiPressure.toDoubleOrNull() ?: 240.0
        return InjectionPressureContext(
            mode = PressureCompensationMode.REFERENCE_TO_OPERATING,
            referencePfiDifferentialBar = refPfi,
            operatingPfiRailGaugeBar = opPfi,
            operatingManifoldGaugeBar = opMan,
            referenceGdiRailBarAbsolute = refGdi,
            operatingGdiRailBarAbsolute = opGdi,
        )
    }

    private fun toPercentMap(map: Map3d): Map3d {
        val maxZ = map.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 1.0
        val scale = if (maxZ <= 1.5) 100.0 else 1.0
        val outZ = Array(map.zAxis.size) { r ->
            Array(map.zAxis[r].size) { c ->
                (map.zAxis[r][c] * scale).coerceIn(0.0, 100.0)
            }
        }
        return Map3d(map.xAxis.copyOf(), map.yAxis.copyOf(), outZ)
    }

    private fun resampleEditedPercentGrid(editedPctMap: Map3d, targetBinMap: Map3d): Map3d {
        val targetMaxZ = targetBinMap.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 1.0
        val targetIsPercent = targetMaxZ > 1.5
        val maxFraction8Bit = 255.0 / 256.0
        val rows = targetBinMap.zAxis.size
        val cols = targetBinMap.zAxis[0].size
        val sameShape = sameDimensions(editedPctMap, targetBinMap) &&
            editedPctMap.xAxis.contentEquals(targetBinMap.xAxis) &&
            editedPctMap.yAxis.contentEquals(targetBinMap.yAxis)
        val outZ = Array(rows) { r ->
            Array(cols) { c ->
                val pct = if (sameShape) {
                    editedPctMap.zAxis[r][c].coerceIn(0.0, 100.0)
                } else {
                    editedPctMap.lookup(targetBinMap.xAxis[c], targetBinMap.yAxis[r]).coerceIn(0.0, 100.0)
                }
                if (targetIsPercent) pct else (pct / 100.0).coerceAtMost(maxFraction8Bit)
            }
        }
        return Map3d(emptyArray(), emptyArray(), outZ)
    }

    private fun extractFullLoadDiCurves(
        logDriven: LogDrivenPfiTuneResult?,
        reverse: ReversePfiResult,
        portKrkte: Double,
        directKrkte: Double,
        pressureCtx: InjectionPressureContext,
    ): Pair<List<Pair<Double, Double>>, List<Pair<Double, Double>>> {
        val rpms = reverse.rpmAxis
        val loads = reverse.loadAxis
        val peakCol = (loads.size - 1).coerceAtLeast(0)
        val loggedPts = mutableListOf<Pair<Double, Double>>()
        val suggestedPts = mutableListOf<Pair<Double, Double>>()

        fun analyticalDiMs(r: Int, c: Int): Double {
            val pfiPct = reverse.suggestedPfiShare.getOrNull(r)?.getOrNull(c) ?: 0.0
            val load = loads.getOrNull(c) ?: 100.0
            return PfiShareCalculator.calculateInjectionOnTime(
                rpm = rpms[r],
                loadPercent = load,
                pfiSharePercent = pfiPct,
                portKrkte = portKrkte,
                directKrkte = directKrkte,
                pressureContext = pressureCtx,
            ).directOnTimeMs
        }

        if (logDriven != null) {
            for (r in rpms.indices) {
                val loggedRow = logDriven.loggedDiOnTime2d.getOrNull(r)
                val predRow = logDriven.predictedDiOnTime2d.getOrNull(r)
                val peakLoggedCol = loggedRow?.indices?.lastOrNull { c ->
                    loggedRow[c].isFinite() && loggedRow[c] > 0.05
                }
                if (peakLoggedCol != null) {
                    loggedPts.add(rpms[r] to loggedRow[peakLoggedCol])
                    val pred = predRow?.getOrNull(peakLoggedCol)?.takeIf { it.isFinite() }
                        ?: analyticalDiMs(r, peakLoggedCol)
                    if (pred.isFinite()) suggestedPts.add(rpms[r] to pred)
                } else {
                    val pred = analyticalDiMs(r, peakCol)
                    if (pred.isFinite()) suggestedPts.add(rpms[r] to pred)
                }
            }
        } else {
            for (r in rpms.indices) {
                val di = analyticalDiMs(r, peakCol)
                if (di.isFinite()) suggestedPts.add(rpms[r] to di)
            }
        }
        return loggedPts to suggestedPts
    }

    private fun sameDimensions(a: Map3d, b: Map3d): Boolean =
        a.zAxis.size == b.zAxis.size &&
            a.zAxis.indices.all { r -> a.zAxis[r].size == b.zAxis[r].size }
}
