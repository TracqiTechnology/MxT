package ui.screens.kfzw

import data.model.EcuPlatform
import agent.MxTAgentEngine
import data.project.CarContext
import di.MxTKoin
import domain.port.BinWriteOutcome
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.TestCarFixture
import ui.screens.torquetiming.TorqueTimingPill
import ui.screens.torquetiming.TorqueTimingViewModel
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Knock on a stock MED17 file, from the page to the draft's bytes. Every map is 2 rpm rows of 8 load cells, each a
 * little-endian 16-bit count of 0.75 degrees. The definition lists one market map of three; the file holds the other
 * two straight behind it.
 */
class Med17StockKnockPageTest {
    @TempDir
    lateinit var tmp: File

    private val referenceCams = 0x200
    private val fullLoad = 0x300
    private val fullLoadSecondLift = 0x400
    private val portInjection = 0x500

    private fun copiesOf(map: Int) = listOf(map, map + 0x20, map + 0x40)

    /** The cell at 5000 rpm and 100 % load: the second row, fifth column. */
    private val cell = 2 * (8 + 4)

    private fun table(name: String, address: Int) = """
        <XDFTABLE uniqueid="0x${address.toString(16)}"><title>$name</title><description>$name</description>
        <XDFAXIS id="x" uniqueid="0x0"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x100" mmedelementsizebits="16" mmedcolcount="8"/><indexcount>8</indexcount><units>%</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
        <XDFAXIS id="y" uniqueid="0x0"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x120" mmedelementsizebits="16" mmedrowcount="2"/><indexcount>2</indexcount><units>rpm</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
        <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x${address.toString(16)}" mmedelementsizebits="16" mmedrowcount="2" mmedcolcount="8"/><units>Grad KW</units><MATH equation="0.75 * X"><VAR id="X"/></MATH></XDFAXIS>
        </XDFTABLE>
    """.trimIndent()

    private fun ByteArray.put(address: Int, values: List<Int>) = values.forEachIndexed { i, value ->
        this[address + 2 * i] = (value and 0xFF).toByte()
        this[address + 2 * i + 1] = ((value shr 8) and 0xFF).toByte()
    }

    private fun bin() = ByteArray(0x1000) { ((it * 31 + 17) and 0x7F).toByte() }.apply {
        put(0x100, listOf(20, 40, 60, 80, 100, 120, 140, 160))
        put(0x120, listOf(2000, 5000))
        put(referenceCams, List(16) { 24 })
        copiesOf(fullLoad).forEach { put(it, List(16) { 16 }) }        // 12.0 degrees
        copiesOf(fullLoadSecondLift).forEach { put(it, List(16) { 20 }) } // 15.0 degrees
        copiesOf(portInjection).forEach { put(it, List(16) { 18 }) }   // 13.5 degrees
    }

    private fun stockTables() = table("IgCtl_agBasc_GM", referenceCams) +
        table("IgCtl_agGDIOut_GM[0]", fullLoad) + table("IgCtl_agGDIOut2_GM[0]", fullLoadSecondLift) +
        table("IgCtl_agPFIOut_GM[0]", portInjection)

    /** Ten rows of 2 degrees of knock at full load, both cams at their target and the flap open. */
    private fun log(liftFlag: Int) = File(tmp, "lift$liftFlag.csv").apply {
        writeText(
            "Time(s),Engine speed(nmot_w)(1/min),Load(rl_w)(%),Knock(wkrv_0)(deg),Intake cam(fwnwe)(-)," +
                "Exhaust cam(fwnwa)(-),Flap(flb_w)(-),Lift(Ign_bVlvLExNxtIAs)(-)\n" +
                (0 until 10).joinToString("") { "${it / 10.0},5000,100,-2,0.996,0.996,0,$liftFlag\n" }
        )
    }

    /** Writes the knock of [log] from the page into the draft, and returns the offsets of the bytes it changed with their new values. */
    private fun writeKnock(log: File): Map<Int, Int> {
        val before = bin()
        val stock = File(tmp, "stock.bin").apply { writeBytes(before) }
        val xdf = File(tmp, "stock.xdf").apply { writeText("<XDFFORMAT version=\"1.60\">${stockTables()}</XDFFORMAT>") }
        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.MED17, bin = stock, xdf = xdf, openDraft = true)
            fixture.awaitCalibrationState { state ->
                state.tableDefinitions.isNotEmpty() && state.axisFamilies.on(state.tableDefinitions.first().xAxis!!).maps.size >= 10
            }
            val context = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, context, "stock-knock")
            val page = scope.get<TorqueTimingViewModel> { parametersOf(context) }
            page.selectPill(TorqueTimingPill.KNOCK)
            page.kfzw!!.refreshKnockOverlay(listOf(log))
            runBlocking {
                withTimeout(30_000) { page.kfzw!!.uiState.first { it.knockIsRead && it.stockKnock != null } }
            }
            assertNull(page.kfzw!!.uiState.value.stockKnock!!.missingLine)
            page.requestWrite()
            assertEquals(BinWriteOutcome.Success, page.confirmWrite())
            val after = requireNotNull(opened.draft).binFile.readBytes()
            assertEquals(before.size, after.size)
            return after.indices.filter { after[it] != before[it] }.associateWith { after[it].toInt() and 0xFF }
        }
    }

    // %ZWGRU adds the Out2 maps only while Ign_bVlvLExNxtIAs is clear; with the bit set the Out maps are read
    // (Funktionsrahmen MED17.1.62, Abbildung 7050 on page 8180 and Abbildung 7057 on page 8188).
    @Test
    fun `knock with the lift flag clear goes into the second lift maps and all their market copies`() {
        // 15.0 - 2.0 = 13.0 degrees; the lowest the map holds at or above that is 13.5, 18 counts.
        assertEquals(copiesOf(fullLoadSecondLift).associate { it + cell to 18 }, writeKnock(log(liftFlag = 0)))
    }

    @Test
    fun `knock with the lift flag set goes into the first lift maps of every injection mode and market`() {
        // 12.0 - 2.0 = 10.0 gives 10.5, 14 counts; 13.5 - 2.0 = 11.5 gives 12.0, 16 counts. The ECU logs the set bit as 64.
        assertEquals(
            copiesOf(fullLoad).associate { it + cell to 14 } + copiesOf(portInjection).associate { it + cell to 16 },
            writeKnock(log(liftFlag = 64)),
        )
    }

    /** Opens the stock car, or one of the XDF [tables], on the agent with [log] loaded, applies the knock and returns the changed bytes. */
    private fun agentKnock(log: File, tables: String? = null): Map<Int, Int> {
        val before = bin()
        val stock = File(tmp, "agent.bin").apply { writeBytes(before) }
        val xdf = File(tmp, "agent.xdf").apply { writeText("<XDFFORMAT version=\"1.60\">${tables ?: stockTables()}</XDFFORMAT>") }
        val draft = File(tmp, "agent_draft.bin")
        MxTAgentEngine(File(tmp, "agent_store")).use { engine ->
            fun call(tool: String, args: JsonObjectBuilder.() -> Unit) {
                val result = engine.callTool(tool, buildJsonObject(args))
                assertTrue(result["ok"]!!.jsonPrimitive.boolean, "$result")
            }
            call("mxt_load_ecu") {
                put("platform", "MED17")
                put("definition_path", xdf.absolutePath)
                put("bin_path", stock.absolutePath)
                put("create_draft", true)
                put("draft_path", draft.absolutePath)
            }
            call("mxt_logs") { put("action", "load"); put("path", log.absolutePath) }
            call("mxt_calibrate_med17") { put("calculator", "kfzw"); put("apply_knock_retard", true); put("apply_to_draft", true) }
        }
        val after = draft.readBytes()
        return after.indices.filter { after[it] != before[it] }.associateWith { after[it].toInt() and 0xFF }
    }

    @Test
    fun `the agent writes a stock file's knock into the same maps as the page`() {
        assertEquals(
            copiesOf(fullLoad).associate { it + cell to 14 } + copiesOf(portInjection).associate { it + cell to 16 },
            agentKnock(log(liftFlag = 64)),
        )
    }

    /** A DS1 file's switch tables go by the map switch and the ignition blend of the rows, not by every row of the log. */
    @Test
    fun `the agent writes DS1 knock into the table of the switch and fuel the rows ran on`() {
        val name = "Ignition GDI ex cam control/std valve lift (MAIN)"
        val tables = table("$name Gasoline 0", referenceCams) + table("$name Ethanol 0", fullLoad) +
            table("$name Gasoline 1", fullLoadSecondLift) + table("$name Ethanol 1", portInjection)
        val log = File(tmp, "ds1.csv").apply {
            writeText(
                "Time(s),Engine speed(nmot_w)(1/min),Load(rl_w)(%),Knock(wkrv_0)(deg),Switch(mapswitch)(-),Ignition Blend(blendignition)(%)\n" +
                    (0 until 10).joinToString("") { "${it / 10.0},5000,100,-2,1,100\n" }
            )
        }
        // Ethanol 1 is at 13.5 degrees: 13.5 - 2.0 = 11.5 gives 12.0, 16 counts.
        assertEquals(mapOf(portInjection + cell to 16), agentKnock(log, tables))
    }

}
