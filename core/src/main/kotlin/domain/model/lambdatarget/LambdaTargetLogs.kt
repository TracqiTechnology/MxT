package domain.model.lambdatarget

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.contract.Med17LogFileContract.Header as Med17Header
import data.logger.detectCsvDelimiter
import data.logger.parseLogDouble
import data.model.EcuPlatform
import data.parser.me7log.Me7LogParser
import data.parser.med17log.Med17LogParser
import domain.model.boostrequest.Ds1Fuel
import domain.model.med17.rows.BlendCurve
import domain.model.med17.rows.BlendKind
import domain.model.med17.rows.Med17LogRow
import domain.model.med17.rows.Med17RowWeights
import org.apache.commons.csv.CSVFormat
import java.io.File

/** One full-throttle measured wideband lambda sample extracted from a car log. */
data class LambdaTargetLogDot(
    val rpm: Double,
    val lambda: Double,
    val mapSwitch: Int? = null,
    val gasolineWeight: Double = 1.0,
    val ethanolWeight: Double = 1.0,
    val mixedWithoutCurve: Boolean = false,
)

/**
 * Optional wideband log reader for the Lambda Target full-throttle chart.
 *
 * Logs are never required for Lambda Target; unreadable files or logs lacking wideband lambda
 * simply contribute no dots.
 */
object LambdaTargetLogs {
    private const val MIN_WOT_THROTTLE_PCT = 80.0
    private const val MIN_LAMBDA = 0.50
    private const val MAX_LAMBDA = 1.50
    private const val MAX_DOTS = 400

    fun readFullThrottleDots(
        platform: EcuPlatform,
        files: List<File>,
        me7Headers: Map<Me7LogFileContract.Header, String>,
        med17Headers: Map<Med17LogFileContract.Header, String>,
        fuelBlendCurve: BlendCurve? = null,
    ): List<LambdaTargetLogDot> {
        if (files.isEmpty()) return emptyList()
        return when (platform) {
            EcuPlatform.ME7 -> readMe7Dots(files, me7Headers)
            EcuPlatform.MED17 -> readMed17Dots(files, med17Headers, fuelBlendCurve)
            else -> emptyList()
        }
    }

    fun dotsForSelection(
        dots: List<LambdaTargetLogDot>,
        mode: LambdaTargetMode,
        selectedFuel: Ds1Fuel,
        selectedSwitch: Int,
    ): List<Pair<Double, Double>> {
        if (dots.isEmpty()) return emptyList()
        val filtered = when (mode) {
            LambdaTargetMode.ME7_LAMFA, LambdaTargetMode.MED17_STOCK -> dots
            LambdaTargetMode.MED17_DS1 -> dots.filter { dot ->
                val fuelOk = when (selectedFuel) {
                    Ds1Fuel.GASOLINE -> dot.gasolineWeight >= 0.5
                    Ds1Fuel.ETHANOL -> dot.ethanolWeight >= 0.5
                }
                onSwitch(dot, selectedSwitch) && fuelOk
            }
        }
        return downsample(filtered).map { it.rpm to it.lambda }
    }

    fun hasMixedRowsWithoutCurve(dots: List<LambdaTargetLogDot>, selectedSwitch: Int): Boolean =
        dots.any { it.mixedWithoutCurve && onSwitch(it, selectedSwitch) }

    private fun onSwitch(dot: LambdaTargetLogDot, selectedSwitch: Int): Boolean =
        dot.mapSwitch == null || dot.mapSwitch == selectedSwitch

    private fun readMe7Dots(
        files: List<File>,
        headers: Map<Me7LogFileContract.Header, String>,
    ): List<LambdaTargetLogDot> {
        val parser = Me7LogParser(headers)
        val dots = mutableListOf<LambdaTargetLogDot>()
        for (file in files) {
            val parsed = runCatching {
                parser.parseLogFile(Me7LogParser.LogType.OPEN_LOOP, file, requireLambdaControl = false)
            }.getOrNull() ?: continue
            val rpms = parsed[Me7LogFileContract.Header.RPM_COLUMN_HEADER].orEmpty()
            val tps = parsed[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
            val lambda = parsed[Me7LogFileContract.Header.WIDE_BAND_O2_HEADER].orEmpty()
            val count = minOf(rpms.size, tps.size, lambda.size)
            for (i in 0 until count) {
                val r = rpms[i]
                val w = tps[i]
                val lam = lambda[i]
                if (r.isFinite() && r > 0.0 &&
                    w.isFinite() && w >= MIN_WOT_THROTTLE_PCT &&
                    lam.isFinite() && lam in MIN_LAMBDA..MAX_LAMBDA
                ) {
                    dots.add(LambdaTargetLogDot(rpm = r, lambda = lam))
                }
            }
        }
        return dots
    }

    private fun readMed17Dots(
        files: List<File>,
        headers: Map<Med17LogFileContract.Header, String>,
        fuelBlendCurve: BlendCurve?,
    ): List<LambdaTargetLogDot> {
        val dots = mutableListOf<LambdaTargetLogDot>()
        for (file in files) {
            runCatching {
                readMed17DotsFromFile(file, headers, fuelBlendCurve, dots)
            }
        }
        return dots
    }

    private fun readMed17DotsFromFile(
        file: File,
        headers: Map<Med17LogFileContract.Header, String>,
        fuelBlendCurve: BlendCurve?,
        out: MutableList<LambdaTargetLogDot>,
    ) {
        fun colName(h: Med17Header): String = headers[h] ?: h.defaultHeader
        val delimiter = detectCsvDelimiter(file)
        val colIndices = mutableMapOf<Med17Header, Int>()
        val targetHeaders = listOf(
            Med17Header.RPM_COLUMN_HEADER,
            Med17Header.THROTTLE_PLATE_ANGLE_HEADER,
            Med17Header.WIDE_BAND_O2_HEADER,
            Med17Header.MAP_SWITCH_HEADER,
            Med17Header.ETHANOL_CONTENT_HEADER,
            Med17Header.FUEL_BLEND_HEADER,
            Med17Header.IGNITION_BLEND_HEADER,
            Med17Header.LOAD_BLEND_HEADER,
            Med17Header.INTAKE_CAM_FACTOR_HEADER,
            Med17Header.EXHAUST_CAM_FACTOR_HEADER,
            Med17Header.FLAP_FACTOR_HEADER,
            Med17Header.VALVE_LIFT_STATE_HEADER,
        )

        file.bufferedReader(Charsets.ISO_8859_1).use { reader ->
            val records = CSVFormat.RFC4180.withDelimiter(delimiter).parse(reader)
            var isFirstLine = true
            var headersFound = false
            val rpmCol = mutableListOf<Double>()
            val tpsCol = mutableListOf<Double>()
            val lamCol = mutableListOf<Double>()
            val rowChannels = linkedMapOf<Med17Header, MutableList<Double>>()

            for (record in records) {
                if (isFirstLine) {
                    isFirstLine = false
                    if (record.size() > 0) {
                        val first = record.get(0).removePrefix("\uFEFF").removePrefix("\u00EF\u00BB\u00BF")
                        if (first.contains("firmware") || first.contains("DS1") || first.contains("MED17")) {
                            continue
                        }
                    }
                }
                if (!headersFound) {
                    colIndices.clear()
                    for (i in 0 until record.size()) {
                        val raw = record.get(i).trim()
                            .removePrefix("\uFEFF")
                            .removePrefix("\u00EF\u00BB\u00BF")
                            .removeSurrounding("\"")
                            .trim()
                        val sig = Med17LogParser.extractSignalName(raw)
                        for (h in targetHeaders) {
                            val expected = colName(h)
                            if (expected == sig || expected == raw) {
                                colIndices[h] = i
                            }
                        }
                        if (Med17Header.FLAP_FACTOR_HEADER !in colIndices && sig == "flb") {
                            colIndices[Med17Header.FLAP_FACTOR_HEADER] = i
                        }
                    }
                    if (Med17Header.RPM_COLUMN_HEADER in colIndices &&
                        Med17Header.THROTTLE_PLATE_ANGLE_HEADER in colIndices &&
                        Med17Header.WIDE_BAND_O2_HEADER in colIndices
                    ) {
                        headersFound = true
                        for (h in targetHeaders) {
                            if (h in colIndices) rowChannels[h] = mutableListOf()
                        }
                    }
                    continue
                }

                fun readVal(h: Med17Header): Double? {
                    val idx = colIndices[h] ?: return null
                    if (idx >= record.size()) return null
                    return parseLogDouble(record.get(idx))
                }

                val r = readVal(Med17Header.RPM_COLUMN_HEADER) ?: continue
                val w = readVal(Med17Header.THROTTLE_PLATE_ANGLE_HEADER) ?: continue
                val lam = readVal(Med17Header.WIDE_BAND_O2_HEADER) ?: continue
                rpmCol.add(r)
                tpsCol.add(w)
                lamCol.add(lam)
                for ((h, list) in rowChannels) {
                    val v = when (h) {
                        Med17Header.RPM_COLUMN_HEADER -> r
                        Med17Header.THROTTLE_PLATE_ANGLE_HEADER -> w
                        Med17Header.WIDE_BAND_O2_HEADER -> lam
                        else -> readVal(h) ?: Double.NaN
                    }
                    list.add(v)
                }
            }

            if (rpmCol.isEmpty()) return
            val rows = Med17LogRow.rows(rowChannels)
            val count = minOf(rpmCol.size, tpsCol.size, lamCol.size, rows.size)
            for (i in 0 until count) {
                val r = rpmCol[i]
                val w = tpsCol[i]
                val lam = lamCol[i]
                if (r.isFinite() && r > 0.0 &&
                    w.isFinite() && w >= MIN_WOT_THROTTLE_PCT &&
                    lam.isFinite() && lam in MIN_LAMBDA..MAX_LAMBDA
                ) {
                    val row = rows[i]
                    val sw = Med17RowWeights.mapSwitch(row)
                    val weights = Med17RowWeights.fuelWeights(BlendKind.FUEL, row, fuelBlendCurve)
                    out.add(
                        LambdaTargetLogDot(
                            rpm = r,
                            lambda = lam,
                            mapSwitch = sw,
                            gasolineWeight = weights.gasoline,
                            ethanolWeight = weights.ethanol,
                            mixedWithoutCurve = weights.mixedWithoutCurve,
                        )
                    )
                }
            }
        }
    }

    private fun downsample(dots: List<LambdaTargetLogDot>): List<LambdaTargetLogDot> {
        if (dots.size <= MAX_DOTS) return dots
        val step = dots.size.toDouble() / MAX_DOTS
        return List(MAX_DOTS) { i -> dots[(i * step).toInt().coerceAtMost(dots.lastIndex)] }
    }
}
