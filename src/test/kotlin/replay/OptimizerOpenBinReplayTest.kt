package replay

import androidx.compose.runtime.remember
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasAnyAncestor
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import replay.OptimizerW9Interactions.awaitAnalysis
import replay.OptimizerW9Interactions.openView
import replay.OptimizerW9Interactions.applyProfile
import replay.OptimizerW9Interactions.assertKfldimxAxes
import replay.OptimizerW9Interactions.assertKfldimxCells
import replay.OptimizerW9Interactions.awaitSteadyDutyAnalysis
import support.TestCarFixture
import ui.navigation.NavigationState
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * #201: Boost Control's results belong to the BIN they were made from. File > Open Bin on its screen
 * (`controller.setWorkingBin`, as Main.kt's menu does) must not leave the previous BIN's results up.
 *
 * Opening another stock BIN keeps the car scope and its steady-duty option. The opened copy has a 50% cell
 * where the old result had 56%. Opening a 5120 BIN recreates the scope, so the tuner selects steady duty again
 * and sees the new BIN's own 125..500 hPa axis with the same physical duty bins and its 50% cell.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class OptimizerOpenBinReplayTest {

    private companion object {
        const val SUGGESTED = "ldrpid-kfldimx-calculated"
    }

    private val stock = OptimizerW9.me7Pairs.single { it.label == "551M stock" }
    private val newStock = withSentinel(stock)
    private val newFiveK = withSentinel(OptimizerW9.me7Pairs.single { it.label == "551M nyet 5120" })

    private fun withSentinel(pair: OptimizerW9.Pair): OptimizerW9.Pair =
        pair.copy(cells = pair.cells.map { cell ->
            if (cell.row == 12 && cell.col == 6) OptimizerW9.Cell(12, 6, 50.0, 10000, 10000, 10000, logged = false) else cell
        })

    /** The UI clock is held while the new file is read: no frame is composed with the emptied list. */
    @Test
    fun `File Open Bin replaces the previous BIN's results when no frame saw the map list empty`() = session { open, second ->
        runReplayUiTest(testTimeout = 15.minutes) {
            showStockResult(open)
            val before = open.fixture.tables
            mainClock.autoAdvance = false
            try {
                open.fixture.controller.setWorkingBin(second)
                awaitPublished(open, second, before)
            } finally {
                mainClock.autoAdvance = true
            }
            waitForIdle()
            assertOpenedResult(newStock)
        }
    }

    /** While the new file is read the screen shows no analysis of the old one. */
    @Test
    fun `File Open Bin shows no results while the new BIN is read and then the new BIN's`() = session { open, second ->
        runReplayUiTest(testTimeout = 15.minutes) {
            showStockResult(open)
            val mutex = assertNotNull(ReplayHarness.parseMutex(), "StoreCalibrationRepository's parse lock")
            runBlocking { mutex.lock() }
            var held = true
            try {
                open.fixture.controller.setWorkingBin(second)
                waitForIdle()
                Thread.sleep(500)
                waitForIdle()
                assertEquals(
                    0, count("ldrpid-kfldimx-calculated-cell-12-6"),
                    "the previous BIN's suggestion is still on screen while ${second.name} is read"
                )
                assertTrue(
                    onAllNodes(
                        hasClickAction() and isEnabled() and hasText("Write", substring = true) and
                            hasAnyAncestor(hasTestTag("ldrpid-write-band"))
                    ).fetchSemanticsNodes().isEmpty(),
                    "the previous BIN's write is still offered"
                )
            } finally {
                if (held) mutex.unlock()
                held = false
            }
            assertOpenedResult(newStock)
        }
    }

    @Test
    fun `File Open Bin uses the detected 5120 axis and cells when steady duty is selected again`() =
        session(newFiveK) { open, second ->
            runReplayUiTest(testTimeout = 15.minutes) {
                showStockResult(open)
                val before = open.fixture.tables
                open.fixture.controller.setWorkingBin(second)
                awaitPublished(open, second, before)
                awaitSteadyDutyAnalysis(newFiveK.boostRows)
                assertOpenedResult(newFiveK)
            }
        }

    // ── helpers ──────────────────────────────────────────────────────────

    /** Boost Control on the stock BIN, showing the suggested KFLDIMX derived for that BIN. */
    private fun ComposeUiTest.showStockResult(open: ReplaySession) {
        setContent {
            val navigation = remember { NavigationState(initialEcuPlatform = stock.platform, initialCarOpen = true) }
            MxTAppWithCar(navigation, fixture = open.fixture)
        }
        awaitSteadyDutyAnalysis(stock.boostRows)
        openView("KFLDIMX")
        assertKfldimxCells("Suggested KFLDIMX of the stock BIN", SUGGESTED, stock) { it.raw8 * OptimizerW9.Z_FACTOR }
        val stale = assertFailsWith<AssertionError>("the unchanged stock result fails the opened BIN cell oracle") {
            assertKfldimxCells("stale result", SUGGESTED, newStock) { it.raw8 * OptimizerW9.Z_FACTOR }
        }
        assertTrue("(12,6)" in stale.message.orEmpty(), stale.message)
    }

    /** Boost Control reads the logs with the opened BIN and proposes from it. */
    private fun ComposeUiTest.assertOpenedResult(opened: OptimizerW9.Pair) {
        awaitAnalysis(opened.boostRows)
        openStep(CalibrationStepId.BOOST_CONTROL)
        openView("KFLDIMX")
        runCatching {
            waitUntil(timeoutMillis = 180_000) {
                runCatching {
                    assertKfldimxCells("opened", SUGGESTED, opened) { it.raw8 * OptimizerW9.Z_FACTOR }
                }.isSuccess
            }
        }
        assertKfldimxCells("Suggested KFLDIMX of the opened BIN", SUGGESTED, opened) { it.raw8 * OptimizerW9.Z_FACTOR }
        assertKfldimxAxes(SUGGESTED, opened)
    }

    /** Waits on the test thread until the app's parser has published [file]'s maps (not the emptied list). */
    private fun awaitPublished(open: ReplaySession, file: File, before: List<Any>) {
        val deadline = System.currentTimeMillis() + 120_000
        while (!(TestCarFixture.sameFile(open.fixture.calibration.state.value.mapSource, file) &&
                open.fixture.tables.let { it.isNotEmpty() && it !== before })) {
            assertTrue(System.currentTimeMillis() < deadline, "the app never published ${file.name}'s maps")
            Thread.sleep(20)
        }
    }

    private fun ComposeUiTest.count(tag: String): Int =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().size

    /** A car on the stock BIN with logs and a private copy of the next BIN. */
    private fun session(opened: OptimizerW9.Pair = newStock, test: (ReplaySession, File) -> Unit) {
        var logs: File? = null
        var session: ReplaySession? = null
        val dir = Files.createTempDirectory("mxt-open-bin").toFile()
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val open = DraftSessions.open(ReplayFixtures.file(stock.xdf), ReplayFixtures.file(stock.bin), family = stock.platform)
                    .also { session = it }
                applyProfile(stock)
                logs = OptimizerW9Interactions.logDirectory(stock.logs.map { ReplayFixtures.file(it) })
                OptimizerW9Interactions.openCarWithLogs(logs!!)
                val settings = open.fixture.settings
                settings.saveOptimizerSettings(settings.optimizerSettings.value.copy(mapToleranceMbar = OptimizerW9.STEADY_TOLERANCE_HPA))
                val second = File(dir, "opened.bin")
                val at = OptimizerW9.cellAddress(opened, 12, 6)
                second.writeBytes(ReplayFixtures.file(opened.bin).readBytes().apply {
                    this[at] = 0x10
                    this[at + 1] = 0x27
                })
                test(open, second)
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
                dir.deleteRecursively()
            }
        }
    }
}
