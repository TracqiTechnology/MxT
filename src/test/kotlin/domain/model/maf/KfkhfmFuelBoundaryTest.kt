package domain.model.maf

import data.logs.FuelChangeBoundary
import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** KFKHFM counts as fueling where the family corrects its metered air: it has MLHFM or FKKVS to correct. */
class KfkhfmFuelBoundaryTest {

    private fun axis(address: Int, rows: Int, columns: Int) =
        AxisDefinition("z", 0, address, rows * columns, 16, rows, columns, "-", "X", "X", emptyList())

    private val kfkhfm = TableDefinition(
        "KFKHFM", "Correction factor for the hot-film air-mass meter",
        axis(0x100, 1, 2), axis(0x110, 2, 1), axis(0x120, 2, 2),
    )
    private val map = Map3d(arrayOf(30.0, 60.0), arrayOf(2000.0, 4000.0), Array(2) { arrayOf(1.0, 1.0) })

    private fun fuelingMaps(platform: EcuPlatform) =
        FuelChangeBoundary.selectFuelDefinitions(platform, listOf(kfkhfm to map), emptyMap()).map { it.tableName }

    @Test
    fun `ME7, Motronic and MED9 compare KFKHFM`() {
        assertEquals(listOf("KFKHFM"), fuelingMaps(EcuPlatform.ME7))
        assertEquals(listOf("KFKHFM"), fuelingMaps(EcuPlatform.MED9))
        assertEquals(listOf("KFKHFM"), fuelingMaps(EcuPlatform.MOTRONIC))
    }

    @Test
    fun `MED17 does not`() {
        assertEquals(emptyList(), fuelingMaps(EcuPlatform.MED17))
    }
}
