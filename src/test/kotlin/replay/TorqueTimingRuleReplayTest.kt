package replay

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import data.model.EcuPlatform
import domain.port.CalibrationMapSlot
import domain.port.KfmiopSettings
import org.junit.jupiter.api.Test
import support.nodeText
import support.runReplayUiTest
import ui.screens.torquetiming.TorqueTimingPill
import ui.screens.torquetiming.TorqueTimingScreen
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * End-to-end real-wiring tests proving Points 1 and 2 of the unified Torque & Timing rules:
 * - Opening the page and visiting KFMIOP/other pills leaves zero maps to write.
 * - Editing only KFZWOP writes KFZWOP (+ KFZW_UM if it follows) and leaves KFMIOP byte-identical.
 * - A stored target differing from the file does not dirty KFMIOP on open.
 * - Entering a target propagates to KFZWOP in one commit; ticking Keep reverts timing axes and leaves KFMIOP untouched.
 * - Hand-editing an axis shared with KFMIOP resamples KFMIOP and attaches KFMI_UM.
 */
@OptIn(ExperimentalTestApi::class)
class TorqueTimingRuleReplayTest : ReplayTestBase() {

    private companion object {
        val ME7_XDF = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
        val ME7_BIN = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
    }

    // Addresses from the definition, read by the test's own XDF reader.
    private val xdf by lazy { RawXdf(ME7_XDF) }
    private fun map(name: String) = xdf.tables.first { it.name == name }
    private val kfmiopLoadAxis by lazy { map("KFMIOP").x!!.bytes!! }
    private val kfmiopRpmAxis by lazy { map("KFMIOP").y!!.bytes!! }
    private val kfmiop by lazy { map("KFMIOP").z.bytes!! }
    private val kfzwop by lazy { map("KFZWOP").z.bytes!! }
    private val kfzwUm by lazy { map("KFZW_UM").z.bytes!! }
    private val kfmiUm by lazy { map("KFMI_UM").z.bytes!! }

    private fun openMe7(): ByteArray {
        val tune = loadTune(
            platform = EcuPlatform.ME7,
            xdfSource = ME7_XDF,
            binSource = ME7_BIN,
            profileResource = "/profiles/MBox.mxtprofile.json",
            xdfReady = { defs -> defs.any { it.tableName == "KFMIOP" } },
            mapsReady = { maps -> maps.any { it.first.tableName == "KFMIOP" } && maps.any { it.first.tableName == "KFZWOP" } },
        )
        return tune.binFile.readBytes()
    }

    private fun readBinBytes(): ByteArray = draftCar!!.draftBin.readBytes()

    /** After a write the file is what the page shows: no pill offers another. */
    private fun SkikoComposeUiTest.assertNothingLeftToWrite() {
        for (pill in listOf("kfmiop", "kfmirl", "kfzwop", "kfzw")) {
            onNodeWithTag("torque-timing-pill-$pill").performClick()
            waitForIdle()
            waitUntil("$pill offers no write", timeoutMillis = 30_000) {
                onAllNodes(hasText("Write", substring = true) and isEnabled()).fetchSemanticsNodes().isEmpty()
            }
        }
    }

    /**
     * The whole file against what a write may move: the [named] maps' cells, the axes that moved, the maps that read those
     * axes, and the followers of a map that was written. Nothing else.
     */
    private fun assertAllowed(stock: ByteArray, after: ByteArray, vararg named: String) {
        fun called(names: List<String>) = xdf.tables.filter { it.name in names }
        fun changed(name: String) = called(listOf(name)).any { t -> t.z.bytes!!.any { stock[it] != after[it] } }
        val moved = xdf.tables.flatMap { listOfNotNull(it.x, it.y) }.filter { a -> a.bytes?.any { stock[it] != after[it] } == true }
        val movedAt = moved.map { it.address }.toSet()
        val readers = xdf.tables.filter { t -> listOfNotNull(t.x?.address, t.y?.address).any { it in movedAt } }
        val followers = buildList {
            if (changed("KFMIOP")) addAll(listOf("KFMIRL", "KFMDS", "MDNORM", "KFMRES", "KFMRESK", "KFDMDARO", "KFDMDADP", "KFMI_UM"))
            if (changed("KFZWOP") || changed("KFZWOP2")) add("KFZW_UM")
        }
        val allowed = (called(named.toList()) + readers + called(followers)).flatMap { it.z.bytes?.toList().orEmpty() }.toSet() +
            moved.flatMap { it.bytes!!.toList() }
        assertEquals(emptyList(), SweepOracles.nonChecksumChangedOffsets(stock, after).filter { it !in allowed }, "bytes the write may not move")
    }

    private fun rawIopRanges(): List<IntRange> = listOf(kfmiopLoadAxis, kfmiopRpmAxis, kfmiop)

    @Test
    fun `opening all pills then editing only KFZWOP leaves KFMIOP and both its axes byte-identical`() {
        val stock = openMe7()

        runReplayUiTest {
            setFixtureContent { TorqueTimingScreen(navState = null, initialPill = TorqueTimingPill.KFMIOP) }
            waitForIdle()
            onNodeWithTag("torque-timing-pill-kfmirl").performClick()
            waitForIdle()
            onNodeWithTag("torque-timing-pill-kfzw").performClick()
            waitForIdle()
            onNodeWithTag("torque-timing-pill-kfzwop").performClick()
            waitForIdle()

            // Nothing pending after visiting every pill
            onNodeWithText("Write", substring = true).assertDoesNotExist()

            // Edit only KFZWOP cell (0,0) by -1.5 deg
            val cell = onNodeWithTag("kfzwop-calculated-cell-0-0")
            cell.performScrollTo()
            cell.performClick()
            cell.performClick()
            val editor = onNode(hasSetTextAction() and isFocused())
            editor.performTextReplacement("24")
            editor.performKeyInput { pressKey(Key.Enter) }
            waitForIdle()

            onNodeWithText("Write", substring = true).performClick()
            waitForIdle()
            onNodeWithTag("write-confirm-yes").performClick()
            waitForIdle()
            assertNothingLeftToWrite()
        }

        val after = readBinBytes()
        for (range in rawIopRanges()) {
            assertContentEquals(
                stock.copyOfRange(range.first, range.last + 1),
                after.copyOfRange(range.first, range.last + 1),
                "KFMIOP region ${range.first.toString(16)}..${range.last.toString(16)} must remain byte-identical"
            )
        }
        assertOnlyTimingBytes(stock, after)
    }

    /** KFZWOP[0][0] changed, and nothing but KFZWOP and the KFZW_UM that follows it. */
    private fun assertOnlyTimingBytes(stock: ByteArray, after: ByteArray) {
        val changed = SweepOracles.nonChecksumChangedOffsets(stock, after)
        assertTrue(kfzwop.first in changed, "the typed KFZWOP cell must be written")
        assertEquals(emptyList(), changed.filter { it !in kfzwop && it !in kfzwUm }, "bytes outside KFZWOP and KFZW_UM")
    }

    @Test
    fun `an entered target writes KFMIOP and the timing map on its new load axis in one commit`() {
        val stock = openMe7()

        runReplayUiTest {
            setFixtureContent { TorqueTimingScreen(navState = null, initialPill = TorqueTimingPill.KFMIOP) }
            waitForIdle()
            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("3500")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("2800")
            waitForIdle()
            onNodeWithText("Write", substring = true).performClick()
            waitForIdle()
            onNodeWithTag("write-confirm-yes").performClick()
            waitForIdle()
            assertNothingLeftToWrite()
        }

        val changed = SweepOracles.nonChecksumChangedOffsets(stock, readBinBytes())
        assertTrue(changed.any { it in kfmiopLoadAxis }, "KFMIOP's load axis, which KFZWOP reads, moves")
        assertTrue(changed.any { it in kfmiop }, "KFMIOP is in the write")
        assertTrue(changed.any { it in kfzwop }, "KFZWOP takes the axis in the same write")
        assertAllowed(stock, readBinBytes(), "KFMIOP")
    }

    @Test
    fun `stored target differing from file leaves nothing to write on open`() {
        openMe7()
        fixture!!.settings.saveKfmiopSettings(KfmiopSettings(maxMapPressure = 4000.0, maxBoostPressure = 3000.0))

        runReplayUiTest {
            setFixtureContent { TorqueTimingScreen(navState = null, initialPill = TorqueTimingPill.KFMIOP) }
            waitForIdle()
            onNodeWithText("Write", substring = true).assertDoesNotExist()
        }
    }

    @Test
    fun `Keep ticked after a target, the typed KFZWOP cell is written and KFMIOP stays as it is`() {
        val stock = openMe7()

        runReplayUiTest {
            setFixtureContent { TorqueTimingScreen(navState = null, initialPill = TorqueTimingPill.KFMIOP) }
            waitForIdle()

            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("3500")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("2800")
            waitForIdle()

            // Switch to Keep -> KFMIOP is excluded and timing maps return to file axis
            onNodeWithTag("kfmiop-keep").performClick()
            waitForIdle()
            // Keep leaves the KFMIRL write it always had, and no other map.
            assertEquals("Write KFMIRL to Rev. 1", pageWriteLabel())

            // Type a KFZWOP cell and write
            onNodeWithTag("torque-timing-pill-kfzwop").performClick()
            waitForIdle()
            val cell = onNodeWithTag("kfzwop-calculated-cell-0-0")
            cell.performScrollTo()
            cell.performClick()
            cell.performClick()
            val editor = onNode(hasSetTextAction() and isFocused())
            editor.performTextReplacement("24")
            editor.performKeyInput { pressKey(Key.Enter) }
            waitForIdle()

            onNodeWithText("Write", substring = true).performClick()
            waitForIdle()
            onNodeWithTag("write-confirm-yes").performClick()
            waitForIdle()
            assertNothingLeftToWrite()
        }

        val afterKeep = readBinBytes()
        // The typed 24°, in the counts the definition stores it as.
        val zwop = map("KFZWOP").z
        val typed = Math.round((24.0 - zwop.value(0.0)) / (zwop.value(1.0) - zwop.value(0.0)))
        assertEquals(typed, zwop.raw(afterKeep, 0, 0).toLong(), "the typed KFZWOP cell is in the file")
        for (range in rawIopRanges()) {
            assertContentEquals(
                stock.copyOfRange(range.first, range.last + 1),
                afterKeep.copyOfRange(range.first, range.last + 1),
                "With Keep ticked, KFMIOP must remain byte-identical"
            )
        }
        assertAllowed(stock, afterKeep, "KFZWOP", "KFMIRL")
    }

    @Test
    fun `hand-editing shared load axis on KFZWOP resamples KFMIOP and updates KFMI_UM in one commit`() {
        val stock = openMe7()

        runReplayUiTest {
            setFixtureContent { TorqueTimingScreen(navState = null, initialPill = TorqueTimingPill.KFZWOP) }
            waitForIdle()

            // The last breakpoint, pulled in from 191.25 %: KFMIOP holds less torque there, and KFMI_UM, which still
            // reads 191.25 %, no longer fits it.
            val last = onNodeWithTag("kfzwop-output-x_cell_0_10")
            last.performScrollTo()
            last.performClick()
            last.performClick()
            val editor = onNode(hasSetTextAction() and isFocused())
            editor.performTextReplacement("170")
            editor.performKeyInput { pressKey(Key.Enter) }
            waitForIdle()

            onNodeWithText("Write", substring = true).performClick()
            waitForIdle()
            val listed = nodeText("shared-axis-affected-list")
            assertTrue(listed.contains("KFMIOP"), "Expected KFMIOP in shared-axis list: $listed")
            onNodeWithTag("write-confirm-yes").performClick()
            waitForIdle()
            assertNothingLeftToWrite()
        }

        val after = readBinBytes()
        val nonCs = SweepOracles.nonChecksumChangedOffsets(stock, after)
        assertTrue(nonCs.any { it in kfmiopLoadAxis }, "Shared load axis must change")
        assertTrue(nonCs.any { it in kfmiop }, "KFMIOP z must be resampled")
        assertTrue(nonCs.any { it in kfmiUm }, "KFMI_UM must follow resampled KFMIOP")
        assertAllowed(stock, after)
    }

    /** The order the two old pages refused with "Write KFMIOP first", though nobody had changed KFMIOP. */
    @Test
    fun `with a stored target, KFMIOP looked at and a KFZWOP breakpoint moved, one write resamples KFMIOP only as a sharer`() {
        val stock = openMe7()
        fixture!!.settings.saveKfmiopSettings(KfmiopSettings(maxMapPressure = 4000.0, maxBoostPressure = 3000.0))

        runReplayUiTest {
            setFixtureContent { TorqueTimingScreen(navState = null, initialPill = TorqueTimingPill.KFMIOP) }
            waitForIdle()
            onNodeWithTag("torque-timing-pill-kfzwop").performClick()
            waitForIdle()

            val last = onNodeWithTag("kfzwop-output-x_cell_0_10")
            last.performScrollTo()
            last.performClick()
            last.performClick()
            val editor = onNode(hasSetTextAction() and isFocused())
            editor.performTextReplacement("170")
            editor.performKeyInput { pressKey(Key.Enter) }
            waitForIdle()

            onNodeWithText("Write", substring = true).performClick()
            waitForIdle()
            assertTrue("KFMIOP" in nodeText("shared-axis-affected-list"), "KFMIOP is listed as a resampled sharer")
            onNodeWithTag("write-confirm-yes").performClick()
            waitForIdle()
            assertNothingLeftToWrite()
        }

        // KFMIOP holds the torque the file had at each new breakpoint, not the stored target's.
        val after = readBinBytes()
        val iop = map("KFMIOP")
        val loads = iop.otherAxis(after).values(after).flatten()
        val speeds = iop.speedAxis(after).values(after).flatten()
        assertEquals(170.0, loads.last(), 0.05, "the moved breakpoint is in the file")
        for (rpm in speeds) for ((c, load) in loads.withIndex()) {
            // SharedAxisBatch resamples at the requested breakpoint (170.0) before BinWriter rounds z to nearest 16-bit count (0.001526).
            val requestedLoad = if (c == loads.lastIndex) 170.0 else load
            assertEquals(iop.at(stock, requestedLoad, rpm), iop.at(after, load, rpm), 0.0008, "KFMIOP at $load % and $rpm rpm")
        }
        val irl = map("KFMIRL").z.bytes!!
        assertContentEquals(
            stock.copyOfRange(irl.first, irl.last + 1), after.copyOfRange(irl.first, irl.last + 1),
            "KFMIRL does not follow a resampled KFMIOP"
        )
        assertAllowed(stock, after)
    }

    /** A reload that takes a pill away for a moment (another BIN, another definition) must not undo the tuner's choice. */
    @Test
    fun `a change of the offered pills leaves the pill the tuner picked`() {
        openMe7()

        runReplayUiTest {
            setFixtureContent { TorqueTimingScreen(navState = null, initialPill = TorqueTimingPill.KFMIOP) }
            waitForIdle()
            onNodeWithTag("torque-timing-pill-kfmirl").performClick()
            waitForIdle()
            onNodeWithTag("torque-timing-pill-kfzwop2").assertExists()

            fixture!!.clearMap(CalibrationMapSlot.KFZWOP)
            waitForIdle()
            onNodeWithTag("torque-timing-pill-kfzwop2").assertDoesNotExist()

            onNodeWithTag("kfmirl-calculated-cell-3-4").assertExists()
        }
    }
}
