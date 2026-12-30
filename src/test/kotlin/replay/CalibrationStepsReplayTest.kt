package replay

import androidx.compose.ui.test.isSelected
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
import ui.navigation.label
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * End-to-end verification of the rail groups, step tabs, screen routing, PFI Share gating, and single draft-bar
 * placement across every section of an open car.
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
                    else hasTestTag("krkte-write-band")
                )
                CalibrationStepId.PFI_SHARE -> inStepContent(hasTestTag("med17-pfi-share-page"))
                CalibrationStepId.FUEL_TRIM -> inStepContent(hasTestTag("fuel-trim-page"))
                CalibrationStepId.MAF -> inStepContent(hasTestTag("maf-tab-0"))
                CalibrationStepId.LAMBDA_TARGET -> inStepContent(hasTestTag("lambda-target-page"))
                CalibrationStepId.MAP_SENSOR -> inStepContent(hasTestTag("map-wizard-v1"))
                CalibrationStepId.VE_MODEL -> inStepContent(hasTestTag("vemodel-write-band"))
                CalibrationStepId.ALPHA_N -> inStepContent(hasTestTag("alphan-write-band"))
                CalibrationStepId.DISPLACEMENT -> inStepContent(hasTestTag("displacement-write-band"))
                CalibrationStepId.TORQUE_TIMING -> inStepContent(hasTestTag("torque-timing-page"))
                CalibrationStepId.BOOST_REQUEST -> inStepContent(hasTestTag("plsol-view-pills") or hasText("Request"))
                CalibrationStepId.THROTTLE_HANDOFF -> inStepContent(hasText("Boost Chart"))
                CalibrationStepId.BOOST_CONTROL -> inStepContent(hasTestTag("ldrpid-views") or hasTestTag("ldrpid-platform-unsupported"))
                CalibrationStepId.INTAKE_TEMP -> inStepContent(hasTestTag("iat-title"))
                CalibrationStepId.PRESSURE_SENSORS -> inStepContent(hasTestTag("pressure-sensors-page"))
                CalibrationStepId.REV_LIMIT -> inStepContent(hasTestTag("rev-limit-page-write-band"))
                CalibrationStepId.IDLE -> inStepContent(hasTestTag("idle-page-write-band"))
                CalibrationStepId.SPEED_LIMIT -> inStepContent(hasTestTag("speed-limit-page-write-band"))
                CalibrationStepId.WHEELS_GEARS -> inStepContent(hasTestTag("wheels-gears-page-write-band"))
                CalibrationStepId.TRACTION -> inStepContent(hasTestTag("traction-page-write-band"))
                else -> error("No screen marker is written down for $step")
            }
        }
        // Check pills of TORQUE_TIMING
        if (step == CalibrationStepId.TORQUE_TIMING) {
            openStep(step, workflow.nomenclature.kfmiopLabel)
            waitUntil("$family torque pill", timeoutMillis = 30_000) {
                inStepContent(hasTestTag("torque-timing-write-band") or hasTestTag("kfmiop-platform-unsupported"))
            }
            openStep(step, "KFZW")
            waitUntil("$family KFZW view", timeoutMillis = 30_000) {
                inStepContent(hasTestTag("torque-timing-pill-kfzw") and isSelected()) && inStepContent(hasTestTag("torque-timing-map-plate"))
            }
            if (family == EcuPlatform.MED17) {
                assertTrue(!inStepContent(hasTestTag("torque-timing-pill-kfzwop")))
            } else {
                openStep(step, workflow.nomenclature.kfzwopLabel)
                waitUntil("$family KFZWOP view", timeoutMillis = 30_000) {
                    inStepContent(hasTestTag("torque-timing-pill-kfzwop") and isSelected()) && inStepContent(hasTestTag("torque-timing-map-plate"))
                }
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

    private fun verifyAllStepsForFamily(
        family: EcuPlatform,
        bin: File,
        xdf: File,
        absent: Set<CalibrationStepId> = emptySet(),
    ) {
        LogsCar.install(family, bin, xdf).use {
            val nav = NavigationState()
            runReplayUiTest(size = Size(1600f, 1100f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), nav)
                val workflow = EcuModules.forPlatform(family).workflow
                for (group in workflow.calibrationGroups) {
                    val offered = group.steps - absent
                    if (offered.isEmpty()) {
                        onNodeWithTag("rail-sub-${group.id.label}").assertDoesNotExist()
                        continue
                    }
                    for (step in offered) {
                        openStep(step)
                        assertStepSelected(step)
                        assertScreenMarkerFor(step, family)
                    }
                    for (step in group.steps.filter { it in absent }) {
                        onNodeWithTag("step-${step.name}").assertDoesNotExist()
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
        verifyAllStepsForFamily(EcuPlatform.MED9, med9Bin, med9Xdf, absent = setOf(CalibrationStepId.VE_MODEL))

    @Test
    fun `every Motronic calibration step opens its screen`() =
        verifyAllStepsForFamily(
            EcuPlatform.MOTRONIC, motronicBin, motronicXdf,
            absent = setOf(CalibrationStepId.INJECTORS, CalibrationStepId.ALPHA_N), // This XDF lists MLHFM alone.
        )

    @Test
    @RequiresPrivateTestData
    fun `every MED17 404E calibration step including PFI Share opens its screen`() {
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        verifyAllStepsForFamily(EcuPlatform.MED17, bin, xdf)
    }

    @Test
    fun `VE Model and Boost Control each open their own page`() {
        LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf).use { car ->
            car.fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val nav = NavigationState()
            val chooser = FakeFileChooser()
            runReplayUiTest(size = Size(1600f, 1100f), testTimeout = 5.minutes) {
                showCarApp(chooser, nav)
                openStep(CalibrationStepId.BOOST_CONTROL)
                importOnTool(chooser, me7WotLogs)
                waitUntil("Boost Control's page", timeoutMillis = 30_000) {
                    inStepContent(hasTestTag("ldrpid-views"))
                }

                openStep(CalibrationStepId.VE_MODEL)
                assertStepSelected(CalibrationStepId.VE_MODEL)
                waitUntil("the VE Model page", timeoutMillis = 30_000) {
                    inStepContent(hasTestTag("vemodel-screen")) && !inStepContent(hasTestTag("ldrpid-views"))
                }

                openStep(CalibrationStepId.BOOST_CONTROL)
                assertStepSelected(CalibrationStepId.BOOST_CONTROL)
                waitUntil("Boost Control again", timeoutMillis = 30_000) {
                    inStepContent(hasTestTag("ldrpid-views")) && !inStepContent(hasTestTag("vemodel-screen"))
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
