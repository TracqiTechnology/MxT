package domain.model.med17

import agent.MxTAgentEngine
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.project.CarContext
import data.project.CarDefinitions
import data.project.ProjectStore
import di.MxTKoin
import domain.model.fueltrim.FuelTrimBulkApply
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import ui.screens.fueltrim.FuelTrimViewModel
import java.io.File
import java.io.FileInputStream
import kotlin.test.assertContentEquals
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
        val xdfSrc = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val otsBin = PrivateTestData.file("example/med17/404E/ots/ots-stage-2.bin")
        val e5Log = PrivateTestData.file("example/med17/logs/2026-03-22_18.13.11_log.csv")   // median ethanolpercent = 5.0%, mapswitch = 0
        val e76Log = PrivateTestData.file("example/med17/logs/2023-05-19_21.31.12_log.csv")  // median ethanolpercent = 75.7%, mapswitch = 1

        val xdf = xdfSrc.copyTo(File(tmp, "404E_normal_copy.xdf"), overwrite = true)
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
            // Snapshot Gasoline rk_w tables after E5 trim vs after E76 trim: E76 trim must NOT touch ANY Gasoline rk_w table on disk!
            val afterE76Maps = FileInputStream(draftFile).use { BinParser.parseToList(it, defs) }.associateBy { it.first.tableName }
            for ((title, e5Pair) in afterE5Maps) {
                if (title.contains("gasoline", ignoreCase = true) && e5Pair.first.tableDescription.contains("= rk_w")) {
                    val afterZ = afterE76Maps[title]!!.second.zAxis
                    for (r in afterZ.indices) for (c in afterZ[r].indices) {
                        assertEquals(e5Pair.second.zAxis[r][c], afterZ[r][c], 1e-6, "Gasoline table '$title'[$r][$c] mutated by E76 log!")
                    }
                }
            }

            // 3. Rescale the KFMIOP load ceiling with the DS1 definition.
            val rawTorque = replay.RawXdf(xdf)
            val storedTorque = rawTorque.tables.first { it.description.startsWith("KFMIOP ") }
            val beforeTorque = draftFile.readBytes()
            val ceiling = storedTorque.otherAxis(beforeTorque).values(beforeTorque).flatten().last()
            val maxLoad = replay.med17MaxLoadTarget(rawTorque, storedTorque, beforeTorque, 394.06 / ceiling)
            val iopRes = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfmiop")
                put("target_max_load", maxLoad)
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

        // Verify disk readback via BinParser on real 404E draft across Opt eng tq, PFI share Ethanol 1, and KFZW Ethanol 1 + shared-axis siblings!
        val diskMaps = FileInputStream(draftFile).use { BinParser.parseToList(it, defs) }.associateBy { it.first.tableName }
        val iopDisk = assertNotNull(diskMaps["Opt eng tq"]).second
        assertTrue(iopDisk.xAxis.last() > 300.0, "404E Opt eng tq load axis ceiling must read > 300% on disk, got ${iopDisk.xAxis.last()}")
        val pfiEth1 = assertNotNull(diskMaps["PFI share normal op HOM warm Ethanol 1"], "Missing PFI share normal op HOM warm Ethanol 1").second
        assertTrue(pfiEth1.zAxis.all { row -> row.all { it in 0.0..1.0 } }, "Written 404E PFI split Ethanol 1 fraction must lie in 0..1.0 on disk")
        val beforePfiEth1 = beforeMaps["PFI share normal op HOM warm Ethanol 1"]!!.second
        assertTrue(
            pfiEth1.zAxis.indices.any { r -> pfiEth1.zAxis[r].indices.any { c -> kotlin.math.abs(pfiEth1.zAxis[r][c] - beforePfiEth1.zAxis[r][c]) > 1e-4 } },
            "Written 404E PFI split Ethanol 1 on disk must reflect reverse_pfi_split update"
        )
        val kfzwEth1 = assertNotNull(diskMaps["Ignition GDI ex cam control/std valve lift (MAIN) Ethanol 1"]).second
        assertEquals(295.0, kfzwEth1.xAxis.last(), 0.5, "Written 404E KFZW Ethanol 1 load axis must read 295.0% on disk")
    }

    @Test
    fun `real 404E stock MED17 Stage-1 tune scales matrix KFMIOP with companion MDNORM, updates KFMIRL and boost targets, and gains power in 50 Hz plant simulator`(
        @TempDir tmp: File
    ) {
        val xdfSrc = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stockBin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val logFile = PrivateTestData.file("example/med17/logs/2026-03-22_18.13.11_log.csv")

        val xdf = xdfSrc.copyTo(File(tmp, "404E_stock_copy.xdf"), overwrite = true)
        val stockCopy = stockBin.copyTo(File(tmp, "404E_stock.bin"), overwrite = true)
        val draftFile = File(tmp, "404E_stock.draft.bin")
        val defs = FileInputStream(xdf).use { XdfParser.parseToList(it).second }

        val raw = replay.RawXdf(xdf)
        val stockBytes = stockCopy.readBytes()
        val torque = raw.tables.first { it.description.startsWith("KFMIOP ") }
        val norm = raw.tables.first { it.description.startsWith("MDNORM ") }.z
        val normTarget = 800.0
        val fileLoad = torque.otherAxis(stockBytes)
        val maxLoad = fileLoad.values(stockBytes).flatten().last() * normTarget /
            norm.values(stockBytes).single().single() - fileLoad.oneCount(stockBytes)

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

            // One load target puts the optimum map, inverse, and normalization into the draft.
            val iopRes = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfmiop")
                put("target_max_load", maxLoad)
                put("apply_to_draft", true)
            })
            assertTrue(iopRes["ok"]!!.jsonPrimitive.boolean, "404E stock KFMIOP+MDNORM failed: $iopRes")
            assertEquals(null, iopRes["encodable_overflow_warning"], "MDNORM=800 Nm must prevent overflow on 404E stock KFMIOP: $iopRes")
            assertTrue(iopRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "404E stock KFMIOP+MDNORM write failed: $iopRes")

            val torqueDraft = draftFile.readBytes()
            val inverse = raw.tables.first { it.description.startsWith("KFMIRL ") }
            assertTrue(inverse.z.values(torqueDraft) != inverse.z.values(stockBytes), "KFMIRL changed in the atomic write")
            val topTorque = inverse.otherAxis(torqueDraft).values(torqueDraft).flatten().last()
            val limitSymbols = Regex("""\b(?:KLMDMXNMOT(?:VS)?|KFMDMAXNMOT(?:S|VS|VSS)|KFMDRLMXNMOT)\b""")
            val limitTables = raw.tables.filter { limitSymbols.containsMatchIn(it.description) }.distinctBy { it.z.address }
            assertTrue(limitTables.size >= 2, "the definition holds the torque limits")
            for ((tableIndex, table) in limitTables.withIndex()) {
                val limit = table.z
                val old = limit.values(stockBytes).flatten()
                val actual = limit.values(torqueDraft).flatten()
                for ((index, cell) in old.withIndex()) {
                    val expected = maxOf(cell, topTorque)
                    assertTrue(kotlin.math.abs(expected - actual[index]) <= limit.oneCount(stockBytes), "torque limit $tableIndex, cell $index")
                }
            }

            // Raise the separate filling and pressure-ratio ceilings used by the plant.
            for ((mapName, factor) in listOf(
                "Limit of max tgt air filling dep on the intake man temp" to 1.22,
                "Limit of max tgt air filling dep on the intake man temp Gasoline 0" to 1.22,
                "Compression ratio to prot against overspd of turbo" to 1.18,
                "Compression ratio to prot against overspd of turbo Gasoline 0" to 1.18,
                "Compression ratio to limit the compressor outlet temp" to 1.18,
                "Compression ratio to limit the compressor outlet temp Gasoline 0" to 1.18,
            )) {
                if (engine.findMap(mapName) != null) {
                    val wRes = engine.callTool("mxt_write_map", buildJsonObject {
                        put("map_name", mapName)
                        put("scale_factor", factor)
                    })
                    assertTrue(wRes["ok"]!!.jsonPrimitive.boolean, "Failed to scale '$mapName': $wRes")
                }
            }

            val simRes = engine.callTool("mxt_simulate", buildJsonObject {
                put("mode", "plant")
            })
            assertTrue(simRes["ok"]!!.jsonPrimitive.boolean, "404E stock->Stage-1 plant sim failed: $simRes")
            val baseHp = simRes["base"]!!.jsonObject["peak_hp"]!!.jsonPrimitive.double
            val candHp = simRes["candidate"]!!.jsonObject["peak_hp"]!!.jsonPrimitive.double
            assertTrue(candHp > baseHp + 15.0, "404E Stage-1 KFMIOP+MDNORM+KFMIRL+limiters must gain > 15 HP over stock (base=$baseHp, cand=$candHp, sim=$simRes)")
        }

        val diskMapList = FileInputStream(draftFile).use { BinParser.parseToList(it, defs) }
        val storedLoad = fileLoad.values(draftFile.readBytes()).flatten().last()
        assertTrue(kotlin.math.abs(maxLoad - storedLoad) <= fileLoad.oneCount(stockBytes), "the new load ceiling is stored")
        val irlOnDisk = assertNotNull(ecu.registry.EcuModules.forPlatform(EcuPlatform.MED17).mapCatalog.resolveCanonicalMap("KFMIRL", diskMapList, false)).second
        assertTrue(irlOnDisk.zAxis.flatMap { row -> row.asList() }.max() > 240.0, "404E Stage-1 KFMIRL on disk must allow > 240% load")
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
                normTarget,
                mMap.zAxis[0][0],
                0.5,
                "Synchronized MED17 torque-normalization scalar '${mDef.tableName}' (${mDef.tableDescription}) must read 800.0 Nm on disk"
            )
        }
    }

    @Test
    fun `real DNWA 404H and 404L OTS tunes and 404E stock 63-table fuel_trim pass full Agent calibration and BinParser disk readback`(
        @TempDir tmp: File
    ) {
        val e5Log = PrivateTestData.file("example/med17/logs/2026-03-22_18.13.11_log.csv")
        val wotLog = PrivateTestData.file("example/med17/logs/2023-05-19_21.31.12_log.csv")

        // 1. Real DNWA 404H OTS Stage 2X (repeated KFLDIMX/KFLDRL breakpoints + 3 native rk_w + 21 KRKATE + optimize)
        val xdf404H = PrivateTestData.file("example/med17/404H/404H_normal.xdf").copyTo(File(tmp, "404H_normal.xdf"), overwrite = true)
        val bin404H = PrivateTestData.file("example/med17/404H/ots/ots-stage-2x-980cc.bin").copyTo(File(tmp, "404H_ots_st2x.bin"), overwrite = true)
        val draft404H: File
        MxTAgentEngine(File(tmp, "dnwa_404h_store")).use { engine ->
            val loadRes = engine.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", bin404H.absolutePath)
                put("definition_path", xdf404H.absolutePath)
                put("platform", "MED17")
                put("create_draft", true)
            })
            assertTrue(loadRes["ok"]!!.jsonPrimitive.boolean, "404H mxt_load_ecu failed: $loadRes")
            draft404H = File(loadRes["draft_bin"]!!.jsonPrimitive.content)

            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                put("path", e5Log.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            val ft404H = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "fuel_trim")
                put("trim_threshold_pct", 1.0)
                put("apply_to_draft", true)
            })
            assertTrue(ft404H["ok"]!!.jsonPrimitive.boolean, "404H DNWA fuel_trim failed: $ft404H")
            assertEquals(3, ft404H["rkw_targets"]!!.jsonArray.size, "DNWA 404H must target its 3 native HO1..3 rk_w tables")

            val krk404H = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "krkate")
                put("target", "PFI")
                put("injector_cc", 980.0)
                put("dual_fuel", true)
                put("write_ds1_slots", true)
                put("include_native", true)
                put("apply_to_draft", true)
            })
            assertTrue(krk404H["ok"]!!.jsonPrimitive.boolean && krk404H["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "404H krkate failed: $krk404H")

            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                put("path", wotLog.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            val ldr404H = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "ldrpid")
                put("apply_to_draft", true)
            })
            assertTrue(
                ldr404H["ok"]!!.jsonPrimitive.boolean && ldr404H["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean,
                "404H OTS repeated-breakpoint ldrpid write must succeed: $ldr404H"
            )

            // These logs linearize no rpm row: without the steady duty asked for, neither boost map is offered or written.
            val before404H = draft404H.readBytes()
            val plain404H = engine.callTool("mxt_optimize", buildJsonObject { put("apply_to_draft", true) })
            assertTrue(
                plain404H["ok"]!!.jsonPrimitive.boolean && plain404H["suggested_maps"]?.jsonArray?.isEmpty() == true,
                "404H mxt_optimize must offer what Boost Control offers on these logs, which is nothing: $plain404H"
            )
            assertContentEquals(before404H, draft404H.readBytes(), "404H: an optimize that offers nothing must not write")

            val opt404H = engine.callTool("mxt_optimize", buildJsonObject {
                put("apply_to_draft", true)
                put("kfldimx_from_steady_duty", true)
            })
            assertTrue(
                opt404H["ok"]!!.jsonPrimitive.boolean &&
                    opt404H["write_result"]?.jsonObject?.get("ok")?.jsonPrimitive?.boolean == true &&
                    opt404H["suggested_maps"]?.jsonArray?.isNotEmpty() == true,
                "404H mxt_optimize must produce and commit non-empty suggested maps: $opt404H"
            )
        }
        val defs404H = FileInputStream(xdf404H).use { XdfParser.parseToList(it).second }
        val imx404H = FileInputStream(draft404H).use {
            BinParser.parseToList(it, listOf(defs404H.first { d -> d.tableDescription.contains("KFLDIMX") && d.zAxis.rowCount > 1 }))
        }.single().second
        assertEquals(2100.0, imx404H.xAxis.last(), 0.5, "404H OTS repeated KFLDIMX X ceiling 2100 hPa must be preserved on disk")

        // 2. Real DNWA 404L OTS Stage 2 (repeated KFLDIMX/KFLDRL breakpoints + 0x9EA6E8] constant) + BinParser readback
        val xdf404L = PrivateTestData.file("example/med17/404L/404L_normal.xdf").copyTo(File(tmp, "404L_normal.xdf"), overwrite = true)
        val bin404L = PrivateTestData.file("example/med17/404L/ots/ots-stage-2.bin").copyTo(File(tmp, "404L_ots_st2.bin"), overwrite = true)
        val defs404L = FileInputStream(xdf404L).use { XdfParser.parseToList(it).second }
        val imxDef404L = defs404L.first { d -> d.tableDescription.contains("KFLDIMX") && d.zAxis.rowCount > 1 }
        val drlDef404L = defs404L.first { d -> d.tableDescription.contains("KFLDRL") && d.zAxis.rowCount > 1 }
        val beforeMaps404L = FileInputStream(bin404L).use { BinParser.parseToList(it, listOf(imxDef404L, drlDef404L)) }
        val beforeImx404L = beforeMaps404L[0].second
        val beforeDrl404L = beforeMaps404L[1].second
        val draft404L: File
        MxTAgentEngine(File(tmp, "dnwa_404l_store")).use { engine ->
            val load404L = engine.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", bin404L.absolutePath)
                put("definition_path", xdf404L.absolutePath)
                put("platform", "MED17")
                put("create_draft", true)
            })
            assertTrue(load404L["ok"]!!.jsonPrimitive.boolean)
            draft404L = File(load404L["draft_bin"]!!.jsonPrimitive.content)
            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                put("path", wotLog.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            val ldr404L = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "ldrpid")
                put("apply_to_draft", true)
            })
            assertTrue(
                ldr404L["ok"]!!.jsonPrimitive.boolean && ldr404L["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean,
                "404L OTS repeated-breakpoint ldrpid write must succeed: $ldr404L"
            )
            // These logs linearize no rpm row: without the steady duty asked for, neither boost map is offered or written.
            val before404L = draft404L.readBytes()
            val plain404L = engine.callTool("mxt_optimize", buildJsonObject { put("apply_to_draft", true) })
            assertTrue(
                plain404L["ok"]!!.jsonPrimitive.boolean && plain404L["suggested_maps"]?.jsonArray?.isEmpty() == true,
                "404L mxt_optimize must offer what Boost Control offers on these logs, which is nothing: $plain404L"
            )
            assertContentEquals(before404L, draft404L.readBytes(), "404L: an optimize that offers nothing must not write")

            val opt404L = engine.callTool("mxt_optimize", buildJsonObject {
                put("apply_to_draft", true)
                put("kfldimx_from_steady_duty", true)
            })
            assertTrue(
                opt404L["ok"]!!.jsonPrimitive.boolean &&
                    opt404L["write_result"]?.jsonObject?.get("ok")?.jsonPrimitive?.boolean == true,
                "404L OTS mxt_optimize write must succeed: $opt404L"
            )
        }
        val afterMaps404L = FileInputStream(draft404L).use { BinParser.parseToList(it, listOf(imxDef404L, drlDef404L)) }
        val afterImx404L = afterMaps404L[0].second
        val afterDrl404L = afterMaps404L[1].second
        assertEquals(beforeImx404L.xAxis.toList(), afterImx404L.xAxis.toList(), "404L repeated KFLDIMX X-axis must be preserved on disk")
        assertTrue(
            afterImx404L.zAxis.indices.any { r -> afterImx404L.zAxis[r].indices.any { c -> kotlin.math.abs(afterImx404L.zAxis[r][c] - beforeImx404L.zAxis[r][c]) > 0.05 } } ||
                afterDrl404L.zAxis.indices.any { r -> afterDrl404L.zAxis[r].indices.any { c -> kotlin.math.abs(afterDrl404L.zAxis[r][c] - beforeDrl404L.zAxis[r][c]) > 0.05 } },
            "404L boost control Z cells (KFLDRL/KFLDIMX) must update on disk"
        )

        // 3. Real 404E STOCK BIN fuel_trim: Agent active-switch write + full 63-table bulk apply + BinParser disk readback across all 63 rk_w tables!
        val xdf404E = PrivateTestData.file("example/med17/404E/404E_normal.xdf").copyTo(File(tmp, "404E_normal.xdf"), overwrite = true)
        val stock404E = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin").copyTo(File(tmp, "404E_stock.bin"), overwrite = true)
        val defs404E = FileInputStream(xdf404E).use { XdfParser.parseToList(it).second }
        val stock404EMapsBefore = FileInputStream(stock404E).use { BinParser.parseToList(it, defs404E) }
        val all63RkwDefs = FuelTrimBulkApply.enumerateRkwTables(stock404EMapsBefore).map { it.tableDefinition }
        assertEquals(63, all63RkwDefs.size, "404E_normal.xdf must expose all 63 rk_w tables (3 native + 60 DS1 switch)")
        val stockRkwBeforeByName = FileInputStream(stock404E).use { BinParser.parseToList(it, all63RkwDefs) }.associateBy { it.first.tableName }

        val agentDraft404E: File
        MxTAgentEngine(File(tmp, "stock_404e_ft_store")).use { engine ->
            val load404E = engine.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", stock404E.absolutePath)
                put("definition_path", xdf404E.absolutePath)
                put("platform", "MED17")
                put("create_draft", true)
            })
            assertTrue(load404E["ok"]!!.jsonPrimitive.boolean)
            agentDraft404E = File(load404E["draft_bin"]!!.jsonPrimitive.content)
            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                put("path", e5Log.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            val stockFt = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "fuel_trim")
                put("trim_threshold_pct", 1.0)
                put("apply_to_draft", true)
            })
            assertTrue(
                stockFt["ok"]!!.jsonPrimitive.boolean && stockFt["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean,
                "404E STOCK Agent fuel_trim write must succeed cleanly: $stockFt"
            )
            assertEquals(3, stockFt["rkw_tables_selected"]!!.jsonPrimitive.int)
        }
        val agentGas0After = FileInputStream(agentDraft404E).use {
            BinParser.parseToList(it, listOf(all63RkwDefs.first { d -> d.tableName == "Rel fuel mass fac inj type corr HO1 Gasoline 0" }))
        }.single().second
        val stockGas0Before = stockRkwBeforeByName.getValue("Rel fuel mass fac inj type corr HO1 Gasoline 0").second
        assertTrue(
            agentGas0After.zAxis.indices.any { r -> agentGas0After.zAxis[r].indices.any { c -> kotlin.math.abs(agentGas0After.zAxis[r][c] - stockGas0Before.zAxis[r][c]) > 1e-4 } },
            "404E STOCK Agent fuel_trim must update Gasoline 0 rk_w cells on disk"
        )

        // Full 63-table bulk apply on real 404E STOCK BIN + BinParser readback of all 63 rk_w tables:
        TestCarFixture.unconfined(File(tmp, "stock_404e_63_store")).use { fixture ->
            val opened404E = fixture.openCar(
                family = EcuPlatform.MED17,
                bin = stock404E,
                xdf = xdf404E,
                profileName = "Audi RS3 / TTRS 2.5 TFSI (DAZA) — MED17.1.62",
                openDraft = true,
            )
            val bothFuels = File(tmp, "both-fuels.csv").apply {
                writeText(buildString {
                    appendLine("DS1 firmware:test,MED17")
                    appendLine("TIME,nmot_w,rl_w,fr_w,fra_w,blendfuel,mapswitch")
                    repeat(200) { i -> appendLine("${i / 10.0},2500,75,1.10,1.0,50,0") }
                })
            }
            replay.CarLogs.open(listOf(bothFuels), fixture = fixture)
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, ctx, "404e-stock-63-bulk")
            val ftVm = scope.get<FuelTrimViewModel> { parametersOf(ctx) }
            ftVm.syncToolContext(
                carId = opened404E.car.id,
                logSignature = "404e-mixed-r0",
                logFiles = listOf(bothFuels),
                logRevisions = setOf(0),
                hasLogs = true,
                writeTarget = fixture.binWriter.resolveWriteTarget(),
            )
            ftVm.loadFiles(listOf(bothFuels))
            ftVm.updateTrimThresholdText("1.0")
            assertTrue(ftVm.applySettingsFromInputs())
            ftVm.setAllMapSwitches(true)
            ftVm.uiState.value.axisRows.forEach { ftVm.setAxisBreakpoints(it.key, it.key.original) }
            ftVm.executeBulkApply()
            assertTrue(
                ftVm.uiState.value.bulkApplyProgress.orEmpty().startsWith("✓ Applied corrections to 63 table(s)"),
                "Expected all 63 initialized 404E stock rk_w tables applied, got: ${ftVm.uiState.value.bulkApplyProgress}"
            )
            val bulkDraftAfter = FileInputStream(opened404E.draft!!.binFile).use { BinParser.parseToList(it, all63RkwDefs) }
            assertEquals(63, bulkDraftAfter.size)
            for ((def, mapAfter) in bulkDraftAfter) {
                val mapBefore = stockRkwBeforeByName.getValue(def.tableName).second
                assertTrue(
                    mapAfter.zAxis.indices.any { r -> mapAfter.zAxis[r].indices.any { c -> kotlin.math.abs(mapAfter.zAxis[r][c] - mapBefore.zAxis[r][c]) > 1e-4 } },
                    "All 63 404E stock rk_w tables must reflect trim corrections on BinParser readback (unchanged: ${def.tableName})"
                )
            }
        }
    }
}
