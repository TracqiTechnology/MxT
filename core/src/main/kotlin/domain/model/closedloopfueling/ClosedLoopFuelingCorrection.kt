package domain.model.closedloopfueling

import domain.math.map.Map3d

data class ClosedLoopFuelingCorrection(
    val inputMlhfm: Map3d,
    val correctedMlhfm: Map3d,
    val fitMlhfm: Map3d,
    val filteredVoltageDt: Map<Double, List<Double>>,
    val correctionsAfrMap: Map<Double, List<Double>>,
    val meanAfrMap: Map<Double, Double>,
    val modeAfrMap: Map<Double, DoubleArray>,
    val correctedAfrMap: Map<Double, Double>,
    /** Per-filter sample counts; a filter whose channel is missing is reported as not applied. */
    val sampleFilterReports: List<SampleFilterReport> = emptyList(),
    /** True when the log carried rk_w and rka_w and the additive adaptation entered the correction. */
    val additiveAdaptationCorrected: Boolean = false,
    /**
     * Voltage bins whose accepted samples are low-load/idle while rka_w was NOT logged:
     * their correction omits the additive adaptation term and must be flagged, not
     * silently used.
     */
    val additiveAdaptationUncorrectedBins: Set<Double> = emptySet(),
    /**
     * Samples with rka_w ≠ 0 whose additive part could not be separated from the
     * logged rk_w (Me7FuelChain.withAdditive returned null): excluded from the
     * correction and counted, like the sample-quality filters' removed counts.
     */
    val additiveNotSeparatedSamples: Int = 0,
    /** The rows that passed every filter, each with the factor the trims ask for; only rows that log engine load. */
    val samples: List<ClosedLoopSample> = emptyList()
)

/** One accepted closed-loop row: MAF voltage, rpm, load (rl_w, %) and the fuel factor of its trims. */
data class ClosedLoopSample(val voltage: Double, val rpm: Double, val load: Double, val trimFactor: Double)
