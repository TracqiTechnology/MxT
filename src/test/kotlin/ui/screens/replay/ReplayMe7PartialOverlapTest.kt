package ui.screens.replay

import org.junit.jupiter.api.Tag
import data.model.EcuPlatform
import support.RealWiringTestBase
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
 * Addresses from 8D0907551M-20170411-16bit-kfzw.xdf (no baseoffset): KFLDIMX y
 * mmedaddress 0x12AE2, indexcount 16, 16-bit; KFWPLGTA y mmedaddress
 * 0x12AE2, indexcount 8, 16-bit.
 *
 * #192: the 2019 XDF no longer has this overlap. Bosch's DAMOS puts KFWPLGTA's rpm
 * axis at 0x12AB6, so the corrected 2019 definition has none, and its KFLDIMX y axis
 * is shared exactly with KFLDRL (the confirmable shared-axis refusal). The 2017
 * 16-bit-KFZW XDF keeps the old KFWPLGTA address, and MxT moves it to 0x12AB6 in a BIN of
 * the 551M's software. The rule is pinned in one of other software: there the count in front
 * of 0x12AB6 is not 8, and the definition's addresses stand. In the stock 551M BIN the same
 * edit takes KFLDRL along ([ReplayMe7OverlapInDefinitionOnlyTest]).
 */
@Tag("replay")
class ReplayMe7PartialOverlapTest : RealWiringTestBase(
    EcuPlatform.ME7,
    "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf",
    RealWiringTestBase.ME7_BIN,
    RealWiringTestBase.ME7_PROFILE,
    probeTable = "KFZWOP"
) {

    override fun change(bin: ByteArray) {
        bin[0x12AB4] = 9
    }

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
            fixture.binWriter.writeBatchToFile(tempBinFile, listOf(kfldimxDef to edited))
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

/** KFLDRL reads KFLDIMX's engine speeds at 0x12AE2 too, and KFWPLGTA does so only in the 2017 XDF, not in the ECU. */
@Tag("replay")
class ReplayMe7OverlapInDefinitionOnlyTest : RealWiringTestBase(
    EcuPlatform.ME7,
    "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf",
    RealWiringTestBase.ME7_BIN,
    RealWiringTestBase.ME7_PROFILE,
    probeTable = "KFZWOP"
) {

    @Test
    fun kfldimxYAxisEditAsksToTakeKfldrlAlong() {
        val (kfldimxDef, kfldimxMap) = parsedMap("KFLDIMX") ?: error("KFLDIMX not parsed")
        val edited = domain.math.map.Map3d(
            kfldimxMap.xAxis.copyOf(),
            kfldimxMap.yAxis.copyOf().also { it[0] = it[0] - 50.0 },
            kfldimxMap.zAxis
        )
        val preWriteHash = sha256(tempBinFile)
        val e = assertFailsWith<data.writer.SharedAxisWriteRefusedException> {
            fixture.binWriter.writeBatchToFile(tempBinFile, listOf(kfldimxDef to edited))
        }
        assertEquals(listOf("KFLDRL"), e.missing.map { it.tableName })
        assertEquals(preWriteHash, sha256(tempBinFile), "refused write must leave the BIN byte-identical")
    }
}
