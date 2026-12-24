package support

import di.SwingDispatcherProvider
import domain.port.DispatcherProvider
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.InternalCoroutinesApi

/**
 * The app's own dispatchers, counting what runs on them, so that a replay can wait for it.
 *
 * Compose's `waitForIdle` knows only about composition: it returns while the app still parses a file or computes a
 * table in the background, and the next step then clicks or reads a screen that is about to change.
 * [runReplayUiTest] waits for this work too.
 */
object AppDispatchers : DispatcherProvider {
    private val running = AtomicInteger(0)

    override val main: CoroutineDispatcher = Counted { SwingDispatcherProvider.main }
    override val io: CoroutineDispatcher = Counted { SwingDispatcherProvider.io }
    override val default: CoroutineDispatcher = Counted { SwingDispatcherProvider.default }

    /**
     * Nothing runs, and nothing that ran left a continuation in the UI thread's queue. Work that a [WorkGate] holds
     * back doesn't count: it isn't running, and a test that holds it steps through the screen meanwhile.
     */
    fun areIdle(): Boolean {
        if (running.get() != 0) return false
        SwingUtilities.invokeAndWait { }
        return running.get() == 0
    }

    private class Counted(private val real: () -> CoroutineDispatcher) : CoroutineDispatcher() {
        override fun isDispatchNeeded(context: CoroutineContext): Boolean = real().isDispatchNeeded(context)

        override fun dispatch(context: CoroutineContext, block: Runnable) = count(block) { real().dispatch(context, it) }

        @InternalCoroutinesApi
        override fun dispatchYield(context: CoroutineContext, block: Runnable) = count(block) { real().dispatchYield(context, it) }

        private fun count(block: Runnable, dispatch: (Runnable) -> Unit) {
            running.incrementAndGet()
            dispatch(Runnable { try { block.run() } finally { running.decrementAndGet() } })
        }
    }
}
