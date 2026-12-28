package agent

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.ProjectStore
import domain.model.platform.CalibrationPlatform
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
    private val ignitionAfter = listOf(0, 2, 4, 6, 10, 14, 16, 18)
    private val betweenAfter = listOf(1, 3, 5, 7, 11, 15, 17, 19)

    /** Where a DS1 definition for another file puts its switch tables, and what this file has there: no table. */
    private val elsewhere = List(10) { 0x800 + 0x20 * it }
    private val otherData = List(16) { 51_000 + 500 * it }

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
            ((bytes[address + 2 * i + 1].toInt() and 0xFF) shl 8) or (bytes[address + 2 * i].toInt() and 0xFF)
        }
    }

    private fun bin(name: String, copies: Boolean = false, erased: List<Int> = emptyList()): File {
        val bytes = ByteArray(0x1000) { ((it * 31 + 17) and 0x7F).toByte() }.apply {
            put(0x100, oneToEight)
            put(0x120, listOf(1000, 2000))
            put(0x200, ignition + ignition)
            switchTables.forEach { (_, address) -> put(address, between + between) }
            put(0x600, between + between)
            put(0x700, between + between)
            elsewhere.forEach { put(it, otherData) }
            erased.forEach { fill(0xFF.toByte(), it, it + 0x20) }
            if (copies) {
                put(0x220, between + between)
                put(0x240, ignition + ignition)
            }
        }
        return File(tmp, name).apply { writeBytes(bytes) }
    }

    /** A DS1 car whose Rev. 0 is paired with the stock definition and has the DS1 one in its library. */
    private fun car(
        copies: Boolean = false,
        erased: List<Int> = emptyList(),
        strategy: CalibrationStrategy? = CalibrationStrategy.DS1,
        ds1Tables: List<Pair<String, Int>> = switchTables,
    ) {
        val bin = bin("stock.bin", copies, erased)
        val stock = xdf("stock.xdf", table("KFZW", 0x200), table("KFZWOP", 0x600))
        val ds1 = xdf("ds1.xdf", table("KFZW", 0x200), table("KFZWMN", 0x700), *Array(ds1Tables.size) { table(ds1Tables[it].first, ds1Tables[it].second) })
        val store = ProjectStore(root)
        carId = store.createCar(
            store.addCustomer("Shop").id, "A3", EcuPlatform.MED17, bin, CarDefinitions(xdf = stock.absolutePath),
            Car.NO_PROFILE, null, setup = CarSetup(calibrationStrategy = strategy),
        ).id
        ds1Id = store.addDefinition(carId, CarDefinitions(xdf = ds1.absolutePath)).id
    }

    private fun MxTAgentEngine.call(tool: String, args: JsonObjectBuilder.() -> Unit): JsonObject =
        callTool(tool, buildJsonObject(args)).also { assertTrue(it["ok"]!!.jsonPrimitive.boolean, "$tool: $it") }

    private fun MxTAgentEngine.project(action: String, args: JsonObjectBuilder.() -> Unit = {}) =
        call("mxt_project") { put("action", action); put("car_id", carId); args() }

    // With the DS1 definition loaded, the name alone finds the switch table.
    private fun MxTAgentEngine.stretchKfzw(args: JsonObjectBuilder.() -> Unit = {}) = stretch("KFZW", 0x200, args)

    private fun MxTAgentEngine.stretch(name: String, address: Int, args: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
        put("map_name", name)
        put("address_hex", "0x${address.toString(16)}")
        putJsonArray("x_axis") { stretched.forEach { add(it) } }
        args()
    }.let { callTool("mxt_write_map", it) }

    private fun MxTAgentEngine.draftBin() = File(project("create_draft")["draft_bin"]!!.jsonPrimitive.content)

    /** Rev. 1 is being drafted on Rev. 0 when the user picks the DS1 definition in the app. */
    private fun draftThenSwitchToDs1(strategy: CalibrationStrategy? = CalibrationStrategy.DS1) {
        car(strategy = strategy)
        draftThenSwitchTo { ds1Id }
    }

    private fun draftThenSwitchTo(definition: () -> String) {
        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("open_car")
            engine.draftBin()
        }
        ProjectStore(root).updateCar(carId) { car ->
            car.copy(definitions = car.effectiveLibrary().single { it.id == definition() }.definitions)
        }
    }

    /** Adds the DS1 definition for another file, whose tables lie [elsewhere]. */
    private fun addForeignDs1(): String = ProjectStore(root).addDefinition(
        carId,
        CarDefinitions(
            xdf = xdf(
                "other-ds1.xdf", table("KFZW", 0x200),
                *Array(elsewhere.size) { table(switchTables[it].first, elsewhere[it]) },
            ).absolutePath,
        ),
    ).id

    private fun MxTAgentEngine.names() = mapList.map { it.first.tableName }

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

    /** Four tables are too few to tell whether the BIN holds them. */
    @Test
    fun `write_map names the DS1 tables it leaves as they are`() {
        car(ds1Tables = switchTables.take(4))

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("open_car")
            val draft = engine.draftBin()

            val written = engine.stretchKfzw { put("confirm_shared_axes", true) }

            assertEquals(
                listOf("ds1.xdf: 4 tables left as they are"),
                written["tables_left_as_they_are"]?.jsonArray?.map { it.jsonPrimitive.content },
                "$written",
            )
            assertEquals(stretched, draft.values(0x100, 8))
            for ((name, address) in switchTables.take(4)) assertEquals(between + between, draft.values(address, 16), name)
        }
    }

    /** Its tables are on the load axis too, but the BIN has other data where they lie. */
    @Test
    fun `a DS1 definition for another DS1 file adds none of its tables to a write`() {
        car()
        addForeignDs1()

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("open_car")
            val draft = engine.draftBin()
            engine.assertEveryDefinitionMoves(draft)
            for (address in elsewhere) assertEquals(otherData, draft.values(address, 16))
        }
    }

    @Test
    fun `a draft on the stock definition keeps its DS1 tables when a DS1 car is switched to the DS1 definition`() =
        draftKeepsItsDs1Tables(CalibrationStrategy.DS1)

    @Test
    fun `a draft on the stock definition keeps its DS1 tables when a car without a setting is switched to the DS1 definition`() =
        draftKeepsItsDs1Tables(strategy = null)

    /** The draft is still read with the stock definition, so only the library's DS1 definition tells that the BIN is DS1. */
    private fun draftKeepsItsDs1Tables(strategy: CalibrationStrategy?) {
        draftThenSwitchToDs1(strategy)

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("open_car")
            assertEquals(emptyList(), switchTables.map { it.first } - engine.names().toSet())
            engine.assertEveryDefinitionMoves(engine.activeBinFile!!)
        }
    }

    @Test
    fun `a draft takes no table of a DS1 definition for another file that a DS1 car is switched to`() =
        draftTakesNoForeignTable(CalibrationStrategy.DS1)

    @Test
    fun `a draft takes no table of a DS1 definition for another file that a car without a setting is switched to`() =
        draftTakesNoForeignTable(strategy = null)

    private fun draftTakesNoForeignTable(strategy: CalibrationStrategy?) {
        car(strategy = strategy)
        val foreign = addForeignDs1()
        draftThenSwitchTo { foreign }

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("open_car")
            engine.assertEveryDefinitionMoves(engine.activeBinFile!!)
            for (address in elsewhere) assertEquals(otherData, engine.activeBinFile!!.values(address, 16))
        }
    }

    /** Rev. 0 is a stock BIN on the stock definition, Rev. 1 a DS1 BIN on the DS1 one or on the stock one too. */
    private fun stockAndDs1Revisions(onDs1: Boolean): Int {
        car(copies = true, erased = switchTables.map { it.second }, strategy = null)
        val store = ProjectStore(root)
        return store.importRevision(carId, bin("ds1.bin"), "DS1", null, onTheCar = false, parent = 0).number
            .also { if (onDs1) store.setRevisionDefinition(carId, it, ds1Id) }
    }

    @Test
    fun `a draft of a stock revision is written as stock after a DS1 revision on the DS1 definition was open`() =
        stockDraftAfterDs1Revision(onDs1 = true)

    @Test
    fun `a draft of a stock revision is written as stock after a DS1 revision on the stock definition was open`() =
        stockDraftAfterDs1Revision(onDs1 = false)

    private fun stockDraftAfterDs1Revision(onDs1: Boolean) {
        val ds1 = stockAndDs1Revisions(onDs1)

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("open_car") { put("revision", ds1) }
            assertEquals(CalibrationPlatform.MED17_DS1, engine.binaryPlatform)
            val draft = File(engine.project("create_draft") { put("from_revision", 0) }["draft_bin"]!!.jsonPrimitive.content)

            assertEquals(CalibrationPlatform.STOCK, engine.binaryPlatform)
            assertEquals(listOf("KFZW", "KFZWOP"), engine.names())
            val written = engine.stretchKfzw()
            assertTrue(written["ok"]!!.jsonPrimitive.boolean, "$written")
            assertEquals(stretched, draft.values(0x100, 8))
            assertEquals(betweenAfter + betweenAfter, draft.values(0x600, 16), "KFZWOP")
            assertEquals(betweenAfter + betweenAfter, draft.values(0x700, 16), "the DS1 definition's KFZWMN")
            assertEquals(betweenAfter + betweenAfter, draft.values(0x220, 16), "the first found copy of KFZW")
            assertEquals(ignitionAfter + ignitionAfter, draft.values(0x240, 16), "the second found copy of KFZW")
            for ((name, address) in switchTables) assertEquals(List(16) { 0xFFFF }, draft.values(address, 16), name)
        }
    }

    @Test
    fun `a draft of a DS1 revision on the DS1 definition moves the DS1 tables after a stock revision was open`() =
        ds1DraftAfterStockRevision(onDs1 = true)

    @Test
    fun `a draft of a DS1 revision on the stock definition moves the DS1 tables after a stock revision was open`() =
        ds1DraftAfterStockRevision(onDs1 = false)

    private fun ds1DraftAfterStockRevision(onDs1: Boolean) {
        val ds1 = stockAndDs1Revisions(onDs1)

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("open_car") { put("revision", 0) }
            assertEquals(CalibrationPlatform.STOCK, engine.binaryPlatform)
            val draft = File(engine.project("create_draft") { put("from_revision", ds1) }["draft_bin"]!!.jsonPrimitive.content)

            assertEquals(CalibrationPlatform.MED17_DS1, engine.binaryPlatform)
            assertEquals(if (onDs1) "ds1.xdf" else "stock.xdf", engine.definitionFile?.name)
            engine.assertEveryDefinitionMoves(draft)
        }
    }

    /** On a stock BIN a definition with switch tables alone shows no map. */
    @Test
    fun `a draft of a DS1 revision has its maps after a stock revision that shows none was open`() {
        val ds1 = stockAndDs1Revisions(onDs1 = false)
        val store = ProjectStore(root)
        val switchOnly = xdf("switch.xdf", *Array(switchTables.size) { table(switchTables[it].first, switchTables[it].second) })
        val switchOnlyId = store.addDefinition(carId, CarDefinitions(xdf = switchOnly.absolutePath)).id
        for (revision in listOf(0, ds1)) store.setRevisionDefinition(carId, revision, switchOnlyId)

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("open_car") { put("revision", 0) }
            assertEquals(emptyList(), engine.names())
            val draft = File(engine.project("create_draft") { put("from_revision", ds1) }["draft_bin"]!!.jsonPrimitive.content)

            assertEquals(switchTables.map { it.first }, engine.names())
            val written = engine.stretch(switchTables[0].first, switchTables[0].second)
            assertTrue(written["ok"]!!.jsonPrimitive.boolean, "$written")
            assertEquals(stretched, draft.values(0x100, 8))
            for ((name, address) in switchTables.drop(1)) assertEquals(betweenAfter + betweenAfter, draft.values(address, 16), name)
            assertEquals(ignitionAfter + ignitionAfter, draft.values(0x200, 16), "the stock definition's KFZW")
        }
    }

    /** With only three switch tables the BIN does not tell what it is. The definition decides, and that is the draft's. */
    @Test
    fun `a draft on the DS1 definition writes its DS1 tables while the car is on the stock definition`() {
        val three = switchTables.take(3)
        car(strategy = null, ds1Tables = three)
        ProjectStore(root).setRevisionDefinition(carId, 0, ds1Id)

        MxTAgentEngine(storeRoot = root).use { engine ->
            assertEquals("stock.xdf", File(engine.store.cars.value.single().definitions.xdf!!).name)
            val draft = engine.draftBin()
            assertEquals("ds1.xdf", engine.definitionFile?.name)
            val written = engine.stretchKfzw()
            assertTrue(written["ok"]!!.jsonPrimitive.boolean, "$written")
            for ((name, address) in three) assertEquals(betweenAfter + betweenAfter, draft.values(address, 16), name)
        }
    }

    /** The draft of Rev. 0 was opened with the DS1 definition, as the app records it when the user picks one. */
    @Test
    fun `discard_draft reads the parent revision with its own definition`() {
        car()
        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("open_car")
            engine.draftBin()
        }
        val json = File(ProjectStore(root).carDir(carId), "draft/draft.json")
        val stockId = ProjectStore(root).cars.value.single().definitionFor(0)!!.id
        json.writeText(json.readText().also { assertTrue(stockId in it, it) }.replace(stockId, ds1Id))

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("open_car")
            assertEquals("ds1.xdf", engine.definitionFile?.name)
            engine.project("discard_draft")

            assertEquals("stock.xdf", engine.definitionFile?.name)
            assertEquals(listOf("KFZW", "KFZWOP") + switchTables.map { it.first }, engine.names())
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
