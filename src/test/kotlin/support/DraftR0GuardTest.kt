package support

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DraftR0GuardTest {
    private fun r0() = Files.createTempFile("r0", ".bin").toFile().also { it.writeBytes(byteArrayOf(1, 2, 3, 4)) }

    @Test
    fun `an unchanged R0 passes`() {
        DraftR0Guard.register(r0())
        DraftR0Guard.checkAndClear()
    }

    @Test
    fun `a changed R0 fails the test that changed it`() {
        val f = r0()
        DraftR0Guard.register(f)
        f.writeBytes(byteArrayOf(1, 2, 3, 5))
        val e = assertFailsWith<AssertionError> { DraftR0Guard.checkAndClear() }
        assertTrue("changed" in e.message.orEmpty(), e.message)
    }

    @Test
    fun `an R0 removed before the test ended fails, and the session folder is cleaned up either way`() {
        val dir = Files.createTempDirectory("session-store").toFile()
        val f = java.io.File(dir, "R0.bin").also { it.writeBytes(byteArrayOf(9)) }
        DraftR0Guard.register(f, cleanup = dir)
        f.delete()
        assertFailsWith<AssertionError> { DraftR0Guard.checkAndClear() }
        assertEquals(false, dir.exists())
    }
}
