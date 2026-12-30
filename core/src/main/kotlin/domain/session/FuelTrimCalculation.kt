package domain.session

import data.contract.Med17LogFileContract
import data.parser.xdf.TableDefinition
import data.writer.SharedAxisBatch
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimAcceptedRow
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.model.fueltrim.FuelTrimAxes
import domain.model.fueltrim.FuelTrimAxisKey
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.fueltrim.FuelTrimCell
import domain.model.fueltrim.FuelTrimDiagnosticResult
import domain.model.fueltrim.FuelTrimRowWeights
import domain.model.fueltrim.FuelTrimSettings
import domain.model.fueltrim.FuelTrimSharedFuels
import domain.model.fueltrim.RkwTableMetadata
import domain.model.fueltrim.RkwTableWithData
import domain.model.fueltrim.fuelTrimResidualFactor
import domain.model.kfmiop.Kfmiop
import domain.model.med17.rows.BlendKind
import domain.model.med17.rows.Ds1BlendCurves
import domain.model.med17.rows.mixedFuelWithoutCurveWarning
import domain.model.med17.switches.Med17FuelBank
import domain.model.med17.switches.Med17FuelSwitchSelection
import domain.model.range.RangeQuantity
import domain.model.range.RangeResample
import domain.model.sharedaxis.PastTop
import domain.port.BinWriteGateway
import domain.port.CalibrationState
import ecu.api.EcuPhysicsModel
import ecu.api.MapWriteTargetPolicy
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily
import java.io.File

/**
 * [base], a table of the logged revision, read at the breakpoints [draft] has it on, with Range's resampling and
 * rounding. Null when the two cannot be matched: another number of breakpoints, or axes that cannot be read.
 */
fun carryFuelTrimOntoDraftAxes(definition: TableDefinition, base: Map3d, draft: Map3d?): Map3d? {
    if (draft == null || sameFuelTrimShape(base, draft)) return base
    val sameCounts = base.xAxis.size == draft.xAxis.size && base.yAxis.size == draft.yAxis.size &&
        base.zAxis.map { it.size } == draft.zAxis.map { it.size }
    if (!sameCounts) return null
    return runCatching {
        RangeResample.onto(
            z = definition.zAxis,
            original = base,
            newX = draft.xAxis.takeUnless { it.contentEquals(base.xAxis) },
            newY = draft.yAxis.takeUnless { it.contentEquals(base.yAxis) },
            pastTop = PastTop.of(x = RangeQuantity.LOAD, y = RangeQuantity.RPM, ignition = false),
        )
    }.getOrNull()
}

/** [base] with the correction, kept cells left as they were: what is shown and what is written. */
fun correctedFuelTrimZ(
    base: Map3d,
    diag: FuelTrimDiagnosticResult?,
    kept: Set<FuelTrimCell>
): Array<Array<Double>> {
    val corrected = if (diag == null) base else {
        FuelTrimBulkApply.applyCorrections(base, diag.corrections, diag.rpmBins, diag.loadBins)
    }
    return Array(base.zAxis.size) { r ->
        Array(base.zAxis[r].size) { c -> if ((r to c) in kept) base.zAxis[r][c] else corrected.zAxis[r][c] }
    }
}

fun analyzeFuelTrimData(
    logData: Map<Med17LogFileContract.Header, List<Double>>,
    settings: FuelTrimSettings,
    inputRkw: Map3d?,
    rowWeight: (Int) -> Double = { 1.0 },
    acceptedRow: ((FuelTrimAcceptedRow) -> Unit)? = null,
): FuelTrimDiagnosticResult {
    val rpmBins = inputRkw?.yAxis?.map { it }?.toDoubleArray()
        ?: FuelTrimAnalyzer.DEFAULT_RPM_BINS
    val loadBins = inputRkw?.xAxis?.map { it }?.toDoubleArray()
        ?: FuelTrimAnalyzer.DEFAULT_LOAD_BINS
    return FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
        logData = logData,
        rpmBins = rpmBins,
        loadBins = loadBins,
        settings = settings,
        rowWeight = rowWeight,
        acceptedRow = acceptedRow,
    )
}


private fun sameFuelTrimShape(a: Map3d, b: Map3d): Boolean =
    a.xAxis.contentEquals(b.xAxis) && a.yAxis.contentEquals(b.yAxis) &&
        a.zAxis.size == b.zAxis.size && a.zAxis.indices.all { a.zAxis[it].size == b.zAxis[it].size }

/** Max Load as Torque & Timing reads it from the open file. */
fun fuelTrimFileMaxLoad(kfmiop: Pair<TableDefinition, Map3d>?, physics: EcuPhysicsModel): Double? {
    val (definition, raw) = kfmiop ?: return null
    val map = physics.normalizeKfmiop(raw, definition)
    val value = if (map.xAxis.isEmpty() && map.yAxis.isEmpty()) {
        map.zAxis.singleOrNull()?.singleOrNull()
    } else {
        Kfmiop.fullTorqueLoad(map)
    }
    return value?.takeIf { it.isFinite() && it > 0.0 }
}

data class FuelTrimGridProposal(
    val table: TableDefinition,
    val parent: Map3d,
    val current: Map3d,
    val proposed: Array<Array<Double>>,
    val diagnostics: FuelTrimDiagnosticResult?,
    val changedCells: Int?,
)

data class FuelTrimConstantWrite(
    val bank: Med17FuelBank,
    val multiplier: Double,
    val base: List<Pair<TableDefinition, Map3d>>,
    val scalars: List<Pair<TableDefinition, Double>>,
)

data class FuelTrimPlan(
    val axes: FuelTrimAxes,
    val available: List<RkwTableWithData>,
    val selected: List<RkwTableWithData>,
    val pickerSwitches: List<Int>,
    val grid: FuelTrimGridProposal? = null,
    val writes: List<Pair<TableDefinition, Map3d>> = emptyList(),
    val constants: FuelTrimConstantWrite? = null,
    val constantNote: String? = null,
    val erased: List<String> = emptyList(),
    val notes: List<String> = emptyList(),
    val problem: String? = null,
)

/** The page and probe's single batch. Only the page supplies typed axes and kept cells. */
fun planFuelTrim(
    calibration: CalibrationState,
    configured: TableDefinition?,
    fileMaxLoad: Double?,
    logData: Map<Med17LogFileContract.Header, List<Double>>?,
    settings: FuelTrimSettings,
    selection: Med17FuelSwitchSelection,
    policy: MapWriteTargetPolicy,
    gateway: BinWriteGateway,
    baseBin: File?,
    readBase: (File, List<TableDefinition>) -> Result<List<Pair<TableDefinition, Map3d>>>,
    axisEdits: Map<FuelTrimAxisKey, List<Double>> = emptyMap(),
    kept: Set<FuelTrimCell> = emptySet(),
    baseLabel: String? = null,
    baseProblem: String? = null,
    axisPlan: FuelTrimAxes? = null,
): FuelTrimPlan {
    val tables = FuelTrimBulkApply.enumerateRkwTables(calibration.tables).distinctBy { it.tableDefinition.zAxis.address }
    val axes = axisPlan ?: FuelTrimAxes.plan(calibration, tables, logData, fileMaxLoad, gateway, axisEdits)
    val switched = tables.filter { it.metadata.isMapSwitch }
    val direct = policy.discoverTargets(CalibrationMapFamily.KRKATE_GDI, calibration.tables)
    val port = policy.discoverTargets(CalibrationMapFamily.KRKATE_PFI, calibration.tables)
    val gasoline = direct.gasolineSlots + port.gasolineSlots
    val ethanol = direct.ethanolSlots + port.ethanolSlots
    val switches = (switched.map { it.metadata.mapSwitchIndex } + (gasoline + ethanol).map { it.mapSwitchIndex })
        .filter { it in 0..9 }.distinct().sorted()
    val targetSwitches = selection.targetSwitches(switches).toSet()
    val selected = if (switched.isEmpty()) tables else tables.filter {
        if (it.metadata.isMapSwitch) it.metadata.mapSwitchIndex in targetSwitches else selection.all
    }

    val expectedNative = if (switched.isEmpty() || selection.all) 3 else 0
    val expectedCopies = if (switched.isEmpty()) 0 else 6 * targetSwitches.size
    val missing = (expectedNative + expectedCopies - selected.size).coerceAtLeast(0)
    val notes = mutableListOf<String>()
    if (missing > 0) {
        val reason = calibration.withheldDefinitions.firstOrNull {
            RkwTableMetadata.isRkwTable(it.name, it.name)
        }?.reason
        val label = if (missing == 1) "fuel trim table missing" else "fuel trim tables missing"
        notes += listOfNotNull("$missing $label", reason).joinToString(" · ")
    }

    val preliminary = FuelTrimPlan(
        axes, tables, selected, switches.takeIf { switched.isNotEmpty() }.orEmpty(), notes = notes,
    )
    val bin = calibration.binFile ?: return preliminary
    val reference = shownTrimTable(configured, selected, tables)
        ?: return preliminary.copy(problem = baseProblem)
    val axisAdjusted = axes.writes.associate { it.first.zAxis.address to it.second }
    val rkw = axisAdjusted[reference.tableDefinition.zAxis.address] ?: reference.map
    if (logData == null || baseProblem != null) {
        val grid = FuelTrimGridProposal(reference.tableDefinition, rkw, reference.map, rkw.zAxis, null, null)
        return preliminary.copy(
            grid = grid, writes = axes.writes, problem = baseProblem,
            notes = notes + listOfNotNull(storageLimitNote(axes.heldAtLimit.values.sum())),
        )
    }
    if (baseBin == null) return preliminary.copy(problem = "No revision to correct from.")

    val rows = FuelTrimRowWeights.from(logData, Ds1BlendCurves.from(calibration.tables)[BlendKind.FUEL])
    val accepted = mutableListOf<FuelTrimAcceptedRow>()
    val hasSharedFuelTables = switched.isEmpty() && gasoline.isNotEmpty() && ethanol.isNotEmpty()
    val shared = if (hasSharedFuelTables) {
        analyzeFuelTrimData(logData, settings, rkw, acceptedRow = { accepted.add(it) })
        FuelTrimSharedFuels.from(accepted, rows, settings.minimumSamples)
    } else {
        FuelTrimSharedFuels(null, null)
    }
    val minority = shared.minority
    val constantSlots = when (minority) {
        Med17FuelBank.GASOLINE -> gasoline
        Med17FuelBank.ETHANOL -> ethanol
        null -> emptyList()
    }.filter { it.mapSwitchIndex in targetSwitches }.distinctBy { it.definition.zAxis.address }
    val result = preliminary.copy(
        pickerSwitches = switches.takeIf { switched.isNotEmpty() || minority != null }.orEmpty(),
    )

    return runCatching {
        var mixedWithoutCurve = accepted.any { rows[it.index].fuel.mixedWithoutCurve }
        val historical = readBase(baseBin, (selected.map { it.tableDefinition } + reference.tableDefinition +
            constantSlots.map { it.definition }).distinct()).getOrThrow().toMap()
        val analysis = mutableMapOf<Triple<List<Double>, List<Double>, Med17FuelBank?>, FuelTrimDiagnosticResult>()
        fun analyze(map: Map3d, bank: Med17FuelBank?): FuelTrimDiagnosticResult {
            val key = Triple(map.xAxis.toList(), map.yAxis.toList(), bank)
            return analysis.getOrPut(key) {
                analyzeFuelTrimData(
                    logData, settings, map,
                    rowWeight = { index ->
                        if (switched.isNotEmpty() && !rows[index].onSwitches(targetSwitches)) 0.0
                        else rows[index].forFuel(bank)
                    },
                    acceptedRow = { row ->
                        if (switched.isNotEmpty() && rows[row.index].fuel.mixedWithoutCurve) mixedWithoutCurve = true
                    },
                )
            }
        }

        val writes = axes.writes.associateByTo(linkedMapOf()) { it.first.zAxis.address }
        val heldAtLimit = axes.heldAtLimit.toMutableMap()
        var grid: FuelTrimGridProposal? = null
        var constantWrite: FuelTrimConstantWrite? = null
        var constantNote: String? = "Too few second-fuel samples".takeIf { hasSharedFuelTables && minority == null }
        val erased = mutableListOf<String>()
        var missingBase = 0
        for (table in (selected + reference).distinct()) {
            val def = table.tableDefinition
            val address = def.zAxis.address
            val base = historical[def]?.takeIf { it.zAxis.isNotEmpty() }
            if (base == null) {
                missingBase++
                continue
            }
            if (FuelTrimBulkApply.isUninitializedErasedFlash(def, base)) {
                erased += table.metadata.displayLabel
                continue
            }

            val now = axisAdjusted[address] ?: table.map
            val carried = carryFuelTrimOntoDraftAxes(def, base, now)
                ?: error("The draft's rk_w axes differ from ${baseLabel ?: "the logs' revision"}'s, so a correction cannot be carried across.")
            val bank = when (table.metadata.fuelType) {
                RkwTableMetadata.FuelType.GASOLINE -> Med17FuelBank.GASOLINE
                RkwTableMetadata.FuelType.ETHANOL -> Med17FuelBank.ETHANOL
                RkwTableMetadata.FuelType.UNKNOWN -> shared.majority
            }
            val diag = analyze(carried, bank)
            val hasFuelRows = bank == null || diag.diagnostics.any { row -> row.any { it.effectiveSampleWeight > 0.0 } }
            val z = if (hasFuelRows) correctedFuelTrimZ(carried, diag, kept) else now.zAxis
            val underAxisOnly = if (carried === base) carried else SharedAxisBatch.atStorageLimit(def, carried).first
            if (hasFuelRows && underAxisOnly !== carried) {
                // Apply W4 to uncorrected follower cells. A correction that exceeds storage is refused by W5.
                var held = 0
                for (r in z.indices) for (c in z[r].indices) {
                    val value = carried.zAxis[r][c]
                    val limit = underAxisOnly.zAxis[r][c]
                    if (z[r][c] == value && value != limit) {
                        z[r][c] = limit
                        held++
                    }
                }
                if (table in selected) heldAtLimit[address] = held
            }
            val axisWrite = writes[address]?.second
            val patch = Map3d(axisWrite?.xAxis ?: emptyArray(), axisWrite?.yAxis ?: emptyArray(), z)
            val changedCells = changedTrimCells(gateway, bin, def, patch)
            if (table in selected && (changedCells > 0 || axisWrite != null)) writes[address] = def to patch
            if (table == reference || grid == null) {
                grid = FuelTrimGridProposal(def, carried, table.map, z, diag, changedCells)
            }
            if (table == reference && minority != null) {
                val stored = Map3d(carried.xAxis, carried.yAxis, Array(z.size) { r ->
                    Array(z[r].size) { c -> gateway.storedValue(def.zAxis, z[r][c]) }
                })
                val residual = fuelTrimResidualFactor(accepted, rows, minority, targetSwitches, settings) { row ->
                    stored.lookup(row.load, row.rpm) / underAxisOnly.lookup(row.load, row.rpm)
                }
                val remaining = residual.multiplier
                if (remaining != null) {
                    val scalarBase = constantSlots.mapNotNull { slot ->
                        historical[slot.definition]?.takeUnless {
                            FuelTrimBulkApply.isUninitializedErasedFlash(slot.definition, it)
                        }?.let { slot.definition to it }
                    }
                    val missingConstants = 2 * targetSwitches.size - scalarBase.size
                    if (missingConstants > 0) notes += "$missingConstants injector constants missing"
                    constantWrite = planMinorityScalars(minority, remaining, scalarBase, bin, gateway, writes)
                } else constantNote = if (residual.enoughSamples) "Second-fuel trim within threshold" else
                    "Too few second-fuel samples"
            }
        }
        if (missingBase > 0) notes += "$missingBase tables missing in ${baseLabel ?: "the logs' revision"}"
        if (erased.isNotEmpty()) notes += "${erased.size} erased flash slots skipped"
        if (mixedWithoutCurve) notes += mixedFuelWithoutCurveWarning(BlendKind.FUEL)
        storageLimitNote(writes.keys.sumOf { heldAtLimit[it] ?: 0 })?.let(notes::add)
        result.copy(
            grid = grid, writes = writes.values.toList(), constants = constantWrite,
            constantNote = constantNote, notes = notes, erased = erased,
        )
    }.getOrElse {
        result.copy(problem = it.message ?: "Fuel trim proposal could not be calculated")
    }
}

private fun storageLimitNote(count: Int): String? = when (count) {
    0 -> null
    1 -> "1 cell held at its storage limit"
    else -> "$count cells held at their storage limits"
}

private fun planMinorityScalars(
    bank: Med17FuelBank,
    multiplier: Double,
    base: List<Pair<TableDefinition, Map3d>>,
    bin: File,
    gateway: BinWriteGateway,
    writes: MutableMap<Int, Pair<TableDefinition, Map3d>>,
): FuelTrimConstantWrite? {
    val scalars = mutableListOf<Pair<TableDefinition, Double>>()
    for ((definition, map) in base) {
        val original = map.zAxis.singleOrNull()?.singleOrNull() ?: continue
        val scaled = original * multiplier
        require(multiplier.isFinite() && multiplier > 0.0 && scaled.isFinite() && scaled > 0.0) {
            "Refusing to write '${definition.tableName}': invalid fuel trim factor"
        }
        val values = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(scaled)))
        if (changedTrimCells(gateway, bin, definition, values) > 0) {
            writes[definition.zAxis.address] = definition to values
            scalars += definition to scaled
        }
    }
    return FuelTrimConstantWrite(bank, multiplier, base, scalars).takeIf { scalars.isNotEmpty() }
}

private fun changedTrimCells(gateway: BinWriteGateway, file: File, def: TableDefinition, values: Map3d): Int =
    gateway.changedCellCount(file, def, values).getOrElse { failure ->
        val reason = failure.message ?: failure.javaClass.simpleName
        error(if (reason.startsWith("Refusing to write")) reason else "Refusing to write '${def.tableName}': $reason")
    }

private fun shownTrimTable(
    configured: TableDefinition?,
    selected: List<RkwTableWithData>,
    available: List<RkwTableWithData>,
): RkwTableWithData? {
    val options = selected.ifEmpty { available }
    val initialized = options.filterNot { FuelTrimBulkApply.isUninitializedErasedFlash(it.tableDefinition, it.map) }
    return initialized.firstOrNull { it.tableDefinition == configured }
        ?: initialized.firstOrNull()
        ?: options.firstOrNull()
}
