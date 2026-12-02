package ui.screens.replay

import data.preferences.kfldimx.KfldimxPreferences
import domain.math.map.Map3d
import org.junit.jupiter.api.Tag
import support.Med17RealWiringTestBase
import ui.screens.med17.BinaryDiffHelper
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * Bug #15 follow-up (404E): a KFLDIMX write that CHANGES its load axis must
 * still succeed under the exact-alias-only overlap rule. The 'Q0/Q1/Q2 Launch
 * Control x lde(hPa)' views at raw 0x9CEBB4 declare a 36-byte 8-bit 6 x 6 z
 * that reaches over KFLDIMX's x axis; the real lde axis is 6 x 8-bit
 * (0x9CEBB4..0x9CEBB9), so sized by that axis they do not overlap. The view
 * of KFLDIMX's own x axis at 0x9CEBBC (declared 8 x 8) is an exact alias.
 *
 * KfldimxTab's axis is read-only on screen, so the write goes through
 * BinWriter on the definition the app's own wiring parsed.
 *
 * Hand derivation from 404E_normal.xdf (BASEOFFSET 0x980000 subtract, 16-bit
 * LSB first), table "LDR I controller limitation map":
 *   x: view at raw 0x9CEBBC -> file 0x4EBBC, 8 points, X*0.0390625
 *      raw = hPa / 0.0390625 = hPa * 25.6
 *      100 200 400 600 800 1000 1200 1500
 *      -> 2560 5120 10240 15360 20480 25600 30720 38400
 *   z: raw 0x9CD3E2 -> file 0x4D3E2, 16 rows x 8 columns, X*0.005
 *      entered z[r][c] = 20 + 2r + c  -> raw = z * 200 = 4000 + 400r + 200c
 */
@Tag("replay")
class ReplayKfldimxAxisWriteTest : Med17RealWiringTestBase() {

    @Test
    fun kfldimxLoadAxisWriteSucceedsNextToTheLaunchControlViews() {
        val (def, map) = KfldimxPreferences.getSelectedMap() ?: error("profile KFLDIMX not resolved")
        assertEquals("LDR I controller limitation map", def.tableName)
        assertEquals(8, map.xAxis.size)
        assertEquals(16, map.yAxis.size)

        val edited = Map3d(
            arrayOf(100.0, 200.0, 400.0, 600.0, 800.0, 1000.0, 1200.0, 1500.0),
            map.yAxis.copyOf(),
            Array(16) { r -> Array(8) { c -> 20.0 + 2 * r + c } }
        )
        data.writer.BinWriter.write(tempBinFile, def, edited)

        assertContentEquals(
            listOf(2560, 5120, 10240, 15360, 20480, 25600, 30720, 38400),
            words(0x4EBBC, 8),
            "KFLDIMX load breakpoints on disk"
        )
        assertContentEquals(
            List(16 * 8) { i -> 4000 + 400 * (i / 8) + 200 * (i % 8) },
            words(0x4D3E2, 16 * 8),
            "KFLDIMX z words on disk"
        )
        // The real 6-point 8-bit lde axis in front of it is untouched ...
        assertContentEquals(
            readBinBytes(stockBinCopy, 0x4EBB4, 6).toList(),
            readBinBytes(tempBinFile, 0x4EBB4, 6).toList(),
            "the lde axis 0x4EBB4..0x4EBB9 must not change"
        )
        // ... and nothing outside KFLDIMX's own storage changed.
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockBinCopy, tempBinFile, def)
    }

    private fun words(address: Long, count: Int): List<Int> {
        val buffer = ByteBuffer.wrap(readBinBytes(tempBinFile, address, count * 2)).order(ByteOrder.LITTLE_ENDIAN)
        return List(count) { java.lang.Short.toUnsignedInt(buffer.short) }
    }
}
