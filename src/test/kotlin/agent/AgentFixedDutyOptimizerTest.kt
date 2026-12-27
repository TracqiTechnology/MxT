package agent

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentFixedDutyOptimizerTest {
    @Test
    fun `proposal and apply both keep the boost maps of a held run`(@TempDir dir: File) {
        val root = File(dir, "store")
        val store = ProjectStore(root)
        val stock = File("binaries/me7/8D0907551M-0002.bin")
        val definition = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")
        val car = store.createCar(
            store.addCustomer("Shop").id, "S4", EcuPlatform.ME7, stock,
            CarDefinitions(xdf = definition.absolutePath), Car.NO_PROFILE, null
        )
        val run = File(dir, "run.bin")
        // Stock 551M KFLDRL stores 160 little-endian 0.005%-steps. 10% is 2000 (0x07d0).
        run.writeBytes(stock.readBytes().also { bytes ->
            repeat(160) { cell ->
                bytes[0x1D7AE + 2 * cell] = 0xd0.toByte()
                bytes[0x1D7AE + 2 * cell + 1] = 0x07
            }
        })
        store.importRevision(car.id, run, "Held at 10%", null, onTheCar = false, parent = 0)
        MxTAgentEngine(storeRoot = root).use { engine ->
            fun project(action: String, configure: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
                engine.callTool("mxt_project", buildJsonObject { put("action", action); configure() })
                    .also { assertTrue(it["ok"]!!.jsonPrimitive.boolean, "$it") }
            project("open_car") { put("car_id", car.id); put("revision", 1) }
            project("create_draft") { put("from_revision", 1) }
            val draft = requireNotNull(engine.activeBinFile)
            val before = draft.readBytes()
            AgentLogAndDynoService.setLogFiles(
                engine, listOf(File("example/me7/logs/me7/log_typical_20180722_131032.csv")), replace = true
            )
            for (dryRun in listOf(true, false)) {
                val response = engine.callTool("mxt_optimize", buildJsonObject {
                    put("apply_to_draft", !dryRun)
                    put("dry_run", dryRun)
                    put("targets", kotlinx.serialization.json.JsonArray(listOf(
                        kotlinx.serialization.json.JsonPrimitive("KFLDRL"),
                        kotlinx.serialization.json.JsonPrimitive("KFLDIMX")
                    )))
                })
                assertTrue(response["ok"]!!.jsonPrimitive.boolean, "$response")
                assertTrue(response["warnings"]!!.jsonArray.any { "holds a 10 % run" in it.jsonPrimitive.content })
                assertFalse(response["suggested_maps"]!!.jsonArray.any {
                    it.jsonObject["map"]?.jsonPrimitive?.content in setOf("KFLDRL", "KFLDIMX")
                })
                assertContentEquals(before, draft.readBytes())
            }
        }
    }
}
