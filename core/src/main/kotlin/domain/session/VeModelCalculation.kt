package domain.session

import data.contract.Me7LogFileContract
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.alphan.AlphaNDiagnostic
import domain.model.optimizer.KfprgSolver
import domain.model.optimizer.KfurlSolver
import domain.model.optimizer.OptimizerCalculator
import domain.model.simulator.Me7Simulator
import domain.port.BinWriteGateway
import domain.port.LogSessionRepository
import ecu.api.EcuModule
import kotlinx.coroutines.CancellationException
import java.io.File
import kotlin.math.abs

private const val MIN_SAMPLES = 20
private const val KFPBRK_NOISE = 0.02
private const val KFPRG_TWICE_REASON = "KFPRG is defined twice — select one in Setup"
private const val KFPRG_LIMIT_REASON = "KFPRG fit ended at the 0–400 hPa search limit"

private fun kfprgBelowZeroReason(rpm: Double): String =
    "KFPRG would be below 0 hPa at ${rpm.toInt()} rpm: the file's cam-row offset is larger than the fit"

/** The z values a VE proposal will read back, used for dependent fits and stored-value comparisons. */
fun storedVeMap(writer: BinWriteGateway, definition: TableDefinition, map: Map3d): Map3d =
    Map3d(map).also { stored ->
        for (row in stored.zAxis) {
            for (column in row.indices) row[column] = writer.storedValue(definition.zAxis, row[column])
        }
    }

data class ParsedVeSamples(
    val allSamples: List<KfurlSolver.MeasuredPressureSample>,
    val error: String?,
    /** The logs hold half the pressure (a 5120 sensor), whatever the car's setting says. */
    val from5120: Boolean = false
)

/** What the fits make of one set of logs and maps: kept, so a click on the page does not search again. */
data class VeModelFits(
    val kfurlRefusal: String?,
    val kfprgRefusal: String?,
    val kfpbrkRefusal: String?,
    val kfurlCalculated: Map3d?,
    val kfprgCalculated: Map3d?,
    val kfurl: KfurlSolver.SolverResult?,
    val kfprg: KfprgSolver.SolverResult?
)

suspend fun parseVeSamples(
    reader: LogSessionRepository,
    module: EcuModule,
    files: List<File>,
    label: String,
    displacement: Double,
    supports5120: Boolean
): ParsedVeSamples {
    // Parse each file individually so Alpha-N-only logs (lacking pssol_w/ldtvm/rlsol_w/wdkba) are not
    // dropped when mixed with Optimizer-format logs in the same selection (#433).
    val combined = ArrayList<KfurlSolver.MeasuredPressureSample>()
    var from5120 = false
    var firstError: String? = null

    for (file in files) {
        val single = listOf(file)
        val opt = try {
            reader.parseOptimizerLogs(module, single, file.name, minThrottleAngle = 5.0)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

        val optSamples = extractPressureSamples(
            logData = opt?.me7FormatValues.orEmpty(),
            displacement = displacement,
            unhalve5120 = false // Me7StyleLogAdapter already un-halved pressures
        )
        if (optSamples.isNotEmpty()) {
            combined += optSamples
            if (opt?.normalizedFrom5120 == true) from5120 = true
            continue
        }

        // Fallback for Alpha-N / non-setpoint logs (e.g., pvdks_w + pus_w + rl_w without pssol_w/ldtvm)
        val alphaData = try {
            reader.parseAlphaNLogs(single)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyMap()
        }
        val alphaSamples = extractPressureSamples(
            logData = alphaData,
            displacement = displacement,
            unhalve5120 = supports5120
        )
        if (alphaSamples.isNotEmpty()) {
            combined += alphaSamples
            if (supports5120 && is5120Baro(alphaData[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER].orEmpty())) {
                from5120 = true
            }
        } else if (firstError == null) {
            firstError = opt?.fatalError
        }
    }

    if (combined.isNotEmpty()) {
        return ParsedVeSamples(combined, error = null, from5120 = from5120)
    }

    val reason = firstError
        ?: "Could not analyze $label: logs must include nmot, mshfm_w, msdk_w, pvdks_w, pus_w and rl_w."
    return ParsedVeSamples(emptyList(), error = reason)
}

/** A barometric pressure around half of sea level is a 5120 sensor's halved signal, not an altitude. */
private fun is5120Baro(values: List<Double>): Boolean {
    val finite = values.filter { it.isFinite() && it > 0.0 }.sorted()
    return finite.isNotEmpty() && finite[finite.size / 2] in 350.0..560.0
}

private fun extractPressureSamples(
    logData: Map<Me7LogFileContract.Header, List<Double>>,
    displacement: Double,
    unhalve5120: Boolean
): List<KfurlSolver.MeasuredPressureSample> {
    val rpms = logData[Me7LogFileContract.Header.RPM_COLUMN_HEADER] ?: return emptyList()
    val pvdksValues = logData[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] ?: return emptyList()
    val pusValues = logData[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER] ?: return emptyList()
    if (rpms.isEmpty() || pvdksValues.size != rpms.size || pusValues.size != rpms.size) return emptyList()

    val rlValues = logData[Me7LogFileContract.Header.ENGINE_LOAD_HEADER]
    val hasRl = rlValues != null && rlValues.size == rpms.size
    val mshfmValues = logData[Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER]
    val hasMshfm = mshfmValues != null && mshfmValues.size == rpms.size
    if (!hasRl && !hasMshfm) return emptyList()

    val throttleValues = logData[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]
    val setpoints = logData[Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER]?.takeIf { it.size == rpms.size }
    val tansValues = logData[Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER]
    val hasTans = tansValues != null && tansValues.size == rpms.size

    val baroScale = if (unhalve5120 && is5120Baro(pusValues)) 2.0 else 1.0

    val finiteRlMax = if (hasRl) rlValues!!.filter { it.isFinite() }.maxOrNull() else null
    val rlScale = if (finiteRlMax != null && finiteRlMax < 3.0) 100.0 else 1.0

    val maxMshfm = if (hasMshfm) mshfmValues!!.filter { it.isFinite() }.maxOrNull() ?: 0.0 else 0.0
    val mshfmToGps = if (maxMshfm > 650.0) 1.0 / 3.6 else 1.0
    val safeDisp = if (displacement.isFinite() && displacement > 0.0) displacement else 2.7

    val out = ArrayList<KfurlSolver.MeasuredPressureSample>(rpms.size)
    for (i in rpms.indices) {
        val rpm = rpms[i]
        val throttle = throttleValues?.getOrNull(i) ?: 90.0
        val pvdks = pvdksValues[i] * baroScale
        val pus = pusValues[i] * baroScale
        if (!rpm.isFinite() || !throttle.isFinite() || !pvdks.isFinite() || !pus.isFinite()) continue
        if (rpm <= 500.0 || rpm > 25000.0 || pvdks <= 100.0 || pus <= 800.0) continue

        val iatC = if (hasTans) tansValues!![i].takeIf { it.isFinite() && it in -40.0..150.0 } ?: 20.0 else 20.0
        val rawRl = if (hasRl) rlValues!![i] else Double.NaN
        val scaledRl = if (rawRl.isFinite()) rawRl * rlScale else Double.NaN
        val load = if (scaledRl.isFinite() && scaledRl > 0.5) {
            scaledRl
        } else if (hasMshfm && mshfmValues!![i].isFinite() && mshfmValues[i] > 1.0) {
            val nCyl = if (safeDisp > 2.0) 6.0 else 4.0
            val strokesPerSec = rpm * nCyl / 120.0
            val gps = mshfmValues[i] * mshfmToGps
            val mgPerHub = gps * 1000.0 / strokesPerSec
            val theoMgPerHub = (safeDisp * 1000.0 / nCyl) * 1.2929
            mgPerHub / theoMgPerHub * 100.0
        } else {
            continue
        }
        if (!load.isFinite() || load <= 0.0) continue
        out += KfurlSolver.MeasuredPressureSample(
            rpm = rpm,
            actualLoadPct = load,
            manifoldPressureHpa = pvdks,
            baroHpa = pus,
            throttleDeg = throttle,
            iatC = iatC,
            requestedPressureHpa = setpoints?.get(i)?.takeIf { it.isFinite() && it > 0.0 }?.times(baroScale)
        )
    }
    return out
}

fun veSolverSamples(allSamples: List<KfurlSolver.MeasuredPressureSample>): List<KfurlSolver.MeasuredPressureSample> {
    val wotSamples = allSamples.filter { it.throttleDeg >= 80.0 }
    return when {
        wotSamples.size >= 20 -> wotSamples
        else -> {
            val highLoad = allSamples.filter { it.actualLoadPct > 80.0 }
            if (highLoad.size >= 20) highLoad else allSamples
        }
    }
}

fun fitVeModel(
    noKfurlReason: String?,
    allSamples: List<KfurlSolver.MeasuredPressureSample>,
    solverSamples: List<KfurlSolver.MeasuredPressureSample>,
    kfurlPair: FlowTable?,
    kfprgPair: FlowTable?,
    kfpbrkPair: FlowTable?,
    kfprgDefinedTwice: Boolean,
    currentKfurlPhysical: Double?,
    currentKfprgPhysical: Double,
    kfurlZScale: Double,
    kfprgZScale: Double,
): VeModelFits {
    var kfurlRefusal: String? = null
    var kfprgRefusal: String? = null
    var kfpbrkRefusal: String? = null
    var kfurlCalculated: Map3d? = null
    var kfprgCalculated: Map3d? = null
    var solvedKfurlResult: KfurlSolver.SolverResult? = null
    var solvedKfprgResult: KfprgSolver.SolverResult? = null

    val tooFew = allSamples.size in 1 until MIN_SAMPLES
    if (noKfurlReason != null || currentKfurlPhysical == null) {
        kfurlRefusal = noKfurlReason
        kfprgRefusal = noKfurlReason
        kfpbrkRefusal = noKfurlReason
    } else if (tooFew) {
        val reason = "${allSamples.size} usable samples in these logs, $MIN_SAMPLES are needed"
        kfurlRefusal = reason
        kfprgRefusal = reason
        kfpbrkRefusal = reason
    } else {
        if (kfprgDefinedTwice) {
            kfprgRefusal = KFPRG_TWICE_REASON
        }
        if (allSamples.size >= MIN_SAMPLES) {
            solvedKfurlResult = KfurlSolver.solveFromMeasuredPressure(
                samples = allSamples,
                currentKfurl = currentKfurlPhysical,
                kfprgHpa = currentKfprgPhysical,
                kfpbrkMap = kfpbrkPair?.second
            )
            val bestKfurlPhysical = solvedKfurlResult?.optimalKfurl ?: currentKfurlPhysical
            if (kfurlPair != null && solvedKfurlResult != null) {
                kfurlCalculated = KfurlSolver.buildSuggestedMap(
                    currentMap = kfurlPair.second,
                    optimalKfurl = solvedKfurlResult.optimalKfurl,
                    perRpmValues = solvedKfurlResult.perRpmKfurl?.rpmValues,
                    kfurlZScale = kfurlZScale
                )
            }
            // What is left for KFPRG after KFURL: the load with KFURL's shape over rpm taken out. Fitted
            // against one KFURL it would correct that shape a second time.
            val perRpm = solvedKfurlResult?.takeIf { (kfurlPair?.second?.zAxis?.sumOf { it.size } ?: 0) > 1 }
            val afterKfurl = if (perRpm == null) solverSamples else solverSamples.map {
                it.copy(actualLoadPct = it.actualLoadPct / KfurlSolver.shapeAtRpm(perRpm, it.rpm))
            }

            if (!kfprgDefinedTwice) {
                when (
                    val prgOutcome = KfprgSolver.fitFromMeasuredPressure(
                        samples = afterKfurl,
                        kfurl = bestKfurlPhysical,
                        kfpbrkMap = kfpbrkPair?.second,
                        currentKfprg = currentKfprgPhysical
                    )
                ) {
                    is KfprgSolver.FitOutcome.Fitted -> {
                        val suggestion = kfprgPair?.let {
                            KfprgSolver.buildSuggestedMap(
                                currentMap = it.second,
                                result = prgOutcome.result,
                                kfprgZScale = kfprgZScale
                            )
                        }
                        // A refused KFPRG stays as the file has it, so KFPBRK and the chart keep the file's.
                        if (suggestion is KfprgSolver.Suggestion.BelowZero) {
                            kfprgRefusal = kfprgBelowZeroReason(suggestion.rpm)
                        } else {
                            solvedKfprgResult = prgOutcome.result
                            kfprgCalculated = (suggestion as? KfprgSolver.Suggestion.Built)?.map
                        }
                    }
                    is KfprgSolver.FitOutcome.AtSearchLimit -> {
                        kfprgRefusal = KFPRG_LIMIT_REASON
                    }
                    KfprgSolver.FitOutcome.InsufficientData -> Unit
                }
            }
        }
    }
    return VeModelFits(
        kfurlRefusal, kfprgRefusal, kfpbrkRefusal, kfurlCalculated, kfprgCalculated,
        solvedKfurlResult, solvedKfprgResult
    )
}

/**
 * KFPBRK corrected by what the model still gets wrong with [kfurlAt] and [kfprgAt] (physical units), or
 * [kfpbrk] itself when nothing is left. Where the logs have `pssol_w`, the rows where boost tracked it are
 * simulated by [Me7Simulator] and go to [OptimizerCalculator.suggestKfpbrkDelta]; otherwise every row is
 * compared at its measured pressure.
 */
fun solveKfpbrk(
    samples: List<KfurlSolver.MeasuredPressureSample>,
    kfpbrk: Map3d,
    kfurlAt: (Double) -> Double,
    kfprgAt: (Double) -> Double
): Map3d {
    val rows = samples.mapNotNull { s ->
        OptimizerCalculator.WotLogEntry(
            rpm = s.rpm,
            // Not the load the ECU asked for: suggestKfpbrkDelta's requested / actual ratio is measured
            // before the new KFURL, and would take it back out.
            requestedLoad = s.actualLoadPct,
            actualLoad = s.actualLoadPct,
            requestedMap = s.requestedPressureHpa ?: return@mapNotNull null,
            actualMap = s.manifoldPressureHpa,
            barometricPressure = s.baroHpa,
            wgdc = 0.0,
            throttleAngle = s.throttleDeg,
            intakeAirTemp = s.iatC
        )
    }
    val simulated = rows.map { row ->
        Me7Simulator.simulateEntry(
            row,
            Me7Simulator.CalibrationSet(kfpbrk = kfpbrk, kfurl = kfurlAt(row.rpm), kfprg = kfprgAt(row.rpm))
        )
    }
    val delta = OptimizerCalculator.suggestKfpbrkDelta(rows, kfpbrk, simulationResults = simulated)
        ?: return AlphaNDiagnostic.suggestKfpbrkFromMeasuredPressure(samples, kfurlAt, kfprgAt, kfpbrk) ?: kfpbrk

    val suggested = delta.suggested.zAxis
    return Map3d(kfpbrk.xAxis, kfpbrk.yAxis, Array(kfpbrk.zAxis.size) { r ->
        val file = kfpbrk.zAxis[r]
        val noise = file.indices.all { abs(suggested[r][it] - file[it]) <= KFPBRK_NOISE * abs(file[it]) }
        if (noise) file.copyOf() else suggested[r].copyOf()
    })
}

fun firstNonZeroRowAverage(map: Map3d): Double {
    for (row in map.zAxis) {
        val nonZero = row.filter { it.isFinite() && it != 0.0 }
        if (nonZero.isNotEmpty()) return nonZero.average()
    }
    return map.zAxis.firstOrNull()?.firstOrNull()?.takeIf { it.isFinite() } ?: 0.0
}

fun lookupRpmRow0(map: Map3d?, rpm: Double): Double? {
    if (map == null || map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
    val z = map.zAxis
    if (z.size == 1 && z[0].size == 1) return z[0][0].takeIf { it.isFinite() && it != 0.0 }
    val xMax = map.xAxis.maxOrNull() ?: 0.0
    return if (z.size == 1 || xMax > 200.0) {
        val row = z.firstOrNull { r -> r.any { it.isFinite() && it != 0.0 } } ?: return null
        interpAxis(map.xAxis, row, rpm)
    } else {
        val col = (0 until z[0].size).firstOrNull { c -> z.any { it[c].isFinite() && it[c] != 0.0 } } ?: return null
        val vals = Array(z.size) { r -> z[r][col] }
        interpAxis(map.yAxis, vals, rpm)
    }
}

private fun interpAxis(axis: Array<Double>, values: Array<Double>, target: Double): Double? {
    if (axis.isEmpty() || values.isEmpty()) return null
    val n = minOf(axis.size, values.size)
    if (n == 1) return values[0].takeIf { it.isFinite() && it != 0.0 }
    if (target <= axis[0]) return values[0].takeIf { it.isFinite() && it != 0.0 }
    if (target >= axis[n - 1]) return values[n - 1].takeIf { it.isFinite() && it != 0.0 }
    for (i in 0 until n - 1) {
        if (target in axis[i]..axis[i + 1]) {
            val t = if (axis[i + 1] > axis[i]) (target - axis[i]) / (axis[i + 1] - axis[i]) else 0.0
            return (values[i] + t * (values[i + 1] - values[i])).takeIf { it.isFinite() && it != 0.0 }
        }
    }
    return values[0].takeIf { it.isFinite() && it != 0.0 }
}
