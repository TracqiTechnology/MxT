package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runSkikoComposeUiTest
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.preferences.bin.BinFilePreferences
import data.preferences.kfzw.KfzwPreferences
import data.preferences.kp.KpFilePreferences
import data.preferences.xdf.XdfFilePreferences
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.openRail
import replay.AxisRescalerKfzwSession.openTab
import replay.AxisRescalerKfzwSession.tagText
import replay.ComposeInteractions.editCell
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.components.LocalFileChooser
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * #216: the 16-bit KFZW load axis at 0x10032 is read by the 2019 XDF at 0.023438 per count and by the 2019 KP
 * (CSV rows "KFZW 16" and "KFZW2 16") at 0.023438 and 0.0234375. A load breakpoint written from the KFZW screen
 * must store the counts the screen's own definition (the XDF's KFZW) gives, and every other map on the axis must
 * read those same counts through its own scale: no map may be written to different bytes than another.
 *
 * Expected values come from the BIN (`xxd` of "8D0907551M-0002 (16Bit KFZW).bin") and the KP's CSV export
 * (`example/me7/kp/8D0907551M-20190711.csv`, rows 101 and 104), derived by hand below.
 */
@Tag("replay")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class SharedAxisScaleConflictReplayTest : ReplayTestBase() {

    private companion object {
        val WINDOW = Size(1800f, 2000f)
        const val KP = "example/me7/kp/8D0907551M-20190711.kp"
        const val XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
        const val BIN_16BIT = "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"
        const val RESAMPLES_LISTED = "Confirming includes the listed maps in the same write, resampled onto the new breakpoints:"

        const val KFZW_Z = 0x11C72
        const val KFZW2_Z = 0x11D32

        /**
         * The other maps on the 16-bit load axis 0x10032: the KP's CSV rows "KFZW 16" (z 0x11c72, as KFZW) and
         * "KFZW2 16" (z 0x11d32), and the XDF's 16-bit "KFZW2" (z 0x11d32). KFZWMS reads the 8-bit axis 0x100ff.
         */
        val LOAD_SHARERS = listOf("KFZW 16", "KFZW2", "KFZW2 16")

        /** The 16-bit load axis: 12 x u16 LoHi from 0x10032. Breakpoint 2 is at 0x10036. */
        const val LOAD_AXIS = 0x10032
        const val LOAD_2 = LOAD_AXIS + 4

        /** `xxd -s 0x10036 -l 2`: 80 04 = 0x0480 = 1152 counts; 1152 x 0.023438 = 27.0006, the screen's "27.00". */
        const val STOCK_LOAD_2 = 1152

        /**
         * Typing 33 over breakpoint 2: the XDF's KFZW stores 33 / 0.023438 = 1407.97 counts, truncated to 1407 =
         * 0x057F, bytes 7f 05 (the writer stores any value between two steps truncated toward zero). The KP's scale
         * would give 33 / 0.0234375 = 1408 = 0x0580 (80 05): the two definitions disagree on this one count, and
         * the primary's, the screen's, decides. "KFZW2 16" must then be written as 1407 x 0.0234375 = 32.9765625.
         */
        const val NEW_LOAD_2 = 1407

        /**
         * Breakpoint 2 moves from 1152 counts to 1407, between breakpoints 1152 (27.0006) and 1664 (39.0008 on the
         * XDF's scale; 27.0 and 39.0 on the KP's). Every other breakpoint stays, so on each map on this axis only
         * column 2 changes, to the stock count of column 2 plus t x (column 3 - column 2), truncated toward zero.
         * On the XDF's scale t = (33 - 27.000576) / (39.000832 - 27.000576) = 0.49994; "KFZW2 16" is resampled at
         * its own reading of the stored 1407, 32.9765625, on its own scale: t = 5.9765625 / 12 = 0.49805. Every
         * delta below is negative or zero, so t just under one half and t just over it truncate alike: the three
         * maps keep one set of bytes for the z they share, which is what lets the batch through.
         *
         * Stock columns 2 | 3 (`xxd -s 0x11c72 -l 192` and `-s 0x11d32 -l 192`, signed bytes, a row is 12 cells):
         * KFZW (0x11c72): 1a 1f 24 26 26 26 26 2d 31 31 2e 2d 33 34 34 35 | 14 18 1d 20 22 22 24 28 2c 2e 2a 2b 2e
         * 2e 31 31, so row 0 is 26 - 0.49994 x 6 = 23.0003, truncated 23 = 0x17.
         * KFZW2 (0x11d32): 28 2a 2d 31 32 33 34 34 35 36 36 36 37 37 37 37 | 1d 23 25 27 28 28 29 2a 2c 31 31 2f 2f 31
         * 32 33, so row 0 is 40 - 0.49994 x 11 = 34.5, truncated 34 = 0x22. These are the bytes of the 8-bit
         * axis' `COLUMN_2_AFTER` in KpOnlyCalibrationScreensReplayTest (same z bytes, a half-way breakpoint).
         */
        val COLUMN_2_AFTER = mapOf(
            KFZW_Z to "17 1b 20 23 24 24 25 2a 2e 2f 2c 2c 30 31 32 33",
            KFZW2_Z to "22 26 29 2c 2d 2d 2e 2f 30 33 33 32 33 34 34 35"
        )
    }

    @Test
    fun `XDF with the KP on the 16-bit KFZW BIN - a new KFZW load breakpoint is written, every map keeping the primary's count`() =
        xdfSession { s, xdf ->
            val stock = s.bytes()
            assertEquals(STOCK_LOAD_2, stock.u8(LOAD_2) or (stock.u8(LOAD_2 + 1) shl 8), "the BIN is not the one the expected values are derived from")
            val want = stock.copyOf().also { image ->
                image[LOAD_2] = 0x7F
                image[LOAD_2 + 1] = 0x05
                for ((z, column) in COLUMN_2_AFTER) {
                    column.split(" ").forEachIndexed { row, byte -> image[z + row * 12 + 2] = byte.toInt(16).toByte() }
                }
            }
            app {
                openRail("Calibration")
                openTab("KFZW")
                openTab("KFZW (Input)")
                assertEquals("27.00", tagText("kfzw-input-x_cell_0_2"), "the stock third load breakpoint")
                editCell("kfzw-input-x_cell_0_2", "33")
                onNodeWithTag("kfzw-write-button").assertIsEnabled().performClick()
                waitForIdle()
                assertEquals(LOAD_SHARERS, listedMaps().sorted(), "maps listed in the confirmation")
                val said = tagText("shared-axis-warning")
                assertTrue(RESAMPLES_LISTED in said, "the dialog says what Confirm does; it said '$said'")
                onNode(hasTestTag("write-confirm-yes") and hasText("Write anyway")).performClick()
                waitForIdle()

                assertEquals("Written successfully", tagText("kfzw-write-status"), "write status")
                assertImage(want, s.bytes())
                s.awaitShownMatchesDisk(listOf(selected()))
                waitForIdle()
            }
            assertReadBack()
            reopenedWithTheXdf(s, xdf) { fresh ->
                assertReadBack()
                assertImage(want, fresh.bytes())
            }
        }

    /** What the app parsed from the written BIN: the XDF's KFZW at 1407 x 0.023438, the KP's "KFZW2 16" at 1407 x 0.0234375. */
    private fun assertReadBack() {
        assertEquals(1407 * 0.023438, parsed("KFZW", LOAD_AXIS).xAxis[2], 1e-9, "KFZW's third load breakpoint")
        assertEquals(1407 * 0.0234375, parsed("KFZW2 16").xAxis[2], 1e-9, "KFZW2 16's third load breakpoint")
        assertEquals(1407 * 0.0234375, parsed("KFZW 16").xAxis[2].let { it }, 1e-3, "KFZW 16's third load breakpoint")
        // The rest of the load axis is as it was: 416 and 8159 counts.
        assertEquals(416 * 0.023438, parsed("KFZW", LOAD_AXIS).xAxis[0], 1e-9, "KFZW's first load breakpoint")
        assertEquals(8159 * 0.023438, parsed("KFZW", LOAD_AXIS).xAxis[11], 1e-9, "KFZW's last load breakpoint")
    }

    private fun parsed(name: String, loadAt: Int? = null) = BinParser.mapList.value
        .first { (def, _) -> def.tableName == name && (loadAt == null || def.xAxis?.address == loadAt) }
        .second

    /** The 2019 XDF and the 16-bit KFZW BIN, the MBox profile applied, and a copy of the KP beside them. */
    private fun xdfSession(block: (ReplaySession, File) -> Unit) = ConfigurationW6.withOwnPreferences {
        val xdf = PrivateTestData.file(XDF)
        AxisRescalerKfzwSession.open(AxisRescalerKfzwSession.ME7, xdf, PrivateTestData.file(BIN_16BIT)).use { s ->
            assertTrue(s.xdfLoaded, "the app never finished loading ${xdf.name}")
            addKp(s)
            val kfzw = AxisRescalerKfzwSession.kfzwDefinition()
            assertEquals(KFZW_Z to LOAD_AXIS, kfzw.zAxis.address to kfzw.xAxis?.address, "the profile's KFZW is the 16-bit one")
            block(s, xdf)
        }
    }

    private fun reopenedWithTheXdf(s: ReplaySession, xdf: File, block: (ReplaySession) -> Unit) {
        forgetBin(s)
        XdfFilePreferences.clear()
        KpFilePreferences.clear()
        AxisRescalerKfzwSession.open(AxisRescalerKfzwSession.ME7, xdf, s.binFile, applyProfile = false).use { fresh ->
            assertTrue(fresh.xdfLoaded, "the app never finished reloading ${xdf.name}")
            addKp(fresh)
            block(fresh)
        }
    }

    /** Loads a private copy of the KP beside the open XDF and waits for a map only the KP adds. */
    private fun addKp(s: ReplaySession) {
        val kp = ReplayFixtures.file(KP)
        KpFilePreferences.setFile(kp.copyTo(File(s.binFile.parentFile, kp.name), overwrite = true))
        ConfigurationW6.awaitKpDefinitions(kp)
        val deadline = System.currentTimeMillis() + ReplayHarness.DEFAULT_TIMEOUT_MS
        while ("KFZW 16" !in BinParser.mapList.value.mapTo(HashSet()) { it.first.tableName }) {
            assertTrue(System.currentTimeMillis() < deadline, "the app never added the KP's maps")
            Thread.sleep(50)
        }
        s.awaitShownMatchesDisk()
    }

    /** Gives the app a blank file in place of the session's BIN, then none. */
    private fun forgetBin(s: ReplaySession) {
        val blank = File(s.binFile.parentFile, "blank.bin")
        blank.writeBytes(ByteArray(s.bytes().size))
        val held = s.shown
        BinFilePreferences.setFile(blank)
        val deadline = System.currentTimeMillis() + ReplayHarness.DEFAULT_TIMEOUT_MS
        while (s.shown === held) {
            assertTrue(System.currentTimeMillis() < deadline, "the app never read the blank BIN")
            Thread.sleep(50)
        }
        BinFilePreferences.clear()
    }

    private fun app(test: ComposeUiTest.() -> Unit) {
        val navState = NavigationState() // after the platform preference, which it reads once
        navState.navigateToCalibration()
        runSkikoComposeUiTest(size = WINDOW, testTimeout = 10.minutes) {
            setContent {
                CompositionLocalProvider(
                    LocalClipboardManager provides InMemoryClipboard(),
                    LocalFileChooser provides FakeFileChooser()
                ) { MxTAppWithCar(navState) }
            }
            waitForIdle()
            test()
        }
    }

    private fun ComposeUiTest.listedMaps(): List<String> {
        fun texts(node: SemanticsNode): List<String> =
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.children.flatMap(::texts)
        val list = onNodeWithTag("shared-axis-affected-list", useUnmergedTree = true).fetchSemanticsNode()
        return texts(list).joinToString("\n").split("•").map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun selected() = KfzwPreferences.getSelectedMap()?.first ?: error("no KFZW map is selected")

    private fun assertImage(want: ByteArray, got: ByteArray) {
        assertEquals(
            ReplayOracles.changedOffsets(want, got).map { "0x${it.toString(16)}" }, emptyList(),
            "bytes that differ from the expected BIN"
        )
        assertContentEquals(want, got)
    }

    private fun ByteArray.u8(at: Int) = this[at].toInt() and 0xFF
}
