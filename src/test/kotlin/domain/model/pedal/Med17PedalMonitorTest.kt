package domain.model.pedal

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import kotlin.math.round
import kotlin.test.Test
import kotlin.test.assertEquals

/** Small hand-made pedal maps in whole Nm: rows are pedal positions, columns engine speeds. */
class Med17PedalMonitorTest {
    private val rpm = arrayOf(2000.0, 4000.0)
    private val pedal = arrayOf(0.0, 50.0, 100.0)
    private fun map(half: Double, full: Double) = Map3d(rpm, pedal, arrayOf(arrayOf(0.0, 0.0), arrayOf(half, half), arrayOf(full, full)))

    private var address = 0
    private fun definition(name: String, rows: Int = 3, columns: Int = 2) = TableDefinition(
        name, "", null, null,
        AxisDefinition("z", 0, address++ * 0x100, 1, 16, rows, columns, "Nm", "X", "X", emptyList()),
    )

    private val extended = definition("MoX_trqEngAPP_MAP") to map(100.0, 250.0)
    private val variants = (0..2).map { definition("MoF_trqEngAPP_${it}_MAP") to map(100.0, 250.0) }
    private val maxima = listOf("MoF_trqEngAPPMax_C", "MoX_trqEngAPPMax_C").map {
        definition(it, 1, 1) to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(250.0)))
    }
    private val tables = listOf(extended) + variants + maxima

    /** Two driver maps: one asks for more at half pedal, the other at full. */
    private val driver = listOf(map(100.0, 200.0), map(60.0, 250.0))

    private fun propose(
        now: List<Map3d>,
        reference: List<Map3d>? = driver,
        ticked: Boolean = false,
        held: List<Pair<TableDefinition, Map3d>> = tables,
    ) = Med17PedalMonitor.propose(Med17PedalMonitor.maps(held), now, driver, reference, ticked) { _, value -> round(value) }

    @Test
    fun `untouched driver maps ask for nothing`() {
        val proposal = propose(driver)
        assertEquals(0, proposal.points)
        assertEquals(emptyList(), proposal.writes)
    }

    @Test
    fun `a map raised under what another one already asks there raises nothing`() {
        // The second map's half pedal goes from 60 to 90 Nm, the first already asks for 100 there.
        val proposal = propose(listOf(driver[0], map(90.0, 250.0)))
        assertEquals(0, proposal.points)
    }

    @Test
    fun `lowered driver maps lower nothing`() {
        val proposal = propose(listOf(map(50.0, 100.0), map(30.0, 120.0)))
        assertEquals(0, proposal.points)
        assertEquals(emptyList(), proposal.writes)
    }

    @Test
    fun `a raise at half pedal raises level 1 and every level 2 variant, and no maximum`() {
        val proposal = propose(listOf(map(130.0, 200.0), driver[1]))
        assertEquals(
            listOf("MoX_trqEngAPP_MAP", "MoF_trqEngAPP_0_MAP", "MoF_trqEngAPP_1_MAP", "MoF_trqEngAPP_2_MAP"),
            proposal.writes.map { it.first.tableName },
        )
        for ((_, written) in proposal.writes) {
            assertEquals(listOf(130.0, 130.0), written.zAxis[1].toList())
            assertEquals(listOf(250.0, 250.0), written.zAxis[2].toList())
        }
        assertEquals(8, proposal.points)
    }

    @Test
    fun `past the stored maximum both maxima follow the extended monitor's full pedal`() {
        val proposal = propose(listOf(driver[0], map(60.0, 280.0)))
        val written = proposal.writes.associate { it.first.tableName to it.second }
        assertEquals(280.0, written.getValue("MoF_trqEngAPPMax_C").zAxis[0][0])
        assertEquals(280.0, written.getValue("MoX_trqEngAPPMax_C").zAxis[0][0])
        // Two cells in each of the four maps and the two maxima.
        assertEquals(10, proposal.points)
        assertEquals(emptyList(), proposal.maximaBehind)
    }

    @Test
    fun `a maximum stored in coarser steps is rounded up to hold the full pedal`() {
        val coarse = tables.map { (held, map) ->
            if ("Max_C" !in held.tableName) held to map
            else held.copy(zAxis = held.zAxis.copy(equation = "16*X")) to map
        }
        // 274 Nm lies nearer 272 than 288: the maximum may not end under the full pedal.
        val proposal = Med17PedalMonitor.propose(
            Med17PedalMonitor.maps(coarse), listOf(driver[0], map(60.0, 274.0)), driver, driver, false,
        ) { held, value -> if ("Max_C" in held.tableName) round(value / 16.0) * 16.0 else round(value) }
        val written = proposal.writes.associate { it.first.tableName to it.second }
        assertEquals(288.0, written.getValue("MoF_trqEngAPPMax_C").zAxis[0][0])
        assertEquals(288.0, written.getValue("MoX_trqEngAPPMax_C").zAxis[0][0])
    }

    @Test
    fun `a maximum already above the raise is left, and a missing one is named`() {
        val high = tables.map { (definition, map) ->
            definition to if (definition.tableName == "MoF_trqEngAPPMax_C") Map3d(map.xAxis, map.yAxis, arrayOf(arrayOf(400.0))) else map
        }.filter { it.first.tableName != "MoX_trqEngAPPMax_C" }
        val proposal = propose(listOf(driver[0], map(60.0, 280.0)), held = high)
        assertEquals(4, proposal.writes.size)
        assertEquals(listOf("MoX_trqEngAPPMax_C"), proposal.maximaBehind)
    }

    @Test
    fun `sport factors that hold the raised monitor under the pedal maps are counted`() {
        val withSport = tables + (definition("MoF_facSprtMode0_MAP") to
            Map3d(rpm, pedal, arrayOf(arrayOf(1.0, 1.0), arrayOf(0.9, 0.9), arrayOf(1.0, 1.0))))
        // 0.9 of the raised 130 is 117: two cells in each of the three level 2 variants.
        assertEquals(6, propose(listOf(map(130.0, 200.0), driver[1]), ticked = true, held = withSport).sportCapped)
        assertEquals(0, propose(driver, ticked = true, held = withSport).sportCapped)
    }

    @Test
    fun `sport mode holds a raise above the maximum even where the factor is one`() {
        val withSport = tables + (definition("MoF_facSprtMode0_MAP") to
            Map3d(rpm, pedal, arrayOf(arrayOf(1.0, 1.0), arrayOf(1.0, 1.0), arrayOf(1.0, 1.0))))
        // 270 Nm at half pedal passes the stored 250 while full pedal stays at 250, so no maximum follows. Two cells in
        // each of the four maps: level 1 has its maximum and no factor, level 2 both.
        val proposal = propose(listOf(map(270.0, 200.0), driver[1]), ticked = true, held = withSport)
        assertEquals(8, proposal.sportCapped)
        assertEquals(4, proposal.writes.size)
    }

    @Test
    fun `a monitor whose last pedal point lies short of 100 percent is held to what is asked at 100`() {
        val short = arrayOf(0.0, 50.0, 99.0)
        val monitor = listOf(definition("MoX_trqEngAPP_MAP") to Map3d(rpm, short, arrayOf(arrayOf(0.0, 0.0), arrayOf(100.0, 100.0), arrayOf(150.0, 150.0))))
        // The stored monitor is far under the driver maps' 250 Nm already. The second map's half pedal goes from 60 to
        // 90 Nm, under what the first asks there: at 99 % it moves what is asked by under 1 Nm, and at 100 % not at all.
        val proposal = propose(listOf(driver[0], map(90.0, 250.0)), held = monitor + maxima)
        assertEquals(emptyList(), proposal.writes)
        assertEquals(0, proposal.points)
    }

    @Test
    fun `without a reference the raise is measured from the file and no sport factor is counted`() {
        val proposal = propose(listOf(map(130.0, 200.0), driver[1]), reference = null)
        assertEquals(8, proposal.points)
        assertEquals(0, proposal.sportCapped)
    }
}
