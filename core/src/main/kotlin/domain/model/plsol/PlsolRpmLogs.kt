package domain.model.plsol

import data.contract.Me7LogFileContract
import data.logger.detectCsvDelimiter
import data.logger.parseLogDouble
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.load.EngineLoad
import domain.model.me7.Hack5120Mode
import domain.model.simulator.plant.EcuCalibrationSnapshot
import java.io.File
import java.util.Locale

/**
 * One full-throttle (`throttle > 90 %`) log sample indexed by engine speed for the Boost Request
 * (`Plsol`) RPM view.
 */
data class LoggedWotRpmPoint(
    val rpm: Double,
    val absoluteMapMbar: Double,
    val baroMbar: Double,
    val loadPct: Double,
    val mafGs: Double? = null,
) {
    val boostMbarOverAmbient: Double get() = absoluteMapMbar - baroMbar
    val boostPsiOverAmbient: Double get() = boostMbarOverAmbient * 0.0145038
    val airflowGs: Double? get() = mafGs?.takeIf { it.isFinite() && it >= 0.0 }
    val horsepower: Double? get() = airflowGs?.let { it / 0.75 }
}

/**
 * ECU boost/airflow/horsepower request curve projected across an `LDRXN` or `LDRXNZK` table's RPM
 * axis using [Plsol.pssol] and [EngineLoad.getAirflow].
 */
data class RpmBoostRequestCurve(
    val sourceName: String,
    val rpmAxis: List<Double>,
    val loadPct: List<Double>,
    val requestedAbsoluteMbar: List<Double>,
    val requestedBaroMbar: Double,
    val requestedAirflowGs: List<Double>,
    val requestedHorsepower: List<Double>,
) {
    fun boostOverAmbientMbar(): List<Pair<Double, Double>> =
        rpmAxis.indices.map { i -> rpmAxis[i] to (requestedAbsoluteMbar[i] - requestedBaroMbar) }

    fun boostOverAmbientPsi(): List<Pair<Double, Double>> =
        rpmAxis.indices.map { i -> rpmAxis[i] to ((requestedAbsoluteMbar[i] - requestedBaroMbar) * 0.0145038) }

    fun airflowPoints(): List<Pair<Double, Double>> =
        rpmAxis.indices.map { i -> rpmAxis[i] to requestedAirflowGs[i] }

    fun horsepowerPoints(): List<Pair<Double, Double>> =
        rpmAxis.indices.map { i -> rpmAxis[i] to requestedHorsepower[i] }
}

/**
 * Extracts `LDRXN` / `LDRXNZK` RPM boost-request curves from calibration tables and parses WOT
 * RPM-indexed samples from ME7/MED9 CSV logs without depending on UI or ECU-family branches.
 */
object PlsolRpmCalculator {

    private fun isCodewordOrAxis(def: TableDefinition): Boolean {
        val name = def.tableName.trim().lowercase(Locale.ROOT)
        val desc = def.tableDescription.trim().lowercase(Locale.ROOT)
        return name.contains("code word") || name.contains("codeword") || name.startsWith("cw") ||
            desc == "x axis" || desc == "y axis" ||
            name.startsWith("axis:") || name.endsWith(" axis") ||
            name.contains(" addr") || name.contains(" x nmot") || name.contains(" y nmot")
    }

    private fun isPressureAlias(def: TableDefinition): Boolean =
        def.tableDescription.contains("psi", ignoreCase = true) ||
            def.zAxis.unit.contains("psi", ignoreCase = true) ||
            def.zAxis.unit.equals("bar", ignoreCase = true) ||
            def.tableDescription.contains("(bar)", ignoreCase = true)

    private fun extract1dRpmAndLoad(map: Map3d): Pair<List<Double>, List<Double>>? {
        if (map.zAxis.isEmpty()) return null
        val rpms: List<Double>
        val loads: List<Double>
        when {
            map.zAxis.size == 1 && map.xAxis.size == map.zAxis[0].size && map.xAxis.size >= 2 -> {
                rpms = map.xAxis.toList()
                loads = map.zAxis[0].toList()
            }
            map.yAxis.size == map.zAxis.size && map.yAxis.size >= 2 && map.zAxis.all { it.size == 1 } -> {
                rpms = map.yAxis.toList()
                loads = map.zAxis.map { it[0] }
            }
            else -> return null
        }
        val validRpm = mutableListOf<Double>()
        val validLoad = mutableListOf<Double>()
        for (i in rpms.indices) {
            val r = rpms[i]
            val l = loads[i]
            if (r.isFinite() && r > 0.0 && l.isFinite() && l > 0.0) {
                validRpm += r
                validLoad += l
            }
        }
        if (validRpm.size < 2) return null
        return validRpm to validLoad
    }

    private fun pickBestLoadTable(candidates: List<Pair<TableDefinition, Map3d>>): Map3d? {
        if (candidates.isEmpty()) return null
        val nonPressure = candidates.filterNot { (d, _) -> isPressureAlias(d) }.ifEmpty { candidates }
        fun maxZ(m: Map3d): Double = m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0
        val pctUnit = nonPressure.filter { (d, _) -> d.zAxis.unit.contains("%") }
        return (if (pctUnit.isNotEmpty()) pctUnit else nonPressure).maxByOrNull { (_, m) -> maxZ(m) }?.second
    }

    private fun findLdrxn(tables: List<Pair<TableDefinition, Map3d>>): Map3d? {
        val candidates = tables.filter { (d, m) ->
            if (isCodewordOrAxis(d) || extract1dRpmAndLoad(m) == null) return@filter false
            val tn = d.tableName.trim()
            if (tn.contains("LDRXNZK", ignoreCase = true)) return@filter false
            tn.equals("LDRXN", ignoreCase = true) ||
                tn.startsWith("LDRXN ", ignoreCase = true) ||
                tn.startsWith("LDRXN(", ignoreCase = true) ||
                tn.startsWith("LDRXN_", ignoreCase = true) ||
                tn.startsWith("[LDRXN]", ignoreCase = true) ||
                tn.contains("(LDRXN)", ignoreCase = true) ||
                tn.contains("(LDXRN)", ignoreCase = true)
        }
        return pickBestLoadTable(candidates)
    }

    private fun findLdrxnzk(tables: List<Pair<TableDefinition, Map3d>>): Map3d? {
        val candidates = tables.filter { (d, m) ->
            if (isCodewordOrAxis(d) || extract1dRpmAndLoad(m) == null) return@filter false
            val tn = d.tableName.trim()
            tn.equals("LDRXNZK", ignoreCase = true) ||
                tn.startsWith("LDRXNZK ", ignoreCase = true) ||
                tn.startsWith("LDRXNZK(", ignoreCase = true) ||
                tn.startsWith("LDRXNZK_", ignoreCase = true) ||
                tn.startsWith("[LDRXNZK]", ignoreCase = true) ||
                tn.contains("(LDRXNZK)", ignoreCase = true)
        }
        return pickBestLoadTable(candidates)
    }

    private fun findKfurl(tables: List<Pair<TableDefinition, Map3d>>): Map3d? {
        val candidates = tables.filter { (d, m) ->
            if (isCodewordOrAxis(d) || m.zAxis.isEmpty()) return@filter false
            val tn = d.tableName.trim()
            val matches = tn.equals("KFURL", ignoreCase = true) ||
                tn.startsWith("KFURL ", ignoreCase = true) ||
                tn.startsWith("KFURL(", ignoreCase = true) ||
                tn.startsWith("KFURL_", ignoreCase = true)
            if (!matches) return@filter false
            val values = m.zAxis.flatMap { it.asList() }.filter { it.isFinite() && it > 0.0 }
            values.isNotEmpty() && values.average() in 0.05..0.25
        }
        if (candidates.isEmpty()) return null
        val nonScaled = candidates.filterNot { (d, _) ->
            d.tableDescription.contains("2x", ignoreCase = true) ||
                d.tableDescription.contains("1/2", ignoreCase = true)
        }
        return (nonScaled.ifEmpty { candidates }).first().second
    }

    /**
     * Extracts `LDRXN` (and `LDRXNZK` when present) boost-request curves over RPM from [tables].
     * When [useTableKfurl] is true and a valid `KFURL` map exists in [tables], `KFURL(rpm)` is
     * interpolated across RPM; otherwise [fallbackKfurl] is used at every breakpoint.
     */
    fun extractLdrxnCurves(
        tables: List<Pair<TableDefinition, Map3d>>,
        baroMbar: Double,
        iatCelsius: Double,
        fallbackKfurl: Double,
        displacementLiters: Double,
        useTableKfurl: Boolean = true,
    ): Map<String, RpmBoostRequestCurve> {
        if (!baroMbar.isFinite() || baroMbar <= 0.0 ||
            !iatCelsius.isFinite() || iatCelsius <= -273.0 ||
            !fallbackKfurl.isFinite() || fallbackKfurl <= 0.0 ||
            !displacementLiters.isFinite() || displacementLiters <= 0.0
        ) {
            return emptyMap()
        }
        val kfurlMap = if (useTableKfurl) findKfurl(tables) else null
        fun kfurlAt(rpm: Double): Double {
            if (kfurlMap == null) return fallbackKfurl
            val v = EcuCalibrationSnapshot.lookup1dByRpm(kfurlMap, rpm)
                ?: kfurlMap.zAxis.flatMap { it.asList() }.filter { it.isFinite() && it > 0.0 }.average()
            return v.takeIf { it.isFinite() && it in 0.04..0.30 } ?: fallbackKfurl
        }

        fun buildCurve(sourceName: String, map: Map3d): RpmBoostRequestCurve? {
            val (rpms, loads) = extract1dRpmAndLoad(map) ?: return null
            val absMbar = rpms.indices.map { i ->
                Plsol.pssol(baroMbar, baroMbar, iatCelsius, 96.0, kfurlAt(rpms[i]), loads[i])
            }
            val airflowGs = rpms.indices.map { i ->
                EngineLoad.getAirflow(loads[i] * 0.01, rpms[i], displacementLiters)
            }
            val hp = airflowGs.map { it / 0.75 }
            return RpmBoostRequestCurve(
                sourceName = sourceName,
                rpmAxis = rpms,
                loadPct = loads,
                requestedAbsoluteMbar = absMbar,
                requestedBaroMbar = baroMbar,
                requestedAirflowGs = airflowGs,
                requestedHorsepower = hp,
            )
        }

        val out = linkedMapOf<String, RpmBoostRequestCurve>()
        findLdrxn(tables)?.let { map -> buildCurve("LDRXN", map)?.let { out["LDRXN"] = it } }
        findLdrxnzk(tables)?.let { map -> buildCurve("LDRXNZK", map)?.let { out["LDRXNZK"] = it } }
        return out
    }

    /**
     * Reads full-throttle (`throttle > 90 %`) RPM-indexed points from existing ME7/MED9 CSV files.
     * Files that do not exist on disk (for example fake-backed unit tests) are skipped cleanly.
     */
    fun readWotRpmPoints(
        files: List<File>,
        headers: Map<Me7LogFileContract.Header, String> = Me7LogFileContract.DEFAULT_HEADERS,
        hack5120: (File) -> Boolean = { false },
    ): List<LoggedWotRpmPoint> {
        val result = mutableListOf<LoggedWotRpmPoint>()
        for (file in files) {
            if (!file.isFile) continue
            result += readSingleFile(file, headers, hack5120(file))
        }
        return result
    }

    private fun readSingleFile(
        file: File,
        headers: Map<Me7LogFileContract.Header, String>,
        fileHack5120: Boolean,
    ): List<LoggedWotRpmPoint> {
        val lines = runCatching { file.readLines(Charsets.ISO_8859_1) }.getOrNull() ?: return emptyList()
        if (lines.isEmpty()) return emptyList()

        val delimiter = runCatching { detectCsvDelimiter(file) }.getOrDefault(',')
        val rpmAliases = aliases(headers, Me7LogFileContract.Header.RPM_COLUMN_HEADER, "nmot", "nmot_w", "enginespeed", "engine rpm")
        val throttleAliases = aliases(headers, Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER, "wdkba", "throttleplateangle", "throttle plate angle")
        val mapAliases = aliases(headers, Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER, "pvdks_w", "boostpressureactual", "boost pressure actual")
        val baroAliases = aliases(headers, Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER, "pus_w", "atmosphericpressure", "baropressure", "barometric pressure")
        val loadAliases = aliases(headers, Me7LogFileContract.Header.ENGINE_LOAD_HEADER, "rl_w", "rl", "engineload", "engine load")
        val mafAliases = aliases(headers, Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER, "mshfm_w", "ml", "massairflow", "mass air flow")

        var headerLineIndex = -1
        var rpmIdx = -1
        var throttleIdx = -1
        var mapIdx = -1
        var baroIdx = -1
        var loadIdx = -1
        var mafIdx = -1

        for (i in lines.indices.take(60)) {
            val cols = splitRow(lines[i], delimiter)
            if (cols.size < 4) continue
            val r = findColumn(cols, rpmAliases)
            val t = findColumn(cols, throttleAliases)
            val m = findColumn(cols, mapAliases)
            val b = findColumn(cols, baroAliases)
            if (r >= 0 && t >= 0 && m >= 0 && b >= 0) {
                headerLineIndex = i
                rpmIdx = r
                throttleIdx = t
                mapIdx = m
                baroIdx = b
                loadIdx = findColumn(cols, loadAliases)
                mafIdx = findColumn(cols, mafAliases)
                break
            }
        }
        if (headerLineIndex < 0) return emptyList()

        val unitRow = lines.getOrNull(headerLineIndex + 1)?.let { splitRow(it, delimiter) }.orEmpty()
        val mafIsKgPerHour = mafIdx >= 0 && unitRow.getOrNull(mafIdx)?.contains("kg/h", ignoreCase = true) == true

        val rawRows = mutableListOf<RawWotRow>()
        val baroSamples = mutableListOf<Double>()
        for (i in (headerLineIndex + 1) until lines.size) {
            val line = lines[i].trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val cols = splitRow(line, delimiter)
            val maxNeeded = maxOf(rpmIdx, throttleIdx, mapIdx, baroIdx)
            if (cols.size <= maxNeeded) continue

            val rpm = parseLogDouble(cols[rpmIdx]) ?: continue
            val throttle = parseLogDouble(cols[throttleIdx]) ?: continue
            val mapMbar = parseLogDouble(cols[mapIdx]) ?: continue
            val baroMbar = parseLogDouble(cols[baroIdx]) ?: continue
            if (!rpm.isFinite() || !throttle.isFinite() || !mapMbar.isFinite() || !baroMbar.isFinite()) continue
            if (baroMbar > 0.0) baroSamples += baroMbar
            if (throttle <= 90.0 || rpm <= 0.0 || mapMbar <= 0.0 || baroMbar <= 0.0) continue

            val load = if (loadIdx in cols.indices) parseLogDouble(cols[loadIdx])?.takeIf { it.isFinite() } ?: 0.0 else 0.0
            val mafRaw = if (mafIdx in cols.indices) parseLogDouble(cols[mafIdx])?.takeIf { it.isFinite() && it >= 0.0 } else null
            val mafGs = mafRaw?.let { if (mafIsKgPerHour) it / 3.6 else it }
            rawRows += RawWotRow(rpm, mapMbar, baroMbar, load, mafGs)
        }

        if (rawRows.isEmpty()) return emptyList()
        val scale = if (fileHack5120 || Hack5120Mode.detectHintFromBaro(baroSamples) != null) 2.0 else 1.0
        return rawRows.map { r ->
            LoggedWotRpmPoint(
                rpm = r.rpm,
                absoluteMapMbar = r.mapMbar * scale,
                baroMbar = r.baroMbar * scale,
                loadPct = r.loadPct,
                mafGs = r.mafGs,
            )
        }
    }

    private data class RawWotRow(
        val rpm: Double,
        val mapMbar: Double,
        val baroMbar: Double,
        val loadPct: Double,
        val mafGs: Double?,
    )

    private fun aliases(
        headers: Map<Me7LogFileContract.Header, String>,
        key: Me7LogFileContract.Header,
        vararg defaults: String,
    ): Set<String> = buildSet {
        headers[key]?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let(::add)
        add(key.defaultHeader.trim().lowercase(Locale.ROOT))
        defaults.forEach { add(it.trim().lowercase(Locale.ROOT)) }
    }

    private fun splitRow(line: String, delimiter: Char): List<String> =
        line.split(delimiter).map { it.trim().trim('"').trim() }

    private fun findColumn(cols: List<String>, candidates: Set<String>): Int {
        for (i in cols.indices) {
            if (cols[i].lowercase(Locale.ROOT) in candidates) return i
        }
        return -1
    }
}
