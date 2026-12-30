package agent

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import data.repository.AppProjectController
import domain.math.map.Map3d
import ecu.api.EcuPhysicsModel
import ecu.registry.EcuModules
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class AgentIsolationAndPolicyTddTest {

    @Test
    fun `MxTAgentEngine uses instance-scoped ProjectStore and DraftService without clobbering UI AppProjectController`(@TempDir dir: File) {
        val uiStore = ProjectStore(File(dir, "ui-store"))
        val agentStoreDir = File(dir, "agent-store")
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256) { it.toByte() }) }
        val xdf = File(dir, "def.xdf").apply { writeText("<XDFFORMAT></XDFFORMAT>") }

        val uiController = AppProjectController(uiStore)
        val uiCustomer = uiController.addCustomer("UI Tuner")
        val uiCar = uiController.createCar(
            customerId = uiCustomer.id,
            name = "UI S4",
            family = EcuPlatform.ME7,
            stockBin = bin,
            definitions = CarDefinitions(xdf = xdf.absolutePath),
            profileName = Car.NO_PROFILE,
            partNumber = null
        )

        // Seed a separate car in the agent's store
        val seedAgentStore = ProjectStore(agentStoreDir)
        val agentCustomer = seedAgentStore.addCustomer("Agent Tuner")
        val agentCar = seedAgentStore.createCar(
            customerId = agentCustomer.id,
            name = "Agent S4",
            family = EcuPlatform.ME7,
            stockBin = bin,
            definitions = CarDefinitions(xdf = xdf.absolutePath),
            profileName = Car.NO_PROFILE,
            partNumber = null
        )

        uiController.openCar(uiCar.id)
        try {
            val engine = MxTAgentEngine(storeRoot = agentStoreDir)
            val listRes = engine.callTool("mxt_project", buildJsonObject { put("action", "list_cars") })
            assertTrue(listRes["ok"]!!.jsonPrimitive.boolean)

            val openRes = engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", agentCar.id)
            })
            assertTrue(openRes["ok"]!!.jsonPrimitive.boolean)

            val draftRes = engine.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })
            assertTrue(draftRes["ok"]!!.jsonPrimitive.boolean)

            val discardRes = engine.callTool("mxt_project", buildJsonObject { put("action", "discard_draft") })
            assertTrue(discardRes["ok"]!!.jsonPrimitive.boolean)

            assertSame(uiStore, uiController.store, "MxTAgentEngine must never replace the UI controller's ProjectStore")
            assertEquals(uiCar.id, uiController.openCar.value?.id, "MxTAgentEngine must never clear or overwrite UI openCar")
            assertEquals(listOf(uiCar.id), uiStore.cars.value.map { it.id }, "UI store must remain isolated from agent store")
        } finally {
            uiController.close()
        }
    }

    @Test
    fun `MED17 dual_injection reverse_pfi_split targets DS1 map-switched tables via EcuModule writeTargetPolicy`(@TempDir dir: File) {
        val binFile = File(dir, "med17.bin").apply { writeBytes(ByteArray(0x4000)) }
        val engine = MxTAgentEngine(storeRoot = File(dir, "store"))
        engine.platform = EcuPlatform.MED17
        engine.activeBinFile = binFile
        engine.baseBinFile = binFile
        engine.standaloneDraftBin = binFile

        fun pfiTable(name: String, desc: String, addr: Int): Pair<TableDefinition, Map3d> {
            val def = TableDefinition(
                tableName = name,
                tableDescription = desc,
                xAxis = AxisDefinition(id = "x", type = 0x02, address = addr - 0x40, indexCount = 4, sizeBits = 16, rowCount = 1, columnCount = 4, unit = "%", equation = "X * 0.1", varId = "X", axisValues = emptyList()),
                yAxis = AxisDefinition(id = "y", type = 0x02, address = addr - 0x20, indexCount = 4, sizeBits = 16, rowCount = 4, columnCount = 1, unit = "rpm", equation = "X * 1.0", varId = "X", axisValues = emptyList()),
                zAxis = AxisDefinition(id = "z", type = 0x02, address = addr, indexCount = 16, sizeBits = 16, rowCount = 4, columnCount = 4, unit = "%", equation = "X * 0.01", varId = "X", axisValues = emptyList())
            )
            val map = Map3d(
                xAxis = arrayOf(50.0, 100.0, 150.0, 200.0),
                yAxis = arrayOf(2000.0, 3500.0, 5000.0, 6500.0),
                zAxis = Array(4) { Array(4) { 30.0 } }
            )
            return def to map
        }

        val native = pfiTable("PFI_SPLIT_WARM", "InjSys_facPrtnPfiGdiHomNrmWrm_GM", 0x1000)
        val gas0 = pfiTable("PFI share normal op HOM warm Gasoline 0", "DS1 Gas 0", 0x1200)
        val eth0 = pfiTable("PFI share normal op HOM warm Ethanol 0", "DS1 Eth 0", 0x1400)
        engine.tableDefs = listOf(native.first, gas0.first, eth0.first)
        engine.mapList = listOf(native, gas0, eth0)

        val res = engine.callTool("mxt_calibrate_med17", buildJsonObject {
            put("calculator", "dual_injection")
            put("sub_action", "reverse_pfi_split")
            put("dry_run", true)
        })
        assertTrue(res["ok"]!!.jsonPrimitive.boolean, "Expected ok=true, got $res")
        val targetNames = res["pfi_warm_targets"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
        assertTrue(
            targetNames.contains("PFI share normal op HOM warm Gasoline 0") &&
                targetNames.contains("PFI share normal op HOM warm Ethanol 0"),
            "MED17 reverse_pfi_split must resolve DS1 map-switched tables via EcuModule.writeTargetPolicy, got: $res"
        )
        val writeRes = res["write_result"]!!.jsonObject
        assertEquals(2, writeRes["tables_checked"]?.jsonPrimitive?.int, "Dry-run must check both DS1 map-switched tables")
    }

    @Test
    fun `MED17 calcKfmiop accepts Max Load and rejects legacy target fields`(@TempDir dir: File) {
        val binFile = File(dir, "med17_kfmiop.bin").apply { writeBytes(ByteArray(0x2000)) }
        val engine = MxTAgentEngine(storeRoot = File(dir, "store"))
        engine.platform = EcuPlatform.MED17
        engine.activeBinFile = binFile
        engine.baseBinFile = binFile

        val kfmiopDef = TableDefinition(
            tableName = "KFMIOP",
            tableDescription = "Optimum engine torque",
            xAxis = AxisDefinition(id = "x", type = 0x02, address = 0x100, indexCount = 4, sizeBits = 16, rowCount = 1, columnCount = 4, unit = "%", equation = "X * 0.1", varId = "X", axisValues = emptyList()),
            yAxis = AxisDefinition(id = "y", type = 0x02, address = 0x120, indexCount = 4, sizeBits = 16, rowCount = 4, columnCount = 1, unit = "rpm", equation = "X * 1.0", varId = "X", axisValues = emptyList()),
            zAxis = AxisDefinition(id = "z", type = 0x02, address = 0x140, indexCount = 16, sizeBits = 16, rowCount = 4, columnCount = 4, unit = "%", equation = "X * 0.01", varId = "X", axisValues = emptyList())
        )
        val kfmiopMap = Map3d(
            xAxis = arrayOf(20.0, 80.0, 140.0, 200.0),
            yAxis = arrayOf(1500.0, 3000.0, 4500.0, 6000.0),
            zAxis = Array(4) { r -> Array(4) { c -> 15.0 + c * 20.0 + r * 2.0 } }
        )
        engine.tableDefs = listOf(kfmiopDef)
        engine.mapList = listOf(kfmiopDef to kfmiopMap)

        for (field in listOf("target_map_mbar", "target_boost_mbar", "max_map_mbar", "max_boost_mbar", "target_mdnorm_nm")) {
            val refused = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfmiop")
                put(field, 2800.0)
                put("target_max_load", 315.0)
                put("apply_to_draft", true)
            })
            assertFalse(refused["ok"]!!.jsonPrimitive.boolean, "$field must be refused even alongside Max Load")
            assertTrue(refused["error"]!!.jsonPrimitive.content.contains("target_max_load"), refused.toString())
            assertTrue(engine.pendingProposals.isEmpty())
            assertEquals(ByteArray(0x2000).toList(), binFile.readBytes().toList())
        }
        val preview = engine.callTool("mxt_calibrate_med17", buildJsonObject {
            put("calculator", "kfmiop")
            put("target_max_load", 315.0)
        })
        assertTrue(preview["ok"]!!.jsonPrimitive.boolean, preview.toString())
        assertEquals(315.0, preview["rescaled_load_axis"]!!.jsonArray.last().jsonPrimitive.double, 0.05)
    }

    @Test
    fun `MED17 fuel_trim routes RKW writes through EcuModule writeTargetPolicy instead of raw native table`(@TempDir dir: File) {
        val binFile = File(dir, "med17_rkw.bin").apply { writeBytes(ByteArray(0x4000)) }
        val logCsv = File(dir, "ds1_trim.csv").apply {
            writeText(
                buildString {
                    appendLine("Dyno Spectrum DS1,VIN123,404E,2026-01-01")
                    appendLine("TIME,nmot_w,rl_w,fr_w,fra_w,wdkba,B_lr,lamsbg_w,lamsoni_w,MapSwitch,Ethanol")
                    // 10 steady closed-loop samples with +10% STFT at 3000 rpm, 100% load, map switch 0, gasoline (E10)
                    for (i in 0 until 10) {
                        appendLine("${i * 0.1},3000.0,100.0,1.10,1.00,25.0,1,1.00,1.00,0,10.0")
                    }
                }
            )
        }
        val engine = MxTAgentEngine(storeRoot = File(dir, "store"))
        try {
            engine.platform = EcuPlatform.MED17
            engine.activeBinFile = binFile
            engine.baseBinFile = binFile
            engine.standaloneDraftBin = binFile
            engine.loadedLogFiles.add(logCsv)

            fun rkwTable(name: String, desc: String, addr: Int): Pair<TableDefinition, Map3d> {
                val def = TableDefinition(
                    tableName = name,
                    tableDescription = desc,
                    xAxis = AxisDefinition(id = "x", type = 0x02, address = addr - 0x40, indexCount = 4, sizeBits = 16, rowCount = 1, columnCount = 4, unit = "%", equation = "X * 0.1", varId = "X", axisValues = emptyList()),
                    yAxis = AxisDefinition(id = "y", type = 0x02, address = addr - 0x20, indexCount = 4, sizeBits = 16, rowCount = 4, columnCount = 1, unit = "rpm", equation = "X * 1.0", varId = "X", axisValues = emptyList()),
                    zAxis = AxisDefinition(id = "z", type = 0x02, address = addr, indexCount = 16, sizeBits = 16, rowCount = 4, columnCount = 4, unit = "-", equation = "X * 0.001", varId = "X", axisValues = emptyList())
                )
                val map = Map3d(
                    xAxis = arrayOf(50.0, 100.0, 150.0, 200.0),
                    yAxis = arrayOf(2000.0, 3000.0, 4500.0, 6000.0),
                    zAxis = Array(4) { Array(4) { 1.0 } }
                )
                return def to map
            }

            val native = rkwTable(
                "Rel fuel mass fac inj type corr HO1",
                "InjSys_RelMCorHom1_MAP rl_w(%) vs nmot_w(1/min) = --",
                0x1000
            )
            val gas0 = rkwTable(
                "Rel fuel mass fac inj type corr HO1 Gasoline 0",
                "InjSys_RelMCorHom1_MAP Gasoline 0 rl_w(%) vs nmot_w(1/min) = --",
                0x1200
            )
            val gas1 = rkwTable(
                "Rel fuel mass fac inj type corr HO1 Gasoline 1",
                "InjSys_RelMCorHom1_MAP Gasoline 1 rl_w(%) vs nmot_w(1/min) = --",
                0x1400
            )
            val eth0 = rkwTable(
                "Rel fuel mass fac inj type corr HO1 Ethanol 0",
                "InjSys_RelMCorHom1_MAP Ethanol 0 rl_w(%) vs nmot_w(1/min) = --",
                0x1600
            )
            engine.tableDefs = listOf(native.first, gas0.first, gas1.first, eth0.first)
            engine.mapList = listOf(native, gas0, gas1, eth0)

            val res = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "fuel_trim")
                put("map_switch", 0)
                put("ethanol_pct", 10.0)
                put("dry_run", true)
            })
            assertTrue(res["ok"]!!.jsonPrimitive.boolean, "Expected ok=true, got $res")
            val targets = res["rkw_targets"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
            assertEquals(
                listOf("Rel fuel mass fac inj type corr HO1 Gasoline 0"),
                targets,
                "MED17 fuel_trim must select only active DS1 slot via EcuModule.writeTargetPolicy, got: $res"
            )
            assertTrue(
                res["native_overwrite_warning"]?.jsonPrimitive?.content?.contains("DS1") == true,
                "Expected DS1 native overwrite warning in response: $res"
            )

            // M28 + M29: non-zero map_switch and fuel_type fallback (omitting ethanol_pct) must route to the exact slot.
            val gas1Res = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "fuel_trim")
                put("map_switch", 1)
                put("fuel_type", "GASOLINE")
                put("dry_run", true)
            })
            assertTrue(gas1Res["ok"]!!.jsonPrimitive.boolean, "Expected ok=true, got $gas1Res")
            assertEquals(
                listOf("Rel fuel mass fac inj type corr HO1 Gasoline 1"),
                gas1Res["rkw_targets"]?.jsonArray?.map { it.jsonPrimitive.content },
                "map_switch=1 + fuel_type=GASOLINE must target Gasoline 1 slot, got: $gas1Res"
            )

            val eth0Res = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "fuel_trim")
                put("map_switch", 0)
                put("fuel_type", "ETHANOL")
                put("dry_run", true)
            })
            assertTrue(eth0Res["ok"]!!.jsonPrimitive.boolean, "Expected ok=true, got $eth0Res")
            assertEquals(
                listOf("Rel fuel mass fac inj type corr HO1 Ethanol 0"),
                eth0Res["rkw_targets"]?.jsonArray?.map { it.jsonPrimitive.content },
                "fuel_type=ETHANOL without ethanol_pct must map to ethanol slot, got: $eth0Res"
            )
        } finally {
            engine.close()
        }
    }

    @Test
    fun `open_car onto empty car and create_draft onto different car never leak previous car state`(@TempDir dir: File) {
        val xdfA = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "A.xdf"))
        val binA = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "A.bin"))
        val binB = File(dir, "B.bin").apply { writeBytes(ByteArray(64) { 22 }) }
        val xdfB = File(dir, "B.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFTABLE uniqueid="0x1">
                    <title>MAP_B_MED17</title>
                    <description>MED17 test map</description>
                    <XDFAXIS id="x" uniqueid="0x0"><EMBEDDEDDATA mmedaddress="0x08" mmedelementsizebits="8" mmedcolcount="2"/><indexcount>2</indexcount><units>%</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y" uniqueid="0x0"><EMBEDDEDDATA mmedaddress="0x04" mmedelementsizebits="8" mmedrowcount="2"/><indexcount>2</indexcount><units>rpm</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x10" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="2"/><units>%</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }
        val storeDir = File(dir, "store")
        val store = data.project.ProjectStore(storeDir)
        val cust = store.addCustomer("You")
        val carA = store.createCar(cust.id, "Car A ME7", EcuPlatform.ME7, binA, data.project.CarDefinitions(xdf = xdfA.absolutePath), null, null)
        val carEmpty = store.createCarWithoutBin(cust.id, "Car Empty MED17", EcuPlatform.MED17, null, data.project.CarDefinitions(), null, null)
        val carB = store.createCar(cust.id, "Car B MED17", EcuPlatform.MED17, binB, data.project.CarDefinitions(xdf = xdfB.absolutePath), null, null)

        val engine = MxTAgentEngine(storeRoot = storeDir)
        try {
            // 1. Open Car A (ME7) and attach fake AFR file + delta state.
            val openA = engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", carA.id)
            })
            assertTrue(openA["ok"]!!.jsonPrimitive.boolean)
            assertTrue(engine.mapList.isNotEmpty())
            engine.loadedAfrFiles.add(File(dir, "fake_afr.csv"))

            // 2. Open empty Car B -> must clear Car A's maps, BIN, defs, logs, AFR files, deltas!
            val openEmpty = engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", carEmpty.id)
            })
            assertTrue(openEmpty["ok"]!!.jsonPrimitive.boolean)
            assertEquals(0, openEmpty["maps_loaded"]!!.jsonPrimitive.int, "Empty car must not inherit Car A's maps")
            assertEquals(0, engine.mapList.size)
            assertEquals(null, engine.activeBinFile)
            assertEquals(null, engine.definitionFile)
            assertTrue(engine.loadedAfrFiles.isEmpty(), "Empty car must not inherit Car A's AFR files")

            // 3. Re-open Car A (ME7), then call create_draft targeting Car B (MED17)!
            engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", carA.id)
            })
            val draftB = engine.callTool("mxt_project", buildJsonObject {
                put("action", "create_draft")
                put("car_id", carB.id)
            })
            assertTrue(draftB["ok"]!!.jsonPrimitive.boolean, "Expected ok=true, got $draftB")
            assertEquals(EcuPlatform.MED17, engine.platform, "create_draft on Car B must switch platform to MED17")
            assertEquals("B.xdf", engine.definitionFile?.name, "create_draft on Car B must switch definition to B.xdf")
            assertEquals(listOf("MAP_B_MED17"), engine.mapList.map { it.first.tableName }, "create_draft on Car B must parse Car B's maps, not Car A's ME7 maps")

            // M26: standalone mxt_load_ecu must clear prior session logs, AFR files, and deltas via resetSessionState().
            engine.loadedLogFiles.add(File(dir, "prior_log.csv"))
            engine.loadedAfrFiles.add(File(dir, "prior_afr.csv"))
            val standalone = engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", xdfA.absolutePath)
                put("bin_path", binA.absolutePath)
            })
            assertTrue(standalone["ok"]!!.jsonPrimitive.boolean)
            assertTrue(engine.loadedLogFiles.isEmpty(), "mxt_load_ecu must clear prior loadedLogFiles")
            assertTrue(engine.loadedAfrFiles.isEmpty(), "mxt_load_ecu must clear prior loadedAfrFiles")
            assertTrue(engine.latestDeltas.isEmpty(), "mxt_load_ecu must clear prior latestDeltas")
        } finally {
            engine.close()
        }
    }

    @Test
    fun `standalone load_ecu and create_draft refuse draft_path pointing at base BIN`(@TempDir dir: File) {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "def.xdf"))
        val origBin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "orig.bin"))
        val origBytes = origBin.readBytes()

        val engine = MxTAgentEngine(storeRoot = File(dir, "store"))
        try {
            val badLoad = engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", xdf.absolutePath)
                put("bin_path", origBin.absolutePath)
                put("create_draft", true)
                put("draft_path", origBin.absolutePath)
            })
            assertFalse(badLoad["ok"]!!.jsonPrimitive.boolean, "load_ecu must refuse draft_path == bin_path, got: $badLoad")

            // Load cleanly without draft, then try create_draft pointing at origBin
            val cleanLoad = engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", xdf.absolutePath)
                put("bin_path", origBin.absolutePath)
            })
            assertTrue(cleanLoad["ok"]!!.jsonPrimitive.boolean)

            val badDraft = engine.callTool("mxt_project", buildJsonObject {
                put("action", "create_draft")
                put("draft_path", origBin.absolutePath)
            })
            assertFalse(badDraft["ok"]!!.jsonPrimitive.boolean, "create_draft must refuse draft_path == base_bin, got: $badDraft")
            assertTrue(origBin.isFile && origBin.readBytes().contentEquals(origBytes), "Base BIN must stay intact")
        } finally {
            engine.close()
        }
    }
}
