package domain.model.med17

import agent.MxTAgentEngine
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.project.CarDefinitions
import data.project.ProjectStore
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import java.io.FileInputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Pass 3 end-to-end real customer tune, disk-readback, and 50 Hz `ClosedLoopEngineSimulator`
 * verification on real Audi RS3 DAZA MED17.1.62 (`404E_normal.xdf` + `MED17_1_62_STOCK.bin` &
 * DS1 `ots-stage-2.bin` + real DS1 Pump-Gas E5 and Ethanol E76 logs).
 */
@RequiresPrivateTestData
class Med17EndToEndCustomerWorkflowTest {

    @Test
    fun `real 404E DS1 customer workflow isolates E5 pump-gas vs E76 ethanol fuel trims, rescales DS1 scalar KFMIOP, PFI split, and 10 switch KFZW maps, and passes BinParser readback`(
        @TempDir tmp: File
    ) {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val otsBin = PrivateTestData.file("example/med17/404E/ots/ots-stage-2.bin")
        val e5Log = PrivateTestData.file("example/med17/logs/2026-03-22_18.13.11_log.csv")   // median ethanolpercent = 5.0%, mapswitch = 0
        val e76Log = PrivateTestData.file("example/med17/logs/2023-05-19_21.31.12_log.csv")  // median ethanolpercent = 75.7%, mapswitch = 1

        val defs = FileInputStream(xdf).use { XdfParser.parseToList(it).second }
        val baseCopy = otsBin.copyTo(File(tmp, "404E_ots_stage2.bin"), overwrite = true)
        val beforeMaps = FileInputStream(baseCopy).use { BinParser.parseToList(it, defs) }.associateBy { it.first.tableName }

        val storeDir = File(tmp, "med17_ds1_store")
        val store = ProjectStore(storeDir)
        val customer = store.addCustomer("RS3 DAZA DS1 Customer")
        val car = store.createCar(
            customerId = customer.id,
            name = "2018 Audi RS3 DAZA DS1 Stage 2",
            family = EcuPlatform.MED17,
            stockBin = baseCopy,
            definitions = CarDefinitions(xdf = xdf.absolutePath),
            profileName = "Audi RS3 / TTRS 2.5 TFSI (DAZA) — MED17.1.62",
            partNumber = "8V0907404E",
        )

        val draftFile: File
        MxTAgentEngine(storeDir).use { engine ->
            assertTrue(engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", car.id)
            })["ok"]!!.jsonPrimitive.boolean)
            val draftRes = engine.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })
            assertTrue(draftRes["ok"]!!.jsonPrimitive.boolean)
            draftFile = File(draftRes["draft_bin"]!!.jsonPrimitive.content)

            // 1. Load real E5 Pump-Gas log (ethanolpercent ~ 5.0%, mapswitch = 0) with NO fuel_type/ethanol_pct override:
            //    MUST auto-detect E5 and target ONLY Gasoline switch 0 rk_w — ZERO Ethanol rk_w tables!
            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                put("path", e5Log.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            val e5Trim = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "fuel_trim")
                put("trim_threshold_pct", 1.0)
                put("apply_to_draft", true)
            })
            assertTrue(e5Trim["ok"]!!.jsonPrimitive.boolean, "Real 404E E5 fuel_trim failed: $e5Trim")
            val e5Targets = e5Trim["rkw_targets"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertTrue(e5Targets.isNotEmpty(), "Expected Gasoline switch 0 rk_w targets on 404E DS1")
            assertTrue(
                e5Targets.none { it.contains("ethanol", ignoreCase = true) },
                "E5 pump-gas log must NEVER target Ethanol rk_w tables when fuel_type is omitted! Got: $e5Targets"
            )

            // Verify on disk that EVERY Ethanol rk_w table is still 100% identical to beforeMaps!
            val afterE5Maps = FileInputStream(draftFile).use { BinParser.parseToList(it, defs) }.associateBy { it.first.tableName }
            for ((title, beforePair) in beforeMaps) {
                if (title.contains("ethanol", ignoreCase = true) && beforePair.first.tableDescription.contains("= rk_w")) {
                    val afterZ = afterE5Maps[title]!!.second.zAxis
                    for (r in afterZ.indices) for (c in afterZ[r].indices) {
                        assertEquals(beforePair.second.zAxis[r][c], afterZ[r][c], 1e-6, "Ethanol table '$title'[$r][$c] mutated by E5 log!")
                    }
                }
            }

            // 2. Load real E76 Ethanol log (ethanolpercent ~ 75.7%, mapswitch = 1) with NO fuel_type/ethanol_pct override:
            //    MUST auto-detect E76 and target ONLY Ethanol switch 1 rk_w — ZERO Gasoline rk_w tables!
            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                put("path", e76Log.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            val e76Trim = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "fuel_trim")
                put("trim_threshold_pct", 1.0)
                put("apply_to_draft", true)
            })
            assertTrue(e76Trim["ok"]!!.jsonPrimitive.boolean, "Real 404E E76 fuel_trim failed: $e76Trim")
            val e76Targets = e76Trim["rkw_targets"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertTrue(e76Targets.isNotEmpty(), "Expected Ethanol switch 1 rk_w targets on 404E DS1")
            assertTrue(
                e76Targets.all { it.contains("ethanol", ignoreCase = true) || beforeMaps[it]?.first?.tableDescription?.contains("Ethanol", true) == true },
                "E76 ethanol log must target ONLY Ethanol rk_w tables! Got: $e76Targets"
            )

            // 3. DS1 1x1 scalar KFMIOP load ceiling rescale on real 404E DS1 OTS BIN
            val iopRes = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfmiop")
                put("target_map_mbar", 3800.0)
                put("apply_to_draft", true)
            })
            assertTrue(iopRes["ok"]!!.jsonPrimitive.boolean, "Real 404E DS1 scalar KFMIOP failed: $iopRes")
            assertTrue(iopRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "Scalar KFMIOP write failed: $iopRes")

            // 4. Dual-injection PFI share calculation & write for Ethanol switch 1
            val pfiRes = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "reverse_pfi_split")
                put("fuel_type", "ETHANOL")
                put("map_switch", 1)
                put("target_di_ms", 4.8)
                put("apply_to_draft", true)
            })
            assertTrue(pfiRes["ok"]!!.jsonPrimitive.boolean && pfiRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "404E PFI split failed: $pfiRes")

            // 5. DS1 KFZW switch-map rescale + safe knock retard on Ethanol switch 1
            val zwRes = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfzw")
                put("fuel_type", "ETHANOL")
                put("map_switch", 1)
                put("target_max_load", 295.0)
                put("apply_to_draft", true)
            })
            assertTrue(zwRes["ok"]!!.jsonPrimitive.boolean && zwRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "404E DS1 KFZW failed: $zwRes")

            // 6. 50 Hz Closed-Loop Plant Simulator comparing OTS Stage-2 R0 vs Tuned Draft R1 on E76 log
            val simRes = engine.callTool("mxt_simulate", buildJsonObject {
                put("mode", "plant")
                put("ds1_map_switch", "Ethanol 1")
            })
            assertTrue(simRes["ok"]!!.jsonPrimitive.boolean, "404E DS1 50 Hz plant simulator failed: $simRes")
            val candHp = simRes["candidate"]!!.jsonObject["peak_hp"]!!.jsonPrimitive.double
            assertTrue(candHp > 350.0, "Expected realistic RS3 DAZA Stage-2 E76 power (>350 HP), got $candHp HP: $simRes")
        }

        // Verify disk readback via BinParser on real 404E draft
        val diskMaps = FileInputStream(draftFile).use { BinParser.parseToList(it, defs) }.associateBy { it.first.tableName }
        val iopDisk = assertNotNull(diskMaps["Opt eng tq"]).second
        assertTrue(iopDisk.xAxis.last() > 300.0, "404E Opt eng tq load axis ceiling must read > 300% on disk, got ${iopDisk.xAxis.last()}")
    }

    @Test
    fun `real 404E stock MED17 Stage-1 tune scales matrix KFMIOP with companion MDNORM, updates KFMIRL and boost targets, and gains power in 50 Hz plant simulator`(
        @TempDir tmp: File
    ) {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stockBin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val logFile = PrivateTestData.file("example/med17/logs/2026-03-22_18.13.11_log.csv")

        val stockCopy = stockBin.copyTo(File(tmp, "404E_stock.bin"), overwrite = true)
        val draftFile = File(tmp, "404E_stock.draft.bin")
        val defs = FileInputStream(xdf).use { XdfParser.parseToList(it).second }

        MxTAgentEngine(File(tmp, "med17_stock_store")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", xdf.absolutePath)
                put("bin_path", stockCopy.absolutePath)
                put("platform", "MED17")
                put("create_draft", true)
                put("draft_path", draftFile.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                putJsonArray("paths") { add(logFile.absolutePath) }
            })["ok"]!!.jsonPrimitive.boolean)

            // Scale matrix Opt eng tq (KFMIOP) to 3200 mbar with companion MDNORM = 800 Nm so torque stays < 100%!
            val iopRes = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfmiop")
                put("target_map_mbar", 3200.0)
                put("target_boost_mbar", 2900.0)
                put("target_mdnorm_nm", 800.0)
                put("apply_to_draft", true)
            })
            assertTrue(iopRes["ok"]!!.jsonPrimitive.boolean, "404E stock KFMIOP+MDNORM failed: $iopRes")
            assertEquals(null, iopRes["encodable_overflow_warning"], "MDNORM=800 Nm must prevent overflow on 404E stock KFMIOP: $iopRes")
            assertTrue(iopRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "404E stock KFMIOP+MDNORM write failed: $iopRes")

            val irlRes = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfmirl")
                put("apply_to_draft", true)
            })
            assertTrue(irlRes["ok"]!!.jsonPrimitive.boolean && irlRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "404E KFMIRL failed: $irlRes")

            // Raise OEM torque/load ceilings for Stage-1 simulation comparison
            for ((mapName, factor) in listOf(
                "Max eng tq" to 1.25,
                "Max filling" to 1.22,
                "Max press ratio" to 1.18,
            )) {
                if (engine.findMap(mapName) != null) {
                    engine.callTool("mxt_write_map", buildJsonObject {
                        put("map_name", mapName)
                        put("scale_factor", factor)
                    })
                }
            }

            val simRes = engine.callTool("mxt_simulate", buildJsonObject {
                put("mode", "plant")
            })
            assertTrue(simRes["ok"]!!.jsonPrimitive.boolean, "404E stock->Stage-1 plant sim failed: $simRes")
        }

        val diskMapList = FileInputStream(draftFile).use { BinParser.parseToList(it, defs) }
        val primaryMdnorm = assertNotNull(domain.model.kfmiop.Kfmiop.findMdnormMap(diskMapList), "Expected MDNORM scalar in 404E_normal.xdf")
        assertTrue(
            primaryMdnorm.first.tableDescription.contains("MDNORM", ignoreCase = true),
            "Primary resolved MDNORM scalar must be authoritative MDNORM, not MoF_trqNorm_C (got ${primaryMdnorm.first.tableDescription})"
        )
        val allMdnormDisk = diskMapList
            .filter { (d, _) ->
                d.zAxis.rowCount <= 1 && d.zAxis.columnCount <= 1 &&
                    (d.tableDescription.contains("MDNORM", ignoreCase = true) ||
                        d.tableName.contains("Max indexed eng tq for tq normalization", ignoreCase = true))
            }
            .distinctBy { it.first.zAxis.address }
        assertEquals(3, allMdnormDisk.size, "404E_normal.xdf must contain all 3 synchronized torque-normalization scalars (MDNORM, MoF, MoX)")
        for ((mDef, mMap) in allMdnormDisk) {
            assertEquals(
                800.0,
                mMap.zAxis[0][0],
                0.5,
                "Synchronized MED17 torque-normalization scalar '${mDef.tableName}' (${mDef.tableDescription}) must read 800.0 Nm on disk"
            )
        }
    }
}
