package agent

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.profile.DualInjectionConfig
import data.profile.KfvpdksdConfig
import data.profile.PrimaryFuelingConfig
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.double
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

    @Test
    fun `Optimizer reads the unsaved profile threshold and RPM on each family`(@TempDir dir: File) {
        for (family in listOf(EcuPlatform.ME7, EcuPlatform.MED17)) {
            val fixture = RecordedProfileLogCar(File(dir, family.name).apply { mkdir() }, family)
            val before = fixture.carJson.readBytes()
            MxTAgentEngine(storeRoot = fixture.root).use { engine ->
                engine.open(fixture.car.id)
                engine.load(fixture.customLog)
                val answer = engine.call("mxt_optimize") {}
                assertEquals(120, answer.getValue("wot_samples").jsonPrimitive.int, family.name)
            }
            assertContentEquals(before, fixture.carJson.readBytes())
        }
    }

    @Test
    fun `Throttle Handoff honors the recorded manual PSPVDKUG before reading the log`(@TempDir dir: File) {
        val fixture = RecordedProfileLogCar(dir, EcuPlatform.ME7)
        // The public definition has no PSPVDKUG; the profile supplies an invalid ratio.
        fixture.store.saveUserProfile(fixture.profile.copy(kfvpdksd = KfvpdksdConfig(manualPspvdkug = "1.1")))
        val before = fixture.carJson.readBytes()
        MxTAgentEngine(storeRoot = fixture.root).use { engine ->
            engine.open(fixture.car.id)
            val answer = engine.callTool("mxt_calibrate_me7", buildJsonObject { put("calculator", "kfvpdksd") })
            assertFalse(answer.getValue("ok").jsonPrimitive.boolean, "$answer")
            assertTrue(answer.getValue("error").jsonPrimitive.content.startsWith("Entered PSPVDKUG (1.1) must be strictly between"), "$answer")
        }
        assertContentEquals(before, fixture.carJson.readBytes())
    }

    @Test
    fun `Intake Temp uses the recorded displacement for the airflow meter limit`(@TempDir dir: File) {
        val fixture = RecordedProfileLogCar(dir, EcuPlatform.ME7)
        // At 6000 rpm, 15 litres at 100% load uses 969.675 g/s, far beyond this stock MAF.
        fixture.store.saveUserProfile(fixture.profile.copy(primaryFueling = PrimaryFuelingConfig(displacement = 15.0)))
        val before = fixture.carJson.readBytes()
        MxTAgentEngine(storeRoot = fixture.root).use { engine ->
            engine.open(fixture.car.id)
            val answer = engine.call("mxt_calibrate_me7") { put("calculator", "intake_temp") }
            val row = answer.getValue("cold_requests").jsonArray.map { it.jsonObject }
                .single { it.getValue("rpm").jsonPrimitive.double == 6000.0 }
            assertEquals("airflow meter", row.getValue("limited_by").jsonPrimitive.content)
            // The limiting meter prevents extra cold load. Intake Temp leaves the mild-air request in place.
            assertEquals(
                row.getValue("reference_load_pct").jsonPrimitive.double,
                row.getValue("proposed_cold_load_pct").jsonPrimitive.double,
            )
        }
        assertContentEquals(before, fixture.carJson.readBytes())
    }

    @Test
    fun `MED17 Dual Injection uses the recorded GDI flow when picking a pulsewidth target`(@TempDir dir: File) {
        val fixture = RecordedProfileLogCar(dir, EcuPlatform.MED17)
        fixture.store.saveUserProfile(fixture.profile.copy(dualInjection = DualInjectionConfig(directInjectorFlowRateCcMin = 1350.0)))
        val before = fixture.carJson.readBytes()
        MxTAgentEngine(storeRoot = fixture.root).use { engine ->
            engine.open(fixture.car.id)
            assertNull(engine.activeCar()!!.setup.settings)
            for (mapSwitch in listOf(null, 0)) {
                val answer = engine.call("mxt_calibrate_med17") {
                    put("calculator", "dual_injection")
                    put("sub_action", "reverse_pfi_split")
                    put("krkte_pfi", 0.04)
                    put("krkte_gdi", 0.032)
                    mapSwitch?.let { put("map_switch", it) }
                }
                // The public definition and the stored BIN name identify neither engine. The
                // 1350 cc/min flow selects the 5 ms target even though the constant alone suggests 6 ms.
                assertEquals(5.0, answer.getValue("target_di_ms").jsonPrimitive.double, "map_switch = $mapSwitch")
            }
        }
        assertContentEquals(before, fixture.carJson.readBytes())
    }

    @Test
    fun `Simulate reads the recorded cam column like the usual column`(@TempDir dir: File) {
        val fixture = RecordedProfileLogCar(dir, EcuPlatform.ME7)
        fixture.store.saveUserProfile(fixture.profile.copy(logHeaders = mapOf("INTAKE_CAM_ANGLE_HEADER" to "custom_cam")))
        val before = fixture.carJson.readBytes()
        MxTAgentEngine(storeRoot = fixture.root).use { engine ->
            engine.open(fixture.car.id)
            fun figures(column: String): List<Double> {
                val log = File(dir, "$column.csv").apply {
                    writeText(buildString {
                        appendLine("ME7Logger v1.20")
                        appendLine("TimeStamp,nmot,wdkba,pus_w,pvdks_w,rlsol_w,rl_w,$column")
                        appendLine("sec,1/min,%DK,mbar,mbar,%,%,degKW")
                        repeat(100) { appendLine("${it * 0.05},${2000 + it * 40},100,1013,1800,150,150,18") }
                    })
                }
                engine.load(log)
                val answer = engine.call("mxt_simulate") {}
                assertEquals(100, answer.getValue("calibrated_from_samples").jsonPrimitive.int)
                val base = answer.getValue("base").jsonObject
                return listOf("peak_boost_mbar", "peak_hp", "mean_stft_pct").map { base.getValue(it).jsonPrimitive.double }
            }
            val fromDefault = figures("wnwsrm_w")
            assertFalse(fromDefault == figures("unconfigured_cam"), "The fixture's cam angle must affect a figure")
            assertEquals(fromDefault, figures("custom_cam"))
        }
        assertContentEquals(before, fixture.carJson.readBytes())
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
