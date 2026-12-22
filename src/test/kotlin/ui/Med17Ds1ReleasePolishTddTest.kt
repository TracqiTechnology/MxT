package ui

import agent.MxTAgentEngine
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.logs.ImportResult
import data.model.EcuPlatform
import data.project.CarContext
import di.MxTKoin
import di.ProvideCarScope
import di.rememberSimulatorViewModel
import domain.port.SimulationLogRef
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import support.runReplayUiTest
import ui.screens.optimizer.OptimizerScreen
import ui.screens.optimizer.OptimizerToolLogsInput
import ui.screens.optimizer.OptimizerViewModel
import ui.screens.simulator.SimulatorScreen
import ui.screens.simulator.SimulatorToolLogsInput
import ui.screens.simulator.SimulatorViewModel
import ui.theme.MxTTheme
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Red-before-green TDD coverage for the 3 post-audit MED17 / Dyno Spectrum DS1 release-polish items:
 *  1. [SimulatorScreen] and [SimulatorViewModel] auto-sync to the logged DS1 `mapswitch` + `ethanolpercent`
 *     slot on real MED17 logs (e.g. `Ethanol 2` on `2025-01-21_16.24.32_log(1).csv`, `Gasoline 2` on
 *     `2024-10-25_17.50.39_log.csv`) without emitting a false `Gasoline 0` mismatch warning, and expose
 *     all 20 DS1 switch slots (`Gasoline 0..9` and `Ethanol 0..9`) in the UI.
 *  2. MED17 Optimizer fueling-health analysis enforces DNWA's `5.0 ms` HPFP DI on-time ceiling on `404H`
 *     DNWA cars (`1333 cc/min` GDI / `GDI+-PFI` definitions) while preserving DAZA's `6.0 ms` ceiling on
 *     `404E` DAZA cars, across both [OptimizerViewModel] and headless [MxTAgentEngine].
 */
@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
class Med17Ds1ReleasePolishTddTest {

    @Test
    fun `SimulatorScreen auto-selects logged DS1 Ethanol 2 and Gasoline 2 slots and exposes all 20 Gasoline and Ethanol 0-9 slots`(
        @TempDir dir: File
    ) {
        val xdf404e = PrivateTestData.file("example/med17/404E/404E_normal.xdf").copyTo(File(dir, "404E_normal.xdf"))
        val bin404e = PrivateTestData.file("example/med17/404E/ots/ots-stage-2-980cc.bin").copyTo(File(dir, "404E_stage2.bin"))
        val eth2Log = PrivateTestData.file("example/med17/logs/2025-01-21_16.24.32_log(1).csv")
        val gas2Log = PrivateTestData.file("example/med17/logs/2024-10-25_17.50.39_log.csv")

        // Part A: Real E82.8% Map Switch 2 DS1 log (2025-01-21) auto-selects Ethanol 2 & exercises all 0..9 slots
        TestCarFixture.unconfined(File(dir, "sim-eth2-store")).use { fx ->
            val opened = fx.openCar(
                family = EcuPlatform.MED17,
                bin = bin404e,
                xdf = xdf404e,
                carName = "RS3 DAZA E85",
                openDraft = false,
                awaitParse = true
            )
            fx.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T_DAZA.mxtprofile.json")
            fx.logLibrary.import(opened.car, 0, listOf(eth2Log)).forEach {
                assertTrue(it is ImportResult.Imported, "Expected 2025-01-21 DS1 log to import: $it")
            }

            // 1) Direct ViewModel + Gateway contract: real 2025-01-21 DS1 log (mapswitch=2, E82.8%) auto-syncs to Ethanol 2
            val ctx = CarContext.forCar(fx.openCar!!)
            val (scope, _) = MxTKoin.openCarScope(fx.koin, ctx, "sim-vm-eth2")
            try {
                val vm = scope.get<SimulatorViewModel> { parametersOf(ctx) }
                val logs = fx.logLibrary.list(opened.car.id, 0)
                val refs = logs.map { domain.port.SimulationLogRef(it.id, it.sha256, it.revision, it.file) }
                vm.onToolLogsChanged(
                    ui.screens.simulator.SimulatorToolLogsInput(
                        reloads = 0,
                        customised = false,
                        selectedLogs = refs,
                        sameEcuLogsByRevision = mapOf(0 to refs)
                    )
                )
                assertEquals(
                    "Ethanol 2",
                    vm.uiState.value.ds1MapSwitchLabel,
                    "Simulator must auto-sync to 'Ethanol 2' from real 2025-01-21 DS1 log (mapswitch=2, E82.8%)"
                )
                val autoWarnings = assertNotNull(vm.uiState.value.comparison).plant.summary.warnings
                assertTrue(
                    autoWarnings.none { it.contains("simulator map switch is", ignoreCase = true) },
                    "Auto-synced Ethanol 2 simulation must not emit a false Gasoline 0 mismatch warning: $autoWarnings"
                )

                // Clearing logs while uncustomized must cleanly unlatch back to Gasoline 0 (no stale Ethanol 2 latch)
                vm.onToolLogsChanged(
                    ui.screens.simulator.SimulatorToolLogsInput(
                        reloads = 1,
                        customised = true,
                        selectedLogs = emptyList(),
                        sameEcuLogsByRevision = emptyMap()
                    )
                )
                assertEquals(
                    "Gasoline 0",
                    vm.uiState.value.ds1MapSwitchLabel,
                    "Clearing logs while uncustomized must revert ds1MapSwitchLabel to Gasoline 0"
                )
            } finally {
                scope.close()
            }

            // 2) Full Compose SimulatorScreen UI: auto-selects Ethanol + slot 2, exposes all 0..9 slots, and surfaces override warning
            runReplayUiTest(size = Size(1600f, 1400f)) {
                setContent {
                    MxTTheme {
                        fx.ProvideKoin {
                            ProvideCarScope(CarContext.forCar(fx.openCar!!), "sim-test-scope") {
                                SimulatorScreen()
                            }
                        }
                    }
                }
                waitForIdle()

                waitUntil(timeoutMillis = 15_000L) {
                    onAllNodesWithTag("sim-plant-status", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                waitForIdle()

                // Auto-synced Ethanol 2 simulation must not show a map-switch mismatch warning
                assertTrue(
                    onAllNodes(hasText("simulator map switch is", substring = true), useUnmergedTree = true)
                        .fetchSemanticsNodes().isEmpty(),
                    "Auto-synced Ethanol 2 simulation must not display a map-switch mismatch warning"
                )

                // Both fuel bank pills and all 10 slot pills (0..9) must exist with selection semantics
                onNodeWithTag("sim-ds1-bank-ethanol").assertIsSelected()
                onNodeWithTag("sim-ds1-bank-gasoline").assertIsNotSelected()
                onNodeWithTag("sim-ds1-slot-2").assertIsSelected()
                for (slot in 0..9) {
                    onNodeWithTag("sim-ds1-slot-$slot").assertExists()
                }

                // Switch to slot 9 (Balazs's 2024-05-19 log uses mapswitch=9) while staying on Ethanol
                onNodeWithTag("sim-ds1-slot-9").performScrollTo().performClick()
                waitForIdle()
                onNodeWithTag("sim-ds1-bank-ethanol").assertIsSelected()
                onNodeWithTag("sim-ds1-slot-9").assertIsSelected()

                // Manually override to Gasoline 0 -> What-If override sticks and renders the fuel-mismatch warning banner
                onNodeWithTag("sim-ds1-bank-gasoline").performScrollTo().performClick()
                onNodeWithTag("sim-ds1-slot-0").performScrollTo().performClick()
                waitForIdle()
                onNodeWithTag("sim-ds1-bank-gasoline").assertIsSelected()
                onNodeWithTag("sim-ds1-slot-0").assertIsSelected()
                waitUntil(timeoutMillis = 15_000L) {
                    onAllNodesWithTag("sim-plant-warnings", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                        onAllNodes(
                            hasText("simulator map switch is 'Gasoline 0'", substring = true),
                            useUnmergedTree = true
                        ).fetchSemanticsNodes().isNotEmpty()
                }
            }
        }

        // Part B: Real E5.7% Map Switch 2 DS1 log (2024-10-25) auto-selects Gasoline 2
        TestCarFixture.unconfined(File(dir, "sim-gas2-store")).use { fx ->
            val opened = fx.openCar(
                family = EcuPlatform.MED17,
                bin = bin404e,
                xdf = xdf404e,
                carName = "RS3 DAZA 93",
                openDraft = false,
                awaitParse = true
            )
            fx.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T_DAZA.mxtprofile.json")
            fx.logLibrary.import(opened.car, 0, listOf(gas2Log)).forEach {
                assertTrue(it is ImportResult.Imported)
            }

            runReplayUiTest(size = Size(1600f, 1400f)) {
                setContent {
                    MxTTheme {
                        fx.ProvideKoin {
                            ProvideCarScope(CarContext.forCar(fx.openCar!!), "sim-test-scope") {
                                SimulatorScreen()
                            }
                        }
                    }
                }
                waitForIdle()
                waitUntil(timeoutMillis = 15_000L) {
                    onAllNodesWithTag("sim-plant-status", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                waitForIdle()
                onNodeWithTag("sim-ds1-bank-gasoline").assertIsSelected()
                onNodeWithTag("sim-ds1-slot-2").assertIsSelected()
            }
        }
    }

    @Test
    fun `MED17 Optimizer enforces 5_0 ms DNWA HPFP DI on-time ceiling on 404H while keeping 6_0 ms DAZA ceiling on 404E`(
        @TempDir dir: File
    ) {
        val xdf404h = PrivateTestData.file("example/med17/404H/404H_normal.xdf").copyTo(File(dir, "404H_normal.xdf"))
        val bin404h = PrivateTestData.file("example/med17/404H/ots/ots-stage-2x-980cc.bin").copyTo(File(dir, "404H_st2x.bin"))
        val xdf404e = PrivateTestData.file("example/med17/404E/404E_normal.xdf").copyTo(File(dir, "404E_normal.xdf"))
        val bin404e = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin").copyTo(File(dir, "404E_stock.bin"))

        val log545ms = writeDs1WotLog(dir, "wot_di_545ms.csv", peakDiMs = 5.45)
        val log635ms = writeDs1WotLog(dir, "wot_di_635ms.csv", peakDiMs = 6.35)

        // 1. DNWA 404H in OptimizerViewModel: 5.45 ms exceeds DNWA's 5.0 ms HPFP ceiling -> MUST alert!
        TestCarFixture.unconfined(File(dir, "opt-dnwa-store")).use { fx ->
            fx.openCar(
                family = EcuPlatform.MED17,
                bin = bin404h,
                xdf = xdf404h,
                carName = "2020 RS3 DNWA",
                openDraft = false,
                awaitParse = true
            )
            fx.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T_DNWA.mxtprofile.json")
            val ctx = CarContext.forCar(fx.openCar!!)
            val (scope, _) = MxTKoin.openCarScope(fx.koin, ctx, "opt-dnwa-test")
            try {
                val vm = scope.get<OptimizerViewModel> { parametersOf(ctx) }
                vm.onToolLogsChanged(OptimizerToolLogsInput(signature = "dnwa-545", files = listOf(log545ms), label = log545ms.name))
                val fh = assertNotNull(vm.uiState.value.result?.med17FuelingHealth, "DNWA Optimizer must produce fueling health")
                assertTrue(fh.diOverSixMsCount > 0, "DNWA at 5.45 ms DI must count samples over 5.0 ms ceiling")
                assertTrue(
                    fh.alerts.any { it.contains("5.0 ms") && it.contains("DNWA") },
                    "DNWA at 5.45 ms DI must warn against 5.0 ms DNWA HPFP ceiling, got: ${fh.alerts}"
                )

                // Custom GDI datasheet flow (e.g. 1150 cc/min @ 100 bar) on a 404H DNWA XDF must retain DNWA's 5.0 ms HPFP ceiling
                fx.settings.saveDualInjectionSettings(
                    fx.settings.loadDualInjectionSettings().copy(directInjectorFlowRateCcMin = 1150.0)
                )
                val fhCustomDnwa = assertNotNull(vm.uiState.value.result?.med17FuelingHealth)
                assertTrue(
                    fhCustomDnwa.alerts.any { it.contains("5.0 ms") && it.contains("DNWA") },
                    "404H DNWA with custom GDI flow setting must retain 5.0 ms DNWA ceiling, got: ${fhCustomDnwa.alerts}"
                )
            } finally {
                scope.close()
            }
        }

        // 2. Headless MxTAgentEngine on 404H DNWA (mxt_load_ecu without explicit profile): 5.45 ms MUST also surface DNWA 5.0 ms warning!
        MxTAgentEngine(File(dir, "agent-dnwa-store")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("platform", "MED17")
                put("definition_path", xdf404h.absolutePath)
                put("bin_path", bin404h.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                put("path", log545ms.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            val optJson = engine.callTool("mxt_optimize", buildJsonObject {})
            assertTrue(optJson["ok"]!!.jsonPrimitive.boolean, "404H mxt_optimize failed: $optJson")
            val warnings = optJson["warnings"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertTrue(
                warnings.any { it.contains("5.0 ms") && it.contains("DNWA") },
                "Headless 404H mxt_optimize warnings must include 5.0 ms DNWA HPFP alert, got: $warnings"
            )
        }

        // 3. DAZA 404E in OptimizerViewModel: 5.45 ms is safely below DAZA's 6.0 ms ceiling (NO alert), while 6.35 ms alerts 6.0 ms DAZA!
        TestCarFixture.unconfined(File(dir, "opt-daza-store")).use { fx ->
            fx.openCar(
                family = EcuPlatform.MED17,
                bin = bin404e,
                xdf = xdf404e,
                carName = "2018 RS3 DAZA",
                openDraft = false,
                awaitParse = true
            )
            fx.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T_DAZA.mxtprofile.json")
            val ctx = CarContext.forCar(fx.openCar!!)
            val (scope, _) = MxTKoin.openCarScope(fx.koin, ctx, "opt-daza-test")
            try {
                val vm = scope.get<OptimizerViewModel> { parametersOf(ctx) }
                vm.onToolLogsChanged(OptimizerToolLogsInput(signature = "daza-545", files = listOf(log545ms), label = log545ms.name))
                val fhSafe = assertNotNull(vm.uiState.value.result?.med17FuelingHealth)
                assertEquals(0, fhSafe.diOverSixMsCount, "DAZA at 5.45 ms DI is below 6.0 ms ceiling")
                assertFalse(
                    fhSafe.alerts.any { it.contains("HPFP ceiling") },
                    "DAZA at 5.45 ms DI must not emit HPFP ceiling alert, got: ${fhSafe.alerts}"
                )

                vm.onToolLogsChanged(OptimizerToolLogsInput(signature = "daza-635", files = listOf(log635ms), label = log635ms.name))
                val fhOver = assertNotNull(vm.uiState.value.result?.med17FuelingHealth)
                assertTrue(fhOver.diOverSixMsCount > 0)
                assertTrue(
                    fhOver.alerts.any { it.contains("6.0 ms") && it.contains("DAZA") },
                    "DAZA at 6.35 ms DI must emit 6.0 ms DAZA HPFP ceiling alert, got: ${fhOver.alerts}"
                )

                // Upgraded GDI injectors (1333 cc/min) on a 404E DAZA XDF must retain DAZA's 6.0 ms HPFP cam ceiling
                fx.settings.saveDualInjectionSettings(
                    fx.settings.loadDualInjectionSettings().copy(directInjectorFlowRateCcMin = 1333.0)
                )
                vm.onToolLogsChanged(OptimizerToolLogsInput(signature = "daza-upg-545", files = listOf(log545ms), label = log545ms.name))
                val fhUpgDaza = assertNotNull(vm.uiState.value.result?.med17FuelingHealth)
                assertEquals(0, fhUpgDaza.diOverSixMsCount, "Upgraded-GDI 404E DAZA at 5.45 ms must retain 6.0 ms DAZA ceiling")
            } finally {
                scope.close()
            }
        }
    }

    /**
     * Real logs on different fuels in one revision: 2024-05-19 is an ethanol log mostly on slot 1, 2026-03-22 a
     * gasoline log on slot 0. Counting the CSV rows with wdkba >= 75 and nmot_w >= 1800, most WOT rows ran
     * Gasoline 0. No log ran mostly on Ethanol 0, which pairs the all-row ethanol median with the WOT slot.
     */
    @Test
    fun `Simulator auto-sync on logs with different fuels picks a DS1 bank and slot that one log ran`(
        @TempDir dir: File
    ) {
        val xdf404e = PrivateTestData.file("example/med17/404E/404E_normal.xdf").copyTo(File(dir, "404E_normal.xdf"))
        val bin404e = PrivateTestData.file("example/med17/404E/ots/ots-stage-2-980cc.bin").copyTo(File(dir, "404E_stage2.bin"))
        val ethanolLog = PrivateTestData.file("example/med17/logs/2024-05-19_00.38.06_log.csv")
        val gasolineLog = PrivateTestData.file("example/med17/logs/2026-03-22_18.13.11_log.csv")

        TestCarFixture.unconfined(File(dir, "sim-mixed-store")).use { fx ->
            val opened = fx.openCar(
                family = EcuPlatform.MED17,
                bin = bin404e,
                xdf = xdf404e,
                carName = "RS3 DAZA flex",
                openDraft = false,
                awaitParse = true
            )
            fx.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T_DAZA.mxtprofile.json")
            fx.logLibrary.import(opened.car, 0, listOf(ethanolLog, gasolineLog)).forEach {
                assertTrue(it is ImportResult.Imported, "Expected DS1 log to import: $it")
            }
            val refs = fx.logLibrary.list(opened.car.id, 0).map { SimulationLogRef(it.id, it.sha256, it.revision, it.file) }
            assertEquals(2, refs.size)

            val ctx = CarContext.forCar(fx.openCar!!)
            val (scope, _) = MxTKoin.openCarScope(fx.koin, ctx, "sim-vm-mixed")
            try {
                val vm = scope.get<SimulatorViewModel> { parametersOf(ctx) }
                var reloads = 0
                fun autoSyncedLabel(selected: List<SimulationLogRef>): String {
                    vm.onToolLogsChanged(
                        SimulatorToolLogsInput(
                            reloads = reloads++,
                            customised = false,
                            selectedLogs = selected,
                            sameEcuLogsByRevision = mapOf(0 to selected)
                        )
                    )
                    return vm.uiState.value.ds1MapSwitchLabel
                }
                // Each log alone first: Gasoline 0 is also the label before any sync, so it proves nothing by itself.
                assertEquals(setOf("Ethanol 1", "Gasoline 0"), refs.map { autoSyncedLabel(listOf(it)) }.toSet())
                for (order in listOf(refs, refs.reversed())) {
                    assertEquals(
                        "Gasoline 0",
                        autoSyncedLabel(order),
                        "Auto-sync must pick the bank and slot most WOT rows ran"
                    )
                }
            } finally {
                scope.close()
            }
        }
    }

    @Test
    fun `Optimizer Details shows each MED17 fueling alert once`(@TempDir dir: File) {
        val xdf404h = PrivateTestData.file("example/med17/404H/404H_normal.xdf").copyTo(File(dir, "404H_normal.xdf"))
        val bin404h = PrivateTestData.file("example/med17/404H/ots/ots-stage-2x-980cc.bin").copyTo(File(dir, "404H_st2x.bin"))

        TestCarFixture.unconfined(File(dir, "opt-details-store")).use { fx ->
            val opened = fx.openCar(
                family = EcuPlatform.MED17,
                bin = bin404h,
                xdf = xdf404h,
                carName = "2020 RS3 DNWA",
                openDraft = false,
                awaitParse = true
            )
            fx.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T_DNWA.mxtprofile.json")
            fx.logLibrary.import(opened.car, 0, listOf(writeDs1WotLog(dir, "wot_di_545ms.csv", peakDiMs = 5.45))).forEach {
                assertTrue(it is ImportResult.Imported, "Expected DS1 log to import: $it")
            }

            runReplayUiTest(size = Size(1600f, 1400f)) {
                setContent {
                    MxTTheme {
                        fx.ProvideKoin {
                            ProvideCarScope(CarContext.forCar(fx.openCar!!), "opt-details-scope") {
                                OptimizerScreen()
                            }
                        }
                    }
                }
                waitUntil(timeoutMillis = 15_000L) {
                    onAllNodes(hasText("Details"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                onNode(hasText("Details")).performClick()
                waitUntil(timeoutMillis = 15_000L) {
                    onAllNodesWithTag("opt-med17-fueling-health", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                waitForIdle()
                assertEquals(
                    1,
                    onAllNodes(hasText("5.0 ms DNWA HPFP ceiling", substring = true), useUnmergedTree = true)
                        .fetchSemanticsNodes().size,
                    "The DI on-time alert belongs in the fueling health card only"
                )
            }
        }
    }

    private fun writeDs1WotLog(dir: File, name: String, peakDiMs: Double): File = File(dir, name).apply {
        val sb = StringBuilder()
        sb.appendLine("DS1 firmware:test,MED17")
        sb.appendLine(
            "Time(s),Eng spd(nmot_w)(1/min),Throttle(wdkba)(%DK),WGDC(tvldste_w)(%)," +
                "Pres atmo(pu_w)(hPa),Pres pre throt(pvdg1_w)(hPa),Pres tgt before throt(pvds_w)(hPa)," +
                "Load tgt from tq req(rlmds_w)(%),Load rel(rl_w)(%),Conv fac pres:load(fupsrls_w)(%/hPa)," +
                "Inj puls all(ti_l)(ms),New split fac value unlim(InjSys_facPrtnPfiSpUnlimModNew)(-)," +
                "Ethanol(ethanolpercent)(%),Map switch(mapswitch)(-)"
        )
        for (i in 0 until 25) {
            val t = i * 0.08
            val rpm = 3200.0 + i * 140.0
            val di = if (i in 12..18) peakDiMs else 4.20
            sb.appendLine(
                String.format(
                    Locale.ROOT,
                    "%.2f,%.0f,99.5,68.0,1005.0,2550.0,2600.0,245.0,240.0,0.1035,%.2f,0.32,78.0,1",
                    t, rpm, di
                )
            )
        }
        writeText(sb.toString())
    }
}
