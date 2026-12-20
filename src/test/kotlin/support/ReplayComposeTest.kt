package support

import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestResult

/**
 * The app writes what `collectAsState` collects on the AWT event thread, because its scene runs on the
 * Swing dispatcher. A replay has to do the same, or a worker that emits while the AWT thread is
 * composing makes the recomposer throw "Unsupported concurrent change during composition" (#372).
 *
 * The interleaving is forced with latches, not timing: the composition emits into the flow and then
 * waits for a worker to emit into it too, before the composition ends.
 */
@OptIn(ExperimentalTestApi::class)
class ReplayComposeTest {
    /** The runner under test; the check that these tests fail without the fix swaps it for `runSkikoComposeUiTest`. */
    private fun run(block: suspend SkikoComposeUiTest.() -> Unit): TestResult = runReplayUiTest(block = block)

    /** A composition that emits into [flow] while a worker emits into it too; returns what the collector last saw. */
    private fun SkikoComposeUiTest.emitFromCompositionAndFromAWorker(
        flow: MutableStateFlow<Int>,
        collected: (State<Int>) -> Unit,
    ) {
        var step by mutableIntStateOf(0)
        val inComposition = CountDownLatch(1)
        val workerEmitted = CountDownLatch(1)
        setContent {
            val seen = flow.collectAsState()
            collected(seen)
            if (step == 1) {
                flow.value = 1
                inComposition.countDown()
                check(workerEmitted.await(10, TimeUnit.SECONDS)) { "the worker never emitted" }
            }
        }
        waitForIdle()
        val worker = thread(name = "emitting-worker") {
            inComposition.await()
            flow.value = 2
            workerEmitted.countDown()
        }
        step = 1
        waitForIdle()
        worker.join(10_000)
    }

    @Test
    fun `a worker emitting while the AWT thread composes does not collide with the composition`() = run {
        val flow = MutableStateFlow(0)
        var state: State<Int>? = null
        emitFromCompositionAndFromAWorker(flow) { state = it }
        waitUntil(timeoutMillis = 10_000) { state?.value == 2 }
        assertEquals(2, state?.value, "the collector ends on the last value emitted")
    }

    @Test
    fun `what a worker emits is written to the collector's state on the AWT event thread`() = run {
        val flow = MutableStateFlow(0)
        var state: State<Int>? = null
        val writers = ConcurrentLinkedQueue<String>()
        val observer = Snapshot.registerGlobalWriteObserver { written ->
            if (written === state) writers += if (SwingUtilities.isEventDispatchThread()) "AWT" else Thread.currentThread().name
        }
        try {
            setContent { state = flow.collectAsState() }
            waitForIdle()
            val worker = thread(name = "emitting-worker") { flow.value = 7 }
            worker.join(10_000)
            waitUntil(timeoutMillis = 10_000) { state?.value == 7 }
        } finally {
            observer.dispose()
        }
        assertTrue(writers.isNotEmpty(), "the collector wrote its state")
        assertEquals(setOf("AWT"), writers.toSet(), "threads that wrote the collected state: $writers")
    }
}
