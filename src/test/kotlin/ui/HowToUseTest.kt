package ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import data.project.CarDefinitions
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.registry.EcuModules
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import support.runComposeUiTest
import ui.navigation.AppScreen
import ui.navigation.CarSection
import ui.navigation.NavigationState
import ui.navigation.ProjectRail
import ui.navigation.ToolsTab
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** "How to use" replaces the instructions the screens used to carry, so every one has to lead to a section that is there. */
@OptIn(ExperimentalTestApi::class)
class HowToUseTest {

    @Test
    fun `every calibration step and pill view of every ECU leads to its own section and covers all baseline anchors`() {
        var listedSteps = 0
        val resolvedAnchors = mutableSetOf<String>()

        for (module in EcuModules.all) {
            val workflow = module.workflow
            for (group in workflow.calibrationGroups) {
                for (step in group.steps) {
                    listedSteps++
                    val views: List<String?> = when {
                        step == CalibrationStepId.INJECTORS && workflow.capabilities.hasDualInjection ->
                            listOf("Fueling", "Dual Injection")
                        step == CalibrationStepId.TORQUE_TIMING ->
                            listOf(workflow.nomenclature.kfmiopLabel, workflow.nomenclature.kfzwopLabel, "KFZW")
                        else -> listOf(null)
                    }
                    for (view in views) {
                        val guide = workflow.stepGuide(step, view)
                        assertTrue('#' in guide, "${module.platform} $step ($view) has no section of its own: $guide")
                        assertSection(guide, "${module.platform} $step ($view)")
                        if (module.platform == EcuPlatform.ME7 && step == CalibrationStepId.VE_MODEL) {
                            assertEquals("documentation/me7-calibration-guide.md#ve-model", guide, "VE Model has its own section")
                        }
                        resolvedAnchors += guide
                    }
                }
            }
        }
        assertEquals(45, listedSteps, "19 steps on ME7, 10 on MED17, 10 on MED9 and 6 on Motronic")

        val expectedAnchors = setOf(
            // ME7 (11 baseline tab anchors + VE Model + Signal Chain + Displacement)
            "documentation/me7-calibration-guide.md#ve-model",
            "documentation/me7-calibration-guide.md#displacement",
            "documentation/me7-calibration-guide.md#fueling-krkte--injector-scaling",
            "documentation/me7-calibration-guide.md#closed-loop-mlhfm",
            "documentation/me7-calibration-guide.md#open-loop-mlhfm",
            "documentation/me7-calibration-guide.md#lambda-target",
            "documentation/me7-calibration-guide.md#plsol---pressure-to-load-conversion",
            "documentation/me7-calibration-guide.md#kfmiop-loadfill-to-torque",
            "documentation/me7-calibration-guide.md#kfzwop-optimal-ignition-timing",
            "documentation/me7-calibration-guide.md#kfvpdksd-throttle-transition",
            "documentation/me7-calibration-guide.md#wdkugdn-throttle-body-choke-point",
            "documentation/me7-calibration-guide.md#ldrpid-feed-forward-pid",
            "documentation/me7-calibration-guide.md#intake-temp",
            "documentation/me7-calibration-guide.md#limits--map",
            "documentation/me7-calibration-guide.md#optimizer",
            "documentation/me7-calibration-guide.md#rev-limit",
            "documentation/me7-calibration-guide.md#idle",
            "documentation/me7-calibration-guide.md#speed-limit",
            "documentation/me7-calibration-guide.md#wheels--gears",
            "documentation/me7-calibration-guide.md#traction",
            // MED17 (7 baseline tab anchors + Optimizer + Range + Pressure Sensors)
            "documentation/med17-calibration-guide.md#range-stretch-the-axes-the-logs-run-past",
            "documentation/med17-calibration-guide.md#fueling-krkate--injector-scaling",
            "documentation/med17-calibration-guide.md#dual-injection-krkate_pfi--krkate_gdi",
            "documentation/med17-calibration-guide.md#fuel-trim-rk_w-correction",
            "documentation/med17-calibration-guide.md#lambda-target",
            "documentation/med17-calibration-guide.md#pressure-sensors",
            "documentation/med17-calibration-guide.md#plsol-pressure-to-load-conversion",
            "documentation/med17-calibration-guide.md#kflmiop-loadfill-to-torque",
            "documentation/med17-calibration-guide.md#kfzwop-optimal-ignition-timing",
            "documentation/med17-calibration-guide.md#ldrpid-feed-forward-pid",
            "documentation/med17-calibration-guide.md#optimizer-med17",
            // MED9 (8 unique baseline tab anchors covering 9 tabs + Optimizer)
            "technical/med9/med9-tuning-workflow.md#fueling-krkate-and-injector-scaling",
            "technical/med9/med9-tuning-workflow.md#closed-loop-and-open-loop-not-available",
            "technical/med9/med9-tuning-workflow.md#plsol-pressure-to-load",
            "technical/med9/med9-tuning-workflow.md#kfmiop-optimal-torque",
            "technical/med9/med9-tuning-workflow.md#kfzwop-and-kfzw-ignition",
            "technical/med9/med9-tuning-workflow.md#kfvpdkld-max-permissible-pressure-ratio",
            "technical/med9/med9-tuning-workflow.md#wdkugdn-throttle-angle-without-restriction",
            "technical/med9/med9-tuning-workflow.md#ldrpid-boost-control-linearization",
            "technical/med9/med9-tuning-workflow.md#optimizer",
            // Motronic (6 unique baseline tab anchors covering 7 tabs; no Optimizer)
            "technical/motronic/motronic-tuning-workflow.md#fueling",
            "technical/motronic/motronic-tuning-workflow.md#closed-loop-and-open-loop-mlhfm-correction",
            "technical/motronic/motronic-tuning-workflow.md#kfmdopt-kfmiop",
            "technical/motronic/motronic-tuning-workflow.md#kfzwopt-and-kfzw-ignition",
            "technical/motronic/motronic-tuning-workflow.md#kftlws-wdkugdn",
            "technical/motronic/motronic-tuning-workflow.md#ldrpid",
        )
        assertEquals(expectedAnchors, resolvedAnchors)
    }

    @Test
    fun `the Simulator and every tool lead to a section`() {
        for (tool in ToolsTab.entries) assertSection(tool.guide, tool.label)
        assertSection("README.md#6-preview-the-draft-in-the-simulator", "Simulate")
    }

    @Test
    fun `the rail footer opens the open step, Simulate and Tools guides and hides on Revisions`(@TempDir dir: File) {
        val fixture = TestCarFixture(dir)
        try {
            val customer = fixture.ensureCustomer("Owner")
            fixture.controller.openCustomer(customer.id)
            val bin = File(dir, "s4.bin").apply { writeBytes(ByteArray(16)) }
            val xdf = File(dir, "s4.xdf").apply { writeText("<XDFFORMAT/>") }
            val car = fixture.store.createCar(
                customerId = customer.id,
                name = "S4",
                family = EcuPlatform.ME7,
                stockBin = bin,
                definitions = CarDefinitions(xdf = xdf.absolutePath),
                profileName = null,
                partNumber = null,
            )
            fixture.controller.openCar(car.id)

            val nav = NavigationState(initialEcuPlatform = EcuPlatform.ME7).apply {
                syncOpen(hasCustomer = true, hasCar = true)
                syncCar(car.id)
                openStep(CalibrationStepId.BOOST_CONTROL)
            }
            val opened = mutableListOf<String>()

            runComposeUiTest {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = true) {
                            CompositionLocalProvider(LocalUriHandler provides object : UriHandler {
                                override fun openUri(uri: String) { opened += uri }
                            }) {
                                ProjectRail(navState = nav, screen = nav.screen, isConfigured = true)
                            }
                        }
                    }
                }
                waitForIdle()

                // Calibration step: ME7 BOOST_CONTROL -> LDRPID guide
                onNodeWithTag("how-to-use").assertIsDisplayed().performClick()
                assertEquals(
                    listOf("https://github.com/TracqiTechnology/MxT/blob/master/documentation/me7-calibration-guide.md#ldrpid-feed-forward-pid"),
                    opened,
                )

                // Simulate
                runOnUiThread { nav.navigateToSimulate() }
                waitForIdle()
                onNodeWithTag("how-to-use").assertIsDisplayed().performClick()
                assertEquals(
                    "https://github.com/TracqiTechnology/MxT/blob/master/README.md#6-preview-the-draft-in-the-simulator",
                    opened.last(),
                )

                // Tools
                runOnUiThread { nav.navigateToTools(ToolsTab.AXIS_RESCALER) }
                waitForIdle()
                onNodeWithTag("how-to-use").assertIsDisplayed().performClick()
                assertEquals(
                    "https://github.com/TracqiTechnology/MxT/blob/master/README.md#axis-rescaler",
                    opened.last(),
                )

                // Logger
                runOnUiThread { nav.openCarSection(CarSection.Logger) }
                waitForIdle()
                onNodeWithTag("how-to-use").assertIsDisplayed().assertTextContains("Logger", substring = true).performClick()
                assertEquals(
                    "https://github.com/TracqiTechnology/MxT/blob/master/README.md#data-logger",
                    opened.last(),
                )

                // Revisions: no footer
                runOnUiThread { nav.openCarSection(CarSection.Revisions) }
                waitForIdle()
                onNodeWithTag("how-to-use").assertDoesNotExist()
            }
        } finally {
            fixture.close()
        }
    }

    /** The step opens on the timing page, so its guide has to be the timing section until the user picks the torque pill. */
    @Test
    fun `on Torque and Timing the footer leads to the section of the page that is showing`(@TempDir dir: File) {
        val timingAndTorque = mapOf(
            EcuPlatform.ME7 to ("documentation/me7-calibration-guide.md#kfzwop-optimal-ignition-timing" to
                "documentation/me7-calibration-guide.md#kfmiop-loadfill-to-torque"),
            EcuPlatform.MED17 to ("documentation/med17-calibration-guide.md#kfzwop-optimal-ignition-timing" to
                "documentation/med17-calibration-guide.md#kflmiop-loadfill-to-torque"),
            EcuPlatform.MED9 to ("technical/med9/med9-tuning-workflow.md#kfzwop-and-kfzw-ignition" to
                "technical/med9/med9-tuning-workflow.md#kfmiop-optimal-torque"),
            EcuPlatform.MOTRONIC to ("technical/motronic/motronic-tuning-workflow.md#kfzwopt-and-kfzw-ignition" to
                "technical/motronic/motronic-tuning-workflow.md#kfmdopt-kfmiop"),
        )
        assertEquals(EcuModules.all.map { it.platform }.toSet(), timingAndTorque.keys)
        for ((family, guides) in timingAndTorque) {
            val fixture = TestCarFixture(File(dir, family.name).apply { mkdirs() })
            try {
                val customer = fixture.ensureCustomer("Owner")
                fixture.controller.openCustomer(customer.id)
                val bin = File(dir, "${family.name}.bin").apply { writeBytes(ByteArray(16)) }
                val xdf = File(dir, "${family.name}.xdf").apply { writeText("<XDFFORMAT/>") }
                val car = fixture.store.createCar(
                    customerId = customer.id, name = family.name, family = family, stockBin = bin,
                    definitions = CarDefinitions(xdf = xdf.absolutePath), profileName = null, partNumber = null,
                )
                fixture.controller.openCar(car.id)
                val nav = NavigationState(initialEcuPlatform = family).apply {
                    syncOpen(hasCustomer = true, hasCar = true)
                    syncCar(car.id)
                    openStep(CalibrationStepId.TORQUE_TIMING)
                }
                val opened = mutableListOf<String>()
                runComposeUiTest {
                    setContent {
                        fixture.ProvideKoin {
                            MxTTheme(darkTheme = true) {
                                CompositionLocalProvider(LocalUriHandler provides object : UriHandler {
                                    override fun openUri(uri: String) { opened += uri }
                                }) {
                                    ProjectRail(navState = nav, screen = nav.screen, isConfigured = true)
                                }
                            }
                        }
                    }
                    waitForIdle()
                    onNodeWithTag("how-to-use").performClick()
                    val kfzwopPill = EcuModules.forPlatform(family).workflow.nomenclature.kfzwopLabel
                    runOnUiThread { nav.selectStepView(CalibrationStepId.TORQUE_TIMING, kfzwopPill) }
                    waitForIdle()
                    onNodeWithTag("how-to-use").performClick()
                }
                assertEquals(
                    listOf(guides.second, guides.first).map { "https://github.com/TracqiTechnology/MxT/blob/master/$it" },
                    opened,
                    "$family: the torque pill the step opens on, then the timing pill",
                )
            } finally {
                fixture.close()
            }
        }
    }

    /** GitHub's anchor of a heading: lower case, punctuation dropped, every space a hyphen. */
    private fun assertSection(guide: String, what: String) {
        val file = File(guide.substringBefore('#'))
        assertTrue(file.isFile, "$what leads to $file, which is not in the repository")
        val anchors = file.readLines().filter { it.matches(Regex("#{1,6} .*")) }
            .map { line -> line.trimStart('#').trim().lowercase().filter { it.isLetterOrDigit() || it in " -_" }.replace(' ', '-') }
        assertTrue(guide.substringAfter('#') in anchors, "$what leads to $guide, and the file has no such section")
    }
}
