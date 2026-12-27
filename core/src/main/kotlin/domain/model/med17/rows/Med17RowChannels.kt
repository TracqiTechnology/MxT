package domain.model.med17.rows

import data.contract.Med17LogFileContract

/** What the MxT Logger records on a stock MED17 file for weighing its rows, by the names its logs carry. */
object Med17RowChannels {
    val STOCK_LOGGER: List<String> = listOf(
        Med17LogFileContract.INTAKE_CAM_FACTOR_LABEL,
        Med17LogFileContract.EXHAUST_CAM_FACTOR_LABEL,
        Med17LogFileContract.FLAP_FACTOR_LABEL,
        Med17LogFileContract.VALVE_LIFT_STATE_LABEL
    )

    val TRIMS: List<String> = listOf(
        Med17LogFileContract.STFT_PERCENT_LABEL,
        Med17LogFileContract.LTFT_PERCENT_LABEL
    )
}
