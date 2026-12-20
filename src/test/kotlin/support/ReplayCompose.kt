package support

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.InternalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.unit.Density
import kotlin.math.roundToInt
import kotlin.time.Duration
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult

/**
 * Runs a replay's Compose test the way the app runs its UI: every write a `collectAsState` makes
 * happens on the AWT event thread, between frames, never inside a composition.
 *
 * `runSkikoComposeUiTest` drives the scene's effects with an `UnconfinedTestDispatcher`. When a
 * `StateFlow` emits, the collector's write to its Compose state then runs inline on the emitting
 * thread: an IO or Default worker of the app, or the AWT thread while it is composing. A write made
 * inside a composition and a write from a worker to the same state cannot be merged, and the
 * recomposer throws "Unsupported concurrent change during composition" (#372). The app's scene uses
 * the Swing dispatcher, where those writes wait for the event thread, so the failure only exists in
 * the tests. A [StandardTestDispatcher] queues the collector's write until the test clock advances,
 * which `waitForIdle`, `waitUntil` and `mainClock` do on the AWT event thread.
 */
@OptIn(ExperimentalTestApi::class, InternalTestApi::class, InternalComposeUiApi::class)
fun runReplayUiTest(
    size: Size = Size(1024f, 768f),
    density: Density = Density(1f),
    testTimeout: Duration = Duration.INFINITE,
    block: suspend SkikoComposeUiTest.() -> Unit,
): TestResult = SkikoComposeUiTest(
    width = size.width.roundToInt(),
    height = size.height.roundToInt(),
    density = density,
    testTimeout = testTimeout,
    semanticsOwnerListener = null,
    coroutineDispatcher = StandardTestDispatcher(),
).runTest(block)
