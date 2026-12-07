package replay

import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.model.EcuPlatform
import data.preferences.SharedAxisPreferences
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
    private fun visibleFirstRowPx(darkTheme: Boolean): Float {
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
            // boundsInWindow is clipped by every ancestor, so a row that the cards around the table
            // squeeze out of view reports a short height.
            visible = onNodeWithTag("kfzw-input-cell-0-0").fetchSemanticsNode().layoutInfo.coordinates.boundsInWindow().height
        }
        return visible
    }

    private fun assertShowsFirstWholeRow(darkTheme: Boolean) {
        val tune = loadMe7()
        // The car is open before the calculator's edit is recorded: opening a car re-points the BIN preference, which clears it.
        ReplayCar.install()
        // The state the calculator is in after a KFMIOP axis edit: its "Apply to KFZW" bar is showing.
        val kfmiop = assertNotNull(tune.findMap("KFMIOP"), "KFMIOP map missing after load")
        SharedAxisPreferences.setKfmiopEditedXAxis(kfmiop.second.xAxis.copyOf().also { it[it.lastIndex] += 5.0 })
        try {
            val visible = visibleFirstRowPx(darkTheme)
            assertTrue(visible >= 23.5f, "KFZW (Input) first data row shows only $visible of 24 px at 1100x800")
        } finally {
            SharedAxisPreferences.setKfmiopEditedXAxis(null)
        }
    }

    @Test
    fun `the KFZW input table shows its first data row whole at 1100x800 in the dark theme`() = assertShowsFirstWholeRow(darkTheme = true)

    @Test
    fun `the KFZW input table shows its first data row whole at 1100x800 in the light theme`() = assertShowsFirstWholeRow(darkTheme = false)
}
