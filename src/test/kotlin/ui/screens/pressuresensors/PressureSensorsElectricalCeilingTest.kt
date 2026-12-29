package ui.screens.pressuresensors

import domain.model.med17.PressureSensorPosition
import domain.model.med17.highestSensorReadingMbar
import domain.model.med17.resolvePressureSensors
import kotlin.test.Test
import kotlin.test.assertEquals

class PressureSensorsElectricalCeilingTest {
    @Test
    fun customAnalogHighestReadingStopsAtTheElectricalThresholdWhenItIsLower() {
        // 750 hPa/V * 4.0 V - 40 hPa = 2960 hPa, below the 3150 hPa physical limit.
        // 900 hPa/V * 3.5 V - 600 hPa = 2550 hPa, below the 2875 hPa physical limit.
        val tables = PressureSensorsModelTest.analogTables().map { (definition, map) ->
            val volts = when (definition.tableName) {
                "PThrVlvUs_uThresMax_C" -> 4.0
                "PIntkVUs_uThresMax_C" -> 3.5
                else -> null
            }
            definition to if (volts == null) map else
                domain.math.map.Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(volts)))
        }
        val definition = resolvePressureSensors(tables)
        assertEquals(listOf(2550.0, 2960.0), PressureSensorPosition.entries.map { definition.reading(it)?.highest })
        assertEquals(2550.0, highestSensorReadingMbar(tables))
    }
}
