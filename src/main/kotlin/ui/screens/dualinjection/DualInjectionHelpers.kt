package ui.screens.dualinjection

import data.contract.Med17LogFileContract
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.krkte.KrkteCalculator
import domain.model.pfi.PfiShareCalculator
import domain.model.pfi.PfiShareResult
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.DualInjectionSettings
import java.util.Locale

/**
 * Pure state-projection, DS1 batch target resolution, and PFI curve lookup helpers
 * extracted from [DualInjectionViewModel].
 */
internal object DualInjectionHelpers {

    fun applyPrefs(state: DualInjectionUiState, prefs: DualInjectionSettings): DualInjectionUiState =
        state.copy(
            port = state.port.copy(
                oldFlowRate = prefs.portInjectorFlowRateCcMin.let { if (it > 0) it.toString() else "" },
                oldPressure = prefs.referencePortDifferentialPressureBar.toString(),
                newPressure = prefs.referencePortDifferentialPressureBar.toString(),
                oldDeadTime = prefs.portInjectorDeadTimeMs.let { if (it > 0) it.toString() else "" }
            ),
            direct = state.direct.copy(
                oldFlowRate = prefs.directInjectorFlowRateCcMin.let { if (it > 0) it.toString() else "" },
                oldPressure = prefs.directInjectorFuelPressureBar.toString()
            ),
            split = state.split.copy(
                manualPfiShare = prefs.portSharePercentDefault.toString(),
                pressureAlreadyCompensated = prefs.krkateAlreadyPressureCompensated,
                referencePfiPressure = prefs.referencePortDifferentialPressureBar.toString(),
                operatingPfiRailPressure = prefs.portInjectorFuelPressureBar.toString(),
                operatingManifoldPressure = prefs.operatingManifoldPressureBarGauge.toString(),
                referenceGdiPressure = prefs.referenceDirectPressureBarAbsolute.toString(),
                operatingGdiPressure = prefs.directInjectorFuelPressureBar.toString()
            )
        )

    fun projectCalibration(
        state: DualInjectionUiState,
        calibration: CalibrationRepository,
        loadedLogData: Map<Med17LogFileContract.Header, List<Double>>?
    ): DualInjectionUiState {
        val cal = calibration.state.value
        val tables = cal.tables

        // Port & Direct maps
        val pfiMap = calibration.findMap(CalibrationMapSlot.KRKTE_PFI)
        val tvubPfiMap = calibration.findMap(CalibrationMapSlot.TVUB_PFI) ?: tables.firstOrNull { (d, m) ->
            (d.tableName.contains("TVUB", ignoreCase = true) || d.tableDescription.contains("TVUBAT", ignoreCase = true)) &&
                m.zAxis.isNotEmpty()
        }
        val gdiMap = calibration.findMap(CalibrationMapSlot.KRKTE_GDI)
        val ds1PfiSlots = KrkteCalculator.enumerateDs1Slots(tables, isGdi = false)
        val ds1GdiSlots = KrkteCalculator.enumerateDs1Slots(tables, isGdi = true)

        // Split maps & BIN KRKATE context
        val binKrkateContext = PfiShareCalculator.resolveBinKrkateContext(tables, loadedLogData)
        val pfiSplitCatalog = PfiShareCalculator.enumerateDs1PfiShareTables(tables)
        val pfiSplitWarmMap = pfiSplitCatalog.nativeWarm ?: tables.firstOrNull { (d, m) ->
            (d.tableDescription.contains("InjSys_facPrtnPfiGdiHomNrmWrm_GM", ignoreCase = true) ||
                d.tableName.equals("PFI share normal op HOM warm", ignoreCase = true)) &&
                m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2
        }

        val hadDs1SlotsBefore = state.split.pfiSplitCatalog?.hasDs1Slots
        val writeScope = if (hadDs1SlotsBefore != pfiSplitCatalog.hasDs1Slots) {
            if (pfiSplitCatalog.hasDs1Slots) PfiShareCalculator.PfiWriteScope.ACTIVE_SWITCH
            else PfiShareCalculator.PfiWriteScope.NATIVE_ONLY
        } else state.split.pfiWriteScope

        val prevAutoPort = state.split.lastAutoPortKrkte
            ?: state.split.binKrkateContext?.blendedPfiKrkate?.let { "%.6f".format(Locale.ROOT, it) }
        val prevAutoDi = state.split.lastAutoDiKrkte
            ?: state.split.binKrkateContext?.blendedGdiKrkate?.let { "%.6f".format(Locale.ROOT, it) }
        val autoPortFormatted = binKrkateContext?.blendedPfiKrkate?.let { "%.6f".format(Locale.ROOT, it) }
        val autoDiFormatted = binKrkateContext?.blendedGdiKrkate?.let { "%.6f".format(Locale.ROOT, it) }

        val refreshPort = (state.split.portKrkte.isBlank() || state.split.portKrkte == prevAutoPort) &&
            autoPortFormatted != null
        val refreshDi = (state.split.diKrkte.isBlank() || state.split.diKrkte == prevAutoDi) &&
            autoDiFormatted != null
        val nextPortKrkte = if (refreshPort) autoPortFormatted!! else state.split.portKrkte
        val nextDiKrkte = if (refreshDi) autoDiFormatted!! else state.split.diKrkte
        val nextLastAutoPort = if (refreshPort) autoPortFormatted else prevAutoPort
        val nextLastAutoDi = if (refreshDi) autoDiFormatted else prevAutoDi

        val resolvedTargets = PfiShareCalculator.resolvePfiWriteTargets(
            catalog = pfiSplitCatalog,
            scope = writeScope,
            mapSwitch = state.split.logDrivenResult?.mapSwitch ?: binKrkateContext?.mapSwitchIndex,
            ethanolPercent = state.split.logDrivenResult?.ethanolPercent ?: binKrkateContext?.ethanolPercent,
            includeNative = state.split.includeNativePfiWithDs1,
            fallbackNative = pfiSplitWarmMap
        )

        return state.copy(
            binLoaded = cal.binLoaded,
            binFileName = if (cal.binLoaded) cal.binFile?.name else null,
            port = state.port.copy(
                pfiMap = pfiMap,
                tvubPfiMap = tvubPfiMap,
                currentKrktePfi = pfiMap?.second?.zAxis?.firstOrNull()?.firstOrNull(),
                ds1Slots = ds1PfiSlots
            ),
            direct = state.direct.copy(
                gdiMap = gdiMap,
                currentKrkteGdi = gdiMap?.second?.zAxis?.firstOrNull()?.firstOrNull(),
                ds1Slots = ds1GdiSlots
            ),
            split = state.split.copy(
                portKrkte = nextPortKrkte,
                diKrkte = nextDiKrkte,
                lastAutoPortKrkte = nextLastAutoPort,
                lastAutoDiKrkte = nextLastAutoDi,
                binKrkateContext = binKrkateContext,
                pfiSplitCatalog = pfiSplitCatalog,
                pfiSplitWarmMap = pfiSplitWarmMap,
                pfiWriteScope = writeScope,
                resolvedPfiTargets = resolvedTargets
            )
        )
    }

    fun resolveDs1TargetDefs(
        scope: Ds1KrkateSlotScope,
        slots: KrkteCalculator.Ds1KrkteSlots,
        nativeDef: TableDefinition?
    ): List<TableDefinition> = buildList {
        when (scope) {
            Ds1KrkateSlotScope.ALL_GASOLINE -> addAll(slots.gasolineSlots)
            Ds1KrkateSlotScope.ALL_ETHANOL -> addAll(slots.ethanolSlots)
            Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE -> {
                addAll(slots.gasolineSlots)
                addAll(slots.ethanolSlots)
                nativeDef?.let { native ->
                    if (none { it.zAxis.address == native.zAxis.address }) add(native)
                }
            }
        }
    }

    fun buildScaledDs1Writes(
        tables: List<Pair<TableDefinition, Map3d>>,
        targetDefs: List<TableDefinition>,
        factor: Double
    ): List<Pair<TableDefinition, Map3d>> {
        val byAddr = tables.associateBy { it.first.zAxis.address }
        return targetDefs.mapNotNull { def ->
            val cur = byAddr[def.zAxis.address]?.second?.zAxis?.firstOrNull()?.firstOrNull()
                ?: return@mapNotNull null
            if (!cur.isFinite() || cur <= 0.0) return@mapNotNull null
            def to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(cur * factor)))
        }
    }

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
