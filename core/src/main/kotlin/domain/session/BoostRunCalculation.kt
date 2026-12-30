package domain.session

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import data.parser.me7log.Me7LogParser
import data.parser.med17log.Med17LogParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.ldrpid.BaseBoostMap
import domain.model.ldrpid.BoostRunMaps
import domain.model.ldrpid.BoostTracking
import domain.model.ldrpid.BoostTwin
import domain.model.ldrpid.FixedDutyMeasurements
import domain.model.ldrpid.FixedDutyRun
import domain.model.ldrpid.FixedDutySweep
import domain.model.ldrpid.IlimitChannels
import domain.model.ldrpid.OverboostCut
import domain.model.me7.Hack5120Mode
import domain.model.range.RangeQuantity
import domain.model.sharedaxis.AxisFamilies
import domain.model.sharedaxis.SharedAxisWritePlan
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.port.BinWriteGateway
import java.io.File
import java.util.Locale
import kotlin.math.abs

fun boostRunCutScale(current: BoostRunMaps, hack5120: Boolean): Double {
    val axis = current.cut?.table?.first?.zAxis
    return when (axis?.unit?.lowercase(Locale.ROOT)) {
        "psi" -> 68.9476
        "bar" -> 1000.0
        "kpa" -> 10.0
        else -> if (!hack5120) 1.0 else when (val slope = Hack5120Mode.linearSlope(axis)) {
            null -> Double.NaN
            else -> when {
                abs(slope - 5.0) <= 0.1 -> 2.0
                abs(slope - 10.0) <= 0.1 -> 1.0
                else -> Double.NaN
            }
        }
    }
}

fun boostRunCutAxisScale(current: BoostRunMaps, hack5120: Boolean): Double? {
    val cut = current.cut?.table?.first
    val axis = if (cut?.xAxis?.unit.equals("rpm", ignoreCase = true)) cut?.yAxis else cut?.xAxis
    return when (axis?.unit?.lowercase(Locale.ROOT)) {
        "psi" -> 68.9476
        "bar" -> 1000.0
        "kpa" -> 10.0
        else -> if (!hack5120) 1.0 else when (val slope = Hack5120Mode.linearSlope(axis)) {
            null -> null
            else -> when {
                abs(slope - 10.0) <= 0.1 -> 2.0
                abs(slope - 20.0) <= 0.1 -> 1.0
                else -> null
            }
        }
    }
}

fun calculateBoostRunCut(
    duty: Int,
    current: BoostRunMaps,
    original: BoostRunMaps?,
    curve: FixedDutyMeasurements.Curve?,
    tracking: List<BoostTracking.Row>,
    sweep: FixedDutySweep.State,
    pressureHpaPerUnit: Double,
    cutHpaPerUnit: Double,
    writer: BinWriteGateway,
): FixedDutyRun.CutChange? {
    val cut = current.cut ?: return null
    val originalCut = original?.cut ?: return null
    if (curve == null) return null
    if (!cutHpaPerUnit.isFinite()) error("Refusing to write '${cut.symbol}'. Unknown pressure scale.")
    val axis = cut.table.first.zAxis
    val runsOnly = sweep.reach >= 0 && duty <= sweep.reach + FixedDutySweep.MAX_RUN_GAP
    return OverboostCut.forRun(
        duty, curve.measuredOverAmbient(pressureHpaPerUnit, runsOnly = runsOnly), curve.counts(runsOnly = runsOnly),
        tracking.map { row -> row.copy(requested = row.requested?.times(pressureHpaPerUnit)) }, sweep,
        originalCut.table.second, cut.table.second, cutHpaPerUnit,
    ) { value ->
        val stored = writer.storedValue(axis, value)
        if (stored >= value) stored
        else {
            val slope = Hack5120Mode.linearSlope(axis) ?: error("Refusing to write '${cut.symbol}'. Unknown pressure scale.")
            writer.storedValue(axis, value + slope / 2.0 + 1e-8)
        }
    }
}

/**
 * Returns the overboost-cut map symbol when a positive fixed-duty run has no boost prediction (no logged request or
 * fewer than 3 rows at every RPM), so the UI can tell the tuner the map stays as it is without blocking the write.
 * Returns `null` for 0 % runs, when no cut map exists, or when boost is predicted.
 */
fun unpredictedRunCutSymbol(
    duty: Int,
    current: BoostRunMaps,
    curve: FixedDutyMeasurements.Curve?,
    tracking: List<BoostTracking.Row>,
    sweep: FixedDutySweep.State,
    pressureHpaPerUnit: Double,
): String? {
    if (duty <= 0) return null
    val cut = current.cut ?: return null
    if (curve == null) return cut.symbol
    val runsOnly = sweep.reach >= 0 && duty <= sweep.reach + FixedDutySweep.MAX_RUN_GAP
    val predicted = OverboostCut.hasPrediction(
        duty = duty,
        measured = curve.measuredOverAmbient(pressureHpaPerUnit, runsOnly = runsOnly),
        counts = curve.counts(runsOnly = runsOnly),
        request = tracking.map { row -> row.copy(requested = row.requested?.times(pressureHpaPerUnit)) },
        sweep = sweep,
    )
    return if (predicted) null else cut.symbol
}

data class BoostSweepProducts(val baseBoost: Map3d?, val cut: Map3d?)

fun boostRpmAlong(axis: AxisDefinition): RangeQuantity? {
    val unit = axis.unit.trim().lowercase(Locale.ROOT)
    return if (unit == "rpm" || unit == "1/min" || unit == "upm") RangeQuantity.RPM else null
}

fun copyBoostTwin(source: FlowTable, twin: FlowTable?): FlowTable? {
    val target = twin ?: return null
    return target.first to BoostTwin.copyToTwin(source.first, source.second, target.first, target.second)
}

fun planKfldimxWithTwin(
    tableDefinitions: List<TableDefinition>,
    tables: List<Pair<TableDefinition, Map3d>>,
    binFile: File?,
    primary: Pair<TableDefinition, Map3d>,
    currentPrimary: Map3d,
    kfldimxLowLift: Pair<TableDefinition, Map3d>?,
    families: AxisFamilies,
    checkBatch: (File, List<Pair<TableDefinition, Map3d>>) -> Unit,
): SharedAxisWritePlan {
    val twin = copyBoostTwin(primary, kfldimxLowLift)
    if (twin == null) {
        return SharedAxisWritePlanner.planSingleWithSiblings(
            tableDefinitions = tableDefinitions,
            tables = tables,
            binFile = binFile,
            primary = primary,
            currentPrimary = currentPrimary,
            families = families,
            along = ::boostRpmAlong,
            checkBatch = checkBatch,
        )
    }
    val alignedTables = if (tables.any { it.first == primary.first }) tables
    else tables.map { entry ->
        if (entry.first.zAxis.address == primary.first.zAxis.address &&
            entry.first.tableName == primary.first.tableName
        ) primary.first to currentPrimary else entry
    }
    return SharedAxisWritePlanner.planBatchWithSiblings(
        tableDefinitions = tableDefinitions,
        tables = alignedTables,
        binFile = binFile,
        writes = listOf(primary, twin),
        families = families,
        along = ::boostRpmAlong,
        checkBatch = checkBatch,
    )
}

fun calculateBoostSweepProducts(
    current: BoostRunMaps,
    originals: BoostRunMaps,
    curve: FixedDutyMeasurements.Curve?,
    pressureHpaPerUnit: Double,
    cutHpaPerUnit: Double,
    cutAxisHpaPerUnit: Double?,
    forceCut: Boolean,
    baselineEdits: Map<Double, Double>,
): BoostSweepProducts {
    val baseline = curve?.rpm?.mapIndexedNotNull { row, rpm ->
        val cell = curve.baseline(row) ?: return@mapIndexedNotNull null
        BaselinePressure(rpm, (baselineEdits[rpm] ?: cell.boost) * pressureHpaPerUnit, cell.ambient * pressureHpaPerUnit)
    }.orEmpty()
    val base = baseline.associate { it.rpm to it.overAmbient }
    val baseAbs = baseline.associate { it.rpm to it.overAmbient + it.ambient }
    val ambient = baseline.minOfOrNull { it.ambient }?.let { it..baseline.maxOf { sample -> sample.ambient } }
    val cut = originals.cut?.let { cut ->
        val pressureAxis = if (cut.table.first.xAxis?.unit.equals("rpm", ignoreCase = true)) cut.table.first.yAxis
        else cut.table.first.xAxis
        val axisScale = when (pressureAxis?.unit?.lowercase()) {
            "bar" -> 1000.0
            "kpa" -> 10.0
            "psi" -> 68.9476
            else -> cutAxisHpaPerUnit
        }
        val calculated = if (cutHpaPerUnit.isFinite() && axisScale != null && axisScale.isFinite()) {
            OverboostCut.fromBaseBoost(cut.kind, cut.table.second, baseAbs, axisScale, cutHpaPerUnit)
        } else null
        calculated ?: cut.table.second.takeIf { forceCut }
    }
    val hasBaselineRun = curve != null && 0 in curve.sweep().runs
    val baseBoost = if (!hasBaselineRun || ambient == null) null else current.baseBoost?.let {
        BaseBoostMap.propose(it.second, current.baseBoostFactor?.second, base, ambient).map
    }
    return BoostSweepProducts(baseBoost, cut)
}

private data class BaselinePressure(val rpm: Double, val overAmbient: Double, val ambient: Double)

data class BoostIlimitRead(
    val channels: IlimitChannels,
    /** Number of parsed rows contributed by each accepted log file, in the same order as `parseLdrpidLogs`. */
    val rowsPerFile: List<Pair<File, Int>>,
) {
    companion object {
        val EMPTY = BoostIlimitRead(IlimitChannels.EMPTY, emptyList())
    }
}

/**
 * Reads row-aligned optional I-limit channels (`tmot`, `ubsq`/`wub`, `ldimxr_w`, `ldimxrk_w`, `ldimx_w`) and per-file
 * row counts for the same [files] and row selection as `parseLdrpidLogs`.
 */
fun readBoostIlimitChannelsWithFiles(
    platform: EcuPlatform,
    files: List<File>,
    headers: LogHeaderConfig = LogHeaderConfig.DEFAULT,
): BoostIlimitRead {
    if (files.isEmpty()) return BoostIlimitRead.EMPTY
    var combined = IlimitChannels.EMPTY
    val rowsPerFile = mutableListOf<Pair<File, Int>>()
    if (platform == EcuPlatform.MED17) {
        for (file in files) {
            if (!file.isFile) continue
            val parser = Med17LogParser(headers.med17)
            val parsed = runCatching {
                parser.parseLogFile(Med17LogParser.LogType.LDRPID, file)
            }.getOrNull() ?: continue
            val count = parsed[Med17LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]?.size ?: 0
            if (count > 0) {
                combined += parser.ilimitChannels
                rowsPerFile += file to count
            }
        }
        return BoostIlimitRead(combined, rowsPerFile)
    }
    for (file in files) {
        if (!file.isFile) continue
        val parser = Me7LogParser(headers.me7)
        val parsed = runCatching {
            parser.parseLogFile(Me7LogParser.LogType.LDRPID, file)
        }.getOrNull() ?: continue
        val count = parsed[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]?.size ?: 0
        if (count > 0) {
            combined += parser.ilimitChannels
            rowsPerFile += file to count
        }
    }
    return BoostIlimitRead(combined, rowsPerFile)
}

/**
 * Reads row-aligned optional I-limit channels (`tmot`, `ubsq`/`wub`, `ldimxr_w`, `ldimxrk_w`, `ldimx_w`) for the
 * same [files] and row selection as `parseLdrpidLogs`.
 */
fun readBoostIlimitChannels(
    platform: EcuPlatform,
    files: List<File>,
    headers: LogHeaderConfig = LogHeaderConfig.DEFAULT,
): IlimitChannels = readBoostIlimitChannelsWithFiles(platform, files, headers).channels
