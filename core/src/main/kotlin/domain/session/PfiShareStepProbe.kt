package domain.session

import data.contract.Med17LogFileContract.Header
import domain.model.pfi.InjectionPressureContext
import domain.model.pfi.LogDrivenPfiTuneResult
import domain.model.pfi.Med17InjectorCalculator
import domain.model.pfi.PfiShareCalculator
import domain.model.pfi.PressureCompensationMode
import domain.model.pfi.ReversePfiResult
import domain.port.CalibrationMapSlot.KRKTE_GDI
import domain.port.CalibrationMapSlot.KRKTE_PFI
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.PFI_SHARE
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily.KRKATE_GDI
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily.KRKATE_PFI
import java.util.Locale

fun calculatePfiReversal(
    logData: Map<Header, List<Double>>?,
    useLoggedDi: Boolean,
    targetDi: Double,
    loadBins: DoubleArray,
    portKrkte: Double,
    directKrkte: Double,
    pressure: InjectionPressureContext,
    lambda: Double,
    deadTime: Double,
    diWindowDeg: Double?,
    switch: Int?,
): Pair<LogDrivenPfiTuneResult?, ReversePfiResult> {
    if (logData != null && useLoggedDi) {
        val tuned = PfiShareCalculator.autoTunePfiFromLog(
            logData = logData,
            targetDiOnTimeMs = targetDi,
            rpmBins = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
            loadBins = loadBins,
            portKrkte = portKrkte,
            directKrkte = directKrkte,
            diMaxOnTimeMs = targetDi,
            pressureContext = pressure,
            targetLambda = lambda,
            portDeadTimeMs = deadTime,
            diWindowCrankDeg = diWindowDeg,
            targetMapSwitch = switch,
        )
        return tuned to tuned.reverseResult
    }
    return null to PfiShareCalculator.reverseCalculate(
        targetDiOnTimeMs = targetDi,
        rpmBins = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
        loadBins = loadBins,
        portKrkte = portKrkte,
        directKrkte = directKrkte,
        diMaxOnTimeMs = targetDi,
        pressureContext = pressure,
        targetLambda = lambda,
        portDeadTimeMs = deadTime,
        diWindowCrankDeg = diWindowDeg,
    )
}

internal fun pfiShareProbe() = StepProbe(
    FlowStop(PFI_SHARE),
    maps = { inputs ->
        val catalog = PfiShareCalculator.enumerateDs1PfiShareTables(inputs.tables)
        listOfNotNull(catalog.nativeWarm?.first) +
            (catalog.warmGasoline + catalog.warmEthanol + catalog.avgTempGasoline + catalog.avgTempEthanol)
                .map { it.definition }
    },
    prepare = ::preparePfiShare,
)

private fun preparePfiShare(inputs: StepInputs): StepProposal? {
    val catalog = PfiShareCalculator.enumerateDs1PfiShareTables(inputs.tables)
    if (catalog.nativeWarm == null && !catalog.hasDs1Slots) return null
    val selection = inputs.logs("dual-injection")
    if (selection.pending || selection.logs.size > 1) return null
    val settings = inputs.session.settings.loadDualInjectionSettings()
    val hardware = inputs.session.settings.hardware.value
    val policy = inputs.session.ecuModule.writeTargetPolicy
    val port = policy.discoverTargets(KRKATE_PFI, inputs.tables)
    val direct = policy.discoverTargets(KRKATE_GDI, inputs.tables)
    val assigned = listOf(inputs.map(KRKTE_PFI), inputs.map(KRKTE_GDI))
    val bin = inputs.calibration.binFile
    return StepProposal(listOf(
        selection.logs.map(FlowLog::cacheKey), settings, hardware.directCcMinAt100Bar, bin?.name,
        port, direct, assigned, inputs.workspace.med17LogHeaders,
    )) {
        val data = selection.logs.singleOrNull()?.let { inputs.logReader.parsePfiSplitFile(it.file) }
        val switch = PfiShareCalculator.extractLoggedMapSwitch(data.orEmpty())
        val switches = (catalog.warmGasoline + catalog.warmEthanol).map { it.mapSwitchIndex }.distinct().sorted()
        val selected = switch?.takeIf { it in switches } ?: switches.firstOrNull() ?: 0
        val ctx = PfiShareCalculator.resolveBinKrkateContext(inputs.tables, data, selectedSwitch = selected.takeIf { switches.isNotEmpty() })
        val pfiValue = ctx?.blendedPfiKrkate ?: (assigned.first() ?: port.nativeTables.firstOrNull())?.second?.zAxis?.singleOrNull()?.singleOrNull()
            ?: return@StepProposal null
        val gdiValue = ctx?.blendedGdiKrkate ?: (assigned.last() ?: direct.nativeTables.firstOrNull())?.second?.zAxis?.singleOrNull()?.singleOrNull()
            ?: return@StepProposal null
        val target = Med17InjectorCalculator.defaultTargetDiOnTimeMs(
            binFileName = bin?.name, tables = inputs.tables, directInjectorFlowCcMin = hardware.directCcMinAt100Bar,
            gdiKrkateMsPerPct = gdiValue,
        )
        fun displayed(value: Double) = formatInjectorInput(value).toDouble()
        val pressure = if (settings.krkateAlreadyPressureCompensated) {
            InjectionPressureContext(mode = PressureCompensationMode.ALREADY_COMPENSATED)
        } else InjectionPressureContext(
            mode = PressureCompensationMode.REFERENCE_TO_OPERATING,
            referencePfiDifferentialBar = displayed(settings.referencePortDifferentialPressureBar.takeIf { it > 0 } ?: 3.0),
            operatingPfiRailGaugeBar = displayed(settings.portInjectorFuelPressureBar),
            operatingManifoldGaugeBar = displayed(settings.operatingManifoldPressureBarGauge),
            referenceGdiRailBarAbsolute = displayed(settings.referenceDirectPressureBarAbsolute.takeIf { it > 0 } ?: 240.0),
            operatingGdiRailBarAbsolute = displayed(settings.directInjectorFuelPressureBar),
        ).also { it.validate() }
        val (_, proposed) = calculatePfiReversal(
            data, data?.get(Header.FUEL_INJECTOR_ON_TIME_HEADER)?.any { it.isFinite() && it > 0.05 } == true,
            String.format(Locale.ROOT, "%.1f", target).toDouble(),
            data?.let(PfiShareCalculator::selectLoadBinsForLog) ?: PfiShareCalculator.DEFAULT_2D_LOAD_BINS,
            String.format(Locale.ROOT, "%.6f", pfiValue).toDouble(),
            String.format(Locale.ROOT, "%.6f", gdiValue).toDouble(),
            pressure, 1.0, 0.0, null, selected.takeIf { switches.isNotEmpty() },
        )
        val scope = if (catalog.hasDs1Slots) PfiShareCalculator.PfiWriteScope.ACTIVE_SWITCH
            else PfiShareCalculator.PfiWriteScope.NATIVE_ONLY
        PfiShareCalculator.resolvePfiWriteTargets(catalog, scope, mapSwitch = selected).map { (def, map) ->
            def to PfiShareCalculator.resampleForPfiSplitMap(proposed, map, zOnly = true)
        }
    }
}
