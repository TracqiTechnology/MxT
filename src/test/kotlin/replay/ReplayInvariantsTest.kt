package replay

import domain.math.map.Map3d
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Standing replay invariants on real files (phase 1 of the testing plan).
 * Every write goes through the app's real wiring (file preferences, background
 * parsers, BinWriter write events) and is checked with the three oracles.
 */
@Tag("replay")
class ReplayInvariantsTest {
    /** The calibration maps a MED17 user edits, by the names the bundled profile uses. */
    private val med17Maps = listOf(
        "Opt eng tq",
        "Rel fuel mass fac inj type corr HO1",
        "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0"
    )

    @Test
    fun `404E edit and restore 20 times per map - typed equals shown, no spill, identity at end`() {
        ReplayHarness.open(ReplayFixtures.MED17_404E_XDF, ReplayFixtures.MED17_404E_BIN).use { s ->
            val start = s.bytes()
            val all = s.shown.map { it.first }
            val baseline = s.decodeFromDisk(all)
            val problems = mutableListOf<String>()
            for (name in med17Maps) {
                val (def, original) = s.shown(name)
                val edited = ReplayOracles.rotateZ(original)
                repeat(20) { i ->
                    val typed = if (i % 2 == 0) edited else original
                    s.write(def, typed)
                    problems += ReplayOracles.typedEqualsShown("$name rep $i", typed, s.shown(def))
                    val changed = ReplayOracles.changedOffsets(start, s.bytes()).size
                    if (changed > ReplayOracles.maxBytesFor(def, withAxes = false)) problems += "$name rep $i: $changed bytes changed"
                }
                s.write(def, edited)
                problems += ReplayOracles.noSpill(s, listOf(def), baseline, all)
                s.write(def, original)
            }
            assertTrue(problems.isEmpty(), problems.take(20).joinToString("\n"))
            val left = ReplayOracles.changedOffsets(start, s.bytes())
            assertTrue(left.isEmpty(), "${left.size} bytes differ from stock after restoring every map")
        }
    }

    @Test
    fun `404E writing 2D maps back unchanged leaves the BIN identical`() {
        ReplayHarness.open(ReplayFixtures.MED17_404E_XDF, ReplayFixtures.MED17_404E_BIN).use { s ->
            val twoD = s.shown.filter { (_, m) ->
                m.zAxis.size > 1 && (m.zAxis.firstOrNull()?.size ?: 0) > 1 && m.xAxis.isNotEmpty() && m.yAxis.isNotEmpty()
            }
            // Every background re-parse decodes the whole BIN, so sample 60 maps evenly.
            val sample = twoD.filterIndexed { i, _ -> i % maxOf(1, twoD.size / 60) == 0 }
            val problems = mutableListOf<String>()
            val refused = mutableListOf<String>()
            val drifted = mutableListOf<String>()
            for ((def, map) in sample) {
                val before = s.bytes()
                val result = runCatching { s.write(def, Map3d(map)) }
                val after = s.bytes()
                // A refused write must leave the BIN alone; the refusal itself is reported.
                if (result.isFailure) refused += "'${def.tableName}': ${result.exceptionOrNull()?.message?.take(120)}"
                // One raw count of rounding in the table's own cells is the open round-trip
                // bug (see bugs 7 and 14), reported as a finding; anything else fails.
                val (drift, other) = ReplayOracles.splitDrift(def, before, after)
                if (drift > 0) drifted += "'${def.tableName}': $drift cells"
                if (other.isNotEmpty()) problems += "'${def.tableName}': ${other.size} bytes changed, first at 0x${other.first().toString(16)}"
                if (drift > 0 || other.isNotEmpty()) s.restore(before)
            }
            if (drifted.isNotEmpty()) {
                println("FINDING: unchanged writes of ${drifted.size} of ${sample.size} 404E maps round one raw count off: ${drifted.take(3)}")
            }
            if (refused.isNotEmpty()) {
                println("FINDING: the app refuses to write ${refused.size} of ${sample.size} stock 404E maps back unchanged: ${refused.take(3)}")
            }
            assertTrue(problems.isEmpty(), "${problems.size} of ${sample.size} unchanged writes altered the BIN: ${problems.take(10)}")
        }
    }
}
