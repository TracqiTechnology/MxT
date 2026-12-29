package domain.model.ldrpid

import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.writer.BinWriter
import domain.math.map.Map3d
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FixedDutyRunTest {
    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val tables by lazy {
        val xdf = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")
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
        assertEquals("With no logs, only a 0 % run is offered.", assertIs<FixedDutyRun.RunPlan.Refused>(missing).reason)
        val noBaselineOrdinary = FixedDutySweep.State(-1, 50, false, emptyList(), emptyMap(), 0, 50, 0, highestLogged = 40)
        assertIs<FixedDutyRun.RunPlan.Write>(FixedDutyRun.plan(50, noBaselineOrdinary, maps) { null })
        val aboveOrdinary = FixedDutyRun.plan(55, noBaselineOrdinary, maps) { error("Validated a refused run") }
        assertEquals(
            "A run may be at most 10 % above the 40 % already logged.",
            assertIs<FixedDutyRun.RunPlan.Refused>(aboveOrdinary).reason
        )
        val gap = FixedDutyRun.plan(25, sweep(10), maps) { error("Validated a refused run") }
        assertEquals(
            "A run may be at most 10 % above the 10 % already logged.",
            assertIs<FixedDutyRun.RunPlan.Refused>(gap).reason
        )
        val offGrid = FixedDutyRun.plan(12, sweep(10), maps) { error("Validated a refused run") }
        assertIs<FixedDutyRun.RunPlan.Refused>(offGrid)
    }

    @Test
    fun `nonzero CWMDAPP refuses a run before batch validation`() {
        val applicationMode = maps.copy(cwmdapp = withScalar(assertNotNull(maps.cwmdapp), 1.0))
        val result = FixedDutyRun.plan(10, sweep(0), applicationMode) { error("Validated a refused run") }
        assertEquals("CWMDAPP is not 0 in this file.", assertIs<FixedDutyRun.RunPlan.Refused>(result).reason)
    }

    @Test
    fun `TVLDMX permits duty at its limit and refuses duty above it`() {
        val capped = maps.copy(tvldmx = withScalar(assertNotNull(maps.tvldmx), 15.0))
        assertIs<FixedDutyRun.RunPlan.Write>(FixedDutyRun.plan(15, sweep(10), capped) { null })
        val result = FixedDutyRun.plan(20, sweep(10), capped) { error("Validated a refused run") }
        assertEquals("20 % is above TVLDMX (15.0 %).", assertIs<FixedDutyRun.RunPlan.Refused>(result).reason)
    }

    @Test
    fun `nonfinite CWMDAPP and TVLDMX values refuse a run`() {
        val badCodeword = maps.copy(cwmdapp = withScalar(assertNotNull(maps.cwmdapp), Double.NaN))
        val badLimit = maps.copy(tvldmx = withScalar(assertNotNull(maps.tvldmx), Double.POSITIVE_INFINITY))
        for ((symbol, badMaps) in listOf("CWMDAPP" to badCodeword, "TVLDMX" to badLimit)) {
            val refusal = FixedDutyRun.plan(10, sweep(0), badMaps) { error("Validated a refused run") }
            assertEquals("Cannot read $symbol in this file.", assertIs<FixedDutyRun.RunPlan.Refused>(refusal).reason)
        }
    }

    private fun withScalar(table: Pair<TableDefinition, Map3d>, value: Double): Pair<TableDefinition, Map3d> {
        val (definition, map) = table
        return definition to Map3d(map.xAxis, map.yAxis, arrayOf(arrayOf(value)))
    }

    @Test
    fun `every offered sweep step on the stock map can be planned`() {
        val dutyAxis = Array(20) { it * 5.0 }
        val measured = intArrayOf(3, 3, 3)
        for (reach in -5..50 step 5) {
            val runs = (0..reach step 5).associateWith { measured }
            for (olderDuty in 10..60 step 5) {
                val older = IntArray(dutyAxis.size).also { it[olderDuty / 5] = 3 }
                val state = FixedDutySweep.of(runs, older, dutyAxis)
                if (state.complete) continue
                for (duty in state.lo..state.hi step 5) {
                    assertIs<FixedDutyRun.RunPlan.Write>(FixedDutyRun.plan(duty, state, maps) { null })
                }
            }
        }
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
    fun `an unstorable predicted cut refuses the batch without changing the BIN`() {
        val cut = assertNotNull(maps.cut).table
        val measured = Map3d(arrayOf(0.0, 10.0), arrayOf(3000.0), arrayOf(arrayOf(2100.0, 2500.0)))
        val sweep = FixedDutySweep.State(10, 50, false, listOf(0, 10), mapOf(0 to 0, 10 to 1), 15, 20, 20)
        val request = listOf(BoostTracking.Row(3000.0, 200.0, null, 1000.0))
        val draft = Files.createTempFile("fixed-duty-cut", ".bin").toFile()
        try {
            val before = bin.readBytes()
            draft.writeBytes(before)
            val result = FixedDutyRun.plan(20, sweep, maps, cutChange = {
                val change = assertNotNull(OverboostCut.forRun(
                    20, measured, arrayOf(intArrayOf(3, 3)), request, sweep, cut.second
                ) { BinWriter.storedValue(cut.first.zAxis, it) })
                // 2900 hPa predicted - 200 hPa requested + 150 hPa margin = 2850 hPa.
                assertEquals(2850.0, change.afterHpa)
                change
            }) { batch ->
                runCatching { BinWriter.checkBatch(draft, batch, tables.map { it.first }) }.exceptionOrNull()?.message
            }
            assertTrue(assertIs<FixedDutyRun.RunPlan.Refused>(result).reason.contains("KFDLULS"))
            assertContentEquals(before, draft.readBytes())
        } finally {
            Files.deleteIfExists(draft.toPath())
        }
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
