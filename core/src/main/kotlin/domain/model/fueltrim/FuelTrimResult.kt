package domain.model.fueltrim

import domain.math.map.Map3d

/**
 * Result of analyzing MED17 fuel trim logs.
 *
 * @param rpmBins RPM axis values for the correction grid
 * @param loadBins Engine load (%) axis values for the correction grid
 * @param avgTrims Average combined fuel trim (%) per bin — `[rpmIdx][loadIdx]`
 * @param corrections Suggested relative fuel mass (rk_w) adjustment per bin — `[rpmIdx][loadIdx]`.
 *        Positive means add fuel, negative means remove fuel.
 * @param warnings Diagnostic messages (threshold violations, missing data, etc.)
 */
data class FuelTrimResult(
    val rpmBins: DoubleArray,
    val loadBins: DoubleArray,
    val avgTrims: Array<DoubleArray>,
    val corrections: Array<DoubleArray>,
    val warnings: List<String>
) {
    /** True when every correction bin is zero (nothing to adjust). */
    val isEmpty: Boolean
        get() = corrections.all { row -> row.all { it == 0.0 } }

    /** Average combined fuel trim as a Map3d (xAxis=load, yAxis=RPM). */
    fun toAvgTrimsMap3d(): Map3d = Map3d(
        loadBins.toTypedArray(),
        rpmBins.toTypedArray(),
        avgTrims.map { it.toTypedArray() }.toTypedArray()
    )

    /** Suggested rk_w corrections as a Map3d (xAxis=load, yAxis=RPM). */
    fun toCorrectionsMap3d(): Map3d = Map3d(
        loadBins.toTypedArray(),
        rpmBins.toTypedArray(),
        corrections.map { it.toTypedArray() }.toTypedArray()
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FuelTrimResult) return false
        return rpmBins.contentEquals(other.rpmBins) &&
                loadBins.contentEquals(other.loadBins) &&
                avgTrims.zip(other.avgTrims).all { (a, b) -> a.contentEquals(b) } &&
                corrections.zip(other.corrections).all { (a, b) -> a.contentEquals(b) } &&
                warnings == other.warnings
    }

    override fun hashCode(): Int {
        var result = rpmBins.contentHashCode()
        result = 31 * result + loadBins.contentHashCode()
        result = 31 * result + avgTrims.contentDeepHashCode()
        result = 31 * result + corrections.contentDeepHashCode()
        result = 31 * result + warnings.hashCode()
        return result
    }
}

/**
 * Per-cell diagnostic information from fuel trim analysis.
 *
 * Each cell in the RPM × Load grid has a diagnostic that reports sample count,
 * mean trim, standard deviation, and whether the cell was rejected.
 */
data class FuelTrimCellDiagnostic(
    val rpmBin: Double,
    val loadBin: Double,
    val sampleCount: Int,
    val meanTrimPercent: Double,
    val stdDevPercent: Double,
    /** The correction applied to rk_w — 0.0 if the bin was rejected or within threshold. */
    val correctionApplied: Double,
    val rejected: Boolean,
    val rejectReason: String?,
    /**
     * Robust evidence weight: Σ(interpolation weight × outlier down-weight).
     * Bug #6: outliers no longer reject a whole cell — they lose weight instead.
     */
    val effectiveSampleWeight: Double = sampleCount.toDouble(),
    /** Bug #6: contributions whose outlier down-weight fell below 1.0. */
    val outlierDownweightedCount: Int = 0,
    /**
     * Bug #6: true when this cell sits in the ORA (idle/low-load) learning range
     * and received fra_w-sourced LTFT samples whose additive adaptation (rka_w)
     * was not logged — the shown correction may carry un-modelled additive error.
     */
    val additiveAdaptationSuspect: Boolean = false,
    /**
     * Weighted average PFI fuel share (%) observed in this cell when
     * `InjSys_facPrtnPfiTar` was logged, or null if absent. Helps diagnose
     * whether a trim error lives on PFI, GDI, or a blended region.
     */
    val avgPfiSharePercent: Double? = null,
    /**
     * Pre-filter visit count (#252): log rows on the active map switch whose bilinear
     * `(rpm, load)` weights touched this cell before learning-condition filters ran.
     */
    val rawSampleCount: Int = sampleCount,
    /**
     * Per-filter rejection counts for rows touching this cell (#252), keyed by concise
     * human-readable filter label (e.g. `"below 65 °C"`, `"overrun fuel cut"`).
     */
    val filteredBy: Map<String, Int> = emptyMap(),
)

/**
 * Bug #6: per-filter sample removal statistics.
 *
 * Every filter the analyzer knows about gets an entry. A filter whose own
 * channel is absent from the log is reported as not applied (no proxies).
 */
data class FuelTrimFilterStat(
    val label: String,
    /** The DS1 channel the filter evaluated, or null when none was logged. */
    val channelUsed: String?,
    val channelPresent: Boolean,
    val samplesRemoved: Int
)

/**
 * User-adjustable acceptance filters for fuel-trim analysis.
 *
 * Defaults retain the historical behavior; keeping them in one value object makes
 * the active policy visible to both the UI and diagnostics.
 */
data class FuelTrimSettings(
    val trimThresholdPercent: Double = 3.0,
    val minimumSamples: Int = 3,
    /**
     * Bug #6: formerly "Max std deviation" (a whole-cell reject). Now the
     * outlier tolerance δ of the robust estimator: a sample further than δ
     * from the cell's weighted median is down-weighted by δ/|x − median|.
     * Stored under the historical prefs key `std_dev_limit_percent` so
     * existing user values carry over.
     */
    val outlierTolerancePercent: Double = 5.0,
    val maximumRpmChangePerSecond: Double = 1000.0,
    val requireClosedLoopWhenAvailable: Boolean = true,
    /**
     * A sample counts only while |lamsbg_w − 1| is below this. The default is the
     * ECU's adaptation range LAMGAMN 0.98 .. LAMGAMX 1.02, start values
     * (Funktionsrahmen MED17.1.62 text export, lines 1124045 and 1124436-1124452).
     */
    val maximumLambdaDeviation: Double = 0.02,
    /**
     * When true, include enriched / WOT samples (`lamsbg_w < 1.0`, `B_vl == 1`)
     * and multiply trim by actual/target wideband residual (`lamsoni_w / lamsbg_w`)
     * so WOT fueling errors are captured even when `frm_w` clips or is inactive.
     * Defaults to false to preserve closed-loop-only stoichiometry adaptation.
     */
    val includeWotWideband: Boolean = false,
    /**
     * Optional DS1 map-switch index filter. When non-null and `mapswitch` is
     * logged, only samples recorded on this map switch are included.
     */
    val targetMapSwitch: Int? = null
) {
    init {
        require(trimThresholdPercent.isFinite() && trimThresholdPercent >= 0.0) {
            "Trim threshold must be finite and non-negative"
        }
        require(minimumSamples >= 1) { "Minimum samples must be at least 1" }
        require(outlierTolerancePercent.isFinite() && outlierTolerancePercent > 0.0) {
            "Outlier tolerance must be finite and greater than 0"
        }
        require(maximumRpmChangePerSecond.isFinite() && maximumRpmChangePerSecond >= 0.0) {
            "Maximum RPM change per second must be finite and non-negative"
        }
        require(maximumLambdaDeviation.isFinite() && maximumLambdaDeviation >= 0.0) {
            "Maximum lambda deviation must be finite and non-negative"
        }
    }
}

/**
 * Extended fuel trim analysis result with per-cell diagnostics and
 * closed-loop stability filtering statistics.
 *
 * @param corrections Per-bin correction (%) — `[rpmIdx][loadIdx]`
 * @param diagnostics Per-cell diagnostic detail — `[rpmIdx][loadIdx]`
 * @param rpmBins RPM axis values for the correction grid
 * @param loadBins Engine load (%) axis values for the correction grid
 * @param totalSamplesProcessed Total log rows examined (before filtering)
 * @param samplesFilteredOut Rows rejected by closed-loop / lambda filters
 * @param binsWithData Bins that received at least one post-filter sample
 * @param binsRejected Bins rejected (insufficient effective samples)
 * @param warnings Diagnostic messages
 */
data class FuelTrimDiagnosticResult(
    val corrections: Array<DoubleArray>,
    val diagnostics: Array<Array<FuelTrimCellDiagnostic>>,
    val rpmBins: DoubleArray,
    val loadBins: DoubleArray,
    val totalSamplesProcessed: Int,
    val samplesFilteredOut: Int,
    val binsWithData: Int,
    val binsRejected: Int,
    val warnings: List<String>,
    /** Bug #6: per-filter removal stats, covering every known filter. */
    val filterStats: List<FuelTrimFilterStat> = emptyList(),
    /**
     * Bug #6: DS1 variable names of filter/adaptation channels absent from the
     * loaded log — the names to add to the DS1 log configuration.
     */
    val missingChannels: List<String> = emptyList(),
    /** Distinct DS1 map-switch indices observed in the log (sorted), empty when unlogged. */
    val detectedMapSwitches: List<Int> = emptyList()
) {
    /** True when every correction bin is zero. */
    val isEmpty: Boolean
        get() = corrections.all { row -> row.all { it == 0.0 } }

    /** Corrections as a Map3d (xAxis=load, yAxis=RPM). */
    fun toCorrectionsMap3d(): Map3d = Map3d(
        loadBins.toTypedArray(),
        rpmBins.toTypedArray(),
        corrections.map { it.toTypedArray() }.toTypedArray()
    )

    /** Convert to a basic [FuelTrimResult] for backward-compatible consumption. */
    fun toFuelTrimResult(): FuelTrimResult {
        val avgTrims = Array(rpmBins.size) { r ->
            DoubleArray(loadBins.size) { l ->
                diagnostics[r][l].takeUnless { it.rejected }?.meanTrimPercent ?: 0.0
            }
        }
        return FuelTrimResult(rpmBins, loadBins, avgTrims, corrections, warnings)
    }
}
