package domain.model.logplotter

import data.logger.configuredLogTimeName
import data.logger.detectCsvDelimiter
import data.logger.indexOfLogNamesRow
import data.logger.parseLogDouble
import data.logger.readLogLines
import data.logs.LogDetector
import data.logs.LogKind
import data.parser.med17log.Med17LogParser
import java.io.File
import java.util.Locale
import kotlin.math.abs

/**
 * Loads any automotive CSV datalog (ME7Logger, Dyno Spectrum DS1, MxT Logger, Zeitronix, or
 * generic CSV) into a [LogTable] retaining every numeric channel plus canonical signal mappings
 * and derived engineering channels (relative boost, AFR, knock max, airflow HP, IDC, etc.).
 */
object UniversalLogLoader {

    fun load(
        file: File,
        id: String = file.absolutePath,
        label: String = file.name,
        revision: Int? = null,
        hack5120: Boolean = false,
        timeName: String? = null,
    ): LogTable {
        val lines = file.readLogLines()
        val kind = runCatching { LogDetector.inspect(file, timeName).kind }.getOrDefault(LogKind.UNKNOWN)
        val delimiter = detectCsvDelimiter(lines, timeName)
        val namesIdx = lines.indexOfLogNamesRow(timeName)
        if (namesIdx < 0 || namesIdx >= lines.size) {
            return LogTable(id, label, revision, file, kind, DoubleArray(0), emptyList(), emptyMap(), emptyList())
        }

        val rawNames = splitLine(lines[namesIdx], delimiter).map { cleanField(it) }
        if (rawNames.size < 2) {
            return LogTable(id, label, revision, file, kind, DoubleArray(0), emptyList(), emptyMap(), emptyList())
        }

        // Detect optional units & aliases rows immediately following the names row
        var cursor = namesIdx + 1
        while (cursor < lines.size && isSkippable(lines[cursor])) cursor++

        var unitsRow: List<String> = emptyList()
        var aliasesRow: List<String> = emptyList()

        if (cursor < lines.size && !looksLikeDataRow(lines[cursor], delimiter)) {
            unitsRow = splitLine(lines[cursor], delimiter).map { cleanField(it) }
            cursor++
            while (cursor < lines.size && isSkippable(lines[cursor])) cursor++
            if (cursor < lines.size && !looksLikeDataRow(lines[cursor], delimiter)) {
                aliasesRow = splitLine(lines[cursor], delimiter).map { cleanField(it) }
                cursor++
            }
        }

        // Parse data rows
        val colCount = rawNames.size
        val colLists = Array(colCount) { ArrayList<Double>(1024) }

        for (i in cursor until lines.size) {
            val line = lines[i]
            if (isSkippable(line)) continue
            val fields = splitLine(line, delimiter)
            if (fields.size < 2) continue
            // Require at least 2 numeric values in row (skips stray text banners / repeated headers)
            var numericCount = 0
            val parsed = DoubleArray(colCount) { Double.NaN }
            val limit = minOf(fields.size, colCount)
            for (c in 0 until limit) {
                val v = parseLogDouble(fields[c], delimiter)
                if (v != null) {
                    parsed[c] = v
                    numericCount++
                }
            }
            if (numericCount < 2) continue
            for (c in 0 until colCount) colLists[c].add(parsed[c])
        }

        val rowCount = colLists.firstOrNull()?.size ?: 0
        if (rowCount == 0) {
            return LogTable(id, label, revision, file, kind, DoubleArray(0), emptyList(), emptyMap(), emptyList())
        }

        // Build unique channel IDs & raw LogChannels
        val usedIds = HashSet<String>()
        val rawChannels = mutableListOf<LogChannel>()
        for (c in 0 until colCount) {
            val baseName = rawNames[c].ifBlank { "col_$c" }
            var chId = baseName
            var suffix = 2
            while (!usedIds.add(chId)) {
                chId = "${baseName}_$suffix"
                suffix++
            }
            val arr = DoubleArray(rowCount) { r -> colLists[c][r] }
            // Keep column if at least one finite value exists
            if (arr.any { it.isFinite() }) {
                val rawUnit = sanitizeUnit(unitsRow.getOrElse(c) { "" })
                rawChannels += LogChannel(
                    id = chId,
                    name = baseName,
                    unit = rawUnit,
                    alias = aliasesRow.getOrElse(c) { "" },
                    isDerived = false,
                    values = arr,
                )
            }
        }

        // Resolve time axis (normalize ms -> sec if time steps look like milliseconds, or synthesize 10Hz)
        val configuredTime = configuredLogTimeName(timeName)?.let { name ->
            rawChannels.firstOrNull { it.name.equals(name, ignoreCase = true) }
        }
        val timeChannel = configuredTime ?: rawChannels.firstOrNull { ch ->
            val n = normalizeName(ch.name)
            n == "timestamp" || n == "time" || n.startsWith("time(") || n == "t" || n == "zeit"
        } ?: rawChannels.firstOrNull()
        val timeSec = resolveTimeSeconds(timeChannel, rowCount)

        return assemble(id, label, revision, file, kind, timeSec, rawChannels, hack5120)
    }

    /**
     * A table from channels already read: finds what each canonical signal is called here, fills in the units those leave
     * out and adds the derived channels. [hack5120] is for pressures a BIN in 5120-hack mode logged halved.
     */
    fun assemble(
        id: String,
        label: String,
        revision: Int?,
        sourceFile: File?,
        kind: LogKind,
        timeSec: DoubleArray,
        rawChannels: List<LogChannel>,
        hack5120: Boolean = false,
    ): LogTable {
        // Resolve canonical signals across ME7, MED17 DS1, MxT, and Zeitronix
        val canonicalMap = detectCanonicalSignals(rawChannels)
        val knockIds = detectKnockChannels(rawChannels)

        // Fill in missing/abbreviated engineering units on canonical percentage/degree channels
        // (e.g. ME7Logger .ecu files commonly omit '%' on ldtvm/rl_w and write 'DK'/'PED')
        val pctCanonicalIds = setOfNotNull(
            canonicalMap[CanonicalSignal.WGDC_PCT],
            canonicalMap[CanonicalSignal.ACT_LOAD_PCT],
            canonicalMap[CanonicalSignal.REQ_LOAD_PCT],
            canonicalMap[CanonicalSignal.THROTTLE_PCT],
            canonicalMap[CanonicalSignal.PEDAL_PCT],
            canonicalMap[CanonicalSignal.ETHANOL_PCT],
        )
        val normalizedRawChannels = rawChannels.map { ch ->
            if (ch.id in pctCanonicalIds && ch.unit.isBlank()) ch.copy(unit = "%")
            else if (ch.unit.equals("DK", ignoreCase = true)) ch.copy(unit = "% DK")
            else if (ch.unit.equals("PED", ignoreCase = true)) ch.copy(unit = "% PED")
            else ch
        }

        // Append derived channels
        val derived = buildDerivedChannels(normalizedRawChannels, canonicalMap, knockIds, timeSec, hack5120)

        return LogTable(
            id = id,
            label = label,
            revision = revision,
            sourceFile = sourceFile,
            kind = kind,
            timeSec = timeSec,
            channels = normalizedRawChannels + derived,
            canonicalMap = canonicalMap,
            knockChannelIds = knockIds,
        )
    }

    private fun sanitizeUnit(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return trimmed.replace('\uFFFD', '°')
    }

    private fun resolveTimeSeconds(timeChannel: LogChannel?, rowCount: Int): DoubleArray {
        if (timeChannel == null) return DoubleArray(rowCount) { it * 0.1 }
        val vals = timeChannel.values
        val unitLower = timeChannel.unit.lowercase(Locale.ROOT)
        val nameLower = timeChannel.name.lowercase(Locale.ROOT)
        val isMs = unitLower == "ms" || nameLower.contains("(ms)") || looksLikeIntegerMilliseconds(vals)
        val scale = if (isMs) 0.001 else 1.0
        val out = DoubleArray(rowCount)
        var lastValid = 0.0
        for (i in 0 until rowCount) {
            val v = vals[i]
            if (v.isFinite()) {
                lastValid = v * scale
                out[i] = lastValid
            } else {
                lastValid += 0.05
                out[i] = lastValid
            }
        }
        return out
    }

    /**
     * Detects DS1 / logger exports whose time column is labelled `Time(s)` while actually storing
     * integer milliseconds (e.g. `3453, 3463, 3472` = 100 Hz in ms). Requires at least 10 positive
     * deltas, >=95% integer finite values, and a median step in 5..200 ms (5..200 Hz).
     */
    private fun looksLikeIntegerMilliseconds(vals: DoubleArray): Boolean {
        val posDeltas = ArrayList<Double>(minOf(vals.size, 512))
        var finiteCount = 0
        var integerCount = 0
        var prev = Double.NaN
        for (v in vals) {
            if (!v.isFinite()) continue
            finiteCount++
            if (abs(v - kotlin.math.round(v)) < 1e-6) integerCount++
            if (prev.isFinite()) {
                val d = v - prev
                if (d > 0.0) posDeltas.add(d)
            }
            prev = v
        }
        if (finiteCount < 10 || posDeltas.size < 10) return false
        if (integerCount < finiteCount * 0.95) return false
        posDeltas.sort()
        val medianDt = posDeltas[posDeltas.size / 2]
        return medianDt in 5.0..200.0
    }

    private fun detectCanonicalSignals(channels: List<LogChannel>): Map<CanonicalSignal, String> {
        val map = LinkedHashMap<CanonicalSignal, String>()

        fun find(vararg candidates: String): LogChannel? {
            for (cand in candidates) {
                val candLower = cand.lowercase(Locale.ROOT)
                val exact = channels.firstOrNull { ch ->
                    val raw = ch.name.trim().lowercase(Locale.ROOT)
                    val extracted = Med17LogParser.extractSignalName(ch.name).trim().lowercase(Locale.ROOT)
                    raw == candLower || extracted == candLower
                }
                if (exact != null) return exact
            }
            return null
        }

        fun findContains(vararg keywords: String): LogChannel? {
            for (kw in keywords) {
                val lower = kw.lowercase(Locale.ROOT)
                val hit = channels.firstOrNull { ch ->
                    ch.name.lowercase(Locale.ROOT).contains(lower) ||
                        ch.alias.lowercase(Locale.ROOT).contains(lower)
                }
                if (hit != null) return hit
            }
            return null
        }

        fun put(sig: CanonicalSignal, ch: LogChannel?) {
            if (ch != null) map[sig] = ch.id
        }

        put(CanonicalSignal.RPM, find("nmot_w", "nmot", "rpm", "engine speed") ?: findContains("rpm"))
        put(CanonicalSignal.THROTTLE_PCT, find("wdkba_w", "wdkba", "tps", "throttle", "throttle plate angle", "dk_w") ?: findContains("throttle"))
        put(CanonicalSignal.PEDAL_PCT, find("wped_w", "wped", "accped", "accelerator pedal"))
        put(CanonicalSignal.ACT_MAP_MBAR, find("pvdks_w", "pvdg1_w", "psrg_w", "ps_w", "pvdk_w", "pvdkds_w", "map", "boost") ?: findContains("boost"))
        put(CanonicalSignal.REQ_MAP_MBAR, find("plsol_w", "plsol", "plsolr_w", "psol_w", "pvdks_sol_w"))
        put(CanonicalSignal.BARO_MBAR, find("pus_w", "pu_w", "baro", "ambient pressure"))
        put(CanonicalSignal.AMBIENT_TEMP_C, find("tumg_w", "tumg", "t_umg", "envt_t", "env_t", "ambient", "ambient temp", "oat"))
        put(CanonicalSignal.WGDC_PCT, find("tvldste_w", "ldtvm_w", "ldtvm", "wgdc", "wastegate duty"))
        put(CanonicalSignal.ACT_LOAD_PCT, find("rl_w", "rl", "rl_w_act", "load"))
        put(CanonicalSignal.REQ_LOAD_PCT, find("rlsol_w", "rlsol", "rlmax_w", "rlmx_w"))
        put(CanonicalSignal.TIMING_DEG, find("zwout", "zwist", "zwist_w", "zw_out", "ignition timing", "timing"))
        put(CanonicalSignal.ACT_LAMBDA, find("lamsoni_w", "lamsoni", "lambda", "afr", "wideband afr", "wb_afr"))
        put(CanonicalSignal.REQ_LAMBDA, find("lamsbg_w", "lamsbg", "lamfa_w", "req_lambda", "target afr"))
        put(CanonicalSignal.STFT_FACTOR, find("fr_w", "frm_w", "stft", "short term fuel trim"))
        put(CanonicalSignal.LTFT_FACTOR, find("fra_w", "longft1_w", "ltft", "long term fuel trim"))
        put(CanonicalSignal.MAF_GS, find("mshfm_w", "mshfm", "maf", "mass air flow"))
        put(CanonicalSignal.MAF_V, find("uhfm_w", "uhfm", "maf_v"))
        put(CanonicalSignal.IAT_C, find("tanslin", "tans", "iat", "intake air temp"))
        put(CanonicalSignal.COOLANT_C, find("tmotlin", "tmot", "ect", "coolant"))
        put(CanonicalSignal.EGT_C, find("tabgm_w", "tabgm", "egt", "egt1"))
        put(
            CanonicalSignal.SPEED_KMH,
            find("vfil_w", "vfzg_w", "vehv_v", "v_fzg", "vehv_vwhlfrtl", "vehv_vwhlfrtr", "vehv_vwhlrrl", "vehv_vwhlrrr", "speed", "vss")
        )
        put(CanonicalSignal.GEAR, find("gangi", "gang", "gear", "tra_numgear"))
        put(CanonicalSignal.INJ_PULSE_MS, find("ti_b1", "ti_b2", "te_w", "inj_ms"))
        put(CanonicalSignal.RAIL_PRESSURE, find("railp_pflt", "pr_w", "rail_p", "fuel pressure"))
        put(CanonicalSignal.ETHANOL_PCT, find("ethanol", "eth_pct", "e_content"))
        put(CanonicalSignal.ECU_TORQUE_NM, find("coets_trqinrleadco", "mifa_w", "migs_w", "torque"))

        return map
    }

    private fun detectKnockChannels(channels: List<LogChannel>): List<String> =
        channels.filter { ch ->
            val raw = ch.name.trim().lowercase(Locale.ROOT)
            val ext = Med17LogParser.extractSignalName(ch.name).trim().lowercase(Locale.ROOT)
            raw.startsWith("dwkrz_") || ext.startsWith("dwkrz_") ||
                raw == "wkrv" || ext == "wkrv" ||
                raw.startsWith("wkrv_") || ext.startsWith("wkrv_") ||
                raw.startsWith("wkrdya_") || ext.startsWith("wkrdya_") ||
                raw.startsWith("kr_") || ext.startsWith("kr_")
        }.map { it.id }

    private fun buildDerivedChannels(
        rawChannels: List<LogChannel>,
        canonicalMap: Map<CanonicalSignal, String>,
        knockIds: List<String>,
        timeSec: DoubleArray,
        hack5120: Boolean,
    ): List<LogChannel> {
        val byId = rawChannels.associateBy { it.id }
        val n = timeSec.size
        val derived = mutableListOf<LogChannel>()

        val rpmCh = canonicalMap[CanonicalSignal.RPM]?.let { byId[it] }
        val actMapCh = canonicalMap[CanonicalSignal.ACT_MAP_MBAR]?.let { byId[it] }
        val reqMapCh = canonicalMap[CanonicalSignal.REQ_MAP_MBAR]?.let { byId[it] }
        val baroCh = canonicalMap[CanonicalSignal.BARO_MBAR]?.let { byId[it] }
        val ambientCh = canonicalMap[CanonicalSignal.AMBIENT_TEMP_C]?.let { byId[it] }
        val actLamCh = canonicalMap[CanonicalSignal.ACT_LAMBDA]?.let { byId[it] }
        val reqLamCh = canonicalMap[CanonicalSignal.REQ_LAMBDA]?.let { byId[it] }
        val mafCh = canonicalMap[CanonicalSignal.MAF_GS]?.let { byId[it] }
        val iatCh = canonicalMap[CanonicalSignal.IAT_C]?.let { byId[it] }
        val speedCh = canonicalMap[CanonicalSignal.SPEED_KMH]?.let { byId[it] }
        val injCh = canonicalMap[CanonicalSignal.INJ_PULSE_MS]?.let { byId[it] }

        // Detect whether ACT_MAP is already relative psi (e.g. Zeitronix Boost) vs absolute mbar
        val actMapFinite = actMapCh?.values?.filter { it.isFinite() }.orEmpty()
        val maxActMap = actMapFinite.maxOrNull() ?: 0.0
        val mapLooksLikeRelPsi = actMapCh != null && (
            actMapCh.unit.contains("psi", ignoreCase = true) ||
                maxActMap in 1.0..85.0
            )
        // Determine whether this log's pressures are raw halved 5120-hack ECU units (~400..550 mbar baro)
        // vs already scaled to physical mbar by a 5120 .ecu definition (~800..1050 mbar baro).
        // Mirrors PlantLogSamples.kt so .ecu-scaled 5120 logs are NEVER double-multiplied!
        val finiteBaros = baroCh?.values?.filter { it.isFinite() && it > 0.0 }?.sorted().orEmpty()
        val medianBaro = if (finiteBaros.isNotEmpty()) finiteBaros[finiteBaros.size / 2] else Double.NaN
        val logIsHalved5120 = when {
            mapLooksLikeRelPsi -> false
            medianBaro.isFinite() -> medianBaro in 300.0..580.0
            hack5120 -> maxActMap <= 2560.0
            else -> false
        }
        val mapScale = if (logIsHalved5120) 2.0 else 1.0

        fun baroAt(i: Int): Double {
            val raw = baroCh?.values?.getOrNull(i)
            if (raw == null || !raw.isFinite()) return 1013.25
            val scaled = if (raw in 300.0..580.0) raw * 2.0 else raw
            return if (scaled in 650.0..1150.0) scaled else 1013.25
        }

        // Relative Boost (mbar & psi)
        if (actMapCh != null) {
            val relMbar = DoubleArray(n) { i ->
                val v = actMapCh.values[i]
                if (!v.isFinite()) Double.NaN
                else if (mapLooksLikeRelPsi) v / VehicleDynoProfile.MBAR_TO_PSI
                else (v * mapScale) - baroAt(i)
            }
            val relPsi = DoubleArray(n) { i ->
                if (relMbar[i].isFinite()) relMbar[i] * VehicleDynoProfile.MBAR_TO_PSI else Double.NaN
            }
            derived += LogChannel(DerivedChannelIds.REL_BOOST_PSI, "Boost (Act)", "psi", "Relative actual boost", true, relPsi)
            derived += LogChannel(DerivedChannelIds.REL_BOOST_MBAR, "Boost (Act)", "mbar", "Relative actual boost", true, relMbar)

            if (reqMapCh != null) {
                val reqRelMbar = DoubleArray(n) { i ->
                    val v = reqMapCh.values[i]
                    if (!v.isFinite()) Double.NaN else (v * mapScale) - baroAt(i)
                }
                val reqRelPsi = DoubleArray(n) { i ->
                    if (reqRelMbar[i].isFinite()) reqRelMbar[i] * VehicleDynoProfile.MBAR_TO_PSI else Double.NaN
                }
                val errMbar = DoubleArray(n) { i ->
                    if (reqRelMbar[i].isFinite() && relMbar[i].isFinite()) reqRelMbar[i] - relMbar[i] else Double.NaN
                }
                val errPsi = DoubleArray(n) { i ->
                    if (errMbar[i].isFinite()) errMbar[i] * VehicleDynoProfile.MBAR_TO_PSI else Double.NaN
                }
                derived += LogChannel(DerivedChannelIds.REQ_BOOST_PSI, "Boost (Req)", "psi", "Relative requested boost", true, reqRelPsi)
                derived += LogChannel(DerivedChannelIds.REQ_BOOST_MBAR, "Boost (Req)", "mbar", "Relative requested boost", true, reqRelMbar)
                derived += LogChannel(DerivedChannelIds.BOOST_ERROR_MBAR, "Boost Error", "mbar", "Req − Act boost", true, errMbar)
                derived += LogChannel(DerivedChannelIds.BOOST_ERROR_PSI, "Boost Error", "psi", "Req − Act boost", true, errPsi)
            }
        }

        // Max Knock Retard across all logged cylinders (positive magnitude in °KW)
        if (knockIds.isNotEmpty()) {
            val knockCols = knockIds.mapNotNull { byId[it]?.values }
            val maxKnock = DoubleArray(n) { i ->
                var m = 0.0
                var any = false
                for (col in knockCols) {
                    val v = col[i]
                    if (v.isFinite()) {
                        any = true
                        val mag = abs(v)
                        if (mag > m) m = mag
                    }
                }
                if (any) m else Double.NaN
            }
            derived += LogChannel(DerivedChannelIds.MAX_KNOCK_DEG, "Max Knock Retard", "°KW", "Peak retard across cylinders", true, maxKnock)
        }

        // AFR Actual / Requested (handles both lambda ~0.6..2.0 and AFR ~8..22 transparently)
        fun toAfr(ch: LogChannel): DoubleArray {
            val finite = ch.values.filter { it.isFinite() && it > 0.1 }
            val median = if (finite.isNotEmpty()) finite.sorted()[finite.size / 2] else 1.0
            val alreadyAfr = median > 4.0 || ch.unit.contains("afr", ignoreCase = true)
            return DoubleArray(n) { i ->
                val v = ch.values[i]
                if (!v.isFinite()) Double.NaN else if (alreadyAfr) v else v * 14.7
            }
        }
        if (actLamCh != null) {
            val afrAct = toAfr(actLamCh)
            derived += LogChannel(DerivedChannelIds.AFR_ACTUAL, "AFR (Act)", "AFR", "Actual air/fuel ratio (gas scale)", true, afrAct)
            if (reqLamCh != null) {
                val afrReq = toAfr(reqLamCh)
                val lamErr = DoubleArray(n) { i ->
                    if (afrAct[i].isFinite() && afrReq[i].isFinite()) (afrAct[i] - afrReq[i]) / 14.7 else Double.NaN
                }
                derived += LogChannel(DerivedChannelIds.AFR_REQUESTED, "AFR (Req)", "AFR", "Requested air/fuel ratio", true, afrReq)
                derived += LogChannel(DerivedChannelIds.LAMBDA_ERROR, "Lambda Error", "λ", "Act − Req lambda", true, lamErr)
            }
        } else if (reqLamCh != null) {
            derived += LogChannel(DerivedChannelIds.AFR_REQUESTED, "AFR (Req)", "AFR", "Requested air/fuel ratio", true, toAfr(reqLamCh))
        }

        // Airflow-estimated Crank HP from MAF (g/s × 1.25 ≈ crank HP at ~0.52 lb/hp·hr)
        if (mafCh != null) {
            val unitLower = mafCh.unit.lowercase(Locale.ROOT)
            val isKgH = unitLower.contains("kg/h")
            val hpArr = DoubleArray(n) { i ->
                val v = mafCh.values[i]
                if (!v.isFinite()) Double.NaN
                else {
                    val gs = if (isKgH) v / 3.6 else v
                    (gs * 1.25).coerceAtLeast(0.0)
                }
            }
            derived += LogChannel(DerivedChannelIds.AIRFLOW_HP, "Airflow HP (MAF)", "HP", "Crank HP estimate from MAF (g/s × 1.25)", true, hpArr)
        }

        // Injector Duty Cycle (%) = (pulse_ms * RPM) / 1200 for 4-stroke sequential injection
        if (injCh != null && rpmCh != null) {
            val idc = DoubleArray(n) { i ->
                val ti = injCh.values[i]
                val rpm = rpmCh.values[i]
                if (ti.isFinite() && rpm.isFinite() && rpm > 100.0) ((ti * rpm) / 1200.0).coerceIn(0.0, 150.0) else Double.NaN
            }
            derived += LogChannel(DerivedChannelIds.IDC_PCT, "Injector Duty", "%", "4-stroke sequential IDC%", true, idc)
        }

        // Ambient air temperature (°C) when dedicated ambient sensor is logged
        if (ambientCh != null) {
            val isF = ambientCh.unit.contains("f", ignoreCase = true)
            val ambC = DoubleArray(n) { i ->
                val v = ambientCh.values[i]
                if (!v.isFinite()) Double.NaN else if (isF) (v - 32.0) * 5.0 / 9.0 else v
            }
            derived += LogChannel(DerivedChannelIds.AMBIENT_C, "Ambient Temp", "°C", "Logged ambient air temperature", true, ambC)
        }

        // IAT in °C and °F
        if (iatCh != null) {
            val isF = iatCh.unit.contains("f", ignoreCase = true)
            val iatC = DoubleArray(n) { i ->
                val v = iatCh.values[i]
                if (!v.isFinite()) Double.NaN else if (isF) (v - 32.0) * 5.0 / 9.0 else v
            }
            val iatF = DoubleArray(n) { i ->
                if (iatC[i].isFinite()) iatC[i] * 9.0 / 5.0 + 32.0 else Double.NaN
            }
            derived += LogChannel(DerivedChannelIds.IAT_C, "IAT", "°C", "Intake air temperature", true, iatC)
            derived += LogChannel(DerivedChannelIds.IAT_F, "IAT", "°F", "Intake air temperature", true, iatF)
        }

        // Speed in km/h & mph (when logged)
        if (speedCh != null) {
            val isMph = speedCh.unit.contains("mph", ignoreCase = true)
            val kmh = DoubleArray(n) { i ->
                val v = speedCh.values[i]
                if (!v.isFinite()) Double.NaN else if (isMph) v * VehicleDynoProfile.MPH_TO_KMH else v
            }
            val mph = DoubleArray(n) { i ->
                if (kmh[i].isFinite()) kmh[i] * VehicleDynoProfile.KMH_TO_MPH else Double.NaN
            }
            derived += LogChannel(DerivedChannelIds.SPEED_KMH, "Speed (VSS)", "km/h", "Logged vehicle speed", true, kmh)
            derived += LogChannel(DerivedChannelIds.SPEED_MPH, "Speed (VSS)", "mph", "Logged vehicle speed", true, mph)
        }

        // Instantaneous RPM acceleration d(RPM)/dt
        if (rpmCh != null && n >= 3) {
            val accel = DoubleArray(n) { Double.NaN }
            for (i in 1 until n - 1) {
                val dt = timeSec[i + 1] - timeSec[i - 1]
                val r0 = rpmCh.values[i - 1]
                val r1 = rpmCh.values[i + 1]
                if (dt > 1e-3 && dt < 2.0 && r0.isFinite() && r1.isFinite()) {
                    accel[i] = (r1 - r0) / dt
                }
            }
            accel[0] = accel[1]
            accel[n - 1] = accel[n - 2]
            derived += LogChannel(DerivedChannelIds.ACCEL_RPM_S, "dRPM/dt", "RPM/s", "Engine acceleration rate", true, accel)
        }

        return derived
    }

    private fun isSkippable(rawLine: String): Boolean {
        val s = rawLine.removePrefix("\uFEFF").removePrefix("\u00EF\u00BB\u00BF").trim()
        return s.isEmpty() || s.startsWith(";") || s.startsWith("#")
    }

    private fun looksLikeDataRow(line: String, delimiter: Char): Boolean {
        val fields = splitLine(line, delimiter)
        if (fields.size < 2) return false
        var numeric = 0
        for (f in fields.take(8)) {
            if (parseLogDouble(f, delimiter) != null) numeric++
        }
        return numeric >= 2
    }

    private fun cleanField(raw: String): String =
        raw.removePrefix("\uFEFF").removePrefix("\u00EF\u00BB\u00BF").trim().removeSurrounding("\"").trim()

    private fun normalizeName(raw: String): String =
        raw.trim().lowercase(Locale.ROOT).replace(" ", "")

    private fun splitLine(line: String, delimiter: Char): List<String> {
        val out = ArrayList<String>(32)
        val sb = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' && !inQuotes -> inQuotes = true
                c == '"' && inQuotes && i + 1 < line.length && line[i + 1] == '"' -> {
                    sb.append('"')
                    i++
                }
                c == '"' && inQuotes -> inQuotes = false
                c == delimiter && !inQuotes -> {
                    out.add(sb.toString())
                    sb.clear()
                }
                else -> sb.append(c)
            }
            i++
        }
        out.add(sb.toString())
        return out
    }
}
