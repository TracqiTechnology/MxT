package domain.model.sharedaxis

import data.parser.xdf.TableDefinition
import di.fakeTableDef
import domain.math.map.Map3d
import domain.model.range.RangeAnchorAxis
import domain.model.range.RangeAxes
import domain.model.range.RangeAxis
import domain.model.range.RangeAxisSpec
import domain.model.range.RangeMapKind
import domain.model.range.RangeQuantity
import domain.model.range.RangeSpec
import domain.model.range.RangeStorageKey
import domain.model.range.RangeSyntheticBin
import domain.model.range.RangeSyntheticBin.Companion.kindByName
import domain.model.range.RangeSyntheticBin.Companion.row
import domain.model.range.planSharedAxisRows
import domain.port.CalibrationState
import kotlin.test.Test
import kotlin.test.assertEquals

/** Which maps follow when several maps are written at once and their breakpoints are shared. */
class SharedAxisWritePlannerTest {

    private val rpm = arrayOf(1000.0, 3000.0)
    private val load = arrayOf(50.0, 100.0)

    private fun table(name: String, z: Int, x: Int, y: Int, description: String = name): Pair<TableDefinition, Map3d> =
        fakeTableDef(name, description, rows = 2, cols = 2, xAddress = x, yAddress = y, zAddress = z) to
            Map3d(load, rpm, arrayOf(arrayOf(10.0, 20.0), arrayOf(30.0, 40.0)))

    private fun plan(tables: List<Pair<TableDefinition, Map3d>>, writes: List<Pair<TableDefinition, Map3d>>) =
        SharedAxisWritePlanner.planBatchWithSiblings(tables.map { it.first }, tables, binFile = null, writes = writes, checkBatch = { _, _ -> })

    private val iop = table("KFMIOP", z = 0x100, x = 0x110, y = 0x120)
    private val irl = table("KFMIRL", z = 0x200, x = 0x210, y = 0x220)
    private fun Pair<TableDefinition, Map3d>.onRpm(vararg axis: Double) = first to Map3d(second.xAxis, axis.toTypedArray(), second.zAxis)

    @Test
    fun `a map of the same name on the shared axis follows too`() {
        val variant = table("KFMIRL", z = 0x300, x = 0x310, y = 0x220, description = "KFMIRL for the other cam")
        val plan = plan(listOf(iop, irl, variant), listOf(iop, irl.onRpm(1000.0, 2000.0)))
        assertEquals(listOf("KFMIRL (z 0x300)"), plan.listEntries)
        val batch = plan.buildBatch()
        assertEquals(listOf(0x100, 0x200, 0x300), batch.map { it.first.zAxis.address })
        // Halfway from 1000 to 3000 rpm: 20 and 30.
        assertEquals(listOf(1000.0, 2000.0), batch[2].second.yAxis.toList())
        assertEquals(listOf(20.0, 30.0), batch[2].second.zAxis[1].toList())
    }

    @Test
    fun `another definition of a map that is written stays out of the batch`() {
        val same = table("KFMIRL 16", z = 0x200, x = 0x210, y = 0x220)
        val batch = plan(listOf(iop, irl, same), listOf(iop, irl.onRpm(1000.0, 2000.0))).buildBatch()
        assertEquals(listOf("KFMIOP", "KFMIRL"), batch.map { it.first.tableName })
    }

    // Bytes through the planner: a load axis of 8 breakpoints and maps of 16-bit cells, read back as raw counts.

    private val bin = RangeSyntheticBin()
    private val oneToEight = listOf(10, 20, 30, 40, 50, 60, 70, 80)
    private val loadAxis = bin.axis("x", 0x100, oneToEight)
    private val rpmAxis = bin.axis("y", 0x300, listOf(1000, 2000))
    private val stretched = listOf(10, 20, 30, 40, 55, 70, 80, 100)
    private val before = listOf(0, 10, 20, 30, 40, 60, 80, 100)

    /** Linear inside the old range; past 80 on the line through 70 and 80, which gains 20 every 10. */
    private val after = listOf(0, 10, 20, 30, 50, 80, 100, 140)

    private fun rangeAxes(vararg specs: RangeAxisSpec) =
        RangeAxes.find(RangeSpec(specs.toList(), ::kindByName), bin.definitions, bin.tables())

    private fun choice(vararg rows: Pair<String, List<Pair<Int, List<Int>>>>, axes: List<RangeAxis>) =
        rows.associate { (id, storages) ->
            id to storages.associate { (address, values) ->
                axes.single { it.id == id }.storages.single { it.axis.address == address }.key to
                    values.map { it.toDouble() }
            }
        }

    /** The file's maps, with its ignition maps known as such through the axis families. */
    private fun calibration(): CalibrationState = bin.calibration().let {
        it.copy(
            axisFamilies = AxisFamilies(
                inUse = it.tables,
                bytes = bin.file.readBytes(),
                hasUnlistedCopies = { definition -> kindByName(definition) == RangeMapKind.IGNITION },
                isIgnition = { definition -> kindByName(definition) == RangeMapKind.IGNITION },
            ),
        )
    }

    private fun planRows(axes: List<RangeAxis>, choices: Map<String, Map<RangeStorageKey, List<Double>>>) =
        planSharedAxisRows(axes, choices, calibration(), bin.gateway())

    private fun loadPlan(values: List<Int> = stretched): SharedAxisWritePlan {
        val axes = rangeAxes(row("load", RangeAnchorAxis.X, "FUEL a"))
        return planRows(axes, choice("load" to listOf(0x100 to values), axes = axes))
    }

    private fun write(plan: SharedAxisWritePlan) = bin.gateway().writeBatchToFile(bin.file, plan.buildBatch())

    @Test
    fun `an ignition map goes no lower than the floor, a map of another kind does`() {
        // In half degrees: 40, 34, 28, 22, 16, 10, 4 and -2, losing 6 every 10.
        val falling = listOf(80, 68, 56, 44, 32, 20, 8, -4)
        // The second row already reaches -20, which is then the lowest it goes.
        val low = listOf(-40, 68, 56, 44, 32, 20, 8, -4)
        bin.map("FUEL a", 0x1000, loadAxis, rpmAxis, listOf(falling, falling), perCount = 0.5)
        bin.map("IGN b", 0x1100, loadAxis, rpmAxis, listOf(falling, low), perCount = 0.5, unit = "Grad KW")

        write(loadPlan(values = listOf(20, 30, 40, 50, 60, 70, 100, 120)))

        // At 100 the line reads -14 and at 120 -26.
        assertEquals(listOf(-28, -52), bin.counts(0x1000, 8).takeLast(2))
        assertEquals(listOf(-27, -27), bin.counts(0x1100, 16).subList(6, 8))
        assertEquals(listOf(-28, -40), bin.counts(0x1100, 16).subList(14, 16))
    }

    @Test
    fun `a map that leaves what it stores holds at the limit and is counted`() {
        val high = listOf(0, 0, 0, 0, 0, 0, 20000, 30000)
        bin.map("FUEL a", 0x1000, loadAxis, rpmAxis, listOf(before, before))
        bin.map("OTHER b", 0x1100, loadAxis, rpmAxis, listOf(high, before))

        val plan = loadPlan(values = listOf(10, 20, 30, 40, 50, 80, 90, 100))

        write(plan)
        assertEquals(listOf(0, 0, 0, 0, 0, 30000, 32767, 32767), bin.counts(0x1100, 8))
        assertEquals(listOf("OTHER b" to 2), plan.heldAtLimit().map { it.definition.tableName to it.cells })
    }

    @Test
    fun `a map whose other axis repeats a breakpoint is resampled and keeps that axis`() {
        val repeated = bin.axis("y", 0x400, listOf(1000, 2000, 2000, 3000))
        bin.map("FUEL a", 0x1000, loadAxis, rpmAxis, listOf(before, before))
        bin.map("OTHER b", 0x1100, loadAxis, repeated, List(4) { before })

        write(loadPlan())

        assertEquals(List(4) { after }.flatten(), bin.counts(0x1100, 32))
        assertEquals(listOf(1000, 2000, 2000, 3000), bin.counts(0x400, 4))
    }

    @Test
    fun `an owner of two moved axes is written once with both`() {
        val y = bin.axis("y", 0x500, listOf(1, 2, 3, 4))
        val ramp = List(4) { row -> List(8) { col -> 10 * (row + 1) + col } }
        bin.map("FUEL a", 0x1000, loadAxis, y, ramp)
        val axes = rangeAxes(
            row("load", RangeAnchorAxis.X, "FUEL a"),
            row("rpm", RangeAnchorAxis.Y, "FUEL a", quantity = RangeQuantity.RPM),
        )

        val plan = planRows(
            axes,
            choice(
                "load" to listOf(0x100 to listOf(10, 20, 30, 40, 50, 60, 80, 90)),
                "rpm" to listOf(0x500 to listOf(1, 2, 4, 5)),
                axes = axes,
            ),
        )

        assertEquals(1, plan.buildBatch().size)
        write(plan)
        assertEquals(listOf(10, 20, 30, 40, 50, 60, 80, 90), bin.counts(0x100, 8))
        assertEquals(listOf(1, 2, 4, 5), bin.counts(0x500, 4))
        // Past rpm 4 the old row 4 (40..47) holds; past load 80 it goes on by 1 every 10.
        assertEquals(listOf(40, 41, 42, 43, 44, 45, 47, 48), bin.counts(0x1000, 32).takeLast(8))
        // Load 80 is old column 7, rpm 2 is old row 2.
        assertEquals(27, bin.counts(0x1000, 32)[8 + 6])
    }
}
