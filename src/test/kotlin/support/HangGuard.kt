package support

import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import org.junit.platform.launcher.TestPlan
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Last-resort guard that ends a test process if it hangs anyway, and says in which test: `ReplayComposeUiTest`
 * already fails a test on a Compose drawing error or a `waitForIdle` spin (#444), so this catches deadlocks,
 * blocked I/O, or non-Compose hangs where neither an interrupt nor `runTest`'s limit reaches it. JUnit finds
 * this class through `META-INF/services` in every test process.
 *
 * A hang is [limitMs] without a test that starts or ends. The longest test (`OptimizerW9ReplayTest` on the 404E)
 * takes 12 to 14 minutes on CI, and longer on a slow Windows machine.
 */
class HangGuard internal constructor(
    private val limitMs: Long,
    private val now: () -> Long,
    private val onHang: (String) -> Unit,
) : TestExecutionListener {

    constructor() : this(LIMIT_MS, { System.nanoTime() / 1_000_000 }, ::printThreadsAndHalt)

    private class Step(val at: Long, val test: String)

    private val last = AtomicReference<Step?>(null)

    override fun testPlanExecutionStarted(testPlan: TestPlan) {
        last.set(Step(now(), "no test yet"))
        thread(isDaemon = true, name = "hang-guard") {
            while (last.get() != null && !check()) Thread.sleep(1_000)
        }
    }

    override fun testPlanExecutionFinished(testPlan: TestPlan) = last.set(null)

    override fun executionStarted(testIdentifier: TestIdentifier) = step("in ${testIdentifier.uniqueId}")

    override fun executionFinished(testIdentifier: TestIdentifier, testExecutionResult: TestExecutionResult) =
        step("after ${testIdentifier.uniqueId}")

    private fun step(test: String) = last.set(Step(now(), test))

    /** True once the running plan hangs. */
    internal fun check(): Boolean {
        val step = last.get() ?: return false
        if (now() - step.at < limitMs) return false
        onHang(step.test)
        return true
    }

    private companion object {
        /** CI ends its shortest test jobs after 30 minutes, before a longer limit could say anything. */
        val LIMIT_MS = (if (System.getenv("CI") != null) 25 else 30) * 60_000L

        fun printThreadsAndHalt(test: String) {
            try {
                // Gradle takes over System.out and loses what is left in it when the process ends.
                val out = PrintStream(FileOutputStream(FileDescriptor.err), true)
                out.println("HANG: no test started or ended for ${LIMIT_MS / 60_000} minutes, $test")
                ManagementFactory.getThreadMXBean().dumpAllThreads(true, true).forEach { info ->
                    out.println("\"${info.threadName}\" ${info.threadState}" + info.lockInfo?.let { " waiting for $it" }.orEmpty())
                    info.stackTrace.forEach { out.println("    at $it") }
                }
                Thread.sleep(2_000)
            } finally {
                Runtime.getRuntime().halt(1)
            }
        }
    }
}
