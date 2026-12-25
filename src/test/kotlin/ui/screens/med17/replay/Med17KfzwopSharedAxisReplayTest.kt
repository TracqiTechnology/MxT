package ui.screens.med17.replay

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.SharedAxisResampleOracle
import androidx.compose.ui.test.onNodeWithText
import ui.screens.torquetiming.TorqueTimingScreen
import ui.screens.me7.replay.Me7ReplayWorkspace
import org.junit.jupiter.api.Tag
import support.nodeText
import replay.ReplayTestBase
import support.runReplayUiTest

/**
 * MED17 404E counterpart of the ME7 shared-axis reproduction. The 404E XDF stores
 * the load breakpoints of 'Opt model ref ignition' (the MED17 profile's KFZWOP,
 * x @0x35260, 12 × u16 LE × 0.0234375 rlmdzs_w %) once for a whole linked-axis
 * family of optimum-ignition maps. Before this change a KFZWOP write that moved a
 * breakpoint left every family member's values on the moved breakpoint.
 *
 * Through the real wiring: edit the last KFZWOP load breakpoint on the screen
 * (220.0078125 → 210 %, raw 9387 → 8960), Write → the screen lists the maps that
 * share the breakpoints → Write All. Expected bytes are hand-derived from the stock
 * BIN (row-major s8 × 0.75 at 0x5DCC0) with the independent oracle; the family is
 * whatever BinWriter.sharedAxisSiblings returns for 0x35260 (never a hand count).
 */
@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
@Tag("replay")
class Med17KfzwopSharedAxisReplayTest : ReplayTestBase() {

    private val workspace = Me7ReplayWorkspace(EcuPlatform.MED17)

    companion object {
        private const val XDF_404E = "example/med17/404E/404E_normal.xdf"
        private const val BIN_404E = "example/med17/404E/MED17_1_62_STOCK.bin"
        private const val PROFILE = "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json"
        private const val KFZWOP_NAME = "Opt model ref ignition"

        private const val LOAD_AXIS = 0x35260
        private const val LOAD_COUNT = 12
        private const val LOAD_SCALE = 0.0234375
        private const val RPM_AXIS = 0x3523E
        private const val RPM_COUNT = 16
        private const val KFZWOP_Z = 0x5DCC0
        private const val ROWS = 16
        private const val COLS = 12
        private const val Z_SCALE = 0.75

        // 210 / 0.0234375 = 8960 exactly: the new last breakpoint. Changed for #136
        // (Admiral ruling, edge hold): it was 240, past the old end, where every family
        // member now holds its old last column and keeps its bytes (master's behaviour
        // too, so the test no longer saw the bug); 210 lies inside the old range
        // (190.0078125 .. 220.0078125), so every map re-interpolates its last column.
        private const val NEW_LAST = 210.0
        private const val NEW_LAST_RAW = 8960

        // Hand derivation (stock bytes, linear interpolation in the last interval,
        // t = (210 − 190.0078125)/(220.0078125 − 190.0078125) = 19.9921875/30):
        //  row 0:  12.75 + t × (12.0 − 12.75) = 12.2501953125 → /0.75 = 16.33… → truncate 16 → 12
        //  row 15: 33.75 + t × (32.25 − 33.75) = 32.750390625 → 43.66… → 43 → 32.25
        private const val ROW0_LAST_DISPLAY = "12"
        private const val ROW15_LAST_DISPLAY = "32.25"
    }

    private lateinit var stock: ByteArray
    private lateinit var stockParsed: Map<TableDefinition, Map3d>

    @kotlin.test.AfterTest
    fun closeWorkspace() = workspace.close()

    @kotlin.test.BeforeTest
    fun openWorkspace() {
        val xdf = PrivateTestData.file(XDF_404E)
        val bin = PrivateTestData.file(BIN_404E)
        workspace.load(xdf, bin)
        stock = bin.readBytes()
        workspace.awaitMapList(what = "404E stock parse") { maps ->
            maps.firstOrNull { it.first.tableName == KFZWOP_NAME }?.second?.xAxis
                ?.lastOrNull()?.let { abs(it - 9387 * LOAD_SCALE) < 1e-9 } == true
        }
        stockParsed = workspace.fixture.tables.toMap()
        workspace.applyBundledProfile(PROFILE)
    }

    private fun u16(bytes: ByteArray, addr: Int): Int =
        (bytes[addr].toInt() and 0xFF) or ((bytes[addr + 1].toInt() and 0xFF) shl 8)

    private fun stockLoadAxis(): DoubleArray = DoubleArray(LOAD_COUNT) { u16(stock, LOAD_AXIS + 2 * it) * LOAD_SCALE }

    private fun newLoadAxis(): DoubleArray = stockLoadAxis().also { it[LOAD_COUNT - 1] = NEW_LAST }

    /**
     * The maps sharing KFZWOP's load-axis storage, as the contracted detection
     * (BinWriter.sharedAxisSiblings) returns them from the app's map list — never a
     * hand count. One entry per z storage (the writer lists each storage once).
     */
    private fun family(kfzwop: TableDefinition): List<TableDefinition> =
        BinWriter.sharedAxisSiblings(kfzwop, workspace.fixture.tables.map { it.first })
            .filter { d -> listOfNotNull(d.xAxis, d.yAxis).any { it.address == LOAD_AXIS } }
            .filter { it.zAxis.address != kfzwop.zAxis.address }
            .distinctBy { it.zAxis.address }

    private fun zScaleOf(def: TableDefinition): Double {
        val m = Regex("""^X\*([0-9.]+)-0\.0$""").find(def.zAxis.equation.replace(" ", ""))
            ?: fail("unexpected z equation for '${def.tableName}': ${def.zAxis.equation}")
        return m.groupValues[1].toDouble()
    }

    @Test
    fun `404E - KFZWOP load-axis change writes the resampled linked-axis family in one confirmed batch`() {
        val kfzwop = assertNotNull(workspace.fixture.findMap(CalibrationMapSlot.KFZWOP), "MED17 profile KFZWOP").first
        assertEquals(KFZWOP_NAME, kfzwop.tableName)
        assertEquals(KFZWOP_Z, kfzwop.zAxis.address)
        assertEquals(LOAD_AXIS, kfzwop.xAxis?.address)
        val family = family(kfzwop)
        assertTrue(family.isNotEmpty(), "0x35260 must be shared on 404E")
        assertTrue(
            family.all { it.xAxis?.address == LOAD_AXIS },
            "every family member stores 0x35260 as its x (load) axis: " +
                family.filter { it.xAxis?.address != LOAD_AXIS }.map { it.tableName }
        )

        runReplayUiTest {
            setContent { workspace.fixture.ProvideKoin { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZWOP) } }
            waitForIdle()
            val last = onNodeWithTag("torque-timing-load-axis_cell_0_${COLS - 1}")
            last.performScrollTo()
            last.performClick()
            last.performClick()
            val editor = onNode(hasSetTextAction() and isFocused())
            editor.performTextReplacement("210")
            editor.performKeyInput { pressKey(Key.Enter) }
            waitForIdle()

            onNodeWithText("Write", substring = true).performClick()
            waitForIdle()
            val listed = nodeText("shared-axis-affected-list").split("•").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            for (d in family) assertTrue(d.tableName in listed, "'${d.tableName}' listed by the KFZWOP write dialog: $listed")
            onNodeWithTag("write-confirm-yes").performClick()
            waitForIdle()
        }

        workspace.awaitMapList(what = "re-parse with the new 404E load axis") { maps ->
            maps.firstOrNull { it.first.tableName == KFZWOP_NAME }?.second?.xAxis
                ?.lastOrNull()?.let { abs(it - NEW_LAST) < 1e-9 } == true
        }
        val after = workspace.tempBin.readBytes()

        // Shared load axis: only the last breakpoint moved; rpm axis untouched.
        for (i in 0 until LOAD_COUNT - 1) assertEquals(u16(stock, LOAD_AXIS + 2 * i), u16(after, LOAD_AXIS + 2 * i), "load axis[$i]")
        assertEquals(NEW_LAST_RAW, u16(after, LOAD_AXIS + 2 * (LOAD_COUNT - 1)), "load axis[last]")
        for (i in 0 until RPM_COUNT) assertEquals(u16(stock, RPM_AXIS + 2 * i), u16(after, RPM_AXIS + 2 * i), "rpm axis[$i]")

        // KFZWOP z, byte level, hand-decoded (row-major signed 8-bit × 0.75).
        val stockAxis = stockLoadAxis()
        val newAxis = newLoadAxis()
        for (r in 0 until ROWS) {
            val row = DoubleArray(COLS) { c -> stock[KFZWOP_Z + r * COLS + c].toInt() * Z_SCALE }
            for (c in 0 until COLS) {
                val expected = SharedAxisResampleOracle.quantize(
                    SharedAxisResampleOracle.interpolateRow(stockAxis, row, newAxis[c]), Z_SCALE
                ).toInt()
                assertEquals(expected, after[KFZWOP_Z + r * COLS + c].toInt(), "KFZWOP z[$r][$c]")
            }
        }

        // Every family member: unmoved breakpoints keep their values, the moved one
        // holds the resample of its stock row (re-parsed by the app, compared in raw counts).
        val reparsed = workspace.fixture.tables.toMap()
        for (d in family) {
            val before = assertNotNull(stockParsed[d], "stock parse of '${d.tableName}'")
            val now = assertNotNull(reparsed[d], "re-parse of '${d.tableName}'")
            val scale = zScaleOf(d)
            assertEquals(NEW_LAST, now.xAxis.last(), "'${d.tableName}' shows the new breakpoint")
            for (r in before.zAxis.indices) {
                val row = DoubleArray(before.zAxis[r].size) { before.zAxis[r][it] }
                for (c in row.indices) {
                    // Changed for #136 (Admiral ruling): a family member is a shared-axis
                    // sibling (SharedAxisBatch.build): no ignition floor, linear inside the
                    // old range, the edge held past it (not reached by 210).
                    val expectedRaw = SharedAxisResampleOracle.quantize(
                        SharedAxisResampleOracle.interpolateRow(
                            stockAxis, row, newAxis[c], floor = Double.NEGATIVE_INFINITY, holdEdges = true
                        ),
                        scale
                    )
                    assertEquals(expectedRaw, (now.zAxis[r][c] / scale).roundToLong(), "'${d.tableName}' z[$r][$c]")
                }
            }
        }

        // Nothing outside the axis + KFZWOP + family z regions changed.
        val allowed = buildList {
            add(LOAD_AXIS until LOAD_AXIS + LOAD_COUNT * 2)
            for (d in listOf(kfzwop) + family) {
                val cells = maxOf(d.zAxis.rowCount, 1) * maxOf(d.zAxis.columnCount, 1)
                add(d.zAxis.address until d.zAxis.address + cells * d.zAxis.sizeBits / 8)
            }
        }
        val illegal = stock.indices.filter { i -> stock[i] != after[i] && allowed.none { i in it } }
        assertTrue(illegal.isEmpty(), "unexpected bytes changed: " + illegal.take(8).joinToString { "0x${it.toString(16)}" })

        // Reopen the screen after the app's own re-parse: it shows the resampled values.
        runReplayUiTest {
            setContent { workspace.fixture.ProvideKoin { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZWOP) } }
            waitForIdle()
            onNodeWithTag("kfzwop-calculated-cell-0-${COLS - 1}").assertTextEquals(ROW0_LAST_DISPLAY)
            onNodeWithTag("kfzwop-calculated-cell-15-${COLS - 1}").assertTextEquals(ROW15_LAST_DISPLAY)
        }
    }
}
