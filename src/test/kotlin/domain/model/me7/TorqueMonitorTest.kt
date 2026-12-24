package domain.model.me7

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Small maps with round numbers, so every expected torque is worked out by hand beside the test. */
class TorqueMonitorTest {

    private fun axis(name: String) = AxisDefinition(name, 0, 0x100, 8, 8, 1, 8, "%", "X", "X", emptyList())
    private fun map(name: String, x: List<Int>, y: List<Double>, vararg rows: List<Double>) =
        TableDefinition(name, "", axis("x"), axis("y"), axis("z")) to
            Map3d(x.map { it.toDouble() }.toTypedArray(), y.toTypedArray(), Array(rows.size) { rows[it].toTypedArray() })
    private fun Pair<TableDefinition, Map3d>.turned() = first to Map3d(
        second.yAxis, second.xAxis, Array(second.xAxis.size) { c -> Array(second.yAxis.size) { r -> second.zAxis[r][c] } }
    )
    private fun rows(m: Map3d) = m.zAxis.map { it.toList() }

    /** Load on x, engine speed on y, as the page normalises it. */
    private val kfmiop = Map3d(arrayOf(10.0, 100.0, 200.0), arrayOf(1000.0, 3000.0), arrayOf(arrayOf(5.0, 50.0, 70.0), arrayOf(6.0, 60.0, 90.0)))
    private val speeds = listOf(1000, 2000, 3000)
    private val loads = listOf(10.0, 150.0, 200.0)
    /** At 150 %: (50+70)/2 and (60+90)/2; at 2000 rpm: halfway between the rows. */
    private val fits = arrayOf(listOf(5.0, 5.5, 6.0), listOf(60.0, 67.5, 75.0), listOf(70.0, 80.0, 90.0))

    private fun check(vararg tables: Pair<TableDefinition, Map3d>, max: Double = 99.6) =
        TorqueMonitor.check(kfmiop, tables.toList()) { max }.associateBy { it.map }

    @Test
    fun `KFMI_UM that copies KFMIOP is left alone, also within the 0,7 percent stock is off by`() {
        val near = map("KFMI_UM", speeds, loads, listOf(5.0, 5.5, 6.7), listOf(59.3, 67.5, 75.0), listOf(70.0, 80.0, 90.0))
        val found = check(near).getValue(MonitorMap.KFMI_UM)
        assertEquals(0, found.changedCells)
        assertNull(found.note)
        assertEquals(rows(near.second), rows(found.proposed))
    }

    @Test
    fun `KFMI_UM on the old torque scale takes KFMIOP's torque at its own breakpoints`() {
        val old = map("KFMI_UM", speeds, loads, listOf(6.5, 5.5, 6.0), listOf(75.0, 84.0, 93.0), listOf(87.0, 95.0, 99.6))
        for (table in listOf(old, old.turned())) {
            val found = check(table).getValue(MonitorMap.KFMI_UM)
            val shown = if (table === old) rows(found.proposed) else rows((table.first to found.proposed).turned().second)
            assertEquals(fits.toList(), shown)
            assertEquals(7, found.changedCells)
            assertEquals("KFMI_UM reads up to 18.0 % more torque than KFMIOP.", found.note)
        }
    }

    @Test
    fun `KFMI_UM never gets more than its cells can hold, and the map of that exact name is the one`() {
        val low = map("KFMI_UM", speeds, loads, listOf(5.0, 5.5, 6.0), listOf(60.0, 67.5, 75.0), listOf(70.0, 80.0, 60.0))
        val decoy = map("KFMI_UM_TRANSPOSE", speeds, loads, *fits)
        val found = check(decoy, low, max = 85.0).getValue(MonitorMap.KFMI_UM)
        assertEquals("KFMI_UM", found.definition.tableName)
        assertEquals(85.0, found.proposed.zAxis[2][2])
        assertEquals("KFMI_UM reads up to 25.0 % less torque than KFMIOP.", found.note)
    }

    private val pedal = listOf(0.0, 30.0, 60.0)
    private val volts = listOf(0.8, 1.65, 2.5)
    private val torque = listOf(10.0, 50.0, 90.0)
    private val monitorPedal = map("KFMPED_UM", speeds, volts, listOf(8.0, 5.0, 4.0), listOf(50.0, 40.0, 30.0), listOf(99.6, 99.6, 99.6))
    private val monitorTolerance = map("KFMDZOF_UM", listOf(1000, 2500, 6520), torque, listOf(12.0, 12.0, 12.0), listOf(12.0, 12.0, 20.0), listOf(99.6, 99.6, 99.6))
    private val request = map("KFMIZUFIL", speeds, pedal, listOf(8.0, 5.0, 4.0), listOf(50.0, 40.0, 30.0), listOf(99.6, 99.6, 99.6))
    private val offset = map("KFMIZUOF", speeds, torque, listOf(0.0, 0.0, 0.0), listOf(0.0, 0.0, 0.0), listOf(30.0, 30.0, 30.0))

    @Test
    fun `a request limit within the monitor's stays`() {
        // 40 % at 30 % pedal and 2000 rpm may go to 40 + 12: 45 is still below it.
        request.second.zAxis[1][1] = 45.0
        val found = check(request, offset, monitorPedal, monitorTolerance)
        assertTrue(found.values.all { it.changedCells == 0 && it.note == null }, "${found.values.map { it.note }}")
    }

    @Test
    fun `an opened request limit goes back to the monitor's own values`() {
        val open = List(3) { listOf(99.6, 99.6, 99.6) }.toTypedArray()
        val found = check(map("KFMIZUFIL", speeds, pedal, *open), map("KFMIZUOF", speeds, torque, *open), monitorPedal, monitorTolerance)
        assertEquals(rows(monitorPedal.second), rows(found.getValue(MonitorMap.KFMIZUFIL).proposed))
        assertEquals(6, found.getValue(MonitorMap.KFMIZUFIL).changedCells)
        assertEquals("KFMIZUFIL allows more torque than the monitor's KFMPED_UM.", found.getValue(MonitorMap.KFMIZUFIL).note)
        assertEquals(rows(monitorTolerance.second), rows(found.getValue(MonitorMap.KFMIZUOF).proposed))
        assertEquals("KFMIZUOF allows more torque than the monitor's KFMDZOF_UM.", found.getValue(MonitorMap.KFMIZUOF).note)
    }

    @Test
    fun `a full-pedal row below KFMIOP is raised, but not past the monitor's`() {
        request.second.zAxis[2] = arrayOf(60.0, 95.0, 80.0)
        val alone = check(request).getValue(MonitorMap.KFMIZUFIL)
        // KFMIOP's peaks are 70, 80 and 90 %, and the raised row stands 2 % above them.
        assertEquals(listOf(72.0, 95.0, 92.0), alone.proposed.zAxis[2].toList())
        assertEquals("KFMIZUFIL holds full-pedal torque below KFMIOP. The definition has no monitor limit to compare it with.", alone.note)
        monitorPedal.second.zAxis[2] = arrayOf(65.0, 99.6, 99.6)
        val compared = check(request, offset, monitorPedal, monitorTolerance).getValue(MonitorMap.KFMIZUFIL)
        assertEquals(listOf(65.0, 95.0, 92.0), compared.proposed.zAxis[2].toList())
        assertEquals("KFMIZUFIL holds full-pedal torque below KFMIOP.", compared.note)
    }

    // KFZWOP and KFZWOP2 at 10, 100 and 200 % load. At 150 %: 1000 rpm (20+12)/2 = 16 and (22+10)/2 = 16, 3000 rpm 24 and 21.
    private val rest = Map3d(arrayOf(10.0, 100.0, 200.0), arrayOf(1000.0, 3000.0), arrayOf(arrayOf(39.0, 20.0, 12.0), arrayOf(48.0, 28.0, 20.0)))
    private val switched = Map3d(arrayOf(10.0, 100.0, 200.0), arrayOf(1000.0, 3000.0), arrayOf(arrayOf(36.0, 22.0, 10.0), arrayOf(51.0, 26.0, 16.0)))
    private fun timing(table: Pair<TableDefinition, Map3d>, vararg optimal: Map3d = arrayOf(rest, switched)) = TorqueMonitor.timing(optimal.toList(), listOf(table))!!

    @Test
    fun `KFZW_UM within stock's distance of the higher optimal timing is left alone`() {
        val stock = map("KFZW_UM", speeds, loads, listOf(38.25, 45.0, 54.0), listOf(16.5, 20.25, 24.0), listOf(12.0, 18.0, 24.0))
        val found = timing(stock)
        assertEquals(MonitorMap.KFZW_UM to 0, found.map to found.changedCells, "${found.note}")
        assertNull(found.note)
    }

    @Test
    fun `KFZW_UM takes the higher of both optimal timings, rounded up to a count`() {
        // At 2000 rpm: (39+51)/2 is not it: each map is read by itself, 43.5 and 43.5; 150 %: 20 and 18.5; 200 %: 16 and 13.
        val old = map("KFZW_UM", speeds, loads, listOf(30.0, 30.0, 60.0), listOf(9.0, 9.0, 9.0), listOf(9.0, 9.0, 9.0))
        for (table in listOf(old, old.turned())) {
            val found = timing(table)
            val shown = if (table === old) rows(found.proposed) else rows((table.first to found.proposed).turned().second)
            assertEquals(listOf(listOf(39.0, 43.5, 51.0), listOf(16.5, 20.25, 24.0), listOf(12.0, 16.5, 20.25)), shown)
            assertEquals(9 to "KFZW_UM is up to 15.0° below optimal timing.", found.changedCells to found.note)
        }
        val high = timing(map("KFZW_UM", speeds, loads, listOf(39.0, 43.5, 51.0), listOf(16.5, 20.25, 30.0), listOf(12.0, 16.5, 20.25)))
        assertEquals(1 to "KFZW_UM is up to 6.0° above optimal timing.", high.changedCells to high.note)
        assertEquals(24.0, high.proposed.zAxis[1][2])
    }

    @Test
    fun `KFZW_UM follows KFZWOP alone where there is no KFZWOP2, and needs a table and an optimal timing`() {
        val table = map("KFZW_UM", speeds, loads, listOf(39.0, 43.5, 48.0), listOf(16.5, 20.25, 24.0), listOf(12.0, 16.5, 20.25))
        assertEquals(0, timing(table, rest).changedCells)
        assertEquals(1, timing(table).changedCells, "KFZWOP2 asks for 51 at 10 % and 3000 rpm")
        assertNull(TorqueMonitor.timing(listOf(rest), listOf(map("KFMI_UM", speeds, loads, *fits))))
        assertNull(TorqueMonitor.timing(emptyList(), listOf(table)))
    }

    @Test
    fun `maps on other breakpoints are not compared`() {
        val moved = map("KFMPED_UM", speeds, listOf(0.8, 1.2, 2.5), listOf(1.0, 1.0, 1.0), listOf(1.0, 1.0, 1.0), listOf(1.0, 1.0, 1.0))
        assertTrue(check(request, offset, moved, monitorTolerance).values.all { it.changedCells == 0 })
        assertTrue(check().isEmpty())
    }
}
