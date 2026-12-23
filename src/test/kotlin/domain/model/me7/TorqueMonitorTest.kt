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

    @Test
    fun `maps on other breakpoints are not compared`() {
        val moved = map("KFMPED_UM", speeds, listOf(0.8, 1.2, 2.5), listOf(1.0, 1.0, 1.0), listOf(1.0, 1.0, 1.0), listOf(1.0, 1.0, 1.0))
        assertTrue(check(request, offset, moved, monitorTolerance).values.all { it.changedCells == 0 })
        assertTrue(check().isEmpty())
    }
}
