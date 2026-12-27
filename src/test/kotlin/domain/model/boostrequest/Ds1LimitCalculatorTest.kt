package domain.model.boostrequest

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The switched DS1 limits on synthetic maps laid out as the definitions name them. */
class Ds1LimitCalculatorTest {

    private val rpm = arrayOf(2000.0, 4000.0, 6000.0)
    private val pu = arrayOf(700.0, 960.0, 1020.0)
    private val intake = arrayOf(20.0, 60.0)
    private var address = 0x1000

    private fun next(cells: Int): Int = address.also { address += cells * 2 }

    private fun boostTable(fuel: String, switch: Int, ratio: Double): Pair<TableDefinition, Map3d> {
        val definition = TableDefinition(
            "Compression ratio to prot against overspd of turbo $fuel $switch",
            "KFVNTUXS $fuel $switch pu_w(hPa) vs nmot_w(1/min) = --",
            null, null, axis(next(9), "--", "X*0.0001220703125", rows = 3, columns = 3),
        )
        return definition to Map3d(pu, rpm, Array(3) { Array(3) { ratio } })
    }

    private fun loadTable(fuel: String, switch: Int, load: Double): Pair<TableDefinition, Map3d> {
        val definition = TableDefinition(
            "Limit of max tgt air filling dep on the intake man temp $fuel $switch",
            "KFRLXTSRN $fuel $switch nmot_w(1/min) vs tarlx(Grad C) = %",
            null, null, axis(next(6), "%", "X*0.0234375", rows = 2, columns = 3),
        )
        return definition to Map3d(rpm, intake, Array(2) { Array(3) { load } })
    }

    private fun ceiling(mbar: Double): Pair<TableDefinition, Map3d> = TableDefinition(
        "Abs max boost pres or intake man pres", "PVDSRXABS hPa",
        null, null, axis(0x8000, "hPa", "X*0.078125", rows = 1, columns = 1),
    ) to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(mbar)))

    private fun tables(switches: IntRange = 0..9, ceilingMbar: Double = 3000.0) = buildList {
        for (switch in switches) for (fuel in listOf("Gasoline", "Ethanol")) {
            add(boostTable(fuel, switch, 2.25))
            add(loadTable(fuel, switch, 210.0))
        }
        add(ceiling(ceilingMbar))
    }

    private val conditions = Ds1Conditions(baroMbar = 960.0, fupsrls = 0.10, pbrintsMbar = 100.0)

    private fun propose(
        tables: List<Pair<TableDefinition, Map3d>>,
        edits: Ds1SwitchEdits,
        picked: Int = 2,
        all: Boolean = false,
        ceiling: Double? = null,
    ) = Ds1LimitCalculator.propose(
        Ds1LimitFile.resolve(tables), picked, edits, ceiling, all, conditions, writerStorage
    )

    private fun names(proposal: Ds1Proposal) = proposal.writes.map { it.first.tableName }

    @Test
    fun `boost is written as a ratio over every ambient pressure of the edited engine speed, for both fuels`() {
        val proposal = propose(tables(), Ds1SwitchEdits(boost = mapOf(4000.0 to 2400.0)))

        assertEquals(
            listOf(
                "Compression ratio to prot against overspd of turbo Gasoline 2",
                "Compression ratio to prot against overspd of turbo Ethanol 2",
            ),
            names(proposal)
        )
        proposal.writes.forEach { (_, map) ->
            assertEquals(listOf(2.5, 2.5, 2.5), map.zAxis[1].toList())
            assertEquals(listOf(2.25, 2.25, 2.25), map.zAxis[0].toList())
        }
    }

    @Test
    fun `load is the boost less the offset times the slope, and marks a load limit below it`() {
        // (2400 - 100) * 0.10 = 230 % against a limit of 210 %.
        val proposal = propose(tables(), Ds1SwitchEdits(boost = mapOf(4000.0 to 2400.0)))

        assertEquals(230.0, assertNotNull(conditions.loadAt(2400.0)), 1e-9)
        val gasoline = proposal.fuels.first()
        assertTrue(0 to 1 in gasoline.cappingLoads && 1 to 1 in gasoline.cappingLoads)
        assertTrue(0 to 0 !in gasoline.cappingLoads)

        val lifted = propose(
            tables(), Ds1SwitchEdits(mapOf(4000.0 to 2400.0), mapOf((20.0 to 4000.0) to 240.0))
        ).fuels.first()
        assertTrue(0 to 1 !in lifted.cappingLoads && 1 to 1 in lifted.cappingLoads)
    }

    @Test
    fun `typing the boost gasoline shows leaves gasoline as stored and writes it to ethanol`() {
        // Gasoline asks for 2.25 * 960 = 2160 mbar, ethanol for 2.5 * 960 = 2400.
        val differing = tables().map { (definition, map) ->
            if (definition.tableName.endsWith("turbo Ethanol 2")) definition to Map3d(pu, rpm, Array(3) { Array(3) { 2.5 } })
            else definition to map
        }

        val proposal = propose(differing, Ds1SwitchEdits(boost = mapOf(4000.0 to 2160.0)))

        assertEquals(listOf("Compression ratio to prot against overspd of turbo Ethanol 2"), names(proposal))
        assertEquals(listOf(2.25, 2.25, 2.25), proposal.writes.single().second.zAxis[1].toList())
        assertEquals(listOf(2.5, 2.5, 2.5), proposal.writes.single().second.zAxis[0].toList())
        assertEquals(setOf(1), proposal.changedBoostRows)
    }

    @Test
    fun `a row that leans over ambient pressure keeps its bytes when its own boost is typed back`() {
        // 2.0, 2.25, 2.4 over 700, 960, 1020 mbar reads 2160 mbar at 960; ethanol is flat at 2.5.
        val leaning = tables().map { (definition, map) ->
            when {
                definition.tableName.endsWith("turbo Gasoline 2") ->
                    definition to Map3d(pu, rpm, Array(3) { arrayOf(2.0, 2.25, 2.4) })
                definition.tableName.endsWith("turbo Ethanol 2") ->
                    definition to Map3d(pu, rpm, Array(3) { Array(3) { 2.5 } })
                else -> definition to map
            }
        }

        val proposal = propose(leaning, Ds1SwitchEdits(boost = mapOf(4000.0 to 2160.0)))

        assertEquals(listOf("Compression ratio to prot against overspd of turbo Ethanol 2"), names(proposal))
    }

    @Test
    fun `all ten map switches take the picked switch's entries, and only those`() {
        val proposal = propose(
            tables(), Ds1SwitchEdits(load = mapOf((60.0 to 6000.0) to 225.0)), all = true
        )

        assertEquals(20, proposal.writes.size)
        proposal.writes.forEach { (_, map) ->
            assertEquals(225.0, map.zAxis[1][2], 0.001)
            assertEquals(210.0, map.zAxis[1][1], 0.001)
        }
        assertNull(proposal.refusal)
    }

    @Test
    fun `all ten map switches are refused when one of them is missing`() {
        val proposal = propose(tables(0..8), Ds1SwitchEdits(boost = mapOf(4000.0 to 2400.0)), all = true)

        val reason = assertNotNull(proposal.refusal)
        assertTrue("Map switch 9" in reason, reason)
    }

    @Test
    fun `a ceiling below the request is raised to the first value it can store, once`() {
        // 2400 / 0.078125 = 30720 exactly, so 2400.0; 2401 needs raw 30733, which is 2401.015625.
        val proposal = propose(tables(ceilingMbar = 2300.0), Ds1SwitchEdits(boost = mapOf(4000.0 to 2401.0)))

        assertTrue(proposal.ceilingRaised)
        assertEquals(2401.015625, assertNotNull(proposal.ceilingMbar), 1e-9)
        assertEquals(1, names(proposal).count { it == "Abs max boost pres or intake man pres" })
        val written = proposal.writes.single { it.first.tableName == "Abs max boost pres or intake man pres" }.second
        assertEquals(2401.015625, written.zAxis[0][0], 1e-9)
    }

    @Test
    fun `a ceiling above the request is left alone, and a typed one below it is kept and flagged`() {
        val boost = Ds1SwitchEdits(boost = mapOf(4000.0 to 2400.0))
        assertEquals(3000.0, propose(tables(), boost).ceilingMbar)

        val typed = propose(tables(), boost, ceiling = 2000.0)
        assertEquals(2000.0, typed.ceilingMbar)
        assertEquals(2400.0, typed.cappedByCeiling)
    }

    @Test
    fun `a limit the table cannot store is refused`() {
        // The load table ends at 65535 * 0.0234375 = 1535.98 %, the ratio at 65535 / 8192 = 7.9999.
        val load = propose(tables(), Ds1SwitchEdits(load = mapOf((20.0 to 4000.0) to 1600.0)))
        assertNotNull(load.refusal)

        // A typed ceiling stays as typed, so only the ratio is left to refuse.
        val boost = propose(tables(), Ds1SwitchEdits(boost = mapOf(4000.0 to 7700.0)), ceiling = 3000.0)
        assertNotNull(boost.refusal)
    }

    @Test
    fun `a switch with no table is not filled from switch 0`() {
        val file = Ds1LimitFile.resolve(tables(0..1))

        assertEquals(listOf(0, 1), file.switches)
        assertNotNull(file.problem(Ds1LimitFile.BOOST, Ds1Fuel.GASOLINE, 2))
    }

    @Test
    fun `an entry that changes neither fuel of the picked switch changes no switch`() {
        // Switch 2 asks for 2.25 * 960 = 2160 mbar already; switch 5 asks for 2.5 * 960.
        val others = tables().map { (definition, map) ->
            if (definition.tableName.endsWith(" 5")) definition to Map3d(map.xAxis, map.yAxis, Array(map.zAxis.size) { r ->
                if (definition.zAxis.unit == "%") map.zAxis[r] else Array(map.zAxis[r].size) { 2.5 }
            }) else definition to map
        }

        val proposal = propose(others, Ds1SwitchEdits(boost = mapOf(4000.0 to 2160.0)), all = true)

        assertEquals(emptyList(), names(proposal))
    }

    @Test
    fun `a changed boost is judged as typed, not as the lower value the file stores`() {
        // 2400.05 / 960 is stored as 2.5, which is 2400 mbar.
        val proposal = propose(tables(), Ds1SwitchEdits(boost = mapOf(4000.0 to 2400.05)))

        assertEquals(2400.05, assertNotNull(proposal.changedBoostMbar), 1e-9)
    }
}
