package agent

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.profile.OptimizerConfig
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentOptimizeSetupSettingsTest {

    @Test
    fun `mxt_optimize reads Setup minThrottleAngle and mapToleranceMbar by default and lets arguments override`(@TempDir dir: File) {
        val root = File(dir, "store")
        val store = ProjectStore(root)
        val stock = File("example/me7/bin/8D0907551M-0002.bin")
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val car = store.createCar(
            store.addCustomer("Shop").id, "S4-Setup", EcuPlatform.ME7, stock,
            CarDefinitions(xdf = xdf.absolutePath), Car.NO_PROFILE, null
        )
        store.updateCar(car.id) { existing ->
            val currentSettings = existing.setup.settings ?: ConfigurationProfile(name = "car")
            existing.copy(
                setup = existing.setup.copy(
                    settings = currentSettings.copy(
                        optimizer = OptimizerConfig(
                            mapToleranceMbar = 50.0,
                            minThrottleAngle = 60.0,
                        )
                    )
                )
            )
        }

        // Rows sit at 70 deg throttle (needs 60 deg Setup) and 40 hPa off request (needs 50 mbar Setup).
        val log = File(dir, "pull_70deg_40mbar.csv").apply {
            writeText(buildString {
                appendLine("TIME,nmot,wdkba,ldtvm,pus_w,pvdks_w,gangi,pssol_w,plsol_w,rlsol_w,rl_w,tans")
                var t = 0.0
                for (rpm in listOf(3000, 4000, 5000)) {
                    repeat(15) {
                        appendLine("$t,$rpm,70,65,1000,1760,3,1800,1800,160,158,20")
                        t += 0.05
                    }
                }
            })
        }

        MxTAgentEngine(storeRoot = root).use { engine ->
            val opened = engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", car.id)
            })
            assertTrue(opened["ok"]!!.jsonPrimitive.boolean, "$opened")
            AgentLogAndDynoService.setLogFiles(engine, listOf(log), replace = true)

            fun hasKfldimx(response: kotlinx.serialization.json.JsonObject): Boolean =
                response["suggested_maps"]!!.jsonArray.any {
                    it.jsonObject["map"]?.jsonPrimitive?.content == "KFLDIMX" &&
                        (it.jsonObject["cells_with_data"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0) > 0
                }

            // No explicit throttle or tolerance args -> inherits 60 deg and 50 mbar from Setup.
            val fromSetup = engine.callTool("mxt_optimize", buildJsonObject {
                put("dry_run", true)
                put("kfldimx_from_steady_duty", true)
            })
            assertTrue(fromSetup["ok"]!!.jsonPrimitive.boolean, "$fromSetup")
            assertTrue(hasKfldimx(fromSetup), "Expected KFLDIMX from car Setup (60 deg, 50 mbar): $fromSetup")

            // Explicit tolerance_mbar=30 overrides Setup's 50 -> 40 hPa error rows no longer support KFLDIMX.
            val overrideTol = engine.callTool("mxt_optimize", buildJsonObject {
                put("dry_run", true)
                put("kfldimx_from_steady_duty", true)
                put("tolerance_mbar", 30.0)
            })
            assertTrue(overrideTol["ok"]!!.jsonPrimitive.boolean, "$overrideTol")
            assertFalse(hasKfldimx(overrideTol), "Explicit tolerance_mbar=30 must override Setup 50: $overrideTol")

            // Explicit min_throttle_pct=80 overrides Setup's 60 -> 70 deg rows excluded.
            val overrideTps = engine.callTool("mxt_optimize", buildJsonObject {
                put("dry_run", true)
                put("kfldimx_from_steady_duty", true)
                put("min_throttle_pct", 80.0)
            })
            assertTrue(overrideTps["ok"]!!.jsonPrimitive.boolean, "$overrideTps")
            assertFalse(hasKfldimx(overrideTps), "Explicit min_throttle_pct=80 must override Setup 60: $overrideTps")
        }
    }

    @Test
    fun `mxt_calibrate_me7 ldrpid uses car Setup minThrottleAngle`(@TempDir dir: File) {
        val root = File(dir, "store")
        val store = ProjectStore(root)
        val stock = File("example/me7/bin/8D0907551M-0002.bin")
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val car = store.createCar(
            store.addCustomer("Shop").id, "S4-Ldrpid-Tps", EcuPlatform.ME7, stock,
            CarDefinitions(xdf = xdf.absolutePath), Car.NO_PROFILE, null
        )
        store.updateCar(car.id) { existing ->
            val currentSettings = existing.setup.settings ?: ConfigurationProfile(name = "car")
            existing.copy(
                setup = existing.setup.copy(
                    settings = currentSettings.copy(
                        optimizer = OptimizerConfig(minThrottleAngle = 60.0)
                    )
                )
            )
        }
        val log = File(dir, "sweep_70deg.csv").apply {
            writeText(buildString {
                appendLine("TIME,nmot,wdkba,ldtvm,pus_w,pvdks_w,gangi,plsol_w,tans")
                var time = 0.0
                for (rpm in listOf(2200, 3200, 4200)) {
                    for ((duty, boost) in listOf(0 to 200, 30 to 450, 60 to 700, 90 to 1000)) {
                        repeat(10) {
                            appendLine("$time,$rpm,70,$duty,1000,${1000 + boost},3,1700,20")
                            time += 0.05
                        }
                    }
                }
            })
        }
        MxTAgentEngine(storeRoot = root).use { engine ->
            val opened = engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", car.id)
            })
            assertTrue(opened["ok"]!!.jsonPrimitive.boolean, "$opened")
            AgentLogAndDynoService.setLogFiles(engine, listOf(log), replace = true)

            val result = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "ldrpid")
                put("filter_transients", false)
            })
            assertTrue(result["ok"]!!.jsonPrimitive.boolean, "$result")
            val diagRows = result["diagnostics"]!!.jsonArray
            val totalSamples = diagRows.sumOf { it.jsonObject["samples"]!!.jsonPrimitive.content.toInt() }
            val totalCells = diagRows.sumOf { it.jsonObject["measured_duty_cells"]!!.jsonPrimitive.content.toInt() }
            assertTrue(totalSamples > 0, "Expected WOT diagnostic samples at 70 deg with Setup 60 deg: $result")
            assertTrue(totalCells > 0, "Expected measured duty cells at 70 deg with Setup 60 deg: $result")
        }
    }
}
