package ecu

import agent.MxTAgentEngine
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.project.CarDefinitions
import data.project.ProjectStore
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ecu.registry.EcuModules
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonArray
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileInputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Pass 3 reproduce-first TDD + end-to-end real customer tune, disk-readback, and 50 Hz
 * `ClosedLoopEngineSimulator` verification for Bosch MED9.1 (`1K0907115S_STOCK.bin` +
 * `1K0907115S.xdf` + `example/med9/logs/open_loop_log.csv`).
 */
class Med9EndToEndTuneWorkflowTest {

    private companion object {
        val MED9_BIN = File("binaries/med9/1K0907115S_STOCK.bin")
        val MED9_XDF = File("binaries/med9/1K0907115S.xdf")
        val MED9_LDRPID_LOG = File("example/med9/logs/ldrpid_log.csv")
        val MED9_WOT_LOG = File("example/med9/logs/open_loop_log.csv")
    }

    @Test
    fun `Med9PhysicsModel uses EA113 2_0 TFSI 4-cylinder defaults and Med9MapCatalog resolves canonical maps without stratified collisions`() {
        assertTrue(MED9_BIN.isFile && MED9_XDF.isFile)
        val med9 = EcuModules.forPlatform(EcuPlatform.MED9)

        assertEquals(1.984, med9.physics.defaultDisplacementLiters, 1e-6, "MED9 displacement must be 1.984 L (EA113 2.0 TFSI)")
        assertEquals(4, med9.physics.defaultCylinders, "MED9 cylinder count must be 4")
        assertEquals(6, med9.physics.defaultGearRatios.size, "MED9 must expose 6-speed 02Q gear ratios")
        assertEquals(3.400, med9.physics.defaultGearRatios[0], 1e-3)

        val defs = FileInputStream(MED9_XDF).use { XdfParser.parseToList(it).second }
        val maps = FileInputStream(MED9_BIN).use { BinParser.parseToList(it, defs) }

        val resolved = listOf(
            "KRKTE" to "Conversion of Relative Fuel Mass into Effective Injection time (KRKATE)",
            "KRKATE" to "Conversion of Relative Fuel Mass into Effective Injection time (KRKATE)",
            "KFMIOP" to "Optimal Engine Torque (KFMIOP)",
            "KFMIRL" to "Specified Load (KFMIRL)",
            "KFZW" to "Ignition Timing KFZW_0_A",
            "KFZW2" to "Ignition Timing KFZW2_0_A",
            "KFZWOP" to "Optimal Ignition Angle (KFZWOP)",
            "LDRXN" to "Max Load (LDXRN)",
            "KFLDRL" to "Boost Linearization (KFLDRL)",
            "KFLDIMX" to "Boost I-Regulator Limit (KFLDIMX)",
            "KFLDHBN" to "Max Compressor Pressure Ratio (KFLDHBN)",
            "KFKHFM" to "MAF Correction Map (KFKHFM)",
            "KFVPDKSD" to "Max Permissible Pressure Ratio (KFVPDKLD)",
            "WDKUGDN" to "Throttle Angle No-Restriction (WDKUGDN)",
            "LAMFA" to "Lambda Drivers Wish LAMFA_0_A",
        )
        for ((canonical, expectedTitle) in resolved) {
            val match = assertNotNull(
                med9.mapCatalog.resolveCanonicalMap(canonical, maps, hack5120 = false),
                "Med9MapCatalog must resolve canonical '$canonical'"
            )
            assertEquals(expectedTitle, match.first.tableName, "Canonical '$canonical' resolved wrong table")
        }

        // EcuCalibrationSnapshot must resolve LDRXN ("Max Load (LDXRN)") and KFKHFM ("MAF Correction Map (KFKHFM)")
        val snap = EcuCalibrationSnapshot.fromBin(MED9_BIN, defs, EcuPlatform.MED9)
        assertNotNull(snap.ldrxn, "MED9 EcuCalibrationSnapshot must resolve LDRXN ('Max Load (LDXRN)')")
        assertNotNull(snap.kfkhfm, "MED9 EcuCalibrationSnapshot must resolve KFKHFM ('MAF Correction Map (KFKHFM)')")
        assertNotNull(snap.kfmiop, "MED9 EcuCalibrationSnapshot must resolve KFMIOP")
        assertNotNull(snap.kfmirl, "MED9 EcuCalibrationSnapshot must resolve KFMIRL")
        assertNotNull(snap.kfzw, "MED9 EcuCalibrationSnapshot must resolve KFZW")
        assertEquals(1.984, snap.displacementLiters, 1e-6)

        // Bosch stock MED9 oracle: normalized stock KFMIOP inverted via KfmirlInverse must reproduce
        // normalized stock KFMIRL closely across in-range torque cells!
        val iopPair = med9.mapCatalog.resolveCanonicalMap("KFMIOP", maps, false)!!
        val irlPair = med9.mapCatalog.resolveCanonicalMap("KFMIRL", maps, false)!!
        assertTrue(med9.physics.isKfmiopStoredRpmOnX(iopPair.first), "MED9 KFMIOP must be detected as RPM-on-X")
        val normStockIop = med9.physics.normalizeKfmiop(iopPair.second, iopPair.first)
        val normStockIrl = domain.math.map.Map3d.transpose(irlPair.second)
        val stockIrlInverse = domain.model.kfmirl.KfmirlInverse.calculate(normStockIop, normStockIrl)
        var maxInRangeDiff = 0.0
        for (r in normStockIrl.zAxis.indices) {
            for (c in normStockIrl.zAxis[r].indices) {
                maxInRangeDiff = maxOf(maxInRangeDiff, kotlin.math.abs(stockIrlInverse.zAxis[r][c] - normStockIrl.zAxis[r][c]))
            }
        }
        assertTrue(
            maxInRangeDiff <= 1.5,
            "Normalized stock MED9 KFMIRL must match linear inverse of normalized stock KFMIOP within 1.5% load (maxDiff=$maxInRangeDiff)"
        )
    }

    @Test
    fun `MED9 end-to-end Stage-1 customer tune writes transposed KFMIOP, shared-axis KFZW, LDRXN, KRKATE, passes BinParser readback, and gains boost and power in 50 Hz plant simulator`(
        @TempDir tmp: File
    ) {
        assertTrue(MED9_BIN.isFile && MED9_XDF.isFile && MED9_LDRPID_LOG.isFile && MED9_WOT_LOG.isFile)

        val storeDir = File(tmp, "med9_customer_store")
        val store = ProjectStore(storeDir)
        val customer = store.addCustomer("Mk5 GTI Customer")
        val stockCopy = MED9_BIN.copyTo(File(tmp, "1K0907115S_R0.bin"), overwrite = true)
        val car = store.createCar(
            customerId = customer.id,
            name = "2007 Golf GTI 2.0 TFSI BWA",
            family = EcuPlatform.MED9,
            stockBin = stockCopy,
            definitions = CarDefinitions(xdf = MED9_XDF.absolutePath),
            profileName = "VW Golf V GTI 2.0 TFSI — MED9.1",
            partNumber = "1K0907115S",
        )

        val defs = FileInputStream(MED9_XDF).use { XdfParser.parseToList(it).second }
        val stockMaps = FileInputStream(stockCopy).use { BinParser.parseToList(it, defs) }.associateBy { it.first.tableName }

        val draftFile: File
        MxTAgentEngine(storeDir).use { engine ->
            // 1. Open customer car & create Draft R1
            val openRes = engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", car.id)
            })
            assertTrue(openRes["ok"]!!.jsonPrimitive.boolean, "open_car failed: $openRes")

            val draftRes = engine.callTool("mxt_project", buildJsonObject {
                put("action", "create_draft")
            })
            assertTrue(draftRes["ok"]!!.jsonPrimitive.boolean, "create_draft failed: $draftRes")
            draftFile = File(draftRes["draft_bin"]!!.jsonPrimitive.content)

            // 2. Load real MED9 logs & verify dyno
            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                putJsonArray("paths") {
                    add(MED9_WOT_LOG.absolutePath)
                }
            })["ok"]!!.jsonPrimitive.boolean)

            // 3. KRKATE injector scaling with platform defaults (must auto-use 1984 cc / 4 cyl & write KRKATE!)
            val krkteRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "krkte")
                put("injector_cc", 1150.0)
                put("fuel_density_g_cc", 0.745)
                put("apply_to_draft", true)
            })
            assertTrue(krkteRes["ok"]!!.jsonPrimitive.boolean, "MED9 krkte failed: $krkteRes")
            assertEquals(1984.0, krkteRes["displacement_cc"]!!.jsonPrimitive.double, 0.5, "MED9 krkte must default to 1984 cc")
            assertEquals(4, krkteRes["cylinders"]!!.jsonPrimitive.int, "MED9 krkte must default to 4 cylinders")
            assertTrue(krkteRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "MED9 KRKATE write failed: $krkteRes")

            // Restore stock KRKATE so Stage-1 fuel trims stay stoich/rich on stock injectors for plant simulation
            val stockKrkate = stockMaps["Conversion of Relative Fuel Mass into Effective Injection time (KRKATE)"]!!.second.zAxis[0][0]
            assertTrue(engine.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "KRKATE")
                put("scalar_value", stockKrkate)
            })["ok"]!!.jsonPrimitive.boolean)

            // 4. Raise LDRXN (canonical alias -> "Max Load (LDXRN)") + KFLDHBN for Stage-1 (~195% load / ~1.35 bar boost)
            val stockLdrxn = stockMaps["Max Load (LDXRN)"]!!.second
            val stage1LdrxnRow = stockLdrxn.xAxis.mapIndexed { idx, rpm ->
                when {
                    rpm < 1800.0 -> stockLdrxn.zAxis[0][idx]
                    rpm in 1800.0..2400.0 -> maxOf(stockLdrxn.zAxis[0][idx], 165.0)
                    rpm in 2400.0..5600.0 -> 195.0
                    else -> 182.0
                }
            }
            val ldrxnWrite = engine.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "LDRXN")
                putJsonArray("z_values") {
                    addJsonArray { stage1LdrxnRow.forEach { add(it) } }
                }
            })
            assertTrue(ldrxnWrite["ok"]!!.jsonPrimitive.boolean, "Stage-1 LDRXN write via canonical name failed: $ldrxnWrite")

            val hbnWrite = engine.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "KFLDHBN")
                put("scale_factor", 1.18)
            })
            assertTrue(hbnWrite["ok"]!!.jsonPrimitive.boolean, "Stage-1 KFLDHBN write failed: $hbnWrite")

            // 5. Rescale transposed KFMIOP (16 RPM on X x 11 Load on Y) to 2550 mbar MAP / 2350 mbar boost + chain inverse KFMIRL
            val iopRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfmiop")
                put("target_map_mbar", 2550.0)
                put("target_boost_mbar", 2350.0)
                put("apply_to_draft", true)
            })
            assertTrue(iopRes["ok"]!!.jsonPrimitive.boolean && iopRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "MED9 kfmiop failed: $iopRes")

            val irlRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfmirl")
                put("apply_to_draft", true)
            })
            assertTrue(irlRes["ok"]!!.jsonPrimitive.boolean && irlRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "MED9 kfmirl failed: $irlRes")

            // 6. Rescale KFZWOP (+ shared-axis KFZWOP2) & KFZW (+ shared-axis KFZW_1_A..2_A, KFZW2_0_A..2_A, KFZWMN*, ZWMN)
            val zwopRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfzwop")
                put("sync_x_from_kfmiop", true)
                put("apply_to_draft", true)
            })
            assertTrue(zwopRes["ok"]!!.jsonPrimitive.boolean && zwopRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "MED9 kfzwop failed: $zwopRes")

            val zwRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfzw")
                put("sync_x_from_kfmiop", true)
                put("apply_to_draft", true)
            })
            assertTrue(zwRes["ok"]!!.jsonPrimitive.boolean && zwRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "MED9 kfzw failed: $zwRes")

            // 7. Also calibrate & write transposed LDRPID (KFLDRL 10x16 & KFLDIMX 8x16) from real MED9 ldrpid_log.csv!
            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                putJsonArray("paths") { add(MED9_LDRPID_LOG.absolutePath) }
            })["ok"]!!.jsonPrimitive.boolean)
            val ldrRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "ldrpid")
                put("apply_to_draft", true)
            })
            assertTrue(
                ldrRes["ok"]!!.jsonPrimitive.boolean && ldrRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean,
                "MED9 transposed ldrpid write failed: $ldrRes"
            )

            // 8. Re-load WOT log and run 50 Hz Closed-Loop Plant Simulator comparing Stock R0 vs Stage-1 Draft R1!
            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                putJsonArray("paths") { add(MED9_WOT_LOG.absolutePath) }
            })["ok"]!!.jsonPrimitive.boolean)

            val simRes = engine.callTool("mxt_simulate", buildJsonObject {
                put("mode", "plant")
                put("rpm_start", 2500.0)
                put("rpm_end", 6200.0)
            })
            assertTrue(simRes["ok"]!!.jsonPrimitive.boolean, "MED9 50 Hz plant simulation failed: $simRes")

            val baseSim = simRes["base"]!!.jsonObject
            val candSim = simRes["candidate"]!!.jsonObject
            val baseHp = baseSim["peak_hp"]!!.jsonPrimitive.double
            val candHp = candSim["peak_hp"]!!.jsonPrimitive.double
            val baseBoostPsi = baseSim["peak_boost_psi"]!!.jsonPrimitive.double
            val candBoostPsi = candSim["peak_boost_psi"]!!.jsonPrimitive.double
            val baseLoadPct = baseSim["peak_load_pct"]!!.jsonPrimitive.double
            val candLoadPct = candSim["peak_load_pct"]!!.jsonPrimitive.double

            assertTrue(
                candLoadPct > baseLoadPct + 15.0,
                "Stage-1 MED9 tune must increase simulated peak load by > 15% (base=$baseLoadPct%, cand=$candLoadPct%, sim=$simRes)"
            )
            assertTrue(
                candBoostPsi > baseBoostPsi + 2.0,
                "Stage-1 MED9 tune must increase simulated peak boost by > 2 PSI (base=$baseBoostPsi PSI, cand=$candBoostPsi PSI, sim=$simRes)"
            )
            assertTrue(
                candHp > baseHp + 20.0,
                "Stage-1 MED9 tune must increase simulated peak power by > 20 HP (base=$baseHp HP, cand=$candHp HP, sim=$simRes)"
            )
        }

        // 9. Re-parse written Draft R1 directly from disk via BinParser and verify all transposed & shared-axis invariants!
        val diskMaps = FileInputStream(draftFile).use { BinParser.parseToList(it, defs) }.associateBy { it.first.tableName }
        val iopDisk = diskMaps["Optimal Engine Torque (KFMIOP)"]!!.second
        // Stored orientation on MED9 MUST remain RPM on X (16 cols, ~500..6520 RPM) x Load on Y (11 rows, rescaled > 185%)!
        assertEquals(16, iopDisk.xAxis.size, "MED9 KFMIOP X-axis must remain 16 RPM cols on disk")
        assertEquals(11, iopDisk.yAxis.size, "MED9 KFMIOP Y-axis must remain 11 Load rows on disk")
        assertTrue(iopDisk.xAxis.last() > 6000.0, "MED9 KFMIOP X-axis on disk must still hold RPM (~6520), got ${iopDisk.xAxis.toList()}")
        assertTrue(iopDisk.yAxis.last() > 185.0, "MED9 KFMIOP Y-axis on disk must hold rescaled load (>185%), got ${iopDisk.yAxis.toList()}")

        val zw0Disk = diskMaps["Ignition Timing KFZW_0_A"]!!.second
        val zw1Disk = diskMaps["Ignition Timing KFZW_1_A"]!!.second
        val zw2Disk = diskMaps["Ignition Timing KFZW2_0_A"]!!.second
        val zwopDisk = diskMaps["Optimal Ignition Angle (KFZWOP)"]!!.second
        val zwop2Disk = diskMaps["Optimal Ignition Angle Variant 2 (KFZWOP2)"]!!.second

        assertEquals(iopDisk.yAxis.last(), zw0Disk.xAxis.last(), 0.2, "KFZW_0_A X-axis must sync to KFMIOP top load")
        assertEquals(zw0Disk.xAxis.toList(), zw1Disk.xAxis.toList(), "Shared-axis KFZW_1_A X-axis must match KFZW_0_A")
        assertEquals(zw0Disk.xAxis.toList(), zw2Disk.xAxis.toList(), "Shared-axis KFZW2_0_A X-axis must match KFZW_0_A")
        assertEquals(iopDisk.yAxis.last(), zwopDisk.xAxis.last(), 0.2, "KFZWOP X-axis must sync to KFMIOP top load")
        assertEquals(zwopDisk.xAxis.toList(), zwop2Disk.xAxis.toList(), "Shared-axis KFZWOP2 X-axis must match KFZWOP")

        val irlDisk = diskMaps["Specified Load (KFMIRL)"]!!.second
        assertEquals(16, irlDisk.xAxis.size, "MED9 KFMIRL X-axis must remain 16 RPM cols on disk")
        assertEquals(12, irlDisk.yAxis.size, "MED9 KFMIRL Y-axis must remain 12 Torque % rows on disk")
        assertTrue(
            irlDisk.zAxis.flatMap { it.asList() }.max() > 190.0,
            "MED9 Stage-1 KFMIRL on disk must allow > 190% load after transposed inverse write"
        )

        val drlDisk = diskMaps["Boost Linearization (KFLDRL)"]!!.second
        val imxDisk = diskMaps["Boost I-Regulator Limit (KFLDIMX)"]!!.second
        assertEquals(16, drlDisk.xAxis.size, "MED9 KFLDRL X-axis must remain 16 RPM cols on disk")
        assertEquals(10, drlDisk.yAxis.size, "MED9 KFLDRL Y-axis must remain 10 Duty rows on disk")
        assertEquals(16, imxDisk.xAxis.size, "MED9 KFLDIMX X-axis must remain 16 RPM cols on disk")
        assertEquals(8, imxDisk.yAxis.size, "MED9 KFLDIMX Y-axis must remain 8 Pressure rows on disk")
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `Desktop UI KfmirlViewModel normalizes transposed MED9 KFMIRL for display and denormalizes back to RPM-on-X on disk`(
        @TempDir tmp: File
    ) {
        val dispatcher = kotlinx.coroutines.test.UnconfinedTestDispatcher()
        val draftBin = MED9_BIN.copyTo(File(tmp, "med9_ui_kfmirl.bin"), overwrite = true)
        val defs = FileInputStream(MED9_XDF).use { XdfParser.parseToList(it).second }
        val tables = FileInputStream(draftBin).use { BinParser.parseToList(it, defs) }
        val med9 = EcuModules.forPlatform(EcuPlatform.MED9)
        val iopPair = med9.mapCatalog.resolveCanonicalMap("KFMIOP", tables, false)!!
        val irlPair = med9.mapCatalog.resolveCanonicalMap("KFMIRL", tables, false)!!

        val cal = di.FakeCalibrationRepository(
            domain.port.CalibrationState(
                tables = tables,
                tableDefinitions = defs,
                binFile = draftBin,
                mapSource = draftBin
            )
        ).apply {
            assignSlot(domain.port.CalibrationMapSlot.KFMIOP, iopPair)
            assignSlot(domain.port.CalibrationMapSlot.KFMIRL, irlPair)
        }
        val draft = data.project.draft.Draft(
            carId = "med9-ui",
            number = 1,
            parent = 0,
            binFile = draftBin,
            createdAt = java.time.Instant.EPOCH
        )
        val realGateway = data.adapter.FileBinWriteGateway(
            writeTargetFlow = kotlinx.coroutines.flow.MutableStateFlow(data.project.draft.WriteTarget.ToDraft(draft)),
            knownDefinitionsProvider = { defs }
        )
        val koinApp = di.MxTKoin.createApplication(
            listOf(
                di.fakeMxTModule(
                    dispatchers = di.TestDispatcherProvider(dispatcher),
                    calibration = cal,
                    binWriter = di.FakeBinWriteGateway(data.project.draft.WriteTarget.ToDraft(draft)),
                    sharedAxes = di.FakeSharedAxisWorkspace(),
                    logsFactory = { di.FakeLogSessionRepository() }
                ),
                org.koin.dsl.module {
                    single<domain.port.BinWriteGateway> { realGateway }
                    scope<di.CarScopeOwner> {
                        scoped<domain.port.BinWriteGateway> { realGateway }
                    }
                }
            )
        )
        try {
            val ctx = data.project.CarContext.forPlatform(EcuPlatform.MED9)
            val (scope, _) = di.MxTKoin.openCarScope(koinApp.koin, ctx, "med9-kfmirl-ui")
            val vm = scope.get<ui.screens.kfmirl.KfmirlViewModel> { org.koin.core.parameter.parametersOf(ctx) }
            val state = vm.uiState.value

            val uiOut = assertNotNull(state.finalOutputKfmirl, "KfmirlViewModel must compute finalOutputKfmirl on MED9")
            // In UI display convention: X = 12 Torque % cols (< 100%), Y = 16 RPM rows (up to ~6500 RPM)
            assertEquals(12, uiOut.xAxis.size, "UI KFMIRL X-axis must be normalized to 12 Torque % cols")
            assertEquals(16, uiOut.yAxis.size, "UI KFMIRL Y-axis must be normalized to 16 RPM rows")
            assertEquals(16, state.editedYAxis[0].size, "UI editedYAxis must hold 16 RPM breakpoints for KFMIOP sync")

            // Scale KFMIOP load axis upward to 215% in UI and write KFMIRL back to disk!
            val scaledLoadAxis = domain.math.RescaleAxis.rescaleAxis(state.editedXAxis[0], 215.0)
            vm.updateXAxis(arrayOf(scaledLoadAxis))
            assertTrue(vm.uiState.value.canWrite, "KfmirlViewModel must allow writing rescaled MED9 KFMIRL: ${vm.uiState.value.writeRefusal}")

            vm.requestWrite()
            val outcome = vm.confirmWrite()
            assertEquals(domain.port.BinWriteOutcome.Success, outcome, "KfmirlViewModel MED9 write failed: $outcome")

            val afterDisk = FileInputStream(draftBin).use { BinParser.parseToList(it, defs) }.associateBy { it.first.tableName }
            val irlDisk = afterDisk["Specified Load (KFMIRL)"]!!.second
            assertEquals(16, irlDisk.xAxis.size, "Written MED9 KFMIRL on disk must keep 16 RPM cols on X")
            assertEquals(12, irlDisk.yAxis.size, "Written MED9 KFMIRL on disk must keep 12 Torque % rows on Y")
            assertTrue(irlDisk.zAxis.flatMap { it.asList() }.max() > 195.0, "Written MED9 KFMIRL on disk must reflect 215% load rescale")
            scope.close()
        } finally {
            koinApp.close()
        }
    }
}
