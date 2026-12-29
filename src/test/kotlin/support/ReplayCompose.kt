package support

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.InternalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.unit.Density
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import kotlin.math.roundToInt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import org.jetbrains.skia.Color
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface

private val APP_WORK_TIMEOUT = 2.minutes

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
 *
 * `waitForIdle`, and with it every look at the screen, also waits for the app's background work ([AppDispatchers]).
 *
 * A drawing error on a later frame ends `SkikoComposeUiTest`'s render loop and would otherwise be
 * reported only once before subsequent `waitForIdle` calls spin forever (#444). This runner records
 * the first uncaught Compose error for the rest of the test, rethrows the same instance on every
 * later `waitForIdle`, `awaitIdle`, `waitUntil`, and at the end of the run if the test block
 * swallowed it, and bounds any non-idle spin in `waitForIdle` to [APP_WORK_TIMEOUT].
 *
 * The harness paints the whole window in software after every step, which took two thirds of a
 * replay's time although almost none looks at the picture. So Skia gets an empty area to paint:
 * composition, layout, semantics and all drawing code run as before, only no pixel is written.
 * A replay that reads the picture (`captureToImage`) passes [paint]; without it the picture is
 * solid magenta.
 */
@OptIn(ExperimentalTestApi::class, InternalTestApi::class, InternalComposeUiApi::class)
fun runReplayUiTest(
    size: Size = Size(1024f, 768f),
    density: Density = Density(1f),
    testTimeout: Duration = Duration.INFINITE,
    paint: Boolean = false,
    block: suspend SkikoComposeUiTest.() -> Unit,
): TestResult = runReplayUiTestWithIdleTimeout(size, density, testTimeout, paint, APP_WORK_TIMEOUT, block)

@OptIn(ExperimentalTestApi::class, InternalTestApi::class, InternalComposeUiApi::class)
internal fun runReplayUiTestWithIdleTimeout(
    size: Size = Size(1024f, 768f),
    density: Density = Density(1f),
    testTimeout: Duration = Duration.INFINITE,
    paint: Boolean = false,
    idleTimeout: Duration = APP_WORK_TIMEOUT,
    block: suspend SkikoComposeUiTest.() -> Unit,
): TestResult {
    val runner = ReplayComposeUiTest(size, density, testTimeout, idleTimeout).apply { if (!paint) paintNothing() }
    return runner.runTest {
        block()
        runner.rethrowRecordedError()
    }
}

/**
 * Compose's own starters by name, but queued like [runReplayUiTest] and painted. A page test imports these. With
 * Compose's own, a worker that publishes a view model's state runs the page's effects itself: it holds the view
 * model's lock and waits for Compose's, while the test's thread holds Compose's and waits for the view model's (#513).
 */
@OptIn(ExperimentalTestApi::class)
fun runComposeUiTest(testTimeout: Duration = 1.minutes, block: suspend ComposeUiTest.() -> Unit): TestResult =
    runReplayUiTest(testTimeout = testTimeout, paint = true) { block() }

/** See [runComposeUiTest]. */
@OptIn(ExperimentalTestApi::class)
fun runDesktopComposeUiTest(
    width: Int = 1024,
    height: Int = 768,
    testTimeout: Duration = Duration.INFINITE,
    block: suspend SkikoComposeUiTest.() -> Unit,
): TestResult = runReplayUiTest(Size(width.toFloat(), height.toFloat()), testTimeout = testTimeout, paint = true, block = block)

/** See [runComposeUiTest]. */
@OptIn(ExperimentalTestApi::class)
fun runSkikoComposeUiTest(
    size: Size = Size(1024f, 768f),
    density: Density = Density(1f),
    testTimeout: Duration = Duration.INFINITE,
    block: suspend SkikoComposeUiTest.() -> Unit,
): TestResult = runReplayUiTest(size, density, testTimeout, paint = true, block = block)

@OptIn(ExperimentalTestApi::class, InternalTestApi::class, InternalComposeUiApi::class)
private class ReplayComposeUiTest(
    size: Size,
    density: Density,
    testTimeout: Duration,
    private val idleTimeout: Duration = APP_WORK_TIMEOUT,
) : SkikoComposeUiTest(
    width = size.width.roundToInt(),
    height = size.height.roundToInt(),
    density = density,
    testTimeout = testTimeout,
    semanticsOwnerListener = null,
    coroutineDispatcher = StandardTestDispatcher(),
) {
    /** Reached by reflection because `SkikoComposeUiTest` keeps it private: a Compose without it fails here. */
    private val uncaughtHandler: Any = SkikoComposeUiTest::class.java
        .getDeclaredField("uncaughtExceptionHandler")
        .apply { isAccessible = true }
        .get(this)!!
    private val throwUncaughtMethod = uncaughtHandler.javaClass
        .getDeclaredMethod("throwUncaught")
        .apply { isAccessible = true }

    private val firstUncaught = AtomicReference<Throwable?>(null)

    @Volatile
    private var idleSpinDeadlineNanos: Long = Long.MAX_VALUE

    /**
     * Throws the first uncaught Compose error recorded for this test, polling the harness's handler
     * first so a dead render loop's error is caught even inside `waitUntil` or after a helper
     * swallowed its first report (#444).
     */
    fun rethrowRecordedError() {
        firstUncaught.get()?.let { throw it }
        val uncaught = try {
            throwUncaughtMethod.invoke(uncaughtHandler)
            null
        } catch (e: InvocationTargetException) {
            e.targetException ?: e
        }
        if (uncaught != null) {
            firstUncaught.compareAndSet(null, uncaught)
            throw firstUncaught.get()!!
        }
    }

    /** Idle twice in a row: the app's work changes the screen, and a change on the screen starts work. */
    override fun waitForIdle() {
        val deadline = System.nanoTime() + idleTimeout.inWholeNanoseconds
        if (SwingUtilities.isEventDispatchThread()) {
            waitForComposeIdle(deadline)
            return
        }
        var calm = 0
        while (calm < 2) {
            waitForComposeIdle(deadline)
            if (AppDispatchers.areIdle()) calm++ else {
                calm = 0
                check(System.nanoTime() < deadline) { "the app's background work did not end within $idleTimeout" }
                Thread.sleep(1)
            }
        }
    }

    override suspend fun awaitIdle() {
        val deadline = System.nanoTime() + idleTimeout.inWholeNanoseconds
        rethrowRecordedError()
        val previousDeadline = idleSpinDeadlineNanos
        idleSpinDeadlineNanos = deadline
        try {
            super.awaitIdle()
        } catch (t: Throwable) {
            if (t !is IdleSpinTimeoutException && t !is CancellationException && t !is InterruptedException) {
                firstUncaught.compareAndSet(null, t)
            }
            throw firstUncaught.get() ?: t
        } finally {
            idleSpinDeadlineNanos = previousDeadline
        }
        rethrowRecordedError()
    }

    override fun waitUntil(conditionDescription: String?, timeoutMillis: Long, condition: () -> Boolean) {
        rethrowRecordedError()
        try {
            super.waitUntil(conditionDescription, timeoutMillis) {
                rethrowRecordedError()
                condition()
            }
        } catch (e: ComposeTimeoutException) {
            rethrowRecordedError()
            throw e
        }
        rethrowRecordedError()
    }

    override fun areAllResourcesIdle(): Boolean {
        rethrowRecordedError()
        if (System.nanoTime() >= idleSpinDeadlineNanos) {
            throw IdleSpinTimeoutException("the screen never became idle within $idleTimeout")
        }
        return super.areAllResourcesIdle()
    }

    private fun waitForComposeIdle(deadline: Long) {
        rethrowRecordedError()
        val previousDeadline = idleSpinDeadlineNanos
        idleSpinDeadlineNanos = deadline
        try {
            super.waitForIdle()
        } catch (t: Throwable) {
            if (t !is IdleSpinTimeoutException && t !is CancellationException && t !is InterruptedException) {
                firstUncaught.compareAndSet(null, t)
            }
            throw firstUncaught.get() ?: t
        } finally {
            idleSpinDeadlineNanos = previousDeadline
        }
        rethrowRecordedError()
    }

    private class IdleSpinTimeoutException(message: String) : IllegalStateException(message)
}

/** Frames go through the harness's own canvas, which it doesn't offer: a Compose without this field fails here. */
@OptIn(ExperimentalTestApi::class)
private fun SkikoComposeUiTest.paintNothing() {
    val surface = SkikoComposeUiTest::class.java.getDeclaredField("surface").apply { isAccessible = true }.get(this) as Surface
    surface.canvas.clear(Color.MAGENTA)
    surface.canvas.clipRect(Rect.makeWH(0f, 0f))
}
