package agent

import data.model.EcuPlatform
import data.project.CarDefinitions
import data.project.ProjectStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * End-to-end JSON-RPC MCP tests for persisted per-car `VehicleDynoProfile` storage in `car.json`
 * across `mxt_dyno`, `mxt_aggregate_sets`, `mxt_simulate`, and `mxt_project`.
 */
class PersistedCarDynoMcpTest {

    private fun copyFixturesToTemp(dir: File): Pair<File, File> {
        val srcBin = File(STOCK)
        val srcXdf = File(XDF)
        assertTrue(srcBin.exists(), "Stock BIN fixture not found: ${srcBin.path}")
        assertTrue(srcXdf.exists(), "XDF fixture not found: ${srcXdf.path}")
        val tmpBin = File(dir, "fixture-${srcBin.name}").also {
            Files.copy(srcBin.toPath(), it.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        val tmpXdf = File(dir, "fixture-${srcXdf.name}").also {
            Files.copy(srcXdf.toPath(), it.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        return tmpBin to tmpXdf
    }

    @Test
    fun `MCP mxt_dyno persists set_profile with and without logs, isolates ad-hoc and aggregate_sets runs, and clears dual-FD ghost gears on single-FD MED17`(
        @TempDir dir: File
    ) {
        val (stockBin, xdfFile) = copyFixturesToTemp(dir)
        val csv = writeConstantAccelMe7Csv(File(dir, "mcp_wot.csv"))
        val adHocCsv = writeConstantAccelMe7Csv(File(dir, "external_adhoc.csv"))
        val storeRoot = File(dir, "mcp-store")

        val seedStore = ProjectStore(storeRoot)
        val cust = seedStore.addCustomer("Bob")
        val carWagon = seedStore.createCar(
            customerId = cust.id,
            name = "Bob 2.7T Wagon",
            family = EcuPlatform.ME7,
            stockBin = stockBin,
            definitions = CarDefinitions(xdf = xdfFile.absolutePath),
            profileName = null,
            partNumber = "8D0907551M"
        )
        val carMed176Mt = seedStore.createCar(
            customerId = cust.id,
            name = "Golf R 6MT",
            family = EcuPlatform.MED17,
            stockBin = stockBin,
            definitions = CarDefinitions(xdf = xdfFile.absolutePath),
            profileName = null,
            partNumber = "8V0907404"
        )

        fun rpcCaller(srv: MxTMcpServer): (String, JsonObject) -> JsonObject {
            var id = 1
            return { tool: String, args: JsonObject ->
                val req = buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id++)
                    put("method", "tools/call")
                    put("params", buildJsonObject {
                        put("name", tool)
                        put("arguments", args)
                    })
                }
                val raw = srv.handleMessage(req.toString())!!
                val text = Json.parseToJsonElement(raw).jsonObject["result"]!!
                    .jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
                Json.parseToJsonElement(text).jsonObject
            }
        }

        val engine1 = MxTAgentEngine(storeRoot = storeRoot)
        val engine2 = MxTAgentEngine(storeRoot = storeRoot)
        try {
            val call1 = rpcCaller(MxTMcpServer(engine1))
            assertTrue(call1("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", carWagon.id)
                put("load_logs", false)
            })["ok"]!!.jsonPrimitive.boolean)

            // Baseline simulation with loaded logs before persisting custom dyno profile:
            assertTrue(call1("mxt_logs", buildJsonObject {
                put("action", "load")
                put("path", csv.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            val baselineSimHp = call1("mxt_simulate", buildJsonObject {
                put("mode", "plant")
                put("gear", 4)
            })["base"]!!.jsonObject["peak_hp"]!!.jsonPrimitive.double

            // Replace session logs with empty list (0 logs loaded) and verify action="set_profile" succeeds & persists:
            val clearedLogs = call1("mxt_logs", buildJsonObject {
                put("action", "load")
                put("replace", true)
            })
            assertTrue(clearedLogs["ok"]!!.jsonPrimitive.boolean)
            assertEquals(0, clearedLogs["ecu_logs_loaded"]!!.jsonPrimitive.int)

            val expectedVin = "WA1YD64B02N000001"
            seedStore.setVin(carWagon.id, expectedVin)

            val setNoLogs = call1("mxt_dyno", buildJsonObject {
                put("action", "set_profile")
                put("curb_weight_lb", 4210.8)
                put("drag_cd", 0.36)
                put("frontal_area_m2", 2.26)
                put("tire_size", "225/55R17")
                put("final_drive_ratio", 4.375)
                putJsonObject("gear_ratios") {
                    put("1", 3.750)
                    put("2", 2.059)
                    put("3", 1.417)
                    put("4", 1.071)
                    put("5", 0.857)
                    put("6", 0.730)
                }
                put("correction_standard", "SAE_J1349")
            })
            assertTrue(setNoLogs["ok"]!!.jsonPrimitive.boolean, "set_profile without logs failed: $setNoLogs")
            assertTrue(setNoLogs["persisted_to_car"]!!.jsonPrimitive.boolean)

            // External VIN edit must survive on disk:
            seedStore.reload()
            assertEquals(expectedVin, seedStore.cars.value.first { it.id == carWagon.id }.vin)

            // Re-load session logs, then run BOTH ad-hoc log_paths (3100 lb) AND mxt_aggregate_sets (2900 lb):
            // neither may pollute call1's active car session or overwrite car.json!
            assertTrue(call1("mxt_logs", buildJsonObject {
                put("action", "load")
                put("path", csv.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            val adHocRes = call1("mxt_dyno", buildJsonObject {
                put("log_paths", buildJsonArray { add(JsonPrimitive(adHocCsv.absolutePath)) })
                put("curb_weight_lb", 3100.0)
            })
            assertTrue(adHocRes["ok"]!!.jsonPrimitive.boolean)
            assertEquals(3100.0, adHocRes["curb_weight_lb"]!!.jsonPrimitive.double, 1.0)

            val aggRes = call1("mxt_aggregate_sets", buildJsonObject {
                put("curb_weight_lb", 2900.0)
                put("cohorts", buildJsonArray {
                    add(buildJsonObject {
                        put("name", "A")
                        put("files", buildJsonArray { add(JsonPrimitive(csv.absolutePath)) })
                    })
                })
            })
            assertTrue(aggRes["ok"]!!.jsonPrimitive.boolean)

            // Verify SAME live MCP session (call1) still retains 4210.8 lb (not 3100 or 2900 lb!):
            val liveAfterAdHoc = call1("mxt_dyno", buildJsonObject {})
            assertEquals(4210.8, liveAfterAdHoc["curb_weight_lb"]!!.jsonPrimitive.double, 1.0)

            // Also verify MED17 single-FD 6-speed gear_ratios clears RS3_8V's dual final drive (3.444) and ghost 7th gear,
            // AND short-circuits action="set_profile" even when logs ARE loaded:
            assertTrue(call1("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", carMed176Mt.id)
                put("load_logs", false)
            })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(call1("mxt_logs", buildJsonObject {
                put("action", "load")
                put("path", csv.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            val med17Set = call1("mxt_dyno", buildJsonObject {
                put("action", "set_profile")
                put("final_drive_ratio", 4.235)
                putJsonObject("gear_ratios") {
                    put("1", 3.400)
                    put("2", 2.050)
                    put("3", 1.333)
                    put("4", 0.950)
                    put("5", 0.737)
                    put("6", 0.595)
                }
            })
            assertTrue(med17Set["ok"]!!.jsonPrimitive.boolean)
            assertEquals("set_profile", med17Set["action"]!!.jsonPrimitive.content)
            assertFalse("pulls" in med17Set, "set_profile must short-circuit before segmenting pulls")

            val med17CarJson = Json.parseToJsonElement(
                File(storeRoot, "cars/${carMed176Mt.id}/car.json").readText()
            ).jsonObject
            val savedMed17 = med17CarJson["setup"]!!.jsonObject["dynoProfile"]!!.jsonObject
            val savedMed17Gears = savedMed17["gearRatios"]!!.jsonObject
            assertFalse("7" in savedMed17Gears, "6-speed gearset must not retain ghost 7th gear from RS3_8V")
            assertEquals(1.333, savedMed17Gears["3"]!!.jsonPrimitive.double, 0.001)
            assertEquals(4.235, savedMed17["finalDriveRatio"]!!.jsonPrimitive.double, 0.001)
            val secFd = savedMed17["secondaryFinalDriveRatio"]
            assertTrue(secFd == null || secFd is JsonNull, "Single-FD override must clear RS3_8V secondaryFinalDriveRatio, got $secFd")

            // Fresh MCP server 2: open_car & create_draft restore persisted 4210.8 lb profile from car.json:
            val call2 = rpcCaller(MxTMcpServer(engine2))
            assertTrue(call2("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", carWagon.id)
                put("load_logs", false)
            })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(call2("mxt_logs", buildJsonObject {
                put("action", "load")
                put("path", csv.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            val restoredDyno = call2("mxt_dyno", buildJsonObject {})
            assertEquals(4210.8, restoredDyno["curb_weight_lb"]!!.jsonPrimitive.double, 1.0)
            assertEquals("225/55R17", restoredDyno["tire_size"]!!.jsonPrimitive.content)
            assertEquals(4.375, restoredDyno["final_drive_ratio"]!!.jsonPrimitive.double, 0.001)
            assertEquals("SAE_J1349", restoredDyno["correction_standard"]!!.jsonPrimitive.content)

            val persistedSimHp = call2("mxt_simulate", buildJsonObject {
                put("mode", "plant")
                put("gear", 4)
            })["base"]!!.jsonObject["peak_hp"]!!.jsonPrimitive.double
            assertTrue(
                persistedSimHp > baselineSimHp * 1.13,
                "Expected fresh MCP session mxt_simulate to use persisted car.json dyno profile ($persistedSimHp vs $baselineSimHp)"
            )

            // Switch to carMed176Mt, rename carWagon externally on disk, then switch back via create_draft:
            assertTrue(call2("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", carMed176Mt.id)
                put("load_logs", false)
            })["ok"]!!.jsonPrimitive.boolean)
            seedStore.setCarName(carWagon.id, "Bob Stage 3 Wagon")

            assertTrue(call2("mxt_project", buildJsonObject {
                put("action", "create_draft")
                put("car_id", carWagon.id)
            })["ok"]!!.jsonPrimitive.boolean)
            seedStore.reload()
            assertEquals("Bob Stage 3 Wagon", seedStore.cars.value.first { it.id == carWagon.id }.name)
            assertTrue(call2("mxt_logs", buildJsonObject {
                put("action", "load")
                put("path", csv.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            assertEquals(
                4210.8,
                call2("mxt_dyno", buildJsonObject {})["curb_weight_lb"]!!.jsonPrimitive.double,
                1.0
            )
        } finally {
            engine1.close()
            engine2.close()
        }
    }

    private fun writeConstantAccelMe7Csv(target: File): File {
        val sb = StringBuilder()
        sb.appendLine("TimeStamp,nmot,rl_w,rlsol_w,pvdks_w,pssol_w,pus_w,tans,wdkba,wped_w,ldtvm,vfil_w,gangi")
        sb.appendLine("s,U/min,%,%,mbar,mbar,mbar,Grad C,%,%,%,km/h,-")
        val steps = 100
        for (i in 0..steps) {
            val t = i * 0.04
            val vMs = 20.0 + 3.50 * t
            val vKmh = vMs * 3.6
            val rpm = 3500.0 + (5950.0 - 3500.0) * (i.toDouble() / steps)
            sb.appendLine(
                String.format(
                    Locale.US,
                    "%.2f,%.1f,190.0,190.0,2350.0,2350.0,831.6,17.0,100.0,100.0,42.0,%.2f,3",
                    t,
                    rpm,
                    vKmh
                )
            )
        }
        target.writeText(sb.toString())
        return target
    }

    private companion object {
        const val STOCK = "example/me7/bin/8D0907551M-0002.bin"
        const val XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
    }
}
