package domain.model.simulator.plant

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.logger.LoggedFlagColumn
import data.logger.detectCsvDelimiter
import data.logger.parseLogDouble
import data.logs.LogDetector
import data.logs.LogKind
import data.model.EcuPlatform
import data.parser.me7log.Me7LogParser
import org.apache.commons.csv.CSVFormat
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

/**
 * A single time-aligned log sample in platform-neutral engineering units, extracted from
 * ME7Logger CSV, MED17 Dyno Spectrum (DS1) CSV, or synthetic simulation output.
 */
data class EngineLogSample(
    val timeSec: Double,
    val rpm: Double,
    val throttlePct: Double,
    val baroMbar: Double = 1013.0,
    val iatC: Double = 25.0,
    val coolantC: Double = 90.0,
    /** False where [coolantC] stands in for a coolant temperature the log does not have. */
    val coolantLogged: Boolean = false,
    val requestedLoadPct: Double = Double.NaN,
    val actualLoadPct: Double = Double.NaN,
    val requestedMapMbar: Double = Double.NaN,
    val actualMapMbar: Double = Double.NaN,
    val wgdcPct: Double = Double.NaN,
    val stftFactor: Double = Double.NaN,       // fr_w (1.0 = 0% trim)
    val ltftFactor: Double = Double.NaN,       // fra_w / longft1_w (1.0 = 0% trim)
    val closedLoopActive: Boolean? = null,     // B_lr == 1
    val targetLambda: Double = Double.NaN,     // lamsbg_w
    val actualLambda: Double = Double.NaN,     // lamsoni_w or wideband AFR / 14.7
    val mafVoltage: Double = Double.NaN,       // uhfm_w (ME7)
    val mafFlowGs: Double = Double.NaN,        // mshfm_w (ME7, g/s)
    val timingDeg: Double = Double.NaN,        // zwout / zwist (°BTDC)
    val maxKnockRetardDeg: Double = 0.0,       // positive magnitude in °KW (e.g. 3.0 means -3° pulled)
    val meanKnockRetardDeg: Double = 0.0,      // the same over all cylinders: what timingDeg is short of the maps
    val gear: Int = 0,                         // gangi
    val speedKmh: Double = Double.NaN,         // vfil_w
    val torqueNm: Double = Double.NaN,         // CoETS_trqInrLeadCo (MED17) or mifa_w
    val sourceFile: String = "",
    // Extended physical channels for high-fidelity ME7 / MED17 simulation
    val fupsrls: Double = Double.NaN,          // MED17 live VE factor (%/hPa)
    val pbrintsMbar: Double = Double.NaN,      // MED17 residual-gas partial pressure (hPa)
    val pfiShareFrac: Double = Double.NaN,     // MED17 InjSys_facPrtnPfiTar (0..1)
    val batteryVolts: Double = Double.NaN,     // ME7 wub / MED17 ubsq (V)
    val egtC: Double = Double.NaN,             // ME7 tabgm_w (°C)
    val mapSwitch: Int = -1,                   // DS1 mapswitch index
    val ethanolPct: Double = Double.NaN,       // DS1 ethanol content (%)
    val pedalPct: Double = Double.NaN,         // ME7 wped_w (%)
    val injectionTimeMs: Double = Double.NaN,  // ME7 ti_b1 (ms)
    val knockLogged: Boolean = true,           // false: the log has no retard, and maxKnockRetardDeg is 0 for want of one
    val iatLogged: Boolean = true,             // false: the log has no intake temperature, and iatC is the usual one
    val camFactor: Double = Double.NaN,        // ME7 fnwue: 0 = intake cam at rest (KFZW), 1 = switched (KFZW2)
    val manifoldMbar: Double = Double.NaN,     // ME7 ps_w, after the throttle; actualMapMbar is the pressure before it
    val fuelBlendPct: Double = Double.NaN,     // DS1 blendfuel (%)
    val ignitionBlendPct: Double = Double.NaN, // DS1 blendignition (%)
    val loadBlendPct: Double = Double.NaN,     // DS1 blendload (%)
    val intakeCamFactor: Double = Double.NaN,  // MED17 fwnwe: 0 = reference position, 1 = desired
    val exhaustCamFactor: Double = Double.NaN, // MED17 fwnwa: 0 = reference position, 1 = desired
    val flapFactor: Double = Double.NaN,       // MED17 flb_w: 0 = charge-motion flap open, 1 = closed
    val valveLiftState: Int = -1,              // MED17 Ign_bVlvLExNxtIAs as logged: set = first lift, 0 = second
    val camAngleDeg: Double = Double.NaN,      // ME7 wnwsrm_w / wnwi_w (°KW), what KFURL and KFPRG are read at
    val knockFallback: Boolean? = null,        // ME7 B_kfzk: LDRXNZK and KFTARXZK are in force; null where not logged
    /** What the log itself says, for scoring; the fields above merge channels and fill gaps for the fits. */
    val observed: RawObservations = RawObservations()
) {
    val relativeBoostMbar: Double
        get() = if (actualMapMbar.isFinite() && baroMbar.isFinite()) actualMapMbar - baroMbar else Double.NaN

    /**
     * Full pedal at pull speeds. Without a logged pedal the throttle plate stands in for it, but the ECU closes the plate
     * under a floored pedal when boost runs past the request, and those rows are the ones that show the overboost.
     */
    val isWot: Boolean
        get() = rpm.isFinite() && rpm >= 1800.0 && if (pedalPct.isFinite()) pedalPct >= 90.0 else throttleOpen

    /** The throttle plate is out of the way, so the pressure before it is the pressure the engine breathes. */
    val throttleOpen: Boolean
        get() = throttlePct.isFinite() && throttlePct >= 75.0
}

/**
 * A log's own readings under their own names, pressures in hPa absolute with the 5120 scale applied once. NaN where the
 * log has no fresh value: nothing here is merged from another channel or filled in.
 */
data class RawObservations(
    /** Before the throttle: ME7 pvdks_w, MED17 pvdg1_w. */
    val prePressureMbar: Double = Double.NaN,
    /** After the throttle: ME7 ps_w, MED17 psrg_w. */
    val manifoldMbar: Double = Double.NaN,
    /** ME7 plsol_w, MED17 pvds_w. */
    val boostRequestMbar: Double = Double.NaN,
    /** pssol_w. */
    val manifoldRequestMbar: Double = Double.NaN,
    /** rlsol_w. */
    val requestedLoadPct: Double = Double.NaN,
    /** rlmx_w: the most the ECU allows, which is not what the driver asks for. */
    val limitLoadPct: Double = Double.NaN,
    val platePct: Double = Double.NaN,
    val portPulseMs: Double = Double.NaN,
    val directPulseMs: Double = Double.NaN,
    /** mshfm_w in g/s. */
    val airflowGs: Double = Double.NaN
)

/** A continuous WOT pull segmented from an [EngineLogSample] stream. */
data class LoggedWotPull(
    val samples: List<EngineLogSample>,
    val gear: Int,
    val startRpm: Double,
    val peakRpm: Double,
    val durationSec: Double,
    val sourceFile: String
)

/** A reading tries explicitly renamed columns, then its existing aliases in their original order. */
internal class PlantLogColumns private constructor(private val overrides: Map<String, Name>) {
    private data class Name(val spelling: String, val key: String)

    private val hasOverrides = overrides.isNotEmpty()

    fun configuredKey(default: String): String? = overrides[default]?.key

    fun orderedNames(vararg defaults: String): List<String> =
        defaults.mapNotNull { overrides[it]?.spelling }.distinct() + defaults

    fun firstColumnIndex(columns: Map<String, Int>, vararg defaults: String): Int? {
        if (hasOverrides) {
            for (key in defaults) {
                val renamed = configuredKey(key) ?: continue
                columns[renamed]?.let { return it }
            }
        }
        for (key in defaults) columns[key]?.let { return it }
        return null
    }

    inline fun firstFiniteValue(defaults: Array<out String>, valueAt: (String) -> Double): Double {
        if (hasOverrides) {
            for (key in defaults) {
                val renamed = configuredKey(key) ?: continue
                val value = valueAt(renamed)
                if (value.isFinite()) return value
            }
        }
        for (key in defaults) {
            val value = valueAt(key)
            if (value.isFinite()) return value
        }
        return Double.NaN
    }

    companion object {
        fun forMe7(headers: Map<Me7LogFileContract.Header, String>) =
            fromConfiguredNames(headers.mapKeys { it.key.defaultHeader })

        fun forMed17(headers: Map<Med17LogFileContract.Header, String>) =
            fromConfiguredNames(headers.mapKeys { it.key.defaultHeader })

        private fun fromConfiguredNames(headers: Map<String, String>): PlantLogColumns {
            val overrides = buildMap {
                for ((default, configured) in headers) {
                    val name = configured.trim()
                    if (name.isNotEmpty() && !name.equals(default, ignoreCase = true)) {
                        put(default.lowercase(Locale.ROOT), Name(name, name.lowercase(Locale.ROOT)))
                    }
                }
            }
            return PlantLogColumns(overrides)
        }
    }
}

/**
 * Platform-neutral log loader for system identification and backtesting.
 *
 * Reads ME7Logger CSVs (including per-cylinder `dwkrz_1..6`, `zwout`, `vfil_w`, `gangi`,
 * `uhfm_w`, `mshfm_w`) and MED17 Dyno Spectrum CSVs (including `wkrv..wkrv_5`, `zwist`,
 * `CoETS_trqInrLeadCo`, `psrg_w`/`pvdg1_w`, `tvldste_w`/`ldtvm_w`, `fr_w`/`frm_w`, `longft1_w`)
 * in a single pass with zero dependency on UI state or global parser singletons.
 */
object PlantLogLoader {
    /** The map switch, fuel and mix columns, under each name the DS1 reader takes them by. */
    private val DS1_ROW_CHANNEL_KEYS = arrayOf(
        "mapswitch", "ethanolpercent", "eth", "ethanol", "injsys_rateth", "blendfuel", "blendignition",
        "blendload", "fwnwe", "fwnwa", "flb_w", "flb", "ign_bvlvlexnxtias"
    )

    /**
     * Load all compatible log files for [platform] into a flat list of [EngineLogSample]s.
     * Unreadable or unrelated files are skipped cleanly.
     *
     * An ME7 log has no lambda of its own at full throttle: it takes the one of [widebands] recorded with it.
     * [headers] are the car's column names from Setup → Log Headers.
     */
    fun loadFiles(
        files: List<File>,
        platform: EcuPlatform,
        hack5120Fallback: Boolean = false,
        widebands: List<WidebandLog> = emptyList(),
        headers: LogHeaderConfig
    ): List<EngineLogSample> {
        val all = mutableListOf<EngineLogSample>()
        val me7Columns = PlantLogColumns.forMe7(headers.me7)
        val ds1Columns = PlantLogColumns.forMed17(headers.med17)
        for (file in files) {
            if (!file.isFile) continue
            val kind = LogDetector.inspect(file).kind
            val useDs1StyleParser = LogKind.DS1_CSV in ecu.registry.EcuModules.forPlatform(platform).logs.acceptedLogKinds
            if (kind == LogKind.WIDEBAND_CSV) {
                continue
            } else if (kind == LogKind.DS1_CSV || useDs1StyleParser) {
                all += parseDs1Csv(file, ds1Columns)
            } else {
                all += WidebandPairing.withLambda(parseMe7Csv(file, hack5120Fallback, me7Columns), Me7LogParser.startClock(file), widebands)
            }
        }
        return all
    }

    /**
     * Segments continuous WOT acceleration pulls from [samples].
     * Each pull requires at least [minSamples] contiguous WOT points spanning >= [minRpmSpan] RPM
     * with positive net acceleration.
     */
    fun segmentWotPulls(
        samples: List<EngineLogSample>,
        minSamples: Int = 12,
        minRpmSpan: Double = 1200.0
    ): List<LoggedWotPull> {
        val pulls = mutableListOf<LoggedWotPull>()
        val byFile = samples.groupBy { it.sourceFile }
        for ((file, fileSamples) in byFile) {
            var current = mutableListOf<EngineLogSample>()
            fun flush() {
                if (current.size >= minSamples) {
                    val startRpm = current.first().rpm
                    val peakIdx = current.indices.maxByOrNull { current[it].rpm } ?: (current.size - 1)
                    val trimmed = current.subList(0, peakIdx + 1)
                    val peakRpm = trimmed.last().rpm
                    val dur = trimmed.last().timeSec - trimmed.first().timeSec
                    if (trimmed.size >= minSamples && peakRpm - startRpm >= minRpmSpan && dur > 0.3) {
                        val gearCounts = trimmed.map { it.gear }.filter { it in 1..7 }.groupingBy { it }.eachCount()
                        val dominantGear = gearCounts.maxByOrNull { it.value }?.key ?: 0
                        pulls += LoggedWotPull(
                            samples = trimmed.toList(),
                            gear = dominantGear,
                            startRpm = startRpm,
                            peakRpm = peakRpm,
                            durationSec = dur,
                            sourceFile = file
                        )
                    }
                }
                current = mutableListOf()
            }

            var prevTime = Double.NaN
            var peakRpmSoFar = 0.0
            for (s in fileSamples) {
                val dt = if (prevTime.isFinite()) s.timeSec - prevTime else 0.0
                val timeGap = prevTime.isFinite() && (dt < -0.05 || dt > 1.0)
                if (timeGap) {
                    flush()
                    peakRpmSoFar = 0.0
                }

                if (s.isWot) {
                    // Break cleanly on gear upshifts (including fast DSG shifts spanning several 10ms ticks)
                    if (current.isNotEmpty() && s.rpm < peakRpmSoFar - 450.0) {
                        flush()
                        peakRpmSoFar = 0.0
                    }
                    current += s
                    if (s.rpm > peakRpmSoFar) peakRpmSoFar = s.rpm
                } else {
                    flush()
                    peakRpmSoFar = 0.0
                }
                prevTime = s.timeSec
            }
            flush()
        }
        return pulls.sortedByDescending { it.peakRpm - it.startRpm }
    }

    // ── ME7Logger CSV ────────────────────────────────────────────────────

    private fun parseMe7Csv(file: File, hack5120Fallback: Boolean, columns: PlantLogColumns): List<EngineLogSample> {
        val result = mutableListOf<EngineLogSample>()
        val closedLoopFlag = LoggedFlagColumn()
        val knockFallbackFlag = LoggedFlagColumn()
        try {
            val delimiter = detectCsvDelimiter(file)
            file.bufferedReader(Charsets.ISO_8859_1).use { reader ->
                val parser = CSVFormat.RFC4180.withDelimiter(delimiter).parse(reader)
                var colMap: Map<String, Int>? = null
                var knockCols: List<Int> = emptyList()
                var unitsParsed = false
                var mshfmIsKgH = false
                var dataStarted = false

                for (rec in parser) {
                    if (colMap == null) {
                        val first = rec.getOrNull(0)?.trim()?.removePrefix("\uFEFF")?.removePrefix("\u00EF\u00BB\u00BF")?.removeSurrounding("\"")?.trim() ?: ""
                        if (first.equals("TimeStamp", ignoreCase = true) || first.equals("TIME", ignoreCase = true)) {
                            val map = mutableMapOf<String, Int>()
                            val kr = mutableListOf<Int>()
                            for (i in 0 until rec.size()) {
                                val raw = rec.get(i).trim().removePrefix("\uFEFF").removeSurrounding("\"").trim()
                                if (raw.isNotEmpty()) {
                                    map.putIfAbsent(raw.lowercase(Locale.ROOT), i)
                                    if (raw.startsWith("dwkrz", ignoreCase = true) ||
                                        raw.startsWith("wkrdya", ignoreCase = true)
                                    ) {
                                        kr += i
                                    }
                                }
                            }
                            colMap = map
                            knockCols = kr
                        }
                        continue
                    }

                    if (rec.size() == 0 || (0 until rec.size()).all { rec.get(it).isBlank() }) continue
                    val cm = colMap
                    val timeIdx = columns.firstColumnIndex(cm, "timestamp", "time") ?: 0
                    val time = rec.doubleAt(timeIdx, delimiter)
                    if (!time.isFinite()) {
                        val timeToken = rec.getOrNull(timeIdx)?.trim()?.removeSurrounding("\"")?.trim().orEmpty()
                        val hasCoreNumeric = rec.firstDouble(cm, delimiter, columns, "nmot", "nmot_w").isFinite() ||
                            rec.firstDouble(cm, delimiter, columns, "wdkba", "wped_w").isFinite()
                        if (!dataStarted && timeToken.isNotEmpty() && !hasCoreNumeric) {
                            // ME7Logger units row sits right below headers (e.g. "sec.ms", "kg/h", "g/s")
                            if (!unitsParsed) {
                                val mshfmIdx = columns.firstColumnIndex(cm, "mshfm_w")
                                if (mshfmIdx != null) {
                                    val unit = rec.getOrNull(mshfmIdx)?.trim()?.lowercase(Locale.ROOT).orEmpty()
                                    if (unit.contains("kg/h") || unit.contains("kg/hr")) {
                                        mshfmIsKgH = true
                                    }
                                }
                                unitsParsed = true
                            }
                            continue
                        }
                        dataStarted = true
                        closedLoopFlag.sample(rec.firstDouble(cm, delimiter, columns, "b_lr"))
                        knockFallbackFlag.sample(rec.firstDouble(cm, delimiter, columns, "b_kfzk"))
                        continue
                    }
                    dataStarted = true
                    // Skip units and aliases above, but still take flags from ticks that lack RPM or timestamp.
                    val blr = rec.firstDouble(cm, delimiter, columns, "b_lr")
                    val kfzk = rec.firstDouble(cm, delimiter, columns, "b_kfzk")
                    closedLoopFlag.sample(blr)
                    knockFallbackFlag.sample(kfzk)
                    val rpmIdx = columns.firstColumnIndex(cm, "nmot", "nmot_w") ?: continue
                    val rpm = rec.doubleAt(rpmIdx, delimiter)
                    if (!rpm.isFinite()) continue

                    val tps = rec.firstDouble(cm, delimiter, columns, "wdkba", "wped_w")
                    val rawBaro = rec.firstDouble(cm, delimiter, columns, "pus_w", "pu_w")
                    // 5120-hack logs recorded with a non-5120 .ecu report halved pressures (pus_w ≈ 400..550 hPa).
                    // If pus_w is absent on a 5120 car, fall back to hack5120Fallback when pvdks/pssol look halved.
                    val rawPssol = rec.firstDouble(cm, delimiter, columns, "pssol_w", "plsol_w", "plsol")
                    val rawPvdks = rec.firstDouble(cm, delimiter, columns, "pvdks_w", "pvdk_w", "ps_w")
                    val isHalved5120 = when {
                        rawBaro.isFinite() -> rawBaro in 350.0..560.0
                        hack5120Fallback -> {
                            val probe = if (rawPvdks.isFinite()) rawPvdks else rawPssol
                            probe.isFinite() && probe in 100.0..1800.0
                        }
                        else -> false
                    }
                    val pScale = if (isHalved5120) 2.0 else 1.0
                    val baro = when {
                        rawBaro.isFinite() && isHalved5120 -> rawBaro * 2.0
                        rawBaro.isFinite() && rawBaro > 560.0 -> rawBaro
                        else -> 1013.0
                    }
                    val tans = rec.firstDouble(cm, delimiter, columns, "tans", "tanslin")
                    val iat = if (tans.isFinite()) tans else 25.0
                    val clt = rec.firstDouble(cm, delimiter, columns, "tmot", "tmotlin").let { if (it.isFinite()) it else 90.0 }
                    val rlsol = rec.firstDouble(cm, delimiter, columns, "rlsol_w", "rlmx_w")
                    val rl = rec.firstDouble(cm, delimiter, columns, "rl_w", "rl")
                    val pssol = if (rawPssol.isFinite()) rawPssol * pScale else rawPssol
                    val pvdks = if (rawPvdks.isFinite()) rawPvdks * pScale else rawPvdks
                    val wgdc = rec.firstDouble(cm, delimiter, columns, "ldtvm", "ldtvm_w")
                    val stft = rec.firstDouble(cm, delimiter, columns, "fr_w", "frm_w")
                    val ltft = rec.firstDouble(cm, delimiter, columns, "fra_w")
                    val targetLam = rec.firstDouble(cm, delimiter, columns, "lamsbg_w")
                    val actualLam = rec.firstDouble(cm, delimiter, columns, "lamsoni_w")
                    val mafV = rec.firstDouble(cm, delimiter, columns, "uhfm_w")
                    val mafRaw = rec.firstDouble(cm, delimiter, columns, "mshfm_w")
                    val mafGs = if (mafRaw.isFinite() && mshfmIsKgH) mafRaw / 3.6 else mafRaw
                    val timing = rec.firstDouble(cm, delimiter, columns, "zwout", "zwist")
                    val gear = rec.firstDouble(cm, delimiter, columns, "gangi").let { if (it.isFinite()) it.toInt() else 0 }
                    val speed = rec.firstDouble(cm, delimiter, columns, "vfil_w", "vfzg_w")
                    val vBat = rec.firstDouble(cm, delimiter, columns, "wub", "ub", "ubsq", "ubatt")
                    val egt = rec.firstDouble(cm, delimiter, columns, "tabgm_w", "tabg_w")
                    val retards = knockCols.map { abs(rec.doubleAt(it, delimiter)) }.filter { it.isFinite() }
                    val maxKr = retards.maxOrNull()

                    result += EngineLogSample(
                        timeSec = time,
                        rpm = rpm,
                        knockLogged = maxKr != null,
                        iatLogged = tans.isFinite(),
                        pedalPct = rec.firstDouble(cm, delimiter, columns, "wped_w", "wped"),
                        injectionTimeMs = rec.firstDouble(cm, delimiter, columns, "ti_b1", "ti_b1_w"),
                        throttlePct = tps,
                        baroMbar = baro,
                        iatC = iat,
                        coolantC = clt,
                        coolantLogged = rec.firstDouble(cm, delimiter, columns, "tmot", "tmotlin").isFinite(),
                        requestedLoadPct = rlsol,
                        actualLoadPct = rl,
                        requestedMapMbar = pssol,
                        actualMapMbar = pvdks,
                        wgdcPct = wgdc,
                        stftFactor = stft,
                        ltftFactor = ltft,
                        closedLoopActive = if (blr.isFinite()) blr != 0.0 else null,
                        targetLambda = targetLam,
                        actualLambda = actualLam,
                        mafVoltage = mafV,
                        mafFlowGs = mafGs,
                        timingDeg = timing,
                        maxKnockRetardDeg = maxKr ?: 0.0,
                        meanKnockRetardDeg = if (retards.isEmpty()) 0.0 else retards.average(),
                        gear = gear,
                        speedKmh = speed,
                        sourceFile = file.name,
                        batteryVolts = vBat,
                        egtC = egt,
                        camFactor = rec.firstDouble(cm, delimiter, columns, "fnwue", "fnwue_w"),
                        camAngleDeg = rec.firstDouble(cm, delimiter, columns, "wnwsrm_w", "wnwi_w"),
                        knockFallback = kfzk.takeIf { it.isFinite() }?.let { it != 0.0 },
                        manifoldMbar = if (columns.firstColumnIndex(cm, "pvdks_w") != null) rec.firstDouble(cm, delimiter, columns, "ps_w") * pScale else Double.NaN,
                        observed = RawObservations(
                            prePressureMbar = rec.firstDouble(cm, delimiter, columns, "pvdks_w", "pvdk_w") * pScale,
                            manifoldMbar = rec.firstDouble(cm, delimiter, columns, "ps_w") * pScale,
                            boostRequestMbar = rec.firstDouble(cm, delimiter, columns, "plsol_w", "plsol") * pScale,
                            manifoldRequestMbar = rec.firstDouble(cm, delimiter, columns, "pssol_w") * pScale,
                            requestedLoadPct = rec.firstDouble(cm, delimiter, columns, "rlsol_w"),
                            limitLoadPct = rec.firstDouble(cm, delimiter, columns, "rlmx_w"),
                            platePct = rec.firstDouble(cm, delimiter, columns, "wdkba"),
                            portPulseMs = rec.firstDouble(cm, delimiter, columns, "ti_b1", "ti_b1_w"),
                            airflowGs = mafGs
                        )
                    )
                }
            }
        } catch (_: Exception) {
            // Skip corrupt/unreadable logs safely
        }
        if (closedLoopFlag.isWholeByte || knockFallbackFlag.isWholeByte) {
            for ((index, sample) in result.withIndex()) {
                result[index] = sample.copy(
                    closedLoopActive = sample.closedLoopActive.takeUnless { closedLoopFlag.isWholeByte },
                    knockFallback = sample.knockFallback.takeUnless { knockFallbackFlag.isWholeByte },
                )
            }
        }
        return result
    }

    // ── MED17 DS1 CSV ────────────────────────────────────────────────────

    private fun parseDs1Csv(file: File, columns: PlantLogColumns): List<EngineLogSample> {
        val result = mutableListOf<EngineLogSample>()
        val liftFlag = LoggedFlagColumn()
        val closedLoopFlag = LoggedFlagColumn()
        val continuousLoopFlag = LoggedFlagColumn()
        val blrHeld = mutableListOf<Boolean?>()
        val blrsHeld = mutableListOf<Boolean?>()
        try {
            val delimiter = detectCsvDelimiter(file)
            val timeScale = detectDs1TimeScale(file, delimiter, columns)
            file.bufferedReader(Charsets.ISO_8859_1).use { reader ->
                val parser = CSVFormat.RFC4180.withDelimiter(delimiter).parse(reader)
                var colMap: Map<String, Int>? = null
                var colCount = 0
                var knockCols: List<Int> = emptyList()
                // Dyno Spectrum (DS1) logs are asynchronously sampled across 10 ms ticks (not every
                // channel is populated on every row). Sample-and-hold each channel within its freshness window.
                var lastVal = DoubleArray(0)
                var lastTime = DoubleArray(0)
                // For a row channel, a cell that is not a finite number ends the hold; a blank one does not.
                var rowChannelCols: Set<Int> = emptySet()
                /** What turns mshfm_w into g/s; NaN where its header names no unit. */
                var airflowToGs = Double.NaN
                var dataStarted = false

                for (rec in parser) {
                    if (colMap == null) {
                        val first = rec.getOrNull(0)?.trim()?.removePrefix("\uFEFF")?.removePrefix("\u00EF\u00BB\u00BF")?.removeSurrounding("\"")?.trim() ?: ""
                        if (first.startsWith("DS1 firmware", ignoreCase = true) || first.startsWith(";") || first.isBlank()) continue
                        val map = mutableMapOf<String, Int>()
                        val kr = mutableListOf<Int>()
                        for (i in 0 until rec.size()) {
                            val raw = rec.get(i).trim().removePrefix("\uFEFF").removePrefix("\u00EF\u00BB\u00BF").removeSurrounding("\"").trim()
                            if (raw.isEmpty()) continue
                            // DS1 headers look like: "Eng spd(nmot_w)(1/min)" or "Time(s)";
                            // MxT Logger MED17 exports use bare signal names like "nmot_w", "wkrv_1", "wkrmav".
                            val rawLower = raw.lowercase(Locale.ROOT)
                            map.putIfAbsent(rawLower, i)
                            val parens = extractDs1SignalName(raw)
                            if (parens != null) {
                                map.putIfAbsent(parens.lowercase(Locale.ROOT), i)
                            }
                            val signalName = parens ?: raw
                            if (signalName.startsWith("wkrv", ignoreCase = true) ||
                                signalName.equals("wkrmav", ignoreCase = true) ||
                                signalName.startsWith("dwkrz", ignoreCase = true) ||
                                signalName.startsWith("wkrdya", ignoreCase = true) ||
                                signalName.startsWith("igctl_agknkcor", ignoreCase = true)
                            ) {
                                kr += i
                            }
                            if (raw.startsWith("Time(", ignoreCase = true) ||
                                raw.equals("Time", ignoreCase = true) ||
                                raw.equals("TimeStamp", ignoreCase = true)
                            ) {
                                map.putIfAbsent("time", i)
                            }
                        }
                        if (columns.firstColumnIndex(map, "nmot_w", "nmot") != null) {
                            val airflowHeader = columns.firstColumnIndex(map, "mshfm_w")?.let { rec.get(it).lowercase(Locale.ROOT) }.orEmpty()
                            airflowToGs = when {
                                "kg/h" in airflowHeader -> 1.0 / 3.6
                                "g/s" in airflowHeader -> 1.0
                                else -> Double.NaN
                            }
                            colMap = map
                            colCount = rec.size()
                            knockCols = kr
                            lastVal = DoubleArray(colCount) { Double.NaN }
                            lastTime = DoubleArray(colCount) { Double.NEGATIVE_INFINITY }
                            rowChannelCols = columns.orderedNames(*DS1_ROW_CHANNEL_KEYS).mapNotNull { map[it.lowercase(Locale.ROOT)] }.toSet()
                        }
                        continue
                    }

                    if (rec.size() == 0 || (0 until rec.size()).all { rec.get(it).isBlank() }) continue
                    val cm = colMap
                    val rawTime = rec.firstDouble(cm, delimiter, columns, "time", "time(s)", "timestamp")
                    if (!rawTime.isFinite()) {
                        val timeIdx = columns.firstColumnIndex(cm, "time", "time(s)", "timestamp")
                        val timeToken = timeIdx?.let { rec.getOrNull(it) }?.trim()?.removeSurrounding("\"")?.trim().orEmpty()
                        val hasCoreNumeric = rec.firstDouble(cm, delimiter, columns, "nmot_w", "nmot").isFinite() ||
                            rec.firstDouble(cm, delimiter, columns, "wdkba", "wped_w").isFinite() ||
                            rec.firstDouble(cm, delimiter, columns, "rl_w", "rl").isFinite()
                        if (!dataStarted && timeToken.isNotEmpty() && !hasCoreNumeric) {
                            continue
                        }
                        dataStarted = true
                        liftFlag.sample(rec.firstDouble(cm, delimiter, columns, "ign_bvlvlexnxtias"))
                        closedLoopFlag.sample(rec.firstDouble(cm, delimiter, columns, "b_lr"))
                        continuousLoopFlag.sample(rec.firstDouble(cm, delimiter, columns, "b_lrs"))
                        continue
                    }
                    dataStarted = true
                    liftFlag.sample(rec.firstDouble(cm, delimiter, columns, "ign_bvlvlexnxtias"))
                    closedLoopFlag.sample(rec.firstDouble(cm, delimiter, columns, "b_lr"))
                    continuousLoopFlag.sample(rec.firstDouble(cm, delimiter, columns, "b_lrs"))
                    val time = rawTime * timeScale

                    // Update sample-and-hold buffer for every populated cell in this tick
                    val limit = minOf(rec.size(), colCount)
                    for (i in 0 until limit) {
                        val v = rec.doubleAt(i, delimiter)
                        if (v.isFinite()) {
                            lastVal[i] = v
                            lastTime[i] = time
                        } else if (i in rowChannelCols && !rec.get(i).isBlankCell()) {
                            lastVal[i] = Double.NaN
                        }
                    }

                    fun held(maxAgeSec: Double, vararg keys: String): Double = columns.firstFiniteValue(keys) { key ->
                        val idx = cm[key]
                        if (idx != null && (time - lastTime[idx]) in -0.05..maxAgeSec) lastVal[idx] else Double.NaN
                    }

                    val rpm = held(0.35, "nmot_w", "nmot")
                    if (!rpm.isFinite()) continue

                    val tps = held(0.50, "wdkba", "wped_w")
                    val baro = held(60.0, "pu_w", "pus_w").let { if (it.isFinite() && it > 500.0) it else 1013.0 }
                    val tans = held(30.0, "tans", "tanslin")
                    val iat = if (tans.isFinite()) tans else 25.0
                    val clt = held(30.0, "tmot", "tmotlin").let { if (it.isFinite()) it else 90.0 }
                    val rlsol = held(0.50, "rlsol_w", "rlmds_w")
                    val rl = held(0.50, "rl_w", "rl")
                    val pssol = held(0.50, "pvds_w", "pssol_w", "plsol_w", "plsol")
                    val pvdks = held(0.50, "pvdg1_w", "psrg_w", "pvdks_w")
                    val wgdc = held(0.50, "ldtvm_w", "tvldste_w", "ldtvm")
                    // The MxT Logger's OBD trims are in percent; they stand in where no factor is logged.
                    val stft = held(0.75, "frm_w", "fr_w", "fr_w_b1")
                        .let { if (it.isFinite()) it else 1.0 + held(0.75, "stft_pct") / 100.0 }
                    val ltft = held(30.0, "longft1_w", "fra_w")
                        .let { if (it.isFinite()) it else 1.0 + held(30.0, "ltft_pct") / 100.0 }
                    val blr = held(1.0, "b_lr").takeIf { it.isFinite() }?.let { it != 0.0 }
                    val blrs = held(1.0, "b_lrs").takeIf { it.isFinite() }?.let { it != 0.0 }
                    blrHeld += blr
                    blrsHeld += blrs
                    val targetLam = held(0.75, "lamsbg_w")
                    val actualLam = held(0.75, "lamsoni_w")
                    val timing = held(0.50, "zwist", "zwcalcar", "zwout")
                    val gear = held(5.0, "gangi").let { if (it.isFinite()) it.toInt() else 0 }
                    val speed = held(1.0, "vfzg_w", "vfil_w")
                    val torque = held(0.50, "coets_trqinrleadco")
                    val fupsrls = held(2.0, "fupsrls_w")
                    val pbrints = held(2.0, "pbrints_w")
                    val pfiShare = held(1.0, "injsys_facprtnpfitar", "injsys_facprtnpfispunlimmodnew")
                    val vBat = held(10.0, "ubsq", "ub", "wub", "ubatt")
                    val mapSwitch = held(30.0, "mapswitch").let { if (it.isFinite()) Math.round(it).toInt() else -1 }
                    val ethPct = held(30.0, "ethanolpercent", "eth", "ethanol", "injsys_rateth")
                    val retards = knockCols.mapNotNull { idx ->
                        if (idx < colCount && lastVal[idx].isFinite() && (time - lastTime[idx]) in -0.05..0.50) {
                            abs(lastVal[idx])
                        } else null
                    }

                    result += EngineLogSample(
                        timeSec = time,
                        rpm = rpm,
                        throttlePct = tps,
                        baroMbar = baro,
                        iatC = iat,
                        coolantC = clt,
                        coolantLogged = held(30.0, "tmot", "tmotlin").isFinite(),
                        requestedLoadPct = rlsol,
                        actualLoadPct = rl,
                        requestedMapMbar = pssol,
                        actualMapMbar = pvdks,
                        wgdcPct = wgdc,
                        stftFactor = stft,
                        ltftFactor = ltft,
                        closedLoopActive = blr ?: blrs,
                        targetLambda = targetLam,
                        actualLambda = actualLam,
                        timingDeg = timing,
                        maxKnockRetardDeg = retards.maxOrNull() ?: 0.0,
                        meanKnockRetardDeg = if (retards.isEmpty()) 0.0 else retards.average(),
                        knockLogged = retards.isNotEmpty(),
                        iatLogged = tans.isFinite(),
                        gear = gear,
                        speedKmh = speed,
                        torqueNm = torque,
                        sourceFile = file.name,
                        fupsrls = fupsrls,
                        pbrintsMbar = pbrints,
                        pfiShareFrac = pfiShare,
                        batteryVolts = vBat,
                        mapSwitch = mapSwitch,
                        ethanolPct = ethPct,
                        fuelBlendPct = held(30.0, "blendfuel"),
                        ignitionBlendPct = held(30.0, "blendignition"),
                        loadBlendPct = held(30.0, "blendload"),
                        intakeCamFactor = held(0.50, "fwnwe"),
                        exhaustCamFactor = held(0.50, "fwnwa"),
                        flapFactor = held(0.50, "flb_w", "flb"),
                        valveLiftState = held(0.50, "ign_bvlvlexnxtias")
                            .let { if (it.isFinite()) Math.round(it).toInt() else -1 },
                        observed = RawObservations(
                            prePressureMbar = held(0.50, "pvdg1_w", "pvdks_w"),
                            manifoldMbar = held(0.50, "psrg_w", "ps_w"),
                            boostRequestMbar = held(0.50, "pvds_w", "plsol_w"),
                            manifoldRequestMbar = held(0.50, "pssol_w"),
                            requestedLoadPct = held(0.50, "rlsol_w", "rlmds_w"),
                            limitLoadPct = held(0.50, "rlmx_w"),
                            platePct = held(0.50, "wdkba"),
                            portPulseMs = held(0.50, "ti_b1_pfi"),
                            directPulseMs = held(0.50, "ti_b1_gdi"),
                            airflowGs = held(0.50, "mshfm_w") * airflowToGs
                        )
                    )
                }
            }
        } catch (_: Exception) {
            // Skip corrupt/unreadable logs safely
        }
        if (liftFlag.isWholeByte || closedLoopFlag.isWholeByte || continuousLoopFlag.isWholeByte) {
            for ((index, sample) in result.withIndex()) {
                val activeBlr = blrHeld[index].takeUnless { closedLoopFlag.isWholeByte }
                val activeBlrs = blrsHeld[index].takeUnless { continuousLoopFlag.isWholeByte }
                result[index] = sample.copy(
                    valveLiftState = if (liftFlag.isWholeByte) -1 else sample.valveLiftState,
                    closedLoopActive = activeBlr ?: activeBlrs,
                )
            }
        }
        return result
    }

    /**
     * Detects whether a DS1 CSV's `Time(s)` column is actually recorded in integer milliseconds
     * (some DS1 firmware exports emit e.g. `3453, 3463, 3473` for 10 ms ticks). Returns `0.001`
     * when consecutive positive deltas have a median in `5.0..500.0` and timestamps are integer-valued,
     * otherwise `1.0`.
     */
    private fun detectDs1TimeScale(file: File, delimiter: Char, columns: PlantLogColumns): Double {
        return try {
            file.bufferedReader(Charsets.ISO_8859_1).use { reader ->
                val parser = CSVFormat.RFC4180.withDelimiter(delimiter).parse(reader)
                var timeIdx = -1
                val times = mutableListOf<Double>()
                val deltas = mutableListOf<Double>()
                var prevTime = Double.NaN
                var rowsScanned = 0
                val renamedRpm = columns.configuredKey("nmot_w")
                val renamedTime = columns.configuredKey("time")
                for (rec in parser) {
                    if (timeIdx < 0) {
                        val first = rec.getOrNull(0)?.trim()?.removePrefix("\uFEFF")?.removePrefix("\u00EF\u00BB\u00BF")?.removeSurrounding("\"")?.trim() ?: ""
                        if (first.startsWith("DS1 firmware", ignoreCase = true) || first.startsWith(";") || first.isBlank()) continue
                        var hasRpm = false
                        var candidateTimeIdx = -1
                        var configuredTimeIdx = -1
                        for (i in 0 until rec.size()) {
                            val raw = rec.get(i).trim().removePrefix("\uFEFF").removePrefix("\u00EF\u00BB\u00BF").removeSurrounding("\"").trim()
                            val key = raw.lowercase(Locale.ROOT)
                            val signal = extractDs1SignalName(raw)?.lowercase(Locale.ROOT)
                            if (key == "nmot_w" || key == "nmot" || signal == "nmot_w" || signal == "nmot" ||
                                (renamedRpm != null && (key == renamedRpm || signal == renamedRpm))
                            ) {
                                hasRpm = true
                            }
                            if (configuredTimeIdx < 0 && renamedTime != null && (key == renamedTime || signal == renamedTime)) {
                                configuredTimeIdx = i
                            }
                            if (candidateTimeIdx < 0 && (raw.startsWith("Time(", true) ||
                                    raw.equals("Time", true) || raw.equals("TimeStamp", true))
                            ) {
                                candidateTimeIdx = i
                            }
                        }
                        if (hasRpm) timeIdx = if (configuredTimeIdx >= 0) configuredTimeIdx else candidateTimeIdx
                        continue
                    }
                    rowsScanned++
                    val t = rec.doubleAt(timeIdx, delimiter)
                    if (t.isFinite()) {
                        times += t
                        if (prevTime.isFinite() && t > prevTime) {
                            deltas += (t - prevTime)
                        }
                        prevTime = t
                        if (deltas.size >= 32 || rowsScanned >= 512) break
                    } else if (rowsScanned >= 512) {
                        break
                    }
                }
                if (times.size < 6 || deltas.size < 5) return 1.0
                deltas.sort()
                val medianDt = deltas[deltas.size / 2]
                val intLikeCount = times.count { abs(it - round(it)) < 1e-4 }
                if (medianDt in 5.0..500.0 && intLikeCount * 5 >= times.size * 4) 0.001 else 1.0
            }
        } catch (_: Exception) {
            1.0
        }
    }

    /**
     * Extracts the signal name from DS1 headers like `"Eng spd(nmot_w) (1/min)"` or
     * `"Tgt boost (rel)(plsolr_w) (hPa)"` by taking the second-to-last parenthetical group
     * when multiple groups exist (last group is always the unit).
     */
    fun extractDs1SignalName(header: String): String? {
        val groups = Regex("\\(([^)]+)\\)").findAll(header).toList()
        val raw = when {
            groups.size >= 2 -> groups[groups.size - 2].groupValues[1]
            groups.size == 1 -> groups[0].groupValues[1]
            else -> return null
        }
        return raw.trim().takeIf { it.isNotEmpty() }
    }

    private fun String.isBlankCell(): Boolean = trim().removeSurrounding("\"").isBlank()

    private fun org.apache.commons.csv.CSVRecord.getOrNull(idx: Int): String? =
        if (idx in 0 until size()) get(idx) else null

    private fun org.apache.commons.csv.CSVRecord.doubleAt(idx: Int, delimiter: Char = ','): Double =
        getOrNull(idx)?.let { parseLogDouble(it, delimiter) } ?: Double.NaN

    private fun org.apache.commons.csv.CSVRecord.firstDouble(
        colMap: Map<String, Int>,
        delimiter: Char,
        columns: PlantLogColumns,
        vararg keys: String
    ): Double = columns.firstFiniteValue(keys) { key ->
        colMap[key]?.let { doubleAt(it, delimiter) } ?: Double.NaN
    }
}
