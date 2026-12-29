package ui.navigation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.project.Car
import domain.session.CarFlow
import domain.session.FlowStop
import domain.session.StepStatus
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.INJECTORS
import support.RealWiringTestBase.Companion.ME7_BIN
import support.RealWiringTestBase.Companion.ME7_PROFILE
import support.RealWiringTestBase.Companion.ME7_XDF
import support.TestCarFixture
import support.runComposeUiTest
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class CalibrationFlowDotsTest {
    @Test
    fun `rail tab and pill expose the stop status`() {
        TestCarFixture().use { fixture ->
            val stock = File(ME7_BIN).copyTo(File(fixture.root, "status-source.bin"))
            val opened = fixture.openCar(bin = stock, xdf = File(ME7_XDF), carName = "First")
            fixture.applyBundledProfile(ME7_PROFILE)

            runComposeUiTest {
                val state = mutableStateOf(CarFlow(linkedMapOf(
                    FlowStop(INJECTORS, "KRKTE") to StepStatus.READY,
                    FlowStop(INJECTORS, "TVUB") to StepStatus.DONE,
                    FlowStop(INJECTORS, "TEMIN") to StepStatus.READY,
                    FlowStop(INJECTORS, "FKKVS") to StepStatus.DONE,
                )))
                val nav = NavigationState().apply {
                    syncOpen(hasCustomer = true, hasCar = true)
                    navigateToCar(CarSection.Revisions)
                }
                val ready = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Ready to write")
                val written = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Written")
                val blank = SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme {
                            CompositionLocalProvider(LocalCarFlow provides state.value) {
                                Row {
                                    ProjectRail(nav, nav.screen, isConfigured = true)
                                    val screen = nav.screen
                                    if (screen is AppScreen.Car) CarSectionContent(screen.section, opened.car, nav)
                                }
                            }
                        }
                    }
                }

                onNodeWithTag("rail-sub-Fueling").assert(ready).performClick()
                waitUntil(timeoutMillis = 20_000) {
                    onAllNodes(hasTestTag("step-INJECTORS") and ready).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("fueling-tab-krkte").assert(ready)
                onNodeWithTag("fueling-tab-tvub").assert(written)
                onNodeWithTag("fueling-tab-temin").assert(ready)
                onNodeWithTag("fueling-tab-fkkvs").assert(written)

                runOnIdle { state.value = CarFlow(mapOf(FlowStop(INJECTORS, "FKKVS") to StepStatus.DONE)) }
                onNodeWithTag("rail-sub-Fueling").assert(written)
                onNodeWithTag("step-INJECTORS").assert(written)
                onNodeWithTag("fueling-tab-krkte").assert(blank)

            }
        }
    }

    @Test
    fun `switching cars never shows the outgoing car's amber rail dot`() {
        TestCarFixture().use { fixture ->
            val stock = File(ME7_BIN).copyTo(File(fixture.root, "switch-source.bin"))
            val other = fixture.openCar(bin = stock, xdf = File(ME7_XDF), carName = "Other", profileName = Car.NO_PROFILE)
            val first = fixture.openCar(bin = stock, xdf = File(ME7_XDF), carName = "First")
            fixture.applyBundledProfile(ME7_PROFILE)
            fixture.settings.updateHardware { it.copy(injectorCcMin = 550.0) }

            runComposeUiTest {
                val ready = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Ready to write")
                val blank = SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
                val nav = NavigationState().apply { navigateToCar(CarSection.Revisions) }
                setContent { fixture.ProvideKoin { MxTTheme { MxTApp(nav) } } }
                waitUntil(timeoutMillis = 20_000) {
                    onAllNodes(hasTestTag("rail-sub-Fueling") and ready).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("rail-car-${other.car.id}").performClick()
                onNodeWithTag("rail-sub-Fueling").assert(blank)
                onNodeWithTag("rail-car-${first.car.id}").performClick()
                waitUntil(timeoutMillis = 20_000) {
                    onAllNodes(hasTestTag("rail-sub-Fueling") and ready).fetchSemanticsNodes().isNotEmpty()
                }
            }
        }
    }

}
