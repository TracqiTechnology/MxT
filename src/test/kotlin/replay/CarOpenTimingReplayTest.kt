package replay

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import domain.session.CarFlowHistory
import org.junit.jupiter.api.Tag
import support.RealWiringTestBase.Companion.ME7_BIN
import support.RealWiringTestBase.Companion.ME7_PROFILE
import support.RealWiringTestBase.Companion.ME7_XDF
import support.TestCarFixture
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals

/** Measures UI idle separately from background parsing. No speed threshold depends on the worker. */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class CarOpenTimingReplayTest {
    @Test
    fun `opening a car with 30 stored logs`() {
        val openTimes = mutableListOf<Double>()
        val scanTimes = mutableListOf<Double>()
        val pageTimes = mutableListOf<Double>()
        repeat(5) {
            TestCarFixture().use { fixture ->
                val stock = File(ME7_BIN).copyTo(File(fixture.root, "benchmark-source.bin"))
                val opened = fixture.openCar(bin = stock, xdf = File(ME7_XDF))
                fixture.applyBundledProfile(ME7_PROFILE)
                val files = makeLogs(fixture.root)
                fixture.logLibrary.import(checkNotNull(fixture.openCar), 0, files)
                assertEquals(30, fixture.logLibrary.count(opened.car.id, 0))
                fixture.controller.closeCar()

                runComposeUiTest {
                    val nav = NavigationState().apply { navigateToCustomerHome() }
                    val scanCompleted = AtomicLong()
                    setContent {
                        fixture.ProvideKoin {
                            val history = fixture.koin.getOrNull<CarFlowHistory>()
                            LaunchedEffect(history) {
                                history?.scans?.collect { scans ->
                                    if (scans[opened.car.id]?.settled == true) {
                                        scanCompleted.compareAndSet(0, System.nanoTime())
                                    }
                                }
                            }
                            MxTTheme { MxTApp(nav) }
                        }
                    }

                    onNodeWithTag("car-card-${opened.car.id}").assertExists()
                    val openStart = System.nanoTime()
                    onNodeWithTag("car-card-${opened.car.id}").performClick()
                    waitUntil(timeoutMillis = 30_000) { onAllNodesWithTag("revision-row-0").fetchSemanticsNodes().isNotEmpty() }
                    waitForIdle()
                    val openedNanos = System.nanoTime()
                    openTimes += millis(openStart, openedNanos)

                    onNodeWithTag("rail-sub-Boost").performClick()
                    val pageStart = System.nanoTime()
                    onNodeWithTag("step-BOOST_CONTROL").performClick()
                    waitUntil(timeoutMillis = 90_000) { onAllNodesWithTag("ldrpid-heatmap").fetchSemanticsNodes().isNotEmpty() }
                    pageTimes += millis(pageStart, System.nanoTime())

                    if (fixture.koin.getOrNull<CarFlowHistory>() != null) {
                        waitUntil(timeoutMillis = 90_000) { scanCompleted.get() != 0L }
                        scanTimes += millis(openStart, scanCompleted.get())
                    }
                }
            }
        }
        println("CAR_OPEN_30 revisions_ms=${openTimes.sorted()[2]} boost_ms=${pageTimes.sorted()[2]} " +
            "scan_ms=${scanTimes.sorted().getOrNull(2)}")
        println("CAR_OPEN_30 samples revisions_ms=$openTimes boost_ms=$pageTimes scan_ms=$scanTimes")
    }

    private fun makeLogs(root: File): List<File> {
        val corpus = File("example/me7/logs/me7")
        val seed = listOf(
            "me7logger.csv", "log_typical_20190714_085416.csv", "log_typical_20200829_210803.csv",
            "log_typical_20200906_111205.csv", "log_typical_20201016_211141.csv",
        ).map { File(corpus, it) }
        // Keep the same real samples while giving each stored file different bytes for import deduplication.
        return (0 until 30).map { index ->
            val source = if (index == 0) seed.first() else seed[1 + (index - 1) % (seed.size - 1)]
            source.copyTo(File(root, "drive-$index.csv")).apply { appendText("\n".repeat(index + 1)) }
        }
    }

    private fun millis(start: Long, end: Long): Double = (end - start) / 1_000_000.0
}
