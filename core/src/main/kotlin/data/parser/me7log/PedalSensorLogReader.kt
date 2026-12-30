package data.parser.me7log

import domain.model.pedal.PedalSample
import java.io.File

/** The pedal value and the first potentiometer's voltage of an ME7Logger CSV that holds both. */
object PedalSensorLogReader {
    private const val PEDAL_COLUMN = "wped_w"
    private const val VOLTAGE_COLUMN = "upwg1_w"

    fun read(file: File): List<PedalSample> = runCatching {
        file.bufferedReader(Charsets.ISO_8859_1).useLines { lines ->
            var pedal = -1
            var volts = -1
            val samples = ArrayList<PedalSample>()
            for (line in lines) {
                val cells = line.split(',').map { it.trim() }
                if (pedal < 0 || volts < 0) {
                    pedal = cells.indexOf(PEDAL_COLUMN)
                    volts = cells.indexOf(VOLTAGE_COLUMN)
                    continue
                }
                val position = cells.getOrNull(pedal)?.toDoubleOrNull() ?: continue
                val voltage = cells.getOrNull(volts)?.toDoubleOrNull() ?: continue
                samples += PedalSample(position, voltage)
            }
            samples
        }
    }.getOrDefault(emptyList())
}
