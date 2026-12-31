package domain.model.intaketemp

import data.model.EcuPlatform
import data.contract.LogHeaderConfig
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.boostrequest.axis
import domain.model.boostrequest.writerStorage
import domain.model.simulator.plant.EngineLogSample
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** MED17 Intake Temp on synthetic maps laid out as the definitions name them. */
class Med17IntakeTempTest {

    private var address = 0x1000
    private fun next(cells: Int): Int = address.also { address += cells * 2 }

    private fun curve(values: DoubleArray = doubleArrayOf(0.0, 0.0, 0.0, 2.0)) = TableDefinition(
        "Correction of I-limitation LDR PID controller", "LDIATA tans(Grad C) vs - = %",
        null, null, axis(next(4), "%", "X*0.01220703125-200", rows = 1, columns = 4),
    ) to Map3d(arrayOf(-30.0, 0.0, 20.0, 40.0), arrayOf(0.0), arrayOf(values.toTypedArray()))

    private fun outsideAir() = TableDefinition(
        "Limitation of I-component by ambient temperature",
        "BstCtl_rIntglLimAmbT_M tumg(Grad C) vs nmot(1/min) = %",
        null, null, axis(next(4), "%", "X*0.01220703125-200", rows = 2, columns = 2),
    ) to Map3d(arrayOf(-15.0, 30.0), arrayOf(3000.0, 6000.0), Array(2) { arrayOf(-2.0, 1.0) })

    private fun load(name: String, description: String) = TableDefinition(
        name, "$description nmot_w(1/min) vs tarlx(Grad C) = %",
        null, null, axis(next(4), "%", "X*0.0234375", rows = 2, columns = 2),
    ) to Map3d(arrayOf(2000.0, 4000.0), arrayOf(20.0, 80.0), Array(2) { arrayOf(210.0, 210.0) })

    private fun switched(): List<Pair<TableDefinition, Map3d>> = buildList {
        add(curve())
        add(outsideAir())
        for (switch in 0..9) for (fuel in listOf("Gasoline", "Ethanol")) {
            add(load("Max filling $fuel $switch", "KFRLXTSRN $fuel $switch"))
        }
    }

    private fun stock() = listOf(curve(), outsideAir(), load("Max filling", "KFRLXTSRN"))

    private fun sample(
        duty: Double,
        iatC: Double,
        actual: Double = 2200.0,
        requested: Double = 2200.0,
        throttle: Double = 99.0,
    ) = IntakeTempRow(
        "tune", "log",
        EngineLogSample(
            timeSec = 0.0, rpm = 4000.0, throttlePct = throttle, baroMbar = 1000.0, iatC = iatC,
            requestedMapMbar = requested, actualMapMbar = actual, wgdcPct = duty,
        ),
    )

    private val logged = listOf(sample(60.0, 20.0), sample(60.0, 20.0), sample(60.0, 20.0))

    private fun propose(
        tables: List<Pair<TableDefinition, Map3d>>,
        rows: List<IntakeTempRow> = logged,
        typed: Med17IntakeTyped = Med17IntakeTyped(),
        picked: Int = 0,
        all: Boolean = false,
    ) = Med17IntakeTemp.propose(Med17IntakeTemp.resolve(tables), rows, typed, picked, all, writerStorage)

    private val step = 0.01220703125

    @Test
    fun `below 20 degrees LDIATA comes down by what the duty on target is worth, warmer stays`() {
        val proposal = propose(stock())
        val curve = assertNotNull(proposal.ldiata).proposed.zAxis[0]

        // 60 % x (sqrt(293.15 / 243.15) - 1) = 5.88 and 60 % x (sqrt(293.15 / 273.15) - 1) = 2.16.
        assertEquals(-5.8801, curve[0], step)
        assertEquals(-2.1576, curve[1], step)
        assertEquals(0.0, curve[2], 1e-9)
        assertEquals(2.0, curve[3], 1e-9)
        assertEquals(listOf("LDIATA"), proposal.changedNames)
    }

    @Test
    fun `the cold cells start from the first breakpoint at or above 20 degrees, so writing twice changes nothing`() {
        val tables = listOf(curve(doubleArrayOf(0.0, 0.0, 3.0, 2.0)))
        val first = propose(tables)
        assertEquals(3.0 - 5.8801, first.ldiata!!.proposed.zAxis[0][0], step)

        val written = listOf(tables.single().first to first.ldiata!!.proposed)
        assertTrue(propose(written).writes.isEmpty())
    }

    @Test
    fun `the reduction stops at 15 percent duty`() {
        val curve = propose(stock(), rows = listOf(sample(200.0, 20.0))).ldiata!!.proposed.zAxis[0]

        assertEquals(-15.0, curve[0], step)
    }

    @Test
    fun `the duty on target is read at full pedal on the requested boost, as it would be at 20 degrees`() {
        // 55 % at -10 degrees is 55 x sqrt(293.15 / 263.15) = 58.05 % at 20.
        assertEquals(58.0505, assertNotNull(Med17IntakeTemp.dutyOnTarget(listOf(sample(55.0, -10.0)))), 0.001)
        assertNull(Med17IntakeTemp.dutyOnTarget(listOf(sample(55.0, 20.0, actual = 2050.0))), "off the request")
        assertNull(Med17IntakeTemp.dutyOnTarget(listOf(sample(55.0, 20.0, throttle = 40.0))), "part pedal")
    }

    @Test
    fun `without a log on target LDIATA stays and nothing is written`() {
        val proposal = propose(stock(), rows = emptyList())

        assertTrue(proposal.writes.isEmpty())
        assertEquals("No log holds the boost on target, so LDIATA stays.", proposal.ldiata!!.note)
    }

    private val typedLoad = Med17IntakeTyped(load = mapOf(0 to mapOf((80.0 to 4000.0) to 180.0)))
    private val typedOffset = typedLoad.copy(outsideAir = mapOf((-15.0 to 6000.0) to -4.0))

    @Test
    fun `a switched file writes one map, then three, then four`() {
        assertEquals(1, propose(switched()).writes.size)
        assertEquals(3, propose(switched(), typed = typedLoad).writes.size)
        val all = propose(switched(), typed = typedOffset)
        assertEquals(4, all.writes.size)
        assertEquals(listOf("LDIATA", "I-limit by outside air", "Load limit"), all.changedNames)
    }

    @Test
    fun `a stock file writes one map, then two, then three`() {
        assertEquals(1, propose(stock()).writes.size)
        assertEquals(2, propose(stock(), typed = typedLoad).writes.size)
        assertEquals(3, propose(stock(), typed = typedOffset, all = true).writes.size)
    }

    @Test
    fun `a typed load cell goes to both fuels and, when asked, to all ten switches`() {
        val one = propose(switched(), rows = emptyList(), typed = typedLoad)
        assertEquals(listOf("Max filling Gasoline 0", "Max filling Ethanol 0"), one.writes.map { it.first.tableName })
        one.writes.forEach { (_, map) ->
            assertEquals(180.0, map.zAxis[1][1], 0.02)
            assertEquals(210.0, map.zAxis[1][0], 0.02)
            assertEquals(210.0, map.zAxis[0][1], 0.02)
        }

        assertEquals(20, propose(switched(), rows = emptyList(), typed = typedLoad, all = true).writes.size)
    }

    @Test
    fun `a typed value the table cannot store is refused, not clamped`() {
        val proposal = propose(
            stock(), rows = emptyList(), typed = Med17IntakeTyped(outsideAir = mapOf((-15.0 to 3000.0) to 700.0))
        )

        assertTrue("not 700" in assertNotNull(proposal.refusal), proposal.refusal)
    }

    @Test
    fun `without a file boost the chart's curve runs through what the logs made at 4000 rpm, the speed it is drawn for`() {
        fun row(rpm: Double, boost: Double) = IntakeTempRow(
            "tune", "log",
            EngineLogSample(
                timeSec = 0.0, rpm = rpm, throttlePct = 99.0, baroMbar = 1000.0, iatC = 20.0,
                actualMapMbar = 1000.0 + boost,
            ),
        )
        val rows = listOf(row(4000.0, 1200.0)) + List(4) { row(6000.0, 2500.0) }

        val chart = IntakeTempCalibrator.boostVsIatChart(rows)

        assertEquals(1200.0, assertNotNull(chart.referenceBoostMbar), 1e-9)
    }

    @Test
    fun `an MxT Logger MED17 log is read by its own signal names`(@TempDir dir: File) {
        val log = File(dir, "med17.csv")
        log.writeText(
            listOf(
                "; MxT Logger Export",
                "TIME,nmot_w,wdkba,pu_w,tans,pvds_w,pvdg1_w,ldtvm",
                "0.0,4000,99,990,5,2300,2290,62",
                "0.1,4050,99,990,5,2300,2295,63",
            ).joinToString("\n") + "\n"
        )

        val samples = IntakeTempLogs.load(listOf(log), EcuPlatform.MED17, { false }, LogHeaderConfig.DEFAULT).map { it.sample }

        assertEquals(listOf(62.0, 63.0), samples.map { it.wgdcPct })
        assertEquals(listOf(2290.0, 2295.0), samples.map { it.actualMapMbar })
        assertEquals(listOf(990.0, 990.0), samples.map { it.baroMbar })
    }
}
