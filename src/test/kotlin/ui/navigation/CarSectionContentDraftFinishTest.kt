package ui.navigation

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.DraftCar
import data.project.draft.ParentLogs
import di.ProvideCarScope
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import support.TestCarFixture
import support.onAllNodesWithTagExists
import ui.theme.MxTTheme
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class CarSectionContentDraftFinishTest {
    private lateinit var root: File
    private lateinit var fixture: TestCarFixture
    private lateinit var carId: String
    private lateinit var draftCar: DraftCar

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("car_section_finish_").toFile()
        val projectRoot = File("").absoluteFile
        val srcBin = File(projectRoot, "example/me7/bin/8D0907551M-0002.bin")
        val srcXdf = File(projectRoot, "example/me7/xdf/8D0907551M-20190711.xdf")
        assertTrue(srcBin.isFile, "Missing public ME7 BIN fixture: ${srcBin.absolutePath}")
        assertTrue(srcXdf.isFile, "Missing public ME7 XDF fixture: ${srcXdf.absolutePath}")
        val bin = File(root, srcBin.name).also { srcBin.copyTo(it, overwrite = true) }
        val xdf = File(root, srcXdf.name).also { srcXdf.copyTo(it, overwrite = true) }

        fixture = TestCarFixture.unconfined()
        fixture.controller.draftService.parentLogs = ParentLogs.Unavailable
        val opened = fixture.openCar(
            family = EcuPlatform.ME7,
            bin = bin,
            xdf = xdf,
            carName = "me7-finish-race",
            openDraft = true,
        )
        carId = opened.car.id
        draftCar = DraftCar(carId, fixture.store.carDir(carId))
    }

    @AfterTest
    fun tearDown() {
        if (::fixture.isInitialized) fixture.close()
        if (::root.isInitialized) root.deleteRecursively()
    }

    @Test
    fun `deleting draft BIN before workspace switches path keeps calibration page and remembered state alive`() =
        runComposeUiTest {
            val nav = NavigationState().apply {
                syncEcuFamily(EcuPlatform.ME7)
                syncCar(carId)
                syncOpen(hasCustomer = true, hasCar = true)
                openCarSection(CarSection.Calibration(CalibrationGroupId.FUELING))
                selectStep(CalibrationGroupId.FUELING, CalibrationStepId.FUEL_TRIM)
            }
            val openDraftBin = fixture.workspace.state.value.binFile
            assertTrue(openDraftBin.isFile, "Draft BIN should exist before simulated finish")

            setContent {
                val activeCar = fixture.store.car(carId)
                val ctx = CarContext.forCar(activeCar)
                MxTTheme {
                    fixture.ProvideKoin {
                        CompositionLocalProvider(
                            LocalNavigationState provides nav,
                            LocalCarContext provides ctx,
                        ) {
                            ProvideCarScope(carContext = ctx, scopeKey = "car-$carId") {
                                CarSectionContent(
                                    section = CarSection.Calibration(CalibrationGroupId.FUELING),
                                    car = activeCar,
                                    nav = nav,
                                )
                            }
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 15_000L) { onAllNodesWithTagExists("step-content") }
            waitUntil(timeoutMillis = 15_000L) {
                onAllNodesWithText("Filter settings").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(0, onAllNodesWithText("Setup Required").fetchSemanticsNodes().size)

            // Expand a section whose open/closed flag lives only in remembered UI state.
            onNodeWithText("Filter settings").performClick()
            waitForIdle()
            assertTrue(
                onAllNodesWithText("Hide").fetchSemanticsNodes().isNotEmpty() ||
                    onAllNodesWithText("Min RPM").fetchSemanticsNodes().isNotEmpty(),
                "Expected Filter settings panel to expand before simulated finish",
            )

            // Simulate DraftService.finish interleaving on IO:
            // 1. Register revision (which triggers workspace state updates keeping old draft BIN path).
            val rev1 = fixture.store.addRevision(carId, "Rev 1", parent = 0, binFile = openDraftBin)
            // 2. Delete the draft folder before the new revision path arrives in workspace state.
            assertTrue(openDraftBin.delete(), "Expected draft BIN deletion to succeed")
            // 3. Cause a workspace state emission while binFile still points to the deleted draft path.
            fixture.workspace.setVin("WAUZZZ8D0XA000001")
            waitForIdle()

            // Must NOT tear down the calibration page into Setup Required.
            assertEquals(
                0,
                onAllNodesWithText("Setup Required").fetchSemanticsNodes().size,
                "CarSectionContent disposed the calibration page during draft finish window",
            )

            // 4. Switch workspace path to the newly registered revision.
            fixture.workspace.selectBinFile(rev1.binFile)
            waitForIdle()
            assertEquals(0, onAllNodesWithText("Setup Required").fetchSemanticsNodes().size)
            assertTrue(
                onAllNodesWithText("Hide").fetchSemanticsNodes().isNotEmpty() ||
                    onAllNodesWithText("Min RPM").fetchSemanticsNodes().isNotEmpty(),
                "Expected expanded Filter settings state to survive draft finish path switch",
            )
        }

    @Test
    fun `opening a car whose BIN is missing still shows Setup Required`() = runComposeUiTest {
        val missingBin = File(root, "does-not-exist.bin")
        assertFalse(missingBin.exists())
        fixture.workspace.selectBinFile(missingBin)

        val nav = NavigationState().apply {
            syncEcuFamily(EcuPlatform.ME7)
            syncCar(carId)
            syncOpen(hasCustomer = true, hasCar = true)
            openCarSection(CarSection.Calibration(CalibrationGroupId.FUELING))
        }

        setContent {
            val activeCar = fixture.store.car(carId)
            val ctx = CarContext.forCar(activeCar)
            MxTTheme {
                fixture.ProvideKoin {
                    CompositionLocalProvider(
                        LocalNavigationState provides nav,
                        LocalCarContext provides ctx,
                    ) {
                        ProvideCarScope(carContext = ctx, scopeKey = "car-$carId") {
                            CarSectionContent(
                                section = CarSection.Calibration(CalibrationGroupId.FUELING),
                                car = activeCar,
                                nav = nav,
                            )
                        }
                    }
                }
            }
        }

        waitUntil(timeoutMillis = 5_000L) {
            onAllNodesWithText("Setup Required").fetchSemanticsNodes().isNotEmpty()
        }
    }
}
