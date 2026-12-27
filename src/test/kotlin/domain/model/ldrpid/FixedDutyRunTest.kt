package domain.model.ldrpid

import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FixedDutyRunTest {
    private val tables by lazy {
        val xdf = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        assertTrue(xdf.isFile && bin.isFile, "The public 551M definition and stock BIN are required")
        val definitions = xdf.inputStream().use { XdfParser.parseToList(it).second }
        bin.inputStream().use { BinParser.parseToList(it, definitions) }
    }

    private val maps by lazy {
        BoostRunMaps.resolve(tables, tables.single { it.first.tableName == "KFLDRL" }, hack5120 = false)
    }

    private fun sweep(reach: Int) =
        FixedDutySweep.State(reach, 50, false, emptyList(), emptyMap(), 0, 0, 0)

    @Test
    fun `551M definition resolves the protection map and both scalar guards`() {
        assertEquals(0x19905, assertNotNull(maps.cut).table.first.zAxis.address)
        assertEquals(0x181BD, assertNotNull(maps.cwmdapp).first.zAxis.address)
        assertEquals(0x1D9D0, assertNotNull(maps.tvldmx).first.zAxis.address)
    }

    @Test
    fun `unsupported duty never reaches batch validation`() {
        val missing = FixedDutyRun.plan(5, sweep(-1), maps) { error("Validated a refused run") }
        assertEquals("Write the 0 % baseline run first.", assertIs<FixedDutyRun.RunPlan.Refused>(missing).reason)
        val gap = FixedDutyRun.plan(25, sweep(10), maps) { error("Validated a refused run") }
        assertEquals(
            "A run may be at most 10 % above the 10 % already measured.",
            assertIs<FixedDutyRun.RunPlan.Refused>(gap).reason
        )
        val offGrid = FixedDutyRun.plan(12, sweep(10), maps) { error("Validated a refused run") }
        assertIs<FixedDutyRun.RunPlan.Refused>(offGrid)
    }

    @Test
    fun `zero duty plan holds every cell and leaves the cut out of the batch`() {
        val plan = assertIs<FixedDutyRun.RunPlan.Write>(
            FixedDutyRun.plan(0, sweep(-1), maps, cutChange = { error("Computed a cut for 0 %") }) { null }
        )
        assertEquals(listOf("KFLDRL"), plan.batch.map { it.first.tableName })
        val values = plan.batch.single().second
        assertEquals(List(16) { List(10) { 0.0 } }, values.zAxis.map { it.toList() })
        assertEquals(maps.kfldrl.second.xAxis.toList(), values.xAxis.toList())
        assertEquals(maps.kfldrl.second.yAxis.toList(), values.yAxis.toList())
        assertNull(plan.cut)
    }

    @Test
    fun `validation refusal is returned for the whole batch`() {
        val refusal = FixedDutyRun.plan(10, sweep(0), maps) { "Refusing to write 'KFLDRL'. Value outside range." }
        assertEquals("Refusing to write 'KFLDRL'. Value outside range.", assertIs<FixedDutyRun.RunPlan.Refused>(refusal).reason)
    }

    @Test
    fun `run detection requires a finite constant across the entire table`() {
        val axis = arrayOf(0.0, 10.0)
        fun map(last: Double) = Map3d(axis, axis, arrayOf(arrayOf(5.0, 5.0), arrayOf(5.0, last)))
        assertEquals(5.0, FixedDutyRun.heldDuty(map(5.0)))
        assertEquals(5.0, FixedDutyRun.heldDuty(map(5.001), halfStep = 0.0025))
        assertNull(FixedDutyRun.heldDuty(map(5.005), halfStep = 0.0025))
        assertNull(FixedDutyRun.heldDuty(map(Double.NaN)))
    }
}
