package ui.screens.pressuresensors

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.med17.highestSensorReadingMbar
import kotlin.test.Test
import kotlin.test.assertEquals

/** #466: a PVDMX or PSRMX lowered below what the constants give lowers the highest reading to that limit. */
class PressureSensorsLoweredSentLimitTest {

    // Both words are a whole number of 0.078125 mbar counts: 34560 and 32000.
    private fun lowered(limit: String, mbar: Double): List<Pair<TableDefinition, Map3d>> =
        PressureSensorsModelTest.sentTables().map { (definition, map) ->
            definition to if (definition.tableName == limit)
                Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(mbar))) else map
        }

    @Test
    fun `a lowered PVDMX lowers the highest reading`() {
        assertEquals(2700.0, highestSensorReadingMbar(lowered("PVDMX", 2700.0)))
    }

    @Test
    fun `a lowered PSRMX lowers the highest reading`() {
        assertEquals(2500.0, highestSensorReadingMbar(lowered("PSRMX", 2500.0)))
    }
}
