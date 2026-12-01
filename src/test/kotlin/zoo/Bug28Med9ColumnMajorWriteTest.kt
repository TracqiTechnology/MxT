package zoo

import replay.ReplayFixtures
import replay.ReplayHarness
import replay.ReplayOracles
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bug 28 (fixed in 757cc71, Jul 12): MED9 KFMIOP showed garbage and writes
 * corrupted column-major maps. Session: open the MED9 XDF + stock BIN and write
 * every 2D map back as shown. Every column-major map's z cells must come back
 * where they were (one raw count of rounding aside).
 */
@Tag("replay")
class Bug28Med9ColumnMajorWriteTest {
    @Test
    fun `writing MED9 maps back unchanged keeps every column-major cell`() {
        ReplayHarness.open(ReplayFixtures.MED9_XDF, ReplayFixtures.MED9_BIN).use { s ->
            val twoD = s.shown.filter { (_, m) -> m.zAxis.size > 1 && (m.zAxis.firstOrNull()?.size ?: 0) > 1 }
            assertTrue(twoD.isNotEmpty(), "No 2D MED9 maps loaded")
            // The regression is about column-major maps landing in the wrong cells. A
            // value that moves by one raw count is the separate rounding drift (see the
            // open round-trip bug); it is counted and printed, not failed here.
            val corrupted = mutableListOf<String>()
            val drifted = mutableListOf<String>()
            val otherChanges = mutableListOf<String>()
            val axisMoves = mutableListOf<String>()
            for ((def, map) in twoD) {
                val before = s.bytes()
                val result = runCatching { s.write(def, map) }
                val after = s.bytes()
                val changed = ReplayOracles.changedOffsets(before, after)
                val z = def.zAxis
                val size = maxOf(1, z.sizeBits / 8)
                // Judge the z cells only. Axis bytes that move are other bugs of that time
                // (axis re-encoding, fixed later) and are reported as a finding.
                val zEnd = z.address + maxOf(z.rowCount, 1) * maxOf(z.columnCount, 1) * size
                val (inZ, outsideZ) = changed.partition { it >= z.address && it < zEnd }
                if (outsideZ.isNotEmpty()) axisMoves += "'${def.tableName}': ${outsideZ.size} bytes"
                val elements = inZ.map { it - Math.floorMod(it - z.address, size) }.distinct()
                fun raw(b: ByteArray, at: Int): Long = (0 until size).fold(0L) { acc, k ->
                    val i = if (z.lsbFirst) at + size - 1 - k else at + k
                    (acc shl 8) or (b[i].toLong() and 0xff)
                }
                val big = elements.filter { kotlin.math.abs(raw(before, it) - raw(after, it)) > 1 }
                val label = "'${def.tableName}' (${z.sizeBits}-bit, ${if (z.isColumnMajor) "column" else "row"}-major)"
                when {
                    result.isFailure -> (if (z.isColumnMajor) corrupted else otherChanges) +=
                        "$label: write failed (${result.exceptionOrNull()?.message})"
                    big.isNotEmpty() -> (if (z.isColumnMajor) corrupted else otherChanges) +=
                        "$label: ${big.size} cells rewritten, first at 0x${big.first().toString(16)} " +
                            "${raw(before, big.first())}->${raw(after, big.first())}"
                    elements.isNotEmpty() -> drifted += "$label: ${elements.size} cells off by one count"
                }
                if (changed.isNotEmpty()) s.restore(before)
            }
            if (axisMoves.isNotEmpty()) println("FINDING: MED9 identity write moved bytes outside the z cells of ${axisMoves.size} maps: ${axisMoves.take(5)}")
            println("FINDING: MED9 identity write moved ${drifted.size} maps by one raw count: ${drifted.take(5)}")
            println("FINDING: MED9 row-major maps rewritten by an identity write (${otherChanges.size}): ${otherChanges.take(5)}")
            val columnMajor = twoD.count { it.first.zAxis.isColumnMajor }
            assertTrue(columnMajor > 0, "No column-major 2D maps in the MED9 XDF")
            assertTrue(corrupted.isEmpty(), "${corrupted.size} of $columnMajor column-major maps changed the BIN: ${corrupted.take(6)}")
        }
    }
}
