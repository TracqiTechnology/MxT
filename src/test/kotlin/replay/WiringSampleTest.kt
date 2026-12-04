package replay

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Real-wiring sessions over the same XDF and BIN pairs as [BinSweepTest]: each pair
 * is opened the way the Configuration screen opens it (file preferences and the
 * app's background parsers), and a sample of maps spread across the XDF is edited,
 * written, shown and put back through the same path a user's edit takes.
 *
 * Checks per edit: what the screens show equals what was typed, what they show
 * equals what is on disk, and the write changed only that map's own bytes. After
 * putting every map back, the BIN must match the original byte for byte. Maps whose
 * definition does not match the BIN (axis breakpoints out of order, see
 * [SweepOracles.axesOutOfOrder]) are left out of the sample, since the writer
 * refuses to edit them; [BinSweepTest] checks those refusals.
 */
@Tag("replay")
class WiringSampleTest {

    private val sampleSize = 8

    // One plain test over the pairs in scope (not a factory): scripts/verify-test-catches-bug matches by method name.
    @Test
    fun `sampled maps of every BIN edit, show and restore through the real wiring`() {
        val pairs = BinSweepPairs.inScope
        assertTrue(pairs.any { it.isKp }, "no KP pair in scope")
        val failures = pairs.mapNotNull { pair ->
            runCatching { onPair(pair) { session(pair, it) } }.exceptionOrNull()?.let { pair to it }
        }
        println("WIRING: ${pairs.size} pairs, ${failures.size} failed")
        if (failures.isNotEmpty()) {
            throw AssertionError(
                "${failures.size} of ${pairs.size} pairs failed:\n" +
                    failures.joinToString("\n") { (pair, cause) -> "$pair: ${cause.message?.take(1500)}" },
                failures.first().second
            )
        }
    }

    /** A KP is opened on its own, through the KP preference; its maps must not stay behind for the next pair. */
    private fun onPair(pair: BinPair, block: (ReplaySession) -> Unit) {
        if (!pair.isKp) {
            ReplayHarness.open(pair.xdf, pair.bin).use { s ->
                assertTrue(s.xdfLoaded, "$pair: the app never finished loading ${pair.xdf.name}")
                block(s)
            }
            return
        }
        ReplayTestBase.startUnstoppableCollectorsOnce()
        ConfigurationW6.withOwnPreferences { ConfigurationW6.openKp(pair.xdf, pair.bin).use(block) }
    }

    private fun session(pair: BinPair, s: ReplaySession) {
        val start = s.bytes()
        val editable = s.shown.filter { (d, m) ->
            m.zAxis.isNotEmpty() && ReplayOracles.rotateZ(m) != m && SweepOracles.axesOutOfOrder(d, m, start).isEmpty()
        }
        val sample = editable.filterIndexed { i, _ -> i % maxOf(1, editable.size / sampleSize) == 0 }.take(sampleSize)
        val problems = mutableListOf<String>()

        for ((def, original) in sample) {
            val before = s.bytes()
            val edited = ReplayOracles.rotateZ(original)
            val wrote = runCatching { s.write(def, edited) }
            if (wrote.isFailure) {
                problems += "'${def.tableName}': refused an edit that only reorders its own values: " +
                    wrote.exceptionOrNull()?.message?.take(200)
                continue
            }
            problems += outsideMap(def, before, s.bytes())
            problems += ReplayOracles.typedEqualsShown("'${def.tableName}' shown", edited, s.shown(def)).take(3)

            s.write(def, Map3d(original))
        }

        val left = ReplayOracles.changedOffsets(start, s.bytes())
        if (left.isNotEmpty()) {
            val drift = sample.sumOf { (def, _) -> SweepOracles.splitOneCountDrift(def, start, s.bytes()).first }
            problems += "${left.size} bytes differ from the original after putting every map back" +
                if (drift > 0) " ($drift values one raw count off)" else ""
        }

        println("WIRING: $pair: ${sample.size} of ${editable.size} editable maps edited, shown and restored")
        assertTrue(problems.isEmpty(), "$pair: ${problems.size} problems:\n" + problems.take(20).joinToString("\n"))
    }

    private fun outsideMap(def: TableDefinition, before: ByteArray, after: ByteArray): List<String> {
        val owned = SweepOracles.ownedRanges(def)
        val outside = ReplayOracles.changedOffsets(before, after).filter { o -> owned.none { o in it } }
        return if (outside.isEmpty()) emptyList()
        else listOf("'${def.tableName}': edit changed ${outside.size} bytes outside the map, first at 0x${outside.first().toString(16)}")
    }
}
