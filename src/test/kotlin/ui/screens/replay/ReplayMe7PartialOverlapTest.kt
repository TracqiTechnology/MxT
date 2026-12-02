package ui.screens.replay

import org.junit.jupiter.api.Tag
import support.Me7RealWiringTestBase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Bug #15 (Admiral partial-overlap rule, 551M): KFLDIMX's y-axis is 16
 * points x 16-bit at 0x12AE2, but KFWPLGTA's y-axis is 8 points x 16-bit at
 * the SAME address — same storage start, different size. Changing the first
 * KFLDIMX y breakpoints rewrites KFWPLGTA's breakpoints with no consistent
 * interpretation, so the writer must refuse outright (no confirm path),
 * naming KFWPLGTA and the overlapping byte range, and leave the BIN
 * byte-identical.
 *
 * Addresses from 8D0907551M-20190711.xdf (no baseoffset): KFLDIMX y
 * mmedaddress 0x12AE2, indexcount 16, 16-bit; KFWPLGTA y mmedaddress
 * 0x12AE2, indexcount 8, 16-bit.
 */
@Tag("replay")
class ReplayMe7PartialOverlapTest : Me7RealWiringTestBase() {

    @Test
    fun kfldimxYAxisEditRefusedBecauseItOverlapsKfwplgta() {
        val (kfldimxDef, kfldimxMap) = parsedMap("KFLDIMX") ?: error("KFLDIMX not parsed")
        // Change the FIRST RPM breakpoint — it lies inside KFWPLGTA's 16-byte
        // window at 0x12AE2. Keep the axis strictly increasing.
        val edited = domain.math.map.Map3d(
            kfldimxMap.xAxis.copyOf(),
            kfldimxMap.yAxis.copyOf().also { it[0] = it[0] - 50.0 },
            kfldimxMap.zAxis
        )
        val preWriteHash = sha256(tempBinFile)
        val e = assertFailsWith<IllegalArgumentException> {
            data.writer.BinWriter.write(tempBinFile, kfldimxDef, edited)
        }
        val message = e.message ?: ""
        assertTrue(message.contains("KFWPLGTA"), "refusal must name KFWPLGTA; got: $message")
        assertTrue(
            Regex("0x[0-9a-f]+\\.\\.0x[0-9a-f]+").containsMatchIn(message),
            "refusal must give the overlapping byte range in hex; got: $message"
        )
        assertTrue(
            e !is data.writer.SharedAxisWriteRefusedException,
            "a partial overlap is a hard refusal, not the confirmable shared-axis exception"
        )
        assertEquals(preWriteHash, sha256(tempBinFile), "refused write must leave the BIN byte-identical")
    }
}
