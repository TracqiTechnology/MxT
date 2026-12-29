package agent

import data.model.EcuPlatform
import data.project.CarDefinitions
import data.project.ProjectStore
import domain.model.logplotter.VehicleDynoProfile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import support.writeConstantAccelMe7Csv
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The agent's Virtual Dyno settings are the ones saved with the car. */
class CarDynoProfileAgentTest {
    @TempDir
    lateinit var dir: File
    private lateinit var storeRoot: File
    private lateinit var carId: String
    private lateinit var csv: File
    private val engines = mutableListOf<MxTAgentEngine>()

    @BeforeEach
    fun makeCar() {
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        assertTrue(bin.isFile && xdf.isFile, "ME7 example fixtures are missing")
        storeRoot = File(dir, "store")
        val store = ProjectStore(storeRoot)
        carId = store.createCar(
            customerId = store.addCustomer("Shop").id,
            name = "Test car",
            family = EcuPlatform.ME7,
            stockBin = bin.copyTo(File(dir, "stock.bin")),
            definitions = CarDefinitions(xdf = xdf.copyTo(File(dir, "defs.xdf")).absolutePath),
            profileName = null,
            partNumber = "8D0907551M",
        ).id
        csv = writeConstantAccelMe7Csv(File(dir, "pull.csv"))
    }

    @AfterEach
    fun close() = engines.forEach { it.close() }

    private fun MxTAgentEngine.call(tool: String, args: JsonObjectBuilder.() -> Unit = {}): JsonObject =
        callTool(tool, buildJsonObject(args))

    private fun opened(): MxTAgentEngine = MxTAgentEngine(storeRoot = storeRoot).also { engine ->
        engines += engine
        engine.ok("mxt_project") { put("action", "open_car"); put("car_id", carId); put("load_logs", false) }
        engine.ok("mxt_logs") { put("action", "load"); put("path", csv.absolutePath) }
    }

    private fun MxTAgentEngine.ok(tool: String, args: JsonObjectBuilder.() -> Unit = {}): JsonObject =
        call(tool, args).also { assertTrue(it["ok"]!!.jsonPrimitive.boolean, "$tool failed: $it") }

    private fun MxTAgentEngine.curbLb(): Double = profile("curb_weight_lb").toDouble()

    private fun MxTAgentEngine.profile(key: String): String =
        call("mxt_status")["dyno_profile"]!!.jsonObject[key]!!.jsonPrimitive.content

    private fun carJson(): File = File(storeRoot, "cars/$carId/car.json")

    private fun savedProfile(): JsonObject? =
        Json.parseToJsonElement(carJson().readText()).jsonObject["setup"]!!.jsonObject["dynoProfile"]
            ?.takeIf { it != JsonNull }?.jsonObject

    private fun savedCurbLb(): Double = savedProfile()!!["curbWeightKg"]!!.jsonPrimitive.double * 2.20462262185

    @Test
    fun `mxt_dyno changes are saved with the car for the next session`() {
        val engine = opened()
        engine.ok("mxt_dyno") { put("curb_weight_lb", 4210.0); put("tire_size", "225/55R17") }
        assertEquals(4210.0, savedCurbLb(), 0.1)

        val next = opened()
        assertEquals(4210.0, next.curbLb(), 0.1)
        assertEquals("225/55R17", next.profile("tire_size"))
    }

    @Test
    fun `a session that has the car open uses what another one saved`() {
        val first = opened()
        opened().ok("mxt_dyno") { put("curb_weight_lb", 4300.0) }

        val result = first.ok("mxt_dyno") { put("drag_cd", 0.36) }

        assertEquals(4300.0, result["curb_weight_lb"]!!.jsonPrimitive.double, 0.1)
        assertEquals(4300.0, savedCurbLb(), 0.1)
    }

    @Test
    fun `ad-hoc logs, persist=false and aggregate sets use a value for that call only`() {
        val engine = opened()
        engine.ok("mxt_dyno")
        assertEquals(null, savedProfile(), "a run without settings saves nothing")
        val preset = engine.curbLb()

        val adHoc = engine.ok("mxt_dyno") {
            put("log_paths", buildJsonArray { add(JsonPrimitive(csv.absolutePath)) })
            put("curb_weight_lb", 3100.0)
        }
        assertEquals(3100.0, adHoc["curb_weight_lb"]!!.jsonPrimitive.double, 0.1)
        val notKept = engine.ok("mxt_dyno") { put("persist", false); put("curb_weight_lb", 3200.0) }
        assertEquals(3200.0, notKept["curb_weight_lb"]!!.jsonPrimitive.double, 0.1)
        engine.ok("mxt_aggregate_sets") {
            put("curb_weight_lb", 2900.0)
            put("cohorts", buildJsonArray {
                add(buildJsonObject {
                    put("name", "A")
                    put("files", buildJsonArray { add(JsonPrimitive(csv.absolutePath)) })
                })
            })
        }
        assertEquals(null, savedProfile())
        assertEquals(preset, engine.curbLb(), 0.1)

        engine.ok("mxt_dyno") { put("drag_cd", 0.36) }
        assertEquals(preset, savedCurbLb(), 0.1)
    }

    @Test
    fun `values no car can have are refused with the reason and nothing changes`() {
        val engine = opened()
        engine.ok("mxt_dyno") { put("curb_weight_lb", 4210.0) }
        val before = carJson().readText()

        val refused: List<Pair<String, JsonObjectBuilder.() -> Unit>> = listOf(
            "Drag" to { put("curb_weight_lb", 3000.0); put("drag_cd", 9.0) },
            "loss" to { put("vehicle_preset", "RS3"); put("drivetrain_loss_pct", 60.0) },
            "Default gear" to { put("default_gear", 9) },
            "G3" to { putJsonObject("gear_ratios") { put("3", 0.1) } },
            "Smoothing" to { put("smoothing_level", 12) },
        )
        for ((reason, args) in refused) {
            val result = engine.call("mxt_dyno", args)
            assertFalse(result["ok"]!!.jsonPrimitive.boolean, "accepted: $result")
            assertTrue(reason in result.toString(), "no '$reason' in $result")
            assertEquals(4210.0, engine.curbLb(), 0.1)
            assertEquals(before, carJson().readText())
        }
    }

    @Test
    fun `naming a preset keeps the display settings`() {
        val engine = opened()
        ProjectStore(storeRoot).updateCar(carId) {
            it.copy(setup = it.setup.copy(dynoProfile = VehicleDynoProfile.B5_S4.copy(showCrankEstimate = true, useLoggedAtmosphere = false)))
        }
        engine.ok("mxt_dyno") { put("speed_source", "LOGGED_SPEED"); put("smoothing_level", 6) }

        engine.ok("mxt_dyno") { put("vehicle_preset", "RS3") }

        val saved = savedProfile()!!
        fun value(key: String) = saved.getValue(key).jsonPrimitive.content
        assertEquals("LOGGED_SPEED", value("speedSource"))
        assertEquals("6", value("smoothingLevel"))
        assertEquals("true", value("showCrankEstimate"))
        assertEquals("false", value("useLoggedAtmosphere"))
        assertEquals("235/35R19", value("tireSizeSpec"))
    }

    @Test
    fun `without a car, settings given with log_paths last for the session`() {
        val engine = MxTAgentEngine(storeRoot = storeRoot).also { engines += it }
        engine.ok("mxt_load_ecu") {
            put("bin_path", File(dir, "stock.bin").absolutePath)
            put("definition_path", File(dir, "defs.xdf").absolutePath)
        }

        engine.ok("mxt_dyno") {
            put("log_paths", buildJsonArray { add(JsonPrimitive(csv.absolutePath)) })
            put("curb_weight_lb", 4300.0)
        }

        assertEquals(4300.0, engine.curbLb(), 0.1)
    }

    @Test
    fun `a call with a bad argument saves nothing`() {
        val engine = opened()
        val before = carJson().readText()

        val result = engine.call("mxt_dyno") {
            put("curb_weight_lb", 4300.0)
            put("et_ranges", buildJsonArray { add(buildJsonObject { put("unit", "mph") }) })
        }

        assertFalse(result["ok"]!!.jsonPrimitive.boolean, "accepted: $result")
        assertEquals(before, carJson().readText())
    }

    @Test
    fun `a call that fails for lack of logs says what it saved`() {
        val engine = MxTAgentEngine(storeRoot = storeRoot).also { engines += it }
        engine.ok("mxt_project") { put("action", "open_car"); put("car_id", carId); put("load_logs", false) }
        fun error(args: JsonObjectBuilder.() -> Unit) = engine.call("mxt_dyno", args).getValue("error").jsonPrimitive.content

        assertFalse("saved" in error {})
        assertTrue("settings were saved with the car" in error { put("curb_weight_lb", 4300.0) })
        assertEquals(4300.0, savedCurbLb(), 0.1)
    }
}
