package zoo

import domain.math.map.Map3d
import replay.ReplayFixtures
import replay.ReplayHarness
import replay.ReplayOracles
import org.junit.jupiter.api.Tag
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bug 28 (fixed in 757cc71, Jul 12): MED9 KFMIOP showed garbage and writes
 * corrupted column-major maps (row-major order written into column-major
 * storage). Session: open the MED9 XDF + stock BIN and write every 2D map back
 * as shown. Oracle: no column-major map comes back with its values shuffled
 * into other cells.
 *
 * Other ways a write could move values at the time (axis re-encoding, inverse
 * equations, one-count rounding) were fixed separately or are still open; they
 * are printed as findings, not blamed on this fix.
 */
@Tag("replay")
class Bug28Med9ColumnMajorWriteTest {
    @Test
    fun `writing MED9 maps back unchanged keeps every column-major cell in place`() {
        ReplayHarness.open(ReplayFixtures.MED9_XDF, ReplayFixtures.MED9_BIN).use { s ->
            val columnMajor = s.shown.filter { (def, m) ->
                def.zAxis.isColumnMajor && m.zAxis.size > 1 && (m.zAxis.firstOrNull()?.size ?: 0) > 1
            }
            assertTrue(columnMajor.isNotEmpty(), "No column-major 2D maps in the MED9 XDF")
            val shuffled = mutableListOf<String>()
            val otherwiseChanged = mutableListOf<String>()
            var bytesMoved = 0
            for ((def, map) in columnMajor) {
                val before = s.bytes()
                val result = runCatching { s.write(def, Map3d(map)) }
                if (result.isFailure) {
                    otherwiseChanged += "'${def.tableName}': write failed (${result.exceptionOrNull()?.message?.take(100)})"
                } else {
                    val want = map.zAxis.flatMap { it.toList() }
                    val got = s.shown(def).zAxis.flatMap { it.toList() }
                    val range = (want.maxOrNull() ?: 0.0) - (want.minOrNull() ?: 0.0)
                    val tol = maxOf(range * 0.002, 1e-9)
                    fun close(a: List<Double>, b: List<Double>) =
                        a.size == b.size && a.indices.all { abs(a[it] - b[it]) <= tol }
                    when {
                        close(want, got) -> Unit
                        close(want.sorted(), got.sorted()) -> shuffled +=
                            "'${def.tableName}' (${map.zAxis.size}x${map.zAxis[0].size}): values land in other cells"
                        else -> otherwiseChanged += "'${def.tableName}': values change on an unchanged write"
                    }
                }
                val changed = ReplayOracles.changedOffsets(before, s.bytes())
                bytesMoved += changed.size
                if (changed.isNotEmpty()) s.restore(before)
            }
            if (otherwiseChanged.isNotEmpty()) {
                println("FINDING: ${otherwiseChanged.size} of ${columnMajor.size} MED9 column-major maps change on an unchanged write (not a layout shuffle): ${otherwiseChanged.take(4)}")
            }
            if (bytesMoved > 0) println("FINDING: unchanged writes of MED9 column-major maps moved $bytesMoved bytes in total")
            assertTrue(shuffled.isEmpty(), "${shuffled.size} of ${columnMajor.size} column-major maps come back shuffled: ${shuffled.take(6)}")
        }
    }
}
