package replay

import domain.math.map.Map3d
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * #176 through the app's real wiring: the Motronic 06A906018CG definition shows MLHFM only.
 * The KP has no MLOFS record (`grep -c MLOFS` = 0); the HFM5 offset is the -200 in MLHFM's conversion.
 * The XDF used to carry an MLOFS constant at 0x7554 that aliased MLHFM's first word.
 *
 * Stock bytes at 0x7554 are `40 06` = 1600; kg/h = 0.125 x 1600 - 200 = 0.0 (derived by hand from the
 * KP conversion, see `closedloop/derive_w8_motronic_expected.py`).
 */
@Tag("replay")
class MotronicDefinitionsReplayTest {

    private companion object {
        val XDF = File("example/motronic/06A906018CG.xdf")
        val BIN = File("example/motronic/06A906018CG.bin")
        const val MLHFM = 0x7554
    }

    @Test
    fun `only MLHFM is shown, and editing its first row moves exactly its own word`() {
        ReplayHarness.open(XDF, BIN).use { s ->
            assertEquals(listOf("MLHFM"), s.shown.map { it.first.tableName })

            val (def, stock) = s.shown("MLHFM")
            assertEquals(0.0, stock.zAxis[0][0], "stock row 0: 0.125 * 1600 - 200")

            val before = s.bytes()
            val z = Array(stock.zAxis.size) { r -> Array(stock.zAxis[r].size) { c -> stock.zAxis[r][c] } }
            z[0][0] = 1.0 // raw 1608 = 0x0648, stored LSB first
            s.write(def, Map3d(stock.xAxis, stock.yAxis, z))

            val after = s.bytes()
            assertContentEquals(byteArrayOf(0x40, 0x06), before.copyOfRange(MLHFM, MLHFM + 2))
            assertContentEquals(byteArrayOf(0x48, 0x06), after.copyOfRange(MLHFM, MLHFM + 2))
            assertEquals(listOf(MLHFM), ReplayOracles.changedOffsets(before, after))

            val reshown = s.shown("MLHFM").second
            assertEquals(1.0, reshown.zAxis[0][0])
            assertEquals(stock.zAxis[1][0], reshown.zAxis[1][0])
            assertEquals(listOf("MLHFM"), s.shown.map { it.first.tableName })
        }
    }
}
