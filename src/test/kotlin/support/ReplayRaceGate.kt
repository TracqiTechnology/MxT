package support

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import domain.port.DispatcherProvider
import kotlinx.coroutines.CoroutineDispatcher
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import kotlin.coroutines.CoroutineContext

/**
 * Test-only control over **when** the app's real background work (log parsing and analysis, which run on
 * `dispatchers.io`) finishes, to reproduce replay clicks that were lost because a screen's layout moved
 * between the press and the release of the click (#359, #365, #362).
 *
 * Nothing is faked: while the gate is [hold]ing, work dispatched to `io` or `default` is only queued; [release] runs the
 * queue (and everything dispatched afterwards) on the real IO dispatcher, and [release] is also what a waiter
 * that needs the result calls, so the held work always finishes: a bounded [releaseAfter] timer releases it
 * independently of any click.
 */
class WorkGate {
    private val lock = Any()
    private var holding = false
    private val held = ArrayList<Held>()
    private val inFlight = AtomicInteger(0)

    /** What the gate did, in order, with the elapsed ms since the gate was created. */
    val events = CopyOnWriteArrayList<String>()
    private val t0 = System.nanoTime()
    private fun log(what: String) { events += "+${(System.nanoTime() - t0) / 1_000_000}ms $what" }

    /** [real] with this gate in front of it. */
    fun wrap(real: CoroutineDispatcher, name: String): CoroutineDispatcher = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            synchronized(lock) {
                if (holding) {
                    held += Held(real, context, block)
                    log("held $name work item #${held.size}")
                    return
                }
            }
            run(real, context, block)
        }
    }

    private class Held(val real: CoroutineDispatcher, val context: CoroutineContext, val block: Runnable)

    private fun run(real: CoroutineDispatcher, context: CoroutineContext, block: Runnable) {
        inFlight.incrementAndGet()
        real.dispatch(context, Runnable { try { block.run() } finally { inFlight.decrementAndGet() } })
    }

    /** From now on work dispatched to `io` waits until [release]. */
    fun hold() = synchronized(lock) { holding = true; log("hold") }

    /**
     * Holds what [start] sets off, and only that: what the app does afterwards runs as usual, so a test can go on
     * with other steps before [release] lets the held work end. Fails if [start] set nothing off.
     */
    fun holdOnly(start: () -> Unit) {
        hold()
        start()
        synchronized(lock) {
            check(held.isNotEmpty()) { "nothing was started that could be held" }
            holding = false
            log("holds only these ${held.size}")
        }
    }

    val isHolding: Boolean get() = synchronized(lock) { holding }
    val heldCount: Int get() = synchronized(lock) { held.size }

    /** Lets the held work (and anything dispatched later) run. Safe to call when nothing is held. */
    fun release() {
        val toRun = synchronized(lock) {
            holding = false
            val copy = held.toList()
            held.clear()
            log("release (${copy.size} held)")
            copy
        }
        toRun.forEach { run(it.real, it.context, it.block) }
    }

    /** Releases after [ms] on a daemon thread, independently of any click. */
    fun releaseAfter(ms: Long) {
        Thread({
            try { Thread.sleep(ms) } catch (_: InterruptedException) { return@Thread }
            release()
        }, "io-gate-release").apply { isDaemon = true }.start()
    }

    /**
     * Blocks (bounded) until every piece of work that ran since [release] finished and its continuations on the UI
     * thread were delivered: no work in flight on `io` twice in a row with an empty UI queue in between.
     */
    fun awaitQuiescent(timeoutMs: Long = 60_000) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        var calm = 0
        while (calm < 2) {
            check(System.nanoTime() < deadline) { "the released work did not finish within $timeoutMs ms (in flight ${inFlight.get()})" }
            if (inFlight.get() == 0) {
                flushUiThread()
                if (inFlight.get() == 0) calm++ else calm = 0
            } else {
                calm = 0
                Thread.sleep(2)
            }
        }
        log("quiescent")
    }

    private fun flushUiThread() {
        if (SwingUtilities.isEventDispatchThread()) return
        SwingUtilities.invokeAndWait { }
    }
}

/**
 * A [DispatcherProvider] whose `io` (and, with [gateDefault], `default`) go through the [gate]; `main` is the
 * app's own. A screen that shows progress while a log is parsed on `io` is held at that point with
 * `gateDefault = false`; one that only publishes its result from `default` is held with both.
 */
class GatedDispatchers(val gate: WorkGate = WorkGate(), gateDefault: Boolean = true) : DispatcherProvider {
    private val gatedIo = gate.wrap(AppDispatchers.io, "io")
    private val gatedDefault = if (gateDefault) gate.wrap(AppDispatchers.default, "default") else AppDispatchers.default
    override val main: CoroutineDispatcher get() = AppDispatchers.main
    override val io: CoroutineDispatcher get() = gatedIo
    override val default: CoroutineDispatcher get() = gatedDefault
}

/** What a test that watches the pointer is told, before any screen sees the press / release. */
class PointerHooks(
    val onPress: (x: Float, y: Float, consumed: Boolean) -> Unit,
    val onRelease: (x: Float, y: Float, consumed: Boolean) -> Unit,
    /** The pointer moved onto (x, y) with no button down: what a click does just before it presses. */
    val onMove: (x: Float, y: Float) -> Unit = { _, _ -> },
)

/**
 * A non-consuming observer of the pointer on the whole window: [onPress] / [onRelease] run on the pointer
 * event after the screens under it handled it (final pass), and never consume it. [onPress] may block (the test thread
 * is the one that is injecting the click).
 */
@Composable
fun PointerProbe(hooks: PointerHooks, content: @Composable () -> Unit) {
    val onPress = hooks.onPress
    val onRelease = hooks.onRelease
    Box(
        Modifier.fillMaxSize().pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Final)
                    val change = event.changes.firstOrNull() ?: continue
                    if (change.pressed && !change.previousPressed) onPress(change.position.x, change.position.y, change.isConsumed)
                    else if (!change.pressed && change.previousPressed) onRelease(change.position.x, change.position.y, change.isConsumed)
                    else if (!change.pressed && event.type == PointerEventType.Move) hooks.onMove(change.position.x, change.position.y)
                }
            }
        }
    ) { content() }
}
