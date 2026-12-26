package ui.navigation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import data.project.CarContext
import di.ProvideCarScope
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import support.TestCarFixture
import support.onAllNodesWithTagExists
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/** What the page of an open car shows while its BIN is being switched, and when the BIN is missing. */
@OptIn(ExperimentalTestApi::class)
class CarSectionContentDraftFinishTest {
    private lateinit var fixture: TestCarFixture
    private lateinit var carId: String

    @BeforeTest
    fun setUp() {
        fixture = TestCarFixture()
        carId = fixture.openCar(
            family = EcuPlatform.ME7,
            bin = copyOf("example/me7/bin/8D0907551M-0002.bin"),
            xdf = copyOf("example/me7/xdf/8D0907551M-20190711.xdf"),
            carName = "S4",
            openDraft = true,
        ).car.id
    }

    @AfterTest
    fun tearDown() = fixture.close()

    private fun copyOf(path: String): File {
        val source = File(path)
        assertTrue(source.isFile, "missing fixture ${source.absolutePath}")
        return source.copyTo(File(fixture.root, source.name))
    }

    private fun ComposeUiTest.showInjectors() {
        val nav = NavigationState().apply {
            syncEcuFamily(EcuPlatform.ME7)
            syncCar(carId)
            syncOpen(hasCustomer = true, hasCar = true)
            openCarSection(CarSection.Calibration(CalibrationGroupId.FUELING))
            selectStep(CalibrationGroupId.FUELING, CalibrationStepId.INJECTORS)
        }
        val car = fixture.openCar!!
        setContent {
            MxTTheme {
                fixture.ProvideKoin {
                    CompositionLocalProvider(LocalNavigationState provides nav, LocalCarContext provides CarContext.forCar(car)) {
                        ProvideCarScope(carContext = CarContext.forCar(car), scopeKey = "car-$carId") {
                            CarSectionContent(CarSection.Calibration(CalibrationGroupId.FUELING), car, nav)
                        }
                    }
                }
            }
        }
    }

    private fun ComposeUiTest.pageShown() =
        onAllNodesWithText("Apply Fuel Preset").fetchSemanticsNodes().isNotEmpty()

    private fun ComposeUiTest.setupRequiredShown() =
        onAllNodesWithText("Setup Required").fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `the open page keeps its state when it redraws between a finished draft's removal and the switch to its revision`() =
        runComposeUiTest {
            showInjectors()
            waitUntil(timeoutMillis = 15_000) { pageShown() }
            // Only the page itself remembers that its blend slider was opened.
            onNodeWithText("Apply Fuel Preset").performScrollTo().performClick()
            onNodeWithText("Ethanol Blend", substring = true).performClick()
            waitForIdle()
            assertTrue(onAllNodesWithTagExists("krkte-expert-toggle"), "the blend slider is open")

            // Finish runs off the UI thread: it registers the revision, points the car at it and removes the draft.
            // The page redraws for the first step only after the draft's file is gone.
            val draftBin = fixture.workspace.state.value.binFile
            val finished = fixture.store.importRevision(carId, draftBin, "Stage 1", null, onTheCar = false, parent = 0)
            assertTrue(draftBin.delete(), "the draft's BIN is removed")
            waitForIdle()
            fixture.store.updateCar(carId) {
                it.copy(workingBin = fixture.store.revisionBin(carId, finished.number).absolutePath)
            }
            waitForIdle()

            assertTrue(!setupRequiredShown(), "the revision's BIN is there")
            assertTrue(onAllNodesWithTagExists("krkte-expert-toggle"), "the blend slider is still open")
        }

    @Test
    fun `a car whose BIN is missing says that Setup is required, and shows the page once a BIN is open`() = runComposeUiTest {
        val present = fixture.workspace.state.value.binFile
        fixture.workspace.selectBinFile(File(fixture.root, "gone.bin"))
        showInjectors()
        waitUntil(timeoutMillis = 5_000) { setupRequiredShown() }

        fixture.workspace.selectBinFile(present)
        waitUntil(timeoutMillis = 15_000) { pageShown() }
        assertTrue(!setupRequiredShown())
    }
}
