package ui.screens.pressuresensors

import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.med17.highestSensorReadingMbar
import domain.model.med17.pressureSensorPresets
import domain.model.med17.resolvePressureSensors
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * #466: on a factory SENT file, a lowered PVDMX or PSRMX below the 3 bar rating must lower
 * [highestSensorReadingMbar] to that stored limit, while unchanged stock stays 3000 mbar and a
 * written preset keeps its preset rating.
 */
class PressureSensorsLoweredSentLimitTest {

    private fun withLoweredLimit(symbol: String, rawCount: Long): Pair<Double, List<Pair<data.parser.xdf.TableDefinition, Map3d>>> {
        val base = PressureSensorsModelTest.sentTables()
        val def = base.single { it.first.tableName == symbol }.first
        val storedMbar = BinWriter.decodeRaw(def.zAxis, rawCount)
        val updated = base.map { (d, m) ->
            if (d.tableName == symbol) d to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(storedMbar)))
            else d to m
        }
        return storedMbar to updated
    }

    @Test
    fun `factory SENT file with lowered PVDMX answers the stored PVDMX limit while stock and 4 bar preset keep their ratings`() {
        val stock = PressureSensorsModelTest.sentTables()
        assertEquals(3000.0, highestSensorReadingMbar(stock), "unchanged stock factory SENT stays 3000 mbar")

        // Apply the 4 bar SENT preset writes and verify its rating stays 4000 mbar.
        val resolved = resolvePressureSensors(stock)
        val fourBar = pressureSensorPresets(resolved, resolved).single { it.bar == 4 }
        val writesByName = resolved.writes(fourBar)!!.associate { (d, m) -> d.tableName to m }
        val afterPreset = stock.map { (d, m) -> d to (writesByName[d.tableName] ?: m) }
        assertEquals(4000.0, highestSensorReadingMbar(afterPreset), "written 4 bar SENT preset keeps 4000 mbar")

        // Lower PVDMX to raw 34560 (34560 * 0.078125 = 2700.0 mbar), below the 3000 mbar factory rating.
        val (expectedPvdmx, loweredPvdmx) = withLoweredLimit("PVDMX", 34560L)
        assertEquals(2700.0, expectedPvdmx, 1e-9)
        assertEquals(expectedPvdmx, highestSensorReadingMbar(loweredPvdmx), "lowered PVDMX must lower highestSensorReadingMbar")
    }

    @Test
    fun `factory SENT file with lowered PSRMX answers the stored PSRMX limit`() {
        // Lower PSRMX to raw 32000 (32000 * 0.078125 = 2500.0 mbar), below the 3000 mbar factory rating.
        val (expectedPsrmx, loweredPsrmx) = withLoweredLimit("PSRMX", 32000L)
        assertEquals(2500.0, expectedPsrmx, 1e-9)
        assertEquals(expectedPsrmx, highestSensorReadingMbar(loweredPsrmx), "lowered PSRMX must lower highestSensorReadingMbar")
    }
}
