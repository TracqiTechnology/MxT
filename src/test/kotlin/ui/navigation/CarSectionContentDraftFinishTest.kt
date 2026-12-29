package ui.navigation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.DraftCar
import di.LocalCarSession
import di.ProvideCarScope
import domain.port.ProjectWorkspaceRepository
import domain.session.CarSession
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import kotlinx.coroutines.flow.MutableStateFlow
import support.TestCarFixture
import support.onAllNodesWithTagExists
import support.runComposeUiTest
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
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

    /** The car's state as the page last drew it, which can be older than the car's while another thread changes it. */
    private class ShownWorkspace(real: ProjectWorkspaceRepository) : ProjectWorkspaceRepository by real {
        override val state = MutableStateFlow(real.state.value)
    }

    private lateinit var shown: ShownWorkspace

    /** Shows the KRKTE page; [behind] keeps its view of the car at [shown], else it follows the car. */
    private fun ComposeUiTest.showInjectors(behind: Boolean = false) {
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
                            val real = LocalCarSession.current!!
                            val session = remember(real) {
                                if (!behind) return@remember real
                                shown = ShownWorkspace(real.workspace)
                                CarSession(
                                    real.context, real.calibration, real.binWriter, real.settings, real.logs, real.sharedAxes,
                                    shown, real.simulator, real.plotter, real.loggerGateway, real.exporter, real.dispatchers,
                                )
                            }
                            CompositionLocalProvider(LocalCarSession provides session) {
                                CarSectionContent(CarSection.Calibration(CalibrationGroupId.FUELING), car, nav)
                            }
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
            showInjectors(behind = true)
            waitUntil(timeoutMillis = 15_000) { pageShown() }
            // Only the page itself remembers that its blend slider was opened.
            onNodeWithText("Apply Fuel Preset").performScrollTo().performClick()
            onNodeWithText("Ethanol Blend", substring = true).performClick()
            waitForIdle()
            assertTrue(onAllNodesWithTagExists("krkte-expert-toggle"), "the blend slider is open")

            // Finish runs off the UI thread. A redraw for its first step, the registered revision, can come when the
            // draft's BIN is gone already: the page then still has the draft's path. The car has that state for a moment
            // only, and its flow need not pass it on, so it is put together here.
            val onDraft = shown.state.value
            fixture.drafts.finish(DraftCar(carId, fixture.store.carDir(carId)), "Stage 1")
            assertTrue(!onDraft.binFile.exists(), "Finish removed the draft's BIN")
            // The car's state follows on whichever thread is passing on its last change, so it can come after finish() returns.
            val revisionBin = fixture.store.revisionBin(carId, 1).absolutePath
            waitUntil("the car is on the revision", timeoutMillis = 15_000) {
                fixture.workspace.state.value.let { it.revisions.size == 2 && it.binFile.absolutePath == revisionBin }
            }
            val finished = fixture.workspace.state.value
            assertEquals(1 to 2, onDraft.revisions.size to finished.revisions.size, "Finish registered the revision")
            assertEquals(revisionBin, finished.binFile.absolutePath, "the car is on it")
            val registered = onDraft.copy(revisions = finished.revisions)

            shown.state.value = registered
            waitForIdle()
            assertTrue(!setupRequiredShown(), "the revision's BIN is there")
            shown.state.value = finished
            waitForIdle()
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

    /** Moves [file] away while the page is open; the next redraw must send the user to Setup, and back once it returns. */
    private fun ComposeUiTest.assertSetupRequiredWithout(file: File) {
        showInjectors()
        waitUntil(timeoutMillis = 15_000) { pageShown() }
        val aside = File(file.path + ".aside")
        assertTrue(file.renameTo(aside), "${file.name} is moved away")
        fixture.store.updateCar(carId) { it.copy(vin = "WAUZZZ8D01A000001") }
        waitUntil(timeoutMillis = 5_000) { setupRequiredShown() }
        assertTrue(!pageShown())

        assertTrue(aside.renameTo(file), "${file.name} is back")
        fixture.store.updateCar(carId) { it.copy(vin = "WAUZZZ8D01A000002") }
        waitUntil(timeoutMillis = 15_000) { pageShown() }
    }

    @Test
    fun `the open page gives way to Setup when the car's only XDF is removed`() = runComposeUiTest {
        assertSetupRequiredWithout(fixture.workspace.state.value.xdfFile)
    }

    @Test
    fun `the open page gives way to Setup when the open revision's BIN is removed`() = runComposeUiTest {
        fixture.controller.openRevision(0)
        val bin = fixture.workspace.state.value.binFile
        assertEquals(fixture.store.revisionBin(carId, 0).absolutePath, bin.absolutePath)
        assertSetupRequiredWithout(bin)
    }

    @Test
    fun `the open page gives way to Setup when the draft's BIN is removed without Finish`() = runComposeUiTest {
        val bin = fixture.workspace.state.value.binFile
        assertEquals(File(fixture.store.carDir(carId), "draft").absolutePath, bin.absoluteFile.parent)
        assertTrue(fixture.store.revisionBin(carId, 0).isFile, "the revision it came from is there")
        assertSetupRequiredWithout(bin)
    }
}
