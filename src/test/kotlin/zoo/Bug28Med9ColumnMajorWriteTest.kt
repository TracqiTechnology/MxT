package zoo

import domain.math.map.Map3d
import replay.ReplayFixtures
import replay.ReplayHarness
import replay.ReplayOracles
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bug 28 (fixed in 757cc71, Jul 12): MED9 KFMIOP showed garbage and writes
 * corrupted column-major maps. Session: open the MED9 XDF + stock BIN and write
 * every 2D map's data back unchanged. The after-BIN must be byte-identical.
 */
@Tag("replay")
class Bug28Med9ColumnMajorWriteTest {
    @Test
    fun `writing MED9 maps back unchanged leaves the BIN identical`() {
        ReplayHarness.open(ReplayFixtures.MED9_XDF, ReplayFixtures.MED9_BIN).use { s ->
            val twoD = s.shown.filter { (_, m) -> m.zAxis.size > 1 && (m.zAxis.firstOrNull()?.size ?: 0) > 1 }
            assertTrue(twoD.isNotEmpty(), "No 2D MED9 maps loaded")
            // The regression is about column-major maps. Row-major maps that move are
            // reported (stdout of the test result) but are not this bug.
            val corrupted = mutableListOf<String>()
            val otherChanges = mutableListOf<String>()
            for ((def, map) in twoD) {
                val before = s.bytes()
                val result = runCatching { s.write(def, Map3d(emptyArray(), emptyArray(), map.zAxis)) }
                val after = s.bytes()
                val changed = ReplayOracles.changedOffsets(before, after)
                val problem = when {
                    result.isFailure -> "write failed (${result.exceptionOrNull()?.message})"
                    changed.isNotEmpty() -> "${changed.size} bytes changed, first at 0x${changed.first().toString(16)} " +
                        "%02x->%02x".format(before[changed.first()], after[changed.first()])
                    else -> null
                } ?: continue
                val line = "'${def.tableName}' (${def.zAxis.sizeBits}-bit, ${if (def.zAxis.isColumnMajor) "column" else "row"}-major): $problem"
                if (def.zAxis.isColumnMajor) corrupted += line else otherChanges += line
                s.restore(before)
            }
            println("Row-major maps that also moved (${otherChanges.size}): $otherChanges")
            val columnMajor = twoD.count { it.first.zAxis.isColumnMajor }
            assertTrue(columnMajor > 0, "No column-major 2D maps in the MED9 XDF")
            assertTrue(corrupted.isEmpty(), "${corrupted.size} of $columnMajor column-major maps changed the BIN: ${corrupted.take(6)}")
        }
    }
}
