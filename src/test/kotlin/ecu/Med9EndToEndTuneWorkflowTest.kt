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
        assertTrue(MED9_BIN.isFile, "BIN not found: ${MED9_BIN.path}")
        assertTrue(MED9_XDF.isFile, "XDF not found: ${MED9_XDF.path}")
        val med9 = EcuModules.forPlatform(EcuPlatform.MED9)

        assertEquals(1.984, med9.physics.defaultDisplacementLiters, 1e-6, "MED9 displacement must be 1.984 L (EA113 2.0 TFSI)")
        assertEquals(4, med9.physics.defaultCylinders, "MED9 cylinder count must be 4")
        assertEquals(7, med9.physics.defaultGearRatios.size, "MED9 must expose [default, 1st..6th] 02Q gear ratios")
        assertEquals(1.333, med9.physics.defaultGearRatios[0], 1e-3, "Index 0 default ratio must be 3rd gear (1.333)")
        assertEquals(3.400, med9.physics.defaultGearRatios[1], 1e-3, "Index 1 must be 1st gear (3.400)")
        assertEquals(3.400, med9.simulator.defaultGearRatios()[1], 1e-3, "MED9 simulator must wire 02Q gear ratios")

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
        assertTrue(MED9_BIN.isFile, "BIN not found: ${MED9_BIN.path}")
        assertTrue(MED9_XDF.isFile, "XDF not found: ${MED9_XDF.path}")
        assertTrue(MED9_LDRPID_LOG.isFile, "LDRPID log not found: ${MED9_LDRPID_LOG.path}")
        assertTrue(MED9_WOT_LOG.isFile, "WOT log not found: ${MED9_WOT_LOG.path}")

        val storeDir = File(tmp, "med9_customer_store")
        val store = ProjectStore(storeDir)
        val customer = store.addCustomer("Mk5 GTI Customer")
        val stockCopy = MED9_BIN.copyTo(File(tmp, "1K0907115S_R0.bin"), overwrite = true)
        val xdfCopy = MED9_XDF.copyTo(File(tmp, "1K0907115S_copy.xdf"), overwrite = true)
        val car = store.createCar(
            customerId = customer.id,
            name = "2007 Golf GTI 2.0 TFSI BWA",
            family = EcuPlatform.MED9,
            stockBin = stockCopy,
            definitions = CarDefinitions(xdf = xdfCopy.absolutePath),
            profileName = "VW Golf V GTI 2.0 TFSI — MED9.1",
            partNumber = "1K0907115S",
        )

        val defs = FileInputStream(xdfCopy).use { XdfParser.parseToList(it).second }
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
            // Hand-derived MED9 KRKATE (Rule T3): (1.2929 * 0.496) / (100 * 1.6667e-5 * 14.7 * 1150 * 0.745) = 0.0305501 ms/%
            assertEquals(0.0305501, krkteRes["calculated_krkte"]!!.jsonPrimitive.double, 1e-5, "MED9 1150cc KRKATE formula mismatch")
            assertTrue(krkteRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "MED9 KRKATE write failed: $krkteRes")
            val krkateOnDisk = FileInputStream(draftFile).use { BinParser.parseToList(it, defs) }
                .first { it.first.tableName.contains("KRKATE") }.second.zAxis[0][0]
            assertEquals(0.0305501, krkateOnDisk, 2e-4, "MED9 KRKATE disk readback must match hand-derived 0.0305501 before restoring stock")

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
        // Verify writing KFLDIMX at 0x1CF544 did NOT overwrite KFMIRL at 0x1CCF80!
        assertTrue(irlDisk.zAxis.flatMap { it.asList() }.max() > 190.0, "KFMIRL at 0x1CCF80 must remain intact (>190% load) after KFLDIMX write at 0x1CF544")
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `Desktop UI torque page normalizes transposed MED9 KFMIRL for display and denormalizes back to RPM-on-X on disk`(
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
            val ttVm = scope.get<ui.screens.torquetiming.TorqueTimingViewModel> { org.koin.core.parameter.parametersOf(ctx) }
            val vm = assertNotNull(ttVm.kfmiop)
            val state = vm.uiState.value

            val uiOut = assertNotNull(state.kfmirl.output, "the torque page must work KFMIRL out on MED9")
            // In UI display convention: X = 12 Torque % cols (< 100%), Y = 16 RPM rows (up to ~6500 RPM)
            assertEquals(12, uiOut.xAxis.size, "UI KFMIRL X-axis must be normalized to 12 Torque % cols")
            assertEquals(16, uiOut.yAxis.size, "UI KFMIRL Y-axis must be normalized to 16 RPM rows")
            assertEquals(16, state.kfmirl.rpmAxis[0].size, "UI rpm axis must hold 16 RPM breakpoints for KFMIOP sync")

            // 2328 mbar is about 215 % load, (2328 - 300) x 0.106: one write puts KFMIOP and its inverse on disk.
            ttVm.updateDesiredMaxMapPressure("2600")
            ttVm.updateDesiredMaxBoostPressure("2328")
            assertTrue(vm.uiState.value.canWrite, "the torque page must write rescaled MED9 maps: ${vm.uiState.value.writeRefusal}")
            assertEquals(listOf("KFMIOP", "KFMIRL"), vm.uiState.value.writtenMaps)

            ttVm.requestWrite()
            val outcome = ttVm.confirmWrite()
            assertEquals(domain.port.BinWriteOutcome.Success, outcome, "MED9 KFMIOP and KFMIRL write failed: $outcome")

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

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `MED9 transposed KFLDRL, KFLDIMX, KFMIRL, and PID maps round-trip through LdrpidViewModel, mxt_optimize, and OptimizerViewModel`(
        @TempDir tmp: File
    ) {
        assertTrue(MED9_BIN.isFile, "BIN not found: ${MED9_BIN.path}")
        assertTrue(MED9_XDF.isFile, "XDF not found: ${MED9_XDF.path}")
        assertTrue(MED9_LDRPID_LOG.isFile, "LDRPID log not found: ${MED9_LDRPID_LOG.path}")
        assertTrue(MED9_WOT_LOG.isFile, "WOT log not found: ${MED9_WOT_LOG.path}")

        val xdfCopy = MED9_XDF.copyTo(File(tmp, "1K0907115S_opt.xdf"), overwrite = true)
        val defs = FileInputStream(xdfCopy).use { XdfParser.parseToList(it).second }
        val med9 = EcuModules.forPlatform(EcuPlatform.MED9)

        // 1. Verify Med9MapCatalog.normalizeOptimizerMaps transposes RPM-on-X KFLDIMX and PID gain maps AND writeDenormalizes back!
        val baseTables = FileInputStream(MED9_BIN).use { BinParser.parseToList(it, defs) }
        val drlPair = med9.mapCatalog.resolveCanonicalMap("KFLDRL", baseTables, false)!!
        val imxPair = med9.mapCatalog.resolveCanonicalMap("KFLDIMX", baseTables, false)!!
        val irlPair = med9.mapCatalog.resolveCanonicalMap("KFMIRL", baseTables, false)!!
        val iopPair = med9.mapCatalog.resolveCanonicalMap("KFMIOP", baseTables, false)!!
        val rpmOnXPidDef = defs.first { it.xAxis != null && it.yAxis != null }.copy(
            tableName = "KFLDRQ2_MED9",
            zAxis = imxPair.first.zAxis.copy(rowCount = 4, columnCount = 16)
        )
        val rpmOnXPidMap = domain.math.map.Map3d(
            imxPair.second.xAxis.copyOf(), // 16 RPM cols on X
            arrayOf(100.0, 200.0, 400.0, 700.0), // 4 lde rows on Y
            Array(4) { r -> Array(16) { c -> (r + 1) * 1.0 + c * 0.1 } }
        )
        val norm = med9.mapCatalog.normalizeOptimizerMaps(
            mapList = baseTables,
            kfldimxPair = imxPair,
            kfurlPair = null,
            kfldrq0Pair = rpmOnXPidDef to rpmOnXPidMap,
            kfldrq1Pair = null,
            kfldrq2Pair = null,
            hack5120 = false
        )
        assertEquals(8, norm.kfldimxForAnalysis!!.xAxis.size, "Analysis KFLDIMX must transpose 8 pressure pts onto X")
        assertEquals(16, norm.kfldimxForAnalysis!!.yAxis.size, "Analysis KFLDIMX must transpose 16 RPM pts onto Y")
        val backImx = norm.kfldimxWriteDenormalize(norm.kfldimxForAnalysis!!)
        assertEquals(16, backImx.xAxis.size, "Denormalized KFLDIMX must restore 16 RPM cols on X")
        assertEquals(8, backImx.yAxis.size, "Denormalized KFLDIMX must restore 8 pressure rows on Y")
        assertEquals(4, norm.kfldrq0.forAnalysis!!.xAxis.size, "Analysis PID map must transpose 4 lde pts onto X")
        assertEquals(16, norm.kfldrq0.forAnalysis!!.yAxis.size, "Analysis PID map must transpose 16 RPM pts onto Y")
        val backPid = norm.kfldrq0.writeDenormalize(norm.kfldrq0.forAnalysis!!)
        assertEquals(16, backPid.xAxis.size, "Denormalized PID map must restore 16 RPM cols on X (not identity!)")
        assertEquals(4, backPid.yAxis.size, "Denormalized PID map must restore 4 lde rows on Y")

        // 2. Headless mxt_optimize on MED9 (both default KFLDIMX mode + FEED_FORWARD KFLDRL mode + torque-limited KFMIRL writeback!)
        val optStoreDir = File(tmp, "med9_opt_store")
        val optStore = ProjectStore(optStoreDir)
        val cust = optStore.addCustomer("MED9 Opt Customer")
        val optStock = MED9_BIN.copyTo(File(tmp, "med9_opt_stock.bin"), overwrite = true)
        val optCar = optStore.createCar(
            customerId = cust.id,
            name = "MED9 Optimizer Car",
            family = EcuPlatform.MED9,
            stockBin = optStock,
            definitions = CarDefinitions(xdf = xdfCopy.absolutePath),
            profileName = "VW Golf V GTI 2.0 TFSI — MED9.1",
            partNumber = "1K0907115S",
        )
        // Build a WOT log using bundled MED9 profile headers (nmot_w, wdkba, rlsol_w, rl, rl_w, pssol_w, pvdks_w, pus_w, ldtvm)
        val highTargetWotLog = File(tmp, "med9_high_wot.csv").apply {
            writeText(
                buildString {
                    appendLine("TIME,nmot_w,wdkba,rlsol_w,rl,rl_w,pssol_w,pvdks_w,pus_w,ldtvm")
                    appendLine("s,RPM,%,%,%,%,mbar,mbar,mbar,%")
                    for (i in 0 until 40) {
                        val rpm = 2500.0 + i * 100.0
                        appendLine("${"%.2f".format(java.util.Locale.ROOT, i * 0.1)},$rpm,99.5,195.0,175.0,175.0,2350.0,2100.0,1000.0,82.0")
                    }
                }
            )
        }
        val optDraft: File
        MxTAgentEngine(optStoreDir).use { engine ->
            assertTrue(engine.callTool("mxt_project", buildJsonObject { put("action", "open_car"); put("car_id", optCar.id) })["ok"]!!.jsonPrimitive.boolean)
            optDraft = File(engine.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })["draft_bin"]!!.jsonPrimitive.content)
            assertTrue(engine.callTool("mxt_logs", buildJsonObject { put("action", "load"); putJsonArray("paths") { add(highTargetWotLog.absolutePath) } })["ok"]!!.jsonPrimitive.boolean)

            val imxOpt = engine.callTool("mxt_optimize", buildJsonObject {
                put("ldrxn_target", 210.0)
                put("apply_to_draft", true)
            })
            assertTrue(imxOpt["ok"]!!.jsonPrimitive.boolean, "MED9 mxt_optimize (BOSCH_LINEARIZED_PID) failed: $imxOpt")
            assertEquals(true, imxOpt["write_result"]?.jsonObject?.get("ok")?.jsonPrimitive?.boolean, "MED9 mxt_optimize write failed: $imxOpt")

            val ffOpt = engine.callTool("mxt_optimize", buildJsonObject {
                put("ldrxn_target", 210.0)
                put("boost_control_mode", "KFLDRL")
                put("apply_to_draft", true)
            })
            assertTrue(ffOpt["ok"]!!.jsonPrimitive.boolean, "MED9 mxt_optimize (KFLDRL feed-forward) failed: $ffOpt")
            assertEquals(true, ffOpt["write_result"]?.jsonObject?.get("ok")?.jsonPrimitive?.boolean, "MED9 mxt_optimize KFLDRL write failed: $ffOpt")
        }
        val optDisk = FileInputStream(optDraft).use { BinParser.parseToList(it, defs) }.associateBy { it.first.tableName }
        assertEquals(16, optDisk["Boost I-Regulator Limit (KFLDIMX)"]!!.second.xAxis.size)
        assertEquals(8, optDisk["Boost I-Regulator Limit (KFLDIMX)"]!!.second.yAxis.size)
        assertEquals(16, optDisk["Boost Linearization (KFLDRL)"]!!.second.xAxis.size)
        assertEquals(10, optDisk["Boost Linearization (KFLDRL)"]!!.second.yAxis.size)
        assertEquals(16, optDisk["Specified Load (KFMIRL)"]!!.second.xAxis.size)
        assertEquals(12, optDisk["Specified Load (KFMIRL)"]!!.second.yAxis.size)

        // 3. Desktop UI LdrpidViewModel + OptimizerViewModel on MED9 transposed maps (10x16 KFLDRL, 8x16 KFLDIMX, 12x16 KFMIRL)!
        val dispatcher = kotlinx.coroutines.test.UnconfinedTestDispatcher()
        val uiBin = MED9_BIN.copyTo(File(tmp, "med9_ui_ldr_opt.bin"), overwrite = true)
        val uiTables = FileInputStream(uiBin).use { BinParser.parseToList(it, defs) }
        val cal = di.FakeCalibrationRepository(
            domain.port.CalibrationState(tables = uiTables, tableDefinitions = defs, binFile = uiBin, mapSource = uiBin)
        ).apply {
            assignSlot(domain.port.CalibrationMapSlot.KFMIOP, iopPair)
            assignSlot(domain.port.CalibrationMapSlot.KFMIRL, irlPair)
            assignSlot(domain.port.CalibrationMapSlot.KFLDRL, drlPair)
            assignSlot(domain.port.CalibrationMapSlot.KFLDIMX, imxPair)
        }
        val uiDraft = data.project.draft.Draft("med9-ldr-opt", 1, 0, uiBin, java.time.Instant.EPOCH)
        val realGateway = data.adapter.FileBinWriteGateway(
            writeTargetFlow = kotlinx.coroutines.flow.MutableStateFlow(data.project.draft.WriteTarget.ToDraft(uiDraft)),
            knownDefinitionsProvider = { defs }
        )
        val med9SweepLdrLog = File(tmp, "med9_ldr_sweep.csv").apply {
            writeText(
                buildString {
                    appendLine("TIME,nmot_w,wdkba,pvdks_w,pus_w,ldtvm,plsol_w,gangi")
                    appendLine("s,RPM,%,mbar,mbar,%,mbar,-")
                    var t = 0.0
                    for ((duty, boostBase) in listOf(35.0 to 1550.0, 80.0 to 2250.0)) {
                        for (rpm in listOf(2500.0, 3000.0, 3500.0, 4000.0, 4500.0, 5000.0)) {
                            repeat(4) {
                                appendLine("${"%.2f".format(java.util.Locale.ROOT, t)},$rpm,99.5,${boostBase + (rpm - 2500.0) * 0.05},1000.0,$duty,2250.0,3")
                                t += 0.1
                            }
                        }
                    }
                }
            )
        }
        val med9Headers = data.contract.LogHeaderConfig.fromMaps(
            me7Overrides = EcuCalibrationSnapshot.defaultProfileFor(EcuPlatform.MED9)!!.logHeaders
        )
        val fakeLogRepo = di.FakeLogSessionRepository().apply {
            nextLdrpidLogs = med9.logs.parseLdrpidLogs(
                files = listOf(med9SweepLdrLog),
                label = med9SweepLdrLog.name,
                headers = med9Headers
            )
            nextOptimizerLogs = med9.logs.parseOptimizerLogs(
                files = listOf(highTargetWotLog),
                label = highTargetWotLog.name,
                minThrottleAngle = 80.0,
                headers = med9Headers
            )
        }
        val fakeWorkspace = di.FakeProjectWorkspaceRepository(
            domain.port.ProjectWorkspaceState(openCarId = "med9-ui", openCarFamily = EcuPlatform.MED9, binFile = uiBin)
        )
        val koinApp = di.MxTKoin.createApplication(
            listOf(
                di.fakeMxTModule(
                    dispatchers = di.TestDispatcherProvider(dispatcher),
                    calibration = cal,
                    binWriter = di.FakeBinWriteGateway(data.project.draft.WriteTarget.ToDraft(uiDraft)),
                    sharedAxes = di.FakeSharedAxisWorkspace(),
                    workspace = fakeWorkspace,
                    logsFactory = { fakeLogRepo }
                ),
                org.koin.dsl.module {
                    single<domain.port.BinWriteGateway> { realGateway }
                    scope<di.CarScopeOwner> { scoped<domain.port.BinWriteGateway> { realGateway } }
                }
            )
        )
        try {
            val ctx = data.project.CarContext.forPlatform(EcuPlatform.MED9)
            val (scope, _) = di.MxTKoin.openCarScope(koinApp.koin, ctx, "med9-ldr-opt-ui")
            val ldrVm = scope.get<ui.screens.ldrpid.LdrpidViewModel> { org.koin.core.parameter.parametersOf(ctx) }
            ldrVm.onToolLogsChanged("rev0:ldr", listOf(MED9_LDRPID_LOG), MED9_LDRPID_LOG.name, hasLogs = true)

            val ldrState = ldrVm.uiState.value
            assertTrue(ldrState.canWriteKfldrlBase, "LdrpidViewModel must enable Write KFLDRL on MED9 10x16 transposed KFLDRL (shapeMatches=${ldrState.kfldrlShapeMatches})")
            assertTrue(ldrState.canWriteKfldimxBase, "LdrpidViewModel must enable Write KFLDIMX on MED9 8x16 transposed KFLDIMX (shapeMatches=${ldrState.kfldimxShapeMatches})")

            // Edit the top-duty column on a measured RPM row (preserving monotonicity!) to exercise recomputeFromNonLinearLocked on transposed MED9 maps!
            val measuredRow = ldrState.nonLinearSampleCounts!!.indexOfFirst { row -> row.count { it > 0 } >= 2 }.let { if (it >= 0) it else 4 }
            val editedNl = domain.math.map.Map3d(ldrState.nonLinearMap!!).apply {
                val lastCol = zAxis[measuredRow].lastIndex
                zAxis[measuredRow][lastCol] = zAxis[measuredRow][lastCol] + 15.0
            }
            ldrVm.recomputeFromNonLinear(editedNl)
            val afterEdit = ldrVm.uiState.value
            assertEquals(10, afterEdit.kfldrlMap!!.xAxis.size, "Canonical UI KFLDRL must keep 10 duty cols after cell edit (not 16 RPM cols!)")
            assertEquals(8, afterEdit.kfldimxMap!!.xAxis.size, "Canonical UI KFLDIMX must keep 8 pressure cols after cell edit (not 16 RPM cols!)")
            assertTrue(afterEdit.kfldrlMap!!.zAxis.all { row -> row.all { it in 0.0..100.0 } }, "Edited KFLDRL Z must remain 0..100% duty, never 500..3500 RPM!")

            ldrVm.requestWriteKfldrl()
            assertEquals(domain.port.BinWriteOutcome.Success, ldrVm.confirmWrite(), "LdrpidViewModel MED9 KFLDRL write failed: nothingToWrite=${ldrVm.uiState.value.nothingToWrite}, outcome=${ldrVm.uiState.value.writeKfldrlOutcome}")
            ldrVm.requestWriteKfldimx()
            assertEquals(domain.port.BinWriteOutcome.Success, ldrVm.confirmWrite(), "LdrpidViewModel MED9 KFLDIMX write failed")

            // Also run OptimizerViewModel on MED9 and write selected changes (KFMIRL + KFLDIMX)!
            val optVm = scope.get<ui.screens.optimizer.OptimizerViewModel> { org.koin.core.parameter.parametersOf(ctx) }
            optVm.onLdrxnTargetChanged("210.0")
            optVm.onToolLogsChanged(ui.screens.optimizer.OptimizerToolLogsInput("rev0:wot", listOf(highTargetWotLog), highTargetWotLog.name))
            val optRes = assertNotNull(optVm.uiState.value.result, "OptimizerViewModel must produce analysis result on MED9: ${optVm.uiState.value.logProblem}")
            val imxDelta = assertNotNull(optRes.suggestedMaps.kfldimx, "Expected KFLDIMX suggestion on MED9")
            assertEquals(8, imxDelta.suggested.zAxis.size, "Denormalized OptimizerViewModel KFLDIMX must have 8 rows (native MED9 storage)")
            assertEquals(16, imxDelta.suggested.zAxis[0].size, "Denormalized OptimizerViewModel KFLDIMX must have 16 cols (native MED9 storage)")
            assertEquals(8, imxDelta.sampleCounts.size, "Denormalized OptimizerViewModel KFLDIMX sampleCounts must have 8 rows")
            val changes = domain.model.optimizer.SignalChain.changes(optRes)
            val writeStatus = optVm.writeSelectedChanges(changes, optRes.kfldimxAxis)
            assertTrue(writeStatus.startsWith("OK:"), "OptimizerViewModel.writeSelectedChanges on MED9 failed: $writeStatus")

            // Bug 4: the Optimizer's KFLDRL keeps the native MED9 10x16 shape (10 duty rows by 16 RPM columns).
            val drlDelta = assertNotNull(optRes.suggestedMaps.kfldrl, "Expected KFLDRL suggestion on MED9")
            assertEquals(10, drlDelta.suggested.zAxis.size, "Optimizer KFLDRL on MED9 must keep 10 duty rows (native storage), not 16 RPM rows")
            assertEquals(16, drlDelta.suggested.zAxis[0].size, "Optimizer KFLDRL on MED9 must keep 16 RPM cols (native storage), not 10 duty cols")

            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `transposed RPM-on-X PID denormalization in LdrpidViewModel, square NxN sampleCounts in OptimizerViewModel, and Setup KFLDRL slot override in AgentOptimizerRunner`(
        @TempDir tmp: File
    ) {
        val dispatcher = kotlinx.coroutines.test.UnconfinedTestDispatcher()
        assertTrue(MED9_BIN.isFile, "BIN not found: ${MED9_BIN.path}")
        assertTrue(MED9_XDF.isFile, "XDF not found: ${MED9_XDF.path}")

        // 1. LdrpidViewModel with non-square 4x16 RPM-on-X KFLDRQ0/KFLDRQ2 + oscillating WOT log -> pidOptimization must denormalize back to 4x16!
        val uiBin = MED9_BIN.copyTo(File(tmp, "med9_pid_denorm.bin"), overwrite = true)
        val defs = FileInputStream(MED9_XDF).use { XdfParser.parseToList(it).second }
        val tables = FileInputStream(uiBin).use { BinParser.parseToList(it, defs) }
        val med9 = EcuModules.forPlatform(EcuPlatform.MED9)
        val drlPair = med9.mapCatalog.resolveCanonicalMap("KFLDRL", tables, false)!!
        val imxPair = med9.mapCatalog.resolveCanonicalMap("KFLDIMX", tables, false)!!
        val q0Def = imxPair.first.copy(
            tableName = "KFLDRQ0_MED9",
            yAxis = imxPair.first.yAxis?.copy(indexCount = 4),
            zAxis = imxPair.first.zAxis.copy(rowCount = 4, columnCount = 16, address = 0x1CF544)
        )
        val q0Map = domain.math.map.Map3d(
            imxPair.second.xAxis.copyOf(), // 16 RPM cols on X
            arrayOf(100.0, 200.0, 400.0, 700.0), // 4 lde rows on Y
            Array(4) { Array(16) { 95.0 } } // aggressively high P gain so oscillating pull triggers reduction
        )
        val oscLog = File(tmp, "med9_osc.csv").apply {
            writeText(
                buildString {
                    appendLine("TIME,nmot_w,wdkba,pvdks_w,pus_w,ldtvm,plsol_w,gangi")
                    appendLine("s,RPM,%,mbar,mbar,%,mbar,-")
                    for (i in 0 until 30) {
                        val rpm = 3000.0 + i * 80.0
                        val osc = if (i % 2 == 0) 2450.0 else 1950.0
                        val duty = if (i % 2 == 0) 35.0 else 85.0
                        appendLine("${"%.2f".format(java.util.Locale.ROOT, i * 0.1)},$rpm,99.5,$osc,1000.0,$duty,2200.0,3")
                    }
                }
            )
        }
        val med9Headers = data.contract.LogHeaderConfig.fromMaps(
            me7Overrides = EcuCalibrationSnapshot.defaultProfileFor(EcuPlatform.MED9)!!.logHeaders
        )
        val fakeLogs = di.FakeLogSessionRepository().apply {
            nextLdrpidLogs = med9.logs.parseLdrpidLogs(files = listOf(oscLog), label = oscLog.name, headers = med9Headers)
        }
        val cal = di.FakeCalibrationRepository(
            domain.port.CalibrationState(tables = tables + (q0Def to q0Map), tableDefinitions = defs + q0Def, binFile = uiBin, mapSource = uiBin)
        ).apply {
            assignSlot(domain.port.CalibrationMapSlot.KFLDRL, drlPair)
            assignSlot(domain.port.CalibrationMapSlot.KFLDIMX, imxPair)
            assignSlot(domain.port.CalibrationMapSlot.KFLDRQ0, q0Def to q0Map)
        }
        val uiDraft = data.project.draft.Draft("med9-pid-ui", 1, 0, uiBin, java.time.Instant.EPOCH)
        val fakeWriter = di.FakeBinWriteGateway(data.project.draft.WriteTarget.ToDraft(uiDraft))

        // Also prepare square 8x8 RPM-on-X KFLDIMX for OptimizerViewModel sampleCounts test!
        val sqImxDef = imxPair.first.copy(
            tableName = "KFLDIMX_SQ8",
            xAxis = imxPair.first.xAxis?.copy(indexCount = 8),
            yAxis = imxPair.first.yAxis?.copy(indexCount = 8),
            zAxis = imxPair.first.zAxis.copy(rowCount = 8, columnCount = 8)
        )
        val sqImxMap = domain.math.map.Map3d(
            arrayOf(2000.0, 2500.0, 3000.0, 3500.0, 4000.0, 4500.0, 5000.0, 5500.0), // X = 8 RPM cols (3000 RPM is col 2)
            arrayOf(200.0, 350.0, 500.0, 650.0, 800.0, 950.0, 1100.0, 1250.0),       // Y = 8 rel-pressure rows (1250 mbar is row 7)
            Array(8) { Array(8) { 40.0 } }
        )
        val singlePointWotLog = File(tmp, "med9_sq8_wot.csv").apply {
            writeText(
                buildString {
                    appendLine("TIME,nmot_w,wdkba,rlsol_w,rl,rl_w,pssol_w,pvdks_w,pus_w,ldtvm")
                    appendLine("s,RPM,%,%,%,%,mbar,mbar,mbar,%")
                    // All samples at RPM = 3000 (col 2 on native X) and actual/requested rel boost = 1250 mbar (row 7 on native Y)!
                    for (i in 0 until 20) {
                        appendLine("${"%.2f".format(java.util.Locale.ROOT, i * 0.1)},3000.0,99.5,190.0,175.0,175.0,2260.0,2250.0,1000.0,78.0")
                    }
                }
            )
        }
        fakeLogs.nextOptimizerLogs = med9.logs.parseOptimizerLogs(
            files = listOf(singlePointWotLog),
            label = singlePointWotLog.name,
            minThrottleAngle = 80.0,
            headers = med9Headers
        )

        val koinApp = di.MxTKoin.createApplication(
            listOf(
                di.fakeMxTModule(
                    dispatchers = di.TestDispatcherProvider(dispatcher),
                    calibration = cal,
                    binWriter = fakeWriter,
                    sharedAxes = di.FakeSharedAxisWorkspace(),
                    workspace = di.FakeProjectWorkspaceRepository(
                        domain.port.ProjectWorkspaceState(openCarId = "med9-pid", openCarFamily = EcuPlatform.MED9, binFile = uiBin)
                    ),
                    logsFactory = { fakeLogs }
                )
            )
        )
        try {
            val ctx = data.project.CarContext.forPlatform(EcuPlatform.MED9)
            val (scope, _) = di.MxTKoin.openCarScope(koinApp.koin, ctx, "med9-pid-scope")
            val ldrVm = scope.get<ui.screens.ldrpid.LdrpidViewModel> { org.koin.core.parameter.parametersOf(ctx) }
            ldrVm.onToolLogsChanged("rev0:osc", listOf(oscLog), oscLog.name, hasLogs = true)

            val pidOpt = assertNotNull(ldrVm.uiState.value.pidOptimization, "Expected pidOptimization on oscillating MED9 log")
            val sugQ0 = assertNotNull(pidOpt.suggestedKfldrq0, "Expected suggestedKfldrq0 on oscillating MED9 log")
            assertEquals(4, sugQ0.zAxis.size, "LdrpidViewModel suggestedKfldrq0 must be reverse-transposed to 4 lde rows (native 4x16), not 16 RPM rows")
            assertEquals(16, sugQ0.zAxis[0].size, "LdrpidViewModel suggestedKfldrq0 must be reverse-transposed to 16 RPM cols (native 4x16), not 4 lde cols")
            assertEquals(16, sugQ0.xAxis.size, "LdrpidViewModel suggestedKfldrq0 xAxis must hold 16 RPM breakpoints")
            assertEquals(4, sugQ0.yAxis.size, "LdrpidViewModel suggestedKfldrq0 yAxis must hold 4 lde breakpoints")
            val q0Delta = assertNotNull(pidOpt.kfldrq0Delta, "Expected kfldrq0Delta")
            assertEquals(4, q0Delta.sampleCounts.size, "kfldrq0Delta.sampleCounts must have 4 rows")
            assertEquals(16, q0Delta.sampleCounts[0].size, "kfldrq0Delta.sampleCounts must have 16 cols")

            // Switch KFLDIMX slot to square 8x8 RPM-on-X and run OptimizerViewModel -> sampleCounts[7][2] > 0, sampleCounts[2][7] == 0!
            cal.updateState { it.copy(tables = it.tables + (sqImxDef to sqImxMap), tableDefinitions = it.tableDefinitions + sqImxDef) }
            cal.assignSlot(domain.port.CalibrationMapSlot.KFLDIMX, sqImxDef to sqImxMap)
            val optVm = scope.get<ui.screens.optimizer.OptimizerViewModel> { org.koin.core.parameter.parametersOf(ctx) }
            optVm.onKfldimxFromSteadyDutyChanged(true)
            // These logs have no gear column, so the Optimizer's own rows are what the proposal reads.
            fakeLogs.nextLdrpidLogs = ecu.api.EcuLogAdapter.ParsedLdrpidLogs(fakeLogs.nextOptimizerLogs.me7FormatValues)
            optVm.onToolLogsChanged(ui.screens.optimizer.OptimizerToolLogsInput("rev0:sq8", listOf(singlePointWotLog), singlePointWotLog.name))
            val sqDelta = assertNotNull(optVm.uiState.value.result?.suggestedMaps?.kfldimx, "Expected square 8x8 KFLDIMX delta")
            assertTrue(sqDelta.sampleCounts[7][2] > 0, "Square 8x8 transposed KFLDIMX sampleCounts[row=7 (1250 mbar)][col=2 (3000 RPM)] must be > 0, got ${sqDelta.sampleCounts[7][2]} (untransposed [2][7]=${sqDelta.sampleCounts[2][7]})")
            assertEquals(0, sqDelta.sampleCounts[2][7], "Square 8x8 transposed KFLDIMX sampleCounts[2][7] must be 0 after transposition")

            scope.close()
        } finally {
            koinApp.close()
        }

        // 2. AgentOptimizerRunner with custom Setup KFLDRL slot ("Custom FeedForward Table") where findMap("KFLDRL") == null!
        val customBuf = java.nio.ByteBuffer.allocate(512).order(java.nio.ByteOrder.BIG_ENDIAN)
        listOf(0, 5000, 10000, 19000).forEachIndexed { i, v -> customBuf.putShort(0x40 + i * 2, v.toShort()) } // X duty: 0, 25, 50, 95% (0.005*X)
        listOf(8000, 12000, 16000).forEachIndexed { i, v -> customBuf.putShort(0x60 + i * 2, v.toShort()) }   // Y RPM: 2000, 3000, 4000 (0.25*X)
        for (r in 0 until 3) listOf(0, 5000, 10000, 16000).forEachIndexed { c, v -> customBuf.putShort(0x80 + (r * 4 + c) * 2, v.toShort()) } // Custom FeedForward Table
        listOf(5000, 10000, 15000, 25000).forEachIndexed { i, v -> customBuf.putShort(0x100 + i * 2, v.toShort()) } // KFLDIMX X pressure: 200, 400, 600, 1000 mbar (0.04*X)
        for (r in 0 until 3) listOf(6000, 10000, 14000, 17000).forEachIndexed { c, v -> customBuf.putShort(0x120 + (r * 4 + c) * 2, v.toShort()) } // KFLDIMX Z
        val customBin = File(tmp, "custom_slot.bin").apply { writeBytes(customBuf.array()) }
        val customXdf = File(tmp, "custom_slot.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFHEADER>
                    <deftitle>CustomSlot</deftitle>
                    <DEFAULTS datasizeinbits="16" sigdigits="2" outputtype="1" signed="0" lsbfirst="0" float="0" />
                  </XDFHEADER>
                  <XDFTABLE uniqueid="0x1" flags="0x0">
                    <title>Custom FeedForward Table</title>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="0x40" mmedelementsizebits="16" mmedcolcount="4"/><indexcount>4</indexcount><units>%</units><MATH equation="0.005 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedaddress="0x60" mmedelementsizebits="16" mmedcolcount="3"/><indexcount>3</indexcount><units>RPM</units><MATH equation="0.25 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x80" mmedelementsizebits="16" mmedrowcount="3" mmedcolcount="4"/><units>%</units><MATH equation="0.005 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x2" flags="0x0">
                    <title>KFLDIMX</title>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="16" mmedcolcount="4"/><indexcount>4</indexcount><units>mbar</units><MATH equation="0.04 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedaddress="0x60" mmedelementsizebits="16" mmedcolcount="3"/><indexcount>3</indexcount><units>RPM</units><MATH equation="0.25 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x120" mmedelementsizebits="16" mmedrowcount="3" mmedcolcount="4"/><units>%</units><MATH equation="0.005 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }
        val customLog = File(tmp, "custom_ff_wot.csv").apply {
            writeText(
                buildString {
                    appendLine("TIME,nmot,wdkba,rlsol_w,rl_w,pssol_w,pvdks_w,pus_w,ldtvm")
                    appendLine("s,RPM,%,%,%,mbar,mbar,mbar,%")
                    for (i in 0 until 20) {
                        appendLine("${"%.2f".format(java.util.Locale.ROOT, i * 0.1)},3000.0,99.5,180.0,150.0,2000.0,1750.0,1000.0,75.0")
                    }
                }
            )
        }
        val slotStoreDir = File(tmp, "custom_slot_store")
        val slotStore = ProjectStore(slotStoreDir)
        val slotCust = slotStore.addCustomer("Custom Slot Customer")
        val slotCar = slotStore.createCar(
            customerId = slotCust.id,
            name = "Custom KFLDRL Slot Car",
            family = EcuPlatform.ME7,
            stockBin = customBin,
            definitions = CarDefinitions(xdf = customXdf.absolutePath),
            profileName = null,
            partNumber = null,
            setup = data.project.CarSetup(
                maps = mapOf(
                    domain.port.CalibrationMapSlot.KFLDRL.storageKey to data.project.MapAssignment("Custom FeedForward Table", "", "%")
                )
            )
        )
        MxTAgentEngine(slotStoreDir).use { engine ->
            assertTrue(engine.callTool("mxt_project", buildJsonObject { put("action", "open_car"); put("car_id", slotCar.id) })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(engine.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })["ok"]!!.jsonPrimitive.boolean)
            assertEquals(null, engine.findMap("KFLDRL"), "Precondition: findMap('KFLDRL') must be null so Setup slot assignment is tested")
            assertTrue(engine.callTool("mxt_logs", buildJsonObject { put("action", "load"); putJsonArray("paths") { add(customLog.absolutePath) } })["ok"]!!.jsonPrimitive.boolean)

            val ffRes = engine.callTool("mxt_optimize", buildJsonObject {
                put("boost_control_mode", "KFLDRL")
                put("apply_to_draft", true)
            })
            assertTrue(ffRes["ok"]!!.jsonPrimitive.boolean, "mxt_optimize with Setup KFLDRL slot failed: $ffRes")
            assertNotNull(engine.pendingProposals["KFLDRL"], "Setup-assigned 'Custom FeedForward Table' must register pendingProposals['KFLDRL']")
            assertEquals("Custom FeedForward Table", engine.pendingProposals["KFLDRL"]!!.first.tableName)
            assertEquals(true, ffRes["write_result"]?.jsonObject?.get("ok")?.jsonPrimitive?.boolean, "Setup-assigned KFLDRL must be written to draft: $ffRes")
        }
    }
}
