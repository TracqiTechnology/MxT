package zoo

import replay.ReplayFixtures
import replay.ReplayHarness
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bug 11 (fixed in 2d59a9a, Mar 11): a TunerPro XDF saved as Windows-1252 (a
 * degree sign) failed to load. Session: his 404E XDF re-saved with one
 * Windows-1252 byte in the header description.
 */
@Tag("replay")
class Bug11XdfWindows1252Test {
    @Test
    fun `an XDF with Windows-1252 characters loads`() {
        val marker = "<description></description>".toByteArray(Charsets.US_ASCII)
        val replacement = "<description>Charge temp ".toByteArray(Charsets.US_ASCII) +
            byteArrayOf(0xB0.toByte()) + "C</description>".toByteArray(Charsets.US_ASCII)
        val transform: (ByteArray) -> ByteArray = { bytes ->
            val at = indexOf(bytes, marker)
            check(at >= 0) { "header description not found" }
            bytes.copyOfRange(0, at) + replacement + bytes.copyOfRange(at + marker.size, bytes.size)
        }
        ReplayHarness.open(
            ReplayFixtures.MED17_404E_XDF, ReplayFixtures.MED17_404E_BIN,
            xdfTransform = transform, timeoutMs = 60_000
        ).use { s ->
            assertTrue(s.xdfLoaded, "The app did not load the Windows-1252 XDF (no table definitions)")
            assertTrue(s.shown.size > 100, "Only ${s.shown.size} maps shown")
        }
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
