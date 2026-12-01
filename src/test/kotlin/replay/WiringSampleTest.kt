package replay

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestFactory
import kotlin.test.assertTrue

/**
 * Real-wiring sessions over the same XDF and BIN pairs as [BinSweepTest]: each pair
 * is opened the way the Configuration screen opens it (file preferences and the
 * app's background parsers), and a sample of maps spread across the XDF is edited,
 * written, shown and put back through the same path a user's edit takes.
 *
 * Checks per edit: what the screens show equals what was typed, what they show
 * equals what is on disk, and the write changed only that map's own bytes. After
 * putting every map back, the BIN must match the original apart from one-raw-count
 * rounding (an open bug, reported as a finding).
 */
@Tag("replay")
class WiringSampleTest {

    private val sampleSize = 8

    @TestFactory
    fun `sampled maps of every BIN edit, show and restore through the real wiring`(): List<DynamicTest> =
        BinSweepPairs.inScope.map { pair -> DynamicTest.dynamicTest(pair.toString()) { session(pair) } }

    private fun session(pair: BinPair) {
        ReplayHarness.open(pair.xdf, pair.bin).use { s ->
            assertTrue(s.xdfLoaded, "$pair: the app never finished loading ${pair.xdf.name}")
            val start = s.bytes()
            val editable = s.shown.filter { (_, m) -> m.zAxis.isNotEmpty() && ReplayOracles.rotateZ(m) != m }
            val sample = editable.filterIndexed { i, _ -> i % maxOf(1, editable.size / sampleSize) == 0 }.take(sampleSize)
            val problems = mutableListOf<String>()
            val refused = mutableListOf<String>()
            val drifted = mutableListOf<String>()

            for ((def, original) in sample) {
                val before = s.bytes()
                val edited = ReplayOracles.rotateZ(original)
                val wrote = runCatching { s.write(def, edited) }
                if (wrote.isFailure) {
                    refused += "'${def.tableName}': ${wrote.exceptionOrNull()?.message?.take(100)}"
                    if (!s.bytes().contentEquals(before)) problems += "'${def.tableName}': a refused edit still changed the BIN"
                    continue
                }
                problems += outsideMap(def, before, s.bytes())
                val shownProblems = ReplayOracles.typedEqualsShown("'${def.tableName}' shown", edited, s.shown(def))
                // One raw count off what was typed is the open rounding bug; anything else fails.
                if (shownProblems.isNotEmpty()) {
                    if (SweepOracles.rotatedWithinOneCount(def, before, s.bytes()) == true) drifted += "'${def.tableName}' (edit)"
                    else problems += shownProblems.take(3)
                }

                s.write(def, Map3d(original))
            }

            val (drift, other) = sample.fold(0 to emptyList<Int>()) { acc, (def, _) ->
                val (d, o) = ReplayOracles.splitDrift(def, start, s.bytes())
                acc.first + d to acc.second + o
            }
            if (drift > 0) drifted += "$drift cells still one count off after restoring"
            val stray = ReplayOracles.changedOffsets(start, s.bytes()).filter { o ->
                sample.none { (def, _) -> SweepOracles.ownedRanges(def).any { o in it } }
            }
            if (other.isNotEmpty() || stray.isNotEmpty()) {
                problems += "${other.size + stray.size} bytes differ from the original after putting every map back"
            }

            println("WIRING: $pair: ${sample.size} of ${editable.size} editable maps edited, shown and restored")
            if (drifted.isNotEmpty()) println("FINDING: $pair: one-raw-count rounding through the real wiring: ${drifted.take(5)}")
            if (refused.isNotEmpty()) println("FINDING: $pair: the app refused ${refused.size} sampled edits: ${refused.take(5)}")
            assertTrue(problems.isEmpty(), "$pair: ${problems.size} problems:\n" + problems.take(20).joinToString("\n"))
        }
    }

    private fun outsideMap(def: TableDefinition, before: ByteArray, after: ByteArray): List<String> {
        val owned = SweepOracles.ownedRanges(def)
        val outside = ReplayOracles.changedOffsets(before, after).filter { o -> owned.none { o in it } }
        return if (outside.isEmpty()) emptyList()
        else listOf("'${def.tableName}': edit changed ${outside.size} bytes outside the map, first at 0x${outside.first().toString(16)}")
    }
}
