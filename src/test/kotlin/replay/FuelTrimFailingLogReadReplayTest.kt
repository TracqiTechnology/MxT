package replay

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.model.EcuPlatform
import org.junit.jupiter.api.Tag
import support.GatedDispatchers
import support.RequiresPrivateTestData
import support.WorkGate
import support.runReplayUiTest
import ui.screens.fueltrim.FuelTrimScreen
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * #289: a log that is picked and then cannot be read. The file is deleted while the read is held in front of
 * `dispatchers.io`, so the app's own parser throws. The screen says so, keeps the picked cell and the grid where
 * they were, and offers no write; the draft is not touched.
 *
 * Cell (5,5) is the 2000 rpm / 30 % load breakpoint pair (see [FuelTrimW3]).
 */
@Tag("replay")
@Tag("replay-windows")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class FuelTrimFailingLogReadReplayTest {

    @Test
    fun `a log that cannot be read keeps the picked cell and the grid and shows the error`() {
        val gate = WorkGate()
        var session: ReplaySession? = null
        try {
            val open = DraftSessions.open(
                FuelTrimW3.file(FuelTrimW3.XDF), FuelTrimW3.file(FuelTrimW3.bins.first()), family = EcuPlatform.MED17,
                dispatchers = GatedDispatchers(gate, gateDefault = false),
            ).also { session = it }
            val stock = open.bytes()
            FuelTrimW3.applyProfile()
            val car = CarLogs.open(listOf(FuelTrimW3.file(FuelTrimW3.REGRESSION_LOG)))

            runReplayUiTest(testTimeout = 5.minutes) {
                setContent { ReplayHarness.currentFixture().ProvideKoin { FuelTrimScreen() } }
                awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 1 file(s)") }
                selectGridCell(5, 5)
                awaitFuelTrimWrite()

                gate.hold()
                try {
                    onNodeWithTag("tool-logs-reload").performScrollTo()
                    waitForIdle()
                    val cell = boundsOf("fuel-trim-grid-cell-5-5")
                    val grid = boundsOf("fuel-trim-grid")
                    onNodeWithTag("tool-logs-reload").performClick()
                    awaitTag("fuel-trim-status", 120_000) { it == "Loading 1 file(s)..." }

                    val stored = open.fixture.logLibrary.listCar(car).values.flatten().single()
                    assertTrue(stored.file.delete(), "the picked log is deleted before it is read")
                    gate.release()
                    awaitTag("fuel-trim-status", 120_000) { it.startsWith("Error") }

                    val shown = textOfTag("fuel-trim-status").orEmpty()
                    assertTrue(shown.startsWith("Error: ${stored.file.name}: "), "the screen names the log: $shown")
                    assertEquals("2,000 rpm · 30 % load", textOfTag("fuel-trim-inspector-title"), "the picked cell")
                    assertSame("grid after the failed read", grid, boundsOf("fuel-trim-grid"))
                    assertSame("cell (5,5) after the failed read", cell, boundsOf("fuel-trim-grid-cell-5-5"))
                    onNode(fuelTrimWriteButton()).assertIsNotEnabled()
                } finally {
                    gate.release()
                }
            }
            assertTrue(stock.contentEquals(open.bytes()), "nothing was written")
        } finally {
            session?.close()
        }
    }

    private fun ComposeUiTest.boundsOf(tag: String): Rect =
        onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun assertSame(what: String, before: Rect, after: Rect) {
        assertTrue(
            kotlin.math.abs(before.left - after.left) <= 0.5f && kotlin.math.abs(before.top - after.top) <= 0.5f,
            "$what moved: was left=${before.left} top=${before.top}, now left=${after.left} top=${after.top}"
        )
    }
}
