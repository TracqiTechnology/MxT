package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.registry.EcuModules
import org.junit.jupiter.api.Tag
import replay.RevisionLogsInteractions.importOnTool
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runReplayUiTest
import ui.navigation.CarSection
import ui.navigation.NavigationState
import ui.navigation.timingPillLabel
import ui.navigation.torquePillLabel
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * End-to-end verification of the rail groups, step tabs, screen routing, Optimizer initial tabs,
 * PFI Share gating, and single draft-bar placement across every section of an open car.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class CalibrationStepsReplayTest : ReplayTestBase() {

    private val me7Bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val me7Xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val me7WotLogs = listOf(
        "log_typical_20180722_131032.csv",
        "log_typical_20200922_105012.csv",
    ).map { File("example/me7/logs/me7/$it") }
    private val me7Logs = listOf(
        "log_typical_20190714_085416.csv",
    ).map { File("example/me7/logs/me7/$it") }
    private val med9Bin = ReplayFixtures.MED9_BIN
    private val med9Xdf = ReplayFixtures.MED9_XDF
    private val motronicBin = File("example/motronic/06A906018CG.bin")
    private val motronicXdf = File("example/motronic/06A906018CG.xdf")

    private fun SkikoComposeUiTest.inStepContent(matcher: SemanticsMatcher): Boolean =
        onAllNodes(hasAnyAncestor(hasTestTag("step-content")) and matcher).fetchSemanticsNodes().isNotEmpty()

    private fun SkikoComposeUiTest.assertStepSelected(step: CalibrationStepId) {
        val selected = onAllNodesWithTag("step-${step.name}").fetchSemanticsNodes().any {
            it.config.getOrNull(SemanticsProperties.Selected) == true
        }
        assertTrue(selected, "Expected step tab step-${step.name} to be selected")
    }

    private fun SkikoComposeUiTest.assertScreenMarkerFor(step: CalibrationStepId, family: EcuPlatform) {
        val workflow = EcuModules.forPlatform(family).workflow
        waitUntil("screen marker for $family $step", timeoutMillis = 30_000) {
            when (step) {
                CalibrationStepId.INJECTORS -> inStepContent(
                    if (family == EcuPlatform.MED17) hasTestTag("med17-injectors-page")
                    else hasTestTag("krkte-result") or hasTestTag("fueling-tab-injector-scaling")
                )
                CalibrationStepId.PFI_SHARE -> inStepContent(hasTestTag("med17-pfi-share-page"))
                CalibrationStepId.FUEL_TRIM -> inStepContent(hasTestTag("fuel-trim-page"))
                CalibrationStepId.CLOSED_LOOP -> inStepContent(hasTestTag("cl-tab-0"))
                CalibrationStepId.OPEN_LOOP -> inStepContent(hasTestTag("ol-tab-0"))
                CalibrationStepId.MAP_SENSOR -> inStepContent(hasTestTag("map-wizard-v1"))
                CalibrationStepId.VE_MODEL -> inStepContent(hasTestTag("opt-title"))
                CalibrationStepId.ALPHA_N -> inStepContent(hasText("WDKUGDN (Output)"))
                CalibrationStepId.TORQUE_TIMING -> inStepContent(hasTestTag("kfzwop-map-at-rest"))
                CalibrationStepId.SIGNAL_CHAIN -> inStepContent(hasTestTag("opt-title"))
                CalibrationStepId.BOOST_REQUEST -> inStepContent(hasText("PLSOL", substring = true) or hasText("Requested Boost", substring = true))
                CalibrationStepId.THROTTLE_HANDOFF -> inStepContent(hasText("Boost Chart"))
                CalibrationStepId.BOOST_CONTROL -> inStepContent(hasTestTag("ldrpid-title") or hasTestTag("ldrpid-platform-unsupported"))
                CalibrationStepId.INTAKE_TEMP -> inStepContent(hasTestTag("iat-title"))
                CalibrationStepId.RANGE, CalibrationStepId.PRESSURE_SENSORS -> false
            }
        }
        // Check both pills of TORQUE_TIMING (and KFZW vs KFZWOP)
        if (step == CalibrationStepId.TORQUE_TIMING) {
            openStep(step, workflow.torquePillLabel())
            waitUntil("$family torque pill", timeoutMillis = 30_000) {
                inStepContent(hasTestTag("kfmiop-write-button") or hasTestTag("kfmiop-platform-unsupported"))
            }
            openStep(step, "KFZW")
            waitUntil("$family KFZW view", timeoutMillis = 30_000) {
                inStepContent(hasTestTag("kfzw-tab-knock-overlay"))
            }
            openStep(step, workflow.nomenclature.kfzwopLabel)
            waitUntil("$family KFZWOP view", timeoutMillis = 30_000) {
                inStepContent(hasTestTag("kfzwop-map-at-rest"))
            }
        }
        // Check the port and direct views of INJECTORS where port injection is supported (MED17)
        if (step == CalibrationStepId.INJECTORS && workflow.capabilities.hasDualInjection) {
            showInjectorsView("direct")
            waitUntil("$family direct injector view", timeoutMillis = 30_000) {
                inStepContent(hasText("Port Injector")) && inStepContent(hasText("Direct Injector"))
            }
            showInjectorsView("port")
            waitUntil("$family port injector view", timeoutMillis = 30_000) {
                inStepContent(hasTestTag("med17-port-write-band"))
            }
        }
    }

    private fun verifyAllStepsForFamily(family: EcuPlatform, bin: File, xdf: File) {
        LogsCar.install(family, bin, xdf).use {
            val nav = NavigationState()
            runReplayUiTest(size = Size(1600f, 1100f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), nav)
                val workflow = EcuModules.forPlatform(family).workflow
                for (group in workflow.calibrationGroups) {
                    for (step in group.steps) {
                        openStep(step)
                        assertStepSelected(step)
                        assertScreenMarkerFor(step, family)
                    }
                }
            }
        }
    }

    @Test
    fun `every ME7 calibration step opens its screen`() =
        verifyAllStepsForFamily(EcuPlatform.ME7, me7Bin, me7Xdf)

    @Test
    fun `every MED9 calibration step opens its screen`() =
        verifyAllStepsForFamily(EcuPlatform.MED9, med9Bin, med9Xdf)

    @Test
    fun `every Motronic calibration step opens its screen`() =
        verifyAllStepsForFamily(EcuPlatform.MOTRONIC, motronicBin, motronicXdf)

    @Test
    @RequiresPrivateTestData
    fun `every MED17 404E calibration step including PFI Share opens its screen`() {
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        verifyAllStepsForFamily(EcuPlatform.MED17, bin, xdf)
    }

    @Test
    fun `VE Model and Signal Chain open the Optimizer on their respective inner tabs`() {
        LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf).use { car ->
            car.fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val nav = NavigationState()
            val chooser = FakeFileChooser()
            runReplayUiTest(size = Size(1600f, 1100f), testTimeout = 5.minutes) {
                showCarApp(chooser, nav)
                openStep(CalibrationStepId.SIGNAL_CHAIN)
                importOnTool(chooser, me7WotLogs)
                waitUntil("Optimizer analysis with WOT rows", timeoutMillis = 30_000) {
                    inStepContent(hasText("VE Model"))
                }

                // Opening VE Model selects the "VE Model" inner tab.
                openStep(CalibrationStepId.VE_MODEL)
                assertStepSelected(CalibrationStepId.VE_MODEL)
                waitUntil("VE Model inner tab selected", timeoutMillis = 30_000) {
                    onAllNodes(hasAnyAncestor(hasTestTag("step-content")) and hasText("VE Model"))
                        .fetchSemanticsNodes()
                        .any { it.config.getOrNull(SemanticsProperties.Selected) == true }
                }

                // Opening Signal Chain afterwards selects the "Signal chain" inner tab.
                openStep(CalibrationStepId.SIGNAL_CHAIN)
                assertStepSelected(CalibrationStepId.SIGNAL_CHAIN)
                waitUntil("Signal chain inner tab selected", timeoutMillis = 30_000) {
                    onAllNodes(hasAnyAncestor(hasTestTag("step-content")) and hasText("Signal chain"))
                        .fetchSemanticsNodes()
                        .any { it.config.getOrNull(SemanticsProperties.Selected) == true }
                }
            }
        }
    }

    @Test
    fun `draft banner renders exactly once on every car section and above step tabs on Calibration`() {
        LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf).use { car ->
            car.fixture.logLibrary.import(car.fixture.openCar!!, 0, listOf(me7Logs.first()))
            val storedLog = car.fixture.logLibrary.list(car.id, 0).first()
            // Create a draft so DraftBanner renders with tag "draft-banner".
            val carDir = car.fixture.store.carDir(car.id)
            car.fixture.drafts.create(data.project.draft.DraftCar(car.id, carDir), 0)
            car.fixture.controller.openCar(car.id)

            val nav = NavigationState()
            runReplayUiTest(size = Size(1500f, 1000f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), nav)

                val sections = listOf(
                    CarSection.Revisions,
                    CarSection.Logger,
                    CarSection.Plotter(),
                    CarSection.Calibration(CalibrationGroupId.FUELING),
                    CarSection.Simulate,
                    CarSection.Tools,
                    CarSection.Setup,
                    CarSection.RevisionLogs(0),
                    CarSection.LogDetail(storedLog.id),
                )

                for (section in sections) {
                    runOnUiThread { nav.openCarSection(section) }
                    waitForIdle()
                    waitUntil("draft-banner on $section", timeoutMillis = 30_000) {
                        onAllNodesWithTag("draft-banner").fetchSemanticsNodes().isNotEmpty()
                    }
                    val banners = onAllNodesWithTag("draft-banner").fetchSemanticsNodes()
                    assertEquals(1, banners.size, "Expected exactly 1 draft-banner on $section, found ${banners.size}")

                    if (section is CarSection.Calibration) {
                        val bannerBounds = banners.single().boundsInRoot
                        val stepBounds = onNodeWithTag("step-INJECTORS").fetchSemanticsNode().boundsInRoot
                        assertTrue(
                            bannerBounds.bottom <= stepBounds.top + 1f,
                            "Draft banner (${bannerBounds.bottom}) must sit above step-INJECTORS (${stepBounds.top})"
                        )
                    }
                }
            }
        }
    }
}
