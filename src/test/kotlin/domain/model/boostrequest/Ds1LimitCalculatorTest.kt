package domain.model.boostrequest

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The MED17 limits on synthetic maps laid out as the definitions name them. */
class Ds1LimitCalculatorTest {

    private val rpm = arrayOf(2000.0, 4000.0, 6000.0)

    /** The middle column is sea level, so its ratios times 1013 are the boost by engine speed. */
    private val pu = arrayOf(700.0, 1013.0, 1100.0)
    private val intake = arrayOf(20.0, 60.0)
    private var address = 0x1000

    private fun next(cells: Int): Int = address.also { address += cells * 2 }

    private fun rows(vararg rows: DoubleArray): Array<Array<Double>> = Array(rows.size) { rows[it].toTypedArray() }

    /** 2000 rpm asks 1.8 at sea level, 4000 rpm 2.25 (the peak, 2279.25 mbar), 6000 rpm 2.0. */
    private val gasolineShape = rows(
        doubleArrayOf(2.0, 1.8, 1.7), doubleArrayOf(2.5, 2.25, 2.0), doubleArrayOf(2.2, 2.0, 1.9)
    )

    /** Ethanol leans differently: its peak is 2.4 at sea level. */
    private val ethanolShape = rows(
        doubleArrayOf(2.4, 2.4, 2.4), doubleArrayOf(3.0, 2.4, 2.1), doubleArrayOf(2.6, 1.8, 1.8)
    )

    private fun boost(name: String, description: String, ratios: Array<Array<Double>>) = TableDefinition(
        name, "$description pu_w(hPa) vs nmot_w(1/min) = --",
        null, null, axis(next(9), "--", "X*0.0001220703125", rows = 3, columns = 3),
    ) to Map3d(pu, rpm, ratios)

    private fun load(name: String, description: String, cool: Double, hot: Double) = TableDefinition(
        name, "$description nmot_w(1/min) vs tarlx(Grad C) = %",
        null, null, axis(next(6), "%", "X*0.0234375", rows = 2, columns = 3),
    ) to Map3d(rpm, intake, rows(DoubleArray(3) { cool }, DoubleArray(3) { hot }))

    private fun compressor(name: String, description: String, cool: Double, hot: Double) = TableDefinition(
        name, "$description nmot_w(1/min) vs tavv_w(Grad C) = --",
        null, null, axis(next(6), "--", "X*0.0001220703125", rows = 2, columns = 3),
    ) to Map3d(rpm, intake, rows(DoubleArray(3) { cool }, DoubleArray(3) { hot }))

    private fun ceiling(mbar: Double): Pair<TableDefinition, Map3d> = TableDefinition(
        "Abs max boost pres or intake man pres", "PVDSRXABS hPa",
        null, null, axis(0x8000, "hPa", "X*0.078125", rows = 1, columns = 1),
    ) to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(mbar)))

    private fun switched(
        switches: IntRange = 0..9,
        ceilingMbar: Double = 3000.0,
        coolLoad: Double = 250.0,
        coolRatio: Double? = 3.0,
        withLoad: Boolean = true,
        ethanolCoolLoad: Double = coolLoad,
    ) = buildList {
        for (switch in switches) for ((fuel, shape) in listOf("Gasoline" to gasolineShape, "Ethanol" to ethanolShape)) {
            add(boost("Turbo overspeed $fuel $switch", "KFVNTUXS $fuel $switch", shape))
            val cool = if (fuel == "Ethanol") ethanolCoolLoad else coolLoad
            if (withLoad) add(load("Max filling $fuel $switch", "KFRLXTSRN $fuel $switch", cool, 180.0))
            coolRatio?.let { add(compressor("Outlet temp $fuel $switch", "KFVVTVATU $fuel $switch", it, 2.2)) }
        }
        add(ceiling(ceilingMbar))
    }

    private fun stock(coolLoad: Double = 250.0, coolRatio: Double = 3.0, ceilingMbar: Double = 3000.0) = listOf(
        boost("Turbo overspeed", "KFVNTUXS", gasolineShape),
        load("Max filling", "KFRLXTSRN", coolLoad, 180.0),
        compressor("Outlet temp", "KFVVTVATU", coolRatio, 2.2),
        ceiling(ceilingMbar),
    )

    private val conditions = Ds1Conditions(baroMbar = 960.0, fupsrls = 0.10, pbrintsMbar = 100.0)

    private fun propose(
        tables: List<Pair<TableDefinition, Map3d>>,
        vararg steps: BoostStep,
        picked: Int = 2,
        all: Boolean = false,
        ceiling: Double? = null,
        conditions: Ds1Conditions = this.conditions,
    ) = Ds1LimitCalculator.propose(
        Ds1LimitFile.resolve(tables), picked, Ds1SwitchEdits(steps.toList()), ceiling, all, conditions, writerStorage
    )

    private fun names(proposal: Ds1Proposal) = proposal.writes.map { it.first.tableName }

    private fun Ds1Proposal.table(name: String): Array<Array<Double>> =
        writes.single { it.first.tableName == name }.second.zAxis

    private fun assertCells(expected: Array<Array<Double>>, actual: Array<Array<Double>>, step: Double) {
        expected.forEachIndexed { r, row ->
            row.forEachIndexed { c, value -> assertEquals(value, actual[r][c], step / 2 + 1e-9, "cell $r $c") }
        }
    }

    private fun scaled(shape: Array<Array<Double>>, factor: Double) =
        Array(shape.size) { r -> Array(shape[r].size) { shape[r][it] * factor } }

    private val ratioStep = 1.0 / 8192
    private val loadStep = 0.0234375

    /** 2.5 at sea level. */
    private val fill = BoostStep.Fill(2532.5)

    @Test
    fun `one number fills each fuel to it at sea level and keeps the shape that fuel has`() {
        val proposal = propose(switched(), fill)

        assertEquals(listOf("Turbo overspeed Gasoline 2", "Turbo overspeed Ethanol 2"), names(proposal))
        assertCells(scaled(gasolineShape, 2.5 / 2.25), proposal.table("Turbo overspeed Gasoline 2"), ratioStep)
        assertCells(scaled(ethanolShape, 2.5 / 2.4), proposal.table("Turbo overspeed Ethanol 2"), ratioStep)
    }

    @Test
    fun `the number a table already reads at sea level writes nothing`() {
        // Gasoline reads 2279.25 and ethanol 2431.2: only ethanol has to move for "2279".
        assertEquals(listOf("Turbo overspeed Ethanol 2"), names(propose(switched(), BoostStep.Fill(2279.0))))
        assertEquals(emptyList(), names(propose(stock(), BoostStep.Fill(2279.0), picked = 0)))
    }

    @Test
    fun `filling what was just written again writes nothing`() {
        val first = propose(stock(), fill, picked = 0)
        val written = stock().map { (definition, map) ->
            definition to (first.writes.firstOrNull { it.first.tableName == definition.tableName }?.second ?: map)
        }

        assertEquals(emptyList(), names(propose(written, fill, picked = 0)))
    }

    @Test
    fun `a cell set by hand stays as typed until a fill scales it with the rest`() {
        val typed = BoostStep.Cell(rpm = 4000.0, ambientMbar = 700.0, ratio = 3.0)

        val before = propose(stock(), typed, picked = 0)
        val expected = rows(
            doubleArrayOf(2.0, 1.8, 1.7), doubleArrayOf(3.0, 2.25, 2.0), doubleArrayOf(2.2, 2.0, 1.9)
        )
        assertCells(expected, before.table("Turbo overspeed"), ratioStep)

        // The sea-level peak is still 2.25, so the fill is 2.5 / 2.25 over everything, the typed cell included.
        val after = propose(stock(), typed, fill, picked = 0)
        assertCells(scaled(expected, 2.5 / 2.25), after.table("Turbo overspeed"), ratioStep)

        // Typed after the fill it stands as typed.
        val last = propose(stock(), fill, typed, picked = 0)
        assertEquals(3.0, last.table("Turbo overspeed")[1][0], ratioStep / 2)
    }

    @Test
    fun `a load limit the new boost is over is lifted to 5 percent above the load, every row by one factor`() {
        val proposal = propose(stock(coolLoad = 210.0), fill, picked = 0)

        // 4000 rpm asks most: (2532.5 - 100) * 0.10 = 243.25 %, so the factor is 1.05 * 243.25 / 210.
        val factor = 1.05 * 243.25 / 210.0
        assertCells(
            rows(DoubleArray(3) { 210.0 * factor }, DoubleArray(3) { 180.0 * factor }),
            proposal.table("Max filling"), loadStep
        )
        val lift = proposal.lifts.single { it.name == "Load limit" }
        assertEquals(210.0, lift.before, 0.02)
        assertEquals(255.41, lift.after, 0.02)
    }

    @Test
    fun `a load limit the new boost only reaches is left alone`() {
        // 243.25 % is asked: a cool row of 243.28 holds it, although it is less than 5 % over.
        val proposal = propose(stock(coolLoad = 243.28125), fill, picked = 0)

        assertEquals(listOf("Turbo overspeed"), names(proposal))
        assertTrue(proposal.lifts.isEmpty())
    }

    @Test
    fun `a boost that is lowered lifts nothing, whatever the limits are`() {
        val proposal = propose(stock(coolLoad = 100.0, coolRatio = 1.5), BoostStep.Fill(2000.0), picked = 0)

        assertEquals(listOf("Turbo overspeed"), names(proposal))
    }

    @Test
    fun `a compressor outlet limit the new ratio is over is lifted to 0,2 above it`() {
        // The new peak ratio is 2.5 over a cool row of 2.4: factor (2.5 + 0.2) / 2.4.
        val proposal = propose(stock(coolRatio = 2.4), fill, picked = 0)

        assertCells(
            rows(DoubleArray(3) { 2.7 }, DoubleArray(3) { 2.2 * 2.7 / 2.4 }),
            proposal.table("Outlet temp"), ratioStep
        )
        assertEquals(2.7, proposal.lifts.single { it.name == "Compressor-outlet limit" }.after, ratioStep)

        assertEquals(listOf("Turbo overspeed"), names(propose(stock(coolRatio = 2.5), fill, picked = 0)))
    }

    @Test
    fun `all that has to move is seven maps on a switched file and four on a stock one`() {
        val tables = switched(coolLoad = 210.0, coolRatio = 2.4, ceilingMbar = 2400.0)
        val maps = propose(tables, fill)
        assertEquals(
            setOf(
                "Turbo overspeed Gasoline 2", "Turbo overspeed Ethanol 2", "Max filling Gasoline 2",
                "Max filling Ethanol 2", "Outlet temp Gasoline 2", "Outlet temp Ethanol 2",
                "Abs max boost pres or intake man pres",
            ),
            names(maps).toSet()
        )
        assertEquals(7, maps.writes.size)

        val single = propose(stock(coolLoad = 210.0, coolRatio = 2.4, ceilingMbar = 2400.0), fill, picked = 0)
        assertEquals(4, single.writes.size)
        assertEquals(listOf("Load limit", "Compressor-outlet limit", "Ceiling"), single.lifts.map { it.name })
    }

    @Test
    fun `a definition without a compressor outlet limit says nothing, one without a load limit says so`() {
        val bare = propose(switched(coolLoad = 210.0, coolRatio = null), fill)
        assertEquals(4, bare.writes.size)
        assertTrue(bare.warnings.isEmpty(), bare.warnings.toString())
        assertNull(bare.refusal)

        val noLoad = propose(switched(coolRatio = 2.4, withLoad = false), fill)
        assertEquals(listOf("KFRLXTSRN is not in this definition"), noLoad.warnings)
        assertNull(noLoad.refusal)
        assertEquals(4, noLoad.writes.size)
    }

    @Test
    fun `without pbrints the load limit is not judged, and the page says so`() {
        val proposal = propose(
            stock(coolLoad = 100.0), fill, picked = 0, conditions = conditions.copy(pbrintsMbar = null)
        )

        assertEquals(listOf("Turbo overspeed"), names(proposal))
        assertEquals(listOf("No pbrints, so the load limit is not checked"), proposal.warnings)
    }

    @Test
    fun `all ten map switches are filled, and refused when one of them is missing`() {
        assertEquals(20, propose(switched(), fill, all = true).writes.size)

        val reason = assertNotNull(propose(switched(0..8), fill, all = true).refusal)
        assertTrue("Map switch 9" in reason, reason)
    }

    @Test
    fun `a number that leaves the picked switch as it is changes no other switch`() {
        // Switch 5 asks more than the others; 2279 is what switch 2's gasoline reads, and 2431 its ethanol.
        val tables = switched().map { (definition, map) ->
            if (definition.tableName.endsWith("Ethanol 2")) definition to Map3d(map.xAxis, map.yAxis, gasolineShape)
            else definition to map
        }

        assertEquals(emptyList(), names(propose(tables, BoostStep.Fill(2279.0), all = true)))
    }

    @Test
    fun `a stock file has one table of each, one fuel and no map switches`() {
        val file = Ds1LimitFile.resolve(stock())

        assertTrue(file.stock)
        assertEquals(listOf(0), file.switches)
        assertEquals(listOf(Ds1Fuel.GASOLINE), file.fuels)
        assertEquals(listOf("Turbo overspeed"), names(propose(stock(), fill, picked = 0, all = true)))
    }

    @Test
    fun `a ceiling below the request is raised to the first value it can store that holds the written boost, once`() {
        // 2401 over 1013 is 2.370188, which the ratio stores as 19417 / 8192: 2401.052368 mbar at sea level. That needs
        // raw 30734 of the ceiling, 2401.09375; raw 30733, 2401.015625, is under the boost written.
        val written = 19417 / 8192.0 * 1013.0
        val proposal = propose(switched(ceilingMbar = 2300.0), BoostStep.Fill(2401.0))

        assertTrue(proposal.ceilingRaised)
        assertEquals(2401.09375, assertNotNull(proposal.ceilingMbar), 1e-9)
        assertTrue(proposal.ceilingMbar!! >= written)
        assertNull(proposal.cappedByCeiling)
        assertEquals(1, names(proposal).count { it == "Abs max boost pres or intake man pres" })
        assertEquals(2401.09375, proposal.table("Abs max boost pres or intake man pres")[0][0], 1e-9)
    }

    /** Followers on 2000, 3000 and 6000 rpm: the boost peak at 4000 rpm lies between two of their columns. */
    @Test
    fun `a boost peak between a limit's engine speeds lifts it`() {
        val speeds = arrayOf(2000.0, 3000.0, 6000.0)
        fun between(pair: Pair<TableDefinition, Map3d>, cool: Double, hot: Double) =
            pair.first to Map3d(speeds, intake, rows(DoubleArray(3) { cool }, DoubleArray(3) { hot }))
        val tables = listOf(
            boost("Turbo overspeed", "KFVNTUXS", gasolineShape),
            between(load("Max filling", "KFRLXTSRN", 225.0, 180.0), 225.0, 180.0),
            between(compressor("Outlet temp", "KFVVTVATU", 2.375, 2.2), 2.375, 2.2),
            ceiling(3000.0),
        )

        val proposal = propose(tables, BoostStep.Cell(rpm = 4000.0, ambientMbar = 1013.0, ratio = 2.5), picked = 0)

        // At 3000 rpm the boost is 2177.95 mbar, under both limits; at 4000 rpm it needs 243.25 % and a ratio of 2.5.
        val load = 1.05 * 243.25 / 225.0
        assertCells(rows(DoubleArray(3) { 225.0 * load }, DoubleArray(3) { 180.0 * load }), proposal.table("Max filling"), loadStep)
        val ratio = 2.7 / 2.375
        assertCells(rows(DoubleArray(3) { 2.375 * ratio }, DoubleArray(3) { 2.2 * ratio }), proposal.table("Outlet temp"), ratioStep)
    }

    @Test
    fun `each fuel's lift is named with its own values`() {
        val proposal = propose(switched(coolLoad = 210.0, ethanolCoolLoad = 219.375), fill)

        // Both fuels are filled to 2532.5 at sea level, 243.25 %, so both go to 255.41 from where each was.
        val lifts = proposal.lifts.filter { it.name == "Load limit" }
        assertEquals(listOf(Ds1Fuel.GASOLINE, Ds1Fuel.ETHANOL), lifts.map { it.fuel })
        assertEquals(listOf(210.0, 219.375), lifts.map { it.before })
        lifts.forEach { assertEquals(255.41, it.after, 0.02) }
        assertEquals(listOf(2, 2), lifts.map { it.mapSwitch })
    }

    @Test
    fun `a ceiling above the request is left alone, and a typed one below it is kept and flagged`() {
        assertEquals(3000.0, propose(switched(), BoostStep.Fill(2400.0)).ceilingMbar)

        val typed = propose(switched(), BoostStep.Fill(2500.0), ceiling = 2000.0)
        assertEquals(2000.0, typed.ceilingMbar)
        // 2500 over 1013 stores as 20217 / 8192, which is what the file then asks for.
        assertEquals(20217 / 8192.0 * 1013.0, assertNotNull(typed.cappedByCeiling), 1e-6)
    }

    @Test
    fun `a ratio the table cannot store is refused`() {
        // The ratio ends at 65535 / 8192 = 7.9999; ethanol's 3.0 cell is 1.25 times its peak.
        val proposal = propose(switched(), BoostStep.Fill(7000.0), ceiling = 3000.0)

        assertNotNull(proposal.refusal)
    }

    @Test
    fun `a switch with no table is not filled from switch 0`() {
        val file = Ds1LimitFile.resolve(switched(0..1))

        assertEquals(listOf(0, 1), file.switches)
        assertNotNull(file.problem(Ds1LimitFile.BOOST, Ds1Fuel.GASOLINE, 2))
        assertNotNull(propose(switched(0..1), fill).refusal)
    }
}
