package domain.session

import data.contract.Med17LogFileContract
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.fueltrim.FuelTrimCell
import domain.model.fueltrim.FuelTrimDiagnosticResult
import domain.model.fueltrim.FuelTrimSettings
import domain.model.range.RangeQuantity
import domain.model.range.RangeResample
import domain.model.sharedaxis.PastTop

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
    inputRkw: Map3d?
): FuelTrimDiagnosticResult {
    val rpmBins = inputRkw?.yAxis?.map { it }?.toDoubleArray()
        ?: FuelTrimAnalyzer.DEFAULT_RPM_BINS
    val loadBins = inputRkw?.xAxis?.map { it }?.toDoubleArray()
        ?: FuelTrimAnalyzer.DEFAULT_LOAD_BINS
    return FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
        logData = logData,
        rpmBins = rpmBins,
        loadBins = loadBins,
        settings = settings
    )
}


private fun sameFuelTrimShape(a: Map3d, b: Map3d): Boolean =
    a.xAxis.contentEquals(b.xAxis) && a.yAxis.contentEquals(b.yAxis) &&
        a.zAxis.size == b.zAxis.size && a.zAxis.indices.all { a.zAxis[it].size == b.zAxis[it].size }
