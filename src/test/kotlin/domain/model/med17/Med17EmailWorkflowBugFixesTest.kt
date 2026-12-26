package domain.model.med17

import agent.MxTAgentEngine
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract.Header
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.med17log.Med17LogParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.CarContext
import data.project.LegacyPreferencesMigration
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.CarScopeOwner
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.FakeLogSessionRepository
import di.FakeProjectWorkspaceRepository
import di.FakeSharedAxisWorkspace
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.model.kfmiop.Kfmiop
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.PidGainOptimizer
import domain.model.pfi.PfiShareCalculator
import domain.model.presets.InjectorPresets
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.DualInjectionSettings
import domain.port.KfmiopSettings
import domain.port.ProjectWorkspaceState
import ecu.api.EcuLogAdapter
import ecu.api.EcuOptimizerAdapter
import ecu.registry.EcuModules
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.InMemoryPreferencesFactory
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import ui.screens.dualinjection.Ds1KrkateSlotScope
import ui.screens.dualinjection.DualInjectionPendingWrite
import ui.screens.dualinjection.DualInjectionUiState
import ui.screens.dualinjection.DualInjectionViewModel
import ui.screens.kfmiop.KfmiopViewModel
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.optimizer.OptimizerToolLogsInput
import ui.screens.optimizer.OptimizerViewModel
import java.io.File
import java.io.FileInputStream
import java.time.Instant
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Red-before-green TDD regression tests for real MED17 bugs found auditing
 * every workflow from the RS3/TTRS MED17.1.62 DS1 tuner email chain against
 * real definitions, binaries, and DS1 logs.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Med17EmailWorkflowBugFixesTest {

    private fun openDualInjectionVm(fx: TestCarFixture): Pair<org.koin.core.scope.Scope, DualInjectionViewModel> {
        val car = fx.openCar ?: error("No car open")
        val ctx = CarContext(
            car = car,
            family = car.family,
            module = EcuModules.forPlatform(car.family),
            hack5120 = false
        )
        val scope = fx.koin.createScope<CarScopeOwner>("dual-inj-${System.nanoTime()}")
        val vm = scope.get<DualInjectionViewModel> { parametersOf(ctx) }
        return scope to vm
    }

    // ── Bug 1: Dual Injection PFI 3.0 bar rated vs 4.0 bar operating rail pressure ──

    @Test
    fun `Dual Injection separates 3 bar PFI rated pressure from 4 bar operating rail pressure across defaults, profile, in-session tabs, migration, and agent`(@TempDir dir: File) {
        // Direct DualInjectionSettings & DualInjectionUiState defaults must be 3.0 bar rated / 4.0 bar operating
        val bareDefaults = DualInjectionSettings()
        assertEquals(3.0, bareDefaults.referencePortDifferentialPressureBar, 1e-9)
        assertEquals(4.0, bareDefaults.portInjectorFuelPressureBar, 1e-9)
        val uiDefaults = DualInjectionUiState()
        assertEquals("3.0", uiDefaults.port.oldPressure)
        assertEquals("3.0", uiDefaults.port.newPressure)
        assertEquals("3.0", uiDefaults.split.referencePfiPressure)
        assertEquals("4.0", uiDefaults.split.operatingPfiRailPressure)

        // Pre-existing car.json persisted with 4.0 bar referencePortDifferentialPressureBar must open matched
        // (oldPressure == newPressure == "4.0") so same-pressure injector scaling never introduces -13.4% lean error
        TestCarFixture().use { fxPreExisting ->
            fxPreExisting.openCar(family = EcuPlatform.MED17, carName = "Pre-existing 4-bar Car")
            fxPreExisting.settings.saveDualInjectionSettings(
                DualInjectionSettings(
                    portInjectorFlowRateCcMin = 145.0,
                    portInjectorFuelPressureBar = 4.0,
                    referencePortDifferentialPressureBar = 4.0
                )
            )
            val (scopePre, vmPre) = openDualInjectionVm(fxPreExisting)
            try {
                assertEquals("4.0", vmPre.uiState.value.port.oldPressure)
                assertEquals("4.0", vmPre.uiState.value.port.newPressure, "Pre-existing 4.0 bar car must keep old==new matched")
                vmPre.updatePortNewFlowRate("980")
                vmPre.calculatePortScaling()
                assertEquals(145.0 / 980.0, assertNotNull(vmPre.uiState.value.port.scalingResult).scaleFactor, 1e-6)
            } finally {
                vmPre.close()
                scopePre.close()
            }
        }

        // Profile-less car opened directly in DualInjectionViewModel must inherit 3.0 bar rated / 4.0 bar operating
        TestCarFixture().use { fxBare ->
            fxBare.openCar(family = EcuPlatform.MED17, carName = "Bare MED17")
            val (scopeBare, vmBare) = openDualInjectionVm(fxBare)
            try {
                assertEquals("3.0", vmBare.uiState.value.port.oldPressure)
                assertEquals("3.0", vmBare.uiState.value.port.newPressure)
                assertEquals("3.0", vmBare.uiState.value.split.referencePfiPressure)
                assertEquals("4.0", vmBare.uiState.value.split.operatingPfiRailPressure)
            } finally {
                vmBare.close()
                scopeBare.close()
            }
        }

        // LegacyPreferencesMigration: BOTH missing dualinjection node AND existing dualinjection node without
        // reference_port_differential_pressure key must default to 3.0 bar (while port_fuel_pressure stays 4.0)
        val legacyRoot1 = InMemoryPreferencesFactory().userRoot()
        val legacyBase1 = legacyRoot1.node("data/preferences")
        legacyBase1.node("bin").put("file_path_key", File(dir, "legacy1.bin").absolutePath)
        val snap1 = assertNotNull(LegacyPreferencesMigration.readSnapshot(userRoot = legacyRoot1))
        val migratedDi1 = assertNotNull(snap1.setup.settings).dualInjection
        assertEquals(3.0, migratedDi1.referencePortDifferentialPressureBar, 1e-9)
        assertEquals(4.0, migratedDi1.portInjectorFuelPressureBar, 1e-9)

        val legacyRoot2 = InMemoryPreferencesFactory().userRoot()
        val legacyBase2 = legacyRoot2.node("data/preferences")
        legacyBase2.node("bin").put("file_path_key", File(dir, "legacy2.bin").absolutePath)
        legacyBase2.node("dualinjection").put("port_flow_rate", "145.0")
        val snap2 = assertNotNull(LegacyPreferencesMigration.readSnapshot(userRoot = legacyRoot2))
        val migratedDi2 = assertNotNull(snap2.setup.settings).dualInjection
        assertEquals(3.0, migratedDi2.referencePortDifferentialPressureBar, 1e-9)
        assertEquals(4.0, migratedDi2.portInjectorFuelPressureBar, 1e-9)

        // Headless agent scale_injector omitting old_pressure_bar with new_pressure_bar=3.0 must scale strictly by flow ratio
        MxTAgentEngine(File(dir, "agent-store").apply { mkdirs() }).use { engine ->
            val res = engine.callTool(
                "mxt_calibrate_med17",
                buildJsonObject {
                    put("calculator", "dual_injection")
                    put("sub_action", "scale_injector")
                    put("old_flow_cc", 145.0)
                    put("new_flow_cc", 980.0)
                    put("new_pressure_bar", 3.0)
                }
            )
            assertTrue(res["ok"]!!.jsonPrimitive.boolean, "scale_injector failed: $res")
            assertEquals(145.0 / 980.0, res["scale_factor"]!!.jsonPrimitive.double, 1e-4)
            assertEquals(1.0, res["pressure_correction"]!!.jsonPrimitive.double, 1e-4)
        }

        // Profile-backed car + in-session Port <-> Split sync + non-default rated pressure persistence
        TestCarFixture().use { fx ->
            fx.openCar(family = EcuPlatform.MED17, carName = "RS3 DAZA")
            fx.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T_DAZA.mxtprofile.json")
            val (scope1, vm) = openDualInjectionVm(fx)
            try {
                val initial = vm.uiState.value
                assertEquals("145.0", initial.port.oldFlowRate)
                assertEquals("3.0", initial.port.oldPressure, "Port stock rated pressure must default to 3.0 bar")
                assertEquals("3.0", initial.port.newPressure, "Port new rated pressure must default to 3.0 bar")
                assertEquals("3.0", initial.split.referencePfiPressure, "Split reference PFI delta-P must default to 3.0 bar")
                assertEquals("4.0", initial.split.operatingPfiRailPressure, "Split operating PFI rail pressure must remain 4.0 bar")

                // Scenario A: Stock DAZA preset (145 @ 3.0 bar) -> 980 @ 3.0 bar exact flow ratio
                vm.applyPortPreset(InjectorPresets.DAZA_PFI.flowRateCcPerMin, InjectorPresets.DAZA_PFI.fuelPressureBar)
                vm.updatePortNewFlowRate("980")
                vm.calculatePortScaling()
                val scale = assertNotNull(vm.uiState.value.port.scalingResult)
                assertEquals(145.0 / 980.0, scale.scaleFactor, 1e-6)
                assertEquals(4.0, fx.settings.loadDualInjectionSettings().portInjectorFuelPressureBar, 1e-6)

                // Scenario B: Non-default rated pressure (3.5 bar) must persist AND immediately sync to Split tab in-session
                vm.updatePortOldPressure("3.5")
                vm.updatePortNewPressure("3.5")
                vm.calculatePortScaling()
                assertEquals(3.5, fx.settings.loadDualInjectionSettings().referencePortDifferentialPressureBar, 1e-6)
                assertEquals("3.5", vm.uiState.value.split.referencePfiPressure, "Port rated edit must sync Split tab in-session")
                assertEquals(4.0, fx.settings.loadDualInjectionSettings().portInjectorFuelPressureBar, 1e-6)

                // Scenario C: Split tab edit (ref 3.2 bar, operating 6.0 bar) must sync Port oldPressure+newPressure (since matched) and persist cleanly
                vm.updateSplitPortKrkte("0.08")
                vm.updateSplitDiKrkte("0.0322")
                vm.updateSplitReferencePfiPressure("3.2")
                vm.updateSplitOperatingPfiRailPressure("6.0")
                vm.calculateAtRpm()
                assertEquals("3.2", vm.uiState.value.port.oldPressure, "Split ref ΔP edit must sync Port oldPressure in-session")
                assertEquals("3.2", vm.uiState.value.port.newPressure, "Split ref ΔP edit must keep matched Port newPressure in sync")
            } finally {
                vm.close()
                scope1.close()
            }

            // Re-open DualInjectionViewModel to verify persisted settings stayed cleanly separated
            val (scope2, vm2) = openDualInjectionVm(fx)
            try {
                assertEquals("3.2", vm2.uiState.value.port.oldPressure)
                assertEquals("3.2", vm2.uiState.value.split.referencePfiPressure)
                assertEquals("6.0", vm2.uiState.value.split.operatingPfiRailPressure)
            } finally {
                vm2.close()
                scope2.close()
            }
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `Dual Injection on real 404H DNWA BIN scales 145@3bar to 980@3bar accurately and writes all 21 DS1 plus native KRKATE_PFI slots on disk`(@TempDir dir: File) {
        val xdf = PrivateTestData.file("example/med17/404H/404H_normal.xdf").copyTo(File(dir, "404H_normal.xdf"))
        val bin = PrivateTestData.file("example/med17/404H/MED17_1_62_STOCK.bin").copyTo(File(dir, "404H_stock.bin"))
        TestCarFixture().use { fx ->
            val opened = fx.openCar(
                family = EcuPlatform.MED17,
                bin = bin,
                xdf = xdf,
                carName = "RS3 DNWA",
                openDraft = true,
                awaitParse = true
            )
            fx.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T_DNWA.mxtprofile.json")
            val draftBin = assertNotNull(opened.draft?.binFile)
            val beforeBytes = draftBin.readBytes()
            val (scope, vm) = openDualInjectionVm(fx)
            try {
                assertEquals("3.0", vm.uiState.value.port.oldPressure)
                assertEquals("3.0", vm.uiState.value.port.newPressure)
                vm.updatePortNewFlowRate("980")
                vm.calculatePortScaling()
                val scale = assertNotNull(vm.uiState.value.port.scalingResult)
                assertEquals(145.0 / 980.0, scale.scaleFactor, 1e-6)
                vm.setPortDs1Scope(Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE)
                vm.requestPortDs1Write()
                val pending = vm.uiState.value.pendingWrite as? DualInjectionPendingWrite.PortDs1Batch
                assertNotNull(pending, "Expected PortDs1Batch pending write")
                assertEquals(21, pending.writes.size, "ALL_SWITCH_AND_NATIVE must stage all 21 KRKATE_PFI slots")
                val targetRanges = pending.writes.map { (def, _) ->
                    val z = def.zAxis
                    z.address until (z.address + (z.sizeBits / 8))
                }
                val outcome = vm.confirmWrite()
                assertTrue(outcome is BinWriteOutcome.Success, "404H DNWA 21-slot PFI KRKATE write must succeed: $outcome")

                val afterBytes = draftBin.readBytes()
                assertTrue(
                    targetRanges.all { r -> r.any { afterBytes[it] != beforeBytes[it] } },
                    "All 21 KRKATE_PFI slot byte ranges must update on disk"
                )
                assertTrue(
                    afterBytes.indices.none { off -> afterBytes[off] != beforeBytes[off] && targetRanges.none { off in it } },
                    "21-slot PFI KRKATE write must not modify bytes outside those 21 scalar addresses"
                )
                // Independently verify raw 16-bit LE values on disk equal stock * (145 / 980) (not 4-bar mismatched!)
                val expectedRatio = 145.0 / 980.0
                for ((def, _) in pending.writes) {
                    val addr = def.zAxis.address
                    val rawBefore = (beforeBytes[addr].toInt() and 0xFF) or ((beforeBytes[addr + 1].toInt() and 0xFF) shl 8)
                    val rawAfter = (afterBytes[addr].toInt() and 0xFF) or ((afterBytes[addr + 1].toInt() and 0xFF) shl 8)
                    val expectedRaw = kotlin.math.round(rawBefore * expectedRatio).toInt()
                    assertTrue(
                        abs(rawAfter - expectedRaw) <= 1,
                        "Slot ${def.tableName} at 0x${addr.toString(16)}: expected raw $expectedRaw (~$rawBefore * 145/980), got $rawAfter"
                    )
                }
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    // ── Bug 2a: parseFuelTrimRow InjSys_facPrtnPfiTar precedence + InjSys_facPrtnPfiSpUnlimModNew fallback ──

    @Test
    fun `Fuel Trim parser prefers InjSys_facPrtnPfiTar over Unlim, falls back per row when Tar is blank, and emits NaN when both blank`(@TempDir dir: File) {
        val bothCols = File(dir, "both_pfi_cols.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17
                Time(s),Eng spd(nmot_w)(1/min),Load rel(rl_w)(%),Lambda STFT(frm_w)(-),FT LT(fra_w)(-),Tgt dist fac prop port fuel inj(InjSys_facPrtnPfiTar)(-),New split fac value unlim(InjSys_facPrtnPfiSpUnlimModNew)(-)
                0.0,2500,60,1.01,1.00,0.42,0.18
                0.5,2600,65,1.02,1.00,,0.33
                1.0,2700,70,1.00,1.00,,
                """.trimIndent()
            )
        }
        val parsed = Med17LogParser().parseLogFile(Med17LogParser.LogType.FUEL_TRIM, bothCols)
        val pfi = parsed[Header.PFI_SPLIT_FACTOR_HEADER]!!
        assertEquals(3, pfi.size)
        assertEquals(0.42, pfi[0], 1e-6, "Primary InjSys_facPrtnPfiTar must take precedence when present")
        assertEquals(0.33, pfi[1], 1e-6, "Blank primary cell must fall back per row to Unlim")
        assertTrue(pfi[2].isNaN(), "Both cells blank must emit NaN to preserve row alignment")

        // When NEITHER PFI column exists in a FUEL_TRIM CSV, PFI_SPLIT_FACTOR_HEADER must stay empty (not NaN-filled)
        val noPfiCols = File(dir, "no_pfi_cols.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17
                Time(s),Eng spd(nmot_w)(1/min),Load rel(rl_w)(%),Lambda STFT(frm_w)(-),FT LT(fra_w)(-)
                0.0,2500,60,1.01,1.00
                """.trimIndent()
            )
        }
        val parsedNoPfi = Med17LogParser().parseLogFile(Med17LogParser.LogType.FUEL_TRIM, noPfiCols)
        assertTrue(parsedNoPfi[Header.PFI_SPLIT_FACTOR_HEADER]!!.isEmpty(), "Missing both PFI headers must keep list empty")
    }

    @Test
    @RequiresPrivateTestData
    fun `Fuel Trim parser reads InjSys_facPrtnPfiSpUnlimModNew fallback on real 2026-03-22 DS1 log with exact alignment and values`() {
        val log2026 = PrivateTestData.file("example/med17/logs/2026-03-22_18.13.11_log.csv")
        val parsed = Med17LogParser().parseLogFile(Med17LogParser.LogType.FUEL_TRIM, log2026)
        val rpm = parsed[Header.RPM_COLUMN_HEADER]!!
        val pfiCol = parsed[Header.PFI_SPLIT_FACTOR_HEADER]!!
        assertEquals(rpm.size, pfiCol.size, "PFI column must align 1:1 with RPM rows")

        // Independently read the first positive Unlim value directly from raw CSV text
        val lines = log2026.readLines()
        val headerIdx = lines.indexOfFirst { it.contains("InjSys_facPrtnPfiSpUnlimModNew") }
        val headers = lines[headerIdx].split(",")
        val unlimColIdx = headers.indexOfFirst { it.contains("InjSys_facPrtnPfiSpUnlimModNew") }
        val rawPositives = lines.drop(headerIdx + 1).mapNotNull { line ->
            line.split(",").getOrNull(unlimColIdx)?.trim()?.toDoubleOrNull()?.takeIf { it > 0.0 }
        }
        assertTrue(rawPositives.isNotEmpty())
        val parsedPositives = pfiCol.filter { it.isFinite() && it > 0.0 }
        assertTrue(parsedPositives.isNotEmpty())
        assertEquals(rawPositives.first(), parsedPositives.first(), 1e-6, "Parsed Unlim PFI value must match raw CSV")

        val diag = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(parsed)
        val cellsWithPfi = diag.diagnostics.flatten().count { it.avgPfiSharePercent != null }
        assertTrue(cellsWithPfi > 0, "Fuel Trim diagnostics must populate avgPfiSharePercent on real 2026-03-22 log, got $cellsWithPfi")
    }

    // ── Bug 2b: parseOptimizerRow must NaN-pad fupsrls_w so multi-file Optimizer loads stay row-aligned ──

    @Test
    fun `Med17LogParser parseLogFiles keeps OPTIMIZER fupsrls_w row-aligned with NaN when earlier file lacks it`(@TempDir dir: File) {
        val noFups = File(dir, "01_no_fups.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17
                Time(s),Eng spd(nmot_w)(1/min),Throttle(wdkba)(%DK),WGDC(tvldste_w)(%),Pres atmo(pu_w)(hPa),Pres pre throt(pvdg1_w)(hPa),Pres tgt before throt(pvds_w)(hPa),Load tgt from tq req(rlmds_w)(%),Load rel(rl_w)(%)
                0.0,3000,99.5,50.0,1000,2000,2100,190,185
                0.1,3500,99.5,55.0,1000,2100,2150,195,190
                """.trimIndent()
            )
        }
        val withFups = File(dir, "02_with_fups.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17
                Time(s),Eng spd(nmot_w)(1/min),Throttle(wdkba)(%DK),WGDC(tvldste_w)(%),Pres atmo(pu_w)(hPa),Pres pre throt(pvdg1_w)(hPa),Pres tgt before throt(pvds_w)(hPa),Load tgt from tq req(rlmds_w)(%),Load rel(rl_w)(%),Conv fac pres:load(fupsrls_w)(%/hPa)
                0.0,4000,99.5,60.0,1000,2200,2200,200,198,0.104
                0.1,4500,99.5,62.0,1000,2250,2250,205,202,0.103
                """.trimIndent()
            )
        }
        val parsed = Med17LogParser().parseLogFiles(Med17LogParser.LogType.OPTIMIZER, listOf(noFups, withFups)) { _, _ -> }
        val rpms = parsed[Header.RPM_COLUMN_HEADER]!!
        val fups = parsed[Header.FUPSRLS_HEADER]!!
        assertEquals(4, rpms.size)
        assertEquals(4, fups.size, "fupsrls_w must be NaN-padded to match total Optimizer rows")
        assertTrue(fups[0].isNaN() && fups[1].isNaN(), "Rows from file without fupsrls_w must be NaN, got $fups")
        assertEquals(0.104, fups[2], 1e-6)
        assertEquals(0.103, fups[3], 1e-6)
    }

    // ── Bug 2c: parseLogFiles for FUEL_TRIM and PFI_SPLIT must stay row-aligned across mixed-schema logs ──

    @Test
    fun `Med17LogParser parseLogFiles keeps FUEL_TRIM and PFI_SPLIT optional channels and metadata row-aligned across mixed DS1 schemas`(@TempDir dir: File) {
        val logNewSchema = File(dir, "01_new_schema.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17
                Time(s),Eng spd(nmot_w)(1/min),Load rel(rl_w)(%),Lambda STFT(frm_w)(-),FT LT(longft1_w)(-),New split fac value unlim(InjSys_facPrtnPfiSpUnlimModNew)(-)
                0.0,2500,60,0.95,1.02,0.25
                0.5,2500,60,0.96,1.02,0.25
                """.trimIndent()
            )
        }
        val emptyLog = File(dir, "02_empty.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17
                Time(s),Eng spd(nmot_w)(1/min),Load rel(rl_w)(%),Lambda STFT(frm_w)(-),Tgt dist fac prop port fuel inj(InjSys_facPrtnPfiTar)(-)
                """.trimIndent()
            )
        }
        val logFullSchema = File(dir, "03_full_schema.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17
                Time(s),Eng spd(nmot_w)(1/min),Load rel(rl_w)(%),Lambda STFT(frm_w)(-),FT LT(fra_w)(-),FT LT(longft1_w)(-),Add adap(rka_w)(%),Rel fuel mass(rk_w)(%),Tgt dist fac prop port fuel inj(InjSys_facPrtnPfiTar)(-),Inj puls all(ti_l)(ms)
                1.0,3500,80,1.05,1.08,1.10,1.5,40.0,0.45,4.2
                1.5,3500,80,1.06,1.08,1.10,1.5,40.0,0.45,4.3
                """.trimIndent()
            )
        }

        val progressCalls = mutableListOf<Pair<Int, Int>>()
        val ft = Med17LogParser().parseLogFiles(
            Med17LogParser.LogType.FUEL_TRIM,
            listOf(logNewSchema, emptyLog, logFullSchema)
        ) { c, total -> progressCalls.add(c to total) }

        assertEquals(listOf(1 to 3, 2 to 3, 3 to 3), progressCalls)
        assertEquals(4, ft[Header.RPM_COLUMN_HEADER]!!.size)
        assertEquals(listOf(0.0, 0.5, 1.0, 1.5), ft[Header.TIME_STAMP_COLUMN_HEADER])
        assertEquals(listOf(0.95, 0.96, 1.05, 1.06), ft[Header.STFT_MIXED_COLUMN_HEADER])
        assertEquals(listOf(0.0, 0.0, 2.0, 2.0), ft[Header.SOURCE_FILE_INDEX_HEADER])
        assertEquals(listOf(1.0, 1.0, 0.0, 0.0), ft[Header.LTFT_FROM_LONGFT_HEADER])
        assertEquals(listOf(0.0, 0.0, 1.0, 1.0), ft[Header.RKA_LOGGED_HEADER])
        assertEquals(4, ft[Header.LTFT_COLUMN_HEADER]!!.size)
        assertEquals(1.02, ft[Header.LTFT_COLUMN_HEADER]!![0], 1e-6)
        assertEquals(1.08, ft[Header.LTFT_COLUMN_HEADER]!![2], 1e-6)
        assertTrue(ft[Header.ADDITIVE_ADAPTATION_HEADER]!![0].isNaN())
        assertEquals(1.5, ft[Header.ADDITIVE_ADAPTATION_HEADER]!![2], 1e-6)
        assertTrue(ft[Header.FUEL_MASS_REL_HEADER]!![0].isNaN())
        assertEquals(40.0, ft[Header.FUEL_MASS_REL_HEADER]!![2], 1e-6)
        assertEquals(0.25, ft[Header.PFI_SPLIT_FACTOR_HEADER]!![0], 1e-6)
        assertEquals(0.45, ft[Header.PFI_SPLIT_FACTOR_HEADER]!![2], 1e-6)

        val pfiProgress = mutableListOf<Pair<Int, Int>>()
        val pfi = Med17LogParser().parseLogFiles(
            Med17LogParser.LogType.PFI_SPLIT,
            listOf(logNewSchema, emptyLog, logFullSchema)
        ) { c, total -> pfiProgress.add(c to total) }

        assertEquals(listOf(1 to 3, 2 to 3, 3 to 3), pfiProgress)
        assertEquals(4, pfi[Header.RPM_COLUMN_HEADER]!!.size)
        assertEquals(listOf(0.0, 0.5, 1.0, 1.5), pfi[Header.TIME_STAMP_COLUMN_HEADER])
        assertEquals(listOf(0.25, 0.25, 0.45, 0.45), pfi[Header.PFI_SPLIT_FACTOR_HEADER])
        assertEquals(listOf(60.0, 60.0, 80.0, 80.0), pfi[Header.ENGINE_LOAD_HEADER])
        assertEquals(4, pfi[Header.FUEL_INJECTOR_ON_TIME_HEADER]!!.size)
        assertTrue(pfi[Header.FUEL_INJECTOR_ON_TIME_HEADER]!![0].isNaN())
        assertEquals(4.2, pfi[Header.FUEL_INJECTOR_ON_TIME_HEADER]!![2], 1e-6)
        // Channels absent from EVERY input file must remain empty (not filled with NaN)
        assertTrue(pfi[Header.ETHANOL_CONTENT_HEADER]!!.isEmpty(), "Absent optional PFI channels must stay empty")
    }

    @Test
    @RequiresPrivateTestData
    fun `Med17LogParser parseLogFiles matches FuelTrimAnalyzer mergeAlignedLogs on real 2026-03-22 plus 2025-01-21 DS1 logs`() {
        val log2026 = PrivateTestData.file("example/med17/logs/2026-03-22_18.13.11_log.csv")
        val log2025 = PrivateTestData.file("example/med17/logs/2025-01-21_16.24.32_log(1).csv")

        val direct = Med17LogParser().parseLogFiles(Med17LogParser.LogType.FUEL_TRIM, listOf(log2026, log2025)) { _, _ -> }
        val separate = listOf(
            Med17LogParser().parseLogFile(Med17LogParser.LogType.FUEL_TRIM, log2026),
            Med17LogParser().parseLogFile(Med17LogParser.LogType.FUEL_TRIM, log2025)
        )
        val merged = FuelTrimAnalyzer.mergeAlignedLogs(separate)

        assertEquals(merged[Header.RPM_COLUMN_HEADER]!!.size, direct[Header.RPM_COLUMN_HEADER]!!.size)
        assertEquals(direct[Header.RPM_COLUMN_HEADER]!!.size, direct[Header.LTFT_COLUMN_HEADER]!!.size)
        assertEquals(direct[Header.RPM_COLUMN_HEADER]!!.size, direct[Header.ADDITIVE_ADAPTATION_HEADER]!!.size)
        assertEquals(direct[Header.RPM_COLUMN_HEADER]!!.size, direct[Header.PFI_SPLIT_FACTOR_HEADER]!!.size)
        assertEquals(merged[Header.RKA_LOGGED_HEADER], direct[Header.RKA_LOGGED_HEADER])
        assertEquals(merged[Header.SOURCE_FILE_INDEX_HEADER], direct[Header.SOURCE_FILE_INDEX_HEADER])

        val directDiag = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(direct)
        val mergedDiag = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(merged)
        assertTrue(directDiag.binsWithData > 10, "Merged real logs must populate >10 bins, got ${directDiag.binsWithData}")
        assertEquals(mergedDiag.binsWithData, directDiag.binsWithData)
        assertEquals(mergedDiag.binsRejected, directDiag.binsRejected)
        for (r in mergedDiag.corrections.indices) {
            for (c in mergedDiag.corrections[r].indices) {
                assertEquals(mergedDiag.corrections[r][c], directDiag.corrections[r][c], 1e-6)
                assertEquals(
                    mergedDiag.diagnostics[r][c].avgPfiSharePercent,
                    directDiag.diagnostics[r][c].avgPfiSharePercent
                )
            }
        }
    }

    // ── Bug 3: Agent reverse_pfi_split must build Z-only PFI share write (matching UI) ──

    @Test
    @RequiresPrivateTestData
    fun `Agent med17 reverse_pfi_split builds Z-only PFI share write matching calculated shares and leaves shared axes byte-identical on real 404E BIN`(@TempDir dir: File) {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf").copyTo(File(dir, "404E_normal.xdf"))
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin").copyTo(File(dir, "404E_stock.bin"))
        val storeDir = File(dir, "store").apply { mkdirs() }

        MxTAgentEngine(storeDir).use { engine ->
            val loadRes = engine.callTool(
                "mxt_load_ecu",
                buildJsonObject {
                    put("platform", "MED17")
                    put("definition_path", xdf.absolutePath)
                    put("bin_path", bin.absolutePath)
                }
            )
            assertTrue(loadRes["ok"]!!.jsonPrimitive.boolean, "mxt_load_ecu must succeed: $loadRes")

            val dryRes = engine.callTool(
                "mxt_calibrate_med17",
                buildJsonObject {
                    put("calculator", "dual_injection")
                    put("sub_action", "reverse_pfi_split")
                    put("krkte_pfi", 0.08)
                    put("krkte_gdi", 0.0322)
                    put("target_di_ms", 5.0)
                    put("map_switch", 0)
                    put("ethanol_pct", 0.0)
                    put("dry_run", true)
                }
            )
            assertTrue(dryRes["ok"]!!.jsonPrimitive.boolean, "reverse_pfi_split dry_run must succeed: $dryRes")

            val proposed = assertNotNull(engine.pendingProposals["PFI_SPLIT_WARM"])
            assertTrue(
                proposed.second.xAxis.isEmpty() && proposed.second.yAxis.isEmpty(),
                "Agent reverse_pfi_split must write Z-only (empty xAxis/yAxis) so shared PFI axes are never touched"
            )
            val stockBefore = engine.mapList.first { it.first.zAxis.address == proposed.first.zAxis.address }.second
            val zDiffCount = proposed.second.zAxis.indices.sumOf { r ->
                proposed.second.zAxis[r].indices.count { c ->
                    abs(proposed.second.zAxis[r][c] - stockBefore.zAxis[r][c]) > 1e-4
                }
            }
            assertTrue(zDiffCount > 0, "Proposed PFI split Z must carry newly calculated shares, not stock values")

            // Apply to standalone draft and verify ONLY Z bytes changed on disk (X and Y axis bytes untouched)
            val draftRes = engine.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })
            assertTrue(draftRes["ok"]!!.jsonPrimitive.boolean, "create_draft must succeed: $draftRes")
            val draftBin = assertNotNull(engine.writableDraftBin())
            val beforeBytes = draftBin.readBytes()

            val applyRes = engine.callTool(
                "mxt_calibrate_med17",
                buildJsonObject {
                    put("calculator", "dual_injection")
                    put("sub_action", "reverse_pfi_split")
                    put("krkte_pfi", 0.08)
                    put("krkte_gdi", 0.0322)
                    put("target_di_ms", 5.0)
                    put("map_switch", 0)
                    put("ethanol_pct", 0.0)
                    put("apply_to_draft", true)
                }
            )
            assertTrue(applyRes["ok"]!!.jsonPrimitive.boolean, "reverse_pfi_split apply must succeed: $applyRes")
            val afterBytes = draftBin.readBytes()
            val z = proposed.first.zAxis
            val zRange = z.address until (z.address + maxOf(z.rowCount, 1) * maxOf(z.columnCount, 1) * (z.sizeBits / 8))
            assertTrue(zRange.any { afterBytes[it] != beforeBytes[it] }, "PFI Z-region bytes must update on disk")
            assertTrue(
                afterBytes.indices.none { off -> afterBytes[off] != beforeBytes[off] && off !in zRange },
                "Agent reverse_pfi_split must not modify bytes outside target PFI Z-region"
            )
            // Verify target is Gasoline 0 warm map and high-load share matches independent formula:
            // At target_di_ms=5.0, krkte_gdi=0.0322, lambda=0.80, load=250%:
            // di_only_ms = 0.0322 * 250 / 0.80 = 10.0625 ms -> required PFI share = 1 - 5.0/10.0625 = 0.5031 (50.31%)
            assertTrue(
                proposed.first.tableName.contains("Gasoline 0", ignoreCase = true),
                "map_switch=0, ethanol_pct=0.0 must target Gasoline 0 warm map, got ${proposed.first.tableName}"
            )
            val reparsed = BinParser.parseToList(FileInputStream(draftBin), listOf(proposed.first)).single().second
            val topLoadVal = reparsed.zAxis.last().last()
            assertTrue(
                topLoadVal in 0.40..0.75,
                "High-load written PFI share must reflect ~50% analytical calculation (not 0 or inverted), got $topLoadVal"
            )
        }
    }

    // ── Bug 4: PidGainOptimizer upper encodable ceiling (327.675 default on MED17 + explicit XDF encodableRange) ──

    private fun buildOvershootPull(): List<OptimizerCalculator.WotLogEntry> = List(20) { i ->
        OptimizerCalculator.WotLogEntry(
            rpm = 3500.0 + i * 25.0,
            requestedLoad = 220.0,
            actualLoad = 215.0,
            requestedMap = 2400.0,
            actualMap = if (i < 5) 2100.0 + i * 60.0 else 2550.0,
            barometricPressure = 1000.0,
            wgdc = 65.0,
            throttleAngle = 99.0,
            timestampSec = i * 0.05
        )
    }

    private fun buildSlowSpoolPull(): List<OptimizerCalculator.WotLogEntry> = List(20) { i ->
        OptimizerCalculator.WotLogEntry(
            rpm = 3500.0 + i * 25.0,
            requestedLoad = 220.0,
            actualLoad = 175.0,
            requestedMap = 2500.0,
            actualMap = 2100.0,
            barometricPressure = 1000.0,
            wgdc = 70.0,
            throttleAngle = 99.0,
            timestampSec = i * 0.05
        )
    }

    @Test
    fun `PidGainOptimizer clamps MED17 default 327_675 AND explicit caller maxEncodableQ0_Q1_Q2 across MED17 and ME7 without under-clamping`() {
        val xLde = arrayOf(50.0, 100.0, 200.0, 400.0)
        val yRpm = arrayOf(2000.0, 3500.0, 5000.0, 6500.0)
        val q0 = Map3d(xLde, yRpm, Array(4) { Array(4) { 120.0 } })
        val q1 = Map3d(xLde, yRpm, Array(4) { Array(4) { 30.0 } })
        val q2 = Map3d(xLde, yRpm, Array(4) { Array(4) { 300.0 } })
        val imx = Map3d(arrayOf(500.0, 1500.0), yRpm, Array(4) { Array(2) { 80.0 } })

        // 1. Default MED17 327.675 ceiling on overshoot pull: touched D cells must INCREASE and hit exact 327.675
        val med17Default = assertNotNull(
            PidGainOptimizer.optimize(
                pulls = listOf(buildOvershootPull()),
                kfldrq0 = q0,
                kfldrq1 = q1,
                kfldrq2 = q2,
                kfldrl = null,
                kfldimx = imx,
                platform = EcuPlatform.MED17
            )
        )
        val q2Default = assertNotNull(med17Default.suggestedKfldrq2)
        val defaultMax = q2Default.zAxis.maxOf { it.max() }
        val defaultMin = q2Default.zAxis.minOf { it.min() }
        assertEquals(327.675, defaultMax, 1e-6, "Overshoot Q2 cell must clamp tightly to MED17 16-bit max 327.675")
        assertTrue(defaultMin >= 300.0 - 1e-9, "Overshoot Q2 cells must not decrease below baseline 300.0")

        // 2. Explicit maxEncodableQ2 (310.0 < 327.675) overrides defaultMaxPidGain on MED17
        val med17Explicit = assertNotNull(
            PidGainOptimizer.optimize(
                pulls = listOf(buildOvershootPull()),
                kfldrq0 = q0,
                kfldrq1 = q1,
                kfldrq2 = q2,
                kfldrl = null,
                kfldimx = imx,
                platform = EcuPlatform.MED17,
                maxEncodableQ2 = 310.0
            )
        )
        val q2Explicit = assertNotNull(med17Explicit.suggestedKfldrq2)
        assertEquals(310.0, q2Explicit.zAxis.maxOf { it.max() }, 1e-6, "Explicit maxEncodableQ2 must take precedence over defaultMaxPidGain")

        // 3. Explicit maxEncodableQ0 & maxEncodableQ1 on slow-spool pull (both MED17 and ME7 where defaultMaxPidGain == null)
        val slowPull = listOf(buildSlowSpoolPull())
        val me7Explicit = assertNotNull(
            PidGainOptimizer.optimize(
                pulls = slowPull,
                kfldrq0 = q0,
                kfldrq1 = q1,
                kfldrq2 = q2,
                kfldrl = null,
                kfldimx = imx,
                platform = EcuPlatform.ME7,
                maxEncodableQ0 = 124.0,
                maxEncodableQ1 = 31.0
            )
        )
        val q0Me7 = assertNotNull(me7Explicit.suggestedKfldrq0)
        val q1Me7 = assertNotNull(me7Explicit.suggestedKfldrq1)
        assertEquals(124.0, q0Me7.zAxis.maxOf { it.max() }, 1e-6, "Explicit maxEncodableQ0 must clamp P-gain")
        assertEquals(31.0, q1Me7.zAxis.maxOf { it.max() }, 1e-6, "Explicit maxEncodableQ1 must clamp I-gain")

        // 4. Heuristic defaultMaxPidGain fallback must NEVER slash a cell that already holds > 327.675 (e.g. 32-bit float XDF)
        val q0FloatHigh = Map3d(xLde, yRpm, Array(4) { Array(4) { 400.0 } })
        val floatFallback = assertNotNull(
            PidGainOptimizer.optimize(
                pulls = slowPull,
                kfldrq0 = q0FloatHigh,
                kfldrq1 = q1,
                kfldrq2 = q2,
                kfldrl = null,
                kfldimx = imx,
                platform = EcuPlatform.MED17,
                maxEncodableQ0 = null
            )
        )
        val q0FloatMin = (floatFallback.suggestedKfldrq0 ?: q0FloatHigh).zAxis.minOf { it.min() }
        assertTrue(q0FloatMin >= 400.0 - 1e-9, "Fallback defaultMaxPidGain must never slash sluggish cell > 327.675 downward, got $q0FloatMin")
    }

    @Test
    fun `Adapter, OptimizerViewModel, and LdrpidViewModel forward XDF encodableRange ceilings for KFLDRQ0_Q1_Q2`(@TempDir tmp: File) = runTest {
        val xLde = arrayOf(50.0, 100.0, 200.0, 400.0)
        val yRpm = arrayOf(2000.0, 3500.0, 5000.0, 6500.0)
        val dutyAxis = arrayOf(20.0, 40.0, 60.0, 80.0)
        val pressAxis = arrayOf(500.0, 1000.0, 1500.0, 2000.0)
        val q0Map = Map3d(xLde, yRpm, Array(4) { Array(4) { 120.0 } })
        val q1Map = Map3d(xLde, yRpm, Array(4) { Array(4) { 30.0 } })
        val q2Map = Map3d(xLde, yRpm, Array(4) { Array(4) { 300.0 } })
        val drlMap = Map3d(dutyAxis, yRpm, Array(4) { Array(4) { c -> dutyAxis[c] } })
        val imxMap = Map3d(pressAxis, yRpm, Array(4) { Array(4) { 85.0 } })

        val overshootPull = buildOvershootPull()
        val me7LogValues = mapOf(
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to overshootPull.map { it.timestampSec ?: 0.0 },
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to overshootPull.map { it.rpm },
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to overshootPull.map { it.throttleAngle },
            Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to overshootPull.map { it.wgdc },
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to overshootPull.map { it.barometricPressure },
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to overshootPull.map { it.actualMap },
            Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER to overshootPull.map { it.requestedMap },
            Me7LogFileContract.Header.REQUESTED_LOAD_HEADER to overshootPull.map { it.requestedLoad },
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to overshootPull.map { it.actualLoad }
        )

        // 1. Med17OptimizerAdapter forwards kfldrq0, kfldrq1, AND kfldrq2MaxEncodable
        val med17AdapterRes = assertNotNull(
            EcuModules.forPlatform(EcuPlatform.MED17).optimizer.analyze(
                EcuOptimizerAdapter.AnalysisRequest(
                    values = me7LogValues,
                    kfldrlMap = drlMap,
                    kfldimxMap = imxMap,
                    kfldrq0Map = q0Map,
                    kfldrq1Map = q1Map,
                    kfldrq2Map = q2Map,
                    kfldrq2MaxEncodable = 312.0
                )
            )
        )
        assertEquals(
            312.0,
            med17AdapterRes.pidOptimization!!.suggestedKfldrq2!!.zAxis.maxOf { it.max() },
            1e-6,
            "Med17OptimizerAdapter must forward kfldrq2MaxEncodable"
        )

        // 2. StaticVeOptimizerPipeline (ME7) AND Med17OptimizerAdapter forward ALL THREE (Q0, Q1, Q2)
        val slowPull = buildSlowSpoolPull()
        val slowMe7Values = mapOf(
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to slowPull.map { it.timestampSec ?: 0.0 },
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to slowPull.map { it.rpm },
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to slowPull.map { it.throttleAngle },
            Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to slowPull.map { it.wgdc },
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to slowPull.map { it.barometricPressure },
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to slowPull.map { it.actualMap },
            Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER to slowPull.map { it.requestedMap },
            Me7LogFileContract.Header.REQUESTED_LOAD_HEADER to slowPull.map { it.requestedLoad },
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to slowPull.map { it.actualLoad }
        )
        val med17SlowRes = assertNotNull(
            EcuModules.forPlatform(EcuPlatform.MED17).optimizer.analyze(
                EcuOptimizerAdapter.AnalysisRequest(
                    values = slowMe7Values,
                    kfldrlMap = drlMap,
                    kfldimxMap = imxMap,
                    kfldrq0Map = q0Map,
                    kfldrq1Map = q1Map,
                    kfldrq2Map = q2Map,
                    kfldrq0MaxEncodable = 123.0,
                    kfldrq1MaxEncodable = 30.8
                )
            )
        )
        assertEquals(123.0, med17SlowRes.pidOptimization!!.suggestedKfldrq0!!.zAxis.maxOf { it.max() }, 1e-6, "Med17OptimizerAdapter Q0 cap")
        assertEquals(30.8, med17SlowRes.pidOptimization!!.suggestedKfldrq1!!.zAxis.maxOf { it.max() }, 1e-6, "Med17OptimizerAdapter Q1 cap")

        val me7AdapterRes = assertNotNull(
            EcuModules.forPlatform(EcuPlatform.ME7).optimizer.analyze(
                EcuOptimizerAdapter.AnalysisRequest(
                    values = slowMe7Values,
                    kfldrlMap = drlMap,
                    kfldimxMap = imxMap,
                    kfldrq0Map = q0Map,
                    kfldrq1Map = q1Map,
                    kfldrq2Map = q2Map,
                    kfldrq0MaxEncodable = 123.0,
                    kfldrq1MaxEncodable = 30.8
                )
            )
        )
        assertEquals(123.0, me7AdapterRes.pidOptimization!!.suggestedKfldrq0!!.zAxis.maxOf { it.max() }, 1e-6)
        assertEquals(30.8, me7AdapterRes.pidOptimization!!.suggestedKfldrq1!!.zAxis.maxOf { it.max() }, 1e-6)

        val q2Me7 = Map3d(xLde, yRpm, Array(4) { Array(4) { 50.0 } })
        val me7OvershootRes = assertNotNull(
            EcuModules.forPlatform(EcuPlatform.ME7).optimizer.analyze(
                EcuOptimizerAdapter.AnalysisRequest(
                    values = me7LogValues,
                    kfldrlMap = drlMap,
                    kfldimxMap = imxMap,
                    kfldrq0Map = q0Map,
                    kfldrq1Map = q1Map,
                    kfldrq2Map = q2Me7,
                    kfldrq2MaxEncodable = 52.0
                )
            )
        )
        assertEquals(52.0, me7OvershootRes.pidOptimization!!.suggestedKfldrq2!!.zAxis.maxOf { it.max() }, 1e-6, "StaticVeOptimizerPipeline Q2 cap")

        // 3. OptimizerViewModel and LdrpidViewModel derive q0/q1/q2MaxEncodable from BinWriteGateway.encodableRange
        val binFile = File(tmp, "med17.bin").apply { writeBytes(ByteArray(64)) }
        val logFile = File(tmp, "pull.csv").apply { writeText("rpm\n3500\n") }
        val logSlow = File(tmp, "slow.csv").apply { writeText("rpm\n3500\n") }
        val drlDef = fakeTableDef("KFLDRL", description = "KFLDRL ", unit = "%", rows = 4, cols = 4, zAddress = 0x100)
        val imxDef = fakeTableDef("KFLDIMX", description = "KFLDIMX ", unit = "%", rows = 4, cols = 4, zAddress = 0x200)
        val q0Def = fakeTableDef("KFLDRQ0", description = "KFLDRQ0 ", unit = "%", rows = 4, cols = 4, zAddress = 0x300)
        val q1Def = fakeTableDef("KFLDRQ1", description = "KFLDRQ1 ", unit = "%", rows = 4, cols = 4, zAddress = 0x400)
        val q2Def = fakeTableDef("KFLDRQ2", description = "KFLDRQ2 ", unit = "%", rows = 4, cols = 4, zAddress = 0x500)

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(drlDef to drlMap, imxDef to imxMap, q0Def to q0Map, q1Def to q1Map, q2Def to q2Map),
                tableDefinitions = listOf(drlDef, imxDef, q0Def, q1Def, q2Def),
                binFile = binFile,
                mapSource = binFile
            )
        ).apply {
            assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drlMap)
            assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imxMap)
            assignSlot(CalibrationMapSlot.KFLDRQ0, q0Def to q0Map)
            assignSlot(CalibrationMapSlot.KFLDRQ1, q1Def to q1Map)
            assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2Map)
        }
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft("c1", 1, 0, binFile, Instant.EPOCH))
        ).apply {
            encodableRangeResolver = { axis ->
                when (axis.address) {
                    0x300 -> 0.0..123.0
                    0x400 -> 0.0..30.8
                    0x500 -> 0.0..309.0
                    else -> 0.0..327.675
                }
            }
        }
        val logsRepo = FakeLogSessionRepository().apply {
            nextOptimizerLogs = EcuLogAdapter.ParsedOptimizerLogs(me7FormatValues = me7LogValues)
            nextLdrpidLogs = EcuLogAdapter.ParsedLdrpidLogs(me7FormatValues = me7LogValues)
        }
        val ws = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(openCarId = "c1", openCarFamily = EcuPlatform.MED17, binFile = binFile)
        )
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler)),
                    calibration = cal,
                    binWriter = writer,
                    settings = FakeCarSettingsRepository(),
                    workspace = ws,
                    logsFactory = { logsRepo }
                )
            )
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "pid-cap-vm")
            val optVm = scope.get<OptimizerViewModel> { parametersOf(ctx) }
            val ldrVm = scope.get<LdrpidViewModel> { parametersOf(ctx) }

            optVm.onToolLogsChanged(OptimizerToolLogsInput("rev0:pull.csv", listOf(logFile), "1 log"))
            ldrVm.onToolLogsChanged("rev0:pull.csv", listOf(logFile), "1 log", hasLogs = true)
            advanceUntilIdle()

            val optQ2 = assertNotNull(optVm.uiState.value.result?.pidOptimization?.suggestedKfldrq2)
            assertEquals(309.0, optQ2.zAxis.maxOf { it.max() }, 1e-6, "OptimizerViewModel must pass encodableRange(KFLDRQ2) ceiling 309.0")
            val ldrQ2 = assertNotNull(ldrVm.uiState.value.pidOptimization?.suggestedKfldrq2)
            assertEquals(309.0, ldrQ2.zAxis.maxOf { it.max() }, 1e-6, "LdrpidViewModel must pass encodableRange(KFLDRQ2) ceiling 309.0")

            // Switch to slow-spool logs to verify Q0 (123.0) and Q1 (30.8) encodableRange forwarding in both ViewModels
            logsRepo.nextOptimizerLogs = EcuLogAdapter.ParsedOptimizerLogs(me7FormatValues = slowMe7Values)
            logsRepo.nextLdrpidLogs = EcuLogAdapter.ParsedLdrpidLogs(me7FormatValues = slowMe7Values)
            optVm.onToolLogsChanged(OptimizerToolLogsInput("rev0:slow.csv", listOf(logSlow), "1 slow log"))
            ldrVm.onToolLogsChanged("rev0:slow.csv", listOf(logSlow), "1 slow log", hasLogs = true)
            advanceUntilIdle()

            assertEquals(123.0, optVm.uiState.value.result!!.pidOptimization!!.suggestedKfldrq0!!.zAxis.maxOf { it.max() }, 1e-6)
            assertEquals(30.8, optVm.uiState.value.result!!.pidOptimization!!.suggestedKfldrq1!!.zAxis.maxOf { it.max() }, 1e-6)
            assertEquals(123.0, ldrVm.uiState.value.pidOptimization!!.suggestedKfldrq0!!.zAxis.maxOf { it.max() }, 1e-6)
            assertEquals(30.8, ldrVm.uiState.value.pidOptimization!!.suggestedKfldrq1!!.zAxis.maxOf { it.max() }, 1e-6)
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `MxTAgentEngine findMap prefers exact description and word-boundary Bosch symbol prefix, and AgentOptimizerRunner forwards narrow XDF encodableRange`(@TempDir tmp: File) {
        val storeDir = File(tmp, "agent-findmap").apply { mkdirs() }
        MxTAgentEngine(storeDir).use { engine ->
            val dummy = Map3d(arrayOf(100.0, 200.0), arrayOf(2000.0, 4000.0), Array(2) { Array(2) { 10.0 } })
            val cwldimx = fakeTableDef("Code word for application procedure KFLDIMX / KFLDIOPU", description = "CWLDIMX", rows = 1, cols = 1)
            val kfldimxReal = fakeTableDef("LDR I controller limitation map", description = "KFLDIMX plsolr_w(hPa) vs nmot_w", rows = 2, cols = 2)
            val kfldrl2 = fakeTableDef("Alt boost linearization", description = "KFLDRL2 ldtvr_w vs nmot_w", rows = 2, cols = 2)
            val kfldrlAlt = fakeTableDef("Alt boost linearization 2", description = "KFLDRL_ALT ldtvr_w vs nmot_w", rows = 2, cols = 2)
            val kfldrlReal = fakeTableDef("KF to linearize boost pressure", description = "KFLDRL ldtvr_w vs nmot_w", rows = 2, cols = 2)
            val q0Exact = fakeTableDef("P gain exact", description = "  KFLDRQ0  ", rows = 2, cols = 2)
            val q0Prefix = fakeTableDef("P gain later", description = "KFLDRQ0 lde vs nmot", rows = 2, cols = 2)

            engine.mapList = listOf(
                cwldimx to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0))),
                kfldimxReal to dummy,
                kfldrl2 to dummy,
                kfldrlAlt to dummy,
                kfldrlReal to dummy,
                q0Prefix to dummy,
                q0Exact to dummy
            )

            assertEquals(kfldimxReal.tableName, engine.findMap("KFLDIMX")?.first?.tableName, "Must skip CWLDIMX scalar whose name contains KFLDIMX")
            assertEquals(kfldrlReal.tableName, engine.findMap("KFLDRL")?.first?.tableName, "Must respect word boundary and skip KFLDRL2 / KFLDRL_ALT")
            assertEquals(q0Exact.tableName, engine.findMap("KFLDRQ0")?.first?.tableName, "Must prefer exact trimmed tableDescription match")

            // Verify AgentOptimizerRunner forwards a narrow XDF encodableRange (8-bit X*1.2 -> max 306.0 < 327.675) to PidGainOptimizer
            val xLde = arrayOf(50.0, 100.0, 200.0, 400.0)
            val yRpm = arrayOf(2000.0, 3500.0, 5000.0, 6500.0)
            val duty = arrayOf(20.0, 40.0, 60.0, 80.0)
            val press = arrayOf(500.0, 1000.0, 1500.0, 2000.0)
            val drlDef = fakeTableDef("KFLDRL", description = "KFLDRL ", rows = 4, cols = 4, zAddress = 0x00)
            val imxDef = fakeTableDef("KFLDIMX", description = "KFLDIMX ", rows = 4, cols = 4, zAddress = 0x20)
            fun narrowDef(name: String, addr: Int, eq: String) = TableDefinition(
                tableName = name,
                tableDescription = "$name ",
                xAxis = AxisDefinition("x", 0, 16, 4, 16, 1, 4, "hPa", "X", "X", emptyList()),
                yAxis = AxisDefinition("y", 0, 16, 4, 16, 4, 1, "rpm", "X", "X", emptyList()),
                zAxis = AxisDefinition("z", 0, addr, 16, 8, 4, 4, "%", eq, "X", emptyList())
            )
            val q0Def = narrowDef("KFLDRQ0", 0x40, "X*0.5")  // 8-bit max = 255 * 0.5 = 127.5
            val q1Def = narrowDef("KFLDRQ1", 0x60, "X*0.125") // 8-bit max = 255 * 0.125 = 31.875
            val q2Def = narrowDef("KFLDRQ2", 0x80, "X*1.2")  // 8-bit max = 255 * 1.2 = 306.0 (< 327.675!)

            val binFile = File(tmp, "narrow_pid.bin").apply { writeBytes(ByteArray(512)) }
            val pullCsv = File(tmp, "overshoot.csv").apply {
                val rows = buildOvershootPull().joinToString("\n") { e ->
                    "${e.timestampSec},${e.rpm},${e.throttleAngle},${e.wgdc},${e.barometricPressure},${e.actualMap},${e.requestedMap},${e.requestedLoad},${e.actualLoad}"
                }
                writeText(
                    "DS1 firmware:test,MED17\n" +
                        "Time(s),Eng spd(nmot_w)(1/min),Throttle(wdkba)(%DK),WGDC(tvldste_w)(%),Pres atmo(pu_w)(hPa),Pres pre throt(pvdg1_w)(hPa),Pres tgt before throt(pvds_w)(hPa),Load tgt from tq req(rlmds_w)(%),Load rel(rl_w)(%)\n" +
                        rows + "\n"
                )
            }
            engine.platform = EcuPlatform.MED17
            engine.activeBinFile = binFile
            engine.tableDefs = listOf(drlDef, imxDef, q0Def, q1Def, q2Def)
            engine.mapList = listOf(
                drlDef to Map3d(duty, yRpm, Array(4) { Array(4) { c -> duty[c] } }),
                imxDef to Map3d(press, yRpm, Array(4) { Array(4) { 85.0 } }),
                q0Def to Map3d(xLde, yRpm, Array(4) { Array(4) { 120.0 } }),
                q1Def to Map3d(xLde, yRpm, Array(4) { Array(4) { 30.0 } }),
                q2Def to Map3d(xLde, yRpm, Array(4) { Array(4) { 300.0 } })
            )
            assertTrue(engine.callTool("mxt_logs", buildJsonObject { put("action", "load"); put("path", pullCsv.absolutePath) })["ok"]!!.jsonPrimitive.boolean)
            val optRes = engine.callTool("mxt_optimize", buildJsonObject { put("dry_run", true) })
            assertTrue(optRes["ok"]!!.jsonPrimitive.boolean, "AgentOptimizerRunner narrow XDF dry_run failed: $optRes")
            val q2Prop = assertNotNull(engine.pendingProposals["KFLDRQ2"], "AgentOptimizerRunner must expose KFLDRQ2 proposal")
            assertEquals(306.0, q2Prop.second.zAxis.maxOf { it.max() }, 1e-6, "AgentOptimizerRunner must clamp KFLDRQ2 to narrow XDF encodableRange 306.0")
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `Optimizer PidGainOptimizer suggestions from real 2023-05-19 DS1 log write cleanly to real 404E BIN via both direct and AgentOptimizerRunner paths`(@TempDir dir: File) {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val tmpBin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin").copyTo(File(dir, "404e_pid.bin"))
        val log = PrivateTestData.file("example/med17/logs/2023-05-19_21.31.12_log.csv")

        val defs = XdfParser.parseToList(FileInputStream(xdf)).second
        val maps = BinParser.parseToList(FileInputStream(tmpBin), defs)
        val drl = maps.first { it.first.tableDescription.startsWith("KFLDRL ") }
        val imx = maps.first { it.first.tableDescription.startsWith("KFLDIMX ") }
        val q0 = maps.first { it.first.tableDescription.startsWith("KFLDRQ0 ") }
        val q1 = maps.first { it.first.tableDescription.startsWith("KFLDRQ1 ") }
        val q2 = maps.first { it.first.tableDescription.startsWith("KFLDRQ2 ") }
        val iop = maps.first { it.first.tableName == "Opt eng tq" }.second
        val irl = maps.first { it.first.tableName == "Tgt filling" }.second

        val parsed = EcuModules.forPlatform(EcuPlatform.MED17).logs
            .parseOptimizerLogs(listOf(log), log.name, 80.0, { _, _ -> }, data.contract.LogHeaderConfig())
        val optRes = OptimizerCalculator.analyzeMed17(
            values = parsed.me7FormatValues,
            kfldrlMap = drl.second,
            kfldimxMap = imx.second,
            kfmiopMap = iop,
            kfmirlMap = irl,
            kfldrq0Map = q0.second,
            kfldrq1Map = q1.second,
            kfldrq2Map = q2.second,
            fupsrlsValues = parsed.rawMed17Values?.get(Header.FUPSRLS_HEADER),
            rawMed17Values = parsed.rawMed17Values
        )
        val pidOpt = assertNotNull(optRes.pidOptimization)
        val q2Suggested = assertNotNull(pidOpt.suggestedKfldrq2, "Real 2023-05-19 log must produce KFLDRQ2 suggestion")
        assertTrue(q2Suggested.zAxis.maxOf { it.max() } <= 327.675 + 1e-9)

        val beforeBytes = tmpBin.readBytes()
        val writes = buildList {
            pidOpt.suggestedKfldrq0?.let { add(q0.first to Map3d(emptyArray(), emptyArray(), it.zAxis)) }
            pidOpt.suggestedKfldrq1?.let { add(q1.first to Map3d(emptyArray(), emptyArray(), it.zAxis)) }
            add(q2.first to Map3d(emptyArray(), emptyArray(), q2Suggested.zAxis))
        }
        data.writer.BinWriter.writeBatch(tmpBin, writes)
        val afterBytes = tmpBin.readBytes()
        val allowedRanges = writes.map { (d, _) ->
            val z = d.zAxis
            z.address until (z.address + z.rowCount * z.columnCount * (z.sizeBits / 8))
        }
        val q2Z = q2.first.zAxis
        val q2Range = q2Z.address until (q2Z.address + q2Z.rowCount * q2Z.columnCount * (q2Z.sizeBits / 8))
        assertTrue(q2Range.any { afterBytes[it] != beforeBytes[it] }, "KFLDRQ2 bytes must update on disk")
        assertTrue(
            afterBytes.indices.none { off -> afterBytes[off] != beforeBytes[off] && allowedRanges.none { off in it } },
            "PID write must not modify bytes outside KFLDRQ0/Q1/Q2 Z-regions"
        )
        // Saturated KFLDRQ2 cells clamped to 327.675 must encode as raw 0xFFFF (65535 * 0.005) on disk
        val hasMaxRawWord = (0 until q2Z.rowCount * q2Z.columnCount).any { i ->
            val off = q2Z.address + i * 2
            (afterBytes[off].toInt() and 0xFF) == 0xFF && (afterBytes[off + 1].toInt() and 0xFF) == 0xFF
        }
        assertTrue(hasMaxRawWord, "Clamped 327.675 KFLDRQ2 cell must write exact 0xFFFF raw 16-bit word on disk")
        val reparsedQ2 = BinParser.parseToList(FileInputStream(tmpBin), listOf(q2.first)).single().second
        assertEquals(327.675, reparsedQ2.zAxis.maxOf { it.max() }, 1e-6)

        // Also exercise AgentOptimizerRunner (`mxt_optimize`) end-to-end on real 404E + real 2023-05-19 log
        val agentStore = File(dir, "agent-opt-store").apply { mkdirs() }
        val agentBin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin").copyTo(File(dir, "404e_agent.bin"))
        MxTAgentEngine(agentStore).use { engine ->
            assertTrue(
                engine.callTool(
                    "mxt_load_ecu",
                    buildJsonObject {
                        put("platform", "MED17")
                        put("definition_path", xdf.absolutePath)
                        put("bin_path", agentBin.absolutePath)
                    }
                )["ok"]!!.jsonPrimitive.boolean
            )
            assertTrue(
                engine.callTool(
                    "mxt_logs",
                    buildJsonObject {
                        put("action", "load")
                        put("path", log.absolutePath)
                    }
                )["ok"]!!.jsonPrimitive.boolean
            )
            val optToolRes = engine.callTool("mxt_optimize", buildJsonObject { put("dry_run", true) })
            assertTrue(optToolRes["ok"]!!.jsonPrimitive.boolean, "mxt_optimize dry_run on real 404E+log must pass round-trip check: $optToolRes")
        }
    }

    // ── Bug 5: KfmiopViewModel clears writeOutcome on every user edit and on BIN/map/profile switch ──

    @Test
    fun `KfmiopViewModel clears writeOutcome on every user edit and on map or profile switch so subsequent writeRefusal is never masked`(@TempDir tmp: File) = runTest {
        val binA = File(tmp, "a.bin").apply { writeBytes(ByteArray(64)) }
        val binB = File(tmp, "b.bin").apply { writeBytes(ByteArray(64)) }

        val loadAxis = arrayOf(30.0, 100.0, 180.0, 250.0)
        val rpmAxis = arrayOf(1000.0, 2500.0, 4500.0, 6500.0)
        val zData = Array(4) { r -> Array(4) { c -> 15.0 + c * 25.0 + r * 0.5 } }
        val kfmiopDef = fakeTableDef("Opt eng tq", description = "KFLMIOP", unit = "%", rows = 4, cols = 4, zAddress = 0x10)
        val kfmiopMap = Map3d(loadAxis, rpmAxis, zData)
        val mdnormDef = TableDefinition(
            tableName = "Max indexed eng tq for tq normalization",
            tableDescription = "MDNORM Nm",
            xAxis = null,
            yAxis = null,
            zAxis = AxisDefinition(
                id = "z", type = 0, address = 0x30, indexCount = 1, sizeBits = 8,
                rowCount = 1, columnCount = 1, unit = "Nm", equation = "X*10.0", varId = "X", axisValues = emptyList()
            )
        )
        val mdnormMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(700.0)))

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(kfmiopDef to kfmiopMap, mdnormDef to mdnormMap),
                tableDefinitions = listOf(kfmiopDef, mdnormDef),
                binFile = binA,
                mapSource = binA
            )
        ).apply { assignSlot(CalibrationMapSlot.KFMIOP, kfmiopDef to kfmiopMap) }

        val settings = FakeCarSettingsRepository(initialKfmiop = KfmiopSettings(maxMapPressure = 3000.0, maxBoostPressure = 2500.0))
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft("c1", 1, 0, binA, Instant.EPOCH))
        ).apply {
            encodableRangeResolver = { axis ->
                if (axis.address == 0x30) 0.0..2550.0 else 0.0..99.998
            }
        }
        val logsRepo = FakeLogSessionRepository().apply {
            nextKfmiopEnvelope = Kfmiop.LoggedEnvelopeSummary(
                wotSampleCount = 50,
                peakLoadPercent = 300.0,
                p95LoadPercent = 290.0,
                peakBoostMbarAbs = 3200.0,
                peakRpm = 6600.0,
                meanFupsrls = 0.098,
                meanPbrintsMbar = 200.0,
                currentLoadCeiling = 250.0,
                currentRpmCeiling = 6500.0,
                exceedsCurrentLoadCeiling = true,
                exceedsCurrentRpmCeiling = true
            )
        }
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler)),
                    calibration = cal,
                    binWriter = writer,
                    settings = settings,
                    sharedAxes = FakeSharedAxisWorkspace(),
                    logsFactory = { logsRepo }
                )
            )
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "kfmiop-clear")
            val ttVm = scope.get<ui.screens.torquetiming.TorqueTimingViewModel> { parametersOf(ctx) }
            val vm = assertNotNull(ttVm.kfmiop)
            vm.syncMed17Logs("sig1", listOf(File(tmp, "dummy.csv")))
            advanceUntilIdle()

            fun performSuccessfulWrite() {
                ttVm.updateDesiredMaxMapPressure("3000")
                ttVm.updateDesiredMaxBoostPressure("2500")
                ttVm.updateTargetMdnormText("700")
                ttVm.requestWrite()
                assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
                assertTrue(vm.uiState.value.writeOutcome is BinWriteOutcome.Success)
            }

            // Every user edit path must immediately clear writeOutcome == null
            performSuccessfulWrite(); ttVm.updateDesiredMaxMapPressure("2000")
            assertNull(vm.uiState.value.writeOutcome, "updateDesiredMaxMapPressure must clear writeOutcome")
            assertNotNull(vm.uiState.value.writeRefusal, "Invalid 2000 MAP / 2500 Boost must surface writeRefusal")

            performSuccessfulWrite(); ttVm.updateDesiredMaxBoostPressure("3500")
            assertNull(vm.uiState.value.writeOutcome, "updateDesiredMaxBoostPressure must clear writeOutcome")

            performSuccessfulWrite(); ttVm.updateTargetMdnormText("800")
            assertNull(vm.uiState.value.writeOutcome, "updateTargetMdnormText must clear writeOutcome")

            performSuccessfulWrite(); vm.updateEditedYAxis(arrayOf(arrayOf(1000.0, 2600.0, 4600.0, 6800.0)))
            assertNull(vm.uiState.value.writeOutcome, "updateEditedYAxis must clear writeOutcome")

            performSuccessfulWrite(); vm.applySyncYAxis(arrayOf(1000.0, 2500.0, 4500.0, 7000.0))
            assertNull(vm.uiState.value.writeOutcome, "applySyncYAxis must clear writeOutcome")

            performSuccessfulWrite(); ttVm.setUseMed17PlsolModel(true)
            assertNull(vm.uiState.value.writeOutcome, "setUseMed17PlsolModel must clear writeOutcome")

            performSuccessfulWrite(); ttVm.applyLogPlsolModel()
            assertNull(vm.uiState.value.writeOutcome, "applyLogPlsolModel must clear writeOutcome")

            // autoFitMdnorm clears writeOutcome DIRECTLY from a Success state when recommendedMdnormNm > currentMdnormNm
            // (raw peak torque ~97.8% is <= 99.998% so write succeeds, while recommendMdnorm targets 95% -> 730 Nm > 700 Nm!)
            ttVm.updateDesiredMaxMapPressure("3000")
            ttVm.updateDesiredMaxBoostPressure("2940")
            ttVm.updateTargetMdnormText("700")
            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            assertTrue(vm.uiState.value.writeOutcome is BinWriteOutcome.Success)
            assertTrue(vm.uiState.value.recommendedMdnormNm > 700.5, "Precondition: recommendedMdnormNm (${vm.uiState.value.recommendedMdnormNm}) must exceed 700")
            ttVm.autoFitMdnorm()
            assertNull(vm.uiState.value.writeOutcome, "autoFitMdnorm must directly clear writeOutcome from Success state")

            // Switch BIN (pinKey change) must ALSO clear writeOutcome immediately
            performSuccessfulWrite()
            cal.updateState { it.copy(binFile = binB, mapSource = binB) }
            advanceUntilIdle()
            assertNull(vm.uiState.value.writeOutcome, "Switching BIN/map/profile (pinChanged) must clear stale writeOutcome")

            // Scalar mode edits (updateEditedScalarValue & applySuggestedScalarLoad) must clear writeOutcome
            val scalarDef = TableDefinition(
                tableName = "Max Load",
                tableDescription = "KFLMIOP scalar",
                xAxis = null,
                yAxis = null,
                zAxis = AxisDefinition(
                    id = "z", type = 0, address = 0x40, indexCount = 1, sizeBits = 16,
                    rowCount = 1, columnCount = 1, unit = "%", equation = "X*0.0234375", varId = "X", axisValues = emptyList()
                )
            )
            val scalarMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(250.0)))
            cal.updateState { it.copy(tables = listOf(scalarDef to scalarMap), tableDefinitions = listOf(scalarDef)) }
            cal.assignSlot(CalibrationMapSlot.KFMIOP, scalarDef to scalarMap)
            advanceUntilIdle()
            ttVm.updateEditedScalarValue("255.0")
            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            ttVm.updateEditedScalarValue("260.0")
            assertNull(vm.uiState.value.writeOutcome, "updateEditedScalarValue must clear writeOutcome")
            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            vm.updateScalarBoostPressureInput("2800")
            ttVm.applySuggestedScalarLoad()
            assertNull(vm.uiState.value.writeOutcome, "applySuggestedScalarLoad must clear writeOutcome")
        } finally {
            koinApp.close()
        }
    }
}
