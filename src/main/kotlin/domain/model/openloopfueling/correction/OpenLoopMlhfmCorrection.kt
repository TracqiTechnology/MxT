package domain.model.openloopfueling.correction

import domain.math.map.Map3d
import domain.model.closedloopfueling.SampleFilterReport

data class OpenLoopMlhfmCorrection(
    val inputMlhfm: Map3d,
    val correctedMlhfm: Map3d,
    val fitMlhfm: Map3d,
    val correctionsAfrMap: Map<Double, List<Double>>,
    val meanAfrMap: Map<Double, Double>,
    val modeAfrMap: Map<Double, DoubleArray>,
    val correctedAfrMap: Map<Double, Double>,
    /**
     * Transient-compensation filter: open-loop samples with rkukg_w != 0 (tip-in
     * wall-film compensation at the start of a pull, ME7 FR me7-raw.txt 158187,
     * 163437) bias the measured AFR and are dropped when the channel is logged.
     */
    val transientFilterReport: SampleFilterReport = SampleFilterReport(
        "No transient fuelling compensation",
        data.contract.Me7LogFileContract.TRANSIENT_COMPENSATION_LABEL,
        applied = false,
        removed = 0
    ),
    /** True when the pulls carried rk_w and rka_w. */
    val additiveAdaptationLogged: Boolean = false,
    /**
     * Pull samples with rka_w ≠ 0 whose additive part could not be separated from the
     * logged rk_w — B_te (purge) active, or no usable lamsbg_w. They are excluded from
     * the correction and counted, like the transient filter's removed count.
     */
    val additiveNotCorrectedSamples: Int = 0
)
