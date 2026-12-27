package domain.model.med17.rows

import data.contract.Med17LogFileContract

/**
 * What the MxT Logger records on a stock MED17 file for weighing its rows, by the names its logs carry. The stock
 * channels are in the car's `.ecu` file and the percent trims in the Standard UDS 0x22 list; one log takes its
 * channels from one of the two, so a log of the stock channels has its trims as factors (`frm_w`, `longft1_w`).
 */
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
