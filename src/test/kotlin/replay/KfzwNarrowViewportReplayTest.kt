package replay

import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.model.EcuPlatform
import data.preferences.SharedAxisPreferences
import data.preferences.bin.BinFilePreferences
import data.project.CurrentProject
import data.project.draft.DraftCar
import data.project.draft.Drafts
import org.junit.jupiter.api.Tag
import ui.navigation.CalibrationTab
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The KFZW screen on ME7 551M 0002 (16-bit-load KFZW pair) in a 1100 x 800 window, the narrow
 * capture of the design review, with the calculator's "Apply to KFZW" bar showing: the
 * KFZW (Input) table must show a whole first data row (24 dp) under its axis header, in both
 * themes. The table gets what the fixed calculator card above it and the Write-to-Binary card
 * below it leave over, so this guards the theme's type and control sizes against crowding it out.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class KfzwNarrowViewportReplayTest : ReplayTestBase() {

    private fun loadMe7() = loadTune(
        platform = EcuPlatform.ME7,
        xdfSource = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"),
        binSource = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"),
        profileResource = "/profiles/MBox.mxtprofile.json",
        xdfReady = { defs -> defs.any { it.tableName == "KFZW (16-bit load)" } },
        mapsReady = { maps -> maps.any { it.first.tableName == "KFZW (16-bit load)" } },
    )

    /** The part of the first data row of the KFZW (Input) table that is visible in a 1100 x 800 window, in px. */
    private fun visibleFirstRowPx(darkTheme: Boolean, expectNoDraft: Boolean, recordCalculatorEdit: () -> Unit): Float {
        var visible = 0f
        runDesktopComposeUiTest(width = 1100, height = 800) {
            setContent {
                MxTTheme(darkTheme = darkTheme) {
                    val navigation = androidx.compose.runtime.remember {
                        NavigationState().also { it.navigateToCalibration(CalibrationTab.KFZW) }
                    }
                    MxTApp(navigation)
                }
            }
            waitForIdle()
            // Opening the car re-reads its BIN; the table is there once that has landed.
            waitUntil(timeoutMillis = 60_000) { onAllNodesWithTag("kfzw-input-cell-0-0").fetchSemanticsNodes().isNotEmpty() }
            // The calculator's edit is recorded once the open car has settled its BIN: opening a car re-points
            // the BIN preference, which clears an edit recorded earlier.
            recordCalculatorEdit()
            // The calculator's "Apply to KFZW" bar arrives from the shared-axis flow after the table: measure with it showing.
            waitUntil(timeoutMillis = 60_000) { onAllNodesWithText("Apply to KFZW").fetchSemanticsNodes().isNotEmpty() }
            waitForIdle()
            // The write button names no draft: the bars and notes of the no-draft states are what the layout carries.
            if (expectNoDraft) assertTrue(onAllNodesWithTag("write-target-reason").fetchSemanticsNodes().isNotEmpty(), "no write-target reason shown")
            // boundsInWindow is clipped by every ancestor, so a row that the cards around the table
            // squeeze out of view reports a short height.
            visible = onNodeWithTag("kfzw-input-cell-0-0").fetchSemanticsNode().layoutInfo.coordinates.boundsInWindow().height
        }
        return visible
    }

    /** What the draft bar above Calibration shows: the open draft's bar, or the no-draft bar (after Finish, or never a draft). */
    private enum class BarState { OPEN_DRAFT, FINISHED, NO_DRAFT }

    private fun assertShowsFirstWholeRow(darkTheme: Boolean, bar: BarState = BarState.OPEN_DRAFT) {
        val tune = loadMe7()
        // The session's car comes with its draft open; the no-draft states are reached from it.
        val car = ReplayCar.install()
        val draftCar = DraftCar(car.id, CurrentProject.store.value.carDir(car.id))
        when (bar) {
            BarState.OPEN_DRAFT -> Unit
            BarState.FINISHED -> Drafts.finish(draftCar, "Layout check")
            // A car whose draft was never created: R0 only, and R0 is what is open.
            BarState.NO_DRAFT -> {
                File(draftCar.dir, "draft").deleteRecursively()
                BinFilePreferences.setFile(CurrentProject.store.value.revisionBin(car.id, 0))
            }
        }
        val kfmiop = assertNotNull(tune.findMap("KFMIOP"), "KFMIOP map missing after load")
        try {
            // The state the calculator is in after a KFMIOP axis edit: its "Apply to KFZW" bar is showing.
            val visible = visibleFirstRowPx(darkTheme, expectNoDraft = bar != BarState.OPEN_DRAFT) {
                SharedAxisPreferences.setKfmiopEditedXAxis(kfmiop.second.xAxis.copyOf().also { it[it.lastIndex] += 5.0 })
            }
            assertTrue(visible >= 23.5f, "KFZW (Input) first data row shows only $visible of 24 px at 1100x800 ($bar)")
        } finally {
            SharedAxisPreferences.setKfmiopEditedXAxis(null)
        }
    }

    @Test
    fun `the KFZW input table shows its first data row whole at 1100x800 in the dark theme`() = assertShowsFirstWholeRow(darkTheme = true)

    @Test
    fun `the KFZW input table shows its first data row whole at 1100x800 in the light theme`() = assertShowsFirstWholeRow(darkTheme = false)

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
