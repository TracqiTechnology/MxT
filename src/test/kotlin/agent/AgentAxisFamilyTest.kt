package agent

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.ProjectStore
import ecu.api.CalibrationStrategy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The families of a MED17 car through the agent's tools. The stock definition lists KFZW at 0x200 and KFZWOP at
 * 0x600, the DS1 definition KFZW, KFZWMN at 0x700 and ten switch tables from 0x400 on, which show that the BIN is a
 * DS1 one. All are 2 rows of 8 little-endian 16-bit cells on the load axis at 0x100.
 */
class AgentAxisFamilyTest {
    @TempDir
    lateinit var tmp: File

    private val oneToEight = listOf(10, 20, 30, 40, 50, 60, 70, 80)
    private val stretched = listOf(10, 20, 30, 40, 60, 80, 90, 100)
    private val ignition = listOf(0, 2, 4, 6, 8, 10, 12, 14)
    private val between = listOf(1, 3, 5, 7, 9, 11, 13, 15)
    private val betweenAfter = listOf(1, 3, 5, 7, 11, 15, 17, 19)

    private val switchTables = List(10) { "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline $it" to 0x400 + 0x20 * it }

    private val root by lazy { File(tmp, "store") }
    private lateinit var carId: String
    private lateinit var ds1Id: String

    private fun table(name: String, address: Int) = """
        <XDFTABLE uniqueid="0x${address.toString(16)}"><title>$name</title><description>$name</description>
        <XDFAXIS id="x" uniqueid="0x0"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x100" mmedelementsizebits="16" mmedcolcount="8"/><indexcount>8</indexcount><units>%</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
        <XDFAXIS id="y" uniqueid="0x0"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x120" mmedelementsizebits="16" mmedrowcount="2"/><indexcount>2</indexcount><units>rpm</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
        <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x${address.toString(16)}" mmedelementsizebits="16" mmedrowcount="2" mmedcolcount="8"/><units>Grad KW</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
        </XDFTABLE>
    """.trimIndent()

    private fun xdf(file: String, vararg tables: String) = File(tmp, file).apply {
        writeText("<XDFFORMAT version=\"1.60\">${tables.joinToString("")}</XDFFORMAT>")
    }

    private fun ByteArray.put(address: Int, values: List<Int>) = values.forEachIndexed { i, value ->
        this[address + 2 * i] = (value and 0xFF).toByte()
        this[address + 2 * i + 1] = ((value shr 8) and 0xFF).toByte()
    }

    private fun File.values(address: Int, size: Int): List<Int> = readBytes().let { bytes ->
        List(size) { i ->
            (bytes[address + 2 * i + 1].toInt() shl 8) or (bytes[address + 2 * i].toInt() and 0xFF)
        }
    }

    /** A DS1 car whose Rev. 0 is paired with the stock definition and has the DS1 one in its library. */
    private fun car(copies: Boolean = false, erased: List<Int> = emptyList()) {
        val bytes = ByteArray(0x1000) { ((it * 31 + 17) and 0x7F).toByte() }.apply {
            put(0x100, oneToEight)
            put(0x120, listOf(1000, 2000))
            put(0x200, ignition + ignition)
            switchTables.forEach { (_, address) -> put(address, between + between) }
            put(0x600, between + between)
            put(0x700, between + between)
            erased.forEach { fill(0xFF.toByte(), it, it + 0x20) }
            if (copies) {
                put(0x220, between + between)
                put(0x240, ignition + ignition)
            }
        }
        val bin = File(tmp, "stock.bin").apply { writeBytes(bytes) }
        val stock = xdf("stock.xdf", table("KFZW", 0x200), table("KFZWOP", 0x600))
        val ds1 = xdf("ds1.xdf", table("KFZW", 0x200), table("KFZWMN", 0x700), *Array(switchTables.size) { table(switchTables[it].first, switchTables[it].second) })
        val store = ProjectStore(root)
        carId = store.createCar(
            store.addCustomer("Shop").id, "A3", EcuPlatform.MED17, bin, CarDefinitions(xdf = stock.absolutePath),
            Car.NO_PROFILE, null, setup = CarSetup(calibrationStrategy = CalibrationStrategy.DS1),
        ).id
        ds1Id = store.addDefinition(carId, CarDefinitions(xdf = ds1.absolutePath)).id
    }

    private fun MxTAgentEngine.call(tool: String, args: JsonObjectBuilder.() -> Unit): JsonObject =
        callTool(tool, buildJsonObject(args)).also { assertTrue(it["ok"]!!.jsonPrimitive.boolean, "$tool: $it") }

    private fun MxTAgentEngine.project(action: String, args: JsonObjectBuilder.() -> Unit = {}) =
        call("mxt_project") { put("action", action); put("car_id", carId); args() }

    private fun MxTAgentEngine.stretchKfzw(args: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
        put("map_name", "KFZW")
        // With the DS1 definition loaded, the name alone finds the switch table.
        put("address_hex", "0x200")
        putJsonArray("x_axis") { stretched.forEach { add(it) } }
        args()
    }.let { callTool("mxt_write_map", it) }

    private fun MxTAgentEngine.draftBin() = File(project("create_draft")["draft_bin"]!!.jsonPrimitive.content)

    /** Rev. 1 is being drafted on Rev. 0 when the user picks the DS1 definition in the app. */
    private fun draftThenSwitchToDs1() {
        car()
        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("open_car")
            engine.draftBin()
        }
        ProjectStore(root).updateCar(carId) { car ->
            car.copy(definitions = car.effectiveLibrary().single { it.id == ds1Id }.definitions)
        }
    }

    private fun MxTAgentEngine.assertEveryDefinitionMoves(draft: File) {
        val written = stretchKfzw()
        assertTrue(written["written"]!!.jsonPrimitive.boolean, "$written")
        assertEquals(stretched, draft.values(0x100, 8))
        for ((name, address) in switchTables) assertEquals(betweenAfter + betweenAfter, draft.values(address, 16), name)
        assertEquals(betweenAfter + betweenAfter, draft.values(0x600, 16), "the stock definition's KFZWOP")
        assertEquals(betweenAfter + betweenAfter, draft.values(0x700, 16), "the DS1 definition's KFZWMN")
    }

    @Test
    fun `open_car moves the maps of the definition the user switched to`() {
        draftThenSwitchToDs1()

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("open_car")
            engine.assertEveryDefinitionMoves(File(engine.activeBinFile!!.path))
        }
    }

    @Test
    fun `create_draft on an open draft moves the maps of the definition the user switched to`() {
        draftThenSwitchToDs1()

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.assertEveryDefinitionMoves(engine.draftBin())
        }
    }

    @Test
    fun `a draft made from another revision keeps the families of every definition`() {
        car()
        val store = ProjectStore(root)
        val ds1Revision = store.importRevision(carId, File(tmp, "stock.bin"), "DS1", null, onTheCar = false, parent = 0)
        store.setRevisionDefinition(carId, ds1Revision.number, ds1Id)

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("open_car") { put("revision", ds1Revision.number) }
            val draft = File(
                engine.project("create_draft") { put("from_revision", 0) }["draft_bin"]!!.jsonPrimitive.content
            )
            engine.assertEveryDefinitionMoves(draft)
        }
    }

    /** Its tables are on the load axis too, but the BIN is erased where they lie. */
    @Test
    fun `a DS1 definition for another DS1 file adds none of its tables to a write`() {
        val elsewhere = List(10) { 0x800 + 0x20 * it }
        car(erased = elsewhere)
        val other = xdf(
            "other-ds1.xdf", table("KFZW", 0x200),
            *Array(elsewhere.size) { table(switchTables[it].first, elsewhere[it]) },
        )
        ProjectStore(root).addDefinition(carId, CarDefinitions(xdf = other.absolutePath))

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("open_car")
            val draft = engine.draftBin()
            engine.assertEveryDefinitionMoves(draft)
            for (address in elsewhere) assertEquals(List(16) { -1 }, draft.values(address, 16))
        }
    }

    @Test
    fun `write_map lists the copies of the map it writes and not the map itself`() {
        car(copies = true)
        val expected = (listOf("KFZW (z 0x220)", "KFZW (z 0x240)", "KFZWMN", "KFZWOP") + switchTables.map { it.first }).sorted()

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("open_car")
            engine.draftBin()
            fun JsonObject.siblings() = this["shared_axis_siblings"]!!.jsonArray.map { it.jsonPrimitive.content }.sorted()

            val refused = engine.stretchKfzw { put("confirm_shared_axes", false) }
            assertFalse(refused["ok"]!!.jsonPrimitive.boolean, "$refused")
            assertFalse("z 0x200" in refused.toString(), "$refused")
            assertTrue("KFZW (z 0x220)" in refused.toString(), "$refused")
            assertEquals(expected, engine.stretchKfzw { put("dry_run", true) }.siblings())
            assertEquals(expected, engine.stretchKfzw().siblings())
        }
    }
}
