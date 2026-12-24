package domain.model.sharedaxis

import data.parser.xdf.TableDefinition
import di.fakeTableDef
import domain.math.map.Map3d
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
}
