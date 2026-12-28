package support

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ExperimentalTestApi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds

/**
 * A Compose drawing error on a later frame kills `SkikoComposeUiTest`'s render loop (#444).
 * The runner must keep reporting that error instead of letting a later `waitForIdle` spin forever
 * or `waitUntil` run to `ComposeTimeoutException`.
 */
@OptIn(ExperimentalTestApi::class)
class ReplayDrawErrorTest {
    private val window = Size(40f, 30f)

    @Test
    fun `waitForIdle after a swallowed drawing error throws the same error instead of hanging`() {
        val failDraw = mutableStateOf(false)
        var first: Throwable? = null
        var second: Throwable? = null
        val failure = runBounded {
            runReplayUiTest(size = window) {
                setContent {
                    Canvas(Modifier.fillMaxSize()) {
                        if (failDraw.value) error("cannot draw this")
                        drawRect(Color.Green)
                    }
                }
                waitForIdle()
                failDraw.value = true
                first = runCatching { waitForIdle() }.exceptionOrNull()
                second = runCatching { waitForIdle() }.exceptionOrNull()
                waitForIdle()
            }
        }
        assertIs<IllegalStateException>(first)
        assertEquals("cannot draw this", first!!.message)
        assertSame(first, second, "later waitForIdle must rethrow the same drawing error instance")
        assertIs<IllegalStateException>(failure)
        assertEquals("cannot draw this", failure.message)
    }

    @Test
    fun `waitUntil throws the drawing error promptly instead of timing out`() {
        val failDraw = mutableStateOf(false)
        val failure = runBounded(timeoutMs = 10_000L) {
            runReplayUiTest(size = window) {
                setContent {
                    Canvas(Modifier.fillMaxSize()) {
                        if (failDraw.value) error("cannot draw this")
                        drawRect(Color.Green)
                    }
                }
                waitForIdle()
                failDraw.value = true
                waitUntil(timeoutMillis = 60_000) { false }
            }
        }
        assertIs<IllegalStateException>(failure)
        assertEquals("cannot draw this", failure.message)
    }

    @Test
    fun `swallowing every report of a drawing error still fails the test run with it`() {
        val failDraw = mutableStateOf(false)
        var first: Throwable? = null
        val failure = runBounded {
            runReplayUiTest(size = window) {
                setContent {
                    Canvas(Modifier.fillMaxSize()) {
                        if (failDraw.value) error("cannot draw this")
                        drawRect(Color.Green)
                    }
                }
                waitForIdle()
                failDraw.value = true
                first = runCatching { waitForIdle() }.exceptionOrNull()
            }
        }
        assertIs<IllegalStateException>(first)
        assertEquals("cannot draw this", first!!.message)
        assertIs<IllegalStateException>(failure)
        assertEquals("cannot draw this", failure.message)
    }

    @Test
    fun `waitForIdle fails once the screen spins past its idle limit without a drawing error`() {
        val ticks = mutableIntStateOf(0)
        val failure = runBounded(timeoutMs = 10_000L) {
            runReplayUiTestWithIdleTimeout(size = window, idleTimeout = 200.milliseconds) {
                setContent {
                    val n = ticks.intValue
                    SideEffect { ticks.intValue = n + 1 }
                    Canvas(Modifier.fillMaxSize()) { drawRect(Color.Green) }
                }
                waitForIdle()
            }
        }
        assertIs<IllegalStateException>(failure)
        assertTrue("never became idle" in failure.message.orEmpty(), "unexpected message: ${failure.message}")
    }

    private fun runBounded(timeoutMs: Long = 10_000L, block: () -> Unit): Throwable? {
        val thrown = AtomicReference<Throwable?>(null)
        val done = CountDownLatch(1)
        val worker = thread(isDaemon = true, name = "replay-draw-error-test") {
            try {
                block()
            } catch (t: Throwable) {
                thrown.set(t)
            } finally {
                done.countDown()
            }
        }
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            val stack = worker.stackTrace.take(12).joinToString("\n    at ")
            fail("runner did not end within ${timeoutMs}ms (hung):\n    at $stack")
        }
        return thrown.get()
    }
}
