package domain.model.me7

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import org.junit.jupiter.api.Test
import kotlin.math.floor
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** 80 % torque at 200 % load puts 100 % torque at 250 % load; every factor below is 250 over the new sensor's load. */
class TorqueReferenceTest {

    private fun axis(name: String, address: Int, n: Int) = AxisDefinition(name, 0, address, n, 16, 1, n, "%", "X", "X", emptyList())
    private fun table(name: String, x: Int, y: Int, z: Int, columns: Int = 2, rows: Int = 2) =
        TableDefinition(name, "", axis("x", x, columns), axis("y", y, rows), axis("z", z, rows * columns))

    private val loads = arrayOf(100.0, 200.0)
    private val speeds = arrayOf(1000.0, 3000.0)
    private val iopDefinition = table("KFMIOP", 0x100, 0x200, 0x300)
    private val iop = Map3d(loads, speeds, arrayOf(arrayOf(30.0, 60.0), arrayOf(40.0, 80.0)))
    private val dragDefinition = table("KFMDS", 0x100, 0x200, 0x400)
    private val drag = dragDefinition to Map3d(loads, speeds, arrayOf(arrayOf(8.0, 6.4), arrayOf(4.0, 3.2)))
    private val normDefinition = TableDefinition("MDNORM", "", null, null, axis("z", 0x500, 1))
    private fun norm(nm: Double) = normDefinition to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(nm)))
    private val tables = listOf(iopDefinition to iop, drag, norm(600.0))

    private fun rescaled(sensorLoad: Double, boostLoad: Double) = Kfmiop.calculateKfmiop(iop, sensorLoad, boostLoad, loadToPressureFn = { it * 10 })!!
    private fun reference(sensorLoad: Double, tables: List<Pair<TableDefinition, Map3d>> = this.tables) =
        TorqueReference.of(rescaled(sensorLoad, 200.0), tables) { axis, value ->
            val count = if (axis.address == 0x500) 10.0 else 0.125
            floor(value / count) * count
        }

    @Test
    fun `MDNORM and KFMDS keep their Nm on the new torque scale`() {
        val reference = assertNotNull(reference(400.0))
        assertEquals(0.625, reference.factor, 1e-9)
        assertEquals("Written with it: KFMDS × 0.625, MDNORM 600 → 960 Nm. Not in this definition: KFMRES, KFMRESK, KFDMDARO and KFDMDADP × 0.625.", reference.toString())
        // 8 % of 600 Nm are 48 Nm, and so are 5 % of 960.
        val written = reference.addTo(listOf(iopDefinition to iop, drag))
        assertEquals(listOf("KFMIOP", "KFMDS", "MDNORM"), written.map { it.first.tableName })
        assertEquals(iop.zAxis.map { it.toList() }, written[0].second.zAxis.map { it.toList() })
        assertEquals(listOf(listOf(5.0, 4.0), listOf(2.5, 2.0)), written[1].second.zAxis.map { it.toList() })
        assertEquals(960.0, written[2].second.zAxis[0][0])
    }

    @Test
    fun `KFMDS goes along when the write of KFMIOP does not resample it`() {
        val written = assertNotNull(reference(400.0)).addTo(listOf(iopDefinition to iop))
        assertEquals(listOf("KFMIOP", "KFMDS", "MDNORM"), written.map { it.first.tableName })
        assertEquals(listOf(listOf(5.0, 4.0), listOf(2.5, 2.0)), written[1].second.zAxis.map { it.toList() })
    }

    /** Idle reserve and anti-jerk stand on axes of their own, which stay; a count is 0.125 % here. */
    @Test
    fun `the idle reserve and the anti-jerk limits keep their Nm, to the nearest count`() {
        val own = listOf("KFMRES" to 0x600, "KFMRESK" to 0x700, "KFDMDARO" to 0x800, "KFDMDADP (AR 1DE1C)" to 0x900).map { (name, z) ->
            table(name, z + 0x10, z + 0x20, z) to Map3d(arrayOf(7.0, 20.0), arrayOf(720.0, 2000.0), arrayOf(arrayOf(1.0, 1.375), arrayOf(3.5, 0.0)))
        }
        val reference = assertNotNull(reference(400.0, tables + own))
        assertEquals("Written with it: KFMDS, KFMRES, KFMRESK, KFDMDARO and KFDMDADP × 0.625, MDNORM 600 → 960 Nm.", reference.toString())
        val written = reference.addTo(listOf(iopDefinition to iop))
        assertEquals(listOf("KFMIOP", "KFMDS") + own.map { it.first.tableName } + "MDNORM", written.map { it.first.tableName })
        // 0.625, 0.859 and 2.188 %: 5, 6.9 and 17.5 counts.
        for ((definition, map) in written.drop(2).dropLast(1)) {
            assertEquals(listOf(listOf(0.625, 0.875), listOf(2.25, 0.0)), map.zAxis.map { it.toList() }, definition.tableName)
            assertEquals(0 to 0, map.xAxis.size to map.yAxis.size, "${definition.tableName}: its axes are not written")
        }
    }

    @Test
    fun `MDNORM stops at what CAN carries`() {
        // 600 x 600/250 = 1440 Nm.
        val reference = assertNotNull(reference(600.0))
        assertEquals(1270.0, reference.mdnorm?.after)
        assertEquals("Written with it: KFMDS × 0.417, MDNORM 600 → 1270 Nm (CAN carries no more; the scale asks for 1440). Not in this definition: KFMRES, KFMRESK, KFDMDARO and KFDMDADP × 0.417.", reference.toString())
    }

    @Test
    fun `MDNORM goes to the nearest 10 Nm`() {
        // 600 x 344/250 = 825.6 Nm and 600 x 343/250 = 823.2 Nm.
        assertEquals(830.0, assertNotNull(reference(344.0)).mdnorm?.after)
        assertEquals(820.0, assertNotNull(reference(343.0)).mdnorm?.after)
    }

    @Test
    fun `the same scale leaves everything alone, and a definition without the maps says what is left to do`() {
        assertNull(reference(251.0))
        val without = assertNotNull(reference(400.0, tables.take(1)))
        assertEquals("Not in this definition: KFMDS, KFMRES, KFMRESK, KFDMDARO and KFDMDADP × 0.625, MDNORM ÷ 0.625.", without.toString())
        assertEquals(listOf("KFMIOP"), without.addTo(listOf(iopDefinition to iop)).map { it.first.tableName })
    }

    @Test
    fun `back on the old sensor both go back`() {
        val reference = assertNotNull(reference(156.25, listOf(iopDefinition to iop, norm(960.0))))
        assertEquals("Written with it: MDNORM 960 → 600 Nm. Not in this definition: KFMDS, KFMRES, KFMRESK, KFDMDARO and KFDMDADP × 1.600.", reference.toString())
    }
}
