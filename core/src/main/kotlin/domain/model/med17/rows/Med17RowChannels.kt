package domain.model.med17.rows

import data.contract.Med17LogFileContract
import data.contract.Med17LogFileContract.Header as H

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

    /**
     * Each row channel as logged, with the column that holds what a row ran on: the last sample up to and including
     * the row's tick, whether or not that tick was kept. A blank cell is not a sample; a cell that is not a finite
     * number is, and leaves the channel unknown until the next one. In the order of [Med17LogRow]'s fields.
     */
    val HELD: List<Pair<H, H>> = listOf(
        H.MAP_SWITCH_HEADER to H.ROW_MAP_SWITCH_HEADER,
        H.ETHANOL_CONTENT_HEADER to H.ROW_ETHANOL_HEADER,
        H.FUEL_BLEND_HEADER to H.ROW_FUEL_BLEND_HEADER,
        H.IGNITION_BLEND_HEADER to H.ROW_IGNITION_BLEND_HEADER,
        H.LOAD_BLEND_HEADER to H.ROW_LOAD_BLEND_HEADER,
        H.INTAKE_CAM_FACTOR_HEADER to H.ROW_INTAKE_CAM_FACTOR_HEADER,
        H.EXHAUST_CAM_FACTOR_HEADER to H.ROW_EXHAUST_CAM_FACTOR_HEADER,
        H.FLAP_FACTOR_HEADER to H.ROW_FLAP_FACTOR_HEADER,
        H.VALVE_LIFT_STATE_HEADER to H.ROW_VALVE_LIFT_STATE_HEADER
    )

    val TRIMS: List<String> = listOf(
        Med17LogFileContract.STFT_PERCENT_LABEL,
        Med17LogFileContract.LTFT_PERCENT_LABEL
    )
}
