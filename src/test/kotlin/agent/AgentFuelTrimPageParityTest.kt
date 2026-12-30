package agent

import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.WriteTarget
import di.MxTKoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.TestCarFixture
import ui.screens.fueltrim.FuelTrimViewModel
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The agent's Fuel Trim writes what the Fuel Trim page writes: each fuel's rk_w table is corrected from the rows by
 * their share of that fuel, read off the file's fuel blend curve, and a fuel short of the minimum samples stays as it
 * was. The file is a synthetic DS1 one with one map switch; its blend curve is the straight line.
 */
class AgentFuelTrimPageParityTest {
    @TempDir
    lateinit var tmp: File

    private val gasoline = 0x140
    private val ethanol = 0x240

    /** The cell at 3000 rpm and 75 % load: the second row, second column. */
    private val cell = 2 * (3 + 1)

    private fun rkw(fuel: String, address: Int) = """
        <XDFTABLE uniqueid="0x${address.toString(16)}"><title>Rel fuel mass fac inj type corr HO1 $fuel 0</title>
        <description>InjSys_RelMCorHom1_MAP $fuel 0</description>
        <XDFAXIS id="x"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x100" mmedelementsizebits="16" mmedcolcount="3"/><indexcount>3</indexcount><units>%</units><MATH equation="0.0234375 * X"><VAR id="X"/></MATH></XDFAXIS>
        <XDFAXIS id="y"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x120" mmedelementsizebits="16" mmedrowcount="3"/><indexcount>3</indexcount><units>rpm</units><MATH equation="0.25 * X"><VAR id="X"/></MATH></XDFAXIS>
        <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x${address.toString(16)}" mmedelementsizebits="16" mmedrowcount="3" mmedcolcount="3"/><units>%</units><MATH equation="0.0030517578125 * X"><VAR id="X"/></MATH></XDFAXIS>
        </XDFTABLE>
    """.trimIndent()

    private val curve = """
        <XDFTABLE uniqueid="0x300"><title>Ethanol % to fuel blend</title><description>Ethanol % to fuel blend</description>
        <XDFAXIS id="x"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x300" mmedelementsizebits="16" mmedcolcount="3"/><indexcount>3</indexcount><units>%</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
        <XDFAXIS id="y"><indexcount>1</indexcount><LABEL index="0" value="0"/></XDFAXIS>
        <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x310" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="3"/><units>%</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
        </XDFTABLE>
    """.trimIndent()

    private val switchTables = rkw("Gasoline", gasoline) + rkw("Ethanol", ethanol)

    /** One rk_w table for both fuels, at the gasoline table's place, and each fuel's injector constant. */
    private val sharedTables = """
        <XDFTABLE uniqueid="0x140"><title>Rel fuel mass fac inj type corr HO1</title>
        <description>InjSys_RelMCorHom1_MAP</description>
        <XDFAXIS id="x"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x100" mmedelementsizebits="16" mmedcolcount="3"/><indexcount>3</indexcount><units>%</units><MATH equation="0.0234375 * X"><VAR id="X"/></MATH></XDFAXIS>
        <XDFAXIS id="y"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x120" mmedelementsizebits="16" mmedrowcount="3"/><indexcount>3</indexcount><units>rpm</units><MATH equation="0.25 * X"><VAR id="X"/></MATH></XDFAXIS>
        <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x140" mmedelementsizebits="16" mmedrowcount="3" mmedcolcount="3"/><units>%</units><MATH equation="0.0030517578125 * X"><VAR id="X"/></MATH></XDFAXIS>
        </XDFTABLE>
    """.trimIndent() + listOf("Gasoline" to 0x320, "Ethanol" to 0x322).joinToString("") { (fuel, address) ->
        """
        <XDFTABLE uniqueid="0x${address.toString(16)}"><title>KRKATE $fuel 0</title><description>KRKATE $fuel 0</description>
        <XDFAXIS id="x"><indexcount>1</indexcount><LABEL index="0" value="0"/></XDFAXIS>
        <XDFAXIS id="y"><indexcount>1</indexcount><LABEL index="0" value="0"/></XDFAXIS>
        <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x${address.toString(16)}" mmedelementsizebits="16"/><units>-</units><MATH equation="0.000001 * X"><VAR id="X"/></MATH></XDFAXIS>
        </XDFTABLE>
        """.trimIndent()
    }

    private fun xdf(tables: String) = File(tmp, "ds1.xdf").apply {
        writeText("<XDFFORMAT version=\"1.60\">$tables$curve</XDFFORMAT>")
    }

    private fun bin(): ByteArray {
        val bytes = ByteBuffer.allocate(0x400).order(ByteOrder.LITTLE_ENDIAN)
        fun put(address: Int, values: List<Int>) =
            values.forEachIndexed { i, value -> bytes.putShort(address + 2 * i, value.toShort()) }
        put(0x100, listOf(1280, 3200, 5973))   // 30, 75, 140 %
        put(0x120, listOf(6000, 12000, 20000)) // 1500, 3000, 5000 rpm
        put(gasoline, List(9) { 32768 })       // 100 %
        put(ethanol, List(9) { 32768 })
        put(0x300, listOf(0, 50, 100))
        put(0x310, listOf(0, 50, 100))
        put(0x320, listOf(30000, 40000))
        return bytes.array()
    }

    /** Closed-loop rows at 3000 rpm and 75 % load: how many, at what ethanol content, with what short-term trim. */
    private data class Rows(val count: Int, val ethanolPct: Double, val trim: Double)

    private fun log(vararg rows: Rows) = File(tmp, "trim.csv").apply {
        val lines = rows.flatMap { r -> List(r.count) { "3000.0,75.0,25.0,${r.trim},1.00,1,1.0,90.0,0,${r.ethanolPct}" } }
        writeText(
            "TIME,nmot_w,rl_w,wdkba,fr_w,fra_w,B_lr,lamsbg_w,tmot,mapswitch,ethanolpercent\n" +
                lines.mapIndexed { i, line -> "${i / 10.0},$line" }.joinToString("\n", postfix = "\n")
        )
    }

    private fun page(log: File, tables: String = switchTables): ByteArray {
        val stock = File(tmp, "page.bin").apply { writeBytes(bin()) }
        TestCarFixture.unconfined(File(tmp, "page_store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.MED17, bin = stock, xdf = xdf(tables), openDraft = true)
            val draft = opened.draft!!
            val context = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, context, "agent-parity")
            val viewModel = scope.get<FuelTrimViewModel> { parametersOf(context) }
            viewModel.syncToolContext(
                carId = opened.car.id, logSignature = log.name, logFiles = listOf(log), logRevisions = setOf(0),
                hasLogs = true, writeTarget = WriteTarget.ToDraft(draft),
            )
            runBlocking {
                withTimeout(60_000) { viewModel.uiState.first { it.canWrite && it.hasChangeToWrite && it.trimResult != null } }
                viewModel.executeBulkApply()
                withTimeout(60_000) { viewModel.uiState.first { !it.bulkApplyRunning && it.bulkApplyProgress != null } }
            }
            val written = draft.binFile.readBytes()
            viewModel.close()
            scope.close()
            return written
        }
    }

    private fun agent(
        log: File,
        answer: (JsonObject) -> Unit = {},
        tables: String = switchTables,
        args: JsonObjectBuilder.() -> Unit = {},
    ): ByteArray {
        val stock = File(tmp, "agent.bin").apply { writeBytes(bin()) }
        val draft = File(tmp, "agent_draft.bin")
        MxTAgentEngine(File(tmp, "agent_store")).use { engine ->
            fun call(tool: String, arguments: JsonObjectBuilder.() -> Unit): JsonObject {
                val result = engine.callTool(tool, buildJsonObject(arguments))
                assertTrue(result["ok"]!!.jsonPrimitive.boolean, "$result")
                return result
            }
            call("mxt_load_ecu") {
                put("platform", "MED17")
                put("definition_path", xdf(tables).absolutePath)
                put("bin_path", stock.absolutePath)
                put("create_draft", true)
                put("draft_path", draft.absolutePath)
            }
            call("mxt_logs") { put("action", "load"); put("path", log.absolutePath) }
            answer(call("mxt_calibrate_med17") { put("calculator", "fuel_trim"); put("apply_to_draft", true); args() })
        }
        return draft.readBytes()
    }

    private fun ByteArray.percent(table: Int) =
        ((this[table + cell].toInt() and 0xFF) or ((this[table + cell + 1].toInt() and 0xFF) shl 8)) * 0.0030517578125

    @Test
    fun `on a low ethanol log both write the gasoline table and leave the ethanol table short of samples`() {
        // 30 rows at 9.5 % are 2.85 rows of ethanol, under the 3 a cell needs.
        val log = log(Rows(30, 9.5, 1.08))

        val byAgent = agent(log)

        assertEquals(108.0, byAgent.percent(gasoline), 0.01)
        assertEquals(100.0, byAgent.percent(ethanol))
        assertContentEquals(page(log), byAgent)
    }

    @Test
    fun `on a log with both fuels both write each table from its own fuel's rows`() {
        val log = log(Rows(20, 0.0, 1.08), Rows(20, 100.0, 0.92))

        val byAgent = agent(log)

        assertEquals(108.0, byAgent.percent(gasoline), 0.01)
        assertEquals(92.0, byAgent.percent(ethanol), 0.01)
        assertContentEquals(page(log), byAgent)
    }

    @Test
    fun `a named fuel the log has too few rows for writes nothing and says why`() {
        // 30 rows at 5 % are 1.5 rows of ethanol.
        val log = log(Rows(30, 5.0, 1.12))
        var answer: JsonObject? = null

        val written = agent(log, { answer = it }) { put("fuel_type", "ETHANOL") }

        assertContentEquals(bin(), written)
        val warnings = answer!!["warnings"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("Too few ethanol rows in the log for the ethanol rk_w tables; nothing written" in warnings, "$warnings")
        assertNull(answer!!["write_result"])
    }

    @Test
    fun `the injector constants the page scales for the second fuel are named and left as they are`() {
        // The shared table takes gasoline's 8 %; ethanol still wants 1.20 / 1.08, which the page puts on its constant.
        val log = log(Rows(30, 0.0, 1.08), Rows(10, 100.0, 1.20))
        var answer: JsonObject? = null

        val byAgent = agent(log, answer = { answer = it }, tables = sharedTables)

        val byPage = page(log, sharedTables)
        assertTrue(!byPage.sliceArray(0x320 until 0x324).contentEquals(bin().sliceArray(0x320 until 0x324)))
        assertContentEquals(byPage.sliceArray(0 until 0x320), byAgent.sliceArray(0 until 0x320))
        assertContentEquals(bin().sliceArray(0x320 until 0x400), byAgent.sliceArray(0x320 until 0x400))
        assertEquals(
            listOf("KRKATE Ethanol 0"),
            answer!!["injector_constants_not_written"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }
}
