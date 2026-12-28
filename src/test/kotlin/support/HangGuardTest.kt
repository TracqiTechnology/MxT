package support

import org.junit.platform.engine.TestDescriptor
import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.UniqueId
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import java.util.ServiceLoader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HangGuardTest {

    private var time = 0L
    private val hangs = mutableListOf<String>()
    private val guard = HangGuard(limitMs = 1_000, now = { time }, onHang = { hangs += it })

    private fun test(name: String) = TestIdentifier.from(
        object : AbstractTestDescriptor(UniqueId.forEngine("e").append("method", name), name) {
            override fun getType() = TestDescriptor.Type.TEST
        }
    )

    @Test
    fun `a test that never ends is named`() {
        guard.executionStarted(test("draws"))
        time = 999
        assertFalse(guard.check())
        time = 1_000
        assertTrue(guard.check())
        assertEquals(listOf("in [engine:e]/[method:draws]"), hangs)
    }

    @Test
    fun `tests that keep starting and ending may take longer than the limit together`() {
        guard.executionStarted(test("one"))
        time = 900
        guard.executionFinished(test("one"), TestExecutionResult.successful())
        time = 1_800
        guard.executionStarted(test("two"))
        time = 2_700
        assertFalse(guard.check())
        assertEquals(emptyList(), hangs)
    }

    @Test
    fun `JUnit finds the guard`() {
        assertTrue(ServiceLoader.load(TestExecutionListener::class.java).any { it is HangGuard })
    }
}
