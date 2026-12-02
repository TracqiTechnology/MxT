package ui.screens.replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Tag
import support.Med17RealWiringTestBase
import support.nodeText
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bug #15 / B1 (404E): the KFMIOP 5200 mbar workflow must WRITE successfully.
 *
 * On master this workflow produced torque values above the maximum encodable
 * 16-bit value (hand math: 65535 * 100 / 65536 = 99.99847412109375 %), the
 * writer refused the whole table, and the screen showed only "Write failed".
 * The fix caps the calculated torque at the encodable maximum.
 *
 * Expected values are hand-derived from the XDF (z eq X*0.00152587890625,
 * 16-bit LE, 16x14 at raw 0x9CFCFA) — never from re-running MxT output.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ReplayKfmiopWrite5200Test : Med17RealWiringTestBase() {

    @Test
    fun kfmiop5200mbarWritesSuccessfullyWithTorqueCap() {
        val kfmiopDef = parsedMap(KFMIOP_TITLE)!!.first
        val preWriteHash = sha256(tempBinFile)

        runComposeUiTest {
            setContent { ui.screens.kfmiop.KfmiopScreen() }
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("5200")
            waitForIdle()

            // The clamp must announce itself.
            onNodeWithTag("kfmiop-torque-cap-note").assertExists()

            onNodeWithTag("kfmiop-write-button").performClick()
            waitForIdle()
            onNodeWithTag("write-confirm-yes").performClick()
            waitForIdle()

            val status = nodeText("kfmiop-write-status")
            assertTrue(status.contains("Written successfully"), "KFMIOP write status: $status")
        }

        assertTrue(sha256(tempBinFile) != preWriteHash, "write must change the BIN")

        // On-disk z bytes decode to <= 99.99847412109375 with the cap engaged.
        val maxEncodable = 65535.0 * 100.0 / 65536.0
        val zBytes = readBinBytes(tempBinFile, kfmiopDef.zAxis.address.toLong(), 16 * 14 * 2)
        val buf = ByteBuffer.wrap(zBytes).order(ByteOrder.LITTLE_ENDIAN)
        val decoded = DoubleArray(16 * 14) {
            java.lang.Short.toUnsignedInt(buf.short) * 0.00152587890625
        }
        assertTrue(
            decoded.all { it <= maxEncodable + 1e-9 },
            "every on-disk torque cell must be <= $maxEncodable, max was ${decoded.max()}"
        )
        assertTrue(
            decoded.any { it >= maxEncodable - 0.01 },
            "clamp engaged: at least one cell at the encodable maximum; max was ${decoded.max()}"
        )

        // The written load axis's last breakpoint is the load equivalent of
        // ~5200 mbar (Admiral-validated ~496 %, +/-2 % so PR #123's 5186 mbar
        // correction does not break the test). Axis eq X*0.0234375, 16-bit LE.
        val xDef = kfmiopDef.xAxis!!
        val xBytes = readBinBytes(tempBinFile, xDef.address.toLong(), xDef.indexCount * 2)
        val xBuf = ByteBuffer.wrap(xBytes).order(ByteOrder.LITTLE_ENDIAN)
        val lastLoad = (0 until xDef.indexCount)
            .map { java.lang.Short.toUnsignedInt(xBuf.short) * 0.0234375 }
            .last()
        assertTrue(
            lastLoad in 486.0..506.0,
            "last load breakpoint should be ~496 % (5200 mbar), got $lastLoad"
        )

        // After the app's own re-parse the screen's source of truth shows the
        // clamped values.
        val reparsed = awaitParsedMap(KFMIOP_TITLE) { map ->
            map.zAxis.isNotEmpty() && map.zAxis.flatten().max() >= maxEncodable - 0.01
        }
        assertTrue(reparsed.zAxis.flatten().max() <= maxEncodable + 1e-6)
    }
}
