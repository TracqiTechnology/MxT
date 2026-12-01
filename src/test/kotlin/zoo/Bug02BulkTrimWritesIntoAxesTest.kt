package zoo

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimBulkApply
import replay.ReplayFixtures
import replay.ReplayHarness
import replay.ReplayOracles
import kotlin.math.abs
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bug 2 (fixed in c8c2e70, Jul 13): fuel-trim bulk apply "select all" wrote trim
 * multipliers into axis helper tables (and KFLBKAPP), corrupting rk_w axes.
 * Bug 3: after bulk apply, every rk_w table must show the corrected values.
 * Session: open 404E, enumerate rk_w tables like the Fuel Trim screen, apply a
 * flat +10 % trim to all of them, write.
 */
@Tag("replay")
class Bug02BulkTrimWritesIntoAxesTest {

    private fun bulkApply(shown: List<Pair<TableDefinition, Map3d>>): List<Pair<TableDefinition, Map3d>> {
        val tables = FuelTrimBulkApply.enumerateRkwTables(shown)
        assertTrue(tables.isNotEmpty(), "No rk_w tables enumerated from the 404E XDF")
        return tables.map { t ->
            t.tableDefinition to FuelTrimBulkApply.applyCorrections(
                t.map, arrayOf(doubleArrayOf(10.0)), doubleArrayOf(3000.0), doubleArrayOf(50.0)
            )
        }
    }

    @Test
    fun `bulk fuel trim never moves any map's axes`() {
        ReplayHarness.open(ReplayFixtures.MED17_404E_XDF, ReplayFixtures.MED17_404E_BIN).use { s ->
            val all = s.shown.map { it.first }
            val before = s.decodeFromDisk(all)
            val failures = mutableListOf<String>()
            val writes = bulkApply(s.shown)
            for (w in writes) runCatching { s.write(w.first, w.second) }
                .onFailure { failures += "'${w.first.tableName}': ${it.message}" }
            val after = s.decodeFromDisk(all)
            val moved = all.indices.filter {
                !before[it].xAxis.contentEquals(after[it].xAxis) || !before[it].yAxis.contentEquals(after[it].yAxis)
            }.map { all[it].tableName }
            assertTrue(failures.isEmpty(), "Bulk apply write failures: ${failures.take(5)}")
            assertTrue(moved.isEmpty(), "A fuel trim moved the axes of ${moved.size} map(s): ${moved.take(8)}")
        }
    }

    @Test
    fun `bulk fuel trim lands in every selected rk_w table`() {
        ReplayHarness.open(ReplayFixtures.MED17_404E_XDF, ReplayFixtures.MED17_404E_BIN).use { s ->
            val writes = bulkApply(s.shown)
            for (w in writes) runCatching { s.write(w.first, w.second) }
            val untouched = writes.filter { (def, typed) ->
                ReplayOracles.typedEqualsShown(def.tableName, typed, s.shown(def)) { abs(it) * 0.005 + 1e-6 }.isNotEmpty()
            }.map { it.first.tableName }
            assertTrue(untouched.isEmpty(), "${untouched.size} of ${writes.size} rk_w tables do not show the applied trim: ${untouched.take(8)}")
        }
    }
}
