package domain.model.fueltrim

import data.contract.Med17LogFileContract
import domain.model.med17.rows.Med17RowChannels
import data.contract.Med17LogFileContract.Header as H
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Analyzes MED17 fuel trim log data (STFT / LTFT) across an RPM × Load grid
 * and produces per-bin corrections to the relative fuel mass (rk_w).
 *
 * MED17 fuel trim signals are multiplicative factors centred on 1.0:
 *   frm_w  = short-term fuel trim (STFT)
 *   fra_w  = long-term fuel trim  (LTFT)
 *   longft1_w = total mixture-adaptation intervention (rka_w ⊕ fra_w)
 *
 * Bug #6: the combined trim is the PRODUCT of the multiplicative factors,
 * optionally preceded by the additive idle adaptation rka_w normalised by the
 * logged relative fuel mass rk_w:
 *
 *   factor = ((rk + rka) / rk) × stft × ltft        (FR %GK fuel chain)
 *
 * A combined factor of 1.05 means the ECU is adding 5 % fuel to compensate for
 * a lean condition.  The suggested correction is the signed deviation: +5 %
 * adjustment to rk_w so the base map delivers the right amount and trims
 * return to 1.0.
 */
object FuelTrimAnalyzer {

    /** Bins where the absolute average trim exceeds this (%) produce a correction. */
    private const val TRIM_THRESHOLD_PCT = 3.0

    /** Bins with fewer samples than this are treated as having no data. */
    private const val MIN_SAMPLES = 3

    /** Default outlier tolerance δ (%) for the robust per-cell estimator. */
    private const val OUTLIER_TOLERANCE_PCT = 5.0

    // ── Learning conditions the FR gives numbers for ─────────────────
    // Line numbers refer to the text export of Funktionsrahmen MED17.1.62.

    /** TMRAA, start value: mixture adaptation needs tmot above this (FR 1123927, 1124575-1124579). */
    const val ADAPTATION_MIN_COOLANT_C = 65.0

    /**
     * KLTONLRALAF (rich) and KLTONLRALAM (lean), start values: seconds the setpoint
     * spent outside LAMGAMN..LAMGAMX → seconds adaptation stays disabled after it
     * returns (FR 1124056-1124069, tables 5415/5416 at 1125045-1125095). Both
     * curves start with the same values.
     */
    private val LAMBDA_REENABLE_DELAY = listOf(1.0 to 1.0, 5.0 to 3.0, 15.0 to 5.0)

    // ── Bug #6 operational constants ─────────────────────────────────
    // The FR mechanisms behind these are calibration-valued (IMLSALR + plant
    // dead time + DLAMXSA for the post-fuel-cut window; TVLRA for the
    // adaptation enable delay; KLORAMILL/KLORAMILH for the ORA learning
    // range). None of those calibration values are logged or readable from
    // the BIN by MxT, so these are named MxT approximations.

    /**
     * Seconds after overrun fuel cut (B_sa falling edge) during which samples stay contaminated.
     * MxT convention, not in FR — stands in for IMLSALR + plant dead time + time
     * constant + DLAMXSA (FR 1429168-1429172), all unreadable calibration values.
     */
    const val SA_SETTLE_SECONDS = 2.0

    /**
     * Seconds lambda control (B_lr/B_lrs) must have been active before samples are trusted.
     * MxT convention, not in FR — stands in for TVLRA, the adaptation enable delay
     * (FR 1124041, 1129317), an unreadable calibration value.
     */
    const val LAMBDA_SETTLE_SECONDS = 2.0

    /**
     * Upper RPM bound of the ORA (idle additive adaptation) range approximation.
     * MxT convention, not in FR — stands in for the KLORAMILL/KLORAMILH(F) learning
     * window curves over nmot (FR 1120661-1120663, 1124010-1124036), unreadable calibration.
     */
    const val ORA_MAX_RPM = 1200.0

    /**
     * Upper load bound (%) of the ORA range approximation.
     * MxT convention, not in FR — stands in for the milsol_w bound of the
     * KLORAMILL/KLORAMILH(F) window (FR 1120681, 1124010-1124036), unreadable calibration.
     */
    const val ORA_MAX_LOAD_PCT = 30.0

    /**
     * Minimum logged rk_w (%) for the additive rka term to be computed.
     * MxT convention, not in FR — a normalisation guard for the rka/rk division
     * (the FR adds rka_w to fvst_w·rlp with no such guard, FR 1385811-1385813).
     */
    const val RKA_MIN_RK = 1.0

    /**
     * |rkukg_w| (%) above which transient compensation is considered strong.
     * MxT convention, not in FR — the FR adds rkukg_w with no "strong" threshold
     * (FR 1385864-1385865); the LRAEB gate uses the unreadable B_ukg condition set
     * (FR 1123924-1123990).
     */
    const val RKUKG_MAX_ABS_PCT = 1.0

    /**
     * ftead_w fraction above which canister purge is considered active (fallback only).
     * MxT convention, not in FR — stands in for the purge-disturbance gating of
     * %LRA (FR 1190360-1190378); ftead_w gloss FR 245955-245957, 820919-820921.
     */
    const val FTEAD_MAX = 0.02

    // Default RPM bins — coarse grid covering typical MED17 operating range
    val DEFAULT_RPM_BINS = doubleArrayOf(
        750.0, 1000.0, 1500.0, 2000.0, 2500.0, 3000.0,
        3500.0, 4000.0, 4500.0, 5000.0, 5500.0, 6000.0, 6500.0, 7000.0
    )

    // Default engine-load bins (%)
    val DEFAULT_LOAD_BINS = doubleArrayOf(
        10.0, 20.0, 30.0, 40.0, 50.0, 60.0,
        70.0, 80.0, 90.0, 100.0, 120.0, 150.0, 180.0, 200.0
    )

    /**
     * Analyse parsed MED17 fuel trim data and return per-bin corrections.
     */
    fun analyzeMed17Trims(
        logData: Map<Med17LogFileContract.Header, List<Double>>,
        rpmBins: DoubleArray = DEFAULT_RPM_BINS,
        loadBins: DoubleArray = DEFAULT_LOAD_BINS,
        trimThreshold: Double = TRIM_THRESHOLD_PCT,
        minSamples: Int = MIN_SAMPLES
    ): FuelTrimResult = analyzeMed17TrimsWithDiagnostics(
        logData = logData,
        rpmBins = rpmBins,
        loadBins = loadBins,
        settings = FuelTrimSettings(
            trimThresholdPercent = trimThreshold,
            minimumSamples = minSamples
        )
    ).toFuelTrimResult()

    /**
     * Analyse parsed MED17 fuel trim data with contamination filtering and
     * per-cell diagnostics.
     *
     * Sample filters (each applied ONLY when its own channel is in the log):
     * - closed loop (B_lr, else B_lrs) incl. a [LAMBDA_SETTLE_SECONDS] settle
     *   window after each rising edge (FR: TVLRA adaptation enable delay)
     * - warm engine (tmot above [ADAPTATION_MIN_COOLANT_C]; in a file that logs
     *   tmot, rows before its first sample are not known warm)
     * - lambda request near stoichiometric (lamsbg_w), and the FR re-enable
     *   delay after it returns ([LAMBDA_REENABLE_DELAY])
     * - overrun fuel cut (B_sa) incl. a [SA_SETTLE_SECONDS] settle window
     *   after the falling edge
     * - canister purge (B_te, else tateout_w, else ftead_w)
     * - full-load enrichment (B_vl), catalyst heating (B_lamkh)
     * - strong transient compensation (B_ukg, else rkukg_w)
     * - controller held (B_lamsmn / B_lrmsbs)
     * - RPM-rate transient (TIME + nmot_w)
     *
     * Per-bin estimation (bug #6): weighted median + Huber-style down-weighting
     * replaces the whole-cell std-dev reject. Cells are rejected only for
     * insufficient effective evidence.
     */
    fun analyzeMed17TrimsWithDiagnostics(
        logData: Map<Med17LogFileContract.Header, List<Double>>,
        rpmBins: DoubleArray = DEFAULT_RPM_BINS,
        loadBins: DoubleArray = DEFAULT_LOAD_BINS,
        minSamples: Int = MIN_SAMPLES,
        trimThreshold: Double = TRIM_THRESHOLD_PCT,
        stdDevThreshold: Double = OUTLIER_TOLERANCE_PCT
    ): FuelTrimDiagnosticResult = analyzeMed17TrimsWithDiagnostics(
        logData = logData,
        rpmBins = rpmBins,
        loadBins = loadBins,
        settings = FuelTrimSettings(
            trimThresholdPercent = trimThreshold,
            minimumSamples = minSamples,
            outlierTolerancePercent = stdDevThreshold
        )
    )

    /** One contamination filter's bookkeeping during the sample loop. */
    private class FilterCounter(val label: String, val channelUsed: String?, val channelPresent: Boolean) {
        var removed = 0
        fun toStat() = FuelTrimFilterStat(label, channelUsed, channelPresent, removed)
    }

    fun analyzeMed17TrimsWithDiagnostics(
        logData: Map<Med17LogFileContract.Header, List<Double>>,
        rpmBins: DoubleArray = DEFAULT_RPM_BINS,
        loadBins: DoubleArray = DEFAULT_LOAD_BINS,
        settings: FuelTrimSettings,
        rowWeight: (Int) -> Double = { 1.0 },
        acceptedRow: ((FuelTrimAcceptedRow) -> Unit)? = null,
    ): FuelTrimDiagnosticResult {
        val warnings = mutableListOf<String>()

        val rpm = logData[H.RPM_COLUMN_HEADER].orEmpty()
        val load = logData[H.ENGINE_LOAD_HEADER].orEmpty()
        val time = logData[H.TIME_STAMP_COLUMN_HEADER].orEmpty()

        if (rpm.isEmpty() || load.isEmpty()) {
            val keysFound = logData.entries.filter { it.value.isNotEmpty() }.map { it.key.name }
            warnings.add("Missing RPM or engine load data — keys with data: $keysFound")
            return emptyDiagnosticResult(rpmBins, loadBins, warnings)
        }

        val stft: List<Double>? = resolveSignal(
            logData, H.STFT_MIXED_COLUMN_HEADER, H.STFT_COLUMN_HEADER
        )
        val ltft: List<Double>? = resolveSignal(
            logData, H.LTFT_COLUMN_HEADER, H.LONG_TERM_FT_HEADER
        )

        if (stft == null && ltft == null) {
            warnings.add("No fuel trim data found (checked frm_w, fr_w, fra_w, longft1_w)")
            return emptyDiagnosticResult(rpmBins, loadBins, warnings)
        }

        // Channel presence: a channel counts as logged when it has at least one
        // finite value (merged logs NaN-pad channels a source file lacked).
        fun channel(header: H): List<Double>? =
            logData[header]?.takeIf { list -> list.any { it.isFinite() } }

        // Per-row LTFT source: merged logs carry an explicit flag channel;
        // single parsed logs resolve one source globally.
        val ltftFromLongftFlags = logData[H.LTFT_FROM_LONGFT_HEADER]?.takeIf { it.isNotEmpty() }
        val rkaLoggedFlags = logData[H.RKA_LOGGED_HEADER]?.takeIf { it.isNotEmpty() }
        val ltftIsLongftGlobal = ltft != null && ltftFromLongftFlags == null &&
            ltft === logData[H.LONG_TERM_FT_HEADER]

        val fileIndex = logData[H.SOURCE_FILE_INDEX_HEADER]?.takeIf { it.isNotEmpty() }
        // Optional channels must not shorten the usable RPM/load rows.
        val sampleCount = minOf(rpm.size, load.size)
        fun fileOf(row: Int): Double = fileIndex?.getOrNull(row)?.takeIf { it.isFinite() } ?: 0.0

        // Bug #6 (Admiral ruling): DS1 logs slow channels at a lower rate than the
        // row rate — rows between samples carry no value. Slow channels are
        // sample-and-held per source file: a row between samples uses the last
        // known value; rows before a file's first sample stay NaN (UNKNOWN).
        // Fast channels (nmot_w, rl_w, frm_w/fr_w, lamsoni_w, rk_w) are not held.
        fun heldChannel(header: H): List<Double>? =
            channel(header)?.let { sampleAndHold(it, fileIndex) }

        fun filesWithChannel(values: List<Double>?): Set<Double> {
            if (values == null) return emptySet()
            return buildSet {
                for (i in 0 until minOf(sampleCount, values.size)) {
                    if (values[i].isFinite()) add(fileOf(i))
                }
            }
        }

        // Pick the first available channel in each file, in the order the filter prefers.
        fun channelByFile(vararg channels: Pair<H, List<Double>?>): Map<Double, H> = buildMap {
            for ((header, values) in channels) {
                for (file in filesWithChannel(values)) {
                    if (file !in this) put(file, header)
                }
            }
        }

        fun channelNames(channels: Map<Double, H>): String? = channels.values.distinct()
            .joinToString("/") { it.defaultHeader }
            .ifEmpty { null }

        val bLr = heldChannel(H.LAMBDA_CONTROL_ACTIVE_HEADER)
        val bLrs = heldChannel(H.LAMBDA_CONTROL_CONTINUOUS_HEADER)
        val filesWithBlr = filesWithChannel(bLr)
        val filesWithBlrs = filesWithChannel(bLrs)
        val closedLoopBit: List<Double>? = when {
            filesWithBlr.isEmpty() && filesWithBlrs.isEmpty() -> null
            filesWithBlrs.isEmpty() -> bLr
            filesWithBlr.isEmpty() -> bLrs
            else -> List(sampleCount) { i ->
                val seg = fileOf(i)
                when {
                    seg in filesWithBlr -> bLr?.getOrNull(i) ?: Double.NaN
                    seg in filesWithBlrs -> bLrs?.getOrNull(i) ?: Double.NaN
                    else -> Double.NaN
                }
            }
        }
        val closedLoopName = when {
            filesWithBlr.isNotEmpty() -> Med17LogFileContract.LAMBDA_CONTROL_ACTIVE_LABEL
            filesWithBlrs.isNotEmpty() -> Med17LogFileContract.LAMBDA_CONTROL_CONTINUOUS_LABEL
            else -> null
        }
        val lamsbgW = heldChannel(H.REQUESTED_LAMBDA_HEADER)
        val tmot = heldChannel(H.ENGINE_TEMPERATURE_HEADER)
        val bSa = heldChannel(H.FUEL_CUT_HEADER)
        val bTe = heldChannel(H.PURGE_ACTIVE_HEADER)
        val tateout = heldChannel(H.PURGE_RATE_HEADER)
        val ftead = heldChannel(H.PURGE_FUEL_SHARE_HEADER)
        val bVl = heldChannel(H.FULL_LOAD_ENRICHMENT_HEADER)
        val bLamkh = heldChannel(H.CATALYST_HEATING_HEADER)
        val bUkg = heldChannel(H.TRANSIENT_COMP_ACTIVE_HEADER)
        val rkukg = heldChannel(H.TRANSIENT_COMP_MASS_HEADER)
        val bLamsmn = heldChannel(H.CONTROLLER_HELD_MIN_HEADER)
        val bLrmsbs = heldChannel(H.CONTROLLER_HELD_STRATEGY_HEADER)
        val rka = heldChannel(H.ADDITIVE_ADAPTATION_HEADER)
        val rk = channel(H.FUEL_MASS_REL_HEADER)
        val lamsoniW = channel(H.WIDE_BAND_O2_HEADER)
        val pfiSplit = channel(H.PFI_SPLIT_FACTOR_HEADER)
        val mapSwitch = heldChannel(H.MAP_SWITCH_HEADER)
        val detectedMapSwitches: List<Int> = logData[H.MAP_SWITCH_HEADER]
            ?.asSequence()
            ?.filter { it.isFinite() }
            ?.map { Math.round(it).toInt() }
            ?.distinct()
            ?.sorted()
            ?.toList()
            ?: emptyList()
        // LTFT (fra_w / longft1_w) is a slow adaptation value — held as well.
        val ltftHeld = ltft?.let { sampleAndHold(it, fileIndex) }

        if (closedLoopBit != null) warnings.add("Closed-loop filter active ($closedLoopName)")
        if (lamsbgW != null && !settings.includeWotWideband) warnings.add("Lambda request filter active (lamsbg_w ≈ 1.0)")
        if (settings.includeWotWideband) {
            if (lamsoniW != null && lamsbgW != null) {
                warnings.add("WOT wideband mode active: using lamsoni_w / lamsbg_w residual across full-load cells")
            } else {
                warnings.add("WOT wideband mode active (lamsoni_w or lamsbg_w missing — using trim channels only)")
            }
        }
        if (tmot != null) warnings.add("Warm engine filter active (tmot > $ADAPTATION_MIN_COOLANT_C °C)")

        val warmEngineStat = FilterCounter(
            "Warm engine (tmot > $ADAPTATION_MIN_COOLANT_C °C)",
            Med17LogFileContract.ENGINE_TEMPERATURE_LABEL.takeIf { tmot != null }, tmot != null
        )
        val closedLoopStat = FilterCounter("Closed loop", closedLoopName, closedLoopBit != null)
        val lambdaSettleStat = FilterCounter(
            "Lambda control settle ${LAMBDA_SETTLE_SECONDS} s (stands for TVLRA)",
            closedLoopName, closedLoopBit != null
        )
        val lambdaRequestStat = FilterCounter(
            "Lambda request", Med17LogFileContract.REQUESTED_LAMBDA_LABEL.takeIf { lamsbgW != null },
            lamsbgW != null
        )
        val lambdaDelayStat = FilterCounter(
            "Lambda re-enable delay (KLTONLRALAF/M)",
            Med17LogFileContract.REQUESTED_LAMBDA_LABEL.takeIf { lamsbgW != null }, lamsbgW != null
        )
        val fuelCutStat = FilterCounter(
            "Fuel cut", Med17LogFileContract.FUEL_CUT_LABEL.takeIf { bSa != null }, bSa != null
        )
        val fuelCutSettleStat = FilterCounter(
            "Fuel cut settle ${SA_SETTLE_SECONDS} s (stands for IMLSALR)",
            Med17LogFileContract.FUEL_CUT_LABEL.takeIf { bSa != null }, bSa != null
        )
        val purgeChannels = channelByFile(
            H.PURGE_ACTIVE_HEADER to bTe,
            H.PURGE_RATE_HEADER to tateout,
            H.PURGE_FUEL_SHARE_HEADER to ftead,
        )
        val purgeChannelName = channelNames(purgeChannels)
        val purgeStat = FilterCounter("Canister purge", purgeChannelName, purgeChannelName != null)
        val fullLoadStat = FilterCounter(
            "Full-load enrichment",
            Med17LogFileContract.FULL_LOAD_ENRICHMENT_LABEL.takeIf { bVl != null }, bVl != null
        )
        val catHeatStat = FilterCounter(
            "Catalyst heating",
            Med17LogFileContract.CATALYST_HEATING_LABEL.takeIf { bLamkh != null }, bLamkh != null
        )
        val transientCompChannels = channelByFile(
            H.TRANSIENT_COMP_ACTIVE_HEADER to bUkg,
            H.TRANSIENT_COMP_MASS_HEADER to rkukg,
        )
        val transientCompChannelName = channelNames(transientCompChannels)
        val transientCompStat = FilterCounter(
            "Transient compensation", transientCompChannelName, transientCompChannelName != null
        )
        val heldChannelName = when {
            bLamsmn != null && bLrmsbs != null ->
                "${Med17LogFileContract.CONTROLLER_HELD_MIN_LABEL}/${Med17LogFileContract.CONTROLLER_HELD_STRATEGY_LABEL}"
            bLamsmn != null -> Med17LogFileContract.CONTROLLER_HELD_MIN_LABEL
            bLrmsbs != null -> Med17LogFileContract.CONTROLLER_HELD_STRATEGY_LABEL
            else -> null
        }
        val controllerHeldStat = FilterCounter("Controller held", heldChannelName, heldChannelName != null)
        val rpmTransientStat = FilterCounter(
            "RPM transient", Med17LogFileContract.RPM_COLUMN_LABEL, true
        )
        val missingTrimStat = FilterCounter("Missing trim value", null, true)

        // ── Settle windows (per source file — TIME restarts between files) ──
        val saSettleExcluded = BooleanArray(sampleCount)
        val lambdaSettleExcluded = BooleanArray(sampleCount)
        if (bSa != null || closedLoopBit != null) {
            var segment = Double.NaN
            var previousSa: Double? = null
            var lastSaFall: Double? = null
            var previousCl: Double? = null
            var clRise: Double? = null
            for (i in 0 until sampleCount) {
                val seg = fileIndex?.getOrNull(i)?.takeIf { it.isFinite() } ?: 0.0
                if (seg != segment) {
                    segment = seg
                    previousSa = null
                    lastSaFall = null
                    previousCl = null
                    clRise = null
                }
                val t = time.getOrNull(i)?.takeIf { it.isFinite() } ?: continue
                val sa = bSa?.getOrNull(i)?.takeIf { it.isFinite() }
                if (sa != null) {
                    if (previousSa != null && previousSa != 0.0 && sa == 0.0) lastSaFall = t
                    if (sa == 0.0 && lastSaFall != null && t - lastSaFall!! < SA_SETTLE_SECONDS) {
                        saSettleExcluded[i] = true
                    }
                    previousSa = sa
                }
                val cl = closedLoopBit?.getOrNull(i)?.takeIf { it.isFinite() }
                if (cl != null) {
                    // Only a true observed inactive→active transition starts the
                    // TVLRA window — a file that begins in closed loop is trusted.
                    if (cl != 0.0 && previousCl != null && previousCl == 0.0) clRise = t
                    if (cl != 0.0 && clRise != null && t - clRise!! < LAMBDA_SETTLE_SECONDS) {
                        lambdaSettleExcluded[i] = true
                    }
                    previousCl = cl
                }
            }
        }

        val lambdaDelayExcluded = lambdaReenableDelay(
            lamsbgW, time, fileIndex, sampleCount, settings.maximumLambdaDeviation
        )

        if (rpmBins.isEmpty() || loadBins.isEmpty()) {
            return emptyDiagnosticResult(rpmBins, loadBins, listOf("Fuel trim grid has empty RPM or load bins."))
        }

        // Stats accumulators
        val sums = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        val sumSq = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        val weights = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        val counts = Array(rpmBins.size) { IntArray(loadBins.size) }
        // (trim %, interpolation weight) contributions per cell for the robust estimator
        val contributions = Array(rpmBins.size) {
            Array(loadBins.size) { mutableListOf<Pair<Double, Double>>() }
        }
        val additiveSuspect = Array(rpmBins.size) { BooleanArray(loadBins.size) }
        val additiveUnknown = Array(rpmBins.size) { BooleanArray(loadBins.size) }
        val additiveKnown = Array(rpmBins.size) { BooleanArray(loadBins.size) }
        val pfiShareSums = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        val pfiShareWeights = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        val rawCounts = Array(rpmBins.size) { IntArray(loadBins.size) }
        val cellFilterCounts = Array(rpmBins.size) { Array(loadBins.size) { linkedMapOf<String, Int>() } }
        var filtered = 0
        var transientFiltered = 0

        val warmReasonLabel = "below ${CellReason.plain(ADAPTATION_MIN_COOLANT_C)} °C"

        // Warm engine applies to each file that logs tmot (merged logs NaN-pad the others).
        val filesLoggingTmot: Set<Double> = (0 until sampleCount)
            .filter { tmot?.getOrNull(it)?.isFinite() == true }
            .mapTo(mutableSetOf()) { fileOf(it) }

        for (i in 0 until sampleCount) {
            val rowShare = rowWeight(i)
            if (rowShare <= 0.0) continue

            // Pre-filter cell visit accounting (#252): compute bilinear bin weights once when
            // (rpm, load) are finite so cells that were visited but 100% filtered can report why.
            val finiteCoords = rpm[i].isFinite() && load[i].isFinite()
            val rpmWeights = if (finiteCoords) interpolatedBinWeights(rpm[i], rpmBins) else emptyList()
            val loadWeights = if (finiteCoords) interpolatedBinWeights(load[i], loadBins) else emptyList()
            if (finiteCoords) {
                for ((rpmIdx, rpmW) in rpmWeights) {
                    for ((loadIdx, loadW) in loadWeights) {
                        if (rpmW * loadW > 0.0) rawCounts[rpmIdx][loadIdx]++
                    }
                }
            }
            fun recordCellRejection(reasonLabel: String) {
                if (!finiteCoords) return
                for ((rpmIdx, rpmW) in rpmWeights) {
                    for ((loadIdx, loadW) in loadWeights) {
                        if (rpmW * loadW > 0.0) {
                            cellFilterCounts[rpmIdx][loadIdx].merge(reasonLabel, 1, Int::plus)
                        }
                    }
                }
            }

            // A row before its file's first tmot sample is not known warm.
            if (fileOf(i) in filesLoggingTmot &&
                tmot?.getOrNull(i)?.let { it > ADAPTATION_MIN_COOLANT_C } != true
            ) {
                warmEngineStat.removed++
                filtered++
                recordCellRejection(warmReasonLabel)
                continue
            }
            // Closed-loop filter: nonzero is active, unless WOT wideband mode has a valid
            // (lamsoni_w, lamsbg_w) pair for open-loop enrichment analysis.
            val hasValidWidebandPair = settings.includeWotWideband &&
                lamsoniW?.getOrNull(i)?.let { it.isFinite() && it in 0.55..1.45 } == true &&
                lamsbgW?.getOrNull(i)?.let { it.isFinite() && it in 0.55..1.45 } == true
            if (settings.requireClosedLoopWhenAvailable && !hasValidWidebandPair &&
                closedLoopBit?.getOrNull(i)?.takeIf { it.isFinite() }?.let { it == 0.0 } == true
            ) {
                closedLoopStat.removed++
                filtered++
                recordCellRejection("open loop")
                continue
            }
            // TVLRA qualifier: closed loop active for < LAMBDA_SETTLE_SECONDS
            if (settings.requireClosedLoopWhenAvailable && !hasValidWidebandPair && lambdaSettleExcluded[i]) {
                lambdaSettleStat.removed++
                filtered++
                recordCellRejection("lambda control settling")
                continue
            }
            // Lambda request filter: near stoichiometric unless WOT wideband mode allows enrichment
            if (!settings.includeWotWideband) {
                if (lamsbgW?.getOrNull(i)?.takeIf { it.isFinite() }
                        ?.let { abs(it - 1.0) >= settings.maximumLambdaDeviation } == true
                ) {
                    lambdaRequestStat.removed++
                    filtered++
                    recordCellRejection("lambda target outside stoichiometric")
                    continue
                }
                if (lambdaDelayExcluded[i]) {
                    lambdaDelayStat.removed++
                    filtered++
                    recordCellRejection("post-enrichment delay")
                    continue
                }
            } else {
                // Even in WOT wideband mode, exclude lean-cut / invalid targets (> 1 + maxDev or < 0.55)
                if (lamsbgW?.getOrNull(i)?.takeIf { it.isFinite() }
                        ?.let { it >= 1.0 + settings.maximumLambdaDeviation || it < 0.55 } == true
                ) {
                    lambdaRequestStat.removed++
                    filtered++
                    recordCellRejection("lambda target outside range")
                    continue
                }
            }
            // Overrun fuel cut
            if (bSa?.getOrNull(i)?.takeIf { it.isFinite() }?.let { it != 0.0 } == true) {
                fuelCutStat.removed++
                filtered++
                recordCellRejection("overrun fuel cut")
                continue
            }
            // Fuel-cut settle window after the B_sa falling edge
            if (saSettleExcluded[i]) {
                fuelCutSettleStat.removed++
                filtered++
                recordCellRejection("fuel-cut settling")
                continue
            }
            // Canister purge (B_te preferred, tateout_w, then ftead_w)
            val purgeActive = when (purgeChannels[fileOf(i)]) {
                H.PURGE_ACTIVE_HEADER -> bTe?.getOrNull(i)?.takeIf { it.isFinite() }?.let { it != 0.0 } == true
                H.PURGE_RATE_HEADER -> tateout?.getOrNull(i)?.takeIf { it.isFinite() }?.let { it > 0.0 } == true
                H.PURGE_FUEL_SHARE_HEADER -> ftead?.getOrNull(i)?.takeIf { it.isFinite() }?.let { it > FTEAD_MAX } == true
                else -> false
            }
            if (purgeActive) {
                purgeStat.removed++
                filtered++
                recordCellRejection("canister purge")
                continue
            }
            // Full-load enrichment (permitted when WOT wideband mode is enabled)
            if (!settings.includeWotWideband &&
                bVl?.getOrNull(i)?.takeIf { it.isFinite() }?.let { it != 0.0 } == true
            ) {
                fullLoadStat.removed++
                filtered++
                recordCellRejection("full-load enrichment")
                continue
            }
            // Catalyst heating
            if (bLamkh?.getOrNull(i)?.takeIf { it.isFinite() }?.let { it != 0.0 } == true) {
                catHeatStat.removed++
                filtered++
                recordCellRejection("catalyst heating")
                continue
            }
            // Strong transient compensation
            val transientCompActive = when (transientCompChannels[fileOf(i)]) {
                H.TRANSIENT_COMP_ACTIVE_HEADER -> bUkg?.getOrNull(i)?.takeIf { it.isFinite() }?.let { it != 0.0 } == true
                H.TRANSIENT_COMP_MASS_HEADER -> rkukg?.getOrNull(i)?.takeIf { it.isFinite() }
                    ?.let { abs(it) > RKUKG_MAX_ABS_PCT } == true
                else -> false
            }
            if (transientCompActive) {
                transientCompStat.removed++
                filtered++
                recordCellRejection("transient enrichment")
                continue
            }
            // Controller held (component protection / strategy)
            val held = bLamsmn?.getOrNull(i)?.takeIf { it.isFinite() }?.let { it != 0.0 } == true ||
                bLrmsbs?.getOrNull(i)?.takeIf { it.isFinite() }?.let { it != 0.0 } == true
            if (held) {
                controllerHeldStat.removed++
                filtered++
                recordCellRejection("lambda controller held")
                continue
            }
            // Transient filter: compare a physical RPM/second rate.
            if (i > 0) {
                val previousTime = time.getOrNull(i - 1)
                val currentTime = time.getOrNull(i)
                val sameFile = fileIndex == null ||
                    fileIndex.getOrNull(i - 1) == fileIndex.getOrNull(i)
                if (sameFile && previousTime != null && currentTime != null &&
                    previousTime.isFinite() && currentTime.isFinite() &&
                    currentTime > previousTime
                ) {
                    val rpmPerSecond = abs(rpm[i] - rpm[i - 1]) / (currentTime - previousTime)
                    if (rpmPerSecond > settings.maximumRpmChangePerSecond) {
                        rpmTransientStat.removed++
                        transientFiltered++
                        recordCellRejection("RPM transient")
                        continue
                    }
                }
            }

            val stftValue = stft?.getOrNull(i)?.takeIf { it.isFinite() }
            val ltftValue = ltftHeld?.getOrNull(i)?.takeIf { it.isFinite() }
            if (stftValue == null && ltftValue == null) {
                missingTrimStat.removed++
                filtered++
                recordCellRejection("missing trim signal")
                continue
            }

            // ── Bug #6: additive-then-multiplicative product ──
            val rowLtftFromLongft = ltftFromLongftFlags?.getOrNull(i)
                ?.let { it.isFinite() && it != 0.0 } ?: ltftIsLongftGlobal
            // rka is sample-and-held per source file; a NaN here means UNKNOWN
            // (the row precedes the file's first rka sample, or the file never
            // logged rka — rowRkaLogged distinguishes the two for merged logs).
            val rkaValue = rka?.getOrNull(i)?.takeIf { it.isFinite() }
            val rkValue = rk?.getOrNull(i)?.takeIf { it.isFinite() }
            val rowRkaLogged = rkaLoggedFlags?.getOrNull(i)
                ?.let { it.isFinite() && it != 0.0 } ?: (rka != null)
            val rowRkaKnown = rowRkaLogged && rkaValue != null
            // longft1_w already contains rka (FR %LRA2SV) — never double count.
            // rka == 0 gives a term of exactly 1 whatever rk is.
            // rk_w here approximates the FR's pre-control denominator fvst_w·rlp
            // (FR 1385636-1385643: rka_w adds to fvst_w·rlp, FR 1385811-1385815):
            // fvst_w·rlp is not logged, rk_w is, and the resulting error scales
            // the rka term only — it is exactly zero whenever rka_w = 0.
            val rkaTerm = if (rowRkaKnown && rkaValue != 0.0 && !rowLtftFromLongft &&
                rkValue != null && rkValue >= RKA_MIN_RK
            ) {
                (rkValue + rkaValue!!) / rkValue
            } else {
                1.0
            }
            // fra_w-sourced rows with unusable additive information:
            // - UNKNOWN rka (channel absent in this row's file, or row precedes
            //   the file's first rka sample) — marks a cell only when the cell
            //   has no known-rka contribution at all (Admiral ruling 4);
            // - a known nonzero rka that cannot be normalised (rk missing or
            //   below RKA_MIN_RK) — always marks the cell.
            val rowRkaUnknown = !rowLtftFromLongft && ltftValue != null && !rowRkaKnown
            val rowRkaUncomputable = !rowLtftFromLongft && ltftValue != null &&
                rowRkaKnown && rkaValue != 0.0 &&
                (rkValue == null || rkValue < RKA_MIN_RK)
            val rowRkaInformed = !rowLtftFromLongft && ltftValue != null &&
                rowRkaKnown && !rowRkaUncomputable

            val widebandResidual = if (settings.includeWotWideband) {
                val actualLam = lamsoniW?.getOrNull(i)?.takeIf { it.isFinite() && it in 0.55..1.45 }
                val targetLam = lamsbgW?.getOrNull(i)?.takeIf { it.isFinite() && it in 0.55..1.45 }
                if (actualLam != null && targetLam != null) {
                    (actualLam / targetLam).coerceIn(0.70, 1.40)
                } else 1.0
            } else 1.0

            val factor = rkaTerm * (stftValue ?: 1.0) * (ltftValue ?: 1.0) * widebandResidual
            val trimPct = (factor - 1.0) * 100.0
            if (!finiteCoords || !trimPct.isFinite()) {
                filtered++
                recordCellRejection("missing trim signal")
                continue
            }

            val pfiVal = pfiSplit?.getOrNull(i)?.takeIf { it.isFinite() && it in 0.0..1.0 }
            acceptedRow?.invoke(FuelTrimAcceptedRow(i, rpm[i], load[i], factor))

            for ((rpmIdx, rpmW) in rpmWeights) {
                for ((loadIdx, loadW) in loadWeights) {
                    val w = rowShare * rpmW * loadW
                    sums[rpmIdx][loadIdx] += trimPct * w
                    sumSq[rpmIdx][loadIdx] += trimPct * trimPct * w
                    weights[rpmIdx][loadIdx] += w
                    counts[rpmIdx][loadIdx]++
                    contributions[rpmIdx][loadIdx].add(trimPct to w)
                    if (pfiVal != null) {
                        pfiShareSums[rpmIdx][loadIdx] += pfiVal * 100.0 * w
                        pfiShareWeights[rpmIdx][loadIdx] += w
                    }
                    if (rowRkaUncomputable) additiveSuspect[rpmIdx][loadIdx] = true
                    if (rowRkaUnknown) additiveUnknown[rpmIdx][loadIdx] = true
                    if (rowRkaInformed) additiveKnown[rpmIdx][loadIdx] = true
                }
            }
        }

        // Build per-cell diagnostics
        var binsWithData = 0
        var binsRejected = 0
        var suspectCells = 0
        val corrections = Array(rpmBins.size) { DoubleArray(loadBins.size) }

        val diagnostics = Array(rpmBins.size) { r ->
            Array(loadBins.size) { l ->
                val n = counts[r][l]
                val weight = weights[r][l]
                if (weight > 0.0) binsWithData++

                if (n == 0 || weight <= 0.0) {
                    return@Array FuelTrimCellDiagnostic(
                        rpmBins[r],
                        loadBins[l],
                        0,
                        0.0,
                        0.0,
                        0.0,
                        true,
                        "no samples",
                        rawSampleCount = rawCounts[r][l],
                        filteredBy = cellFilterCounts[r][l].toMap(),
                    )
                }

                // Raw weighted σ — display/diagnostic only (no longer a reject rule)
                val rawMean = sums[r][l] / weight
                val variance = (sumSq[r][l] / weight) - (rawMean * rawMean)
                val stdDev = sqrt(max(0.0, variance))

                // Bug #6: robust estimate — weighted median + Huber-style weights
                val cell = contributions[r][l]
                val median = weightedMedian(cell, weight)
                val delta = settings.outlierTolerancePercent
                var effectiveWeight = 0.0
                var robustSum = 0.0
                var downweighted = 0
                for ((x, w) in cell) {
                    val deviation = abs(x - median)
                    val robust = if (deviation <= 1e-12) 1.0 else min(1.0, delta / deviation)
                    if (robust < 1.0 - 1e-12) downweighted++
                    effectiveWeight += w * robust
                    robustSum += w * robust * x
                }
                val mean = if (effectiveWeight > 0.0) robustSum / effectiveWeight else 0.0

                val rejected: Boolean
                val reason: String?
                when {
                    effectiveWeight + 1e-9 < settings.minimumSamples.toDouble() -> {
                        rejected = true
                        reason = "insufficient effective samples (" +
                            "%.2f < %d)".format(java.util.Locale.ROOT, effectiveWeight, settings.minimumSamples)
                        binsRejected++
                    }
                    abs(mean) <= settings.trimThresholdPercent -> {
                        rejected = false
                        reason = "within threshold (±${settings.trimThresholdPercent}%)"
                    }
                    else -> {
                        rejected = false
                        reason = null
                    }
                }

                val correction = if (!rejected && abs(mean) > settings.trimThresholdPercent) mean else 0.0
                corrections[r][l] = correction

                // Admiral ruling 4: unknown-rka rows mark a cell only when no
                // contributing row carried known rka; uncomputable nonzero rka
                // always marks.
                val suspect = (additiveSuspect[r][l] ||
                    (additiveUnknown[r][l] && !additiveKnown[r][l])) &&
                    rpmBins[r] <= ORA_MAX_RPM && loadBins[l] <= ORA_MAX_LOAD_PCT
                if (suspect) suspectCells++

                if (correction != 0.0) {
                    warnings.add(
                        (
                            "RPM=%.0f Load=%.0f%%: avg trim %+.1f%% exceeds ±%.1f%% threshold " +
                                "(σ=%.1f%%, n=%d, effective n=%.2f)"
                            ).format(
java.util.Locale.ROOT,                                 rpmBins[r],
                                loadBins[l],
                                mean,
                                settings.trimThresholdPercent,
                                stdDev,
                                n,
                                effectiveWeight
                            )
                    )
                }

                val avgPfiPct = if (pfiShareWeights[r][l] > 0.0) {
                    pfiShareSums[r][l] / pfiShareWeights[r][l]
                } else null

                FuelTrimCellDiagnostic(
                    rpmBins[r], loadBins[l], n, mean, stdDev, correction,
                    rejected,
                    reason,
                    effectiveSampleWeight = effectiveWeight,
                    outlierDownweightedCount = downweighted,
                    additiveAdaptationSuspect = suspect,
                    avgPfiSharePercent = avgPfiPct,
                    rawSampleCount = rawCounts[r][l],
                    filteredBy = cellFilterCounts[r][l].toMap(),
                )
            }
        }

        if (transientFiltered > 0) {
            warnings.add(
                "Transient filter: excluded $transientFiltered samples " +
                    "(rate > ${settings.maximumRpmChangePerSecond.toInt()} RPM/s)"
            )
        }
        if (suspectCells > 0) {
            warnings.add(
                "⚠ $suspectCells idle/low-load cell(s): additive adaptation (rka_w) not " +
                    "logged — idle correction suspect (ORA range ≤ ${ORA_MAX_RPM.toInt()} RPM, " +
                    "≤ ${ORA_MAX_LOAD_PCT.toInt()}% load)"
            )
        }

        // ── Bank imbalance detection ────────────────────────────────────
        detectBankImbalance(logData, sampleCount, rpm, closedLoopBit, lamsbgW, settings, warnings)

        // Summary warning at position 0
        warnings.add(0,
            (
                "Processed %,d samples (%,d filtered: warm engine/contamination/closed-loop/lambda/missing trim, %,d transient) | " +
                    "%d bins with data, %d rejected | threshold ±%.1f%%, min n=%d, outlier tol ±%.1f%%"
                ).format(
java.util.Locale.ROOT,                     sampleCount,
                    filtered,
                    transientFiltered,
                    binsWithData,
                    binsRejected,
                    settings.trimThresholdPercent,
                    settings.minimumSamples,
                    settings.outlierTolerancePercent
                )
        )

        val filterStats = listOf(
            warmEngineStat, closedLoopStat, lambdaSettleStat, lambdaRequestStat, lambdaDelayStat,
            fuelCutStat, fuelCutSettleStat, purgeStat, fullLoadStat,
            catHeatStat, transientCompStat, controllerHeldStat,
            rpmTransientStat, missingTrimStat
        ).map { it.toStat() }

        return FuelTrimDiagnosticResult(
            corrections = corrections,
            diagnostics = diagnostics,
            rpmBins = rpmBins,
            loadBins = loadBins,
            totalSamplesProcessed = sampleCount,
            samplesFilteredOut = filtered,
            binsWithData = binsWithData,
            binsRejected = binsRejected,
            warnings = warnings,
            filterStats = filterStats,
            missingChannels = missingChannels(logData),
            detectedMapSwitches = detectedMapSwitches
        )
    }

    /**
     * DS1 variable names of the recommended filter/adaptation channels absent
     * from [logData] (bug #6). For channel groups the primary DS1 name is
     * reported.
     */
    fun missingChannels(
        logData: Map<Med17LogFileContract.Header, List<Double>>
    ): List<String> {
        fun present(vararg headers: H): Boolean =
            headers.any { h -> logData[h]?.any { it.isFinite() } == true }

        val missing = mutableListOf<String>()
        if (!present(H.ENGINE_TEMPERATURE_HEADER)) missing += Med17LogFileContract.ENGINE_TEMPERATURE_LABEL
        if (!present(H.LAMBDA_CONTROL_ACTIVE_HEADER, H.LAMBDA_CONTROL_CONTINUOUS_HEADER)) {
            missing += Med17LogFileContract.LAMBDA_CONTROL_ACTIVE_LABEL
        }
        if (!present(H.FUEL_CUT_HEADER)) missing += Med17LogFileContract.FUEL_CUT_LABEL
        if (!present(H.PURGE_ACTIVE_HEADER, H.PURGE_RATE_HEADER, H.PURGE_FUEL_SHARE_HEADER)) {
            missing += Med17LogFileContract.PURGE_ACTIVE_LABEL
        }
        if (!present(H.FULL_LOAD_ENRICHMENT_HEADER)) {
            missing += Med17LogFileContract.FULL_LOAD_ENRICHMENT_LABEL
        }
        if (!present(H.CATALYST_HEATING_HEADER)) {
            missing += Med17LogFileContract.CATALYST_HEATING_LABEL
        }
        if (!present(H.TRANSIENT_COMP_ACTIVE_HEADER, H.TRANSIENT_COMP_MASS_HEADER)) {
            missing += Med17LogFileContract.TRANSIENT_COMP_ACTIVE_LABEL
        }
        if (!present(H.CONTROLLER_HELD_MIN_HEADER, H.CONTROLLER_HELD_STRATEGY_HEADER)) {
            missing += Med17LogFileContract.CONTROLLER_HELD_MIN_LABEL
        }
        if (!present(H.ADDITIVE_ADAPTATION_HEADER)) {
            missing += Med17LogFileContract.ADDITIVE_ADAPTATION_LABEL
        }
        return missing
    }

    /**
     * Sample-and-hold for sparsely sampled DS1 channels (bug #6, Admiral ruling 4):
     * rows between samples take the last known value; rows before a source file's
     * first sample stay NaN (UNKNOWN). The hold never crosses merged-file
     * boundaries ([fileIndex] segments; a single file is one segment).
     */
    fun sampleAndHold(values: List<Double>, fileIndex: List<Double>?): List<Double> {
        val out = ArrayList<Double>(values.size)
        var segment = Double.NaN
        var last = Double.NaN
        for (i in values.indices) {
            val seg = fileIndex?.getOrNull(i)?.takeIf { it.isFinite() } ?: 0.0
            if (seg != segment) {
                segment = seg
                last = Double.NaN
            }
            val v = values[i]
            if (v.isFinite()) last = v
            out.add(last)
        }
        return out
    }

    /**
     * Weighted median of (value, weight) contributions: the smallest value at
     * which the cumulative weight reaches half the total; the midpoint of the
     * adjacent values on an exact tie.
     */
    fun weightedMedian(
        contributions: List<Pair<Double, Double>>,
        totalWeight: Double
    ): Double {
        if (contributions.isEmpty()) return 0.0
        if (contributions.size == 1) return contributions[0].first
        val sorted = contributions.sortedBy { it.first }
        val half = totalWeight / 2.0
        var cumulative = 0.0
        for (k in sorted.indices) {
            cumulative += sorted[k].second
            if (cumulative >= half - 1e-12) {
                return if (abs(cumulative - half) <= 1e-12 && k + 1 < sorted.size) {
                    (sorted[k].first + sorted[k + 1].first) / 2.0
                } else {
                    sorted[k].first
                }
            }
        }
        return sorted.last().first
    }

    // ── map-switch detection ────────────────────────────────────────

    /** Result of detecting the active DS1 map switch from a log (bug #6). */
    data class MapSwitchDetection(
        /** The most frequent logged switch index. */
        val index: Int,
        /** Every distinct finite index seen — more than one means the switch changed mid-log. */
        val distinctIndices: Set<Int>
    )

    /**
     * Detect the active map switch from the log's `mapswitch` channel (bug #6):
     * the most frequent finite value. Returns null when the channel is absent
     * or carries no finite value.
     */
    fun detectActiveMapSwitch(
        logData: Map<Med17LogFileContract.Header, List<Double>>
    ): Int? = detectActiveMapSwitchDetailed(logData)?.index

    fun detectActiveMapSwitchDetailed(
        logData: Map<Med17LogFileContract.Header, List<Double>>
    ): MapSwitchDetection? {
        val values = logData[H.MAP_SWITCH_HEADER]
            ?.filter { it.isFinite() }
            ?.map { Math.round(it).toInt() }
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val histogram = values.groupingBy { it }.eachCount()
        val mode = histogram.maxByOrNull { it.value }!!.key
        return MapSwitchDetection(mode, histogram.keys.toSet())
    }

    data class EthanolDetection(
        val medianPercent: Double,
        val minPercent: Double,
        val maxPercent: Double,
    )

    /**
     * Detect logged ethanol percentage from [Med17LogFileContract.Header.ETHANOL_CONTENT_HEADER]
     * (`ethanolpercent`) across finite samples in `0..100%`.
     */
    fun detectLoggedEthanol(
        logData: Map<Med17LogFileContract.Header, List<Double>>
    ): EthanolDetection? {
        val sorted = logData[H.ETHANOL_CONTENT_HEADER]
            ?.filter { it.isFinite() && it in 0.0..100.0 }
            ?.sorted()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val mid = sorted.size / 2
        val median = if (sorted.size % 2 == 1) sorted[mid] else 0.5 * (sorted[mid - 1] + sorted[mid])
        return EthanolDetection(
            medianPercent = median,
            minPercent = sorted.first(),
            maxPercent = sorted.last(),
        )
    }

    /**
     * Detects the MAP marker only. Native rk_w tables can also have this marker.
     * Use [RkwTableMetadata.parse] to classify an actual table.
     */
    fun isMapSwitchTable(tableDescription: String): Boolean {
        val d = tableDescription
        return d.contains("_MAP ", ignoreCase = true) ||
                d.contains("_MAP\t", ignoreCase = true) ||
                d.endsWith("_MAP", ignoreCase = true) ||
                d.contains("MAP Gasoline", ignoreCase = true) ||
                d.contains("MAP Ethanol", ignoreCase = true)
    }

    /**
     * Returns `true` when [tableDescription] looks like an rk_w
     * (relative fuel-mass correction) table based on its Funktionsrahmen
     * identifier.
     */
    fun isRkwTable(tableDescription: String): Boolean {
        return tableDescription.contains("RelMCor", ignoreCase = true) ||
                tableDescription.contains("rk_w", ignoreCase = true)
    }

    // ── bank imbalance detection ───────────────────────────────────

    /** Threshold (%) for bank-to-bank trim imbalance warning. */
    private const val BANK_IMBALANCE_THRESHOLD_PCT = 2.0

    /**
     * Detect per-bank fuel trim imbalance.
     *
     * If the log contains bank-specific STFT channels (fr_w_b1 / fr_w_b2),
     * computes the average trim for each bank and warns if the difference
     * exceeds [BANK_IMBALANCE_THRESHOLD_PCT]. A consistent imbalance
     * indicates injector aging or flow drift on one bank.
     */
    private fun detectBankImbalance(
        logData: Map<Med17LogFileContract.Header, List<Double>>,
        sampleCount: Int,
        rpm: List<Double>,
        bLr: List<Double>?,
        lamsbgW: List<Double>?,
        settings: FuelTrimSettings,
        warnings: MutableList<String>
    ) {
        val b1 = logData[H.STFT_BANK1_HEADER]?.takeIf { it.isNotEmpty() } ?: return
        val b2 = logData[H.STFT_BANK2_HEADER]?.takeIf { it.isNotEmpty() } ?: return
        val time = logData[H.TIME_STAMP_COLUMN_HEADER].orEmpty()

        val n = minOf(sampleCount, b1.size, b2.size)
        var sum1 = 0.0
        var sum2 = 0.0
        var count = 0

        for (i in 0 until n) {
            if (settings.requireClosedLoopWhenAvailable &&
                bLr?.getOrNull(i)?.takeIf { it.isFinite() }?.let { it == 0.0 } == true
            ) {
                continue
            }
            if (lamsbgW?.getOrNull(i)?.takeIf { it.isFinite() }
                    ?.let { abs(it - 1.0) >= settings.maximumLambdaDeviation } == true
            ) {
                continue
            }
            if (i > 0) {
                val previousTime = time.getOrNull(i - 1)
                val currentTime = time.getOrNull(i)
                if (previousTime != null && currentTime != null &&
                    previousTime.isFinite() && currentTime.isFinite() &&
                    currentTime > previousTime &&
                    abs(rpm[i] - rpm[i - 1]) / (currentTime - previousTime) >
                    settings.maximumRpmChangePerSecond
                ) {
                    continue
                }
            }

            if (!b1[i].isFinite() || !b2[i].isFinite()) continue
            sum1 += (b1[i] - 1.0) * 100.0
            sum2 += (b2[i] - 1.0) * 100.0
            count++
        }

        if (count >= settings.minimumSamples) {
            val avg1 = sum1 / count
            val avg2 = sum2 / count
            val imbalance = abs(avg1 - avg2)

            if (imbalance > BANK_IMBALANCE_THRESHOLD_PCT) {
                val leaner = if (avg1 > avg2) "Bank 1" else "Bank 2"
                warnings.add(
                    "⚠ Bank imbalance detected: Bank 1 avg %+.1f%%, Bank 2 avg %+.1f%% (Δ%.1f%%) — %s is running leaner (ECU adding fuel), possible injector aging or intake leak"
                        .format(java.util.Locale.ROOT, avg1, avg2, imbalance, leaner)
                )
            } else {
                warnings.add(
                    "Bank trims balanced: Bank 1 avg %+.1f%%, Bank 2 avg %+.1f%% (Δ%.1f%%, threshold ±%.0f%%)"
                        .format(java.util.Locale.ROOT, avg1, avg2, imbalance, BANK_IMBALANCE_THRESHOLD_PCT)
                )
            }
        }
    }

    // ── helpers ──────────────────────────────────────────────────────

    // Channels copied verbatim per row by mergeAlignedLogs (bug #6: all
    // contamination/adaptation channels must survive the merge or they never
    // reach the analyzer).
    private val MERGE_CARRIED_CHANNELS = listOf(
        H.REQUESTED_LAMBDA_HEADER,
        H.ENGINE_TEMPERATURE_HEADER,
        H.STFT_BANK1_HEADER,
        H.STFT_BANK2_HEADER,
        H.FUEL_MASS_REL_HEADER,
        H.ADDITIVE_ADAPTATION_HEADER,
        H.MAP_SWITCH_HEADER,
        H.PURGE_RATE_HEADER,
        H.PURGE_FUEL_SHARE_HEADER,
        H.TRANSIENT_COMP_MASS_HEADER,
        H.WIDE_BAND_O2_HEADER,
        H.PFI_SPLIT_FACTOR_HEADER,
        H.FUEL_PRESSURE_DIRECT_HEADER,
        H.FUEL_PRESSURE_PORT_HEADER
    ) + Med17RowChannels.HELD.map { it.first }.filterNot { it == H.MAP_SWITCH_HEADER } +
        H.entries.filter { it.isOneBitFlag && Med17RowChannels.HELD.none { (logged, _) -> logged == it } }

    /**
     * Merge separately parsed fuel-trim files without losing row identity when
     * optional channels differ between files.
     *
     * Bug #6 additions:
     * - every contamination/adaptation channel is carried (NaN-padded when a
     *   source file lacks it);
     * - [H.SOURCE_FILE_INDEX_HEADER] records which file each row came from so
     *   time-window filters never bleed across the file boundary;
     * - [H.LTFT_FROM_LONGFT_HEADER] records per row whether the file's LTFT
     *   was the longft1_w fallback (longft1_w already contains rka_w — the
     *   analyzer must never apply an rka term on top of it).
     */
    fun mergeAlignedLogs(
        logs: List<Map<Med17LogFileContract.Header, List<Double>>>
    ): Map<Med17LogFileContract.Header, List<Double>> {
        val output: LinkedHashMap<H, MutableList<Double>> = linkedMapOf(
            H.TIME_STAMP_COLUMN_HEADER to mutableListOf<Double>(),
            H.RPM_COLUMN_HEADER to mutableListOf(),
            H.ENGINE_LOAD_HEADER to mutableListOf(),
            H.STFT_MIXED_COLUMN_HEADER to mutableListOf(),
            H.LTFT_COLUMN_HEADER to mutableListOf()
        )
        for (header in MERGE_CARRIED_CHANNELS) output[header] = mutableListOf()
        for ((_, held) in Med17RowChannels.HELD) output[held] = mutableListOf()
        output[H.SOURCE_FILE_INDEX_HEADER] = mutableListOf()
        output[H.LTFT_FROM_LONGFT_HEADER] = mutableListOf()
        output[H.RKA_LOGGED_HEADER] = mutableListOf()

        for ((fileIndex, log) in logs.withIndex()) {
            val rpm = log[H.RPM_COLUMN_HEADER].orEmpty()
            val load = log[H.ENGINE_LOAD_HEADER].orEmpty()
            val rowCount = minOf(rpm.size, load.size)
            if (rowCount == 0) continue

            val time = log[H.TIME_STAMP_COLUMN_HEADER].orEmpty()
            val stft = resolveSignal(log, H.STFT_MIXED_COLUMN_HEADER, H.STFT_COLUMN_HEADER)
            val ltft = resolveSignal(log, H.LTFT_COLUMN_HEADER, H.LONG_TERM_FT_HEADER)
            val ltftFromLongft = ltft != null && ltft === log[H.LONG_TERM_FT_HEADER] &&
                log[H.LTFT_COLUMN_HEADER].isNullOrEmpty()
            val rkaLogged =
                log[H.ADDITIVE_ADAPTATION_HEADER]?.any { it.isFinite() } == true
            val heldColumns = Med17RowChannels.HELD.associate { (raw, held) ->
                held to (log[held] ?: sampleAndHold(log[raw].orEmpty(), log[H.SOURCE_FILE_INDEX_HEADER]))
            }

            for (index in 0 until rowCount) {
                output.getValue(H.TIME_STAMP_COLUMN_HEADER)
                    .add(time.getOrNull(index) ?: Double.NaN)
                output.getValue(H.RPM_COLUMN_HEADER).add(rpm[index])
                output.getValue(H.ENGINE_LOAD_HEADER).add(load[index])
                output.getValue(H.STFT_MIXED_COLUMN_HEADER)
                    .add(stft?.getOrNull(index) ?: Double.NaN)
                output.getValue(H.LTFT_COLUMN_HEADER)
                    .add(ltft?.getOrNull(index) ?: Double.NaN)
                for (header in MERGE_CARRIED_CHANNELS) {
                    output.getValue(header)
                        .add(log[header]?.getOrNull(index) ?: Double.NaN)
                }
                for ((header, held) in heldColumns) {
                    output.getValue(header).add(held.getOrNull(index) ?: Double.NaN)
                }
                output.getValue(H.SOURCE_FILE_INDEX_HEADER).add(fileIndex.toDouble())
                output.getValue(H.LTFT_FROM_LONGFT_HEADER)
                    .add(if (ltftFromLongft) 1.0 else 0.0)
                output.getValue(H.RKA_LOGGED_HEADER).add(if (rkaLogged) 1.0 else 0.0)
            }
        }
        return output
    }

    /**
     * Rows inside the re-enable delay: the lambda setpoint is back within
     * [maximumDeviation] of 1 but left it too recently. The time outside runs from
     * the first row seen outside to the first row back inside. Per source file.
     */
    private fun lambdaReenableDelay(
        setpoint: List<Double>?,
        time: List<Double>,
        fileIndex: List<Double>?,
        sampleCount: Int,
        maximumDeviation: Double
    ): BooleanArray {
        val excluded = BooleanArray(sampleCount)
        if (setpoint == null) return excluded
        var segment = Double.NaN
        var leftAt: Double? = null
        var enabledAt = Double.NEGATIVE_INFINITY
        for (i in 0 until sampleCount) {
            val seg = fileIndex?.getOrNull(i)?.takeIf { it.isFinite() } ?: 0.0
            if (seg != segment) {
                segment = seg
                leftAt = null
                enabledAt = Double.NEGATIVE_INFINITY
            }
            val t = time.getOrNull(i)?.takeIf { it.isFinite() } ?: continue
            val lambda = setpoint.getOrNull(i)?.takeIf { it.isFinite() } ?: continue
            if (abs(lambda - 1.0) >= maximumDeviation) {
                if (leftAt == null) leftAt = t
            } else {
                leftAt?.let { enabledAt = t + reenableDelaySeconds(t - it) }
                leftAt = null
                excluded[i] = t < enabledAt
            }
        }
        return excluded
    }

    /** [LAMBDA_REENABLE_DELAY] interpolated, held flat beyond its end breakpoints. */
    private fun reenableDelaySeconds(secondsOutside: Double): Double {
        val curve = LAMBDA_REENABLE_DELAY
        if (secondsOutside <= curve.first().first) return curve.first().second
        for ((low, high) in curve.zipWithNext()) {
            if (secondsOutside <= high.first) {
                return low.second + (secondsOutside - low.first) / (high.first - low.first) * (high.second - low.second)
            }
        }
        return curve.last().second
    }

    /** Return the first non-empty signal list from the candidates, or null. */
    private fun resolveSignal(
        data: Map<Med17LogFileContract.Header, List<Double>>,
        vararg candidates: Med17LogFileContract.Header
    ): List<Double>? {
        for (header in candidates) {
            val list = data[header]
            if (!list.isNullOrEmpty()) return list
        }
        return null
    }

    /** Find the index of the bin closest to [value]. */
    fun nearestBinIndex(value: Double, bins: DoubleArray): Int {
        var bestIdx = 0
        var bestDist = abs(value - bins[0])
        for (i in 1 until bins.size) {
            val dist = abs(value - bins[i])
            if (dist < bestDist) {
                bestDist = dist
                bestIdx = i
            }
        }
        return bestIdx
    }

    /**
     * Compute interpolated bin weights for a value.
     *
     * Instead of snapping to the single nearest bin, distributes the sample
     * between the two adjacent bins using linear basis weighting.  This produces
     * smoother correction surfaces, especially on coarse grids.
     *
     * Returns a list of (index, weight) pairs. Weights sum to 1.0.
     * At the edges or when the value exactly matches a bin, a single pair is returned.
     */
    fun interpolatedBinWeights(value: Double, bins: DoubleArray): List<Pair<Int, Double>> {
        if (bins.isEmpty() || !value.isFinite()) return emptyList()
        if (bins.size <= 1) return listOf(0 to 1.0)

        // Clamp to axis boundaries
        if (value <= bins.first()) return listOf(0 to 1.0)
        if (value >= bins.last()) return listOf(bins.size - 1 to 1.0)

        // Find the interval [lo, hi] containing value
        var lo = 0
        for (i in 1 until bins.size) {
            if (bins[i] >= value) { lo = i - 1; break }
        }
        val hi = lo + 1

        val span = bins[hi] - bins[lo]
        if (span <= 0.0) return listOf(lo to 1.0)

        val t = (value - bins[lo]) / span
        return if (t < 1e-9) {
            listOf(lo to 1.0)
        } else if (t > 1.0 - 1e-9) {
            listOf(hi to 1.0)
        } else {
            listOf(lo to (1.0 - t), hi to t)
        }
    }

    private fun emptyResult(
        rpmBins: DoubleArray,
        loadBins: DoubleArray,
        warnings: List<String>
    ) = FuelTrimResult(
        rpmBins, loadBins,
        Array(rpmBins.size) { DoubleArray(loadBins.size) },
        Array(rpmBins.size) { DoubleArray(loadBins.size) },
        warnings
    )

    private fun emptyDiagnosticResult(
        rpmBins: DoubleArray,
        loadBins: DoubleArray,
        warnings: List<String>
    ): FuelTrimDiagnosticResult {
        val diagnostics = Array(rpmBins.size) { r ->
            Array(loadBins.size) { l ->
                FuelTrimCellDiagnostic(rpmBins[r], loadBins[l], 0, 0.0, 0.0, 0.0, true, "no samples")
            }
        }
        return FuelTrimDiagnosticResult(
            corrections = Array(rpmBins.size) { DoubleArray(loadBins.size) },
            diagnostics = diagnostics,
            rpmBins = rpmBins,
            loadBins = loadBins,
            totalSamplesProcessed = 0,
            samplesFilteredOut = 0,
            binsWithData = 0,
            binsRejected = 0,
            warnings = warnings
        )
    }
}
