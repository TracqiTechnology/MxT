package domain.model.med17.rows

import data.contract.Med17LogFileContract.Header as H
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.model.simulator.plant.EngineLogSample

/**
 * What one logged row ran on: the map switch, the fuel and, on a stock file, the mix of base ignition maps.
 * A channel the log does not give is NaN. Ethanol content and blends are in percent, the factors 0 to 1,
 * and the valve-lift state is the ECU's bit.
 */
data class Med17LogRow(
    val mapSwitch: Double = Double.NaN,
    val ethanolPct: Double = Double.NaN,
    val fuelBlendPct: Double = Double.NaN,
    val ignitionBlendPct: Double = Double.NaN,
    val loadBlendPct: Double = Double.NaN,
    val intakeCamFactor: Double = Double.NaN,
    val exhaustCamFactor: Double = Double.NaN,
    val flapFactor: Double = Double.NaN,
    val valveLiftState: Double = Double.NaN
) {
    companion object {
        /**
         * The rows of a log as `Med17LogParser` gives it, one for each engine speed. A DS1 log samples these channels
         * on some rows only, so each holds its last value until its next sample, and never from one file into the next.
         */
        fun rows(log: Map<H, List<Double>>): List<Med17LogRow> {
            val fileIndex = log[H.SOURCE_FILE_INDEX_HEADER]?.takeIf { it.isNotEmpty() }
            fun held(header: H): List<Double> =
                log[header]?.let { FuelTrimAnalyzer.sampleAndHold(it, fileIndex) }.orEmpty()
            val columns = listOf(
                H.MAP_SWITCH_HEADER, H.ETHANOL_CONTENT_HEADER, H.FUEL_BLEND_HEADER, H.IGNITION_BLEND_HEADER,
                H.LOAD_BLEND_HEADER, H.INTAKE_CAM_FACTOR_HEADER, H.EXHAUST_CAM_FACTOR_HEADER, H.FLAP_FACTOR_HEADER,
                H.VALVE_LIFT_STATE_HEADER
            ).map(::held)
            return List(log[H.RPM_COLUMN_HEADER].orEmpty().size) { row ->
                val v = columns.map { it.getOrElse(row) { Double.NaN } }
                Med17LogRow(v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7], v[8])
            }
        }

        fun of(sample: EngineLogSample): Med17LogRow = Med17LogRow(
            mapSwitch = if (sample.mapSwitch >= 0) sample.mapSwitch.toDouble() else Double.NaN,
            ethanolPct = sample.ethanolPct,
            fuelBlendPct = sample.fuelBlendPct,
            ignitionBlendPct = sample.ignitionBlendPct,
            loadBlendPct = sample.loadBlendPct,
            intakeCamFactor = sample.intakeCamFactor,
            exhaustCamFactor = sample.exhaustCamFactor,
            flapFactor = sample.flapFactor,
            valveLiftState = if (sample.valveLiftState >= 0) sample.valveLiftState.toDouble() else Double.NaN
        )
    }
}
