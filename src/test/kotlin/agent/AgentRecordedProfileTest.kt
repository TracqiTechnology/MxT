package agent

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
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
import support.RecordedProfileLogCar
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentRecordedProfileTest {
    @Test
    fun `ME7 Boost Control reads the unsaved profile's RPM and throttle threshold`(@TempDir dir: File) {
        checkBoostControl(RecordedProfileLogCar(dir, EcuPlatform.ME7), "mxt_calibrate_me7")
    }

    @Test
    fun `MED17 Boost Control reads the unsaved profile's RPM and throttle threshold`(@TempDir dir: File) {
        checkBoostControl(RecordedProfileLogCar(dir, EcuPlatform.MED17), "mxt_calibrate_med17")
    }

    @Test
    fun `saved car settings own the headers even if a recorded profile defines others`(@TempDir dir: File) {
        for (family in listOf(EcuPlatform.ME7, EcuPlatform.MED17)) {
            val fixture = RecordedProfileLogCar(File(dir, family.name).apply { mkdir() }, family)
            fixture.store.updateCar(fixture.car.id) {
                it.copy(setup = it.setup.copy(settings = ConfigurationProfile(name = "Car settings")))
            }
            val before = fixture.carJson.readBytes()
            MxTAgentEngine(storeRoot = fixture.root).use { engine ->
                engine.open(fixture.car.id)
                val config = engine.currentLogHeaderConfig()
                assertEquals("nmot", config.me7.entries.single { it.key.name == "RPM_COLUMN_HEADER" }.value)
                assertEquals("nmot_w", config.med17.entries.single { it.key.name == "RPM_COLUMN_HEADER" }.value)
            }
            assertContentEquals(before, fixture.carJson.readBytes())
        }
    }

    private fun checkBoostControl(fixture: RecordedProfileLogCar, tool: String) {
        val before = fixture.carJson.readBytes()
        MxTAgentEngine(storeRoot = fixture.root).use { engine ->
            engine.open(fixture.car.id)
            assertNull(engine.activeCar()!!.setup.settings)
            engine.load(fixture.customLog)
            val result = engine.callTool(tool, buildJsonObject {
                put("calculator", "ldrpid")
                put("filter_transients", false)
            })
            assertTrue(result.getValue("ok").jsonPrimitive.boolean, "$result")
            val samples = result.getValue("diagnostics").jsonArray.sumOf {
                it.jsonObject.getValue("samples").jsonPrimitive.int
            }
            assertEquals(120, samples, "All synthetic rows are above the profile threshold")
            engine.load(fixture.defaultLog)
            val refused = engine.callTool(tool, buildJsonObject { put("calculator", "ldrpid") })
            assertFalse(refused.getValue("ok").jsonPrimitive.boolean, "$refused")
        }
        assertContentEquals(before, fixture.carJson.readBytes())
    }

    private fun MxTAgentEngine.open(carId: String) = call("mxt_project") {
        put("action", "open_car")
        put("car_id", carId)
    }

    private fun MxTAgentEngine.load(file: File) = call("mxt_logs") {
        put("action", "load")
        put("path", file.absolutePath)
    }

    private fun MxTAgentEngine.call(tool: String, args: JsonObjectBuilder.() -> Unit) =
        callTool(tool, buildJsonObject(args)).also { assertTrue(it.getValue("ok").jsonPrimitive.boolean, "$it") }
}
