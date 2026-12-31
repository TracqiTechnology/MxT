package ui.screens.dualinjection

import data.contract.Med17LogFileContract
import data.parser.csv.WithheldCsvMap
import data.parser.xdf.TableDefinition
import data.project.CarHardware
import domain.math.map.Map3d
import domain.math.with
import domain.model.krkte.KrkteCalculator
import domain.model.krkte.krkateValue
import domain.model.med17.rows.BlendKind
import domain.model.med17.rows.Ds1BlendCurves
import domain.model.med17.switches.Med17FuelBank
import domain.model.pfi.InjectionPressureContext
import domain.model.pfi.LogDrivenPfiTuneResult
import domain.model.pfi.Med17FuelSpec
import domain.model.pfi.Med17InjectorCalculator
import domain.model.pfi.Med17InjectorInput
import domain.model.pfi.Med17InjectorResult
import domain.model.pfi.PfiShareCalculator
import domain.model.pfi.PfiShareResult
import domain.model.pfi.PressureCompensationMode
import domain.model.pfi.ReversePfiResult
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.DualInjectionSettings
import domain.port.PrimaryFuelingSettings
import domain.session.buildPfiShareWriteBatch
import domain.session.calculatePfiReversal
import domain.session.normalizeReferenceGdiPressureBar
import domain.session.planPfiShareWriteBatch
import ecu.api.MapWriteTargetPolicy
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
        hardware: CarHardware = CarHardware(),
    ): DualInjectionUiState {
        val engineFuel = Med17EngineFuelInputs(
            airDensity = formatCompact(primary.airDensity),
            displacement = if (hardware.displacementUnset) "" else formatCompact(primary.displacement),
            cylinders = if (hardware.cylindersUnset) "" else primary.numCylinders.toString(),
            e0Density = formatCompact(primary.e0Density),
            e0Afr = formatCompact(primary.e0Afr),
            e100Density = formatCompact(primary.e100Density),
            e100Afr = formatCompact(primary.e100Afr),
            nativeDensity = formatCompact(primary.gasolineGramsPerCubicCentimeter),
            nativeAfr = formatCompact(primary.stoichiometricAfr),
        )
        val pfiRef = dual.referencePortDifferentialPressureBar.takeIf { it > 0.0 }
            ?: Med17InjectorCalculator.DEFAULT_PFI_REFERENCE_PRESSURE_BAR
        val gdiRef = normalizeReferenceGdiPressureBar(dual.referenceDirectPressureBarAbsolute)
        val pfiFlow = dual.portInjectorFlowRateCcMin.takeIf { it > 0.0 } ?: 145.0
        val gdiFlow = dual.directInjectorFlowRateCcMin.takeIf { it > 0.0 } ?: 1077.0

        val seeded = state.copy(
            engineFuel = engineFuel,
            port = state.port.copy(
                flowRate = formatCompact(pfiFlow),
                ratedPressure = formatCompact(Med17InjectorCalculator.DEFAULT_PFI_REFERENCE_PRESSURE_BAR),
                oldFlowRate = formatCompact(pfiFlow),
                oldPressure = formatCompact(pfiRef),
                newPressure = formatCompact(pfiRef),
                tvubDeadTime14v = if (dual.portInjectorDeadTimeMs > 0.0) formatCompact(dual.portInjectorDeadTimeMs) else state.port.tvubDeadTime14v,
            ),
            direct = state.direct.copy(
                flowRate = formatCompact(gdiFlow),
                ratedPressure = formatCompact(Med17InjectorCalculator.DEFAULT_GDI_REFERENCE_PRESSURE_BAR),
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

    /** Whether the definition and BIN that are open have port injectors: a map, a switch slot or a share table of theirs. */
    fun hasPortInjection(calibration: CalibrationRepository, policy: MapWriteTargetPolicy): Boolean =
        calibration.findMap(CalibrationMapSlot.KRKTE_PFI) != null ||
            calibration.findMap(CalibrationMapSlot.TVUB_PFI) != null ||
            hasPortInjection(calibration.state.value.tables, policy)

    /** The same, from [tables] alone: what New car asks before the car has any map assigned. */
    fun hasPortInjection(tables: List<Pair<TableDefinition, Map3d>>, policy: MapWriteTargetPolicy): Boolean {
        val pfiCatalog = policy.discoverTargets(MapWriteTargetPolicy.CalibrationMapFamily.KRKATE_PFI, tables)
        return pfiCatalog.hasSwitchSlots ||
            pfiCatalog.nativeTables.isNotEmpty() ||
            findPortTvub(tables) != null ||
            PfiShareCalculator.enumerateDs1PfiShareTables(tables).hasDs1Slots ||
            findWarmPfiShare(tables) != null
    }

    private fun findPortTvub(tables: List<Pair<TableDefinition, Map3d>>) = tables.firstOrNull { (d, m) ->
        (d.tableName.contains("TVUB", ignoreCase = true) || d.tableDescription.contains("TVUBAT", ignoreCase = true)) &&
            m.zAxis.isNotEmpty()
    }

    private fun findWarmPfiShare(tables: List<Pair<TableDefinition, Map3d>>) =
        PfiShareCalculator.enumerateDs1PfiShareTables(tables).nativeWarm
            ?: tables.firstOrNull { (d, m) ->
                (d.tableDescription.contains("InjSys_facPrtnPfiGdiHomNrmWrm_GM", ignoreCase = true) ||
                    d.tableName.equals("PFI share normal op HOM warm", ignoreCase = true)) &&
                    m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2
            }

    private fun withheldReason(withheld: List<WithheldCsvMap>, vararg tokens: String): String? =
        withheld.firstOrNull { w ->
            tokens.any { token -> w.name.contains(token, ignoreCase = true) }
        }?.reason

    fun projectCalibration(
        state: DualInjectionUiState,
        calibration: CalibrationRepository,
        policy: MapWriteTargetPolicy,
        loadedLogData: Map<Med17LogFileContract.Header, List<Double>>?,
        directInjectorFlowCcMin: Double?,
        hardware: CarHardware = CarHardware(),
    ): DualInjectionUiState {
        val cal = calibration.state.value
        val tables = cal.tables
        val withheld = cal.withheldDefinitions

        val pfiCatalog = policy.discoverTargets(MapWriteTargetPolicy.CalibrationMapFamily.KRKATE_PFI, tables)
        val gdiCatalog = policy.discoverTargets(MapWriteTargetPolicy.CalibrationMapFamily.KRKATE_GDI, tables)
        val pfiMap = calibration.findMap(CalibrationMapSlot.KRKTE_PFI) ?: pfiCatalog.nativeTables.firstOrNull()
        val gdiMap = calibration.findMap(CalibrationMapSlot.KRKTE_GDI) ?: gdiCatalog.nativeTables.firstOrNull()
        val ds1PfiSlots = KrkteCalculator.enumerateDs1Slots(tables, isGdi = false)
        val tvubPfiMap = calibration.findMap(CalibrationMapSlot.TVUB_PFI) ?: findPortTvub(tables)

        val pfiSplitCatalog = PfiShareCalculator.enumerateDs1PfiShareTables(tables)
        val pfiSplitWarmMap = findWarmPfiShare(tables)

        val hasPortInjection = hasPortInjection(calibration, policy)

        val pfiSwitches = extractSwitches(pfiCatalog)
        val gdiSwitches = extractSwitches(gdiCatalog)
        val splitSwitches = extractPfiSplitSwitches(pfiSplitCatalog)
        val loggedSwitch = loadedLogData?.let { PfiShareCalculator.extractLoggedMapSwitch(it) }

        val switchSelection = hardware.fuelSwitchSelection
        val pickerSwitches = switchSelection.pickerSwitches(splitSwitches, setOfNotNull(loggedSwitch))
        val targetSplitSwitches = switchSelection.targetSwitches(splitSwitches, setOfNotNull(loggedSwitch))
        val selectedSplitSwitch = when {
            splitSwitches.isEmpty() -> state.split.selectedSwitch
            loggedSwitch != null && loggedSwitch in targetSplitSwitches -> loggedSwitch
            targetSplitSwitches.isNotEmpty() -> targetSplitSwitches.first()
            else -> splitSwitches.first()
        }
        val selectedPortSwitch = loggedSwitch?.takeIf { it in pfiSwitches } ?: pfiSwitches.firstOrNull() ?: 0
        val selectedDirectSwitch = loggedSwitch?.takeIf { it in gdiSwitches } ?: gdiSwitches.firstOrNull() ?: 0

        val (portBeforeE0, portBeforeE100) = resolveSlotBeforeValues(pfiCatalog, pfiMap, selectedPortSwitch)
        val (directBeforeE0, directBeforeE100) = resolveSlotBeforeValues(gdiCatalog, gdiMap, selectedDirectSwitch)

        val pfiNativeOnly = !pfiCatalog.hasSwitchSlots && pfiMap != null
        val gdiNativeOnly = !gdiCatalog.hasSwitchSlots && gdiMap != null
        val activeE0Factor = hardware.dnwaFuelTrimFactors.activeFactor(Med17FuelBank.GASOLINE, tables)
        val activeE100Factor = hardware.dnwaFuelTrimFactors.activeFactor(Med17FuelBank.ETHANOL, tables)

        val rowSwitches = targetSplitSwitches.toSet().takeIf { splitSwitches.isNotEmpty() && it.isNotEmpty() }
        val binKrkateContext = PfiShareCalculator.resolveBinKrkateContext(
            tables,
            loadedLogData,
            selectedSwitch = selectedSplitSwitch.takeIf { splitSwitches.isNotEmpty() },
            rowSwitches = rowSwitches,
            namedPortKrkate = krkateValue(pfiMap),
            namedDirectKrkate = krkateValue(gdiMap),
        )
        val nextUseExtendedLoadBins = if (state.split.useExtendedLoadBinsUserEdited) {
            state.split.useExtendedLoadBins
        } else if (loadedLogData != null) {
            PfiShareCalculator.selectLoadBinsForLog(loadedLogData, rowSwitches = rowSwitches)
                .contentEquals(PfiShareCalculator.EXTENDED_2D_LOAD_BINS)
        } else {
            state.split.useExtendedLoadBins
        }
        val prevAutoPort = state.split.lastAutoPortKrkte
            ?: state.split.binKrkateContext?.blendedPfiKrkate?.let { format6(it) }
        val prevAutoDi = state.split.lastAutoDiKrkte
            ?: state.split.binKrkateContext?.blendedGdiKrkate?.let { format6(it) }
        val autoPortFormatted = binKrkateContext?.blendedPfiKrkate?.let { format6(it) }
            ?: portBeforeE0?.let { format6(it) }
        val autoDiFormatted = binKrkateContext?.blendedGdiKrkate?.let { format6(it) }
            ?: directBeforeE0?.let { format6(it) }

        val settled = cal.binLoaded && !cal.isReading && !cal.isRereadPending
        val refreshPort = (state.split.portKrkte.isBlank() || state.split.portKrkte == prevAutoPort) &&
            (autoPortFormatted != null || settled)
        val refreshDi = (state.split.diKrkte.isBlank() || state.split.diKrkte == prevAutoDi) &&
            (autoDiFormatted != null || settled)
        val nextPortKrkte = if (refreshPort) autoPortFormatted.orEmpty() else state.split.portKrkte
        val nextDiKrkte = if (refreshDi) autoDiFormatted.orEmpty() else state.split.diKrkte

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
                activeE0TrimFactor = if (pfiNativeOnly) 1.0 else activeE0Factor,
                activeE100TrimFactor = if (pfiNativeOnly) 1.0 else activeE100Factor,
                beforeE0 = portBeforeE0,
                beforeE100 = portBeforeE100,
                missingMapReason = if (!pfiCatalog.hasSwitchSlots && pfiMap == null) {
                    withheldReason(withheld, "KRKATE_PFI", "KRKATEPFI", "KRKTE_PFI")
                } else null,
                tvubPfiMap = tvubPfiMap,
                tvubMissingReason = if (tvubPfiMap == null) {
                    withheldReason(withheld, "TVUB", "TVUBAT")
                } else null,
                ds1Slots = ds1PfiSlots,
            ),
            direct = state.direct.copy(
                gdiMap = gdiMap,
                catalog = gdiCatalog,
                switches = gdiSwitches,
                selectedSwitch = selectedDirectSwitch,
                activeE0TrimFactor = if (gdiNativeOnly) 1.0 else activeE0Factor,
                activeE100TrimFactor = if (gdiNativeOnly) 1.0 else activeE100Factor,
                beforeE0 = directBeforeE0,
                beforeE100 = directBeforeE100,
                missingMapReason = if (!gdiCatalog.hasSwitchSlots && gdiMap == null) {
                    withheldReason(withheld, "KRKATE", "KRKTE")
                } else null,
            ),
            split = state.split.copy(
                targetDiOnTimeMs = targetDiText,
                portKrkte = nextPortKrkte,
                diKrkte = nextDiKrkte,
                lastAutoPortKrkte = if (refreshPort) autoPortFormatted else prevAutoPort,
                lastAutoDiKrkte = if (refreshDi) autoDiFormatted else prevAutoDi,
                pfiSplitCatalog = pfiSplitCatalog,
                pfiSplitWarmMap = pfiSplitWarmMap,
                missingMapReason = if (!pfiSplitCatalog.hasDs1Slots && pfiSplitCatalog.nativeWarm == null && pfiSplitWarmMap == null) {
                    withheldReason(withheld, "PFI share", "InjSys_facPrtnPfi")
                } else null,
                switches = splitSwitches,
                selectedSwitch = selectedSplitSwitch,
                selectedSwitches = pickerSwitches,
                allSwitches = switchSelection.all,
                loggedSwitch = loggedSwitch,
                binKrkateContext = binKrkateContext,
                useExtendedLoadBins = nextUseExtendedLoadBins,
            ),
        )
        return recomputePfiShare(recomputeTvub(recomputeInjectorCalculations(updated)), loadedLogData, tables, policy)
    }

    fun recomputeInjectorCalculations(state: DualInjectionUiState): DualInjectionUiState {
        val ef = state.engineFuel
        val portEval = evaluateInjector(
            ef = ef,
            nativeOnly = state.port.isNativeOnly,
            flowText = state.port.flowRate,
            ratedPressureText = state.port.ratedPressure,
            ecuReferenceBar = Med17InjectorCalculator.DEFAULT_PFI_REFERENCE_PRESSURE_BAR,
            activeE0TrimFactor = state.port.activeE0TrimFactor,
            activeE100TrimFactor = state.port.activeE100TrimFactor,
        )
        val directEval = evaluateInjector(
            ef = ef,
            nativeOnly = state.direct.isNativeOnly,
            flowText = state.direct.flowRate,
            ratedPressureText = state.direct.ratedPressure,
            ecuReferenceBar = Med17InjectorCalculator.DEFAULT_GDI_REFERENCE_PRESSURE_BAR,
            activeE0TrimFactor = state.direct.activeE0TrimFactor,
            activeE100TrimFactor = state.direct.activeE100TrimFactor,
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

    fun filePortKrkte(state: DualInjectionUiState): Double? =
        state.split.binKrkateContext?.blendedPfiKrkate ?: state.port.beforeE0

    fun fileDirectKrkte(state: DualInjectionUiState): Double? =
        state.split.binKrkateContext?.blendedGdiKrkate ?: state.direct.beforeE0

    fun recomputePfiShare(
        state: DualInjectionUiState,
        loadedLogData: Map<Med17LogFileContract.Header, List<Double>>?,
        tables: List<Pair<TableDefinition, Map3d>> = emptyList(),
        policy: MapWriteTargetPolicy? = null,
        preserveEditedGrid: Boolean = true,
    ): DualInjectionUiState {
        val split = state.split
        val activeTarget = resolveDisplayedPfiTable(split)
        val currentPctMap = activeTarget?.second?.let { toPercentMap(it) }
        val target = activeTarget?.second?.takeIf { split.hasDefinition }

        return try {
            val targetDi = DualInjectionUiMapper.parseRequiredPositiveDouble(split.targetDiOnTimeMs, "Target DI on-time")
            val pKrkte = filePortKrkte(state) ?: DualInjectionUiMapper.parseRequiredPositiveDouble(
                split.portKrkte,
                "KRKATE_PFI",
            )
            val dKrkte = fileDirectKrkte(state) ?: DualInjectionUiMapper.parseRequiredPositiveDouble(
                split.diKrkte,
                "KRKATE_GDI",
            )
            val pressureCtx = buildPressureContext(split)
            val lambda = DualInjectionUiMapper.parseRequiredPositiveDouble(split.targetLambdaText, "Target Lambda")
            val deadTime = DualInjectionUiMapper.parseOptionalNonNegativeDouble(split.portDeadTimeText, "PFI Dead Time (TVUB)")
            val diWindowDeg = parseDiWindow(split)
            val loadBins = if (split.useExtendedLoadBins) {
                PfiShareCalculator.EXTENDED_2D_LOAD_BINS
            } else {
                PfiShareCalculator.DEFAULT_2D_LOAD_BINS
            }

            val hasLogDi = loadedLogData?.get(Med17LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER)
                ?.any { it.isFinite() && it > 0.05 } == true

            val displaySwitch = if (split.pfiSplitCatalog.hasDs1Slots) {
                split.selectedSwitch.takeIf { it in split.switches } ?: split.switches.firstOrNull()
            } else null
            val displayBank = if (split.pfiSplitCatalog.hasDs1Slots) {
                val cat = split.pfiSplitCatalog
                val gas = cat.warmGasoline.firstOrNull { it.mapSwitchIndex == displaySwitch } ?: cat.warmGasoline.firstOrNull()
                val eth = cat.warmEthanol.firstOrNull { it.mapSwitchIndex == displaySwitch } ?: cat.warmEthanol.firstOrNull()
                val ethPct = split.binKrkateContext?.ethanolPercent
                if (ethPct != null && ethPct >= 60.0) {
                    if (eth != null) Med17FuelBank.ETHANOL else Med17FuelBank.GASOLINE
                } else {
                    if (gas != null) Med17FuelBank.GASOLINE else Med17FuelBank.ETHANOL
                }
            } else null

            val plan = policy?.let {
                planPfiShareWriteBatch(
                    catalog = split.pfiSplitCatalog,
                    tables = tables,
                    policy = it,
                    targetSwitches = targetSplitSwitches(split),
                    logData = loadedLogData,
                    useLoggedDi = hasLogDi && split.reverseCalcMode == ReverseCalcMode.LOG_DRIVEN,
                    targetDi = targetDi,
                    loadBins = loadBins,
                    fallbackPortKrkte = pKrkte,
                    fallbackDirectKrkte = dKrkte,
                    pressure = pressureCtx,
                    lambda = lambda,
                    deadTime = deadTime,
                    diWindowDeg = diWindowDeg,
                    fallbackNativeWarm = split.pfiSplitCatalog.nativeWarm ?: split.pfiSplitWarmMap,
                    fallbackNativeAvg = split.pfiSplitCatalog.nativeAvgTemp,
                )
            }
            val displayedSolve = plan?.solveFor(displaySwitch, displayBank)
            val solvePortKrkte: Double
            val solveDirectKrkte: Double
            val logDriven: LogDrivenPfiTuneResult?
            val reverse: ReversePfiResult
            if (displayedSolve != null) {
                solvePortKrkte = displayedSolve.portKrkte
                solveDirectKrkte = displayedSolve.directKrkte
                logDriven = displayedSolve.logDriven
                reverse = displayedSolve.reverse
            } else {
                solvePortKrkte = pKrkte
                solveDirectKrkte = dKrkte
                val fuelCurve = Ds1BlendCurves.from(tables)[BlendKind.FUEL]
                val pair = calculatePfiReversal(
                    logData = loadedLogData,
                    useLoggedDi = hasLogDi && split.reverseCalcMode == ReverseCalcMode.LOG_DRIVEN,
                    targetDi = targetDi,
                    loadBins = loadBins,
                    portKrkte = pKrkte,
                    directKrkte = dKrkte,
                    pressure = pressureCtx,
                    lambda = lambda,
                    deadTime = deadTime,
                    diWindowDeg = diWindowDeg,
                    switch = displaySwitch,
                    targetFuelBank = displayBank,
                    fuelBlendCurve = fuelCurve,
                    gdiGasKrkate = split.binKrkateContext?.gdiGasKrkate,
                    gdiEthKrkate = split.binKrkateContext?.gdiEthKrkate,
                    rowSwitches = targetSplitSwitches(split).toSet().takeIf { split.switches.isNotEmpty() && it.isNotEmpty() },
                )
                logDriven = pair.first
                reverse = pair.second
            }

            if (target == null || currentPctMap == null) {
                return state.copy(
                    split = split.copy(
                        hasLogDiTime = hasLogDi,
                        reverseResult = reverse,
                        logDrivenResult = logDriven,
                        currentTableMap = currentPctMap,
                        calculatedSuggestedMap = null,
                        suggestedTableMap = null,
                        changeTableMap = null,
                        suggestedEdits = if (preserveEditedGrid) split.suggestedEdits else null,
                        loggedDiPoints = emptyList(),
                        suggestedDiPoints = emptyList(),
                        errorMessage = null,
                    ),
                )
            }

            val autoResampledPct = toPercentMap(
                PfiShareCalculator.resampleForPfiSplitMap(reverse, target, zOnly = false),
            )
            val edits = if (preserveEditedGrid) split.suggestedEdits else null
            val suggestedPct = autoResampledPct.with(edits)
            val changeMap = computeDeltaMap(suggestedPct, currentPctMap)
            val (loggedPts, suggestedPts) = extractFullLoadDiCurves(
                logDriven = logDriven,
                reverse = reverse,
            ) { rpm, load, share ->
                PfiShareCalculator.calculateInjectionOnTime(
                    rpm = rpm,
                    loadPercent = load,
                    pfiSharePercent = share,
                    portKrkte = solvePortKrkte,
                    directKrkte = solveDirectKrkte,
                    pressureContext = pressureCtx,
                    targetLambda = lambda,
                    portDeadTimeMs = deadTime,
                    diWindowCrankDeg = diWindowDeg,
                ).directOnTimeMs
            }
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
                    calculatedSuggestedMap = autoResampledPct,
                    suggestedTableMap = suggestedPct,
                    changeTableMap = changeMap,
                    suggestedEdits = edits,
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
                    calculatedSuggestedMap = null,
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

    fun parseDiWindow(split: SplitCalculatorTabState): Double? =
        split.diWindowCrankDegText.trim().takeIf { it.isNotEmpty() }?.let {
            DualInjectionUiMapper.parseRequiredPositiveDouble(it, "DI Crank-Angle Window (° CA)")
        }

    fun resolveInjectorWriteBatch(
        catalog: MapWriteTargetPolicy.SwitchCatalog,
        nativeMap: Pair<TableDefinition, Map3d>?,
        result: Med17InjectorResult,
    ): List<Pair<TableDefinition, Map3d>> =
        domain.session.resolveInjectorWriteBatch(
            catalog = catalog,
            nativeMap = nativeMap,
            selectedSwitch = 0,
            allSwitches = true,
            result = result,
        )

    fun sharedBytesRefusal(writes: List<Pair<TableDefinition, Map3d>>): String? =
        domain.session.injectorSharedBytesRefusal(writes)

    fun targetSplitSwitches(split: SplitCalculatorTabState): List<Int> {
        if (split.switches.isEmpty()) return emptyList()
        return if (split.allSwitches) {
            split.switches
        } else {
            val picked = split.selectedSwitches.intersect(split.switches.toSet()).sorted()
            picked.ifEmpty { listOf(split.switches.first()) }
        }
    }

    /** The tables a write of PFI share fills: (definition, binMap, isAvgTemp). */
    private fun pfiShareTargets(split: SplitCalculatorTabState): List<Triple<TableDefinition, Map3d, Boolean>> {
        val catalog = split.pfiSplitCatalog
        val out = mutableListOf<Triple<TableDefinition, Map3d, Boolean>>()
        val seen = HashSet<Int>()
        fun add(def: TableDefinition, map: Map3d, isAvg: Boolean) {
            if (seen.add(def.zAxis.address)) out += Triple(def, map, isAvg)
        }
        if (!catalog.hasDs1Slots) {
            (catalog.nativeWarm ?: split.pfiSplitWarmMap)?.let { add(it.first, it.second, false) }
            catalog.nativeAvgTemp?.let { add(it.first, it.second, true) }
            return out
        }
        val targetSwitches = targetSplitSwitches(split).toSet()
        catalog.warmGasoline.filter { it.mapSwitchIndex in targetSwitches }.forEach { add(it.definition, it.map, false) }
        catalog.warmEthanol.filter { it.mapSwitchIndex in targetSwitches }.forEach { add(it.definition, it.map, false) }
        catalog.avgTempGasoline.filter { it.mapSwitchIndex in targetSwitches }.forEach { add(it.definition, it.map, true) }
        catalog.avgTempEthanol.filter { it.mapSwitchIndex in targetSwitches }.forEach { add(it.definition, it.map, true) }
        return out
    }

    /** What the write band says a write fills: e.g. "20 warm and 20 average-temperature tables". */
    fun pfiShareTablesText(split: SplitCalculatorTabState): String? {
        val (avgTables, warmTables) = pfiShareTargets(split).partition { it.third }
        val warm = warmTables.size
        val avg = avgTables.size
        return when {
            warm == 0 -> null
            avg > 0 -> {
                val noun = if (avg == 1) "table" else "tables"
                "$warm warm and $avg average-temperature $noun"
            }
            warm == 1 -> "1 warm table"
            else -> "$warm warm tables"
        }
    }

    fun resolvePfiShareWriteBatch(
        state: DualInjectionUiState,
        tables: List<Pair<TableDefinition, Map3d>>,
        policy: MapWriteTargetPolicy,
        loadedLogData: Map<Med17LogFileContract.Header, List<Double>>?,
    ): List<Pair<TableDefinition, Map3d>> = try {
        resolvePfiShareWriteBatchOrThrow(state, tables, policy, loadedLogData)
    } catch (_: Exception) {
        emptyList()
    }

    fun resolvePfiShareWriteBatchOrThrow(
        state: DualInjectionUiState,
        tables: List<Pair<TableDefinition, Map3d>>,
        policy: MapWriteTargetPolicy,
        loadedLogData: Map<Med17LogFileContract.Header, List<Double>>?,
    ): List<Pair<TableDefinition, Map3d>> {
        val split = state.split
        val edited = split.suggestedTableMap?.takeIf { split.suggestedEdited }
        if (edited != null) {
            return pfiShareTargets(split).map { (def, binMap, isAvg) ->
                val resampled = resampleEditedPercentGrid(edited, binMap)
                val finalMap = if (isAvg) {
                    PfiShareCalculator.raiseOnlyAgainst(resampled, binMap, zOnly = true)
                } else {
                    resampled
                }
                def to finalMap
            }
        }
        val targetDi = DualInjectionUiMapper.parseRequiredPositiveDouble(split.targetDiOnTimeMs, "Target DI on-time")
        val pKrkte = filePortKrkte(state) ?: DualInjectionUiMapper.parseRequiredPositiveDouble(
            split.portKrkte,
            "KRKATE_PFI",
        )
        val dKrkte = fileDirectKrkte(state) ?: DualInjectionUiMapper.parseRequiredPositiveDouble(
            split.diKrkte,
            "KRKATE_GDI",
        )
        val pressureCtx = buildPressureContext(split)
        val lambda = DualInjectionUiMapper.parseRequiredPositiveDouble(split.targetLambdaText, "Target Lambda")
        val deadTime = DualInjectionUiMapper.parseOptionalNonNegativeDouble(split.portDeadTimeText, "PFI Dead Time (TVUB)")
        val diWindowDeg = parseDiWindow(split)
        val loadBins = if (split.useExtendedLoadBins) {
            PfiShareCalculator.EXTENDED_2D_LOAD_BINS
        } else {
            PfiShareCalculator.DEFAULT_2D_LOAD_BINS
        }
        val hasLogDi = loadedLogData?.get(Med17LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER)
            ?.any { it.isFinite() && it > 0.05 } == true
        return buildPfiShareWriteBatch(
            catalog = split.pfiSplitCatalog,
            tables = tables,
            policy = policy,
            targetSwitches = targetSplitSwitches(split),
            logData = loadedLogData,
            useLoggedDi = hasLogDi && split.reverseCalcMode == ReverseCalcMode.LOG_DRIVEN,
            targetDi = targetDi,
            loadBins = loadBins,
            fallbackPortKrkte = pKrkte,
            fallbackDirectKrkte = dKrkte,
            pressure = pressureCtx,
            lambda = lambda,
            deadTime = deadTime,
            diWindowDeg = diWindowDeg,
            fallbackNativeWarm = split.pfiSplitCatalog.nativeWarm ?: split.pfiSplitWarmMap,
            fallbackNativeAvg = split.pfiSplitCatalog.nativeAvgTemp,
        )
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

    fun formatTrimFactor(factor: Double): String {
        val pct = (factor - 1.0) * 100.0
        val signPct = String.format(Locale.ROOT, "%+.1f %%", pct).let {
            if (it.startsWith("-")) "−" + it.substring(1) else it
        }
        return String.format(Locale.ROOT, "× %.4f (%s)", factor, signPct)
    }

    fun formatDeltaPercent(before: Double?, after: Double?): String? {
        if (before == null || after == null || !before.isFinite() || !after.isFinite() || abs(before) < 1e-12) {
            return null
        }
        val pct = ((after - before) / before) * 100.0
        val raw = String.format(Locale.ROOT, "%+.1f %%", pct)
        return if (raw.startsWith("-")) "−" + raw.substring(1) else raw
    }

    fun formatCompact(value: Double): String = domain.session.formatInjectorInput(value)

    private fun evaluateInjector(
        ef: Med17EngineFuelInputs,
        nativeOnly: Boolean,
        flowText: String,
        ratedPressureText: String,
        ecuReferenceBar: Double,
        activeE0TrimFactor: Double,
        activeE100TrimFactor: Double,
    ): Pair<Med17InjectorResult?, String?> = try {
        val input = Med17InjectorInput(
            airDensityGramsPerDm3 = DualInjectionUiMapper.parseRequiredPositiveDouble(ef.airDensity, "Air density"),
            engineDisplacementLiters = DualInjectionUiMapper.parseRequiredPositiveDouble(ef.displacement, "Engine displacement"),
            cylinderCount = DualInjectionUiMapper.parseRequiredPositiveInt(ef.cylinders, "Number of cylinders"),
            ratedFlowCcPerMin = DualInjectionUiMapper.parseRequiredPositiveDouble(flowText, "Injector size"),
            ratedPressureBar = DualInjectionUiMapper.parseRequiredPositiveDouble(ratedPressureText, "Rated pressure"),
            ecuReferencePressureBar = ecuReferenceBar,
            // A stock definition with the native KRKATE only gets one value, for one fuel.
            e0Fuel = Med17FuelSpec(
                densityGramsPerCm3 = DualInjectionUiMapper.parseRequiredPositiveDouble(
                    if (nativeOnly) ef.nativeDensity else ef.e0Density,
                    if (nativeOnly) "Fuel density" else "E0 density",
                ),
                stoichAfr = DualInjectionUiMapper.parseRequiredPositiveDouble(
                    if (nativeOnly) ef.nativeAfr else ef.e0Afr,
                    if (nativeOnly) "Stoichiometric AFR" else "E0 stoichiometric AFR",
                ),
            ),
            e100Fuel = Med17FuelSpec(
                densityGramsPerCm3 = DualInjectionUiMapper.parseRequiredPositiveDouble(ef.e100Density, "E100 density"),
                stoichAfr = DualInjectionUiMapper.parseRequiredPositiveDouble(ef.e100Afr, "E100 stoichiometric AFR"),
            ),
        )
        val result = Med17InjectorCalculator.calculate(input)
        val adjusted = if (nativeOnly) {
            result
        } else {
            result.copy(
                krkteE0MsPerPct = result.krkteE0MsPerPct * activeE0TrimFactor,
                krkteE100MsPerPct = result.krkteE100MsPerPct * activeE100TrimFactor,
            )
        }
        adjusted to null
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
        val nativeVal = krkateValue(nativeMap)
        if (!catalog.hasSwitchSlots) return nativeVal to null
        fun read(slots: List<MapWriteTargetPolicy.SwitchSlot>): Double? = slots
            .firstOrNull { it.mapSwitchIndex == selectedSwitch }
            ?.let { krkateValue(it.definition to it.map) }
        return (read(catalog.gasolineSlots) ?: nativeVal) to read(catalog.ethanolSlots)
    }

    fun buildPressureContext(split: SplitCalculatorTabState): InjectionPressureContext {
        if (split.pressureAlreadyCompensated) {
            return InjectionPressureContext(mode = PressureCompensationMode.ALREADY_COMPENSATED)
        }
        return pressureContextOf(split).also { it.validate() }
    }

    /** The pressures as typed, in gauge for the port side whichever way they were entered. */
    fun pressureContextOf(split: SplitCalculatorTabState): InjectionPressureContext {
        fun read(text: String, name: String) = DualInjectionUiMapper.parseRequiredFiniteDouble(text, name)
        val barometric = if (split.useAbsolutePfiPressures) STD_BARO_BAR else 0.0
        return InjectionPressureContext(
            mode = PressureCompensationMode.REFERENCE_TO_OPERATING,
            referencePfiDifferentialBar = read(split.referencePfiPressure, "PFI reference differential pressure"),
            operatingPfiRailGaugeBar = read(split.operatingPfiRailPressure, "PFI operating rail pressure") - barometric,
            operatingManifoldGaugeBar = read(split.operatingManifoldPressure, "Operating manifold pressure") - barometric,
            referenceGdiRailBarAbsolute = read(split.referenceGdiPressure, "GDI reference rail pressure"),
            operatingGdiRailBarAbsolute = read(split.operatingGdiPressure, "GDI operating rail pressure"),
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
                    editedPctMap.zAxis[r][c]
                } else {
                    editedPctMap.lookup(targetBinMap.xAxis[c], targetBinMap.yAxis[r])
                }
                if (targetIsPercent) pct else (pct / 100.0).coerceAtMost(maxFraction8Bit)
            }
        }
        return Map3d(emptyArray(), emptyArray(), outZ)
    }

    private fun extractFullLoadDiCurves(
        logDriven: LogDrivenPfiTuneResult?,
        reverse: ReversePfiResult,
        directOnTimeMs: (rpm: Double, load: Double, pfiShare: Double) -> Double,
    ): Pair<List<Pair<Double, Double>>, List<Pair<Double, Double>>> {
        val rpms = reverse.rpmAxis
        val loads = reverse.loadAxis
        val peakCol = (loads.size - 1).coerceAtLeast(0)
        val loggedPts = mutableListOf<Pair<Double, Double>>()
        val suggestedPts = mutableListOf<Pair<Double, Double>>()

        fun analyticalDiMs(r: Int, c: Int): Double = directOnTimeMs(
            rpms[r],
            loads.getOrNull(c) ?: 100.0,
            reverse.suggestedPfiShare.getOrNull(r)?.getOrNull(c) ?: 0.0,
        )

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

    fun selectedPfiShare(split: SplitCalculatorTabState, load: Double, rpm: Double): Double =
        when (split.pfiShareSource) {
            PfiShareSource.MANUAL -> DualInjectionUiMapper.parseRequiredFiniteDouble(split.manualPfiShare, "Manual PFI share").also {
                require(it in 0.0..100.0) { "Manual PFI share must be between 0 and 100%" }
            }
            PfiShareSource.DEFAULT_CURVE -> PfiShareCalculator.interpolateClamped(
                rpm,
                PfiShareCalculator.DEFAULT_RPM_AXIS,
                PfiShareCalculator.DEFAULT_PFI_SHARE
            )
            PfiShareSource.LOGGED_CURVE -> {
                val rpmAxis = split.pfiResult.loggedRpmAxis
                val pfiPct = split.pfiResult.loggedPfiPercent
                if (rpmAxis != null && pfiPct != null) {
                    PfiShareCalculator.interpolateClamped(rpm, rpmAxis, pfiPct)
                } else {
                    throw IllegalArgumentException("Load a log containing a PFI split signal first")
                }
            }
            PfiShareSource.LOGGED_SURFACE -> {
                val result = split.pfi2dResult
                    ?: throw IllegalArgumentException("Load a log containing RPM and load PFI data first")
                Map3d(
                    result.loadAxis.toTypedArray(),
                    result.rpmAxis.toTypedArray(),
                    result.pfiSharePercent2d.map { row -> row.toTypedArray() }.toTypedArray()
                ).lookup(load, rpm)
            }
        }

    fun selectedSweepCurve(split: SplitCalculatorTabState, load: Double): PfiShareResult =
        when (split.pfiShareSource) {
            PfiShareSource.MANUAL -> PfiShareResult(
                rpmAxis = doubleArrayOf(1000.0, 9000.0),
                pfiSharePercent = DualInjectionUiMapper.parseRequiredFiniteDouble(split.manualPfiShare, "Manual PFI share").also {
                    require(it in 0.0..100.0) { "Manual PFI share must be between 0 and 100%" }
                }.let { doubleArrayOf(it, it) }
            )
            PfiShareSource.LOGGED_CURVE -> {
                val rpmAxis = split.pfiResult.loggedRpmAxis
                val pfiPct = split.pfiResult.loggedPfiPercent
                if (rpmAxis != null && pfiPct != null) {
                    PfiShareResult(rpmAxis, pfiPct)
                } else {
                    throw IllegalArgumentException("Load a log containing a PFI split signal first")
                }
            }
            PfiShareSource.LOGGED_SURFACE -> {
                val result = split.pfi2dResult
                    ?: throw IllegalArgumentException("Load a log containing RPM and load PFI data first")
                val surface = Map3d(
                    result.loadAxis.toTypedArray(),
                    result.rpmAxis.toTypedArray(),
                    result.pfiSharePercent2d.map { row -> row.toTypedArray() }.toTypedArray()
                )
                PfiShareResult(
                    rpmAxis = result.rpmAxis.copyOf(),
                    pfiSharePercent = DoubleArray(result.rpmAxis.size) { index ->
                        surface.lookup(load, result.rpmAxis[index])
                    }
                )
            }
            PfiShareSource.DEFAULT_CURVE -> PfiShareCalculator.calculateRpmDependentShare()
        }
}
