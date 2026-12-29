package domain.session

import data.contract.Med17LogFileContract.Header
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.med17.rows.BlendCurve
import domain.model.med17.rows.BlendKind
import domain.model.med17.rows.Ds1BlendCurves
import domain.model.med17.switches.Med17FuelBank
import domain.model.pfi.InjectionPressureContext
import domain.model.pfi.LogDrivenPfiTuneResult
import domain.model.pfi.Med17InjectorCalculator
import domain.model.pfi.PfiShareCalculator
import domain.model.pfi.PressureCompensationMode
import domain.model.pfi.ReversePfiResult
import domain.port.CalibrationMapSlot.KRKTE_GDI
import domain.port.CalibrationMapSlot.KRKTE_PFI
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.PFI_SHARE
import ecu.api.MapWriteTargetPolicy
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily.KRKATE_GDI
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily.KRKATE_PFI
import java.util.Locale

/**
 * Legacy `car.json` files stored `240.0 bar` (operating rail pressure) in
 * `referenceDirectPressureBarAbsolute`. Normalize that unmigrated default to `100.0 bar`
 * (MED17 `KLTIKRPR = 1.0` reference pressure, #414).
 */
fun normalizeReferenceGdiPressureBar(stored: Double): Double =
    if (!stored.isFinite() || stored <= 0.0 || stored == 240.0) {
        Med17InjectorCalculator.DEFAULT_GDI_REFERENCE_PRESSURE_BAR
    } else {
        stored
    }

/**
 * Merges one or more parsed MED17 PFI logs while tagging each row with
 * [Header.SOURCE_FILE_INDEX_HEADER] so [domain.model.med17.rows.Med17LogRow] sample-and-hold
 * never bleeds values across file boundaries.
 */
fun mergeMed17PfiLogs(
    logs: List<Map<Header, List<Double>>>,
): Map<Header, List<Double>> {
    if (logs.isEmpty()) return emptyMap()
    val allHeaders = logs.flatMapTo(linkedSetOf()) { it.keys }
    val merged = linkedMapOf<Header, MutableList<Double>>()
    allHeaders.forEach { merged[it] = mutableListOf() }
    val fileIndexCol = mutableListOf<Double>()
    logs.forEachIndexed { fileIdx, log ->
        val rowCount = log.values.maxOfOrNull { it.size } ?: 0
        if (rowCount == 0) return@forEachIndexed
        repeat(rowCount) { fileIndexCol.add(fileIdx.toDouble()) }
        for (header in allHeaders) {
            if (header == Header.SOURCE_FILE_INDEX_HEADER) continue
            val col = log[header]
            val target = merged.getValue(header)
            if (col != null) {
                target.addAll(col)
                if (col.size < rowCount) repeat(rowCount - col.size) { target.add(Double.NaN) }
            } else {
                repeat(rowCount) { target.add(Double.NaN) }
            }
        }
    }
    merged[Header.SOURCE_FILE_INDEX_HEADER] = fileIndexCol
    return merged
}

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
    targetFuelBank: Med17FuelBank? = null,
    fuelBlendCurve: BlendCurve? = null,
    gdiGasKrkate: Double? = null,
    gdiEthKrkate: Double? = null,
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
            preserveSafeLoggedShare = false,
            targetMapSwitch = switch,
            targetFuelBank = targetFuelBank,
            fuelBlendCurve = fuelBlendCurve,
            gdiGasKrkate = gdiGasKrkate,
            gdiEthKrkate = gdiEthKrkate,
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

/**
 * Builds the full PFI Share write batch (warm solved both ways, average-temperature raised only)
 * for all [targetSwitches] on DS1 (or native warm + native avg-temp on a stock definition).
 */
fun buildPfiShareWriteBatch(
    catalog: PfiShareCalculator.Ds1PfiShareCatalog,
    tables: List<Pair<TableDefinition, Map3d>>,
    policy: MapWriteTargetPolicy,
    targetSwitches: List<Int>,
    logData: Map<Header, List<Double>>?,
    useLoggedDi: Boolean,
    targetDi: Double,
    loadBins: DoubleArray,
    fallbackPortKrkte: Double,
    fallbackDirectKrkte: Double,
    pressure: InjectionPressureContext,
    lambda: Double,
    deadTime: Double,
    diWindowDeg: Double?,
    fallbackNativeWarm: Pair<TableDefinition, Map3d>? = catalog.nativeWarm,
    fallbackNativeAvg: Pair<TableDefinition, Map3d>? = catalog.nativeAvgTemp,
): List<Pair<TableDefinition, Map3d>> {
    val writes = mutableListOf<Pair<TableDefinition, Map3d>>()
    val seen = HashSet<Int>()
    fun emit(def: TableDefinition, zOnly: Map3d) {
        if (seen.add(def.zAxis.address)) writes += def to zOnly
    }

    if (!catalog.hasDs1Slots) {
        val (_, reverse) = calculatePfiReversal(
            logData = logData,
            useLoggedDi = useLoggedDi,
            targetDi = targetDi,
            loadBins = loadBins,
            portKrkte = fallbackPortKrkte,
            directKrkte = fallbackDirectKrkte,
            pressure = pressure,
            lambda = lambda,
            deadTime = deadTime,
            diWindowDeg = diWindowDeg,
            switch = null,
        )
        fallbackNativeWarm?.let { (def, map) ->
            emit(def, PfiShareCalculator.resampleForPfiSplitMap(reverse, map, zOnly = true))
        }
        fallbackNativeAvg?.let { (def, map) ->
            emit(def, PfiShareCalculator.resampleForAvgTempPfiSplitMap(reverse, map, zOnly = true))
        }
        return writes
    }

    val fuelCurve = Ds1BlendCurves.from(tables)[BlendKind.FUEL]
    val pfiKrkate = policy.discoverTargets(KRKATE_PFI, tables)
    val gdiKrkate = policy.discoverTargets(KRKATE_GDI, tables)

    fun scalarFor(slots: List<MapWriteTargetPolicy.SwitchSlot>, sw: Int, fallback: Double): Double =
        slots.firstOrNull { it.mapSwitchIndex == sw }
            ?.map?.zAxis?.firstOrNull()?.firstOrNull()
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?: fallback

    for (sw in targetSwitches) {
        val pfiGas = scalarFor(pfiKrkate.gasolineSlots, sw, fallbackPortKrkte)
        val pfiEth = scalarFor(pfiKrkate.ethanolSlots, sw, fallbackPortKrkte)
        val gdiGas = scalarFor(gdiKrkate.gasolineSlots, sw, fallbackDirectKrkte)
        val gdiEth = scalarFor(gdiKrkate.ethanolSlots, sw, fallbackDirectKrkte)

        val banks = listOf(
            Triple(
                Med17FuelBank.GASOLINE,
                catalog.warmGasoline.firstOrNull { it.mapSwitchIndex == sw },
                catalog.avgTempGasoline.firstOrNull { it.mapSwitchIndex == sw },
            ),
            Triple(
                Med17FuelBank.ETHANOL,
                catalog.warmEthanol.firstOrNull { it.mapSwitchIndex == sw },
                catalog.avgTempEthanol.firstOrNull { it.mapSwitchIndex == sw },
            ),
        )
        for ((bank, warmSlot, avgSlot) in banks) {
            if (warmSlot == null && avgSlot == null) continue
            val pfiK = if (bank == Med17FuelBank.GASOLINE) pfiGas else pfiEth
            val gdiK = if (bank == Med17FuelBank.GASOLINE) gdiGas else gdiEth
            val (_, reverse) = calculatePfiReversal(
                logData = logData,
                useLoggedDi = useLoggedDi,
                targetDi = targetDi,
                loadBins = loadBins,
                portKrkte = pfiK,
                directKrkte = gdiK,
                pressure = pressure,
                lambda = lambda,
                deadTime = deadTime,
                diWindowDeg = diWindowDeg,
                switch = sw,
                targetFuelBank = bank,
                fuelBlendCurve = fuelCurve,
                gdiGasKrkate = gdiGas,
                gdiEthKrkate = gdiEth,
            )
            warmSlot?.let { slot ->
                emit(slot.definition, PfiShareCalculator.resampleForPfiSplitMap(reverse, slot.map, zOnly = true))
            }
            avgSlot?.let { slot ->
                emit(slot.definition, PfiShareCalculator.resampleForAvgTempPfiSplitMap(reverse, slot.map, zOnly = true))
            }
        }
    }
    return writes
}

internal fun pfiShareProbe() = StepProbe(
    FlowStop(PFI_SHARE),
    maps = { inputs ->
        val catalog = PfiShareCalculator.enumerateDs1PfiShareTables(inputs.tables)
        listOfNotNull(catalog.nativeWarm?.first, catalog.nativeAvgTemp?.first) +
            (catalog.warmGasoline + catalog.warmEthanol + catalog.avgTempGasoline + catalog.avgTempEthanol)
                .map { it.definition }
    },
    prepare = ::preparePfiShare,
)

private fun preparePfiShare(inputs: StepInputs): StepProposal? {
    val catalog = PfiShareCalculator.enumerateDs1PfiShareTables(inputs.tables)
    if (catalog.nativeWarm == null && !catalog.hasDs1Slots) return null
    val selection = inputs.logs("dual-injection")
    if (selection.pending) return null
    val settings = inputs.session.settings.loadDualInjectionSettings()
    val hardware = inputs.session.settings.hardware.value
    val policy = inputs.session.ecuModule.writeTargetPolicy
    val port = policy.discoverTargets(KRKATE_PFI, inputs.tables)
    val direct = policy.discoverTargets(KRKATE_GDI, inputs.tables)
    val assigned = listOf(inputs.map(KRKTE_PFI), inputs.map(KRKTE_GDI))
    val bin = inputs.calibration.binFile
    return StepProposal(listOf(
        selection.logs.map(FlowLog::cacheKey), settings, hardware.directCcMinAt100Bar,
        hardware.fuelSwitchSelection, bin?.name, port, direct, assigned, inputs.workspace.med17LogHeaders,
    )) {
        val data = selection.logs.takeIf { it.isNotEmpty() }
            ?.map { inputs.logReader.parsePfiSplitFile(it.file) }
            ?.let(::mergeMed17PfiLogs)
        val loggedSwitch = data?.let { PfiShareCalculator.extractLoggedMapSwitch(it) }
        val switches = (catalog.warmGasoline + catalog.warmEthanol).map { it.mapSwitchIndex }.distinct().sorted()
        val targetSwitches = hardware.fuelSwitchSelection.targetSwitches(
            available = switches,
            loggedFallback = setOfNotNull(loggedSwitch),
        )
        val displaySwitch = targetSwitches.firstOrNull()
        val ctx = PfiShareCalculator.resolveBinKrkateContext(inputs.tables, data, selectedSwitch = displaySwitch)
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
            referencePfiDifferentialBar = displayed(settings.referencePortDifferentialPressureBar.takeIf { it > 0 } ?: Med17InjectorCalculator.DEFAULT_PFI_REFERENCE_PRESSURE_BAR),
            operatingPfiRailGaugeBar = displayed(settings.portInjectorFuelPressureBar),
            operatingManifoldGaugeBar = displayed(settings.operatingManifoldPressureBarGauge),
            referenceGdiRailBarAbsolute = displayed(normalizeReferenceGdiPressureBar(settings.referenceDirectPressureBarAbsolute)),
            operatingGdiRailBarAbsolute = displayed(settings.directInjectorFuelPressureBar),
        ).also { it.validate() }
        val hasLogDi = data?.get(Header.FUEL_INJECTOR_ON_TIME_HEADER)?.any { it.isFinite() && it > 0.05 } == true
        buildPfiShareWriteBatch(
            catalog = catalog,
            tables = inputs.tables,
            policy = policy,
            targetSwitches = targetSwitches,
            logData = data,
            useLoggedDi = hasLogDi,
            targetDi = String.format(Locale.ROOT, "%.1f", target).toDouble(),
            loadBins = data?.let(PfiShareCalculator::selectLoadBinsForLog) ?: PfiShareCalculator.DEFAULT_2D_LOAD_BINS,
            fallbackPortKrkte = String.format(Locale.ROOT, "%.6f", pfiValue).toDouble(),
            fallbackDirectKrkte = String.format(Locale.ROOT, "%.6f", gdiValue).toDouble(),
            pressure = pressure,
            lambda = 1.0,
            deadTime = 0.0,
            diWindowDeg = null,
        )
    }
}
