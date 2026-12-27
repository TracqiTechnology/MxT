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
         * on some ticks only, so each holds its last value until its next sample, and never from one file into the next
         * ([Med17RowChannels.HELD]). Columns built by hand, without the held ones, are held here row by row.
         */
        fun rows(log: Map<H, List<Double>>): List<Med17LogRow> {
            val fileIndex = log[H.SOURCE_FILE_INDEX_HEADER]?.takeIf { it.isNotEmpty() }
            fun held(header: H): List<Double> =
                log[header]?.let { FuelTrimAnalyzer.sampleAndHold(it, fileIndex) }.orEmpty()
            val columns = Med17RowChannels.HELD.map { (logged, ran) -> log[ran] ?: held(logged) }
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
