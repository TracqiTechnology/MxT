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
            val start = s.bytes()
            val twoD = s.shown.filter { (_, m) -> m.zAxis.size > 1 && (m.zAxis.firstOrNull()?.size ?: 0) > 1 }
            assertTrue(twoD.isNotEmpty(), "No 2D MED9 maps loaded")
            val corrupted = mutableListOf<String>()
            for ((def, map) in twoD) {
                val before = s.bytes()
                runCatching { s.write(def, Map3d(emptyArray(), emptyArray(), map.zAxis)) }
                    .onFailure { corrupted += "'${def.tableName}': write failed (${it.message})" }
                val changed = ReplayOracles.changedOffsets(before, s.bytes())
                if (changed.isNotEmpty()) corrupted += "'${def.tableName}': ${changed.size} bytes changed"
            }
            assertTrue(corrupted.isEmpty(), "${corrupted.size} of ${twoD.size} maps changed the BIN: ${corrupted.take(6)}")
            assertTrue(ReplayOracles.changedOffsets(start, s.bytes()).isEmpty())
        }
    }
}
