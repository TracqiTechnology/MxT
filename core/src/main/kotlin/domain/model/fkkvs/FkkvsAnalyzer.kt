package domain.model.fkkvs

import data.logger.detectCsvDelimiter
import data.logger.parseLogDouble
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import org.apache.commons.csv.CSVFormat
import java.io.File
import java.util.Locale
import kotlin.math.abs

/** A single ME7 log row for FKKVS fuel-system linearization analysis. */
data class FkkvsSample(
    val rpm: Double,
    val injectionTimeMs: Double,
    val stftFactor: Double,
    val ltftFactor: Double = 1.0,
    val closedLoopActive: Boolean? = null,
    val targetLambda: Double = Double.NaN,
    val coolantC: Double = 90.0
)

/** Result of reading ME7 CSV files for FKKVS, including warnings for files missing required columns. */
data class FkkvsLoadResult(
    val samples: List<FkkvsSample>,
    val skippedWarnings: List<String> = emptyList()
)

/** Result of analyzing closed-loop fuel trims across an ME7 BIN's `FKKVS(ti_b1, nmot)` grid. */
data class FkkvsAnalysisResult(
    val tiAxisMs: DoubleArray,
    val rpmAxis: DoubleArray,
    val baseFkkvs: Map3d,
    val proposedFkkvs: Map3d,
    val avgTrimPctGrid: Array<DoubleArray>,
    val sampleCounts: Array<IntArray>,
    val totalSamples: Int,
    val usedSamples: Int,
    val modifiedCells: Int,
    val warnings: List<String>
)

/**
 * ME7 `FKKVS` (Correction Factor for Fuel Supply System) 16×16 analyzer.
 *
 * Per ME7 Funktionsrahmen (`%RKTI` / `FKKVS`): `FKKVS` multiplies effective injection time
 * across `(ti_b1 [ms] × nmot [RPM])` to compensate for returnless rail pulsations and
 * non-linear injector behavior at low/mid pulse widths after `KRKTE`, `TVUB`, and `MLHFM`
 * are dialed in.
 *
 * A combined closed-loop trim factor `fr_w * fra_w > 1.0` means the ECU had to add fuel
 * at that `(ti, nmot)` cell → `FKKVS_new = FKKVS_old * trimFactor`.
 */
object FkkvsAnalyzer {

    const val MIN_COOLANT_C = 65.0
    const val MAX_LAMBDA_DEV = 0.03
    const val MIN_TI_MS = 0.15
    const val FKKVS_MIN = 0.70
    const val FKKVS_MAX = 1.40

    /** What one count of FKKVS's injection-time breakpoints is: 1/375 ms (DAMOS C22mb31g: 174.76 ms for 16 bits), as in ti_b1. */
    private const val MS_PER_COUNT = 1.0 / 375.0

    /** What the 2017 XDF, the newest 2019 XDF and the 2019 KP say it is. */
    private const val MS_PER_COUNT_AS_LISTED = 0.004

    /**
     * [map], read with [def], on the injection times the ECU compares ti_b1 with. A definition that lists 0.004 ms per
     * count reads them half as long again, which puts a correction in the wrong column. Only the breakpoints change:
     * write the result's values, never its axes, with [def].
     */
    fun onEcuTimes(def: TableDefinition, map: Map3d): Map3d {
        fun times(axis: AxisDefinition?, values: Array<Double>): Array<Double> {
            val listed = axis?.equation?.substringBefore('*')?.trim()?.toDoubleOrNull()
            if (listed != MS_PER_COUNT_AS_LISTED) return values
            return Array(values.size) { values[it] * (MS_PER_COUNT / MS_PER_COUNT_AS_LISTED) }
        }
        return Map3d(times(def.xAxis, map.xAxis), times(def.yAxis, map.yAxis), map.zAxis)
    }

    /** Parse ME7Logger CSV files directly for FKKVS analysis (requires `nmot`, `ti_b1`, `fr_w`). */
    fun loadMe7Files(files: List<File>): List<FkkvsSample> = loadMe7FilesWithReport(files).samples

    /**
     * Parse ME7Logger CSV files for FKKVS analysis and report any files lacking required columns
     * (`nmot`, `ti_b1`/`te_w`, `fr_w`).
     */
    fun loadMe7FilesWithReport(files: List<File>): FkkvsLoadResult {
        val out = mutableListOf<FkkvsSample>()
        val skipped = mutableListOf<String>()
        for (file in files) {
            if (!file.isFile) continue
            runCatching {
                val delimiter = detectCsvDelimiter(file)
                file.bufferedReader(Charsets.ISO_8859_1).use { reader ->
                    val parser = CSVFormat.RFC4180.withDelimiter(delimiter).parse(reader)
                    var colMap: Map<String, Int>? = null
                    var missingCols: List<String> = emptyList()
                    for (rec in parser) {
                        if (colMap == null) {
                            val first = if (rec.size() > 0) {
                                rec.get(0).trim().removePrefix("\uFEFF").removePrefix("\u00EF\u00BB\u00BF").removeSurrounding("\"").trim()
                            } else ""
                            if (first.equals("TimeStamp", ignoreCase = true) || first.equals("TIME", ignoreCase = true)) {
                                val map = mutableMapOf<String, Int>()
                                for (i in 0 until rec.size()) {
                                    val h = rec.get(i).trim().removePrefix("\uFEFF").removeSurrounding("\"").trim()
                                    if (h.isNotEmpty()) map.putIfAbsent(h.lowercase(Locale.ROOT), i)
                                }
                                colMap = map
                                missingCols = missingRequiredColumns(map)
                                if (missingCols.isNotEmpty()) break
                            }
                            continue
                        }
                        val cm = colMap
                        fun col(vararg keys: String): Double {
                            for (k in keys) {
                                val idx = cm[k] ?: continue
                                if (idx < rec.size()) {
                                    val v = parseLogDouble(rec.get(idx), delimiter)
                                    if (v != null && v.isFinite()) return v
                                }
                            }
                            return Double.NaN
                        }

                        val rpm = col("nmot", "nmot_w")
                        val ti = col("ti_b1", "te_w", "ti_b2")
                        val stft = col("fr_w", "frm_w")
                        if (!rpm.isFinite() || !ti.isFinite() || !stft.isFinite()) continue
                        val ltft = col("fra_w").let { if (it.isFinite()) it else 1.0 }
                        val blr = col("b_lr")
                        val lam = col("lamsbg_w")
                        val clt = col("tmot", "tmotlin").let { if (it.isFinite()) it else 90.0 }
                        out += FkkvsSample(
                            rpm = rpm,
                            injectionTimeMs = ti,
                            stftFactor = stft,
                            ltftFactor = ltft,
                            closedLoopActive = if (blr.isFinite()) blr >= 0.5 else null,
                            targetLambda = lam,
                            coolantC = clt
                        )
                    }
                    if (missingCols.isNotEmpty()) {
                        skipped += "Skipped ${file.name}: lacks ${missingCols.joinToString(", ")}."
                    }
                }
            }
        }
        return FkkvsLoadResult(samples = out, skippedWarnings = skipped)
    }

    /** Header-only scan returning `"Skipped <file>: lacks <cols>."` warnings for files missing required columns. */
    fun findSkippedFileWarnings(files: List<File>): List<String> {
        val skipped = mutableListOf<String>()
        for (file in files) {
            if (!file.isFile) continue
            runCatching {
                val delimiter = detectCsvDelimiter(file)
                file.bufferedReader(Charsets.ISO_8859_1).use { reader ->
                    val parser = CSVFormat.RFC4180.withDelimiter(delimiter).parse(reader)
                    for (rec in parser) {
                        val first = if (rec.size() > 0) {
                            rec.get(0).trim().removePrefix("\uFEFF").removePrefix("\u00EF\u00BB\u00BF").removeSurrounding("\"").trim()
                        } else ""
                        if (first.equals("TimeStamp", ignoreCase = true) || first.equals("TIME", ignoreCase = true)) {
                            val map = mutableMapOf<String, Int>()
                            for (i in 0 until rec.size()) {
                                val h = rec.get(i).trim().removePrefix("\uFEFF").removeSurrounding("\"").trim()
                                if (h.isNotEmpty()) map.putIfAbsent(h.lowercase(Locale.ROOT), i)
                            }
                            val missing = missingRequiredColumns(map)
                            if (missing.isNotEmpty()) {
                                skipped += "Skipped ${file.name}: lacks ${missing.joinToString(", ")}."
                            }
                            break
                        }
                    }
                }
            }
        }
        return skipped
    }

    private fun missingRequiredColumns(colMap: Map<String, Int>): List<String> = buildList {
        if ("nmot" !in colMap && "nmot_w" !in colMap) add("nmot")
        if ("ti_b1" !in colMap && "te_w" !in colMap && "ti_b2" !in colMap) add("ti_b1")
        if ("fr_w" !in colMap && "frm_w" !in colMap) add("fr_w")
    }

    /**
     * Bin [samples] onto [baseFkkvs]'s exact `(ti_b1 × nmot)` grid and compute conservative
     * median-based multiplicative corrections to `FKKVS`.
     */
    fun analyze(
        samples: List<FkkvsSample>,
        baseFkkvs: Map3d,
        minSamplesPerCell: Int = 5,
        trimThresholdPercent: Double = 1.5,
        dampingFactor: Double = 1.0,
        skippedWarnings: List<String> = emptyList()
    ): FkkvsAnalysisResult {
        require(minSamplesPerCell >= 1) { "minSamplesPerCell must be >= 1" }
        require(trimThresholdPercent.isFinite() && trimThresholdPercent >= 0.0) {
            "trimThresholdPercent must be finite and non-negative"
        }
        require(dampingFactor.isFinite() && dampingFactor in 0.1..1.0) {
            "dampingFactor must be in 0.1..1.0"
        }

        val rows = baseFkkvs.zAxis.size
        val cols = baseFkkvs.zAxis.firstOrNull()?.size ?: 0
        val tiOnX = (baseFkkvs.xAxis.maxOrNull() ?: 0.0) < (baseFkkvs.yAxis.maxOrNull() ?: 0.0)
        val tiAxis = if (tiOnX) DoubleArray(baseFkkvs.xAxis.size) { baseFkkvs.xAxis[it] }
        else DoubleArray(baseFkkvs.yAxis.size) { baseFkkvs.yAxis[it] }
        val rpmAxis = if (tiOnX) DoubleArray(baseFkkvs.yAxis.size) { baseFkkvs.yAxis[it] }
        else DoubleArray(baseFkkvs.xAxis.size) { baseFkkvs.xAxis[it] }

        val warnings = mutableListOf<String>()
        if (rows == 0 || cols == 0 || tiAxis.isEmpty() || rpmAxis.isEmpty()) {
            warnings += "FKKVS map has empty axes."
            return FkkvsAnalysisResult(
                tiAxisMs = tiAxis,
                rpmAxis = rpmAxis,
                baseFkkvs = baseFkkvs,
                proposedFkkvs = Map3d(baseFkkvs),
                avgTrimPctGrid = Array(rows) { DoubleArray(cols) },
                sampleCounts = Array(rows) { IntArray(cols) },
                totalSamples = samples.size,
                usedSamples = 0,
                modifiedCells = 0,
                warnings = warnings
            )
        }

        val cellValues = Array(rows) { Array(cols) { mutableListOf<Double>() } }
        var used = 0

        for (s in samples) {
            if (!s.rpm.isFinite() || s.rpm < 400.0) continue
            if (!s.injectionTimeMs.isFinite() || s.injectionTimeMs < MIN_TI_MS) continue
            if (!s.stftFactor.isFinite() || s.stftFactor !in 0.70..1.35) continue
            if (!s.ltftFactor.isFinite() || s.ltftFactor !in 0.70..1.35) continue
            if (s.coolantC.isFinite() && s.coolantC < MIN_COOLANT_C) continue
            if (s.closedLoopActive == false) continue
            if (s.targetLambda.isFinite() && abs(s.targetLambda - 1.0) > MAX_LAMBDA_DEV) continue

            val combined = (s.stftFactor * s.ltftFactor).coerceIn(0.70, 1.35)
            val tiIdx = nearestIndex(tiAxis, s.injectionTimeMs)
            val rpmIdx = nearestIndex(rpmAxis, s.rpm)
            val row = if (tiOnX) rpmIdx else tiIdx
            val col = if (tiOnX) tiIdx else rpmIdx
            if (row !in 0 until rows || col !in 0 until cols) continue

            cellValues[row][col].add(combined)
            used++
        }

        val avgTrimPct = Array(rows) { DoubleArray(cols) }
        val counts = Array(rows) { IntArray(cols) }
        val outZ = Array(rows) { r -> Array(cols) { c -> baseFkkvs.zAxis[r][c] } }
        var modified = 0

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val vals = cellValues[r][c]
                counts[r][c] = vals.size
                if (vals.isEmpty()) continue
                val med = median(vals)
                val pct = (med - 1.0) * 100.0
                avgTrimPct[r][c] = pct
                if (vals.size >= minSamplesPerCell && abs(pct) >= trimThresholdPercent) {
                    val dampedFactor = 1.0 + (med - 1.0) * dampingFactor
                    val updated = (baseFkkvs.zAxis[r][c] * dampedFactor).coerceIn(FKKVS_MIN, FKKVS_MAX)
                    if (abs(updated - baseFkkvs.zAxis[r][c]) > 1e-4) {
                        outZ[r][c] = updated
                        modified++
                    }
                }
            }
        }

        if (used == 0) {
            warnings += "No warm closed-loop samples with ti_b1 and fr_w found."
        } else {
            warnings += String.format(
                Locale.ROOT,
                "Used %,d of %,d samples across %d modified FKKVS cell(s) (min %d samples/cell, threshold ±%.1f%%).",
                used, samples.size, modified, minSamplesPerCell, trimThresholdPercent
            )
        }
        warnings.addAll(skippedWarnings)

        val proposed = Map3d(baseFkkvs.xAxis.copyOf(), baseFkkvs.yAxis.copyOf(), outZ)
        return FkkvsAnalysisResult(
            tiAxisMs = tiAxis,
            rpmAxis = rpmAxis,
            baseFkkvs = baseFkkvs,
            proposedFkkvs = proposed,
            avgTrimPctGrid = avgTrimPct,
            sampleCounts = counts,
            totalSamples = samples.size,
            usedSamples = used,
            modifiedCells = modified,
            warnings = warnings
        )
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        val m = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[m] else 0.5 * (sorted[m - 1] + sorted[m])
    }

    private fun nearestIndex(axis: DoubleArray, query: Double): Int {
        var best = 0
        var bestDist = abs(axis[0] - query)
        for (i in 1 until axis.size) {
            val d = abs(axis[i] - query)
            if (d < bestDist) {
                bestDist = d
                best = i
            }
        }
        return best
    }
}
