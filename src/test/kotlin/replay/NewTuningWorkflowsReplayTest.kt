package replay

import replay.ComposeInteractions.clickBandWrite
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.ProjectStore
import domain.math.map.Map3d
import domain.model.me7.MapSensorWizard
import domain.model.me7.Me7ProtectionMaps
import domain.model.me7.Me7ProtectionMaps.Me7MapSpec
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.tagText
import replay.RevisionLogsInteractions.importOnTool
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs
import replay.FuelingBandTestHelpers.bandHasText
import replay.FuelingBandTestHelpers.clickFuelingBandWrite
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * End-to-end Compose UI + disk round-trip replay tests exercising EVERY newly added tuning
 * workflow across both ME7.1 (public 551M fixture) and MED17.1.62 (private 404E fixture).
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class NewTuningWorkflowsReplayTest : ProjectReplayTest() {

    private companion object {
        val WINDOW = Size(1800f, 2200f)
        const val XDF_404E = "example/med17/404E/404E_normal.xdf"
        const val BIN_404E_STOCK = "example/med17/404E/MED17_1_62_STOCK.bin"
        const val DS1_LOG_1 = "example/med17/logs/2023-05-19_21.08.33_log.csv"
    }

    private fun draftBin(store: ProjectStore, carId: String, number: Int): File =
        File(File(store.carDir(carId), "draft"), "R$number.bin")

    private fun parseFromDisk(binFile: File, defs: List<TableDefinition>): List<Pair<TableDefinition, Map3d>> =
        FileInputStream(binFile).use { BinParser.parseToList(it, defs) }

    private fun SkikoComposeUiTest.safeClick(tag: String) {
        waitUntil(timeoutMillis = WAIT_MS) {
            onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        val node = onNodeWithTag(tag, useUnmergedTree = true)
        runCatching { node.performScrollTo() }
        node.performClick()
        waitForIdle()
    }

    private fun SkikoComposeUiTest.safeReplace(tag: String, value: String) {
        waitUntil(timeoutMillis = WAIT_MS) {
            onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        val node = onNodeWithTag(tag, useUnmergedTree = true)
        runCatching { node.performScrollTo() }
        node.performTextReplacement(value)
        waitForIdle()
    }

    private fun SkikoComposeUiTest.safeClickText(label: String) {
        waitUntil(timeoutMillis = WAIT_MS) {
            onAllNodes(hasText(label) and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }
        val node = onAllNodes(hasText(label) and hasClickAction())[0]
        runCatching { node.performScrollTo() }
        node.performClick()
        waitForIdle()
    }

    private fun SkikoComposeUiTest.confirmYes() {
        waitUntil(timeoutMillis = WAIT_MS) {
            onAllNodesWithTag("write-confirm-yes", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("write-confirm-yes", useUnmergedTree = true).performClick()
        waitForIdle()
    }

    private fun writeSyntheticMe7Log(dir: File): File {
        val file = File(dir, "synthetic_me7_knock_and_fkkvs.csv")
        val sb = StringBuilder()
        sb.appendLine("TimeStamp,nmot,nmot_w,wdkba,rl_w,rlsol_w,pssol_w,pvdks_w,pus_w,ldtvm,ti_b1,fr_w,fra_w,b_lr,lamsbg_w,tmot,dwkrz_0,zwout")
        sb.appendLine("s,rpm,rpm,%,%,%,mbar,mbar,mbar,%,ms,-,-,-,-,C,deg,deg")
        var t = 0.0
        repeat(15) {
            sb.appendLine("$t,2520,2520,25.0,65.0,65.0,1050,1050,1013,0,3.10,1.09,1.00,1,1.00,90,0.0,22.0")
            t += 0.05
        }
        repeat(10) {
            sb.appendLine("$t,4000,4000,100.0,150.0,155.0,2100,2080,1013,65,11.5,1.00,1.00,0,0.82,92,3.0,11.0")
            t += 0.05
        }
        file.writeText(sb.toString())
        return file
    }

    @Test
    fun `ME7 new tuning workflows write MAP sensor 5120, LDRXN, LAMFA, TVUB, TEMIN, FKKVS, KFZW knock, and KFMIZUFIL to disk`() {
        val carDir = tempDir("mxt-new-me7-car")
        val binSrc = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
        val xdfSrc = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
        val stockBin = binSrc.copyTo(File(carDir, binSrc.name))
        val xdfCopy = xdfSrc.copyTo(File(carDir, xdfSrc.name))
        val syntheticLog = writeSyntheticMe7Log(tempDir("mxt-new-me7-logs"))
        val (_, defs) = FileInputStream(xdfCopy).use { XdfParser.parseToList(it) }
        val stockDiskMaps = parseFromDisk(stockBin, defs)

        val store = firstStart(tempDir("mxt-new-me7-store"))
        val chooser = FakeFileChooser()
        app(chooser, window = WINDOW) {
            addCustomer("New Workflows ME7 Shop")
            val car = createCar(chooser, stockBin, "2000 Audi S4 5120")
            val carId = car.id

            // Companion XDF in carDir auto-loads on Setup
            openSection("Setup")
            waitUntil(timeoutMillis = WAIT_MS) {
                projectFixture!!.tables.isNotEmpty() &&
                    projectFixture!!.findMap(CalibrationMapSlot.KRKTE) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null
            }

            // Select 16-bit KFZW explicitly (551M fixture)
            val kfzw16 = projectFixture!!.tables.firstOrNull { (d, _) ->
                d.tableName == "KFZW" && d.tableDescription.contains("16 bit", ignoreCase = true)
            }?.first
            if (kfzw16 != null) projectFixture!!.selectMap(CalibrationMapSlot.KFZW, kfzw16)

            // 1) Enable ME7 5120-Hack Mode in Setup and verify persistence
            safeClick("setup-5120-toggle")
            waitUntil(timeoutMillis = WAIT_MS) {
                store.cars.value.firstOrNull { it.id == carId }?.hack5120 == true
            }
            assertTrue(
                store.cars.value.first { it.id == carId }.hack5120,
                "5120-Hack Mode must persist on the car record"
            )

            // Create Draft R1
            openStep(CalibrationStepId.INJECTORS)
            waitForTag("draft-bar")
            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, carId, 1)
            waitUntil(timeoutMillis = WAIT_MS) {
                ReplayHarness.mapSource()?.value?.canonicalFile == r1.canonicalFile
            }

            // 2) Verify PLSOL shows 5120 badge
            openStep(CalibrationStepId.BOOST_REQUEST)
            waitForTag("plsol-5120-badge")

            // 3) Limits & MAP -> MAP Sensor Wizard (Bosch 4.0 bar + 5120 halving) -> write DSLGRAD + DSLOFS
            openStep(CalibrationStepId.MAP_SENSOR)
            safeClick("map-preset-3")
            clickBandWrite("map-sensor-write-band")
            confirmYes()
            waitUntil(timeoutMillis = WAIT_MS) { tagText("map-wizard-status") == "Written successfully" }

            val afterMapDisk = parseFromDisk(r1, defs)
            val (gradDisk, ofsDisk) = MapSensorWizard.resolveDslDefinitions(afterMapDisk)
            assertNotNull(gradDisk)
            assertNotNull(ofsDisk)
            val expected4Bar5120 = MapSensorWizard.calculate(0.40, 200.0, 4.65, 4000.0, hack5120 = true)
            assertEquals(expected4Bar5120.ecuDslgradHpaPerV, gradDisk.second.zAxis[0][0], 0.15, "5120 DSLGRAD on disk")
            assertEquals(expected4Bar5120.ecuDslofsHpa, ofsDisk.second.zAxis[0][0], 0.25, "5120 DSLOFS on disk")

            // 4) Tools -> Limit Maps -> Boost & Protection -> LDRXN scale × 1.05 & write
            openLimitMaps()
            safeClick("me7-maps-tab-protection")
            safeClick("me7-spec-ldrxn")
            val ldrxnBefore = Me7ProtectionMaps.resolve(stockDiskMaps, Me7MapSpec.LDRXN)?.second
                ?: fail("LDRXN missing in 551M XDF")
            safeClick("me7-prot-scale-apply")
            clickBandWrite("me7-prot-write-band")
            confirmYes()
            waitUntil(timeoutMillis = WAIT_MS) { tagText("me7-prot-status") == "Written successfully" }

            val ldrxnAfter = Me7ProtectionMaps.resolve(parseFromDisk(r1, defs), Me7MapSpec.LDRXN)!!.second
            val maxBefore = ldrxnBefore.zAxis.flatMap { it.asList() }.max()
            val maxAfter = ldrxnAfter.zAxis.flatMap { it.asList() }.max()
            assertTrue(maxAfter > maxBefore * 1.03, "Scaled LDRXN peak must increase on disk ($maxBefore -> $maxAfter)")

            // 5) Tools -> Limit Maps -> WOT Fueling -> LAMFA fill 0.85 & write
            safeClick("me7-maps-tab-fueling")
            safeClick("me7-spec-lamfa")
            safeReplace("me7-fuelmap-cap-input", "0.85")
            safeClick("me7-fuelmap-cap-apply")
            clickBandWrite("me7-fuelmap-write-band")
            confirmYes()
            waitUntil(timeoutMillis = WAIT_MS) { tagText("me7-fuelmap-status") == "Written successfully" }

            val lamfaAfter = Me7ProtectionMaps.resolve(parseFromDisk(r1, defs), Me7MapSpec.LAMFA)!!.second
            assertEquals(0.85, lamfaAfter.zAxis[0][0], 0.02, "LAMFA written value on disk")

            // 6) Fueling -> Injector Scaling -> TVUB + TEMIN writes
            openStep(CalibrationStepId.INJECTORS)
            safeClick("fueling-tab-injector-scaling")
            InjectionW7.run { field("Flow Rate (cc/min)", 0) }.performScrollTo().performTextReplacement("349")
            InjectionW7.run { field("Flow Rate (cc/min)", 1) }.performScrollTo().performTextReplacement("850")
            InjectionW7.run { field("Dead Time @ 14V (ms)", 1) }.performScrollTo().performTextReplacement("0.85")
            InjectionW7.run { field("TVUB Voltage Table (optional)", 0) }.performScrollTo()
                .performTextReplacement("8.0:2.20, 10.0:1.45, 12.0:1.05, 14.0:0.85, 16.0:0.65")
            safeClickText("Calculate")

            val tvubBefore = stockDiskMaps.first { (d, _) -> d.tableName.equals("TVUB", ignoreCase = true) }.second
            safeClick("fueling-write-tvub")
            confirmYes()
            waitUntil(timeoutMillis = WAIT_MS) { tagText("fueling-tvub-write-status") == "Written successfully" }
            val tvubAfter = parseFromDisk(r1, defs).first { (d, _) -> d.tableName.equals("TVUB", ignoreCase = true) }.second
            assertTrue(
                tvubAfter.zAxis[0].indices.any { c -> abs(tvubAfter.zAxis[0][c] - tvubBefore.zAxis[0][c]) > 0.05 },
                "TVUB values must change on disk after write"
            )

            safeReplace("fueling-temin-input", "0.35")
            safeClick("fueling-write-temin")
            confirmYes()
            waitUntil(timeoutMillis = WAIT_MS) { tagText("fueling-temin-write-status") == "Written successfully" }
            val teminAfter = parseFromDisk(r1, defs).first { (d, _) -> d.tableName.equals("TEMIN", ignoreCase = true) }.second
            assertEquals(0.35, teminAfter.zAxis[0][0], 0.03, "TEMIN scalar written to disk")

            // 7) Fueling -> FKKVS analysis + write from synthetic warm closed-loop log
            safeClick("fueling-tab-fkkvs")
            importOnTool(chooser, listOf(syntheticLog))
            waitUntil(timeoutMillis = WAIT_MS) {
                onAllNodesWithTag("fkkvs-summary", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            val fkkvsBefore = stockDiskMaps.first { (d, _) -> d.tableName.equals("FKKVS", ignoreCase = true) }.second
            clickFuelingBandWrite("fkkvs-write-band")
            confirmYes()
            waitUntil(timeoutMillis = WAIT_MS) { bandHasText("fkkvs-write-band", "Written successfully") }
            val fkkvsAfter = parseFromDisk(r1, defs).first { (d, _) -> d.tableName.equals("FKKVS", ignoreCase = true) }.second
            var fkkvsChangedCells = 0
            for (r in fkkvsBefore.zAxis.indices) {
                for (c in fkkvsBefore.zAxis[r].indices) {
                    if (abs(fkkvsAfter.zAxis[r][c] - fkkvsBefore.zAxis[r][c]) > 0.005) fkkvsChangedCells++
                }
            }
            assertTrue(fkkvsChangedCells >= 1, "FKKVS write must modify at least one cell on disk")

            // 8) KFZW -> Knock tab -> apply safe knock retard -> write to disk
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            val kfzwBefore = projectFixture!!.storeCalibration.findMapByStorageKey(
                CalibrationMapSlot.KFZW.storageKey,
                parseFromDisk(r1, defs),
            )!!.second
            safeClick("kfzw-tab-knock-overlay")
            waitUntil(timeoutMillis = WAIT_MS) {
                onAllNodesWithTag("kfzw-knock-summary", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            safeClick("kfzw-apply-knock-retard")
            waitForTag("kfzw-knock-applied-status")
            safeClick("kfzw-write-button")
            confirmYes()
            waitUntil(timeoutMillis = WAIT_MS) { tagText("kfzw-write-status") == "Written successfully" }
            val kfzwAfter = projectFixture!!.storeCalibration.findMapByStorageKey(
                CalibrationMapSlot.KFZW.storageKey,
                parseFromDisk(r1, defs),
            )!!.second
            var loweredCells = 0
            for (r in kfzwBefore.zAxis.indices) {
                for (c in kfzwBefore.zAxis[r].indices) {
                    if (kfzwAfter.zAxis[r][c] < kfzwBefore.zAxis[r][c] - 1.5) loweredCells++
                }
            }
            assertTrue(loweredCells >= 1, "KFZW knock-retard apply + write must lower ignition timing on disk")

            // 9) KFMIOP -> verify 5120 badge + the torque monitor's copy follows the written KFMIOP
            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            waitForTag("kfmiop-5120-badge")
            safeReplace("kfmiop-target-map-pressure", "3400")
            safeReplace("kfmiop-target-boost-pressure", "3200")
            waitForIdle()
            val beforeMonitor = r1.readBytes()
            safeClick("kfmiop-write-button")
            confirmYes()
            waitForTag("kfmiop-monitor-warning")
            assertTrue("KFMI_UM" in tagText("kfmiop-monitor-warning-text"), tagText("kfmiop-monitor-warning-text"))
            safeClick("kfmiop-monitor-show")
            safeClick("kfmiop-monitor-write")
            confirmYes()
            waitUntil(timeoutMillis = WAIT_MS) { tagText("kfmiop-monitor-status-KFMI_UM") == "KFMI_UM written" }
            val raw = RawXdf(xdfCopy)
            raw.tables.first { it.name == "KFMI_UM" }.assertFollows(raw.tables.first { it.name == "KFMIOP" }, beforeMonitor, r1.readBytes(), "R1")
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `MED17 new tuning workflows write PFI_SPLIT_WARM, toggle WOT wideband fuel trim, and switch KFZWOP variants`() {
        val carDir = tempDir("mxt-new-med17-car")
        val binSrc = PrivateTestData.file(BIN_404E_STOCK)
        val xdfSrc = PrivateTestData.file(XDF_404E)
        val stockBin = binSrc.copyTo(File(carDir, binSrc.name))
        val xdfCopy = xdfSrc.copyTo(File(carDir, xdfSrc.name))
        val log1 = PrivateTestData.file(DS1_LOG_1)
        val (_, defs) = FileInputStream(xdfCopy).use { XdfParser.parseToList(it) }

        val store = firstStart(tempDir("mxt-new-med17-store"))
        val chooser = FakeFileChooser()
        app(chooser, window = WINDOW) {
            addCustomer("New Workflows MED17 Shop")
            val car = createCar(chooser, stockBin, "RS3 8V DAZA", chooseProfileOption = 0)
            val carId = car.id

            openSection("Setup")
            waitUntil(timeoutMillis = WAIT_MS) { projectFixture!!.tables.isNotEmpty() }

            openStep(CalibrationStepId.INJECTORS)
            waitForTag("draft-bar")
            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, carId, 1)
            waitUntil(timeoutMillis = WAIT_MS) {
                ReplayHarness.mapSource()?.value?.canonicalFile == r1.canonicalFile
            }

            // 1) Dual Injection -> Split Calculator -> Reverse PFI Share -> Write PFI_SPLIT_WARM to R1
            openStep(CalibrationStepId.INJECTORS, "Dual Injection")
            safeClickText("Split Calculator")
            importOnTool(chooser, listOf(log1))
            // Wait for background DS1 parse to finish (pfi-log-status first shows "Loading...",
            // then inserts the rail diagnostics & logged-curve cards above the reverse calculator).
            waitUntil(timeoutMillis = 60_000L) {
                onAllNodesWithTag("pfi-log-status", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    tagText("pfi-log-status").contains("Loaded")
            }
            waitForIdle()
            safeReplace("pfi-krkte-port", "0.032")
            safeReplace("pfi-krkte-direct", "0.015")
            safeClick("pfi-reverse-toggle")
            safeClick("pfi-reverse-bins-extended")
            safeClick("pfi-reverse-calculate")
            waitUntil(timeoutMillis = WAIT_MS) {
                onAllNodes(hasTestTag("pfi-write-split-warm") and isEnabled(), useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            val pfiWarmBefore = parseFromDisk(r1, defs).firstOrNull { (d, _) ->
                d.tableName.equals("PFI_SPLIT_WARM", ignoreCase = true) ||
                    d.tableDescription.contains("InjSys_facPrtnPfiGdiHomNrmWrm_GM", ignoreCase = true)
            }?.second ?: fail("PFI_SPLIT_WARM not found in 404E XDF")

            safeClick("pfi-write-split-warm")
            confirmYes()
            waitUntil(timeoutMillis = WAIT_MS) { tagText("pfi-write-split-status") == "Written successfully" }

            val pfiWarmAfter = parseFromDisk(r1, defs).first { (d, _) ->
                d.tableName.equals("PFI_SPLIT_WARM", ignoreCase = true) ||
                    d.tableDescription.contains("InjSys_facPrtnPfiGdiHomNrmWrm_GM", ignoreCase = true)
            }.second
            var splitChanged = 0
            for (r in pfiWarmBefore.zAxis.indices) {
                for (c in pfiWarmBefore.zAxis[r].indices) {
                    if (abs(pfiWarmAfter.zAxis[r][c] - pfiWarmBefore.zAxis[r][c]) > 0.005) splitChanged++
                }
            }
            assertTrue(splitChanged >= 1, "PFI_SPLIT_WARM write must update split grid on disk")

            // 2) Fuel Trim -> expand Analysis Settings, toggle WOT Wideband analysis & apply cleanly
            openStep(CalibrationStepId.FUEL_TRIM)
            waitUntil(timeoutMillis = 60_000L) {
                onAllNodesWithTag("fuel-trim-status", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            if (onAllNodesWithTag("fuel-trim-include-wot-wideband", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()) {
                safeClickText("Analysis Settings")
            }
            safeClick("fuel-trim-include-wot-wideband")
            safeClick("fuel-trim-apply-settings")
            waitUntil(timeoutMillis = 60_000L) {
                onAllNodesWithTag("fuel-trim-status", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }

            // 3) KFZWOP -> switch across MED17 4-mode variant chips without error
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
            for (variantTag in listOf("kfzwop-variant-native", "kfzwop-variant-gdi", "kfzwop-variant-pfi", "kfzwop-variant-gdi-pfi")) {
                if (onAllNodesWithTag(variantTag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()) {
                    safeClick(variantTag)
                }
            }
            waitForTag("kfzwop-write-button")
        }
    }
}
