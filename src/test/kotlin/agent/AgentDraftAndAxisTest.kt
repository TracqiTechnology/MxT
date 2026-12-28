package agent

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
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
