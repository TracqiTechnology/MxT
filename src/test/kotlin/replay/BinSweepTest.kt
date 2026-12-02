package replay

import data.parser.bin.BinParser
import data.parser.kp.KpHintParser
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
 *  1. **No-change write.** Writing the map back exactly as it was read must be
 *     accepted and leave the file byte-identical. A refusal or any changed byte,
 *     including one raw count of rounding, fails.
 *  2. **Edit, write and reopen.** Writing the map with its values rotated (every
 *     value is one the BIN already holds) must change only that map's own bytes,
 *     and reopening the file must show exactly the values that were typed.
 *     The writer may refuse the edit only when the BIN's own axis breakpoints are
 *     out of order ([SweepOracles.axesOutOfOrder]), which means the definition does
 *     not match the file; those refusals are listed. Any other refusal fails.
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
        val mismatched = mutableListOf<String>()
        val mismatchedNames = mutableSetOf<String>()
        val edited = mutableSetOf<String>()
        val failures = mutableListOf<String>()
    }

    private fun sweep(pair: BinPair) {
        ReplayFixtures.require(pair.xdf)
        ReplayFixtures.require(pair.bin)
        val started = System.currentTimeMillis()
        val definitions = if (pair.isKp) {
            BinParser.mergeDefinitions(emptyList(), emptyList(), KpHintParser.parseFileDefinitions(pair.xdf))
        } else {
            pair.xdf.inputStream().use { XdfParser.parseToList(it).second }
        }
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

        for (name in pair.mustEdit) {
            when {
                name in t.mismatchedNames ->
                    t.failures += "'$name': must edit from the ECU's own layout, but its definition was refused as not matching this BIN"
                name !in t.edited -> t.failures += "'$name': must be edited and reopened in this pair, but was not"
            }
        }

        val seconds = (System.currentTimeMillis() - started) / 1000.0
        println(
            "SWEEP: $pair: ${t.maps} maps in ${"%.1f".format(seconds)}s " +
                "(${t.noData} with no data in this BIN, ${t.constant} constant maps not edited)"
        )
        if (t.mismatched.isNotEmpty()) {
            println(
                "SWEEP: $pair: ${t.mismatched.size} maps refuse edits because their definition does not " +
                    "match this BIN (axis breakpoints out of order): ${t.mismatched.take(8)}"
            )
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
            t.failures += "'${def.tableName}': refused to write the map back unchanged: " +
                result.exceptionOrNull()?.message?.take(200)
            return
        }
        val changed = ReplayOracles.changedOffsets(original, after)
        if (changed.isEmpty()) return
        val (drift, _) = SweepOracles.splitOneCountDrift(def, original, after)
        t.failures += "'${def.tableName}': no-change write changed ${changed.size} bytes" +
            (if (drift > 0) " ($drift values rounded one raw count off)" else "") +
            ": ${hexDiff(changed, original, after)}"
    }

    private fun editWriteReopen(def: TableDefinition, map: Map3d, original: ByteArray, work: File, t: Tally) {
        val edited = ReplayOracles.rotateZ(map)
        if (edited == map) { t.constant++; return }
        work.writeBytes(original)
        val result = runCatching { BinWriter.write(work, def, edited) }
        val after = work.readBytes()
        if (result.isFailure) {
            val message = result.exceptionOrNull()?.message.orEmpty()
            val outOfOrder = SweepOracles.axesOutOfOrder(def, map, original)
            when {
                !after.contentEquals(original) -> t.failures += "'${def.tableName}': a refused edit still changed the file"
                outOfOrder.isNotEmpty() && "does not match" in message -> {
                    t.mismatched += "'${def.tableName}' ${outOfOrder.joinToString("; ")}"
                    t.mismatchedNames += def.tableName
                }
                else -> t.failures += "'${def.tableName}': refused an edit that only reorders its own values: ${message.take(200)}"
            }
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
        if (mismatch.isEmpty()) {
            if (spilled.isEmpty()) t.edited += def.tableName
            return
        }
        val oneCount = SweepOracles.editWithinOneCount(def, original, after)
        t.failures += mismatch.first() + if (oneCount) " (one raw count off what was typed)" else ""
    }

    private fun hexDiff(offsets: List<Int>, before: ByteArray, after: ByteArray): String =
        offsets.take(8).joinToString(", ") { o ->
            "0x${o.toString(16)} %02x->%02x".format(before[o].toInt() and 0xff, after[o].toInt() and 0xff)
        } + if (offsets.size > 8) ", ..." else ""
}
