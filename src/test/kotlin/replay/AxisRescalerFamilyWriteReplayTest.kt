@file:OptIn(ExperimentalTestApi::class)

package replay

import replay.ComposeInteractions.setMe7MapRange
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import domain.model.me7.Me7Checksum
import org.junit.jupiter.api.Tag
import replay.ComposeInteractions.bandWriteButton
import replay.ComposeInteractions.clickBandWrite
import replay.ComposeInteractions.editCell
import support.Me7RealWiringTestBase
import support.RealWiringTestBase
import support.Med17RealWiringTestBase
import support.runReplayUiTest
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.navigation.ToolsTab
import java.io.File
import java.math.BigDecimal
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val WAIT_MS = 120_000L

/**
 * The Axis Rescaler writing a map of the car with its family, on the app's own wiring: ME7 551M,
 * `8D0907551M-0002.bin` with `8D0907551M-20190711.xdf`. Which maps stand on an axis, and every address, scale and
 * expected byte, come from the XDF and the BIN as [RawXdf] reads them, never from MxT's parser, writer or math.
 *
 * On the shared addresses: KFLDIMX has a load axis of its own at 0x12B26 and shares the engine-speed axis at 0x12AE2
 * with KFLDRL; the 8-bit load axis of KFZW at 0x100FF carries KFZW, KFZW2, KFZWMS, KFDZK and KFSWKFZK; KFMDS stands
 * on KFMIOP's axes, at 0x162E8 and 0x12B04, with KFZWOP and KFZWOP2.
 */
@Tag("replay")
class AxisRescalerFamilyWriteReplayTest : Me7RealWiringTestBase() {

    private val xdf by lazy { RawXdf(xdfFile) }

    private fun table(name: String, xAt: Int? = null) =
        xdf.tables.first { it.name == name && (xAt == null || it.x?.address == xAt) }

    private fun onRescaler(test: ComposeUiTest.() -> Unit) {
        runReplayUiTest(size = Size(1440f, 2400f)) {
            val navState = NavigationState().also { it.navigateToTools(ToolsTab.AXIS_RESCALER) }
            setFixtureContent { MxTApp(navState) }
            waitForIdle()
            test()
        }
    }

    @Test
    fun `an axis KFLDIMX has to itself takes KFLDIMX alone, and the car reads it back`() = onRescaler {
        val before = tempBinFile.readBytes()
        val map = table("KFLDIMX")
        val move = Move(map.x!!, before)

        pickAxisRescalerMap("KFLDIMX")
        editCell("axis-output-x_cell_0_1", move.typed)
        waitUntil(timeoutMillis = WAIT_MS) { canWrite() }
        assertTrue(bandSays("KFLDIMX axes"))
        assertTrue(bandSays("axes and map"))

        assertLoadMoved(before, write(tempBinFile, before), move, listOf(map))

        // The app reads the draft again; picking the map anew shows the breakpoint the file now has.
        awaitParsedMap("KFLDIMX") { abs(it.xAxis[1] - move.axis.value(move.wanted.toDouble())) < 1e-6 }
        pickAxisRescalerMap("KFLDIMX")
        onNodeWithTag("axis-input-x_cell_0_1").assertTextEquals(twoDecimals(move.axis.value(move.wanted.toDouble())))
    }

    @Test
    fun `the engine-speed axis KFLDIMX shares takes KFLDRL with it`() = onRescaler {
        val before = tempBinFile.readBytes()
        val maps = listOf(table("KFLDIMX"), table("KFLDRL"))
        val move = Move(maps.first().y!!, before)
        assertEquals(maps.first().y!!.address, maps.last().y!!.address)

        pickAxisRescalerMap("KFLDIMX")
        editCell("axis-output-y_cell_0_1", move.typed)
        waitUntil(timeoutMillis = WAIT_MS) { canWrite() }
        assertTrue(bandSays("KFLDRL"))
        assertTrue(bandSays("axes and 2 maps"))
        val after = write(tempBinFile, before)

        assertEquals(move.wanted, axisRaw(move.axis, after, 1))
        for (map in maps) for (column in 0 until map.z.cols) {
            assertBetween(
                "${map.name} column $column", map.z.raw(before, 1, column), map.z.raw(before, 2, column), move.share,
                map.z.raw(after, 1, column),
            )
        }
        assertOnlyChanged(
            before, after,
            listOf(elementBytes(move.axis, 1)) + maps.flatMap { map -> (0 until map.z.cols).map { cellBytes(map.z, 1, it) } } +
                Me7Checksum.checksumByteRanges(after),
        )
    }

    @Test
    fun `the KFZW load axis takes every map on it`() = onRescaler {
        val before = tempBinFile.readBytes()
        val maps = listOf("KFZW", "KFZW2", "KFZWMS", "KFDZK", "KFSWKFZK").map { table(it, xAt = 0x100FF) }
        assertEquals(maps.map { it.name }.sorted(), xdf.tables.filter { it.x?.address == 0x100FF }.map { it.name }.sorted())
        val move = Move(maps.first().x!!, before)

        pickAxisRescalerMap("KFZW")
        editCell("axis-output-x_cell_0_1", move.typed)
        waitUntil(timeoutMillis = WAIT_MS) { canWrite() }
        assertTrue(bandSays("axes and 5 maps"))

        assertLoadMoved(before, write(tempBinFile, before), move, maps)
    }

    @Test
    fun `KFMDS takes KFMIOP with it, and the band says KFMIRL stays`() = onRescaler {
        val before = tempBinFile.readBytes()
        val maps = listOf("KFMDS", "KFMIOP", "KFZWOP", "KFZWOP2").map { table(it) }
        val move = Move(maps.first().x!!, before)
        assertEquals(listOf(0x162E8), maps.map { it.x!!.address }.distinct())

        pickAxisRescalerMap("KFMDS")
        assertTrue(!bandSays("stays as it is"))
        editCell("axis-output-x_cell_0_1", move.typed)
        waitUntil(timeoutMillis = WAIT_MS) { canWrite() }
        assertTrue(bandSays("KFMIOP moves, KFMIRL stays as it is"))
        assertTrue(bandSays("axes and 4 maps"))

        assertLoadMoved(before, write(tempBinFile, before), move, maps)
    }

    @Test
    fun `the torque maps are not written here, the band opens Torque & Timing`() = onRescaler {
        val before = sha256(tempBinFile)
        for (name in listOf("KFMIOP", "KFMIRL", "KFZWOP", "KFZWOP2")) {
            pickAxisRescalerMap(name)
            waitUntil(timeoutMillis = WAIT_MS) { bandSays("Open Torque & Timing") }
            assertTrue(!canWrite(), "$name has no write here")
        }
        onNode(hasText("Open Torque & Timing") and hasClickAction()).performClick()
        waitForIdle()
        waitUntil(timeoutMillis = WAIT_MS) { onAllNodesWithTag("torque-timing-page").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(before, sha256(tempBinFile))
    }

    @Test
    fun `the load axis of Torque & Timing, typed pressures included, becomes the new X axis`() = runReplayUiTest(
        size = Size(1440f, 2400f),
    ) {
        val navState = NavigationState().also { it.openStep(CalibrationStepId.TORQUE_TIMING) }
        setFixtureContent { MxTApp(navState) }
        waitUntil(timeoutMillis = WAIT_MS) { onAllNodesWithTag("kfmiop-target-map-pressure").fetchSemanticsNodes().isNotEmpty() }
        val before = axisShown("kfmiop-shared-x")
        setMe7MapRange("3000")
        onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("2500")
        waitUntil(timeoutMillis = WAIT_MS) { axisShown("kfmiop-shared-x") != before }
        val torqueTiming = axisShown("kfmiop-shared-x")

        navState.navigateToTools(ToolsTab.AXIS_RESCALER)
        waitForIdle()
        waitUntil(timeoutMillis = WAIT_MS) { onAllNodesWithTag("axis-torque-load").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("axis-torque-load").performScrollTo().performClick()
        waitForIdle()

        assertEquals(torqueTiming, axisShown("axis-output-x"))
    }

    @Test
    fun `nothing is written with nothing moved, at another size, or with a breakpoint the file cannot hold`() =
        onRescaler {
            val before = sha256(tempBinFile)

            pickAxisRescalerMap("KFZW")
            assertTrue(!canWrite(), "nothing has moved")

            onNodeWithTag("axis-output-cols").performScrollTo().performTextReplacement("10")
            waitForIdle()
            waitUntil(timeoutMillis = WAIT_MS) { bandSays("KFZW is 16 × 12 in the file") }
            assertTrue(!canWrite())

            onNodeWithTag("axis-output-cols").performScrollTo().performTextReplacement("12")
            waitForIdle()
            // 300 % load is past the 191.25 % the 8-bit axis can hold.
            editCell("axis-output-x_cell_0_11", "300")
            waitUntil(timeoutMillis = WAIT_MS) { bandSays("191.25") }
            assertTrue(!canWrite())

            assertEquals(before, sha256(tempBinFile))
        }

    private fun twoDecimals(value: Double) = String.format(java.util.Locale.ROOT, "%.2f", value)

}

/**
 * The same write on MED17 404E (DAZA), where KFZWOP stands on axes of its own and is written here with its family. The
 * maps on the axis are those the private XDF places on its address.
 */
@Tag("replay")
class AxisRescalerMed17FamilyWriteReplayTest : Med17RealWiringTestBase() {

    @Test
    fun `KFZWOP takes every map on its load axis`() = assertWholeAxisWritten("Opt model ref ignition", count = 18)

    @Test
    fun `KFZW takes every map on its load axis, the copies no definition lists included`() =
        assertWholeAxisWritten(RealWiringTestBase.KFZW_TITLE, count = 88)

    /** [count] is the handoff's for this engine: the maps the definition lists and the unlisted copies behind them. */
    private fun assertWholeAxisWritten(name: String, count: Int) = runReplayUiTest(size = Size(1440f, 2400f)) {
        val xdf = RawXdf(xdfFile)
        val picked = xdf.tables.first { it.name == name }
        val address = picked.x!!.address!!
        val maps = xdf.tables.filter { it.x?.address == address }.distinctBy { it.z.address }
        // No map holds this axis as its rows, so the columns are all there is to read back.
        assertEquals(maps.size, xdf.tables.filter { address in listOf(it.x?.address, it.y?.address) }.distinctBy { it.z.address }.size)
        val navState = NavigationState().also { it.navigateToTools(ToolsTab.AXIS_RESCALER) }
        setFixtureContent { MxTApp(navState) }
        waitForIdle()
        val before = tempBinFile.readBytes()
        val move = Move(picked.x!!, before)
        val copies = unlistedCopies(xdf, maps, before)
        assertEquals(count, maps.size + copies.size, "maps on the axis")

        pickAxisRescalerMap(name)
        editCell("axis-output-x_cell_0_1", move.typed)
        waitUntil(timeoutMillis = WAIT_MS) { canWrite() }
        assertTrue(bandSays("axes and $count maps"), "$count maps are on the axis")

        assertLoadMoved(before, write(tempBinFile, before), move, maps + copies, checksums = emptyList())
    }
}

/** The two slots behind a listed map that the definition puts no table on, where the second repeats the map. */
internal fun unlistedCopies(xdf: RawXdf, maps: List<RawXdf.Table>, bin: ByteArray): List<RawXdf.Table> =
    maps.flatMap { map ->
        val size = map.z.bytes!!.count()
        val own = bin.copyOfRange(map.z.address!!, map.z.address!! + size)
        val blocks = listOf(map.z.address!! + size, map.z.address!! + 2 * size)
        val taken = xdf.tables.flatMap { other -> listOfNotNull(other.z.bytes, other.x?.bytes, other.y?.bytes) }
            .any { there -> there.first < blocks.last() + size && blocks.first() <= there.last }
        if (blocks.last() + size > bin.size) return@flatMap emptyList()
        val repeated = bin.copyOfRange(blocks.last(), blocks.last() + size).contentEquals(own)
        if (taken || !repeated || own.all { it == 0.toByte() } || own.all { it == (-1).toByte() }) emptyList()
        else blocks.map { map.copy(z = map.z.copy(address = it)) }
    }

private fun ComposeUiTest.axisShown(prefix: String): List<String> =
    generateSequence(0) { it + 1 }
        .map { onAllNodesWithTag("${prefix}_cell_0_$it").fetchSemanticsNodes() }
        .takeWhile { it.isNotEmpty() }
        .map { nodes -> nodes.first().config[SemanticsProperties.Text].joinToString("") { it.text } }
        .toList()

internal fun ComposeUiTest.pickAxisRescalerMap(name: String) {
    onNodeWithTag("axis-car-map").performScrollTo().performClick()
    waitForIdle()
    onNodeWithTag("map-picker-list").performScrollToNode(hasTestTag("map-picker-item-$name"))
    onAllNodesWithTag("map-picker-item-$name").onFirst().performClick()
    waitForIdle()
    onNodeWithTag("map-picker-set").performClick()
    waitForIdle()
    waitUntil(timeoutMillis = WAIT_MS) { onAllNodesWithTag("axis-input-size").fetchSemanticsNodes().isNotEmpty() }
}

private fun axisRaw(axis: RawXdf.Axis, bin: ByteArray, i: Int): Long =
    if (axis.rows == 1) axis.raw(bin, 0, i) else axis.raw(bin, i, 0)

private fun elementBytes(axis: RawXdf.Axis, i: Int): IntRange {
    val size = axis.bits / 8
    return axis.address!! + i * size until axis.address!! + (i + 1) * size
}

private fun cellBytes(map: RawXdf.Axis, row: Int, column: Int): IntRange {
    val size = map.bits / 8
    val at = map.address!! + size * (row * map.cols + column)
    return at until at + size
}

/** The second breakpoint of [axis] moved halfway to the third, on a whole raw count. */
private class Move(val axis: RawXdf.Axis, bin: ByteArray) {
    val first = axisRaw(axis, bin, 1)
    val second = axisRaw(axis, bin, 2)
    val wanted = (first + second) / 2
    val typed: String = BigDecimal(axis.value(wanted.toDouble()).toString()).stripTrailingZeros().toPlainString()
    val share = (wanted - first).toDouble() / (second - first)

    init {
        assertTrue(wanted > first, "the two breakpoints at 0x${axis.address!!.toString(16)} leave no room")
    }
}

/** What the ECU read at the new breakpoint: the straight line between the two it lay between, less than a count off
 * because the writer drops a fraction of a count. */
private fun assertBetween(what: String, from: Long, to: Long, share: Double, stored: Long) {
    val expected = from + (to - from) * share
    assertTrue(abs(stored - expected) < 1.0, "$what: expected $expected, stored $stored")
}

/** The ME7 checksums follow every write, as in the other ME7 readback tests. */
private fun assertLoadMoved(
    before: ByteArray, after: ByteArray, move: Move, maps: List<RawXdf.Table>,
    checksums: List<IntRange> = Me7Checksum.checksumByteRanges(after),
) {
    assertEquals(move.wanted, axisRaw(move.axis, after, 1), "the new breakpoint")
    for (map in maps) for (row in 0 until map.z.rows) {
        assertBetween(
            "${map.name} row $row", map.z.raw(before, row, 1), map.z.raw(before, row, 2), move.share,
            map.z.raw(after, row, 1),
        )
    }
    assertOnlyChanged(
        before, after,
        listOf(elementBytes(move.axis, 1)) + maps.flatMap { map -> (0 until map.z.rows).map { cellBytes(map.z, it, 1) } } +
            checksums,
    )
}

private fun assertOnlyChanged(before: ByteArray, after: ByteArray, owned: List<IntRange>) {
    assertEquals(before.size, after.size)
    val stray = before.indices.filter { at -> before[at] != after[at] && owned.none { at in it } }
    assertEquals(emptyList(), stray.take(8).map { "0x" + it.toString(16) }, "bytes outside the batch changed")
}

private fun ComposeUiTest.bandSays(text: String) =
    onAllNodes(hasText(text, substring = true) and hasAnyAncestor(hasTestTag("axis-write-band")), useUnmergedTree = true)
        .fetchSemanticsNodes().isNotEmpty()

private fun ComposeUiTest.canWrite() =
    onAllNodes(bandWriteButton("axis-write-band") and isEnabled()).fetchSemanticsNodes().isNotEmpty()

private fun ComposeUiTest.write(draft: File, before: ByteArray): ByteArray {
    clickBandWrite("axis-write-band")
    waitUntil(timeoutMillis = WAIT_MS) { !draft.readBytes().contentEquals(before) }
    waitForIdle()
    return draft.readBytes()
}
