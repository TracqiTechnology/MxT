package replay

import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.writer.BinWriter
import domain.math.map.Map3d
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestFactory
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.test.assertTrue

/**
 * Whole-BIN sweep: for every real XDF and BIN pair ([BinSweepPairs]) and every map
 * in the XDF, through the app's own writer and parser:
 *
 *  1. **No-change write.** Writing the map back exactly as it was read must leave
 *     the file byte-identical. A one-raw-count rounding change in the map's own
 *     cells or axis breakpoints and a refused write are reported as findings (both
 *     are known open bugs on master); any other changed byte fails.
 *  2. **Edit, write and reopen.** Writing the map with its values rotated (every
 *     value is one the BIN already holds) must change only that map's own bytes,
 *     and reopening the file must show exactly the values that were typed.
 *
 * This runs without the app's background parsers (its own Gradle task, its own
 * JVM), so it can cover every map quickly. The real-wiring sessions in
 * [WiringSampleTest] cover the same pairs through the screens' data path.
 */
@Tag("bin-sweep")
class BinSweepTest {

    @TestFactory
    fun `every map of every BIN survives a no-change write and an edit-write-reopen`(): List<DynamicTest> =
        BinSweepPairs.inScope.map { pair -> DynamicTest.dynamicTest(pair.toString()) { sweep(pair) } }

    private class Tally {
        var maps = 0
        var noData = 0
        var constant = 0
        val drifted = mutableListOf<String>()
        val refused = mutableListOf<String>()
        val editRefused = mutableListOf<String>()
        val editDrift = mutableListOf<String>()
        val failures = mutableListOf<String>()
    }

    private fun sweep(pair: BinPair) {
        ReplayFixtures.require(pair.xdf)
        ReplayFixtures.require(pair.bin)
        val started = System.currentTimeMillis()
        val definitions = pair.xdf.inputStream().use { XdfParser.parseToList(it).second }
        val original = pair.bin.readBytes()
        val maps = BinParser.parseToList(ByteArrayInputStream(original), definitions)
        val work = File.createTempFile("mxt-sweep-", ".bin")
        val t = Tally()
        try {
            for ((def, map) in maps) {
                if (map.zAxis.isEmpty() || map.zAxis.all { it.isEmpty() }) { t.noData++; continue }
                t.maps++
                noChangeWrite(def, map, original, work, t)
                editWriteReopen(def, map, original, work, t)
            }
        } finally {
            work.delete()
        }

        val seconds = (System.currentTimeMillis() - started) / 1000.0
        println(
            "SWEEP: $pair: ${t.maps} maps in ${"%.1f".format(seconds)}s " +
                "(${t.noData} with no data in this BIN, ${t.constant} constant maps not edited)"
        )
        if (t.drifted.isNotEmpty()) {
            println("FINDING: $pair: no-change writes of ${t.drifted.size} maps round one raw count off: ${t.drifted.take(5)}")
        }
        if (t.refused.isNotEmpty()) {
            println("FINDING: $pair: the app refuses to write ${t.refused.size} maps back unchanged: ${t.refused.take(5)}")
        }
        if (t.editRefused.isNotEmpty()) {
            println("FINDING: $pair: the app refuses ${t.editRefused.size} edits that only reorder existing values: ${t.editRefused.take(5)}")
        }
        if (t.editDrift.isNotEmpty()) {
            println("FINDING: $pair: ${t.editDrift.size} edits read back one raw count off what was typed: ${t.editDrift.take(5)}")
        }
        assertTrue(
            t.failures.isEmpty(),
            "$pair: ${t.failures.size} problems across ${t.maps} maps:\n" + t.failures.take(25).joinToString("\n")
        )
    }

    private fun noChangeWrite(def: TableDefinition, map: Map3d, original: ByteArray, work: File, t: Tally) {
        work.writeBytes(original)
        val result = runCatching { BinWriter.write(work, def, Map3d(map)) }
        val after = work.readBytes()
        if (result.isFailure) {
            t.refused += "'${def.tableName}': ${result.exceptionOrNull()?.message?.take(100)}"
            if (!after.contentEquals(original)) t.failures += "'${def.tableName}': a refused no-change write still changed the file"
            return
        }
        val (drift, other) = SweepOracles.splitOneCountDrift(def, original, after)
        if (drift > 0) t.drifted += "'${def.tableName}' ($drift cells)"
        if (other.isNotEmpty()) {
            t.failures += "'${def.tableName}': no-change write changed ${other.size} bytes: ${hexDiff(other, original, after)}"
        }
    }

    private fun editWriteReopen(def: TableDefinition, map: Map3d, original: ByteArray, work: File, t: Tally) {
        val edited = ReplayOracles.rotateZ(map)
        if (edited == map) { t.constant++; return }
        work.writeBytes(original)
        val result = runCatching { BinWriter.write(work, def, edited) }
        val after = work.readBytes()
        if (result.isFailure) {
            t.editRefused += "'${def.tableName}': ${result.exceptionOrNull()?.message?.take(100)}"
            if (!after.contentEquals(original)) t.failures += "'${def.tableName}': a refused edit still changed the file"
            return
        }

        val owned = SweepOracles.ownedRanges(def)
        val spilled = ReplayOracles.changedOffsets(original, after).filter { o -> owned.none { o in it } }
        if (spilled.isNotEmpty()) {
            t.failures += "'${def.tableName}': edit changed ${spilled.size} bytes outside the map: ${hexDiff(spilled, original, after)}"
        }

        val reopened = BinParser.parseToList(ByteArrayInputStream(after), listOf(def)).single().second
        val mismatch = ReplayOracles.typedEqualsShown(
            "'${def.tableName}' reopened", edited, reopened,
            tolerance = { v -> max(1e-6, 1e-6 * abs(v)) }
        )
        if (mismatch.isEmpty()) return
        // One raw count of rounding is the same open bug class as the no-change drift.
        if (SweepOracles.editWithinOneCount(def, original, after)) t.editDrift += "'${def.tableName}'"
        else t.failures += mismatch.first()
    }

    private fun hexDiff(offsets: List<Int>, before: ByteArray, after: ByteArray): String =
        offsets.take(8).joinToString(", ") { o ->
            "0x${o.toString(16)} %02x->%02x".format(before[o].toInt() and 0xff, after[o].toInt() and 0xff)
        } + if (offsets.size > 8) ", ..." else ""
}
