package replay

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import replay.RevisionLogsInteractions.toolLogsLabel
import support.GlobalTestStateSnapshot
import support.RequiresPrivateTestData
import ui.screens.fueltrim.FuelTrimScreen
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * #251: the Fuel trim grid is stable while the revision's logs load.
 *  - a cell picked before or during the log read keeps its inspector through the read;
 *  - nothing above the grid appears or disappears when the read starts or ends, so the grid does not move
 *    under the pointer.
 *
 * The read is held by occupying every thread [Dispatchers.IO] may use (the screen reads on it), so the status
 * stays "Loading 1 file(s)..." for as long as the test wants, with no hook in the app.
 *
 * Expected values (hand derivation, see [FuelTrimW3]): 404E_normal.xdf, "Rel fuel mass fac inj type corr HO1
 * Gasoline 0", cell (5,5) is the 2000 rpm (nmot_w) / 30 % (rl_w) breakpoint pair (xxd of the axes); the stock
 * word 31945 * 2^-15 = 0.97488, the log 2024-10-25_17.50.39 asks -15.7 +- 0.4 % there (11 rows meeting the
 * Funktionsrahmen's learning conditions), so the new value is 0.8179..0.8257.
 */
@Tag("replay")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class FuelTrimLoadStabilityReplayTest {

    @Test
    fun `a cell picked while the logs load keeps its inspector and the grid does not move`() = onStockCar {
        IoHold().use { hold ->
            hold.engage()
            setContent { FuelTrimScreen() }
            awaitTag("fuel-trim-status", 120_000) { it == LOADING }
            hold.assertStillLoading(this)

            selectGridCell(5, 5)
            val cell = boundsOf("fuel-trim-grid-cell-5-5")
            val grid = boundsOf("fuel-trim-grid")
            assertEquals(TITLE, textOfTag("fuel-trim-inspector-title"), "the pick during the read")

            hold.release()
            awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 1 file(s)") }

            assertInspectorOnCell55()
            assertSame("grid after the read", grid, boundsOf("fuel-trim-grid"))
            assertSame("cell (5,5) after the read", cell, boundsOf("fuel-trim-grid-cell-5-5"))
        }
    }

    @Test
    fun `a cell picked before a log read keeps its inspector through the read`() = onStockCar {
        setContent { FuelTrimScreen() }
        awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 1 file(s)") }
        selectGridCell(5, 5)
        assertInspectorOnCell55()

        IoHold().use { hold ->
            hold.engage()
            // Reload is below the grid: scroll to it first, then measure, so the scroll is not taken for a move.
            onNodeWithTag("tool-logs-reload").performScrollTo()
            waitForIdle()
            val cell = boundsOf("fuel-trim-grid-cell-5-5")
            val grid = boundsOf("fuel-trim-grid")
            onNodeWithTag("tool-logs-reload").performClick()
            awaitTag("fuel-trim-status", 120_000) { it == LOADING }
            hold.assertStillLoading(this)

            // The read is in flight: the pick stays, and the grid stays where it was.
            assertEquals(TITLE, textOfTag("fuel-trim-inspector-title"), "the pick while the read runs")
            assertSame("grid while the read runs", grid, boundsOf("fuel-trim-grid"))
            assertSame("cell (5,5) while the read runs", cell, boundsOf("fuel-trim-grid-cell-5-5"))

            hold.release()
            awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 1 file(s)") }
            assertInspectorOnCell55()
            assertSame("grid after the read", grid, boundsOf("fuel-trim-grid"))
            assertSame("cell (5,5) after the read", cell, boundsOf("fuel-trim-grid-cell-5-5"))
        }
    }

    @Test
    fun `the grid does not move when the logs are reloaded after a write left nothing to write`() = onStockCar {
        setContent { FuelTrimScreen() }
        awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 1 file(s)") }
        waitUntil(timeoutMillis = 120_000) { writeEnabled() }
        onNodeWithTag("fuel-trim-write").performScrollTo().performClick()
        onNodeWithText("Yes").performClick()
        waitForIdle()
        waitUntil(timeoutMillis = 120_000) {
            onAllNodesWithText("Written successfully", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        // The BIN is re-read and the draft holds every proposed cell: "Nothing to write" shows under the button.
        waitUntil(timeoutMillis = 120_000) { onAllNodesWithTag("fuel-trim-no-cells").fetchSemanticsNodes().isNotEmpty() }

        IoHold().use { hold ->
            hold.engage()
            onNodeWithTag("tool-logs-reload").performScrollTo()
            waitForIdle()
            val grid = boundsOf("fuel-trim-grid")
            onNodeWithTag("tool-logs-reload").performClick()
            awaitTag("fuel-trim-status", 120_000) { it == LOADING }
            hold.assertStillLoading(this)
            // The read has taken the analysis away, so the line that depends on it may go: the grid must stay.
            assertSame("grid while the read runs", grid, boundsOf("fuel-trim-grid"))

            hold.release()
            awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 1 file(s)") }
            waitUntil(timeoutMillis = 120_000) { onAllNodesWithTag("fuel-trim-no-cells").fetchSemanticsNodes().isNotEmpty() }
            assertSame("grid after the read", grid, boundsOf("fuel-trim-grid"))
        }
    }

    private fun ComposeUiTest.writeEnabled(): Boolean =
        onAllNodesWithTag("fuel-trim-write").fetchSemanticsNodes().singleOrNull()
            ?.config?.contains(SemanticsProperties.Disabled) == false

    private fun ComposeUiTest.assertInspectorOnCell55() {
        assertEquals(TITLE, textOfTag("fuel-trim-inspector-title"), "the inspector must still name the picked cell")
        val newValue = textOfTag("fuel-trim-inspector-new")
        assertNotNull(newValue, "the inspector must show the cell's new value")
        val number = Regex("-?\\d+\\.\\d+").find(newValue)?.value?.toDouble()
        assertTrue(
            number != null && number >= 0.8179 - 0.0005 && number <= 0.8257 + 0.0005,
            "the new value must come from the finished analysis (0.8179..0.8257), the inspector shows: $newValue"
        )
    }

    private fun ComposeUiTest.boundsOf(tag: String): Rect =
        onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun assertSame(what: String, before: Rect, after: Rect) {
        assertTrue(
            kotlin.math.abs(before.left - after.left) <= 0.5f && kotlin.math.abs(before.top - after.top) <= 0.5f,
            "$what moved: was left=${before.left} top=${before.top}, now left=${after.left} top=${after.top}"
        )
    }

    /** Every thread [Dispatchers.IO] may use, blocked until [release]: whatever the app puts on IO waits. */
    private class IoHold : AutoCloseable {
        private val limit = System.getProperty("kotlinx.coroutines.io.parallelism")?.toInt()
            ?: maxOf(64, Runtime.getRuntime().availableProcessors())
        private val started = CountDownLatch(limit)
        private val gate = CountDownLatch(1)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val jobs = mutableListOf<Job>()

        fun engage() {
            repeat(limit) {
                jobs += scope.launch {
                    started.countDown()
                    gate.await()
                }
            }
            check(started.await(60, TimeUnit.SECONDS)) { "Dispatchers.IO could not be occupied (${started.count} of $limit free)" }
        }

        /** The hold works only if the screen is still loading well after it has settled. */
        fun assertStillLoading(test: ComposeUiTest) {
            test.waitForIdle()
            Thread.sleep(500)
            test.waitForIdle()
            assertEquals(LOADING, test.textOfTag("fuel-trim-status"), "the read must still be held")
        }

        fun release() {
            gate.countDown()
            runBlocking { jobs.forEach { it.join() } }
            jobs.clear()
        }

        override fun close() = release()
    }

    private fun onStockCar(steps: ComposeUiTest.() -> Unit) {
        val globalState = GlobalTestStateSnapshot.capture()
        var session: ReplaySession? = null
        try {
            val open = DraftSessions.open(
                FuelTrimW3.file(FuelTrimW3.XDF), FuelTrimW3.file(BIN), family = EcuPlatform.MED17
            ).also { session = it }
            assertTrue(open.xdfLoaded, "the app must load the 404E XDF")
            FuelTrimW3.applyProfile()
            CarLogs.open(listOf(FuelTrimW3.file(FuelTrimW3.REGRESSION_LOG)))
            runComposeUiTest(testTimeout = 5.minutes) {
                steps()
                assertEquals("1 log from R0", toolLogsLabel(), "the logs the screen reads")
            }
        } finally {
            try {
                session?.close()
            } finally {
                globalState.restore()
            }
        }
    }

    private companion object {
        const val BIN = "example/med17/404E/MED17_1_62_STOCK.bin"
        const val LOADING = "Loading 1 file(s)..."
        const val TITLE = "2,000 rpm · 30 % load"
    }
}
