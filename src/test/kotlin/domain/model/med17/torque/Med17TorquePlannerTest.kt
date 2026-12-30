package domain.model.med17.torque

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.platform.CalibrationPlatform
import domain.model.platform.PlatformPair
import domain.model.range.RangeSyntheticBin
import domain.model.sharedaxis.AxisFamilies
import domain.model.sharedaxis.DefinitionTables
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class Med17TorquePlannerTest {
    private val bin = RangeSyntheticBin()
    private val rpm = bin.axis("y", 0x30, listOf(2000, 4000))
    private val pedal = bin.axis("x", 0x40, listOf(0, 100))
    private val monitorRpm = bin.axis("x", 0x50, listOf(2000, 4000))
    private val monitorLoad = bin.axis("y", 0x60, listOf(100, 200))
    private val scalarX = bin.axis("x", 0x70, listOf(0))
    private val scalarY = bin.axis("y", 0x72, listOf(0))
    private val gateway = bin.gateway()

    private fun norm(file: Int = 500) {
        bin.map("MDNORM", 0x200, scalarX, scalarY, listOf(listOf(file / 10)), perCount = 10.0, unit = "Nm")
        bin.map("MoF_trqNorm_C", 0x202, scalarX, scalarY, listOf(listOf(file)), unit = "Nm")
        bin.map("MoX_trqNorm_C", 0x204, scalarX, scalarY, listOf(listOf(file)), unit = "Nm")
    }

    private fun request(name: String, address: Int, a: Int, b: Int) =
        bin.map(name, address, pedal, rpm, listOf(listOf(0, a), listOf(0, b)), unit = "Nm")

    @Test
    fun `normalization follows max load at a count all copies can store`() {
        norm()
        val copies = Med17TorqueMaps.normalization(bin.tables())
        assertEquals(590.0, Med17TorquePlanner.normalizationTarget(copies, 400.0, 470.0, gateway))
        assertEquals(440.0, Med17TorquePlanner.normalizationTarget(copies, 400.0, 350.0, gateway))
    }

    @Test
    fun `raises only limiting cells and scales every held driver pedal map`() {
        norm()
        val first = request("AccPed_trqEng1_MAP", 0x300, 380, 400)
        val second = request("AccPed_tqEngDO_MAP", 0x310, 420, 300)
        request("AccPed_trqEngClthPrtLim", 0x320, 500, 500)
        val limit = bin.map("KLMDMXNMOTVS[2]", 0x330, pedal, rpm, listOf(listOf(60, 110), listOf(95, 100)))
        bin.map("KFMDMAXNMOTVSS", 0x340, pedal, rpm, listOf(listOf(100, 120), listOf(100, 100)))
        val anotherLimit = bin.map("KFMDMAXNMOTVSS[1]", 0x350, pedal, rpm, listOf(listOf(70, 105), listOf(100, 100)))
        val plan = Med17TorquePlanner.followers(bin.tables(), null, 470.0, true, 590.0, 100.0, false, null, gateway)
        assertEquals(setOf(first.tableName, second.tableName), plan.pedals.map { it.first.tableName }.toSet())
        assertEquals(TorqueChange(420.0, 496.0), plan.fullPedal)
        assertArrayEquals(arrayOf(0.0, 448.0), plan.pedals.single { it.first == first }.second.zAxis.first())
        assertEquals(listOf(limit, anotherLimit), plan.limits.map { it.first })
        assertArrayEquals(arrayOf(100.0, 110.0), plan.limits.first().second.zAxis.first())
        assertArrayEquals(arrayOf(100.0, 105.0), plan.limits.last().second.zAxis.first())
        assertEquals(listOf(590.0, 590.0, 590.0), plan.normalization.map { it.second.zAxis.single().single() })
        val lowered = Med17TorquePlanner.followers(bin.tables(), null, 350.0, true, 440.0, 100.0, false, null, gateway)
        assertEquals(listOf(limit, anotherLimit), lowered.limits.map { it.first })
    }

    @Test
    fun `a matching companion definition can supply the monitor map on an active shared axis`() {
        val driver = request("AccPed_trqEng1_MAP", 0x300, 380, 400)
        val optimum = bin.map("KFMIW_UM", 0x320, monitorRpm, monitorLoad, listOf(listOf(20, 25), listOf(80, 90)))
        val shared = bin.map("KFZWW_UM", 0x340, monitorRpm, monitorLoad, listOf(listOf(30, 28), listOf(24, 22)))
        val all = bin.calibration()
        val other = DefinitionTables("companion", "companion.xdf", all.tables)
        val stock = PlatformPair(CalibrationPlatform.STOCK, CalibrationPlatform.STOCK)
        val withoutSharedAxis = all.tables.filter { it.first == driver }
        val withSharedAxis = all.tables.filter { it.first == driver || it.first == shared }
        fun setup(active: List<Pair<TableDefinition, Map3d>>, platform: PlatformPair = stock) = all.copy(
            tables = active, tableDefinitions = active.map { it.first }, platformPair = platform,
            axisFamilies = AxisFamilies(active, others = listOf(other)),
        )

        val anchored = Med17TorqueMonitorSource.find(setup(withSharedAxis))
        assertEquals(optimum, assertNotNull(anchored.extraSource).first)
        assertEquals(setOf(optimum, shared), anchored.families.on(monitorLoad).maps.map { it.definition }.toSet())
        assertNull(Med17TorqueMonitorSource.find(setup(withoutSharedAxis)).optimum)

        val ds1 = stock.copy(binary = CalibrationPlatform.MED17_DS1)
        val alternate = Med17TorqueMonitorSource.find(setup(withoutSharedAxis, ds1))
        assertEquals(optimum, assertNotNull(alternate.optimum).first)
        assertEquals(setOf(optimum, shared), alternate.families.on(monitorLoad).maps.map { it.definition }.toSet())
    }

    @Test
    fun `delayed monitor tick infers its original normalization without reading higher pedal modes`() {
        norm(file = 590)
        request("AccPed_trqEng1_MAP", 0x300, 448, 472)
        request("AccPed_trqEng4_MAP", 0x310, 660, 700)
        val driverMonitor = request("MoX_trqEngAPP_MAP", 0x320, 380, 400)
        val otherMonitor = request("MoF_trqEngAPP_1_MAP", 0x330, 380, 400)
        val maximum = bin.map("MoX_trqEngAPPMax_C", 0x340, scalarX, scalarY, listOf(listOf(400)))
        val secondMaximum = bin.map("MoF_trqEngAPPMax_C", 0x342, scalarX, scalarY, listOf(listOf(400)))
        bin.map("MoX_trqOfsred_CUR", 0x344, scalarX, scalarY, listOf(listOf(20)))
        val optimum = bin.map("KFMIW_UM", 0x350, monitorRpm, monitorLoad, listOf(listOf(20, 25), listOf(80, 90)))
        val tables = bin.tables()
        val kfmiop = Map3d(arrayOf(100.0, 300.0), arrayOf(2000.0, 4000.0), arrayOf(arrayOf(30.0, 70.0), arrayOf(35.0, 80.0)))
        assertEquals(500.0, Med17TorquePlanner.monitorNormalization(tables, gateway))
        val unticked = Med17TorquePlanner.followers(tables, kfmiop, 300.0, false, 590.0, null, false, null, gateway)
        assertTrue(unticked.writes.isEmpty())
        assertEquals(TorqueChange(400.0, 400.0), unticked.monitorMaximum)
        assertEquals(TorqueChange(700.0, 700.0), unticked.fullPedal)
        val ticked = Med17TorquePlanner.followers(tables, kfmiop, 300.0, false, 590.0, null, true,
            tables.single { it.first == optimum }, gateway)
        assertEquals(setOf(driverMonitor, otherMonitor, maximum, secondMaximum, optimum), ticked.monitor.map { it.first }.toSet())
        assertEquals(TorqueChange(400.0, 472.0), ticked.monitorMaximum)
        val copied = ticked.monitor.single { it.first == optimum }.second
        assertArrayEquals(arrayOf(150.0, 300.0), copied.yAxis)
        assertArrayEquals(arrayOf(40.0, 46.0), copied.zAxis.first())
        assertArrayEquals(arrayOf(70.0, 80.0), copied.zAxis.last())
        assertFalse(ticked.missing.contains("KFMIW_UM"))
    }

    @Test
    fun `refuses a driver pedal map above its encoding maximum`() {
        norm()
        request("AccPed_trqEng1_MAP", 0x300, 32767, 32000)
        val error = assertThrows<IllegalArgumentException> {
            Med17TorquePlanner.followers(bin.tables(), null, 470.0, true, 590.0, null, false, null, gateway)
        }
        assertTrue(error.message.orEmpty().startsWith("Refusing to write 'AccPed_trqEng1_MAP'"))
    }

    @Test
    fun `full definition axis views do not count as torque monitor pedal maps`() {
        norm()
        request("AccPed_trqEng1_MAP", 0x300, 400, 400)
        val view = bin.map("MoF_trqEngAPP_0_MAP  x MoF_rAPP(%)", 0x310, pedal, scalarY,
            listOf(listOf(0, 100)), unit = "%")
        val cells = request("MoF_trqEngAPP_0_MAP", 0x320, 400, 400)
        val plan = Med17TorquePlanner.followers(bin.tables(), null, 235.0, true, 590.0, null, true, null, gateway)
        assertEquals(listOf(cells), plan.monitor.map { it.first }, "pedal axis ${view.zAxis.address} must not be scaled")
    }

    @Test
    fun `refuses a monitor maximum above its encoding maximum`() {
        norm()
        request("AccPed_trqEng1_MAP", 0x300, 400, 400)
        request("MoX_trqEngAPP_MAP", 0x320, 400, 400)
        bin.map("MoF_trqEngAPPMax_C", 0x340, scalarX, scalarY, listOf(listOf(32767)))
        val error = assertThrows<IllegalArgumentException> {
            Med17TorquePlanner.followers(bin.tables(), null, 470.0, true, 590.0, null, true, null, gateway)
        }
        assertTrue(error.message.orEmpty().startsWith("Refusing to write 'MoF_trqEngAPPMax_C'"))
    }
}
