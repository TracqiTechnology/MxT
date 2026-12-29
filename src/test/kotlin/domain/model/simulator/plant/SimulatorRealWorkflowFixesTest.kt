package domain.model.simulator.plant

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.MapAssignment
import domain.math.map.Map3d
import domain.model.optimizer.OptimizerCalculator
import domain.model.simulator.Me7Simulator
import domain.model.simulator.PidSimulator
import domain.port.CalibrationMapSlot
import ecu.registry.EcuModules
import ecu.shared.BoschPidLaws
import org.junit.jupiter.api.Test
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Red-before-green regression tests for ME7 and MED17 closed-loop engine simulator,
 * DS1 map-switch resolution, log loading, PID control laws, MDNORM torque consistency,
 * and agent/optimizer/UI wiring fixes.
 */
class SimulatorRealWorkflowFixesTest {

    private fun scalarDef(name: String, desc: String, addr: Int, unit: String = "ms/%"): TableDefinition =
        TableDefinition(
            tableName = name,
            tableDescription = desc,
            xAxis = null,
            yAxis = null,
            zAxis = AxisDefinition(
                id = "z", type = 0, address = addr, indexCount = 1, sizeBits = 16,
                rowCount = 1, columnCount = 1, unit = unit, equation = "X", varId = "X", axisValues = emptyList()
            )
        )

    private fun map2dDef(name: String, desc: String, addr: Int, rows: Int = 3, cols: Int = 3, unit: String = "Grad KW"): TableDefinition =
        TableDefinition(
            tableName = name,
            tableDescription = desc,
            xAxis = AxisDefinition(
                id = "x", type = 0, address = addr + 0x100, indexCount = cols, sizeBits = 16,
                rowCount = 1, columnCount = cols, unit = "%", equation = "X", varId = "X", axisValues = emptyList()
            ),
            yAxis = AxisDefinition(
                id = "y", type = 0, address = addr + 0x200, indexCount = rows, sizeBits = 16,
                rowCount = rows, columnCount = 1, unit = "1/min", equation = "X", varId = "X", axisValues = emptyList()
            ),
            zAxis = AxisDefinition(
                id = "z", type = 0, address = addr, indexCount = rows * cols, sizeBits = 16,
                rowCount = rows, columnCount = cols, unit = unit, equation = "X", varId = "X", axisValues = emptyList()
            )
        )

    private fun scalarMap(v: Double): Map3d = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(v)))

    private fun constMap2d(x: DoubleArray, y: DoubleArray, v: Double): Map3d =
        Map3d(x.toTypedArray(), y.toTypedArray(), Array(y.size) { Array(x.size) { v } })

    // ── Slice 1: MED17 DS1 Map-Switch Resolution (KRKATEPFI, KRKATE, DNWA KFZW, PFI_SPLIT_WARM) ──

    @Test
    fun `MED17 DS1 snapshot resolves active Gasoline and Ethanol KRKATEPFI, KRKATE, DNWA KFZW, and PFI_SPLIT_WARM`() {
        val loads = doubleArrayOf(50.0, 150.0, 250.0)
        val rpms = doubleArrayOf(2000.0, 4500.0, 6500.0)
        // Put Ethanol 0 BEFORE Gasoline 0 (matching real 404E/404H XDF ordering) and native unswitched stock values
        val mapList: List<Pair<TableDefinition, Map3d>> = listOf(
            scalarDef("Conv rel fuel mass rk into effective inj time te Ethanol 0", "KRKATE Ethanol 0 ms/%", 0x1000) to scalarMap(0.04900),
            scalarDef("Conv rel fuel mass rk into effective inj time te Ethanol 2", "KRKATE Ethanol 2 ms/%", 0x1004) to scalarMap(0.05100),
            scalarDef("Conv rel fuel mass rk into effective inj time te Gasoline 0", "KRKATE Gasoline 0 ms/%", 0x1008) to scalarMap(0.03200),
            scalarDef("Conv rel fuel mass rk into effective inj time te", "KRKATE ms/%", 0x100C) to scalarMap(0.03216),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol 0", "KRKATEPFI Ethanol 0 ms/%", 0x1010) to scalarMap(0.06270),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol 2", "KRKATEPFI Ethanol 2 ms/%", 0x1014) to scalarMap(0.06450),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Gasoline 0", "KRKATEPFI Gasoline 0 ms/%", 0x1018) to scalarMap(0.04100),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI", "KRKATEPFI ms/%", 0x101C) to scalarMap(0.23840),
            // DNWA 404H/404L main ignition tables use "GDI+-PFI" / "IgCtl_agGDIPFIOut_GM_0_"
            map2dDef("Ignition GDI+-PFI ex cam control/std valve lift (MAIN)", "IgCtl_agGDIPFIOut_GM[0] rlzwgru_w(%) vs nmot_w(1/min) = Grad KW", 0x2000) to constMap2d(loads, rpms, 8.0),
            map2dDef("Ignition GDI+-PFI ex cam control/std valve lift (MAIN) Gasoline 0", "IgCtl_agGDIPFIOut_GM_0_ Gasoline 0 rlzwgru_w(%) vs nmot_w(1/min) = Grad KW", 0x2400) to constMap2d(loads, rpms, 10.5),
            map2dDef("Ignition GDI+-PFI ex cam control/std valve lift (MAIN) Ethanol 2", "IgCtl_agGDIPFIOut_GM_0_ Ethanol 2 rlzwgru_w(%) vs nmot_w(1/min) = Grad KW", 0x2800) to constMap2d(loads, rpms, 17.5),
            // DNWA 404H/404L switched PFI share warm tables
            map2dDef("PFI share normal op HOM warm", "InjSys_facPrtnPfiGdiHomNrmWrm_GM rl(%) vs nmot(1/min) = --", 0x3000, unit = "--") to constMap2d(loads, rpms, 0.25),
            map2dDef("PFI share normal op HOM warm Gasoline 0", "InjSys_facPrtnPfiGdiHomNrmWrm_GM Gasoline 0 rl(%) vs nmot(1/min) = --", 0x3400, unit = "--") to constMap2d(loads, rpms, 0.40),
            map2dDef("PFI share normal op HOM warm Ethanol 2", "InjSys_facPrtnPfiGdiHomNrmWrm_GM Ethanol 2 rl(%) vs nmot(1/min) = --", 0x3800, unit = "--") to constMap2d(loads, rpms, 0.72),
            // DS1 switched RKW tables: HO0 (variantLabel="") sorts BEFORE HO1, so HO1 preference must select 1.04 / 1.12
            map2dDef("Rel fuel mass fac inj type corr HO0 Gasoline 0", "InjSys_RelMCorHom0_MAP Gasoline 0 rl_w(%) vs nmot_w(1/min) = --", 0x4000, unit = "--") to constMap2d(loads, rpms, 0.91),
            map2dDef("Rel fuel mass fac inj type corr HO1 Gasoline 0", "InjSys_RelMCorHom1_MAP Gasoline 0 rl_w(%) vs nmot_w(1/min) = --", 0x4400, unit = "--") to constMap2d(loads, rpms, 1.04),
            map2dDef("Rel fuel mass fac inj type corr HO2 Gasoline 0", "InjSys_RelMCorHom2_MAP Gasoline 0 rl_w(%) vs nmot_w(1/min) = --", 0x4800, unit = "--") to constMap2d(loads, rpms, 0.88),
            map2dDef("Rel fuel mass fac inj type corr HO0 Ethanol 2", "InjSys_RelMCorHom0_MAP Ethanol 2 rl_w(%) vs nmot_w(1/min) = --", 0x4C00, unit = "--") to constMap2d(loads, rpms, 0.93),
            map2dDef("Rel fuel mass fac inj type corr HO1 Ethanol 2", "InjSys_RelMCorHom1_MAP Ethanol 2 rl_w(%) vs nmot_w(1/min) = --", 0x5000, unit = "--") to constMap2d(loads, rpms, 1.12)
        )

        val gas0 = EcuCalibrationSnapshot.fromMapList(
            mapList = mapList,
            platform = EcuPlatform.MED17,
            label = "DNWA-G0",
            ds1MapSwitchLabel = "Gasoline 0"
        )
        val eth2 = EcuCalibrationSnapshot.fromMapList(
            mapList = mapList,
            platform = EcuPlatform.MED17,
            label = "DNWA-E2",
            ds1MapSwitchLabel = "Ethanol 2"
        )
        val me7Snap = EcuCalibrationSnapshot.fromMapList(
            mapList = emptyList(),
            platform = EcuPlatform.ME7,
            label = "ME7-NoSwitch",
            ds1MapSwitchLabel = "Gasoline 0"
        )

        assertEquals("Gasoline 0", gas0.ds1MapSwitchLabel, "MED17 fromMapList must retain ds1MapSwitchLabel")
        assertEquals("Ethanol 2", eth2.ds1MapSwitchLabel, "MED17 fromMapList must retain Ethanol 2 ds1MapSwitchLabel")
        assertEquals(null, me7Snap.ds1MapSwitchLabel, "ME7 (non-map-switching) must leave ds1MapSwitchLabel null")

        assertEquals(0.04100, gas0.krktePfi!!, 1e-5, "Gasoline 0 must resolve switched KRKATEPFI Gasoline 0 (0.04100), not native stock (0.23840)")
        assertEquals(0.03200, gas0.krkteGdi!!, 1e-5, "Gasoline 0 must resolve switched KRKATE Gasoline 0 (0.03200)")
        assertEquals(0.03200, gas0.krkte!!, 1e-5, "Gasoline 0 krkte must not accidentally resolve Ethanol 0 (0.04900)")
        assertEquals(10.5, gas0.kfzwAt(4500.0, 150.0)!!, 1e-3, "DNWA Gasoline 0 must resolve GDI+-PFI MAIN Gasoline 0 KFZW")
        assertEquals(0.40, gas0.pfiShareAt(4500.0, 150.0)!!, 1e-3, "Gasoline 0 must resolve switched PFI_SPLIT_WARM Gasoline 0")
        assertEquals(1.04, gas0.rkwAt(4500.0, 150.0)!!, 1e-3, "Gasoline 0 RKW must prefer HO1 (1.04) over unlabelled (0.91) and HO2 (0.88)")

        assertEquals(0.06450, eth2.krktePfi!!, 1e-5, "Ethanol 2 must resolve switched KRKATEPFI Ethanol 2 (0.06450)")
        assertEquals(0.05100, eth2.krkteGdi!!, 1e-5, "Ethanol 2 must resolve switched KRKATE Ethanol 2 (0.05100)")
        assertEquals(17.5, eth2.kfzwAt(4500.0, 150.0)!!, 1e-3, "DNWA Ethanol 2 must resolve GDI+-PFI MAIN Ethanol 2 KFZW")
        assertEquals(0.72, eth2.pfiShareAt(4500.0, 150.0)!!, 1e-3, "Ethanol 2 must resolve switched PFI_SPLIT_WARM Ethanol 2")
        assertEquals(1.12, eth2.rkwAt(4500.0, 150.0)!!, 1e-3, "Ethanol 2 RKW must prefer HO1 (1.12) over unlabelled (0.93)")

        val diffNames = gas0.diffAgainst(eth2).map { it.mapName }.toSet()
        assertTrue("KRKTE_PFI" in diffNames, "G0->E2 diff must include KRKTE_PFI, got $diffNames")
        assertTrue("KRKTE_GDI" in diffNames, "G0->E2 diff must include KRKTE_GDI, got $diffNames")
        assertTrue("KFZW" in diffNames, "DNWA G0->E2 diff must include KFZW, got $diffNames")
        assertTrue("PFI_SPLIT_WARM" in diffNames, "G0->E2 diff must include PFI_SPLIT_WARM, got $diffNames")
        assertTrue("RKW" in diffNames, "G0->E2 diff must include RKW, got $diffNames")

        // When Setup explicitly points KRKTE_PFI at native KRKATEPFI:
        // 1) Active DS1 switch slots ALWAYS win on single-BIN inspection — even if ALL switch slots
        //    were tuned uniformly (e.g. straight pump-gas 980cc = 0.04100 across G0 & E0 while native stays 0.23840).
        val selectedNativePfi = mapOf(
            CalibrationMapSlot.KRKTE_PFI.storageKey to MapAssignment(
                title = "Conv rel fuel mass rk to effective inj time te or intake man inj PFI",
                description = "KRKATEPFI ms/%",
                unit = "ms/%"
            )
        )
        val divergedWithSetup = EcuCalibrationSnapshot.fromMapList(
            mapList = mapList, platform = EcuPlatform.MED17, label = "OTS-With-Setup",
            ds1MapSwitchLabel = "Gasoline 0", selectedMaps = selectedNativePfi
        )
        assertEquals(0.04100, divergedWithSetup.krktePfi!!, 1e-5, "Active DS1 Gasoline 0 must win over native Setup slot")

        val stockWithSetup = EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(
                scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol 0", "KRKATEPFI Ethanol 0 ms/%", 0x1010) to scalarMap(0.23840),
                scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Gasoline 0", "KRKATEPFI Gasoline 0 ms/%", 0x1018) to scalarMap(0.23840),
                scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI", "KRKATEPFI ms/%", 0x101C) to scalarMap(0.23840)
            ),
            platform = EcuPlatform.MED17, label = "Stock-With-Setup",
            ds1MapSwitchLabel = "Gasoline 0", selectedMaps = selectedNativePfi
        )
        val uniformDs1Tuned = EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(
                scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol 0", "KRKATEPFI Ethanol 0 ms/%", 0x1010) to scalarMap(0.04100),
                scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Gasoline 0", "KRKATEPFI Gasoline 0 ms/%", 0x1018) to scalarMap(0.04100),
                scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI", "KRKATEPFI ms/%", 0x101C) to scalarMap(0.23840)
            ),
            platform = EcuPlatform.MED17, label = "Uniform-DS1-Tuned",
            ds1MapSwitchLabel = "Gasoline 0", selectedMaps = selectedNativePfi
        )
        assertEquals(0.04100, uniformDs1Tuned.krktePfi!!, 1e-5, "Uniformly tuned DS1 switch slots must resolve 0.04100 even when native stays stock")
        assertEquals(null, stockWithSetup.krkteGdi, "KRKATEPFI-only mapList must not match KRKATE_GDI fallback")
        assertEquals(null, uniformDs1Tuned.krkteGdi, "KRKATEPFI-only mapList must not match KRKATE_GDI fallback")
        assertEquals(
            setOf("KRKTE", "KRKTE_PFI"),
            stockWithSetup.diffAgainst(uniformDs1Tuned).map { it.mapName }.toSet(),
            "Diff against stock must detect uniform DS1 KRKATEPFI switch-bank tune without leaking KRKTE_GDI"
        )

        // 2) When comparing stock vs a build that ONLY edited Setup-assigned native KRKATEPFI & KRKATE (leaving DS1 G0 untouched),
        //    reconcilePairForComparison updates BOTH diffAgainst AND ClosedLoopEngineSimulator.compareBins fueling on Gasoline 0,
        //    while Ethanol 0 leaves slotKrktePfi/slotKrkteGdi null and emits ZERO diff.
        val selectedNativeFuel = mapOf(
            CalibrationMapSlot.KRKTE_PFI.storageKey to MapAssignment(
                title = "Conv rel fuel mass rk to effective inj time te or intake man inj PFI",
                description = "KRKATEPFI ms/%",
                unit = "ms/%"
            ),
            CalibrationMapSlot.KRKTE_GDI.storageKey to MapAssignment(
                title = "Conv rel fuel mass rk into effective inj time te",
                description = "KRKATE ms/%",
                unit = "ms/%"
            )
        )
        val stockBothMaps = listOf(
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol 0", "KRKATEPFI Ethanol 0 ms/%", 0x1010) to scalarMap(0.23840),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Gasoline 0", "KRKATEPFI Gasoline 0 ms/%", 0x1018) to scalarMap(0.23840),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI", "KRKATEPFI ms/%", 0x101C) to scalarMap(0.23840),
            scalarDef("Conv rel fuel mass rk into effective inj time te Ethanol 0", "KRKATE Ethanol 0 ms/%", 0x1000) to scalarMap(0.03216),
            scalarDef("Conv rel fuel mass rk into effective inj time te Gasoline 0", "KRKATE Gasoline 0 ms/%", 0x1008) to scalarMap(0.03216),
            scalarDef("Conv rel fuel mass rk into effective inj time te", "KRKATE ms/%", 0x100C) to scalarMap(0.03216)
        )
        val nativeBothEditedMaps = listOf(
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol 0", "KRKATEPFI Ethanol 0 ms/%", 0x1010) to scalarMap(0.23840),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Gasoline 0", "KRKATEPFI Gasoline 0 ms/%", 0x1018) to scalarMap(0.23840),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI", "KRKATEPFI ms/%", 0x101C) to scalarMap(0.03650),
            scalarDef("Conv rel fuel mass rk into effective inj time te Ethanol 0", "KRKATE Ethanol 0 ms/%", 0x1000) to scalarMap(0.03216),
            scalarDef("Conv rel fuel mass rk into effective inj time te Gasoline 0", "KRKATE Gasoline 0 ms/%", 0x1008) to scalarMap(0.03216),
            scalarDef("Conv rel fuel mass rk into effective inj time te", "KRKATE ms/%", 0x100C) to scalarMap(0.02090)
        )
        val stockBothG0 = EcuCalibrationSnapshot.fromMapList(
            mapList = stockBothMaps, platform = EcuPlatform.MED17, label = "StockBoth-G0",
            ds1MapSwitchLabel = "Gasoline 0", selectedMaps = selectedNativeFuel
        )
        val nativeEditedG0 = EcuCalibrationSnapshot.fromMapList(
            mapList = nativeBothEditedMaps, platform = EcuPlatform.MED17, label = "NativeEdited-G0",
            ds1MapSwitchLabel = "Gasoline 0", selectedMaps = selectedNativeFuel
        )
        val nativeDiffNames = stockBothG0.diffAgainst(nativeEditedG0).map { it.mapName }.toSet()
        assertTrue("KRKTE_PFI" in nativeDiffNames, "Gasoline 0 comparison must reconcile Setup-selected native KRKTE_PFI edit")
        assertTrue("KRKTE_GDI" in nativeDiffNames, "Gasoline 0 comparison must reconcile Setup-selected native KRKTE_GDI edit")
        val synthPlant = EnginePlantCalibrator.calibrate(emptyList(), stockBothG0)
        val nativeCmp = ClosedLoopEngineSimulator.compareBins(synthPlant, stockBothG0, nativeEditedG0)
        assertTrue(
            nativeCmp.candidateResult.metrics.meanStftPct > nativeCmp.baseResult.metrics.meanStftPct + 10.0,
            "compareBins must pass reconciled native KRKTE_PFI/GDI edits to simulatePull (lean shift >+10%): base=${nativeCmp.baseResult.metrics.meanStftPct} cand=${nativeCmp.candidateResult.metrics.meanStftPct}"
        )

        // 2b) Non-default Ethanol 0 must NOT populate slotKrktePfi/Gdi and must emit ZERO diff on native-only edits
        val stockBothE0 = EcuCalibrationSnapshot.fromMapList(
            mapList = stockBothMaps, platform = EcuPlatform.MED17, label = "StockBoth-E0",
            ds1MapSwitchLabel = "Ethanol 0", selectedMaps = selectedNativeFuel
        )
        val nativeEditedE0 = EcuCalibrationSnapshot.fromMapList(
            mapList = nativeBothEditedMaps, platform = EcuPlatform.MED17, label = "NativeEdited-E0",
            ds1MapSwitchLabel = "Ethanol 0", selectedMaps = selectedNativeFuel
        )
        assertEquals(null, nativeEditedE0.slotKrktePfi, "Non-default Ethanol 0 must leave slotKrktePfi null")
        assertEquals(null, nativeEditedE0.slotKrkteGdi, "Non-default Ethanol 0 must leave slotKrkteGdi null")
        assertTrue(stockBothE0.diffAgainst(nativeEditedE0).isEmpty(), "Native-only edits must not leak into Ethanol 0 comparisons")

        // 2c) When BOTH DS1 G0 AND native Setup slot change, active DS1 G0 MUST win (no overwrite by native!)
        //     Verify BOTH a diverged candidate AND a uniformly-tuned DS1 candidate (where slotKrktePfi/Gdi
        //     are non-null on both sides, pinning down the abs(b.krkte - c.krkte) < 1e-6 guards!).
        val bothChangedMaps = listOf(
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol 0", "KRKATEPFI Ethanol 0 ms/%", 0x1010) to scalarMap(0.06270),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Gasoline 0", "KRKATEPFI Gasoline 0 ms/%", 0x1018) to scalarMap(0.05000),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI", "KRKATEPFI ms/%", 0x101C) to scalarMap(0.18000)
        )
        val bothChangedG0 = EcuCalibrationSnapshot.fromMapList(
            mapList = bothChangedMaps, platform = EcuPlatform.MED17, label = "BothChanged-G0",
            ds1MapSwitchLabel = "Gasoline 0", selectedMaps = selectedNativePfi
        )
        val (_, effBothCand) = stockWithSetup.reconcilePairForComparison(bothChangedG0)
        assertEquals(0.05000, effBothCand.krktePfi!!, 1e-5, "Active DS1 Gasoline 0 change (0.050) must win over native Setup slot (0.180)")

        val uniformBothChangedMaps = listOf(
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol 0", "KRKATEPFI Ethanol 0 ms/%", 0x1010) to scalarMap(0.05000),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Gasoline 0", "KRKATEPFI Gasoline 0 ms/%", 0x1018) to scalarMap(0.05000),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI", "KRKATEPFI ms/%", 0x101C) to scalarMap(0.18000),
            scalarDef("Conv rel fuel mass rk into effective inj time te Ethanol 0", "KRKATE Ethanol 0 ms/%", 0x1000) to scalarMap(0.02500),
            scalarDef("Conv rel fuel mass rk into effective inj time te Gasoline 0", "KRKATE Gasoline 0 ms/%", 0x1008) to scalarMap(0.02500),
            scalarDef("Conv rel fuel mass rk into effective inj time te", "KRKATE ms/%", 0x100C) to scalarMap(0.01900)
        )
        val uniformBothChangedG0 = EcuCalibrationSnapshot.fromMapList(
            mapList = uniformBothChangedMaps, platform = EcuPlatform.MED17, label = "UniformBothChanged-G0",
            ds1MapSwitchLabel = "Gasoline 0", selectedMaps = selectedNativeFuel
        )
        assertNotNull(uniformBothChangedG0.slotKrktePfi, "Precondition: uniform DS1 candidate retains slotKrktePfi")
        assertNotNull(uniformBothChangedG0.slotKrkteGdi, "Precondition: uniform DS1 candidate retains slotKrkteGdi")
        val (_, effUniformCand) = stockBothG0.reconcilePairForComparison(uniformBothChangedG0)
        assertEquals(0.05000, effUniformCand.krktePfi!!, 1e-5, "Uniform DS1 PFI change (0.050) must not be overwritten by native Setup slot (0.180)")
        assertEquals(0.02500, effUniformCand.krkteGdi!!, 1e-5, "Uniform DS1 GDI change (0.025) must not be overwritten by native Setup slot (0.019)")

        // 2d) Cross-slot safety & DS1 OTS native-sync safety:
        //   - Setup pointing to Ethanol 0 must NOT populate native slotKrktePfi/Gdi even on a UNIFORM stock bank
        //   - Editing unused native on an already-diverged DS1 OTS base (G0=0.041, native=0.2384 -> 0.041) must NOT fabricate a phantom diff!
        val selectedEth0Pfi = mapOf(
            CalibrationMapSlot.KRKTE_PFI.storageKey to MapAssignment(
                title = "Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol 0",
                description = "KRKATEPFI Ethanol 0 ms/%",
                unit = "ms/%"
            ),
            CalibrationMapSlot.KRKTE_GDI.storageKey to MapAssignment(
                title = "Conv rel fuel mass rk into effective inj time te Ethanol 0",
                description = "KRKATE Ethanol 0 ms/%",
                unit = "ms/%"
            )
        )
        val uniformSwitchedSetup = EcuCalibrationSnapshot.fromMapList(
            mapList = stockBothMaps, platform = EcuPlatform.MED17, label = "Uniform-SwitchedSetup",
            ds1MapSwitchLabel = "Gasoline 0", selectedMaps = selectedEth0Pfi
        )
        assertEquals(null, uniformSwitchedSetup.slotKrktePfi, "Switched Setup slot (Ethanol 0) must not populate slotKrktePfi even on a uniform DS1 bank")
        assertEquals(null, uniformSwitchedSetup.slotKrkteGdi, "Switched Setup slot (Ethanol 0) must not populate slotKrkteGdi even on a uniform DS1 bank")
        val otsBaseMaps = listOf(
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol 0", "KRKATEPFI Ethanol 0 ms/%", 0x1010) to scalarMap(0.06270),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Gasoline 0", "KRKATEPFI Gasoline 0 ms/%", 0x1018) to scalarMap(0.04100),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI", "KRKATEPFI ms/%", 0x101C) to scalarMap(0.23840),
            scalarDef("Conv rel fuel mass rk into effective inj time te Ethanol 0", "KRKATE Ethanol 0 ms/%", 0x1000) to scalarMap(0.04900),
            scalarDef("Conv rel fuel mass rk into effective inj time te Gasoline 0", "KRKATE Gasoline 0 ms/%", 0x1008) to scalarMap(0.03200),
            scalarDef("Conv rel fuel mass rk into effective inj time te", "KRKATE ms/%", 0x100C) to scalarMap(0.03216)
        )
        val otsEth0Edited = listOf(
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol 0", "KRKATEPFI Ethanol 0 ms/%", 0x1010) to scalarMap(0.07840),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Gasoline 0", "KRKATEPFI Gasoline 0 ms/%", 0x1018) to scalarMap(0.04100),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI", "KRKATEPFI ms/%", 0x101C) to scalarMap(0.23840),
            scalarDef("Conv rel fuel mass rk into effective inj time te Ethanol 0", "KRKATE Ethanol 0 ms/%", 0x1000) to scalarMap(0.04900),
            scalarDef("Conv rel fuel mass rk into effective inj time te Gasoline 0", "KRKATE Gasoline 0 ms/%", 0x1008) to scalarMap(0.03200),
            scalarDef("Conv rel fuel mass rk into effective inj time te", "KRKATE ms/%", 0x100C) to scalarMap(0.03216)
        )
        val otsNativeSynced = listOf(
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol 0", "KRKATEPFI Ethanol 0 ms/%", 0x1010) to scalarMap(0.06270),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Gasoline 0", "KRKATEPFI Gasoline 0 ms/%", 0x1018) to scalarMap(0.04100),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI", "KRKATEPFI ms/%", 0x101C) to scalarMap(0.04100),
            scalarDef("Conv rel fuel mass rk into effective inj time te Ethanol 0", "KRKATE Ethanol 0 ms/%", 0x1000) to scalarMap(0.04900),
            scalarDef("Conv rel fuel mass rk into effective inj time te Gasoline 0", "KRKATE Gasoline 0 ms/%", 0x1008) to scalarMap(0.03200),
            scalarDef("Conv rel fuel mass rk into effective inj time te", "KRKATE ms/%", 0x100C) to scalarMap(0.03200)
        )
        val otsCrossBase = EcuCalibrationSnapshot.fromMapList(otsBaseMaps, EcuPlatform.MED17, "OTS-CrossBase", ds1MapSwitchLabel = "Gasoline 0", selectedMaps = selectedEth0Pfi)
        val otsCrossCand = EcuCalibrationSnapshot.fromMapList(otsEth0Edited, EcuPlatform.MED17, "OTS-CrossCand", ds1MapSwitchLabel = "Gasoline 0", selectedMaps = selectedEth0Pfi)
        assertEquals(null, otsCrossBase.slotKrktePfi, "Switched Setup slot (Ethanol 0) must not populate native slotKrktePfi")
        assertTrue(otsCrossBase.diffAgainst(otsCrossCand).isEmpty(), "Editing Ethanol 0 must not contaminate Gasoline 0 comparison")

        val otsNativeBase = EcuCalibrationSnapshot.fromMapList(otsBaseMaps, EcuPlatform.MED17, "OTS-NatBase", ds1MapSwitchLabel = "Gasoline 0", selectedMaps = selectedNativeFuel)
        val otsNativeCand = EcuCalibrationSnapshot.fromMapList(otsNativeSynced, EcuPlatform.MED17, "OTS-NatCand", ds1MapSwitchLabel = "Gasoline 0", selectedMaps = selectedNativeFuel)
        assertEquals(null, otsNativeBase.slotKrktePfi, "Diverged DS1 OTS switch bank must leave slotKrktePfi null")
        assertEquals(null, otsNativeBase.slotKrkteGdi, "Diverged DS1 OTS switch bank must leave slotKrkteGdi null")
        assertTrue(otsNativeBase.diffAgainst(otsNativeCand).isEmpty(), "Syncing unused native scalars on a diverged DS1 OTS base must not fabricate a phantom Gasoline 0 diff")

        // 2e) Chained multi-revision native edits from stock (R1 -> R2, where R1 already edited native
        //     KRKATEPFI & KRKATE while all DS1 switch slots remained untouched uniform stock clones):
        //     reconcilePairForComparison must detect both R1 -> R2 KRKTE_PFI and KRKTE_GDI deltas accurately!
        val r1NativeEditedMaps = listOf(
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol 0", "KRKATEPFI Ethanol 0 ms/%", 0x1010) to scalarMap(0.23840),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Gasoline 0", "KRKATEPFI Gasoline 0 ms/%", 0x1018) to scalarMap(0.23840),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI", "KRKATEPFI ms/%", 0x101C) to scalarMap(0.05080),
            scalarDef("Conv rel fuel mass rk into effective inj time te Ethanol 0", "KRKATE Ethanol 0 ms/%", 0x1000) to scalarMap(0.03216),
            scalarDef("Conv rel fuel mass rk into effective inj time te Gasoline 0", "KRKATE Gasoline 0 ms/%", 0x1008) to scalarMap(0.03216),
            scalarDef("Conv rel fuel mass rk into effective inj time te", "KRKATE ms/%", 0x100C) to scalarMap(0.02650)
        )
        val r1G0 = EcuCalibrationSnapshot.fromMapList(
            mapList = r1NativeEditedMaps, platform = EcuPlatform.MED17, label = "R1-NativeEdited",
            ds1MapSwitchLabel = "Gasoline 0", selectedMaps = selectedNativeFuel
        )
        val r1ToR2Diff = r1G0.diffAgainst(nativeEditedG0)
        val r1ToR2Pfi = r1ToR2Diff.firstOrNull { it.mapName == "KRKTE_PFI" }
        val r1ToR2Gdi = r1ToR2Diff.firstOrNull { it.mapName == "KRKTE_GDI" }
        assertNotNull(r1ToR2Pfi, "Chained R1 -> R2 native edit with untouched uniform DS1 bank must detect KRKTE_PFI change, got ${r1ToR2Diff.map { it.mapName }}")
        assertNotNull(r1ToR2Gdi, "Chained R1 -> R2 native edit with untouched uniform DS1 bank must detect KRKTE_GDI change, got ${r1ToR2Diff.map { it.mapName }}")
        assertEquals(0.03650 - 0.05080, r1ToR2Pfi.maxSignedDelta, 1e-5, "R1 -> R2 KRKTE_PFI delta must be R2 - R1 (-0.01430 ms/%)")
        assertEquals(0.02090 - 0.02650, r1ToR2Gdi.maxSignedDelta, 1e-5, "R1 -> R2 KRKTE_GDI delta must be R2 - R1 (-0.00560 ms/%)")
        // Verify compareBins reconciles BOTH base (effBase) and candidate (effCand):
        // Going R2 (0.0365/0.0209) -> R1 (0.0508/0.0265) INCREASES KRKTE (richer -> NEGATIVE STFT),
        // whereas using unreconciled raw base (DS1 stock 0.2384/0.03216) vs R1 would falsely appear LEAN (+25% STFT)!
        val r2ToR1Cmp = ClosedLoopEngineSimulator.compareBins(synthPlant, nativeEditedG0, r1G0)
        assertTrue(
            r2ToR1Cmp.candidateResult.metrics.meanStftPct < -5.0,
            "compareBins must use reconciled effBase (R2) so R2->R1 larger KRKTE yields rich NEGATIVE STFT, got ${r2ToR1Cmp.candidateResult.metrics.meanStftPct}%"
        )
    }

    @Test
    @RequiresPrivateTestData
    fun `real MED17 404E Stock vs 980cc OTS and 404H DNWA G0 vs E2 reflect real KRKATEPFI and KFZW changes`() {
        val defs404E = FileInputStream(PrivateTestData.file("example/med17/404E/404E_normal.xdf")).use { XdfParser.parseToList(it).second }
        val stock404E = EcuCalibrationSnapshot.fromBin(
            PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin"),
            defs404E, EcuPlatform.MED17, "404E-Stock", ds1MapSwitchLabel = "Gasoline 0"
        )
        val st2x980G0 = EcuCalibrationSnapshot.fromBin(
            PrivateTestData.file("example/med17/404E/ots/ots-stage-2x-980cc.bin"),
            defs404E, EcuPlatform.MED17, "404E-St2x980-G0", ds1MapSwitchLabel = "Gasoline 0"
        )
        val st2x980E2 = EcuCalibrationSnapshot.fromBin(
            PrivateTestData.file("example/med17/404E/ots/ots-stage-2x-980cc.bin"),
            defs404E, EcuPlatform.MED17, "404E-St2x980-E2", ds1MapSwitchLabel = "Ethanol 2"
        )

        assertNotNull(stock404E.krktePfi)
        assertNotNull(st2x980G0.krktePfi)
        assertNotNull(st2x980E2.krktePfi)
        // Stock 404E PFI is ~0.2384 ms/%; 980cc OTS Gasoline 0 is ~0.0410 ms/%, Ethanol 2 is ~0.0627 ms/%
        assertTrue(stock404E.krktePfi!! > 0.20, "Stock 404E KRKATEPFI should be > 0.20 ms/%, got ${stock404E.krktePfi}")
        assertTrue(st2x980G0.krktePfi!! < 0.05, "980cc OTS G0 KRKATEPFI should be < 0.05 ms/%, got ${st2x980G0.krktePfi}")
        assertTrue(st2x980E2.krktePfi!! > st2x980G0.krktePfi!! * 1.4, "980cc OTS E2 KRKATEPFI should be >1.4x G0, got G0=${st2x980G0.krktePfi} E2=${st2x980E2.krktePfi}")
        assertTrue(st2x980G0.krkteGdi!! < 0.04, "980cc OTS G0 KRKATE GDI should be < 0.04 ms/%, got ${st2x980G0.krkteGdi}")
        assertTrue(st2x980E2.krkteGdi!! > 0.045, "980cc OTS E2 KRKATE GDI should be > 0.045 ms/%, got ${st2x980E2.krkteGdi}")

        // Simulating Stock -> 980cc OTS without physical injector swap must predict large lean shift (STFT/lambda)!
        val modSamples = PlantLogLoader.loadFiles(
            listOf(PrivateTestData.file("example/med17/logs/stock-moderate/2023-05-19_21.31.12_log.csv")),
            EcuPlatform.MED17
        )
        val plant = EnginePlantCalibrator.calibrate(modSamples, stock404E)
        val cmp = ClosedLoopEngineSimulator.compareBins(plant, stock404E, st2x980G0)
        assertTrue(
            cmp.candidateResult.metrics.meanStftPct > cmp.baseResult.metrics.meanStftPct + 10.0,
            "Flashing 980cc KRKATEPFI onto stock-injector plant must shift STFT strongly lean (>+10%): base=${cmp.baseResult.metrics.meanStftPct}, cand=${cmp.candidateResult.metrics.meanStftPct}"
        )

        // DNWA 404H: G0 vs E2 must switch KFZW AND KRKATEPFI/KRKATE
        val defs404H = FileInputStream(PrivateTestData.file("example/med17/404H/404H_normal.xdf")).use { XdfParser.parseToList(it).second }
        val dnwaG0 = EcuCalibrationSnapshot.fromBin(
            PrivateTestData.file("example/med17/404H/ots/ots-stage-2x-980cc.bin"),
            defs404H, EcuPlatform.MED17, "404H-St2x-G0", ds1MapSwitchLabel = "Gasoline 0"
        )
        val dnwaE2 = EcuCalibrationSnapshot.fromBin(
            PrivateTestData.file("example/med17/404H/ots/ots-stage-2x-980cc.bin"),
            defs404H, EcuPlatform.MED17, "404H-St2x-E2", ds1MapSwitchLabel = "Ethanol 2"
        )
        val dnwaDiffs = dnwaG0.diffAgainst(dnwaE2).map { it.mapName }.toSet()
        assertTrue("KFZW" in dnwaDiffs, "DNWA 404H G0->E2 must detect KFZW switch change, got $dnwaDiffs")
        assertTrue("KRKTE_PFI" in dnwaDiffs, "DNWA 404H G0->E2 must detect KRKTE_PFI switch change, got $dnwaDiffs")
        assertTrue("KRKTE_GDI" in dnwaDiffs, "DNWA 404H G0->E2 must detect KRKTE_GDI switch change, got $dnwaDiffs")
        assertTrue(
            abs((dnwaE2.kfzwAt(5000.0, 220.0) ?: 0.0) - (dnwaG0.kfzwAt(5000.0, 220.0) ?: 0.0)) > 1.0,
            "DNWA 404H E2 timing at 5000 RPM / 220% load must differ meaningfully from G0"
        )
    }

    // ── Slice 2: PlantLogLoader DS1 ms timestamps, ethanolpercent, and MED17 MXT_LOGGER_CSV ──

    @Test
    fun `PlantLogLoader parses ms-timestamped DS1 CSV with ethanolpercent and MED17 MXT_LOGGER_CSV`() {
        val dir = Files.createTempDirectory("mxt-plant-log-fixes").toFile()
        try {
            // 1) Synthetic ms-timestamped DS1 CSV (10ms steps: 3453, 3463, ... matching real DS1 firmware output)
            val ds1MsFile = File(dir, "ds1_ms_pull.csv")
            val sb = StringBuilder()
            sb.appendLine("DS1 firmware:1651-test,WUAZZZTEST0000001,VAG MED17_1_62,Modified,Last flash:test.bin")
            sb.appendLine("Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%DK),Load rel(rl_w) (%),Load tgt(rlsol_w) (%),Pres pre throt(pvdg1_w) (hPa),Pres tgt before throt(pvds_w) (hPa),Baro(pu_w) (hPa),LDR duty cycle(ldtvm_w) (%),Conv fac pres:load(fupsrls_w) (%/hPa),Pres tgt inert(pbrints_w) (hPa),Gear(gangi) (),Ethanol cont(ethanolpercent) (%)")
            for (i in 0 until 80) {
                val timeMs = 3450 + i * 20
                val rpm = 2600.0 + i * 55.0
                val pAbs = 1400.0 + i * 22.0
                val rl = (pAbs - 200.0) * 0.115
                sb.appendLine("$timeMs,$rpm,100.0,$rl,$rl,$pAbs,$pAbs,1005.0,65.0,0.115,200.0,3,83.0")
            }
            ds1MsFile.writeText(sb.toString())

            val samples = PlantLogLoader.loadFiles(listOf(ds1MsFile), EcuPlatform.MED17)
            assertEquals(80, samples.size, "Expected all 80 DS1 rows parsed")
            assertTrue(
                samples.last().timeSec - samples.first().timeSec in 1.4..1.7,
                "ms-timestamped DS1 CSV must scale to ~1.58s, got ${samples.last().timeSec - samples.first().timeSec}s"
            )
            assertTrue(
                samples.all { it.ethanolPct.isFinite() && abs(it.ethanolPct - 83.0) < 0.5 },
                "DS1 ethanolpercent column must populate EngineLogSample.ethanolPct (~83%), got ${samples.first().ethanolPct}"
            )
            val pulls = PlantLogLoader.segmentWotPulls(samples)
            assertEquals(1, pulls.size, "ms-timestamped DS1 pull must segment as 1 continuous WOT pull, got ${pulls.size}")
            assertTrue(pulls.first().durationSec in 1.4..1.7, "Segmented pull duration must be ~1.58s, got ${pulls.first().durationSec}s")

            // 2) MED17 MXT_LOGGER_CSV export must preserve MED17-native signals (pvdg1_w, fupsrls_w, pbrints_w, ethanolpercent, and bare knock columns wkrv_1/wkrmav)
            val mxtMed17File = File(dir, "mxt_med17_export.csv")
            mxtMed17File.writeText(
                buildString {
                    appendLine("; MxT Logger Export")
                    appendLine("; Log started at: 2026-03-22 18:13:11")
                    appendLine("TimeStamp,nmot_w,wdkba,rl_w,rlsol_w,pvdg1_w,pvds_w,pu_w,ldtvm_w,fupsrls_w,pbrints_w,ethanolpercent,gangi,wkrv_1,wkrmav")
                    appendLine("sec,1/min,%DK,%,%,hPa,hPa,hPa,%,%/hPa,hPa,%,-,deg,deg")
                    for (i in 0 until 20) {
                        val t = String.format(java.util.Locale.ROOT, "%.3f", i * 0.05)
                        appendLine("$t,${3000 + i * 150},100.0,220.0,225.0,2550.0,2600.0,1010.0,70.0,0.112,240.0,78.5,3,-6.0,-4.5")
                    }
                }
            )
            val mxtSamples = PlantLogLoader.loadFiles(listOf(mxtMed17File), EcuPlatform.MED17)
            assertEquals(20, mxtSamples.size, "Expected 20 MED17 MXT_LOGGER_CSV samples")
            assertEquals(2550.0, mxtSamples.first().actualMapMbar, 1.0, "MED17 MXT_LOGGER_CSV must read pvdg1_w into actualMapMbar")
            assertEquals(0.112, mxtSamples.first().fupsrls, 1e-4, "MED17 MXT_LOGGER_CSV must read fupsrls_w")
            assertEquals(240.0, mxtSamples.first().pbrintsMbar, 1.0, "MED17 MXT_LOGGER_CSV must read pbrints_w")
            assertEquals(78.5, mxtSamples.first().ethanolPct, 0.5, "MED17 MXT_LOGGER_CSV must read ethanolpercent")
            assertEquals(6.0, mxtSamples.first().maxKnockRetardDeg, 0.1, "MED17 MXT_LOGGER_CSV bare wkrv_1 knock column must be parsed")

            // 2b) Each bare MED17 knock header family (wkrmav, dwkrz*, wkrdya*, igctl_agknkcor*) independently drives maxKnockRetardDeg
            for ((colName, rawVal, expectedDeg) in listOf(
                Triple("wkrmav", -4.5, 4.5),
                Triple("dwkrz_1", -3.75, 3.75),
                Triple("wkrdya_2", -5.25, 5.25),
                Triple("igctl_agknkcor_0", -7.0, 7.0)
            )) {
                val knockFile = File(dir, "mxt_med17_knock_$colName.csv")
                knockFile.writeText(
                    buildString {
                        appendLine("; MxT Logger Export")
                        appendLine("TimeStamp,nmot_w,wdkba,rl_w,rlsol_w,pvdg1_w,pvds_w,pu_w,ldtvm_w,$colName")
                        appendLine("sec,1/min,%DK,%,%,hPa,hPa,hPa,%,deg")
                        for (i in 0 until 6) {
                            appendLine("${String.format(java.util.Locale.ROOT, "%.3f", i * 0.05)},${3500 + i * 200},100.0,210.0,215.0,2400.0,2450.0,1010.0,68.0,$rawVal")
                        }
                    }
                )
                val kSamples = PlantLogLoader.loadFiles(listOf(knockFile), EcuPlatform.MED17)
                assertEquals(expectedDeg, kSamples.first().maxKnockRetardDeg, 0.1, "Bare MED17 knock header '$colName' must populate maxKnockRetardDeg")
            }

            // 3) Slow 0.5 Hz integer-seconds CSV (0, 2, 4, ...) must NOT be misclassified as milliseconds
            val slowSecFile = File(dir, "ds1_slow_sec.csv")
            slowSecFile.writeText(
                buildString {
                    appendLine("DS1 firmware:1651-test,WUAZZZTEST0000001,VAG MED17_1_62,Modified,Last flash:test.bin")
                    appendLine("Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%DK),Load rel(rl_w) (%),Load tgt(rlsol_w) (%),Pres pre throt(pvdg1_w) (hPa),Pres tgt before throt(pvds_w) (hPa),Baro(pu_w) (hPa),LDR duty cycle(ldtvm_w) (%)")
                    for (i in 0 until 10) {
                        appendLine("${i * 2},${2500 + i * 200},100.0,180.0,180.0,1900.0,1900.0,1010.0,50.0")
                    }
                }
            )
            val slowSamples = PlantLogLoader.loadFiles(listOf(slowSecFile), EcuPlatform.MED17)
            assertEquals(18.0, slowSamples.last().timeSec - slowSamples.first().timeSec, 0.1, "2-second steps must remain in seconds, not ms")

            // 3b) Fractional slow timestamps (medianDt=10.5 in 5..500, non-integer) and >500s integer steps must NOT be scaled as ms
            val fracSlowFile = File(dir, "ds1_frac_slow.csv")
            fracSlowFile.writeText(
                buildString {
                    appendLine("DS1 firmware:1651-test,WUAZZZTEST0000001,VAG MED17_1_62,Modified,Last flash:test.bin")
                    appendLine("Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%DK),Load rel(rl_w) (%),Load tgt(rlsol_w) (%),Pres pre throt(pvdg1_w) (hPa),Pres tgt before throt(pvds_w) (hPa),Baro(pu_w) (hPa),LDR duty cycle(ldtvm_w) (%)")
                    for (i in 0 until 10) {
                        appendLine("${String.format(java.util.Locale.ROOT, "%.1f", 10.5 * i + 0.3)},${2500 + i * 200},100.0,180.0,180.0,1900.0,1900.0,1010.0,50.0")
                    }
                }
            )
            val fracSamples = PlantLogLoader.loadFiles(listOf(fracSlowFile), EcuPlatform.MED17)
            assertEquals(94.5, fracSamples.last().timeSec - fracSamples.first().timeSec, 0.2, "Fractional timestamps (dt=10.5s) must remain in seconds")

            val hugeIntFile = File(dir, "ds1_huge_int.csv")
            hugeIntFile.writeText(
                buildString {
                    appendLine("DS1 firmware:1651-test,WUAZZZTEST0000001,VAG MED17_1_62,Modified,Last flash:test.bin")
                    appendLine("Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%DK),Load rel(rl_w) (%),Load tgt(rlsol_w) (%),Pres pre throt(pvdg1_w) (hPa),Pres tgt before throt(pvds_w) (hPa),Baro(pu_w) (hPa),LDR duty cycle(ldtvm_w) (%)")
                    for (i in 0 until 10) {
                        appendLine("${i * 600},${2500 + i * 200},100.0,180.0,180.0,1900.0,1900.0,1010.0,50.0")
                    }
                }
            )
            val hugeIntSamples = PlantLogLoader.loadFiles(listOf(hugeIntFile), EcuPlatform.MED17)
            assertEquals(5400.0, hugeIntSamples.last().timeSec - hugeIntSamples.first().timeSec, 1.0, "600-second steps (>500) must remain in seconds")

            // 4) UTF-8 BOM on line-1 header MED17 CSV must still parse Time(s) and all rows
            val bomFile = File(dir, "med17_utf8_bom.csv")
            val bomBody = buildString {
                appendLine("Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%DK),Load rel(rl_w) (%),Load tgt(rlsol_w) (%),Pres pre throt(pvdg1_w) (hPa),Pres tgt before throt(pvds_w) (hPa),Baro(pu_w) (hPa),LDR duty cycle(ldtvm_w) (%)")
                for (i in 0 until 10) {
                    appendLine("${1000 + i * 20},${2800 + i * 200},100.0,200.0,200.0,2100.0,2100.0,1005.0,60.0")
                }
            }
            bomFile.writeBytes(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + bomBody.toByteArray(Charsets.UTF_8))
            val bomSamples = PlantLogLoader.loadFiles(listOf(bomFile), EcuPlatform.MED17)
            assertEquals(10, bomSamples.size, "UTF-8 BOM line-1 header MED17 CSV must load all 10 samples")
            assertEquals(0.18, bomSamples.last().timeSec - bomSamples.first().timeSec, 0.02, "UTF-8 BOM ms timestamps must scale cleanly")

            // 5) ME7 MXT_LOGGER_CSV must still route through ME7 parser and read pvdks_w + dwkrz_0
            val mxtMe7File = File(dir, "mxt_me7_export.csv")
            mxtMe7File.writeText(
                buildString {
                    appendLine("; MxT Logger Export")
                    appendLine("TimeStamp,nmot_w,wdkba,rl_w,rlsol_w,pvdks_w,pssol_w,pus_w,ldtvm,dwkrz_0")
                    appendLine("sec,1/min,%DK,%,%,mbar,mbar,mbar,%,deg")
                    for (i in 0 until 8) {
                        val t = String.format(java.util.Locale.ROOT, "%.3f", i * 0.05)
                        appendLine("$t,${3000 + i * 200},100.0,185.0,190.0,2150.0,2200.0,1000.0,75.0,-4.5")
                    }
                }
            )
            val me7Samples = PlantLogLoader.loadFiles(listOf(mxtMe7File), EcuPlatform.ME7)
            assertEquals(8, me7Samples.size, "ME7 MXT_LOGGER_CSV must load all 8 samples via ME7 parser")
            assertEquals(2150.0, me7Samples.first().actualMapMbar, 1.0)
            assertEquals(4.5, me7Samples.first().maxKnockRetardDeg, 0.1)

            // 6) MED17 MXT_LOGGER_CSV using MED17_D17162A01C000_basic.cfg columns (plsol_w + wub, no pvds_w/ubsq)
            val mxtMed17BasicCfg = File(dir, "mxt_med17_basic_cfg.csv")
            mxtMed17BasicCfg.writeText(
                buildString {
                    appendLine("; MxT Logger Export")
                    appendLine("TimeStamp,nmot_w,wdkba,rl_w,rlsol_w,pvdg1_w,plsol_w,pu_w,ldtvm_w,wub")
                    appendLine("sec,1/min,%DK,%,%,hPa,hPa,hPa,%,V")
                    for (i in 0 until 8) {
                        val t = String.format(java.util.Locale.ROOT, "%.3f", i * 0.05)
                        appendLine("$t,${3200 + i * 200},100.0,200.0,205.0,2250.0,2300.0,1005.0,62.0,13.4")
                    }
                }
            )
            val basicCfgSamples = PlantLogLoader.loadFiles(listOf(mxtMed17BasicCfg), EcuPlatform.MED17)
            assertEquals(8, basicCfgSamples.size)
            assertEquals(2300.0, basicCfgSamples.first().requestedMapMbar, 1.0, "MED17 parseDs1Csv must read plsol_w fallback")
            assertEquals(13.4, basicCfgSamples.first().batteryVolts, 0.05, "MED17 parseDs1Csv must read wub battery voltage fallback")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `real MED17 ms-timestamped E83 DS1 log segments WOT pulls, reads ethanolpercent, and calibrates turbo RMSE`() {
        val msLog = PrivateTestData.file("example/med17/logs/2025-01-21_16.24.32_log(1).csv")
        val samples = PlantLogLoader.loadFiles(listOf(msLog), EcuPlatform.MED17)
        val pulls = PlantLogLoader.segmentWotPulls(samples)

        assertTrue(pulls.isNotEmpty(), "Real ms-timestamped DS1 log must segment >= 1 WOT pull (was 0 before fix)")
        assertTrue(
            samples.any { it.ethanolPct.isFinite() && it.ethanolPct in 75.0..90.0 },
            "Real E83 DS1 log must parse ethanolpercent (~82-84%), got max=${samples.mapNotNull { it.ethanolPct.takeIf(Double::isFinite) }.maxOrNull()}"
        )

        val defs = FileInputStream(PrivateTestData.file("example/med17/404E/404E_normal.xdf")).use { XdfParser.parseToList(it).second }
        val cal = EcuCalibrationSnapshot.fromBin(
            PrivateTestData.file("example/med17/404E/ots/ots-stage-2x-980cc.bin"),
            defs, EcuPlatform.MED17, "404E-St2x", ds1MapSwitchLabel = "Ethanol 2"
        )
        val plant = EnginePlantCalibrator.calibrate(samples, cal)
        assertTrue(plant.summary.wotPullCount >= 1, "Calibrated plant must detect >= 1 WOT pull on real ms-timestamped DS1 log")
        assertTrue(plant.summary.boostRmseMbar.isFinite(), "Calibrated plant must compute finite boostRmseMbar (was NaN before fix)")
    }

    // ── Slice 3: Authentic MED17 parallel PID, zero KFLDIMX, feed-forward highlight, and PidSimulator 100% WGDC ──

    @Test
    fun `MED17 closed-loop PID responds to KFLDRQ2 edits, enforces zero KFLDIMX, and gives feed-forward highlight`() {
        val rpms = doubleArrayOf(2000.0, 3500.0, 5000.0, 6500.0)
        val ldes = doubleArrayOf(50.0, 150.0, 300.0, 600.0)
        val relP = doubleArrayOf(0.0, 600.0, 1200.0, 1800.0)
        val duties = doubleArrayOf(0.0, 20.0, 40.0, 60.0, 80.0, 100.0)
        val loads = doubleArrayOf(50.0, 150.0, 250.0)
        val torques = doubleArrayOf(20.0, 60.0, 100.0)

        fun map2d(x: DoubleArray, y: DoubleArray, fn: (Double, Double) -> Double) =
            Map3d(x.toTypedArray(), y.toTypedArray(), Array(y.size) { r -> Array(x.size) { c -> fn(x[c], y[r]) } })

        // Realistic MED17 gains (KFLDRQ0=40 %/100 hPa, KFLDRQ1=18 %/100 hPa, KFLDRQ2=200 vs 60 native 0..327.675)
        val baseMed17 = EcuCalibrationSnapshot(
            label = "MED17-Base",
            platform = EcuPlatform.MED17,
            klmdmxnmot = Map3d(arrayOf(0.0), rpms.toTypedArray(), Array(rpms.size) { arrayOf(95.0) }),
            kfmiop = map2d(loads, rpms) { l, _ -> (l / 260.0 * 100.0).coerceIn(5.0, 100.0) },
            kfmirl = map2d(torques, rpms) { t, _ -> t * 2.6 },
            kfldrl = map2d(duties, rpms) { d, _ -> d },
            kfldimx = map2d(relP, rpms) { _, _ -> 85.0 },
            kfldrq0 = map2d(ldes, rpms) { _, _ -> 40.0 },
            kfldrq1 = map2d(ldes, rpms) { _, _ -> 18.0 },
            kfldrq2 = map2d(ldes, rpms) { _, _ -> 200.0 },
            displacementLiters = 2.5,
            cylinders = 5
        )
        // Build clean turbo plant across 3 WGDC levels
        val logSamples = mutableListOf<EngineLogSample>()
        for ((idx, wg) in listOf(30.0, 60.0, 85.0).withIndex()) {
            var pAbs = 1150.0
            for (i in 0 until 60) {
                val rpm = 2200.0 + i * 70.0
                val pSs = 1010.0 + 350.0 + 18.0 * wg
                pAbs += (pSs - pAbs) * (0.04 / 0.16)
                val rl = (pAbs - 150.0) * 0.11
                logSamples += EngineLogSample(
                    timeSec = i * 0.04, rpm = rpm, throttlePct = 100.0, baroMbar = 1010.0, iatC = 25.0,
                    requestedLoadPct = rl, actualLoadPct = rl, requestedMapMbar = pSs, actualMapMbar = pAbs,
                    wgdcPct = wg, fupsrls = 0.11, pbrintsMbar = 150.0, gear = 3, sourceFile = "med17_pid_$idx.csv"
                )
            }
        }
        val plant = EnginePlantCalibrator.calibrate(logSamples, baseMed17)

        // 1) Halving MED17 KFLDRQ2 (200 -> 60, both >> 8.0) MUST measurably change WGDC/boost trajectory!
        val lowQ2 = baseMed17.copy(
            label = "MED17-LowQ2",
            kfldrq2 = map2d(ldes, rpms) { _, _ -> 60.0 }
        )
        val q2Cmp = ClosedLoopEngineSimulator.compareBins(plant, baseMed17, lowQ2)
        val maxWgdcDiff = q2Cmp.baseResult.steps.zip(q2Cmp.candidateResult.steps)
            .maxOf { (a, b) -> abs(a.wgdcPct - b.wgdcPct) }
        assertTrue(
            maxWgdcDiff > 1.0,
            "Changing MED17 KFLDRQ2 from 200 to 60 (%/1000 hPa) must affect simulated WGDC (>1%), got maxDiff=$maxWgdcDiff%"
        )

        // 2) Zero KFLDIMX (0% across all cells) must clamp I-term to 0%, NOT replace 0% with 100%!
        val zeroImx = baseMed17.copy(
            label = "MED17-ZeroIMX",
            kfldimx = map2d(relP, rpms) { _, _ -> 0.0 }
        )
        val zeroImxRes = ClosedLoopEngineSimulator.simulatePull(plant, zeroImx)
        assertTrue(
            zeroImxRes.steps.all { it.kfldimxLimitPct <= 0.01 && it.lditvPct <= 0.01 },
            "Zero KFLDIMX must enforce 0% I-term limit instead of falling back to 100%, got max imx=${zeroImxRes.steps.maxOf { it.kfldimxLimitPct }}, max lditv=${zeroImxRes.steps.maxOf { it.lditvPct }}"
        )

        // 3) Feed-Forward Pre-Control tune (uniform KFLDIMX rows 0..20%) with shortfall must advise KFLDRL, not "raise KFLDIMX"
        val ffImx = map2d(relP, rpms) { p, _ -> (p / 1800.0) * 20.0 }
        val ffTune = baseMed17.copy(label = "MED17-FF", kfldimx = ffImx)
        val ffCmp = ClosedLoopEngineSimulator.compareBins(plant, baseMed17, ffTune, feedForward = true)
        assertTrue(
            ffCmp.highlights.any { it.contains("feed-forward", ignoreCase = true) && it.contains("KFLDRL", ignoreCase = true) },
            "Feed-forward pre-control shortfall must highlight KFLDRL guidance, got: ${ffCmp.highlights}"
        )
        assertTrue(
            ffCmp.highlights.none { it.contains("raise KFLDIMX", ignoreCase = true) },
            "Feed-forward pre-control must not advise 'raise KFLDIMX', got: ${ffCmp.highlights}"
        )

        // 3b) Feed-Forward Pre-Control with high uniform KFLDIMX + gentle Q1 (windup <= 35%) + low KFLDRL causing >80 mbar shortfall
        val highUniformImx = map2d(relP, rpms) { p, _ -> 20.0 + (p / 1800.0) * 75.0 }
        val lowDrl = map2d(duties, rpms) { d, _ -> d * 0.25 }
        val gentleQ1 = map2d(ldes, rpms) { _, _ -> 0.2 }
        val ffLowDrlTune = baseMed17.copy(label = "MED17-FF-LowDRL", kfldimx = highUniformImx, kfldrl = lowDrl, kfldrq1 = gentleQ1)
        val ffLowDrlCmp = ClosedLoopEngineSimulator.compareBins(plant, baseMed17, ffLowDrlTune, feedForward = true)
        assertTrue(
            ffLowDrlCmp.candidateResult.metrics.windupPctOfPull <= 35.0,
            "High-IMX feed-forward case must stay below 35% windup to exercise >80 mbar disjunct, got ${ffLowDrlCmp.candidateResult.metrics.windupPctOfPull}%"
        )
        assertTrue(
            ffLowDrlCmp.highlights.any { it.contains("feed-forward", ignoreCase = true) && it.contains("KFLDRL", ignoreCase = true) },
            "Low-windup feed-forward shortfall (>80 mbar) must still highlight KFLDRL guidance, got: ${ffLowDrlCmp.highlights}"
        )

        // 3c) Feed-forward pull with low windup (<=35%) and small boost error (<=80 mbar) must NOT emit the >80 mbar shortfall highlight
        val ffMildErrorTune = baseMed17.copy(
            label = "MED17-FF-OnTarget",
            kfldimx = map2d(relP, rpms) { p, _ -> 35.0 + (p / 1800.0) * 65.0 },
            kfldrl = map2d(duties, rpms) { d, _ -> d },
            kfldrq0 = map2d(ldes, rpms) { _, _ -> 10.0 },
            kfldrq1 = map2d(ldes, rpms) { _, _ -> 3.0 }
        )
        val ffMildCmp = ClosedLoopEngineSimulator.compareBins(plant, baseMed17, ffMildErrorTune, feedForward = true)
        assertTrue(
            ffMildCmp.candidateResult.metrics.windupPctOfPull <= 35.0 &&
                ffMildCmp.candidateResult.metrics.meanAbsBoostErrorMbar <= 80.0,
            "Expected well-tracking FF pull: windup=${ffMildCmp.candidateResult.metrics.windupPctOfPull}, err=${ffMildCmp.candidateResult.metrics.meanAbsBoostErrorMbar}"
        )
        assertTrue(
            ffMildCmp.highlights.none { it.contains("feed-forward", ignoreCase = true) },
            "Well-tracking feed-forward pull (<=80 mbar error, <=35% windup) must not emit shortfall highlight: ${ffMildCmp.highlights}"
        )

        // 4) Non-feed-forward Bosch PID shortfall (RPM-varying KFLDIMX capped low at 15..25%) must advise "raise KFLDIMX"
        val nonFfImx = map2d(relP, rpms) { p, r -> ((p / 1800.0) * 15.0 + (r - 2000.0) / 4500.0 * 12.0).coerceIn(5.0, 28.0) }
        val nonFfTune = baseMed17.copy(label = "MED17-LowIMX", kfldimx = nonFfImx)
        val nonFfCmp = ClosedLoopEngineSimulator.compareBins(plant, baseMed17, nonFfTune)
        assertTrue(
            nonFfCmp.highlights.any { it.contains("raise KFLDIMX", ignoreCase = true) },
            "Non-feed-forward Bosch PID shortfall must advise 'raise KFLDIMX', got: ${nonFfCmp.highlights}"
        )

        // 5) Direct MED17 PID step checks: high Q0 (>60) & Q1 (>40) stay unsaturated up to 327.675, small <1.0 maps
        //    do NOT get 100x*10x blown up, and T0=50ms integration period holds exactly.
        val med17Mod = EcuModules.forPlatform(EcuPlatform.MED17)
        val highGainCal = baseMed17.copy(
            kfldrq0 = map2d(ldes, rpms) { _, _ -> 120.0 },
            kfldrq1 = map2d(ldes, rpms) { _, _ -> 80.0 },
            kfldrq2 = map2d(ldes, rpms) { _, _ -> 250.0 }
        )
        val highStep = med17Mod.simulator.computeClosedLoopPidStep(
            pidMode = PidSimulator.PidMode.DYNAMIC, timeSec = 0.02, dtSec = 0.02,
            rpm = 4500.0, lde = 100.0, prevLde = 80.0, dynamicThreshold = 50.0,
            calibration = highGainCal, physics = med17Mod.physics
        )
        // Q0=120 %/100hPa * 100hPa / 100 = 120.0%; Q1=80 %/100hPa * 80hPa * (20/50) / 100 = 25.6%; Q2=250 * 20 * (50/20) / 1000 = 12.5%
        assertEquals(120.0, highStep.ldptv, 1e-3, "MED17 KFLDRQ0=120 must not saturate at 60")
        assertEquals(25.6, highStep.deltaLditv, 1e-3, "MED17 KFLDRQ1=80 must integrate at T0=50ms without capping at 40")
        assertEquals(12.5, highStep.ldrdtv, 1e-3, "MED17 KFLDRQ2=250 must compute exact derivative at T0=50ms")

        val smallGainCal = baseMed17.copy(
            kfldrq0 = map2d(ldes, rpms) { _, _ -> 0.8 },
            kfldrq1 = map2d(ldes, rpms) { _, _ -> 0.5 },
            kfldrq2 = map2d(ldes, rpms) { _, _ -> 0.5 }
        )
        val smallStep = med17Mod.simulator.computeClosedLoopPidStep(
            pidMode = PidSimulator.PidMode.DYNAMIC, timeSec = 0.02, dtSec = 0.02,
            rpm = 4500.0, lde = 120.0, prevLde = 100.0, dynamicThreshold = 50.0,
            calibration = smallGainCal, physics = med17Mod.physics
        )
        assertEquals(0.96, smallStep.ldptv, 1e-3, "Small MED17 KFLDRQ0 (<1.0) must not be 100x-scaled")
        assertEquals(0.20, smallStep.deltaLditv, 1e-3, "Small MED17 KFLDRQ1 (<1.0) must not be 100x-scaled")
        // Q2=0.5 * (120-100) * (50/20) / 1000 = 0.025 (NOT 2.5 if 100x-scaled!)
        assertEquals(0.025, smallStep.ldrdtv, 1e-4, "Small MED17 KFLDRQ2 (<1.0) must not be 100x-scaled")

        val zeroQ2Step = med17Mod.simulator.computeClosedLoopPidStep(
            pidMode = PidSimulator.PidMode.DYNAMIC, timeSec = 0.02, dtSec = 0.02,
            rpm = 4500.0, lde = 120.0, prevLde = 100.0, dynamicThreshold = 50.0,
            calibration = smallGainCal.copy(kfldrq2 = map2d(ldes, rpms) { _, _ -> 0.0 }), physics = med17Mod.physics
        )
        assertEquals(0.0, zeroQ2Step.ldrdtv, 1e-6, "Intentional 0.0 KFLDRQ2 must remain 0.0")
    }

    @Test
    fun `MED17 compareBins defaults to Bosch PID advice for uniform KFLDIMX`() {
        val rpms = doubleArrayOf(2000.0, 3500.0, 5000.0, 6500.0)
        val ldes = doubleArrayOf(50.0, 150.0, 300.0, 600.0)
        val relP = doubleArrayOf(0.0, 600.0, 1200.0, 1800.0)
        val duties = doubleArrayOf(0.0, 20.0, 40.0, 60.0, 80.0, 100.0)
        val loads = doubleArrayOf(50.0, 150.0, 250.0)
        val torques = doubleArrayOf(20.0, 60.0, 100.0)

        fun map2d(x: DoubleArray, y: DoubleArray, fn: (Double, Double) -> Double) =
            Map3d(x.toTypedArray(), y.toTypedArray(), Array(y.size) { r -> Array(x.size) { c -> fn(x[c], y[r]) } })

        val baseMed17 = EcuCalibrationSnapshot(
            label = "MED17-Base",
            platform = EcuPlatform.MED17,
            klmdmxnmot = Map3d(arrayOf(0.0), rpms.toTypedArray(), Array(rpms.size) { arrayOf(95.0) }),
            kfmiop = map2d(loads, rpms) { l, _ -> (l / 260.0 * 100.0).coerceIn(5.0, 100.0) },
            kfmirl = map2d(torques, rpms) { t, _ -> t * 2.6 },
            kfldrl = map2d(duties, rpms) { d, _ -> d },
            kfldimx = map2d(relP, rpms) { _, _ -> 85.0 },
            kfldrq0 = map2d(ldes, rpms) { _, _ -> 40.0 },
            kfldrq1 = map2d(ldes, rpms) { _, _ -> 18.0 },
            kfldrq2 = map2d(ldes, rpms) { _, _ -> 200.0 },
            displacementLiters = 2.5,
            cylinders = 5
        )
        val logSamples = mutableListOf<EngineLogSample>()
        for ((idx, wg) in listOf(30.0, 60.0, 85.0).withIndex()) {
            var pAbs = 1150.0
            for (i in 0 until 60) {
                val rpm = 2200.0 + i * 70.0
                val pSs = 1010.0 + 350.0 + 18.0 * wg
                pAbs += (pSs - pAbs) * (0.04 / 0.16)
                val rl = (pAbs - 150.0) * 0.11
                logSamples += EngineLogSample(
                    timeSec = i * 0.04, rpm = rpm, throttlePct = 100.0, baroMbar = 1010.0, iatC = 25.0,
                    requestedLoadPct = rl, actualLoadPct = rl, requestedMapMbar = pSs, actualMapMbar = pAbs,
                    wgdcPct = wg, fupsrls = 0.11, pbrintsMbar = 150.0, gear = 3, sourceFile = "med17_pid_default_$idx.csv"
                )
            }
        }
        val plant = EnginePlantCalibrator.calibrate(logSamples, baseMed17)
        val ffImx = map2d(relP, rpms) { p, _ -> (p / 1800.0) * 20.0 }
        val ffTune = baseMed17.copy(label = "MED17-UniformIMX", kfldimx = ffImx)

        val defaultCmp = ClosedLoopEngineSimulator.compareBins(plant, baseMed17, ffTune)
        val ffChoiceCmp = ClosedLoopEngineSimulator.compareBins(plant, baseMed17, ffTune, feedForward = true)
        assertTrue(
            defaultCmp.highlights.any { it.contains("raise KFLDIMX", ignoreCase = true) },
            "Default (Bosch PID) must advise 'raise KFLDIMX' even for uniform KFLDIMX, got: ${defaultCmp.highlights}"
        )
        assertTrue(
            defaultCmp.highlights.none { it.contains("feed-forward", ignoreCase = true) },
            "Default (Bosch PID) must not emit feed-forward advice, got: ${defaultCmp.highlights}"
        )
        assertTrue(
            ffChoiceCmp.highlights.any { it.contains("Feed-forward pre-control active: adjust KFLDRL", ignoreCase = true) },
            "Feed-forward choice must emit feed-forward advice without '(uniform KFLDIMX)', got: ${ffChoiceCmp.highlights}"
        )
        assertEquals(ffChoiceCmp.candidateResult, defaultCmp.candidateResult, "Strategy choice must only change advice, not simulated numbers")
        assertEquals(ffChoiceCmp.baseResult, defaultCmp.baseResult, "Strategy choice must only change advice, not base simulated numbers")
    }

    @Test
    fun `ME7 closed-loop PID preserves zero cells, keeps LDRQ0S and LDRQ1ST unscaled, and unwinds LDEIAU from LDRQ1DY`() {
        val me7Mod = EcuModules.forPlatform(EcuPlatform.ME7)
        val rpms = arrayOf(2000.0, 3500.0, 5000.0)
        fun map1d(vals: Array<Double>) = Map3d(arrayOf(0.0), rpms, Array(vals.size) { arrayOf(vals[it]) })

        // 1) Intentional 0.0 cells in 1D LDRQ0DY / LDRQ1DY must stay 0.0 (not fall back to defaults 5.5 / 4.5)
        val zeroCal = EcuCalibrationSnapshot(
            label = "ME7-ZeroCells", platform = EcuPlatform.ME7,
            ldrq0dy = map1d(arrayOf(0.0, 10.0, 10.0)),
            ldrq1dy = map1d(arrayOf(0.0, 10.0, 10.0)),
            ldrq1st = map1d(arrayOf(0.25, 0.25, 0.25)),
            ldrq0s = 0.4
        )
        val zeroStep = me7Mod.simulator.computeClosedLoopPidStep(
            pidMode = PidSimulator.PidMode.DYNAMIC, timeSec = 0.02, dtSec = 0.02,
            rpm = 2000.0, lde = 200.0, prevLde = 150.0, dynamicThreshold = 50.0,
            calibration = zeroCal, physics = me7Mod.physics
        )
        assertEquals(0.0, zeroStep.ldptv, 1e-6, "Intentional 0.0 LDRQ0DY cell must stay 0.0")
        assertEquals(0.0, zeroStep.deltaLditv, 1e-6, "Intentional 0.0 LDRQ1DY cell must stay 0.0")

        // 2) Normal QUASI_STATIONARY uses unscaled LDRQ0S (0.4 -> 0.08%) and LDRQ1ST (0.25 -> 0.05%)
        val statStep = me7Mod.simulator.computeClosedLoopPidStep(
            pidMode = PidSimulator.PidMode.QUASI_STATIONARY, timeSec = 0.04, dtSec = 0.02,
            rpm = 3500.0, lde = 20.0, prevLde = 20.0, dynamicThreshold = 50.0,
            calibration = zeroCal, physics = me7Mod.physics
        )
        assertEquals(0.08, statStep.ldptv, 1e-6, "Stationary LDRQ0S=0.4 at lde=20 must yield 0.08%, not 8.0%")
        assertEquals(0.05, statStep.deltaLditv, 1e-6, "Stationary LDRQ1ST=0.25 at prevLde=20 must add 0.05%, not 5.0%")

        // 2b) When LDRQ0S is absent, QUASI_STATIONARY P-term scales from LDRQ0DY * 0.35 (not hardcoded 5.5 * 0.35)
        val noQ0sHigh = zeroCal.copy(ldrq0s = null, ldrq0dy = map1d(arrayOf(18.0, 18.0, 18.0)))
        val noQ0sLow = zeroCal.copy(ldrq0s = null, ldrq0dy = map1d(arrayOf(4.0, 4.0, 4.0)))
        val statHigh = me7Mod.simulator.computeClosedLoopPidStep(
            pidMode = PidSimulator.PidMode.QUASI_STATIONARY, timeSec = 0.04, dtSec = 0.02,
            rpm = 3500.0, lde = 40.0, prevLde = 40.0, dynamicThreshold = 50.0,
            calibration = noQ0sHigh, physics = me7Mod.physics
        )
        val statLow = me7Mod.simulator.computeClosedLoopPidStep(
            pidMode = PidSimulator.PidMode.QUASI_STATIONARY, timeSec = 0.04, dtSec = 0.02,
            rpm = 3500.0, lde = 40.0, prevLde = 40.0, dynamicThreshold = 50.0,
            calibration = noQ0sLow, physics = me7Mod.physics
        )
        assertEquals(2.52, statHigh.ldptv, 1e-4, "Absent LDRQ0S must scale from LDRQ0DY=18 * 0.35 * 40 / 100 = 2.52%")
        assertEquals(0.56, statLow.ldptv, 1e-4, "Absent LDRQ0S must scale from LDRQ0DY=4 * 0.35 * 40 / 100 = 0.56%")

        // 2c) Velocity-form (Q0 - min(Q2, 0.6*Q0)) P-term guard + fullD restoration when KFLDRQ2 > 0.6 * Q0
        val q2Map = Map3d(arrayOf(50.0, 200.0), rpms, Array(rpms.size) { arrayOf(8.0, 8.0) })
        val velStep = me7Mod.simulator.computeClosedLoopPidStep(
            pidMode = PidSimulator.PidMode.DYNAMIC, timeSec = 0.04, dtSec = 0.02,
            rpm = 3500.0, lde = 100.0, prevLde = 80.0, dynamicThreshold = 50.0,
            calibration = zeroCal.copy(kfldrq2 = q2Map), physics = me7Mod.physics
        )
        // Q0=10, Q2=8 -> clampedQ2=6 -> ldptv = (10-6)*100/100 = 4.0%, fullD = 8*(100-80)/100 = 1.6%
        assertEquals(4.0, velStep.ldptv, 1e-4, "Velocity-form P must clamp Q2 to 0.6*Q0")
        assertEquals(1.6, velStep.ldrdtv, 1e-4, "Velocity-form D must preserve full q2Native")

        // 3) LDEIAU overboost pullback (lde < -dynamicThreshold AND prevLde <= 0) unwinds via LDRQ1DY * 0.5, NOT 50 * LDRQ1ST
        val lowDynCal = zeroCal.copy(ldrq1dy = map1d(arrayOf(2.0, 2.0, 2.0)))
        val highDynCal = zeroCal.copy(ldrq1dy = map1d(arrayOf(14.0, 14.0, 14.0)))
        val pullbackLow = me7Mod.simulator.computeClosedLoopPidStep(
            pidMode = PidSimulator.PidMode.QUASI_STATIONARY, timeSec = 0.06, dtSec = 0.02,
            rpm = 3500.0, lde = -150.0, prevLde = -100.0, dynamicThreshold = 50.0,
            calibration = lowDynCal, physics = me7Mod.physics
        )
        val pullbackHigh = me7Mod.simulator.computeClosedLoopPidStep(
            pidMode = PidSimulator.PidMode.QUASI_STATIONARY, timeSec = 0.06, dtSec = 0.02,
            rpm = 3500.0, lde = -150.0, prevLde = -100.0, dynamicThreshold = 50.0,
            calibration = highDynCal, physics = me7Mod.physics
        )
        assertEquals(-1.0, pullbackLow.deltaLditv, 1e-6, "LDEIAU with LDRQ1DY=2.0 must unwind -1.0% per step")
        assertEquals(-7.0, pullbackHigh.deltaLditv, 1e-6, "LDEIAU with LDRQ1DY=14.0 must unwind -7.0% per step")

        // 4) Zero-crossing step (prevLde > 0 while cur lde < -dynamicThreshold) must NOT amplify positive lditv spike
        val zeroCross = me7Mod.simulator.computeClosedLoopPidStep(
            pidMode = PidSimulator.PidMode.QUASI_STATIONARY, timeSec = 0.06, dtSec = 0.02,
            rpm = 3500.0, lde = -150.0, prevLde = 200.0, dynamicThreshold = 50.0,
            calibration = highDynCal, physics = me7Mod.physics
        )
        assertEquals(0.5, zeroCross.deltaLditv, 1e-6, "Zero-crossing tick with positive prevLde must use gentle LDRQ1ST (0.25*200/100=0.5), not dynamic pullback")

        // 5) Lowering ME7 KFLDRQ2 below 1.0 (e.g. 0.90 %/100hPa on 5120/mild tune) must NOT jump 60x via <1.0 auto-scaling
        val subOneQ2 = Map3d(arrayOf(50.0, 200.0), rpms, Array(rpms.size) { arrayOf(0.90, 0.90) })
        val mildD = me7Mod.simulator.computeClosedLoopPidStep(
            pidMode = PidSimulator.PidMode.DYNAMIC, timeSec = 0.04, dtSec = 0.02,
            rpm = 3500.0, lde = 200.0, prevLde = 250.0, dynamicThreshold = 50.0,
            calibration = zeroCal.copy(kfldrq2 = subOneQ2), physics = me7Mod.physics
        )
        assertEquals(-0.45, mildD.ldrdtv, 1e-4, "KFLDRQ2=0.90 %/100hPa must stay 0.90 (ldrdtv=-0.45%), not jump 60x to -30%")

        // 6) Real fromMapList loading of scalar LDRQ0S = 0.0 must preserve 0.0 (not drop it to null)
        val me7ZeroLdrq0sSnap = EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(scalarDef("LDRQ0S", "LDRQ0S %/100hPa", 0x1D978, unit = "%/100hPa") to scalarMap(0.0)),
            platform = EcuPlatform.ME7,
            label = "ME7-ZeroLDRQ0S"
        )
        assertEquals(0.0, me7ZeroLdrq0sSnap.ldrq0s, "ME7 fromMapList must preserve intentional scalar LDRQ0S=0.0")
        val zeroQ0sStat = me7Mod.simulator.computeClosedLoopPidStep(
            pidMode = PidSimulator.PidMode.QUASI_STATIONARY, timeSec = 0.04, dtSec = 0.02,
            rpm = 4000.0, lde = 40.0, prevLde = 40.0, dynamicThreshold = 50.0,
            calibration = me7ZeroLdrq0sSnap, physics = me7Mod.physics
        )
        assertEquals(0.0, zeroQ0sStat.ldptv, 1e-6, "Preserved LDRQ0S=0.0 must yield 0.0% stationary ldptv")
    }

    @Test
    fun `MED9 closed-loop PID scales gains in pct per 100 hPa at 50ms reference cycle per A2L`() {
        // Direct BoschPidLaws.normalizePidGain boundary checks (negative -> default, NaN -> default, > maxGain -> maxGain)
        assertEquals(4.5, BoschPidLaws.normalizePidGain(-5.0, default = 4.5, maxGain = 60.0), 1e-6, "Negative gain must fall back to default")
        assertEquals(4.5, BoschPidLaws.normalizePidGain(Double.NaN, default = 4.5, maxGain = 60.0), 1e-6, "NaN gain must fall back to default")
        assertEquals(60.0, BoschPidLaws.normalizePidGain(999.0, default = 4.5, maxGain = 60.0), 1e-6, "Gain exceeding maxGain must clamp to maxGain")

        val med9Mod = EcuModules.forPlatform(EcuPlatform.MED9)
        val rpms = arrayOf(2500.0, 4500.0, 6500.0)
        val ldes = arrayOf(50.0, 200.0, 500.0)
        val smallMed9 = EcuCalibrationSnapshot(
            label = "MED9-Small", platform = EcuPlatform.MED9,
            kfldrq0 = Map3d(ldes, rpms, Array(rpms.size) { arrayOf(0.8, 0.8, 0.8) }),
            kfldrq1 = Map3d(ldes, rpms, Array(rpms.size) { arrayOf(0.5, 0.5, 0.5) }),
            kfldrq2 = Map3d(ldes, rpms, Array(rpms.size) { arrayOf(0.4, 0.4, 0.4) })
        )
        // MED9 A2L (D915A_N43J050.A2L): KFLDRQ0/1/2 use rel_uw_b3276p75 (%/100 hPa) and TLDIAN/TLDIAPN step at 50 ms.
        // At dt=50 ms (T0=50 ms): P = 0.8 * 100 / 100 = 0.8, I = 0.5 * 80 / 100 = 0.4, D = 0.4 * 20 / 100 = 0.08.
        val step50 = med9Mod.simulator.computeClosedLoopPidStep(
            pidMode = PidSimulator.PidMode.DYNAMIC, timeSec = 0.05, dtSec = 0.05,
            rpm = 4500.0, lde = 100.0, prevLde = 80.0, dynamicThreshold = 50.0,
            calibration = smallMed9, physics = med9Mod.physics
        )
        assertEquals(0.8, step50.ldptv, 1e-5, "MED9 Q0=0.8 %/100 hPa must produce 0.8% at 100 hPa error")
        assertEquals(0.4, step50.deltaLditv, 1e-5, "MED9 Q1=0.5 %/100 hPa must integrate 0.4% per 50 ms step")
        assertEquals(0.08, step50.ldrdtv, 1e-5, "MED9 Q2=0.4 %/100 hPa must produce 0.08% derivative per 50 ms step")

        // At dt=20 ms with T0=50 ms: I scales by 20/50 = 0.4 -> 0.16, D scales by 50/20 = 2.5 -> 0.20.
        val step20 = med9Mod.simulator.computeClosedLoopPidStep(
            pidMode = PidSimulator.PidMode.DYNAMIC, timeSec = 0.02, dtSec = 0.02,
            rpm = 4500.0, lde = 100.0, prevLde = 80.0, dynamicThreshold = 50.0,
            calibration = smallMed9, physics = med9Mod.physics
        )
        assertEquals(0.8, step20.ldptv, 1e-5, "P term is independent of dt")
        assertEquals(0.16, step20.deltaLditv, 1e-5, "I term scales by dt/50ms (20/50)")
        assertEquals(0.20, step20.ldrdtv, 1e-5, "D term scales by 50ms/dt (50/20)")

        // High-gain & q2 > 0.6*q0 isolation: MED9 allows up to maxGain=200 %/100 hPa and uses parallel form (never subtracts Q2 from Q0).
        val highGainMed9 = EcuCalibrationSnapshot(
            label = "MED9-High", platform = EcuPlatform.MED9,
            kfldrq0 = Map3d(ldes, rpms, Array(rpms.size) { arrayOf(150.0, 150.0, 150.0) }),
            kfldrq1 = Map3d(ldes, rpms, Array(rpms.size) { arrayOf(80.0, 80.0, 80.0) }),
            kfldrq2 = Map3d(ldes, rpms, Array(rpms.size) { arrayOf(120.0, 120.0, 120.0) })
        )
        val highStep = med9Mod.simulator.computeClosedLoopPidStep(
            pidMode = PidSimulator.PidMode.DYNAMIC, timeSec = 0.05, dtSec = 0.05,
            rpm = 4500.0, lde = 100.0, prevLde = 80.0, dynamicThreshold = 50.0,
            calibration = highGainMed9, physics = med9Mod.physics
        )
        assertEquals(150.0, highStep.ldptv, 1e-4, "MED9 Q0=150 %/100 hPa must stay unsaturated above ME7 60 cap")
        assertEquals(64.0, highStep.deltaLditv, 1e-4, "MED9 Q1=80 %/100 hPa must stay unsaturated above ME7 40 cap")
        assertEquals(24.0, highStep.ldrdtv, 1e-4, "MED9 Q2=120 (>0.6*Q0) must use parallel form (24.0%)")

        val clampedMed9 = EcuCalibrationSnapshot(
            label = "MED9-Clamp", platform = EcuPlatform.MED9,
            kfldrq0 = Map3d(ldes, rpms, Array(rpms.size) { arrayOf(250.0, 250.0, 250.0) }),
            kfldrq1 = Map3d(ldes, rpms, Array(rpms.size) { arrayOf(250.0, 250.0, 250.0) }),
            kfldrq2 = Map3d(ldes, rpms, Array(rpms.size) { arrayOf(250.0, 250.0, 250.0) })
        )
        val clampStep = med9Mod.simulator.computeClosedLoopPidStep(
            pidMode = PidSimulator.PidMode.DYNAMIC, timeSec = 0.05, dtSec = 0.05,
            rpm = 4500.0, lde = 100.0, prevLde = 80.0, dynamicThreshold = 50.0,
            calibration = clampedMed9, physics = med9Mod.physics
        )
        assertEquals(200.0, clampStep.ldptv, 1e-4, "MED9 Q0=250 must clamp to maxGain=200 %/100 hPa (200.0%)")
        assertEquals(160.0, clampStep.deltaLditv, 1e-4, "MED9 Q1=250 must clamp to maxGain=200 %/100 hPa (160.0%)")
        assertEquals(40.0, clampStep.ldrdtv, 1e-4, "MED9 Q2=250 must clamp to maxGain=200 %/100 hPa (40.0%)")

        val defaultMed9 = EcuCalibrationSnapshot(label = "MED9-Defaults", platform = EcuPlatform.MED9)
        val defStep = med9Mod.simulator.computeClosedLoopPidStep(
            pidMode = PidSimulator.PidMode.DYNAMIC, timeSec = 0.05, dtSec = 0.05,
            rpm = 4500.0, lde = 100.0, prevLde = 80.0, dynamicThreshold = 50.0,
            calibration = defaultMed9, physics = med9Mod.physics
        )
        // MED9 defaults in %/100 hPa: Q0=4.0, Q1=1.5, Q2=0.6 -> P=4.0%, I=1.2%, D=0.12% at dt=50ms.
        assertEquals(4.0, defStep.ldptv, 1e-4, "MED9 null-map default Q0 must be 4.0 %/100 hPa (4.0%)")
        assertEquals(1.2, defStep.deltaLditv, 1e-4, "MED9 null-map default Q1 must be 1.5 %/100 hPa (1.2%)")
        assertEquals(0.12, defStep.ldrdtv, 1e-4, "MED9 null-map default Q2 must be 0.6 %/100 hPa (0.12%)")
    }

    @Test
    fun `PidSimulator allows up to 100 pct WGDC on MED17 instead of clamping at ME7 95 pct`() {
        val rpms = arrayOf(2500.0, 4500.0, 6500.0)
        val ldes = arrayOf(0.0, 200.0, 500.0)
        val relP = arrayOf(0.0, 1000.0, 2000.0)
        val duties = arrayOf(0.0, 50.0, 95.0, 100.0)
        val q0 = Map3d(ldes, rpms, Array(rpms.size) { arrayOf(200.0, 200.0, 200.0) })
        val q1 = Map3d(ldes, rpms, Array(rpms.size) { arrayOf(80.0, 80.0, 80.0) })
        val q2 = Map3d(ldes, rpms, Array(rpms.size) { arrayOf(0.0, 0.0, 0.0) })
        val drl = Map3d(duties, rpms, Array(rpms.size) { arrayOf(0.0, 50.0, 95.0, 100.0) })
        val imx = Map3d(relP, rpms, Array(rpms.size) { arrayOf(100.0, 100.0, 100.0) })

        val entries = (0 until 20).map { i ->
            OptimizerCalculator.WotLogEntry(
                rpm = 3000.0 + i * 100.0,
                requestedLoad = 260.0, actualLoad = 200.0,
                requestedMap = 2800.0, actualMap = 1900.0,
                barometricPressure = 1010.0, wgdc = 100.0,
                throttleAngle = 100.0, intakeAirTemp = 25.0,
                timestampSec = i * 0.02
            )
        }
        val med17Res = PidSimulator.simulate(entries, q0, q1, q2, drl, imx, platform = EcuPlatform.MED17)
        val me7Res = PidSimulator.simulate(entries, q0, q1, q2, drl, imx, platform = EcuPlatform.ME7)

        assertTrue(
            med17Res.states.maxOf { it.ldtv } > 98.0 && med17Res.states.maxOf { it.ldtvLinearized } > 98.0,
            "MED17 PidSimulator must allow WGDC up to 100%, got max ldtv=${med17Res.states.maxOf { it.ldtv }}, lin=${med17Res.states.maxOf { it.ldtvLinearized }}"
        )
        assertTrue(
            me7Res.states.maxOf { it.ldtv } <= 95.01,
            "ME7 PidSimulator must still cap WGDC at 95%, got max ldtv=${me7Res.states.maxOf { it.ldtv }}"
        )

        // When kfldimx is null or non-finite, I-term ceiling must ALSO follow platform maxWgdc (100% MED17 vs 95% ME7)
        val q0Zero = Map3d(ldes, rpms, Array(rpms.size) { arrayOf(0.0, 0.0, 0.0) })
        val q1High = Map3d(ldes, rpms, Array(rpms.size) { arrayOf(120.0, 120.0, 120.0) })
        val med17NoImx = PidSimulator.simulate(entries, q0Zero, q1High, q2, drl, kfldimx = null, platform = EcuPlatform.MED17)
        val me7NoImx = PidSimulator.simulate(entries, q0Zero, q1High, q2, drl, kfldimx = null, platform = EcuPlatform.ME7)
        assertEquals(100.0, med17NoImx.states.maxOf { it.lditv }, 0.05, "MED17 null-KFLDIMX fallback must allow lditv to 100%")
        assertEquals(95.0, me7NoImx.states.maxOf { it.lditv }, 0.05, "ME7 null-KFLDIMX fallback must clamp lditv at 95%")

        val nanImx = Map3d(relP, rpms, Array(rpms.size) { arrayOf(Double.NaN, Double.NaN, Double.NaN) })
        val med17NanImx = PidSimulator.simulate(entries, q0Zero, q1High, q2, drl, kfldimx = nanImx, platform = EcuPlatform.MED17)
        val me7NanImx = PidSimulator.simulate(entries, q0Zero, q1High, q2, drl, kfldimx = nanImx, platform = EcuPlatform.ME7)
        assertEquals(100.0, med17NanImx.states.maxOf { it.lditv }, 0.05, "MED17 NaN-KFLDIMX fallback must allow lditv to 100%")
        assertEquals(95.0, me7NanImx.states.maxOf { it.lditv }, 0.05, "ME7 NaN-KFLDIMX fallback must clamp lditv at 95%")
    }

    // ── Slice 4: MED17 KFMIOP/KFMIRL torque-structure cap, MDNORM consistency, and platform highlight labels ──

    @Test
    fun `MED17 detects uncoordinated MDNORM edit, enforces KFMIOP torque-structure cap, and uses MED17 map names`() {
        val rpms = doubleArrayOf(2000.0, 3500.0, 5000.0, 6500.0)
        val loads = doubleArrayOf(50.0, 150.0, 200.0, 260.0)
        val torques = doubleArrayOf(20.0, 50.0, 80.0, 100.0)
        val relP = doubleArrayOf(0.0, 800.0, 1600.0, 2400.0)
        val duties = doubleArrayOf(0.0, 40.0, 70.0, 100.0)
        fun map2d(x: DoubleArray, y: DoubleArray, fn: (Double, Double) -> Double) =
            Map3d(x.toTypedArray(), y.toTypedArray(), Array(y.size) { r -> Array(x.size) { c -> fn(x[c], y[r]) } })

        val base = EcuCalibrationSnapshot(
            label = "MED17-Base",
            platform = EcuPlatform.MED17,
            klmdmxnmot = Map3d(arrayOf(0.0), rpms.toTypedArray(), Array(rpms.size) { arrayOf(95.0) }),
            kfrlxtsrn = map2d(doubleArrayOf(10.0, 50.0), rpms) { _, _ -> 300.0 },
            mdnorm = 700.0,
            kfmiop = map2d(loads, rpms) { l, _ -> (l / 260.0 * 95.0).coerceIn(5.0, 100.0) },
            kfmirl = map2d(torques, rpms) { t, _ -> t / 95.0 * 260.0 },
            kfldrl = map2d(duties, rpms) { d, _ -> d },
            kfldimx = map2d(relP, rpms) { _, _ -> 85.0 },
            displacementLiters = 2.5,
            cylinders = 5
        )
        val logSamples = (0 until 50).map { i ->
            val rpm = 2400.0 + i * 80.0
            val pAbs = 1400.0 + i * 25.0
            val rl = (pAbs - 150.0) * 0.11
            EngineLogSample(
                timeSec = i * 0.04, rpm = rpm, throttlePct = 100.0, baroMbar = 1010.0, iatC = 25.0,
                requestedLoadPct = rl, actualLoadPct = rl, requestedMapMbar = pAbs, actualMapMbar = pAbs,
                wgdcPct = 55.0 + (i % 3) * 10.0, fupsrls = 0.11, pbrintsMbar = 150.0, gear = 3, sourceFile = "med17_mdnorm.csv"
            )
        }
        val plant = EnginePlantCalibrator.calibrate(logSamples, base)

        // 1) Raising MDNORM +40% (700 -> 980 Nm) OR lowering -28.6% (700 -> 500 Nm) WITHOUT rescaling KFMIOP must warn;
        //    small +8% drift (756 Nm, within 12% band) must stay silent.
        val mdnormOnly = base.copy(label = "MDNORM+40%", mdnorm = 980.0)
        val mdnormCmp = ClosedLoopEngineSimulator.compareBins(plant, base, mdnormOnly)
        assertTrue(
            mdnormCmp.highlights.any { it.contains("MDNORM", ignoreCase = true) && it.contains("mismatch", ignoreCase = true) },
            "Uncoordinated MDNORM +40% edit must warn about MDNORM/KFLMIOP mismatch, got: ${mdnormCmp.highlights}"
        )
        val mdnormNegCmp = ClosedLoopEngineSimulator.compareBins(plant, base, base.copy(label = "MDNORM-29%", mdnorm = 500.0))
        assertTrue(
            mdnormNegCmp.highlights.any { it.contains("MDNORM", ignoreCase = true) && it.contains("mismatch", ignoreCase = true) },
            "Uncoordinated negative MDNORM -29% edit must also warn about MDNORM/KFLMIOP mismatch, got: ${mdnormNegCmp.highlights}"
        )
        val mdnormSmallCmp = ClosedLoopEngineSimulator.compareBins(plant, base, base.copy(label = "MDNORM+8%", mdnorm = 756.0))
        assertTrue(
            mdnormSmallCmp.highlights.none { it.contains("MDNORM", ignoreCase = true) && it.contains("mismatch", ignoreCase = true) },
            "Within-threshold +8% MDNORM drift must not emit mismatch warning, got: ${mdnormSmallCmp.highlights}"
        )

        // 2) Properly coordinated MDNORM +40% AND KFMIOP / 1.4 AND KFMIRL * 1.4 must NOT trigger mismatch warning
        val coordIop = map2d(loads, rpms) { l, _ -> (l / 260.0 * 95.0 / 1.4).coerceIn(5.0, 100.0) }
        val coordIrl = map2d(torques, rpms) { t, _ -> (t * 1.4 / 95.0 * 260.0).coerceAtMost(400.0) }
        val coordinated = base.copy(label = "MDNORM-Coord", mdnorm = 980.0, kfmiop = coordIop, kfmirl = coordIrl)
        val coordCmp = ClosedLoopEngineSimulator.compareBins(plant, base, coordinated)
        assertTrue(
            coordCmp.highlights.none { it.contains("MDNORM", ignoreCase = true) && it.contains("mismatch", ignoreCase = true) },
            "Coordinated MDNORM + KFLMIOP + KFLMIRL rescale must not emit mismatch warning, got: ${coordCmp.highlights}"
        )

        // 3) Rescaling KFMIOP down for MDNORM=980 WITHOUT updating KFMIRL must cap rlsol via KFMIOP <-> KFMIRL round-trip
        //    and format the torque-cap highlight with MED17 map names (KLMDMXNMOT/KFLMIOP/KFLMIRL)
        val uncoordIop = base.copy(label = "Uncoord-IOP", mdnorm = 980.0, kfmiop = coordIop)
        val uncoordCmp = ClosedLoopEngineSimulator.compareBins(plant, base, uncoordIop)
        assertTrue(
            uncoordCmp.candidateResult.metrics.torqueCappedSteps > 10,
            "Uncoordinated KFLMIOP rescale without KFLMIRL update must cap requested load, got cappedSteps=${uncoordCmp.candidateResult.metrics.torqueCappedSteps}"
        )
        assertTrue(
            uncoordCmp.candidateResult.metrics.peakLoadPct < uncoordCmp.baseResult.metrics.peakLoadPct - 15.0,
            "Uncoordinated KFLMIOP cap must reduce peak load: base=${uncoordCmp.baseResult.metrics.peakLoadPct}, cand=${uncoordCmp.candidateResult.metrics.peakLoadPct}"
        )
        assertTrue(
            uncoordCmp.candidateResult.steps.any { it.targetLoadUncappedPct > it.rlsolPct + 10.0 },
            "Capped steps must preserve uncappedTarget > rlsol so diagnostics show true headroom lost"
        )
        assertTrue(
            uncoordCmp.candidateResult.steps.filter { it.rpm < 3200.0 }.all { abs(it.targetLoadUncappedPct - it.rlsolPct) < 1e-3 },
            "Low-RPM (<3200 RPM) steps must remain exempt from KFLMIOP round-trip cap"
        )
        val overrideCond = ClosedLoopEngineSimulator.defaultConditionsFor(plant).copy(targetLoadOverridePct = 240.0)
        val overrideRes = ClosedLoopEngineSimulator.simulatePull(plant, uncoordIop, overrideCond)
        assertEquals(0, overrideRes.metrics.torqueCappedSteps, "Explicit targetLoadOverridePct must bypass KFLMIOP cap")
        assertTrue(
            uncoordCmp.highlights.any {
                it.contains("KLMDMXNMOT", ignoreCase = true) &&
                    it.contains("KFLMIOP", ignoreCase = true) &&
                    it.contains("KFLMIRL", ignoreCase = true)
            },
            "MED17 torque-cap highlight must name KLMDMXNMOT/KFLMIOP/KFLMIRL, got: ${uncoordCmp.highlights}"
        )
        val me7TorqueHighlight = EcuModules.forPlatform(EcuPlatform.ME7).simulator.formatTorqueCapHighlight(12)
        assertTrue(
            me7TorqueHighlight.contains("KFMIOP/KFMIRL") && !me7TorqueHighlight.contains("KLMDMXNMOT"),
            "ME7 torque-cap highlight must name KFMIOP/KFMIRL, got: $me7TorqueHighlight"
        )
    }

    @Test
    fun `EnginePlantCalibrator flags ethanol vs DS1 switch mismatch and What-If ethanol override shifts stoichiometry`() {
        val e83Samples = (0 until 40).map { i ->
            EngineLogSample(
                timeSec = i * 0.04, rpm = 2600.0 + i * 95.0, throttlePct = 100.0, baroMbar = 1010.0, iatC = 25.0,
                requestedLoadPct = 200.0, actualLoadPct = 200.0, requestedMapMbar = 2200.0, actualMapMbar = 2200.0,
                wgdcPct = 60.0, fupsrls = 0.105, pbrintsMbar = 180.0, gear = 3, ethanolPct = 83.0, sourceFile = "e83.csv"
            )
        }
        val e10Samples = e83Samples.map { it.copy(ethanolPct = 10.0, sourceFile = "e10.csv") }
        val e35Samples = e83Samples.map { it.copy(ethanolPct = 35.0, sourceFile = "e35.csv") }
        val krkteMaps: List<Pair<TableDefinition, Map3d>> = listOf(
            scalarDef("Conv rel fuel mass rk into effective inj time te", "KRKATE ms/%", 0x100C) to scalarMap(0.032),
            scalarDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI", "KRKATEPFI ms/%", 0x101C) to scalarMap(0.041)
        )
        val baseGas0 = EcuCalibrationSnapshot.fromMapList(
            mapList = krkteMaps, platform = EcuPlatform.MED17, label = "Base-G0", ds1MapSwitchLabel = "Gasoline 0"
        )
        val baseEth2 = EcuCalibrationSnapshot.fromMapList(
            mapList = krkteMaps, platform = EcuPlatform.MED17, label = "Base-E2", ds1MapSwitchLabel = "Ethanol 2"
        )

        // 1) E83 log on Gasoline 0 warns; E83 log on Ethanol 2 does not; mid-blend E35 stays silent on both
        val mismatchGas = EnginePlantCalibrator.calibrate(e83Samples, baseGas0)
        assertEquals(83.0, mismatchGas.summary.refEthanolPct!!, 0.5)
        assertEquals(83.0, mismatchGas.fueling.refEthanolPct, 0.5, "FuelingPlantModel must store calibrated refEthanolPct=83.0")
        assertTrue(mismatchGas.summary.notes.any { it.contains("E83") }, "Notes must record logged fuel E83: ${mismatchGas.summary.notes}")
        assertTrue(
            mismatchGas.summary.warnings.any { it.contains("E83") && it.contains("Gasoline 0") && it.contains("Ethanol") },
            "E83 log with Gasoline 0 switch must emit mismatch warning: ${mismatchGas.summary.warnings}"
        )
        val matchedEth = EnginePlantCalibrator.calibrate(e83Samples, baseEth2)
        assertTrue(
            matchedEth.summary.warnings.none { it.contains("map switch", ignoreCase = true) },
            "E83 log with Ethanol 2 switch must not emit mismatch warning: ${matchedEth.summary.warnings}"
        )
        val midBlendGas = EnginePlantCalibrator.calibrate(e35Samples, baseGas0)
        assertTrue(
            midBlendGas.summary.warnings.none { it.contains("map switch", ignoreCase = true) },
            "Mid-blend E35 must not emit switch mismatch warning: ${midBlendGas.summary.warnings}"
        )

        // 2) E10 log on Ethanol 2 warns; ME7 non-map-switching never warns
        val mismatchEth = EnginePlantCalibrator.calibrate(e10Samples, baseEth2)
        assertTrue(
            mismatchEth.summary.warnings.any { it.contains("E10") && it.contains("Ethanol 2") && it.contains("Gasoline") },
            "E10 log with Ethanol 2 switch must emit mismatch warning: ${mismatchEth.summary.warnings}"
        )
        val me7Plant = EnginePlantCalibrator.calibrate(
            e83Samples,
            EcuCalibrationSnapshot.fromMapList(emptyList(), EcuPlatform.ME7, "ME7-Base", ds1MapSwitchLabel = "Gasoline 0")
        )
        assertTrue(
            me7Plant.summary.warnings.none { it.contains("map switch", ignoreCase = true) },
            "ME7 must not emit DS1 map switch mismatch warnings: ${me7Plant.summary.warnings}"
        )

        // 3) Stoichiometry curve (independent literals) and bidirectional What-If shifts (E10->E85 lean, E83->E10 rich)
        assertEquals(14.7, FuelingPlantModel.ethanolStoichAfr(0.0), 1e-6)
        assertEquals(14.13, FuelingPlantModel.ethanolStoichAfr(10.0), 1e-6)
        assertEquals(9.855, FuelingPlantModel.ethanolStoichAfr(85.0), 1e-6)
        assertEquals(9.0, FuelingPlantModel.ethanolStoichAfr(100.0), 1e-6)

        val e10Plant = EnginePlantCalibrator.calibrate(e10Samples, baseGas0)
        val e85Cond = ClosedLoopEngineSimulator.defaultConditionsFor(e10Plant).copy(ethanolPctOverride = 85.0)
        val uncompensated = ClosedLoopEngineSimulator.simulatePull(e10Plant, baseGas0, e85Cond)
        // Independent literal stoich ratio: 14.13 (E10) / 9.855 (E85) = 1.43378995...
        val independentE10ToE85Ratio = 14.13 / 9.855
        val compensatedCal = baseGas0.copy(
            krkte = baseGas0.krkte!! * independentE10ToE85Ratio,
            krkteGdi = baseGas0.krkteGdi!! * independentE10ToE85Ratio,
            krktePfi = baseGas0.krktePfi!! * independentE10ToE85Ratio
        )
        val compensated = ClosedLoopEngineSimulator.simulatePull(e10Plant, compensatedCal, e85Cond)
        assertTrue(
            uncompensated.metrics.meanStftPct > 15.0,
            "Running E85 on an E10 KRKATE tune must shift STFT strongly lean (>+15%), got ${uncompensated.metrics.meanStftPct}%"
        )
        assertTrue(
            abs(compensated.metrics.meanStftPct) < 2.0,
            "Scaling KRKATE by 14.13/9.855 must restore STFT near 0%, got ${compensated.metrics.meanStftPct}%"
        )
        // Reverse direction on non-default E83 baseline -> E10 override must shift strongly RICH (proves refEthanolPct=83 wiring!)
        val e10OnE83Cond = ClosedLoopEngineSimulator.defaultConditionsFor(matchedEth).copy(ethanolPctOverride = 10.0)
        val richShift = ClosedLoopEngineSimulator.simulatePull(matchedEth, baseEth2, e10OnE83Cond)
        assertTrue(
            richShift.metrics.meanStftPct < -15.0,
            "Running E10 on an E83-calibrated plant must shift STFT strongly rich (<-15%), got ${richShift.metrics.meanStftPct}%"
        )
    }

    @Test
    fun `Platform simulator adapters format bottleneck labels with platform-authentic map names`() {
        val med17 = EcuModules.forPlatform(EcuPlatform.MED17).simulator
        val me7 = EcuModules.forPlatform(EcuPlatform.ME7).simulator

        assertTrue(med17.formatBottleneck(Me7Simulator.ErrorSource.TORQUE_CAPPED).contains("KLMDMXNMOT"))
        assertTrue(med17.formatBottleneck(Me7Simulator.ErrorSource.PSSOL_WRONG).contains("psrs_w"))
        assertTrue(med17.formatBottleneck(Me7Simulator.ErrorSource.VE_MISMATCH).contains("fupsrls_w"))

        assertTrue(me7.formatBottleneck(Me7Simulator.ErrorSource.TORQUE_CAPPED).contains("KFMIOP/KFMIRL"))
        assertTrue(me7.formatBottleneck(Me7Simulator.ErrorSource.PSSOL_WRONG).contains("PLSOL"))
        assertTrue(me7.formatBottleneck(Me7Simulator.ErrorSource.VE_MISMATCH).contains("KFPBRK"))
    }
}
