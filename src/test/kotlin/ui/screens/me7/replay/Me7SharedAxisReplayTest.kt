package ui.screens.me7.replay

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import support.SharedAxisResampleOracle
import ui.screens.kfmiop.KfmiopScreen
import ui.screens.kfzwop.KfzwopScreen
import org.junit.jupiter.api.Tag
import support.nodeText
import replay.ReplayTestBase
import ui.screens.me7.replay.Me7ReplayWorkspace.Companion.STOCK_XDF
import ui.screens.me7.replay.Me7ReplayWorkspace.Companion.STOCK_BIN

/**
 * Reproduction (bug: KFZWOP/KFZWOP2 never resampled when KFMIOP's shared load axis
 * changes): ME7 551M stores the KFMIOP/KFZWOP/KFZWOP2 load breakpoints once
 * (11 × u16 @ 0x162E8). Driving the KFMIOP screen to a new max boost and writing
 * moved those breakpoints while KFZWOP (z @ 0x1140E) and KFZWOP2 (z @ 0x114BE,
 * not even in the MBox profile) kept their old values — silently shifting both
 * ignition maps. After the fix, whichever screen writes first, both maps hold
 * their previous values resampled onto the new breakpoints.
 *
 * Every numeric expectation is derived from stock BIN bytes and hand arithmetic
 * (see SharedAxisResampleOracle and the PR body) — never from MxT's own math.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class Me7SharedAxisReplayTest : ReplayTestBase() {

    private val workspace = Me7ReplayWorkspace()

    companion object {
        private const val LOAD_AXIS_ADDR = 0x162E8
        private const val RPM_AXIS_ADDR = 0x12B04
        private const val KFMIOP_Z = 0x16186
        private const val KFZWOP_Z = 0x1140E
        private const val KFZWOP2_Z = 0x114BE
        private const val LOAD_SCALE = 0.023438
        private const val Z_SCALE = 0.75

        // Typed into the KFMIOP screen.
        private const val MAX_MAP_PRESSURE = "3000"
        private const val MAX_BOOST_PRESSURE = "2500"

        // Hand derivation (PR body): rlsol(pu=1030, ps=2500, tans=0, tmot=96,
        // kfurl=0.106, plsol=2500) = 226.19935864270857 % — BGSRM VE model reverse
        // path, FR me7-raw.txt 54297–54327 (same arithmetic as PR #123).
        // New load axis = proportional stretch keeping the first breakpoint:
        //   new[i] = a0 + (stock[i] − a0)/(stock[10] − a0) × (226.19935864270857 − a0)
        // Encoded raw u16 (value / 0.023438, snap-or-truncate):
        private val NEW_AXIS_RAW = intArrayOf(416, 835, 1293, 2476, 3087, 3697, 4880, 6063, 7284, 8467, 9650)

        // What MapAxis (DecimalFormat "#.00") must display for the computed axis.
        private val NEW_AXIS_DISPLAY =
            arrayOf("9.75", "19.59", "30.32", "58.05", "72.36", "86.67", "114.40", "142.12", "170.75", "198.47", "226.20")

        // Hand-pinned resampled KFZWOP rows (engineering, after write quantization):
        // stock row 0 [25.5, 25.5, 19.5, 15.75, 14.25, 12.75, 9.75, 6.75, 5.25, 3.0, 2.25]
        // resampled onto the new breakpoints (linear inside the old 9.75..191.25 %,
        // truncated to the 0.75 LSB). Changed for #136 (Admiral ruling, edge hold): the
        // new 198.47 and 226.20 % lie past the old end, so columns 9 and 10 hold the
        // old column 10 (row 0: 2.25, not the extrapolated 1.5 and 0.75; row 15: 23.25,
        // not 22.5 and 20.25; KFZWOP2 row 0: 4.5, not 3.75 and 0.75).
        private val KFZWOP_ROW0 = doubleArrayOf(25.5, 24.0, 18.75, 14.25, 12.75, 10.5, 7.5, 5.25, 2.25, 2.25, 2.25)
        private val KFZWOP_ROW15 = doubleArrayOf(46.5, 40.5, 36.0, 31.5, 29.25, 27.75, 27.0, 26.25, 24.0, 23.25, 23.25)
        /** The dialog's wording on a path that resamples the listed maps. */
        private const val RESAMPLED_WORDING = "resampled onto the new breakpoints"

        // Stock KFZWOP2 row 0 (`xxd -s 0x114be -l 11`): 33.75 33.75 30 20.25 17.25 12.75 10.5 9.75 8.25 6.75 4.5.
        private val KFZWOP2_ROW0 = doubleArrayOf(33.75, 33.0, 28.5, 18.0, 12.75, 11.25, 9.75, 8.25, 6.0, 4.5, 4.5)
    }

    private lateinit var stock: ByteArray

    @kotlin.test.AfterTest
    fun closeWorkspace() = workspace.close()

    @kotlin.test.BeforeTest
    fun openWorkspace() {
        workspace.load(STOCK_XDF, STOCK_BIN)
        stock = replay.ReplayFixtures.file(STOCK_BIN).readBytes()
        // Await the production parse of this XDF+BIN (deliberately independent of the
        // mergeDefinitions fix, so the red/green proof fails at the byte assertions).
        workspace.awaitMapList(what = "stock 551M parse") { maps ->
            maps.firstOrNull { it.first.tableName == "KFMIOP" }?.second
                ?.xAxis?.firstOrNull()?.let { abs(it - 9.750208) < 1e-6 } == true &&
                maps.any { it.first.tableName == "KFZWOP2" }
        }
        workspace.applyMBoxProfile()
    }

    private fun u16(bytes: ByteArray, addr: Int): Int =
        (bytes[addr].toInt() and 0xFF) or ((bytes[addr + 1].toInt() and 0xFF) shl 8)

    private fun stockAxis(): DoubleArray = DoubleArray(11) { i -> u16(stock, LOAD_AXIS_ADDR + 2 * i) * LOAD_SCALE }

    private fun stockZRaw(addr: Int): Array<IntArray> =
        Array(16) { r -> IntArray(11) { c -> stock[addr + r * 11 + c].toInt() and 0xFF } }

    /** The exact engineering axis the KFMIOP calculator derives (unquantized). */
    private fun newAxisEngineering(): DoubleArray {
        val a = stockAxis()
        val target = 226.19935864270857
        return DoubleArray(11) { i ->
            if (i == 0) a[0] else a[0] + (a[i] - a[0]) / (a[10] - a[0]) * abs(target - a[0])
        }
    }

    private fun expectedResampledBytes(zAddr: Int): Array<IntArray> =
        // A shared-axis sibling (SharedAxisBatch.build): no ignition floor, edges held (#136).
        SharedAxisResampleOracle.expectedResampledBytes(
            stockAxis(), stockZRaw(zAddr), newAxisEngineering(), Z_SCALE,
            floor = Double.NEGATIVE_INFINITY, holdEdges = true
        )

    private fun assertSharedRegionsHoldExpectedBytes(after: ByteArray) {
        for (i in 0 until 11) {
            assertEquals(NEW_AXIS_RAW[i], u16(after, LOAD_AXIS_ADDR + 2 * i), "shared load axis[$i]")
        }
        val expectedKfzwop = expectedResampledBytes(KFZWOP_Z)
        val expectedKfzwop2 = expectedResampledBytes(KFZWOP2_Z)
        for (r in 0 until 16) for (c in 0 until 11) {
            assertEquals(expectedKfzwop[r][c], after[KFZWOP_Z + r * 11 + c].toInt() and 0xFF, "KFZWOP z[$r][$c]")
            assertEquals(expectedKfzwop2[r][c], after[KFZWOP2_Z + r * 11 + c].toInt() and 0xFF, "KFZWOP2 z[$r][$c]")
        }
        // Hand-pinned rows double-check the oracle itself.
        assertContentEquals(KFZWOP_ROW0.toTypedArray(), Array(11) { c -> (after[KFZWOP_Z + c].toInt() and 0xFF) * Z_SCALE })
        assertContentEquals(KFZWOP_ROW15.toTypedArray(), Array(11) { c -> (after[KFZWOP_Z + 15 * 11 + c].toInt() and 0xFF) * Z_SCALE })
        assertContentEquals(KFZWOP2_ROW0.toTypedArray(), Array(11) { c -> (after[KFZWOP2_Z + c].toInt() and 0xFF) * Z_SCALE })
    }

    private fun assertOnlyExpectedRegionsChanged(after: ByteArray, allowKfmiopZ: Boolean = true) {
        val allowed = buildList {
            add(LOAD_AXIS_ADDR until LOAD_AXIS_ADDR + 22)
            add(KFZWOP_Z until KFZWOP_Z + 176)
            add(KFZWOP2_Z until KFZWOP2_Z + 176)
            if (allowKfmiopZ) add(KFMIOP_Z until KFMIOP_Z + 352)
        }
        val illegal = stock.indices.filter { i -> stock[i] != after[i] && allowed.none { i in it } }
        assertTrue(
            illegal.isEmpty(),
            "unexpected bytes changed: " + illegal.take(8).joinToString { "0x${it.toString(16)}" }
        )
        assertContentEquals(
            stock.copyOfRange(RPM_AXIS_ADDR, RPM_AXIS_ADDR + 32),
            after.copyOfRange(RPM_AXIS_ADDR, RPM_AXIS_ADDR + 32),
            "shared rpm axis must be untouched"
        )
    }

    /** The map names #133's shared-axis write dialog lists. */
    private fun ComposeUiTest.sharedAxisListed(): Set<String> =
        nodeText("shared-axis-affected-list").split("•").map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    /** Drives the KFMIOP screen: type pressures, optionally verify the shown axis, write. */
    private fun driveKfmiopScreen(write: Boolean, verifyDisplayedAxis: Boolean = false) = runComposeUiTest {
        setContent { KfmiopScreen() }
        onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement(MAX_MAP_PRESSURE)
        onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement(MAX_BOOST_PRESSURE)
        waitForIdle()
        if (verifyDisplayedAxis) {
            for (i in listOf(0, 1, 5, 10)) {
                onNodeWithTag("kfmiop-shared-x_cell_0_$i").assertTextEquals(NEW_AXIS_DISPLAY[i])
            }
        }
        if (write) {
            onNodeWithTag("kfmiop-write-button").performClick()
            waitForIdle()
            // #133's single write confirmation lists exactly the tables sharing the
            // storage; confirming writes them in the same batch, resampled.
            assertEquals(setOf("KFZWOP", "KFZWOP2"), sharedAxisListed(), "sharers listed by the KFMIOP write dialog")
            // This confirmation resamples the sharers (SharedAxisBatch.build), and
            // the dialog must say so — not #133's "kept unchanged (not resampled)".
            val warning = nodeText("shared-axis-warning")
            assertTrue(RESAMPLED_WORDING in warning, "KFMIOP dialog must say the sharers are resampled: $warning")
            assertFalse("not resampled" in warning, "KFMIOP dialog must not say 'not resampled': $warning")
            onNodeWithTag("write-confirm-yes").performClick()
            waitForIdle()
        }
    }

    private fun awaitReparsedNewAxis() {
        workspace.awaitMapList(what = "re-parse with the new load axis") { maps ->
            maps.firstOrNull { it.first.tableName == "KFZWOP" }?.second?.xAxis
                ?.lastOrNull()?.let { abs(it - 9650 * LOAD_SCALE) < 1e-6 } == true
        }
    }

    @Test
    fun `forward order - writing KFMIOP resamples KFZWOP and KFZWOP2 in the same batch`() {
        driveKfmiopScreen(write = true, verifyDisplayedAxis = true)

        awaitReparsedNewAxis()
        val after = workspace.tempBin.readBytes()
        assertSharedRegionsHoldExpectedBytes(after)
        assertFalse(
            stock.copyOfRange(KFMIOP_Z, KFMIOP_Z + 352).contentEquals(after.copyOfRange(KFMIOP_Z, KFMIOP_Z + 352)),
            "KFMIOP z must have been rescaled"
        )
        assertOnlyExpectedRegionsChanged(after)

        // Open KFZWOP after the app's own re-parse: the input table shows the
        // resampled values; an immediate write is an identity rewrite.
        runComposeUiTest {
            setContent { KfzwopScreen() }
            onNodeWithTag("kfzwop-input-cell-0-1").assertTextEquals("24")
            onNodeWithTag("kfzwop-input-cell-0-2").assertTextEquals("18.75")
            onNodeWithTag("kfzwop-input-cell-15-10").assertTextEquals("23.25")
            onNodeWithTag("kfzwop-write-button").performClick()
            waitForIdle()
            onNodeWithTag("write-confirm-yes").performClick()
            waitForIdle()
        }
        val afterIdentity = workspace.tempBin.readBytes()
        assertContentEquals(after, afterIdentity, "KFZWOP rewrite after the re-parse must be an identity write")

        // And the screen still shows the same values after the app re-parses again.
        awaitReparsedNewAxis()
        runComposeUiTest {
            setContent { KfzwopScreen() }
            onNodeWithTag("kfzwop-input-cell-0-1").assertTextEquals("24")
            onNodeWithTag("kfzwop-input-cell-15-10").assertTextEquals("23.25")
        }
    }

    @Test
    fun `reverse order - KFZWOP write is refused on screen until KFMIOP is written`() {
        // 1. KFMIOP screen computes the new axis (emits the sync signal), no write.
        driveKfmiopScreen(write = false)

        // 2. KFZWOP screen: apply the recalculated load axis from the banner, try to
        //    write. KFMIOP shares this axis and its torque calculation must run from
        //    the original BIN, so the KFZWOP-first order is refused on screen.
        //    Everything up to the refusal is driven through texts and tags that are
        //    already on master (sync banner, Comparison tab, Write/Yes), so without the
        //    fix this test fails at the missing refusal, not at a test tag this fix added.
        runComposeUiTest {
            setContent { KfzwopScreen() }
            waitForIdle()
            onNodeWithText("KFMIOP load axis was recalculated.").assertExists()
            onNodeWithText("Apply to KFZWOP").performClick()
            waitForIdle()
            onNodeWithText("KFZWOP (Comparison)").performClick()
            waitForIdle()
            // Hand-computed unquantized resample of stock row 0 at the new breakpoints.
            onNodeWithTag("kfzwop-calculated-cell-0-0").assertTextEquals("25.5")
            onNodeWithTag("kfzwop-calculated-cell-0-1").assertTextEquals("24.44")
            onNodeWithTag("kfzwop-calculated-cell-15-10").assertTextEquals("21")
            onNodeWithText("Write KFZWOP").performClick()
            waitForIdle()
            // #133's single write confirmation (it lists KFMIOP and KFZWOP2 here).
            // This path refuses instead of writing, so the dialog must not claim the
            // sharers will be resampled.
            val warning = nodeText("shared-axis-warning")
            assertFalse(RESAMPLED_WORDING in warning, "refused KFZWOP-first path must not claim resampling: $warning")
            onNodeWithTag("write-confirm-yes").performClick()
            waitForIdle()
            // New control (the fix): the KFZWOP-first order is refused, and the BIN
            // must stay untouched (asserted below).
            onNodeWithTag("kfzwop-order-refusal")
                .assertTextEquals("Write KFMIOP first: KFZWOP and KFZWOP2 share its axis")
        }
        // Nothing was written.
        assertContentEquals(stock, workspace.tempBin.readBytes(), "refused order must leave the BIN untouched")

        // 3. The accepted order still works afterwards and gives the forward bytes —
        //    KFMIOP z is computed from the ORIGINAL BIN by construction.
        driveKfmiopScreen(write = true)
        awaitReparsedNewAxis()
        val after = workspace.tempBin.readBytes()
        assertSharedRegionsHoldExpectedBytes(after)
        assertOnlyExpectedRegionsChanged(after)
    }

    /**
     * Review finding kfzwop-axis-edit-dead-end: once KFMIOP's recalculated axis is
     * written, KFMIOP has no axis change pending, so a later KFZWOP load-axis edit
     * must not be refused with "Write KFMIOP first" (it was refused on every edit,
     * forever). The edit goes through the shared-axis confirmation, which lists
     * KFMIOP and KFZWOP2, and the batch resamples both onto the moved breakpoint.
     *
     * Hand derivation: after the forward write the load axis is NEW_AXIS_RAW
     * (… 8467, 9650). The last breakpoint is edited to 220 % (inside the old
     * range, so every cell interpolates): 220 / 0.023438 = 9386.47 → truncated
     * raw 9386 (= 219.989 %). KFZWOP/KFZWOP2 rows are the oracle's linear
     * interpolation of the forward-written bytes between 198.47 % and 226.20 %.
     */
    @Test
    fun `after KFMIOP is written a KFZWOP load-axis edit is not refused and resamples its sharers`() {
        driveKfmiopScreen(write = true)
        awaitReparsedNewAxis()
        val forward = workspace.tempBin.readBytes()
        val forwardAxis = DoubleArray(11) { i -> u16(forward, LOAD_AXIS_ADDR + 2 * i) * LOAD_SCALE }
        val editedAxis = forwardAxis.copyOf().also { it[10] = 220.0 }

        runComposeUiTest {
            setContent { KfzwopScreen() }
            waitForIdle()
            val last = onNodeWithTag("kfzwop-output-x_cell_0_10")
            last.performScrollTo()
            last.performClick()
            last.performClick()
            val editor = onNode(hasSetTextAction() and isFocused())
            editor.performTextReplacement("220")
            editor.performKeyInput { pressKey(Key.Enter) }
            waitForIdle()

            onNodeWithTag("kfzwop-write-button").performClick()
            waitForIdle()
            assertEquals(setOf("KFMIOP", "KFZWOP2"), sharedAxisListed(), "sharers listed by the KFZWOP write dialog")
            onNodeWithTag("write-confirm-yes").performClick()
            waitForIdle()
            onNodeWithTag("kfzwop-order-refusal").assertDoesNotExist()
        }

        val after = workspace.tempBin.readBytes()
        for (i in 0 until 10) {
            assertEquals(u16(forward, LOAD_AXIS_ADDR + 2 * i), u16(after, LOAD_AXIS_ADDR + 2 * i), "load axis[$i]")
        }
        assertEquals(9386, u16(after, LOAD_AXIS_ADDR + 20), "load axis[10]")
        for (zAddr in listOf(KFZWOP_Z, KFZWOP2_Z)) {
            val forwardZ = Array(16) { r -> IntArray(11) { c -> forward[zAddr + r * 11 + c].toInt() and 0xFF } }
            val expected = SharedAxisResampleOracle.expectedResampledBytes(
                forwardAxis, forwardZ, editedAxis, Z_SCALE, floor = Double.NEGATIVE_INFINITY, holdEdges = true
            )
            for (r in 0 until 16) for (c in 0 until 11) {
                assertEquals(expected[r][c], after[zAddr + r * 11 + c].toInt() and 0xFF, "z@0x${zAddr.toString(16)}[$r][$c]")
            }
        }
        assertFalse(
            forward.copyOfRange(KFMIOP_Z, KFMIOP_Z + 352).contentEquals(after.copyOfRange(KFMIOP_Z, KFMIOP_Z + 352)),
            "KFMIOP z must be resampled by the KFZWOP batch"
        )
        val allowed = listOf(
            LOAD_AXIS_ADDR until LOAD_AXIS_ADDR + 22,
            KFZWOP_Z until KFZWOP_Z + 176,
            KFZWOP2_Z until KFZWOP2_Z + 176,
            KFMIOP_Z until KFMIOP_Z + 352
        )
        val illegal = forward.indices.filter { i -> forward[i] != after[i] && allowed.none { i in it } }
        assertTrue(illegal.isEmpty(), "unexpected bytes changed: " + illegal.take(8).joinToString { "0x${it.toString(16)}" })
    }
}
