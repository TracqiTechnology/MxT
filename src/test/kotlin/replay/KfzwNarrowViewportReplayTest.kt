package replay

import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.model.EcuPlatform
import data.project.CarContext
import data.repository.CarSharedAxisWorkspace
import di.CarScopeOwner
import domain.port.SharedAxisWorkspace
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import org.junit.jupiter.api.Tag
import org.koin.dsl.module
import support.TestCarFixture
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The KFZW screen on ME7 551M 0002 (16-bit-load KFZW pair) in a 1100 x 800 window, the narrow
 * capture of the design review, with the calculator's "Apply to KFZW" bar showing: the
 * KFZW (Calculated, Editable) table must show a whole first data row (24 dp) under its axis header, in both
 * themes. The table gets what the fixed calculator card above it and the Write-to-Binary card
 * below it leave over, so this guards the theme's type and control sizes against crowding it out.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class KfzwNarrowViewportReplayTest : ReplayTestBase() {

    /** The part of the first data row of the KFZW (Calculated, Editable) table that is visible in a 1100 x 800 window, in px. */
    private fun visibleFirstRowPx(
        testFixture: TestCarFixture,
        darkTheme: Boolean,
        expectRefused: Boolean,
        recordCalculatorEdit: () -> Unit,
    ): Float {
        var visible = 0f
        runDesktopComposeUiTest(width = 1100, height = 800) {
            setContent {
                testFixture.ProvideKoin {
                    MxTTheme(darkTheme = darkTheme) {
                        val navigation = androidx.compose.runtime.remember {
                            NavigationState().also { it.openStep(CalibrationStepId.TORQUE_TIMING, "KFZW") }
                        }
                        MxTApp(navigation)
                    }
                }
            }
            waitForIdle()
            // Opening the car re-reads its BIN; the table is there once that has landed.
            waitUntil(timeoutMillis = 60_000) { onAllNodesWithTag("kfzw-calculated-cell-0-0").fetchSemanticsNodes().isNotEmpty() }
            // The calculator's edit is recorded once the open car has settled its BIN.
            recordCalculatorEdit()
            // The calculator's "Apply to KFZW" bar arrives from the shared-axis flow after the table: measure with it showing.
            waitUntil(timeoutMillis = 60_000) { onAllNodesWithText("Apply to KFZW").fetchSemanticsNodes().isNotEmpty() }
            waitForIdle()
            assertEquals(expectRefused, onAllNodesWithTag("write-target-reason").fetchSemanticsNodes().isNotEmpty())
            if (expectRefused) {
                assertTrue(onAllNodesWithText("Open the draft Rev. 2 to write").fetchSemanticsNodes().isNotEmpty())
            }
            // boundsInWindow is clipped by every ancestor, so a row that the cards around the table
            // squeeze out of view reports a short height.
            visible = onNodeWithTag("kfzw-calculated-cell-0-0").fetchSemanticsNode().layoutInfo.coordinates.boundsInWindow().height
        }
        return visible
    }

    private enum class BarState { OPEN_DRAFT, FINISHED, NO_DRAFT, FINISHED_WITH_OTHER_DRAFT }

    private fun assertShowsFirstWholeRow(darkTheme: Boolean, bar: BarState = BarState.OPEN_DRAFT) {
        val xdfSource = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")
        val binSource = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
        assertTrue(xdfSource.exists(), "XDF fixture missing: ${xdfSource.absolutePath}")
        assertTrue(binSource.exists(), "BIN fixture missing: ${binSource.absolutePath}")
        val tempXdf = File.createTempFile("mxt-replay-", ".xdf")
        val tempBin = File.createTempFile("mxt-replay-", ".bin")
        xdfSource.copyTo(tempXdf, overwrite = true)
        binSource.copyTo(tempBin, overwrite = true)

        var activeSharedAxes: CarSharedAxisWorkspace? = null
        val sharedAxisCaptureModule = module {
            scope<CarScopeOwner> {
                scoped<SharedAxisWorkspace> { (carContext: CarContext) ->
                    CarSharedAxisWorkspace(
                        calibration = get(),
                        binWriteGateway = get(),
                        platform = carContext.family,
                    ).also { activeSharedAxes = it }
                }
            }
        }

        try {
            TestCarFixture(extraModules = listOf(sharedAxisCaptureModule)).use { testFixture ->
                val opened = testFixture.openCar(
                    family = EcuPlatform.ME7,
                    bin = tempBin,
                    xdf = tempXdf,
                    openDraft = bar != BarState.NO_DRAFT,
                    awaitParse = false,
                    awaitDefinitions = false,
                    timeoutMs = AWAIT_TIMEOUT_MS,
                )
                when (bar) {
                    BarState.OPEN_DRAFT -> Unit
                    BarState.FINISHED -> testFixture.drafts.finish(opened.draftCar!!, "Layout check")
                    BarState.FINISHED_WITH_OTHER_DRAFT -> {
                        testFixture.drafts.finish(opened.draftCar!!, "Layout check")
                        testFixture.openDraft(awaitParse = false)
                        testFixture.controller.openRevision(1)
                    }
                    // A car whose draft was never created: R0 only, and R0 is what is open.
                    BarState.NO_DRAFT -> testFixture.controller.openRevision(0)
                }
                val expectedBin = when (bar) {
                    BarState.OPEN_DRAFT -> opened.draft!!.binFile
                    BarState.FINISHED, BarState.FINISHED_WITH_OTHER_DRAFT -> testFixture.store.revisionBin(opened.car.id, 1)
                    BarState.NO_DRAFT -> testFixture.store.revisionBin(opened.car.id, 0)
                }
                awaitFlow(
                    testFixture.calibration.state,
                    "tableDefinitions for ${xdfSource.name}",
                    AWAIT_TIMEOUT_MS,
                ) { state -> state.tableDefinitions.any { it.tableName == "KFZW (16-bit load)" } }
                val maps = awaitFlow(
                    testFixture.calibration.state,
                    "tables for ${binSource.name}",
                    AWAIT_TIMEOUT_MS,
                ) { state ->
                    TestCarFixture.sameFile(state.mapSource, expectedBin) &&
                        state.tables.any { it.first.tableName == "KFZW (16-bit load)" }
                }.tables
                testFixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
                val kfmiop = assertNotNull(maps.find { it.first.tableName == "KFMIOP" }, "KFMIOP map missing after load")

                // The state the calculator is in after a KFMIOP axis edit: its "Apply to KFZW" bar is showing.
                val visible = visibleFirstRowPx(testFixture, darkTheme, expectRefused = bar == BarState.FINISHED_WITH_OTHER_DRAFT) {
                    assertNotNull(activeSharedAxes, "CarScope SharedAxisWorkspace not initialized")
                        .setKfmiopEditedXAxis(kfmiop.second.xAxis.copyOf().also { it[it.lastIndex] += 5.0 })
                }
                assertTrue(visible >= 23.5f, "KFZW (Calculated, Editable) first data row shows only $visible of 24 px at 1100x800 ($bar)")
            }
        } finally {
            tempXdf.delete()
            tempBin.delete()
        }
    }

    @Test
    fun `the KFZW input table shows its first data row whole at 1100x800 in the dark theme`() {
        assertShowsFirstWholeRow(darkTheme = true)
        assertShowsFirstWholeRow(darkTheme = true, bar = BarState.FINISHED_WITH_OTHER_DRAFT)
    }

    @Test
    fun `the KFZW input table shows its first data row whole at 1100x800 in the light theme`() {
        assertShowsFirstWholeRow(darkTheme = false)
        assertShowsFirstWholeRow(darkTheme = false, bar = BarState.FINISHED_WITH_OTHER_DRAFT)
    }

    @Test
    fun `the KFZW input table shows its first data row whole at 1100x800 in the dark theme once the draft is finished`() =
        assertShowsFirstWholeRow(darkTheme = true, bar = BarState.FINISHED)

    @Test
    fun `the KFZW input table shows its first data row whole at 1100x800 in the light theme once the draft is finished`() =
        assertShowsFirstWholeRow(darkTheme = false, bar = BarState.FINISHED)

    @Test
    fun `the KFZW input table shows its first data row whole at 1100x800 in the dark theme on a car with no draft`() =
        assertShowsFirstWholeRow(darkTheme = true, bar = BarState.NO_DRAFT)

    @Test
    fun `the KFZW input table shows its first data row whole at 1100x800 in the light theme on a car with no draft`() =
        assertShowsFirstWholeRow(darkTheme = false, bar = BarState.NO_DRAFT)

}
