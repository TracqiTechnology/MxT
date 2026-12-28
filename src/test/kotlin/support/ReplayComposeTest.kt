package support

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import javax.swing.SwingUtilities
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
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

    /** The starter of the page tests; the check that the next test fails without the fix swaps it for Compose's own. */
    private fun runPage(block: suspend ComposeUiTest.() -> Unit): TestResult = runComposeUiTest(block = block)

    /**
     * #513, as Boost Control does it: the page's effect takes the view model's lock on the event thread, while a
     * worker publishes under that lock. The effect gives up after a while, so the test fails instead of hanging.
     */
    @Test
    fun `a worker that publishes under a lock does not deadlock with an effect that takes it`() = runPage {
        val lock = ReentrantLock()
        val flow = MutableStateFlow(0)
        val workerHasLock = CountDownLatch(1)
        val effectRuns = CountDownLatch(1)
        val tookLock = AtomicReference<Boolean>()
        var state: State<Int>? = null
        val worker = thread(name = "loading-worker") {
            lock.withLock {
                workerHasLock.countDown()
                effectRuns.await(10, TimeUnit.SECONDS)
                flow.value = 1
            }
        }
        assertTrue(workerHasLock.await(10, TimeUnit.SECONDS))
        setContent {
            state = flow.collectAsState()
            LaunchedEffect(Unit) {
                effectRuns.countDown()
                tookLock.set(lock.tryLock(5, TimeUnit.SECONDS).also { if (it) lock.unlock() })
            }
        }
        waitUntil(timeoutMillis = 10_000) { tookLock.get() != null && state?.value == 1 }
        worker.join(10_000)
        assertEquals(true, tookLock.get(), "the effect got the lock the worker published under")
    }

    @Test
    fun `no test starts Compose with a starter that runs a page's effects on the app's workers`() {
        val starter = Regex("""androidx\.compose\.ui\.test\.(v2\.)?run\w*ComposeUiTest\b""")
        val star = Regex("""import androidx\.compose\.ui\.test\.(v2\.)?\*""")
        val call = Regex("""(?<![\w.])(run\w*ComposeUiTest)\b""")
        val files = File("src/test/kotlin").walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue(files.isNotEmpty())
        val wrong = files.filter { file ->
            val text = file.readText()
            starter.containsMatchIn(text) || star.containsMatchIn(text) && text.lineSequence().first() != "package support" &&
                call.findAll(text).any { "import support.${it.value}" !in text }
        }
        assertEquals(emptyList(), wrong.map { it.invariantSeparatorsPath }, "import the starter of the same name from support (#513)")
    }
}
