package domain.model.range

import domain.model.range.RangeSyntheticBin.Companion.kindByName
import domain.model.range.RangeSyntheticBin.Companion.row
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RangeWritePlannerTest {

    private val bin = RangeSyntheticBin()
    private val oneToEight = listOf(10, 20, 30, 40, 50, 60, 70, 80)
    private val load = bin.axis("x", 0x100, oneToEight)
    private val rpm = bin.axis("y", 0x300, listOf(1000, 2000))
    private val gateway = bin.gateway()

    private val stretched = listOf(10, 20, 30, 40, 55, 70, 80, 100)
    private val before = listOf(0, 10, 20, 30, 40, 60, 80, 100)

    /** Linear inside the old range, the last value held past 80. */
    private val after = listOf(0, 10, 20, 30, 50, 80, 100, 100)

    private fun choice(vararg rows: Pair<String, List<Pair<Int, List<Int>>>>, axes: List<RangeAxis>) =
        rows.associate { (id, storages) ->
            id to storages.associate { (address, values) ->
                axes.single { it.id == id }.storages.single { it.axis.address == address }.key to
                    values.map { it.toDouble() }
            }
        }

    private fun axes(vararg specs: RangeAxisSpec) =
        RangeAxes.find(RangeSpec(specs.toList(), ::kindByName), bin.definitions, bin.tables())

    private fun plan(axes: List<RangeAxis>, choices: Map<String, Map<RangeStorageKey, List<Double>>>) =
        RangeWritePlanner.plan(axes, choices, bin.calibration(), gateway)

    private fun loadPlan(address: Int = 0x100, values: List<Int> = stretched): RangeWritePlan {
        val axes = axes(row("load", RangeAnchorAxis.X, "FUEL a"))
        return plan(axes, choice("load" to listOf(address to values), axes = axes))
    }

    private fun write(plan: RangeWritePlan) {
        assertNull(plan.refusal)
        gateway.writeBatchToFile(bin.file, plan.batch)
    }

    @Test
    fun `the owner and the maps sharing its axis are resampled the same way in one batch`() {
        bin.map("FUEL a", 0x1000, load, rpm, listOf(before, before))
        bin.map("OTHER b", 0x1100, load, rpm, listOf(before, before))

        val plan = loadPlan()

        assertEquals(1, plan.axisCount)
        assertEquals(2, plan.mapCount)
        write(plan)
        assertEquals(stretched, bin.counts(0x100, 8))
        assertEquals(after + after, bin.counts(0x1000, 16))
        assertEquals(after + after, bin.counts(0x1100, 16))
        assertEquals(listOf(1000, 2000), bin.counts(0x300, 2))
    }

    @Test
    fun `a cell between counts is written to the nearest one, not cut toward zero`() {
        bin.map("FUEL a", 0x1000, load, rpm, listOf(listOf(0, 0, 0, 0, 12, 15, 15, 15), listOf(0, 0, 0, 0, -12, -15, -15, -15)))
        bin.map("OTHER b", 0x1100, load, rpm, listOf(listOf(0, 0, 0, 0, -12, -15, -15, -15), listOf(0, 0, 0, 0, 12, 15, 15, 15)))

        // At 52 the maps read 12.6 and -12.6.
        write(loadPlan(values = listOf(10, 20, 30, 40, 52, 70, 80, 100)))

        assertEquals(13, bin.counts(0x1000, 16)[4])
        assertEquals(-13, bin.counts(0x1000, 16)[12])
        assertEquals(-13, bin.counts(0x1100, 16)[4])
        assertEquals(13, bin.counts(0x1100, 16)[12])
    }

    @Test
    fun `past the old top the last value holds, with no ignition floor`() {
        val retarded = listOf(-40, -35, -30, -25, -22, -20, -18, -16)
        bin.map("FUEL a", 0x1000, load, rpm, listOf(before, before))
        bin.map("IGN b", 0x1100, load, rpm, listOf(retarded, retarded), unit = "Grad KW")

        write(loadPlan(values = listOf(10, 20, 30, 40, 60, 80, 90, 100)))

        assertEquals(listOf(0, 10, 20, 30, 60, 100, 100, 100), bin.counts(0x1000, 8))
        assertEquals(listOf(-40, -35, -30, -25, -20, -16, -16, -16), bin.counts(0x1100, 8))
    }

    @Test
    fun `a map whose other axis repeats a breakpoint is resampled and keeps that axis`() {
        val repeated = bin.axis("y", 0x400, listOf(1000, 2000, 2000, 3000))
        bin.map("FUEL a", 0x1000, load, rpm, listOf(before, before))
        bin.map("OTHER b", 0x1100, load, repeated, List(4) { before })

        write(loadPlan())

        assertEquals(List(4) { after }.flatten(), bin.counts(0x1100, 32))
        assertEquals(listOf(1000, 2000, 2000, 3000), bin.counts(0x400, 4))
    }

    @Test
    fun `an owner of two moved axes is written once with both`() {
        val y = bin.axis("y", 0x500, listOf(1, 2, 3, 4))
        val ramp = List(4) { row -> List(8) { col -> 10 * (row + 1) + col } }
        bin.map("FUEL a", 0x1000, load, y, ramp)
        val axes = axes(row("load", RangeAnchorAxis.X, "FUEL a"), row("rpm", RangeAnchorAxis.Y, "FUEL a"))

        val plan = plan(
            axes,
            choice(
                "load" to listOf(0x100 to listOf(10, 20, 30, 40, 50, 60, 80, 90)),
                "rpm" to listOf(0x500 to listOf(1, 2, 4, 5)),
                axes = axes
            )
        )

        assertEquals(2, plan.axisCount)
        assertEquals(1, plan.batch.size)
        write(plan)
        assertEquals(listOf(10, 20, 30, 40, 50, 60, 80, 90), bin.counts(0x100, 8))
        assertEquals(listOf(1, 2, 4, 5), bin.counts(0x500, 4))
        // The last row and columns hold the old corner: row 4 (40..47), x 80 and 90 read column 7.
        assertEquals(listOf(40, 41, 42, 43, 44, 45, 47, 47), bin.counts(0x1000, 32).takeLast(8))
        // Load 80 is old column 7, rpm 2 is old row 2.
        assertEquals(27, bin.counts(0x1000, 32)[8 + 6])
    }

    @Test
    fun `a table that overlaps the axis with another size refuses the whole batch`() {
        bin.map("FUEL a", 0x1000, load, rpm, listOf(before, before))
        val shorter = bin.axis("x", 0x100 + 4, listOf(30, 40, 50, 60))
        bin.map("OTHER short", 0x1100, shorter, rpm, List(2) { listOf(1, 2, 3, 4) })
        val bytes = bin.file.readBytes()

        val plan = loadPlan()

        assertTrue(plan.refusal.orEmpty().startsWith("Refusing to write 'FUEL a'"), "${plan.refusal}")
        assertContentEquals(bytes, bin.file.readBytes())
    }

    @Test
    fun `two rows that give one storage different breakpoints refuse the whole batch`() {
        bin.map("FUEL a", 0x1000, load, rpm, listOf(before, before))
        val axes = axes(row("load", RangeAnchorAxis.X, "FUEL a"), row("load-again", RangeAnchorAxis.X, "FUEL a"))

        val plan = plan(
            axes,
            choice(
                "load" to listOf(0x100 to listOf(10, 20, 30, 40, 50, 60, 80, 90)),
                "load-again" to listOf(0x100 to listOf(10, 20, 30, 40, 50, 70, 80, 90)),
                axes = axes
            )
        )

        assertTrue(plan.refusal.orEmpty().startsWith("Refusing to write 'FUEL a'"), "${plan.refusal}")
        assertEquals(emptyList(), plan.batch)
    }

    @Test
    fun `rows equal to the file's write nothing`() {
        bin.map("FUEL a", 0x1000, load, rpm, listOf(before, before))

        val plan = loadPlan(values = oneToEight)

        assertEquals(0, plan.axisCount)
        assertEquals(emptyList(), plan.batch)
        assertNull(plan.refusal)
    }

    @Test
    fun `the largest change follows the maps that will be written`() {
        bin.map("FUEL a", 0x1000, load, rpm, listOf(before, before))

        val change = loadPlan().changes.getValue("load").groups.single()

        // At 50 the old map reads 40; between 40 (30) and 55 (50) the new one reads 43.33, 43 once stored.
        assertEquals(RangeMapKind.FUEL_MASS, change.kind)
        assertEquals(10.0 / 3.0, change.largest?.delta ?: 0.0, 1e-9)
        assertEquals(50.0, change.largest?.x)
        assertEquals("FUEL a", change.largest?.map)
    }
}
