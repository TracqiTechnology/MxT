package agent

import data.model.EcuPlatform
import data.profile.MapDefinitionRef
import data.project.Car
import data.project.CarDefinitions
import data.project.DefinitionEntry
import data.project.MapAssignment
import data.project.ProjectStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val STOCK = "binaries/me7/8D0907551M-0002.bin"
private const val XDF = "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"

class AgentDraftAndAxisTest {
    private fun MxTAgentEngine.ok(name: String, configure: JsonObjectBuilder.() -> Unit): JsonObject =
        callTool(name, buildJsonObject(configure))
            .also { assertTrue(it["ok"]!!.jsonPrimitive.boolean, "$it") }

    private fun MxTAgentEngine.project(action: String, configure: JsonObjectBuilder.() -> Unit = {}) =
        ok("mxt_project") { put("action", action); configure() }

    private fun MxTAgentEngine.activeRevision() =
        ok("mxt_status") {}["car"]!!.jsonObject["active_revision"]!!.jsonPrimitive.int

    private fun car(store: ProjectStore, definition: File, stock: String = STOCK) = store.createCar(
        store.addCustomer("Shop").id, "S4", EcuPlatform.ME7, File(stock),
        CarDefinitions(xdf = definition.absolutePath), Car.NO_PROFILE, null,
    )

    private class TwoDefinitions(val root: File, val carId: String, val a: DefinitionEntry, val b: DefinitionEntry)

    /** A car with definitions A and B, each with its own map assignments; its revisions record A. */
    private fun twoDefinitions(dir: File): TwoDefinitions {
        val root = File(dir, "store")
        val store = ProjectStore(root)
        val first = File(XDF).copyTo(File(dir, "a.xdf"))
        val second = File(XDF).copyTo(File(dir, "b.xdf"))
        val car = car(store, first)
        val a = store.addDefinition(car.id, CarDefinitions(xdf = first.absolutePath))
        val b = store.addDefinition(
            car.id, CarDefinitions(xdf = second.absolutePath),
            maps = mapOf("KFMIOP" to MapAssignment("KFMIOP", "B's torque map", "%")),
            kfzwSwitchMaps = listOf(MapDefinitionRef("KFZW", "B's timing map", "grad KW")),
        )
        val withMaps = a.copy(
            maps = mapOf("KFMIOP" to MapAssignment("KFMIOP", "A's torque map", "%")),
            kfzwSwitchMaps = listOf(MapDefinitionRef("KFZW", "A's timing map", "grad KW")),
        )
        store.updateCar(car.id) { c ->
            c.copy(
                definitionLibrary = c.definitionLibrary.map { if (it.id == a.id) withMaps else it },
                revisions = c.revisions.map { it.copy(definitionId = a.id) },
            )
        }
        return TwoDefinitions(root, car.id, withMaps, b)
    }

    private fun TwoDefinitions.putInUse(entry: DefinitionEntry) {
        ProjectStore(root).updateCar(carId) {
            it.copy(
                definitions = entry.definitions,
                setup = it.setup.copy(maps = entry.maps, kfzwSwitchMaps = entry.kfzwSwitchMaps),
            )
        }
    }

    private fun TwoDefinitions.car() = ProjectStore(root).cars.value.single()

    private fun TwoDefinitions.draftDir() = File(ProjectStore(root).carDir(carId), "draft")

    /**
     * A draft of Rev. 0 that records A, left as the agent left one before #529: its BIN is the car's working BIN
     * and B is in use.
     */
    private fun draftLeftOnAnotherDefinition(dir: File): TwoDefinitions {
        val two = twoDefinitions(dir)
        MxTAgentEngine(storeRoot = two.root).use { engine ->
            engine.project("create_draft") { put("car_id", two.carId); put("from_revision", 0) }
        }
        two.putInUse(two.b)
        val draftJson = File(two.draftDir(), "draft.json").readText()
        assertTrue(two.a.id in draftJson, draftJson)
        assertEquals(two.draftDir().absoluteFile, File(two.car().workingBin!!).absoluteFile.parentFile)
        assertEquals(two.b.definitions, two.car().definitions)
        return two
    }

    private fun TwoDefinitions.assertRevisionOneRecords(entry: DefinitionEntry) {
        val after = car()
        assertEquals(entry.id, after.revisions.single { it.number == 1 }.definitionId)
        assertEquals(entry.definitions.xdf, after.definitions.xdf)
        assertEquals(entry.maps, after.setup.maps)
        assertEquals(entry.kfzwSwitchMaps, after.setup.kfzwSwitchMaps)
    }

    @Test
    fun `open_car puts an open draft's own definition in use, so finish_draft records it`(@TempDir dir: File) {
        val two = draftLeftOnAnotherDefinition(dir)

        MxTAgentEngine(storeRoot = two.root).use { engine ->
            val opened = engine.project("open_car") { put("car_id", two.carId) }
            assertEquals("a.xdf", opened["definition"]!!.jsonPrimitive.content)
            engine.project("finish_draft") { put("name", "Stage 1") }
        }

        two.assertRevisionOneRecords(two.a)
    }

    @Test
    fun `create_draft that returns the draft there is puts its definition in use`(@TempDir dir: File) {
        val two = draftLeftOnAnotherDefinition(dir)

        MxTAgentEngine(storeRoot = two.root).use { engine ->
            val draft = engine.project("create_draft") { put("car_id", two.carId) }
            assertEquals(1, draft["draft_number"]!!.jsonPrimitive.int)
            engine.project("finish_draft") { put("name", "Stage 1") }
        }

        two.assertRevisionOneRecords(two.a)
    }

    @Test
    fun `opening a revision without its draft changes nothing on disk`(@TempDir dir: File) {
        val two = draftLeftOnAnotherDefinition(dir)
        val carFile = File(ProjectStore(two.root).carDir(two.carId), "car.json")
        fun draftFiles() = two.draftDir().listFiles()!!.associate { it.name to it.readBytes().toList() }
        val carBefore = carFile.readText()
        val draftBefore = draftFiles()

        MxTAgentEngine(storeRoot = two.root).use { engine ->
            engine.project("open_car") { put("car_id", two.carId); put("revision", 0) }
        }

        assertEquals(carBefore, carFile.readText())
        assertEquals(draftBefore, draftFiles())
    }

    @Test
    fun `a draft with no recorded definition keeps the one in use`(@TempDir dir: File) {
        val two = draftLeftOnAnotherDefinition(dir)
        val draftJson = File(two.draftDir(), "draft.json")
        val recorded = Json.parseToJsonElement(draftJson.readText()).jsonObject
        draftJson.writeText(JsonObject(recorded - "definitionId").toString())

        MxTAgentEngine(storeRoot = two.root).use { engine ->
            engine.project("open_car") { put("car_id", two.carId) }
            engine.project("finish_draft") { put("name", "Stage 1") }
        }

        two.assertRevisionOneRecords(two.b)
    }

    @Test
    fun `create_draft from a revision takes that definition's map assignments`(@TempDir dir: File) {
        val two = twoDefinitions(dir)
        two.putInUse(two.b)

        MxTAgentEngine(storeRoot = two.root).use { engine ->
            engine.project("create_draft") { put("car_id", two.carId); put("from_revision", 0) }
        }

        assertEquals(two.a.definitions.xdf, two.car().definitions.xdf)
        assertEquals(two.a.maps, two.car().setup.maps)
        assertEquals(two.a.kfzwSwitchMaps, two.car().setup.kfzwSwitchMaps)
    }

    @Test
    fun `discard_draft in a new session makes the draft's parent the active revision`(@TempDir dir: File) {
        val root = File(dir, "store")
        val store = ProjectStore(root)
        val car = car(store, File(XDF))
        store.importRevision(car.id, File(STOCK), "Second", null, onTheCar = false, parent = 0)
        store.setActiveRevision(car.id, 0)

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("create_draft") { put("car_id", car.id); put("from_revision", 1) }
        }
        assertEquals(0, ProjectStore(root).cars.value.single().activeRevision)

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("open_car") { put("car_id", car.id) }
            engine.project("discard_draft")
            assertEquals(1, engine.activeRevision())
        }
    }

    @Test
    fun `a draft the agent makes and finishes records its parent revision's definition`(@TempDir dir: File) {
        val root = File(dir, "store")
        val store = ProjectStore(root)
        val recorded = File(XDF).copyTo(File(dir, "recorded.xdf"))
        val other = File(XDF).copyTo(File(dir, "other.xdf"))
        val car = car(store, recorded)
        val a = store.addDefinition(car.id, CarDefinitions(xdf = recorded.absolutePath))
        val b = store.addDefinition(car.id, CarDefinitions(xdf = other.absolutePath))
        store.updateCar(car.id) { c ->
            c.copy(definitions = b.definitions, revisions = c.revisions.map { it.copy(definitionId = a.id) })
        }

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("create_draft") { put("car_id", car.id); put("from_revision", 0) }
            engine.project("finish_draft") { put("name", "Stage 1") }
        }

        val after = ProjectStore(root).cars.value.single()
        assertEquals(a.id, after.revisions.single { it.number == 1 }.definitionId)
        assertEquals(recorded.absolutePath, after.definitions.xdf)
    }

    @Test
    fun `active_revision follows the BIN that create_draft and discard_draft leave open`(@TempDir dir: File) {
        val root = File(dir, "store")
        val store = ProjectStore(root)
        val car = car(store, File(XDF))
        store.importRevision(car.id, File(STOCK), "Second", null, onTheCar = false, parent = 0)

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("open_car") { put("car_id", car.id); put("revision", 0) }
            engine.project("create_draft") { put("from_revision", 1) }
            assertEquals(1, engine.activeRevision(), "after create_draft")
            engine.project("discard_draft")
            assertEquals(1, engine.activeRevision(), "after discard_draft")
            assertEquals(1, engine.project("create_draft")["parent_revision"]!!.jsonPrimitive.int)
        }
    }

    /**
     * The 5120-sensor stock BIN holds the words 3200 .. 12800 at 0x12B26. KFLDIMX's own axis is 0.039063 * X,
     * so 125 .. 500 hPa; the XDF's table "Axis: hPa (KFLDIMX)" reads them with 0.078126 * X, so 250 .. 1000 hPa.
     */
    @Test
    fun `mxt_optimize names the KFLDIMX axis conflict and the scale it used`(@TempDir dir: File) {
        val root = File(dir, "store")
        val car = car(ProjectStore(root), File(XDF), "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin")

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.project("open_car") { put("car_id", car.id); put("revision", 0) }
            AgentLogAndDynoService.setLogFiles(
                engine, listOf(File("example/me7/logs/me7/log_typical_20180722_131032.csv")), replace = true
            )
            val warnings = engine.ok("mxt_optimize") {}["warnings"]!!.jsonArray.map { it.jsonPrimitive.content }
            val warning = warnings.singleOrNull { "Axis: hPa (KFLDIMX)" in it }
            assertTrue(warning != null, "$warnings")
            for (part in listOf("0x12B26", "250–1000 hPa", "binned on its own axis, 125–500 hPa")) {
                assertTrue(part in warning, "missing $part in: $warning")
            }
        }
    }
}
