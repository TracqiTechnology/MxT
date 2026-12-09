package ui.components

import data.parser.bin.BinParser
import data.parser.kp.KpHintParser
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.XdfParser
import data.writer.BinWriter
import data.writer.SharedAxisBatch
import domain.math.map.Map3d
import replay.ReplayFixtures
import support.GlobalTestStateSnapshot
import java.io.File
import java.io.FileInputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * #216: a KFZW load or rpm breakpoint write on the 16-bit KFZW BIN with the 2019 XDF and KP is accepted by the writer
 * for any breakpoint value the user may type between its neighbours, not for one value only. The load axis 0x10032 is
 * scaled 0.023438 by the XDF and 0.0234375 by the KP's "KFZW2 16"; for most values both scales give the same counts,
 * and the KP sibling must then keep its own breakpoints instead of taking the XDF-scale ones (which would resample
 * KFZW2 16 along every column and put it one count off KFZW2 on the shared z storage).
 */
class SharedAxisBreakpointSweepTest {
    private val xdf = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
    private val kp = ReplayFixtures.file("example/me7/kp/8D0907551M-20190711.kp")
    private val bin = ReplayFixtures.file("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
    private lateinit var state: GlobalTestStateSnapshot
    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        state = GlobalTestStateSnapshot.capture()
        ReplayFixtures.require(xdf)
        ReplayFixtures.require(kp)
        ReplayFixtures.require(bin)
        tempDir = kotlin.io.path.createTempDirectory("mxt-shared-axis-sweep").toFile()
    }

    @AfterTest
    fun tearDown() {
        state.restore()
        tempDir.deleteRecursively()
    }

    private fun sweep(loadAxis: Boolean): Pair<Int, List<String>> {
        val (_, xdfDefs) = XdfParser.parseToList(FileInputStream(xdf))
        val merged = BinParser.mergeDefinitions(xdfDefs, emptyList(), KpHintParser.parseFileDefinitions(kp))
        val parsed = BinParser.parseToList(FileInputStream(bin), merged)
        BinParser.setMapListForTesting(parsed)
        val copy = bin.copyTo(File(tempDir, "shown-$loadAxis.bin"))
        val (def, current) = parsed.first { it.first.tableName == "KFZW" && it.first.xAxis?.address == 0x10032 }
        val axis = if (loadAxis) current.xAxis else current.yAxis
        val refusals = mutableListOf<String>()
        var tried = 0
        for (i in 1 until axis.size - 1) {
            for (k in 1..9) {
                // A value the user could type: two decimals, strictly between the neighbouring breakpoints.
                val raw = axis[i - 1] + (axis[i + 1] - axis[i - 1]) * k / 10.0
                val value = Math.round(raw * 100.0) / 100.0
                if (value <= axis[i - 1] || value >= axis[i + 1] || value == axis[i]) continue
                val moved = axis.copyOf().also { it[i] = value }
                val primary = def to if (loadAxis) Map3d(moved, current.yAxis, current.zAxis)
                    else Map3d(current.xAxis, moved, current.zAxis)
                val impacts = SharedAxisQuery.affectedTables(merged, def, primary.second, current)
                val batch = SharedAxisBatch.build(primary, sharedAxisSiblingPairs(impacts, parsed))
                tried++
                runCatching { BinWriter.checkBatch(copy, batch) }.onFailure { refusals += "[$i]=$value: ${it.message}" }
            }
        }
        return tried to refusals
    }

    @Test
    fun `every load breakpoint value between its neighbours is accepted by the writer`() {
        val (tried, refusals) = sweep(loadAxis = true)
        assertTrue(tried > 50, "the sweep covers many values, tried $tried")
        assertTrue(refusals.isEmpty(), "${refusals.size} of $tried load writes refused:\n" + refusals.joinToString("\n"))
    }

    @Test
    fun `every rpm breakpoint value between its neighbours is accepted by the writer`() {
        val (tried, refusals) = sweep(loadAxis = false)
        assertTrue(tried > 50, "the sweep covers many values, tried $tried")
        assertTrue(refusals.isEmpty(), "${refusals.size} of $tried rpm writes refused:\n" + refusals.joinToString("\n"))
    }
}
