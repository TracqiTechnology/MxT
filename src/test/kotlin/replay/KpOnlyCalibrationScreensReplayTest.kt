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
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runSkikoComposeUiTest
import data.diagnostics.DiagnosticCollector
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.kp.KpHintParser
import data.parser.kp.LegacyKpFixtures
import data.parser.xdf.XdfParser
import data.preferences.MapPreference
import data.preferences.bin.BinFilePreferences
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.kfmirl.KfmirlPreferences
import data.preferences.kfvpdksd.KfvpdksdPreferences
import data.preferences.kfzw.KfzwPreferences
import data.preferences.kfzwop.KfzwopPreferences
import data.preferences.kp.KpFilePreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.xdf.XdfFilePreferences
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.axisTexts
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
import java.nio.file.Files
import replay.RevisionLogsInteractions.importOnTool
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The calibration screens with a BIN and a WinOLS KP and no XDF: their own map pickers must offer the KP's maps,
 * and a write from the KFZW screen must list and carry the maps that share its axes, as the writer demands.
 * Except in the two crash cases, the Configuration screen is never shown: its default profile would pick the
 * maps for the user.
 *
 * Expected values come from the BIN bytes (`xxd` of 8D0907551M-0002.bin, scales and addresses as Bosch's DAMOS
 * C22mb31g gives them, derived in [ConfigurationW6], [Me7SessionW5] and [ThrottleW10]) and from WinOLS's CSV export
 * of the KP (`example/me7/kp/8D0907551M-20190711.csv`). Since #138 the KP's "(AR …)" records read their stored axes
 * from the counted v2 stream, so KP-only KFZW axis writes (resampling signed KFZWMS), KFZWOP axis writes (resampling
 * KFMIOP and KFZWOP2) and KFVPDKSD log-driven writes (resampling KFVPDKSE) now go through and persist on reopen.
 */
@Tag("replay")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class KpOnlyCalibrationScreensReplayTest : ReplayTestBase() {

    private companion object {
        val WINDOW = Size(1800f, 2000f)
        const val KP = "example/me7/kp/8D0907551M-20190711.kp"
        const val BIN = "example/me7/bin/8D0907551M-0002.bin"
        const val XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
        const val NOTHING_SELECTED = "No Definition Selected"

        /** CSV rows "KFZW": z 0x11c72, x 0x100ff, y 0x100c2. "KFZW 16" has the same z and load axis 0x10032. */
        const val KFZW_Z = 0x11C72
        const val KFZW_X = 0x100FF

        /** z[0][8]: 0x11C7A = f2 -> (242 - 256) x 0.75 = -10.5; the edit stores f3 = -9.75. */
        const val CELL = 0x11C7A

        /** KFZW rpm[15]: 0x100C2 + 15 = a3 = 163 x 40 = 6520; 7000 / 40 = 175 = af. */
        const val RPM_LAST = 0x100D1

        /**
         * Every other row of the KP's CSV export whose "X Address" or "Y Address" is 0x100c2:
         * "KFZWMS (AR 12147)" (listed without the address note), "KFZW 16", "KFZW2", "KFZW2 16".
         */
        val KFZW_RPM_SHARERS = listOf("KFZW 16", "KFZW2", "KFZW2 16", "KFZWMS")

        /** The other maps on KFZW's load axis 0x100ff: CSV rows "KFZW2" and "KFZWMS (AR 12147)". */
        val KFZW_LOAD_SHARERS = listOf("KFZW2", "KFZWMS")

        /**
         * With the 2019 XDF loaded the screen also lists KFDZK and KFSWKFZK (#184: the XDF defines them at the DAMOS
         * addresses on KFZW's 8-bit load and rpm axes, 0x100ff / 0x100c2).
         */
        val KFZW_RPM_SHARERS_WITH_XDF = (KFZW_RPM_SHARERS + listOf("KFDZK", "KFSWKFZK")).sorted()
        val KFZW_LOAD_SHARERS_WITH_XDF = (KFZW_LOAD_SHARERS + listOf("KFDZK", "KFSWKFZK")).sorted()

        /** KFZWMS: 16 x 12 signed bytes x 0.75 (DAMOS C22mb31g; this KP's CSV minimum -95.25 is byte 0x81). */
        val KFZWMS_BYTES = 0x11BB0 until 0x11C70

        /** KFZWMS z[7][2] = 0x81 and z[7][3] = 0x01, on load breakpoints 27 and 39. */
        const val KFZWMS_CELL = 0x11C06

        /** The dialog's sentence when Confirm rewrites the listed maps; else it says "Confirming does not resample the listed maps:". */
        const val RESAMPLES_LISTED = "Confirming includes the listed maps in the same write, resampled onto the new breakpoints:"

        /** The 16-bit KFZW load axis: count word 0x10030, 12 x u16 LoHi from 0x10032. */
        const val KFZW_X_16BIT = 0x10032
        const val BIN_16BIT = "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"

        const val REFUSAL = "MxT reads that KP map only by guessing its layout (the KP stores no counted record for it), so its axes can't be trusted"

        /** KFZW rpm[12]: 0x100C2 + 12 = 0x100CE = 7d = 125 x 40 = 5000; 4760 / 40 = 119 = 77. */
        const val RPM_12 = 0x100CE

        /** KFZWMS z[12][3]: the signed cell of row 12 (see [ROW_12_AFTER]). */
        const val KFZWMS_ROW_12_CELL = 0x11C43

        /**
         * KFZW's third load breakpoint moved from 27 (0x100ff + 2 = 24 = 36 x 0.75) to 33 (44 = 2c), half way to the
         * fourth, 39 (34 = 52). Every other breakpoint stays, so on each map on this axis only column 2 changes, to
         * the mean of the stock counts of columns 2 and 3, taken from `xxd` as signed bytes. A mean between two
         * counts is stored truncated toward zero, as the writer stores any value between two steps.
         *
         * KFZWMS (0x11bb0): column 2 is 81 = -127 in every row; column 3 is f8 f5 f5 f7 f7 f7 f7 01 08 08 07 ff 04 07
         * 0e 16, so row 7 is (-127 + 1) / 2 = -63 = c1. Reading the bytes as unsigned would give (129 + 1) / 2 = 65 = 41.
         * KFZW (0x11c72): columns 2 | 3 are 1a 1f 24 26 26 26 26 2d 31 31 2e 2d 33 34 34 35 | 14 18 1d 20 22 22 24
         * 28 2c 2e 2a 2b 2e 2e 31 31. KFZW2 (0x11d32): 28 2a 2d 31 32 33 34 34 35 36 36 36 37 37 37 37 | 1d 23 25 27
         * 28 28 29 2a 2c 31 31 2f 2f 31 32 33.
         */
        const val LOAD_2 = KFZW_X + 2
        val COLUMN_2_AFTER = mapOf(
            0x11BB0 to "bd bb bb bc bc bc bc c1 c5 c5 c4 c0 c3 c4 c8 cc",
            KFZW_Z to "17 1b 20 23 24 24 25 2a 2e 2f 2c 2c 30 31 32 33",
            0x11D32 to "22 26 29 2c 2d 2d 2e 2f 30 33 33 32 33 34 34 35"
        )

        /**
         * KFZW's rpm breakpoint 12 moved from 5000 (7d) to 4760 (77), half way back to breakpoint 11, 4520 (71 = 113).
         * Every other breakpoint stays, so on each map on this axis only row 12 changes, to the mean of the stock
         * counts of rows 11 and 12, taken from `xxd` as signed bytes and truncated toward zero. Rows 11 | 12 at z + 132
         * and z + 144:
         *
         * KFZWMS (0x11bb0): 81 81 81 ff ff ff 00 00 ff 01 fe f4 | 81 81 81 04 03 05 04 05 03 02 fd f4. Column 3 is
         * (-1 + 4) / 2 = 1; read as unsigned it would be (255 + 4) / 2 = 129 = 81. Columns 4, 5, 8 and 10 differ the
         * same way.
         * KFZW (0x11c72): 37 34 2d 2b 29 22 1d 15 10 0e 02 f9 | 37 37 33 2e 2a 20 1b 14 0f 0e 01 f8.
         * KFZW2 (0x11d32): 3f 3d 36 2f 2a 22 1b 14 11 0d 07 fd | 3f 3e 37 2f 2b 24 1c 16 11 0d 05 fc.
         */
        val ROW_12_AFTER = mapOf(
            0x11BB0 to "81 81 81 01 01 02 02 02 01 01 fe f4",
            KFZW_Z to "37 35 30 2c 29 21 1c 14 0f 0e 01 f9",
            0x11D32 to "3f 3d 36 2f 2a 23 1b 15 11 0d 06 fd"
        )

        /**
         * KFZWOP / KFZWOP2 / KFMIOP shared RPM axis at 0x12b04 (16 x u16 LE, 0.25 * X):
         * stock y[11] = 18080 -> 4520 rpm, y[12] at 0x12B1C = 20000 (`20 4e`) -> 5000 rpm.
         * Moving y[12] to 4760 rpm (exact midpoint, raw 19040 = 0x4A60 = `60 4a`) leaves every other breakpoint
         * untouched, so on KFZWOP (0x1140e, 11 x u8 * 0.75), KFZWOP2 (0x114be, 11 x u8 * 0.75), and KFMIOP (0x16186,
         * 11 x u16 LE * 0.001526) only row 12 changes, to floor((row11 + row12) / 2):
         *  - KFZWOP  row 11 | 12: 60 56 49 43 40 37 35 34 33 32 30 | 61 56 49 43 41 38 36 35 34 32 30
         *  - KFZWOP2 row 11 | 12: 63 61 55 46 42 41 38 37 35 34 33 | 63 62 55 48 42 41 38 37 35 34 33
         *  - KFMIOP  row 11 | 12: 3966 6685 10420 17652 22151 26286 34821 43409 48732 53669 58631 |
         *                         4106 6619 10486 17484 22151 26557 35292 43428 48845 53514 58859
         */
        const val KFZWOP_RPM_12 = 0x12B04 + 12 * 2
        val KFZWOP_ROW_12_U8 = mapOf(
            0x1140E to intArrayOf(60, 56, 49, 43, 40, 37, 35, 34, 33, 32, 30),
            0x114BE to intArrayOf(63, 61, 55, 47, 42, 41, 38, 37, 35, 34, 33)
        )
        val KFMIOP_ROW_12_U16 = intArrayOf(4036, 6652, 10453, 17568, 22151, 26421, 35056, 43418, 48788, 53591, 58745)
    }

    // ── KFZW: select and write ────────────────────────────────────────────

    @Test
    fun `KP only - KFZW is selected on its own screen, a cell is written, re-read and still there after reopening`() =
        kpOnly { s ->
            val stock = s.bytes()
            assertEquals(0xF2, stock.u8(CELL), "the BIN is not the one the expected values are derived from")
            val want = stock.copyOf().also { it[CELL] = 0xF3.toByte() }
            app {
                openKfzwAndSelect()
                assertKfzwShown("-10.5")

                editCell("kfzw-input-cell-0-8", "-9.75")
                onNodeWithTag("kfzw-write-button").assertIsEnabled().performClick()
                waitForIdle()
                assertTrue(!exists("shared-axis-warning"), "no axis changes, so no map is written along")
                onNodeWithTag("write-confirm-yes").performClick()
                waitForIdle()

                assertEquals("Written successfully", tagText("kfzw-write-status"), "write status")
                assertImage(want, s.bytes())
                s.awaitShownMatchesDisk(listOf(selected(KfzwPreferences)))
                waitForIdle()
                openTab("KFZW (Comparison)")
                assertEquals("-9.75", tagText("kfzw-original-cell-0-8"), "the re-read KFZW")
            }
            reopened(s) { fresh ->
                assertEquals("KFZW", selected(KfzwPreferences).tableName, "the selection after reopening")
                app {
                    openRail("Calibration")
                    openTab("KFZW")
                    assertKfzwShown("-9.75")
                }
                assertImage(want, fresh.bytes())
            }
        }

    // ── KFZW: screen and writer agree on shared axes ──────────────────────

    /**
     * Only the confirmation is checked: it is dismissed, and nothing is written. "KFZW 16" is stored over KFZW's
     * own values with another load axis, and the write of a new rpm breakpoint on this KP is not covered here.
     */
    @Test
    fun `KP only - a new KFZW rpm breakpoint lists every other map on that axis`() = kpOnly { s ->
        val stock = s.bytes()
        assertEquals(0xA3, stock.u8(RPM_LAST), "the BIN is not the one the expected values are derived from")
        app {
            openKfzwAndSelect()
            editCell("kfzw-output-y_cell_0_15", "7000")
            onNodeWithTag("kfzw-write-button").assertIsEnabled().performClick()
            waitForIdle()
            assertEquals(
                KFZW_RPM_SHARERS, if (exists("shared-axis-affected-list")) listedMaps().sorted() else emptyList(),
                "maps listed in the confirmation"
            )
            onNode(hasText("No") and hasClickAction()).performClick()
            waitForIdle()
        }
        assertImage(stock, s.bytes())
    }

    // ── KFZW: a new load breakpoint ───────────────────────────────────────

    /**
     * Changed by #138: before #138 MxT read the KP's "KFZWMS (AR 12147)" via the legacy heuristic scan (unsigned
     * bytes, `kpAddressNote = true`) and this test asserted the refusal naming `'KFZWMS'` (that refusal stays pinned
     * on a legacy-scanned record in [KpOnlyWriteGuardsReplayTest]). Counted v2 parsing now reads KFZWMS as signed
     * bytes on `0x100ff / 0x100c2` (`kpAddressNote = false`), so the KP-only load write goes through and resamples
     * KFZWMS as signed (`0xC1` at `0x11C06`, not `0x41`).
     */
    @Test
    fun `KP only - a new KFZW load breakpoint is written and KFZWMS is resampled as signed`() =
        kpOnly { s ->
            val stock = s.bytes()
            assertLoadBreakpointPremise(stock)
            val want = stock.copyOf().also { image ->
                image[LOAD_2] = 0x2C
                for ((z, column) in COLUMN_2_AFTER) {
                    column.split(" ").forEachIndexed { row, byte -> image[z + row * 12 + 2] = byte.toInt(16).toByte() }
                }
            }
            app {
                openKfzwAndSelect()
                assertKfzwShown("-10.5")
                writeNewLoadBreakpoint(RESAMPLES_LISTED, KFZW_LOAD_SHARERS)

                assertEquals("Written successfully", tagText("kfzw-write-status"), "write status")
                assertEquals(0xC1, s.bytes().u8(KFZWMS_CELL), "KFZWMS z[7][2], resampled from signed bytes")
                assertImage(want, s.bytes())
                s.awaitShownMatchesDisk(listOf(selected(KfzwPreferences)))
                waitForIdle()
                openTab("KFZW (Comparison)")
                assertEquals("33", tagText("kfzw-original-x-2"), "the re-read third load breakpoint")
                assertEquals(33.0, parsed("KFZW 16").xAxis[2], 1e-9, "the re-read third load breakpoint of KFZW 16")
            }
            reopened(s) { fresh ->
                app {
                    openRail("Calibration")
                    openTab("KFZW")
                    openTab("KFZW (Input)")
                    assertEquals("33", tagText("kfzw-input-x-2"), "the third load breakpoint after reopening")
                }
                assertEquals(33.0, parsed("KFZW 16").xAxis[2], 1e-9, "KFZW 16's third load breakpoint after reopening")
                assertImage(want, fresh.bytes())
            }
        }

    /**
     * With the XDF loaded as well, every map the screen lists on 0x100ff comes from the XDF, which has KFZWMS signed
     * (`mmedtypeflags` 0x01), so the KP rule does not apply. The KP's "KFZW 16" and "KFZW2 16" are read on this
     * BIN over the same z and the same 0x100ff load axis as KFZW and KFZW2, so the writer counts them as written
     * with them. Changed by "Count a definition that stores the written bytes identically as written": the writer
     * used to refuse here ("the batch is missing: 'KFZW 16', 'KFZW2 16'") and nothing was written. The write now
     * goes through and resamples the XDF's signed KFZWMS, as in `XDF only - a new KFZW load breakpoint is written
     * and KFZWMS is resampled as signed`.
     */
    @Test
    fun `XDF with the KP - a new KFZW load breakpoint is written over KFZW 16 and KFZWMS is resampled as signed`() =
        xdfSession(withKp = true) { s, xdf ->
            val stock = s.bytes()
            assertLoadBreakpointPremise(stock)
            val want = stock.copyOf().also { image ->
                image[LOAD_2] = 0x2C
                for ((z, column) in COLUMN_2_AFTER) {
                    column.split(" ").forEachIndexed { row, byte -> image[z + row * 12 + 2] = byte.toInt(16).toByte() }
                }
            }
            app {
                openRail("Calibration")
                openTab("KFZW")
                assertKfzwShown("-10.5")
                writeNewLoadBreakpoint(RESAMPLES_LISTED, KFZW_LOAD_SHARERS_WITH_XDF)

                assertEquals("Written successfully", tagText("kfzw-write-status"), "write status")
                assertEquals(0xC1, s.bytes().u8(KFZWMS_CELL), "KFZWMS z[7][2], resampled from signed bytes")
                assertImage(want, s.bytes())
                s.awaitShownMatchesDisk(listOf(selected(KfzwPreferences)))
                waitForIdle()
                openTab("KFZW (Comparison)")
                assertEquals("33", tagText("kfzw-original-x-2"), "the re-read third load breakpoint")
                assertEquals(33.0, parsed("KFZW 16").xAxis[2], 1e-9, "the re-read third load breakpoint of KFZW 16")
            }
            reopenedWithTheXdf(s, xdf, withKp = true) { fresh ->
                app {
                    openRail("Calibration")
                    openTab("KFZW")
                    openTab("KFZW (Input)")
                    assertEquals("33", tagText("kfzw-input-x-2"), "the third load breakpoint after reopening")
                }
                assertEquals(33.0, parsed("KFZW 16").xAxis[2], 1e-9, "KFZW 16's third load breakpoint after reopening")
                assertImage(want, fresh.bytes())
            }
        }

    // ── KFZW: a new rpm breakpoint, the same data under another title ─────

    /**
     * The KP's "KFZW 16" is stored over KFZW's z and rpm axis (CSV: z 0x11c72, y 0x100c2) with its own load axis.
     * With the XDF loaded as well the KP rule does not apply (the XDF's KFZWMS is signed), and the writer used to
     * refuse the rpm write with "the batch is missing: 'KFZW 16'". It now counts "KFZW 16" as written with KFZW and
     * "KFZW2 16" with KFZW2. The confirmation lists the four maps that share the axis.
     */
    @Test
    fun `XDF with the KP - a new KFZW rpm breakpoint is written over KFZW 16 and KFZWMS is resampled as signed`() =
        xdfSession(withKp = true) { s, xdf -> assertRpmBreakpointWritten(s, xdf) }

    /**
     * The BIN whose KFZW load axis is the 16-bit one at 0x10032: the profile selects the XDF's 16-bit KFZW, and the
     * KP's "KFZW 16" and "KFZW2 16" are counted as written with KFZW and KFZW2. The XDF reads that load axis at
     * 0.023438 per count and the KP's "KFZW2 16" at 0.0234375, so the two read the same stock count as 9.750208 and
     * 9.75. Changed for #216 (and #217, the dialog's claim now holds): the write was refused at 0x11d33 ('KFZW2' and
     * 'KFZW2 16' encode conflicting bytes), because SharedAxisBatch took "KFZW2 16"'s load axis for moved on the
     * strength of that value difference and resampled it along load too. The rpm write leaves the load axis's bytes
     * alone, so only rpm breakpoint 12 and row 12 of the maps on it change, as with the 8-bit axis.
     */
    @Test
    fun `XDF with the KP on the 16-bit KFZW BIN - a new KFZW rpm breakpoint is written over KFZW2 16 and the load axis is left alone`() =
        xdfSession(withKp = true, bin = BIN_16BIT, loadAt = KFZW_X_16BIT) { s, xdf ->
            val stock = s.bytes()
            assertEquals(0x7D, stock.u8(RPM_12), "the BIN is not the one the expected values are derived from")
            val want = stock.copyOf().also { image ->
                image[RPM_12] = 0x77
                for ((z, row) in ROW_12_AFTER) {
                    row.split(" ").forEachIndexed { column, byte -> image[z + 12 * 12 + column] = byte.toInt(16).toByte() }
                }
            }
            app {
                openRail("Calibration")
                openTab("KFZW")
                assertKfzwShown("-10.5", lastLoad = "191.23") // 1fdf = 8159 x 0.023438
                writeNewRpmBreakpoint(RESAMPLES_LISTED, KFZW_RPM_SHARERS_WITH_XDF)

                assertEquals("Written successfully", tagText("kfzw-write-status"), "write status")
                assertImage(want, s.bytes())
                s.awaitShownMatchesDisk(listOf(selected(KfzwPreferences)))
                waitForIdle()
                openTab("KFZW (Comparison)")
                assertEquals("4760", tagText("kfzw-original-y-12"), "the re-read rpm breakpoint 12")
                assertRow12Written16Bit()
            }
            reopenedWithTheXdf(s, xdf, withKp = true) { fresh ->
                app {
                    openRail("Calibration")
                    openTab("KFZW")
                    openTab("KFZW (Input)")
                    assertEquals("4760", tagText("kfzw-input-y-12"), "rpm breakpoint 12 after reopening")
                }
                assertRow12Written16Bit()
                assertImage(want, fresh.bytes())
            }
        }

    /**
     * What the app parsed from the written 16-bit BIN, for the XDF's KFZW and the KP's "KFZW 16" and "KFZW2 16": rpm
     * 4760 and row 12 as the 8-bit axis's [assertRow12] has it (same z bytes), and the first load breakpoint still the
     * stock count 416 (01a0 at 0x10032) on each map's own scale.
     */
    private fun assertRow12Written16Bit() {
        val maps = listOf(
            Triple("KFZW", parsed("KFZW", KFZW_X_16BIT), 0.023438),
            Triple("KFZW 16", parsed("KFZW 16"), 0.023438),
            Triple("KFZW2 16", parsed("KFZW2 16"), 0.0234375)
        )
        for ((name, map, scale) in maps) {
            assertEquals(4760.0, map.yAxis[12], 1e-9, "$name rpm breakpoint 12")
            assertEquals(416 * scale, map.xAxis[0], 1e-9, "$name first load breakpoint, 01a0 on 0x10032")
            assertEquals(8159 * scale, map.xAxis[11], 1e-9, "$name last load breakpoint, 1fdf on 0x10048")
        }
        for ((name, map, _) in maps.take(2)) {
            assertEquals(0x37 * 0.75, map.zAxis[12][0], 1e-9, "$name z[12][0]")
            assertEquals(0x2C * 0.75, map.zAxis[12][3], 1e-9, "$name z[12][3]")
            assertEquals(-7 * 0.75, map.zAxis[12][11], 1e-9, "$name z[12][11], f9")
        }
        val kfzw2 = parsed("KFZW2 16")
        assertEquals(0x3F * 0.75, kfzw2.zAxis[12][0], 1e-9, "KFZW2 16 z[12][0]")
        assertEquals(0x2F * 0.75, kfzw2.zAxis[12][3], 1e-9, "KFZW2 16 z[12][3]")
        assertEquals(-3 * 0.75, kfzw2.zAxis[12][11], 1e-9, "KFZW2 16 z[12][11], fd")
    }

    /**
     * Changed by #138: before #138 this test asserted the refusal naming `'KFZWMS'` because the KP's
     * `"KFZWMS (AR 12147)"` came from the legacy heuristic scan. Counted v2 parsing now reads KFZWMS as signed on
     * `0x100ff / 0x100c2`, so the KP-only rpm write goes through over `"KFZW 16"` / `"KFZW2 16"` and resamples
     * KFZWMS as signed (`0x01` at `0x11C43`, not `0x81`).
     */
    @Test
    fun `KP only - a new KFZW rpm breakpoint is written and KFZWMS is resampled as signed`() =
        kpOnly { s ->
            val stock = s.bytes()
            assertEquals(0x7D, stock.u8(RPM_12), "the BIN is not the one the expected values are derived from")
            val want = stock.copyOf().also { image ->
                image[RPM_12] = 0x77
                for ((z, row) in ROW_12_AFTER) {
                    row.split(" ").forEachIndexed { column, byte -> image[z + 12 * 12 + column] = byte.toInt(16).toByte() }
                }
            }
            app {
                openKfzwAndSelect()
                assertKfzwShown("-10.5")
                writeNewRpmBreakpoint(RESAMPLES_LISTED, KFZW_RPM_SHARERS)

                assertEquals("Written successfully", tagText("kfzw-write-status"), "write status")
                assertEquals(0x01, s.bytes().u8(KFZWMS_ROW_12_CELL), "KFZWMS z[12][3], resampled from signed bytes")
                assertImage(want, s.bytes())
                s.awaitShownMatchesDisk(listOf(selected(KfzwPreferences)))
                waitForIdle()
                openTab("KFZW (Comparison)")
                assertEquals("4760", tagText("kfzw-original-y-12"), "the re-read rpm breakpoint 12")
                assertRow12()
            }
            reopened(s) { fresh ->
                app {
                    openRail("Calibration")
                    openTab("KFZW")
                    openTab("KFZW (Input)")
                    assertEquals("4760", tagText("kfzw-input-y-12"), "rpm breakpoint 12 after reopening")
                }
                assertRow12()
                assertImage(want, fresh.bytes())
            }
        }

    private fun assertRpmBreakpointWritten(s: ReplaySession, xdf: File) {
        val stock = s.bytes()
        assertEquals(0x7D, stock.u8(RPM_12), "the BIN is not the one the expected values are derived from")
        val want = stock.copyOf().also { image ->
            image[RPM_12] = 0x77
            for ((z, row) in ROW_12_AFTER) {
                row.split(" ").forEachIndexed { column, byte -> image[z + 12 * 12 + column] = byte.toInt(16).toByte() }
            }
        }
        assertEquals(0xFF to 0x04, stock.u8(KFZWMS_ROW_12_CELL - 12) to stock.u8(KFZWMS_ROW_12_CELL), "KFZWMS z[11][3], z[12][3]")
        app {
            openRail("Calibration")
            openTab("KFZW")
            assertKfzwShown("-10.5")
            writeNewRpmBreakpoint(RESAMPLES_LISTED, KFZW_RPM_SHARERS_WITH_XDF)

            assertEquals("Written successfully", tagText("kfzw-write-status"), "write status")
            assertEquals(0x01, s.bytes().u8(KFZWMS_ROW_12_CELL), "KFZWMS z[12][3], resampled from signed bytes")
            assertImage(want, s.bytes())
            s.awaitShownMatchesDisk(listOf(selected(KfzwPreferences)))
            waitForIdle()
            openTab("KFZW (Comparison)")
            assertEquals("4760", tagText("kfzw-original-y-12"), "the re-read rpm breakpoint 12")
            assertRow12()
        }
        reopenedWithTheXdf(s, xdf, withKp = true) { fresh ->
            app {
                openRail("Calibration")
                openTab("KFZW")
                openTab("KFZW (Input)")
                assertEquals("4760", tagText("kfzw-input-y-12"), "rpm breakpoint 12 after reopening")
            }
            assertRow12()
            assertImage(want, fresh.bytes())
        }
    }

    /** What the app parsed from the written BIN: rpm 4760 and row 12 of KFZW, KFZW 16 and KFZWMS, at 0.75 per count. */
    private fun assertRow12() {
        val kfzw = parsed("KFZW", KFZW_X)
        val kfzw16 = parsed("KFZW 16")
        for ((name, map) in listOf("KFZW" to kfzw, "KFZW 16" to kfzw16)) {
            assertEquals(4760.0, map.yAxis[12], 1e-9, "$name rpm breakpoint 12")
            assertEquals(0x2C * 0.75, map.zAxis[12][3], 1e-9, "$name z[12][3]")
            assertEquals(0x37 * 0.75, map.zAxis[12][0], 1e-9, "$name z[12][0]")
            assertEquals(-7 * 0.75, map.zAxis[12][11], 1e-9, "$name z[12][11], f9")
        }
        assertEquals(0.75, parsed("KFZWMS").zAxis[12][3], 1e-9, "KFZWMS z[12][3]: 01 signed, not 81")
        // The load axis is not written: 0d x 0.75 on 0x100ff, read by both.
        assertEquals(9.75, kfzw.xAxis[0], 1e-9, "KFZW first load breakpoint")
        assertEquals(9.75, kfzw16.xAxis[0], 1e-9, "KFZW 16 first load breakpoint")
    }

    /** The app's parse of the map [name] (the one whose load axis is at [loadAt], when given) as the map list holds it. */
    private fun parsed(name: String, loadAt: Int? = null) = BinParser.mapList.value
        .first { (def, _) -> def.tableName == name && (loadAt == null || def.xAxis?.address == loadAt) }
        .second

    /** Types 4760 over the 13th rpm breakpoint, writes, and confirms the shared-axis warning. */
    private fun ComposeUiTest.writeNewRpmBreakpoint(warning: String? = null, sharers: List<String> = KFZW_RPM_SHARERS) {
        assertEquals("5000.00", tagText("kfzw-output-y_cell_0_12"), "the stock 13th rpm breakpoint")
        editCell("kfzw-output-y_cell_0_12", "4760")
        onNodeWithTag("kfzw-write-button").assertIsEnabled().performClick()
        waitForIdle()
        assertEquals(
            sharers, if (exists("shared-axis-affected-list")) listedMaps().sorted() else emptyList(),
            "maps listed in the confirmation"
        )
        warning?.let {
            val said = tagText("shared-axis-warning")
            assertTrue(it in said, "the dialog says what Confirm does; it said '$said'")
        }
        onNode(hasTestTag("write-confirm-yes") and hasText("Write anyway")).performClick()
        waitForIdle()
    }

    @Test
    fun `XDF only - a new KFZW load breakpoint is written and KFZWMS is resampled as signed`() =
        xdfSession(withKp = false) { s, xdf ->
            val stock = s.bytes()
            assertLoadBreakpointPremise(stock)
            val want = stock.copyOf().also { image ->
                image[LOAD_2] = 0x2C
                for ((z, column) in COLUMN_2_AFTER) {
                    column.split(" ").forEachIndexed { row, byte -> image[z + row * 12 + 2] = byte.toInt(16).toByte() }
                }
            }
            app {
                openRail("Calibration")
                openTab("KFZW")
                assertKfzwShown("-10.5")
                writeNewLoadBreakpoint(sharers = KFZW_LOAD_SHARERS_WITH_XDF)

                assertEquals("Written successfully", tagText("kfzw-write-status"), "write status")
                assertEquals(0xC1, s.bytes().u8(KFZWMS_CELL), "KFZWMS z[7][2], resampled from signed bytes")
                assertImage(want, s.bytes())
                s.awaitShownMatchesDisk(listOf(selected(KfzwPreferences)))
                waitForIdle()
                openTab("KFZW (Comparison)")
                assertEquals("33", tagText("kfzw-original-x-2"), "the re-read third load breakpoint")
            }
            reopenedWithTheXdf(s, xdf, withKp = false) { fresh ->
                app {
                    openRail("Calibration")
                    openTab("KFZW")
                    openTab("KFZW (Input)")
                    assertEquals("33", tagText("kfzw-input-x-2"), "the third load breakpoint after reopening")
                }
                assertImage(want, fresh.bytes())
            }
        }

    /** After a refused write: what the app holds is the disk, with the stock load axis. */
    private fun ComposeUiTest.assertStockLoadAxisHeld(s: ReplaySession) {
        s.awaitShownMatchesDisk(listOf(selected(KfzwPreferences)))
        waitForIdle()
        openTab("KFZW (Comparison)")
        assertEquals("27", tagText("kfzw-original-x-2"), "the third load breakpoint the app holds")
        assertEquals("-10.5", tagText("kfzw-original-cell-0-8"), "the KFZW the app holds")
    }

    /** The 2019 XDF and the BIN, the MBox profile applied, and with [withKp] a copy of the KP beside them. */
    private fun xdfSession(
        withKp: Boolean, bin: String = BIN, loadAt: Int = KFZW_X, block: (ReplaySession, File) -> Unit
    ) = ConfigurationW6.withOwnPreferences {
        val xdf = PrivateTestData.file(XDF)
        AxisRescalerKfzwSession.open(AxisRescalerKfzwSession.ME7, xdf, PrivateTestData.file(bin)).use { s ->
            assertTrue(s.xdfLoaded, "the app never finished loading ${xdf.name}")
            if (withKp) addKp(s) else awaitNoKp(s)
            val kfzw = AxisRescalerKfzwSession.kfzwDefinition()
            assertEquals(KFZW_Z to loadAt, kfzw.zAxis.address to kfzw.xAxis?.address, "the profile's KFZW is selected")
            block(s, xdf)
        }
    }

    private fun reopenedWithTheXdf(s: ReplaySession, xdf: File, withKp: Boolean, block: (ReplaySession) -> Unit) {
        forgetBin(s)
        XdfFilePreferences.clear()
        KpFilePreferences.clear()
        AxisRescalerKfzwSession.open(AxisRescalerKfzwSession.ME7, xdf, s.binFile, applyProfile = false).use { fresh ->
            assertTrue(fresh.xdfLoaded, "the app never finished reloading ${xdf.name}")
            if (withKp) addKp(fresh) else awaitNoKp(fresh)
            block(fresh)
        }
    }

    /** `xxd -s 0x100ff -l 12` = 0d 18 24 34 43 ...; `xxd -s 0x11c04 -l 4` = 81 81 81 01. */
    private fun assertLoadBreakpointPremise(stock: ByteArray) {
        assertEquals(0x24 to 0x34, stock.u8(LOAD_2) to stock.u8(LOAD_2 + 1), "load breakpoints 27 and 39")
        assertEquals(0x81 to 0x01, stock.u8(KFZWMS_CELL) to stock.u8(KFZWMS_CELL + 1), "KFZWMS z[7][2] and z[7][3]")
    }

    /** Types 33 over the third load breakpoint, writes, and confirms the shared-axis warning. */
    private fun ComposeUiTest.writeNewLoadBreakpoint(warning: String? = null, sharers: List<String> = KFZW_LOAD_SHARERS) {
        assertEquals("27.00", tagText("kfzw-input-x_cell_0_2"), "the stock third load breakpoint")
        editCell("kfzw-input-x_cell_0_2", "33")
        onNodeWithTag("kfzw-write-button").assertIsEnabled().performClick()
        waitForIdle()
        assertEquals(
            sharers, if (exists("shared-axis-affected-list")) listedMaps().sorted() else emptyList(),
            "maps listed in the confirmation"
        )
        warning?.let {
            val said = tagText("shared-axis-warning")
            assertTrue(it in said, "the dialog says what Confirm does; it said '$said'")
        }
        onNode(hasTestTag("write-confirm-yes") and hasText("Write anyway")).performClick()
        waitForIdle()
    }

    /** Loads a private copy of the KP beside the open XDF and waits for a map only the KP adds. */
    private fun addKp(s: ReplaySession) {
        val kp = ReplayFixtures.file(KP)
        KpFilePreferences.setFile(kp.copyTo(File(s.binFile.parentFile, kp.name), overwrite = true))
        ConfigurationW6.awaitKpDefinitions(kp)
        awaitMapList("the app never added the KP's maps") { names -> "KFZW 16" in names }
        s.awaitShownMatchesDisk()
    }

    private fun awaitNoKp(s: ReplaySession) {
        awaitMapList("a KP's maps are still shown") { names -> "KFZW 16" !in names }
        s.awaitShownMatchesDisk()
    }

    /** Waits until the map list holds the KP's maps only, not also an XDF's left over from the session before. */
    private fun awaitKpMapListOnly(s: ReplaySession) {
        val kpNames = KpHintParser.definitions.value.mapTo(HashSet()) { it.name }
        awaitMapList("the maps of an earlier session are still shown") { names -> kpNames.containsAll(names) }
        s.awaitShownMatchesDisk()
    }

    private fun awaitMapList(what: String, predicate: (Set<String>) -> Boolean) {
        val deadline = System.currentTimeMillis() + ReplayHarness.DEFAULT_TIMEOUT_MS
        while (BinParser.mapList.value.mapTo(HashSet()) { it.first.tableName }.let { it.isEmpty() || !predicate(it) }) {
            assertTrue(System.currentTimeMillis() < deadline, what)
            Thread.sleep(50)
        }
    }

    // ── the other screens: select ─────────────────────────────────────────

    @Test
    fun `KP only - KFMIOP is selected on its own screen`() = kpOnly {
        app {
            openRail("Calibration")
            openTab("KFMIOP")
            assertEquals(1, count(NOTHING_SELECTED), "nothing is selected yet")
            pick(0, "Select KFMIOP Map", "KFMIOP")
            // CSV row "KFMIOP (AR 167FE)": z 0x16186.
            assertSelected(KfmiopPreferences, "KFMIOP", 0x16186)
            assertEquals(0, count(NOTHING_SELECTED), "the screen names the map")
        }
    }

    @Test
    fun `KP only - KFMIOP and KFMIRL are selected on the KFMIRL screen`() = kpOnly {
        app {
            openRail("Calibration")
            openTab("KFMIRL")
            assertEquals(2, count(NOTHING_SELECTED), "nothing is selected yet")
            pick(0, "Select KFMIOP Map", "KFMIOP")
            assertSelected(KfmiopPreferences, "KFMIOP", 0x16186)
            assertEquals(1, count(NOTHING_SELECTED), "the screen names KFMIOP")
            pick(1, "Select KFMIRL Map", "KFMIRL")
            // CSV row "KFMIRL (AR 14A1C)": z 0x14bee.
            assertSelected(KfmirlPreferences, "KFMIRL", 0x14BEE)
            assertEquals(0, count(NOTHING_SELECTED), "the screen names KFMIRL")
        }
    }

    @Test
    fun `KP only - KFVPDKSD is selected on its own screen`() = kpOnly {
        app {
            openRail("Calibration")
            openTab("KFVPDKSD/E")
            openTab("KFVPDKSD Table")
            assertTrue(count("Not configured") > 0, "nothing is selected yet")
            pick(0, "Select KFVPDKSD Map", "KFVPDKSD")
            // CSV row "KFVPDKSD (AR 1565C, RS4 15704)": z 0x1546a.
            assertSelected(KfvpdksdPreferences, "KFVPDKSD", 0x1546A)
            // #211: the screen follows the pick without re-entering the tab (it used to read it only on re-entry).
            assertEquals(0, count("Not configured"), "the screen counts the map as configured")
            assertTrue(count("KFVPDKSD") > 0, "the screen names the map")
        }
    }

    @Test
    fun `KP only - KFZWOP is selected on its own screen`() = kpOnly {
        app {
            openRail("Calibration")
            openTab("KFZWOP")
            assertEquals(1, count(NOTHING_SELECTED), "nothing is selected yet")
            pick(0, "Select KFZWOP Map", "KFZWOP")
            // CSV row "KFZWOP (AR 116AE)": z 0x1140e.
            assertSelected(KfzwopPreferences, "KFZWOP", 0x1140E)
            assertEquals(0, count(NOTHING_SELECTED), "the screen names the map")
        }
    }

    // ── profile-selected KFZWOP and KFVPDKSD (#138, Dec 6 list) ───────────

    /**
     * Changed by #138: before #138 the legacy heuristic scan misread KFZWOP's 16-bit axes (`0x162e8 / 0x12b04`) as
     * 8-bit, so this test asserted `"axes are not strictly increasing"` with Write disabled (the unusable-axis guard
     * itself stays covered by [KfzwopUnusableAxisReplayTest]). Counted v2 parsing now reads KFZWOP's stored axes, so
     * editing rpm breakpoint 12 (`5000 -> 4760`) writes `0x12B1C = 0x4A60`, resamples KFMIOP and KFZWOP2, and
     * persists after reopen.
     */
    @Test
    fun `KP only - the KFZWOP screen opens on the profile's map, writes a new rpm breakpoint resampling KFMIOP and KFZWOP2 and reopens`() =
        kpOnly { s ->
            val stock = s.bytes()
            assertEquals(20000, ThrottleW10.u16(stock, KFZWOP_RPM_12), "stock KFZWOP rpm[12] = 5000 / 0.25")
            val want = stock.copyOf().also { image ->
                image.putU16Le(KFZWOP_RPM_12, 19040)
                for ((z, row) in KFZWOP_ROW_12_U8) {
                    row.forEachIndexed { col, byte -> image[z + 12 * 11 + col] = byte.toByte() }
                }
                KFMIOP_ROW_12_U16.forEachIndexed { col, word -> image.putU16Le(0x16186 + 12 * 22 + col * 2, word) }
            }
            app(onConfiguration = true) {
                awaitProfileSelection(KfzwopPreferences, "KFZWOP")
                openRail("Calibration")
                openTab("KFZWOP")
                openTab("KFZWOP (Input)")
                assertEquals("9.75", tagText("kfzwop-input-x-0"), "KFZWOP first load breakpoint")
                assertEquals("440", tagText("kfzwop-input-y-0"), "KFZWOP first rpm breakpoint")
                assertEquals("25.5", tagText("kfzwop-input-cell-0-0"), "KFZWOP z[0][0] = 34 x 0.75")
                assertEquals("5000.00", tagText("kfzwop-output-y_cell_0_12"), "stock KFZWOP rpm[12]")

                editCell("kfzwop-output-y_cell_0_12", "4760")
                onNodeWithTag("kfzwop-write-button").assertIsEnabled().performClick()
                waitForIdle()
                assertEquals(
                    listOf("KFMIOP", "KFZWOP2"),
                    if (exists("shared-axis-affected-list")) listedMaps().sorted() else emptyList(),
                    "maps sharing KFZWOP's 0x12b04 rpm axis"
                )
                assertTrue(RESAMPLES_LISTED in tagText("shared-axis-warning"), "dialog confirms resampling")
                onNode(hasTestTag("write-confirm-yes") and hasText("Write anyway")).performClick()
                waitForIdle()

                assertEquals("Written successfully", tagText("kfzwop-write-status"), "write status")
                assertImage(want, s.bytes())
                s.awaitShownMatchesDisk(listOf(selected(KfzwopPreferences)))
                waitForIdle()
                openTab("KFZWOP (Comparison)")
                assertEquals("4760", tagText("kfzwop-original-y-12"), "re-read KFZWOP rpm[12]")
                assertEquals("45", tagText("kfzwop-original-cell-12-0"), "re-read KFZWOP z[12][0] = 60 x 0.75")
            }
            reopened(s) { fresh ->
                app {
                    openRail("Calibration")
                    openTab("KFZWOP")
                    openTab("KFZWOP (Input)")
                    assertEquals("4760", tagText("kfzwop-input-y-12"), "KFZWOP rpm[12] after reopening")
                    assertEquals("45", tagText("kfzwop-input-cell-12-0"), "KFZWOP z[12][0] after reopening")
                }
                assertImage(want, fresh.bytes())
            }
        }

    /**
     * Changed by #138: before #138 the legacy heuristic scan gave KFVPDKSD unusable axes (`0x100 / 0x2000000`), so
     * this test asserted `"axis has no values"` with Write disabled (that guard is now pinned on a legacy-scanned
     * KFVPDKSD below). Counted v2 parsing reads KFVPDKSD and KFVPDKSE on `0x12b42 / 0x12ac8`, so loading
     * [ThrottleW10.ME7_LOGS] calculates KFVPDKSD, writes the rescaled ratio axis and both maps, and persists on reopen.
     */
    @Test
    fun `KP only - the KFVPDKSD screen loads logs on the profile's map, writes KFVPDKSD resampling KFVPDKSE and reopens`() =
        kpOnly { s ->
            val stock = s.bytes()
            assertEquals(emptyList(), ThrottleW10.premise(stock), "stock 0002 premise for KFVPDKSD/E")
            val want = stock.copyOf().also { image ->
                ThrottleW10.KFVPDK_X_NEW.forEachIndexed { col, word -> image.putU16Le(ThrottleW10.KFVPDK_X + col * 2, word) }
                ThrottleW10.KFVPDKSD_NEW.forEachIndexed { r, row ->
                    row.forEachIndexed { c, word -> image.putU16Le(ThrottleW10.KFVPDKSD_Z + (r * 12 + c) * 2, word) }
                }
                ThrottleW10.KFVPDKSE_NEW.forEachIndexed { r, row ->
                    row.forEachIndexed { c, word -> image.putU16Le(ThrottleW10.KFVPDKSE_Z + (r * 12 + c) * 2, word) }
                }
            }
            val logs = Files.createTempDirectory("mxt-kp-logs").toFile().also { it.deleteOnExit() }
            ThrottleW10.ME7_LOGS.map { ReplayFixtures.file(it).also { f -> assertTrue(f.isFile, "Missing log ${f.path}") } }
                .forEach { it.copyTo(File(logs, it.name)).deleteOnExit() }
            val chooser = FakeFileChooser()
            app(onConfiguration = true, chooser = chooser) {
                awaitProfileSelection(KfvpdksdPreferences, "KFVPDKSD")
                openRail("Calibration")
                openTab("KFVPDKSD/E")
                importOnTool(chooser, logs.listFiles()!!.toList())
                awaitLogsLoaded()
                assertEquals(listOf("Import logs into R0"), chooser.openTitles)
                onNodeWithText(ThrottleW10.NO_PSPVDKUG_NOTE).assertExists()
                onNodeWithText(ThrottleW10.UNSAMPLED_NOTE).assertExists()

                onNode(hasText("Write KFVPDKSD to R1") and hasClickAction()).assertIsEnabled().performClick()
                waitForIdle()
                assertEquals(listOf("KFVPDKSE"), listedMaps(), "KFVPDKSE shares 0x12b42")
                assertEquals(ThrottleW10.SHARED_AXIS_WARNING, tagText("shared-axis-warning"))
                onNode(hasTestTag("write-confirm-yes") and hasText("Write anyway")).performClick()
                waitForIdle()

                assertEquals("Written successfully", tagText("kfvpdksd-write-status"), "write status")
                assertImage(want, s.bytes())
                s.awaitShownMatchesDisk(listOf(selected(KfvpdksdPreferences)))
                waitForIdle()
                openTab("KFVPDKSD Table")
                assertEquals("1.05", tagText("kfvpdksd-current-x-0"), "re-read first ratio breakpoint")
                assertEquals("3.92", tagText("kfvpdksd-current-x-11"), "re-read top ratio breakpoint")
            }
            reopened(s) { fresh ->
                app {
                    openRail("Calibration")
                    openTab("KFVPDKSD/E")
                    openTab("KFVPDKSD Table")
                    assertEquals("1.05", tagText("kfvpdksd-current-x-0"), "first ratio breakpoint after reopening")
                    assertEquals("3.92", tagText("kfvpdksd-current-x-11"), "top ratio breakpoint after reopening")
                    assertEquals(
                        ThrottleW10.suggestedText(9, 11, 0.003053),
                        tagText("kfvpdksd-current-cell-9-11"),
                        "5000 rpm top ratio cell after reopening"
                    )
                }
                assertImage(want, fresh.bytes())
            }
        }

    /**
     * Dec 6 guard fixture: when a KP record for KFVPDKSD still falls back to the legacy heuristic scan
     * ([LegacyKpFixtures.legacyKfvpdksdOnly]), its misread axes (`x = 0x100, y = 0x2000000`) have no usable values;
     * loading logs reports `"axis has no values"`, keeps Write disabled, and leaves the BIN untouched.
     */
    @Test
    fun `KP only - a legacy-scanned KFVPDKSD with misread axes says why it cannot calculate from logs and writes nothing`() =
        kpOnly(kp = LegacyKpFixtures.legacyKfvpdksdOnly(ReplayFixtures.file(KP))) { s ->
            val stock = s.bytes()
            val logs = Files.createTempDirectory("mxt-kp-logs-legacy").toFile().also { it.deleteOnExit() }
            ThrottleW10.ME7_LOGS.map { ReplayFixtures.file(it).also { f -> assertTrue(f.isFile, "Missing log ${f.path}") } }
                .forEach { it.copyTo(File(logs, it.name)).deleteOnExit() }
            val chooser = FakeFileChooser()
            app(onConfiguration = true, chooser = chooser) {
                awaitProfileSelection(KfvpdksdPreferences, "KFVPDKSD")
                openRail("Calibration")
                openTab("KFVPDKSD/E")
                importOnTool(chooser, logs.listFiles()!!.toList())
                awaitLogsLoaded()
                assertEquals(listOf("Import logs into R0"), chooser.openTitles)
                onNodeWithText("axis has no values", substring = true).assertExists()
                onNode(hasText("Write KFVPDKSD to R1") and hasClickAction()).assertIsNotEnabled()
            }
            assertImage(stock, s.bytes())
        }

    private fun ComposeUiTest.awaitLogsLoaded() {
        val deadline = System.currentTimeMillis() + ReplayHarness.DEFAULT_TIMEOUT_MS
        while (count("Loading logs...") > 0) {
            assertTrue(System.currentTimeMillis() < deadline, "the logs never finished loading")
            waitForIdle()
            Thread.sleep(50)
        }
        Thread.sleep(500) // the parsed log reaches the screen after the progress bar is gone
        waitForIdle()
    }

    // ── the bug report ────────────────────────────────────────────────────

    @Test
    fun `KP only - the bug report counts the KP's maps`() = kpOnly {
        val export = assertNotNull(ConfigurationW6.winOlsExport(ReplayFixtures.file(KP)), "the 2019 KP has a CSV export")
        // One map per name of the export that the app offers from this KP (ConfigurationW6.winOlsExport).
        assertEquals(export.required.size, reportedMapCount(), "Map count")
    }

    @Test
    fun `XDF only - the bug report counts the XDF's tables`() = ConfigurationW6.withOwnPreferences {
        EcuPlatformPreference.platform = EcuPlatform.ME7
        val xdf = PrivateTestData.file(XDF)
        val blocks = Regex("""<(XDFTABLE|XDFCONSTANT)[\s>]""").findAll(xdf.readText(Charsets.ISO_8859_1)).count()
        DraftSessions.open(xdf, PrivateTestData.file(BIN)).use { s ->
            assertTrue(s.xdfLoaded, "the app never finished loading ${xdf.name}")
            assertEquals(blocks, reportedMapCount(), "Map count: one per <XDFTABLE> and <XDFCONSTANT> of ${xdf.name}")
        }
    }

    private fun reportedMapCount(): Int {
        val report = DiagnosticCollector.collect()
        val row = Regex("""\| Map count \| (\d+) \|""").find(report)
        return assertNotNull(row, "no Map count row in:\n$report").groupValues[1].toInt()
    }

    // ── opening and driving the app ───────────────────────────────────────

    /** The KP and the BIN through their file preferences, no XDF, and no map selected. */
    private fun kpOnly(kp: File = ReplayFixtures.file(KP), block: (ReplaySession) -> Unit) =
        ConfigurationW6.withOwnPreferences {
            EcuPlatformPreference.platform = EcuPlatform.ME7
            ConfigurationW6.openKp(kp, ReplayFixtures.file(BIN)).use { s ->
                assertTrue(XdfParser.tableDefinitions.value.isEmpty(), "no XDF is open")
                awaitKpMapListOnly(s)
                assertNull(KfzwPreferences.getSelectedMap(), "no map is selected before the user picks one")
                block(s)
            }
        }

    /**
     * The app closed and the written BIN opened again with the KP. The parsers live as long as the test JVM, so
     * they are first given a blank file and no KP: what shows afterwards was read from disk again.
     */
    private fun reopened(s: ReplaySession, block: (ReplaySession) -> Unit) {
        forgetBin(s)
        KpFilePreferences.clear()
        ConfigurationW6.openKp(ReplayFixtures.file(KP), s.binFile).use { fresh ->
            awaitKpMapListOnly(fresh)
            block(fresh)
        }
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

    private fun app(
        onConfiguration: Boolean = false, chooser: FakeFileChooser = FakeFileChooser(), test: ComposeUiTest.() -> Unit
    ) {
        val navState = NavigationState() // after the platform preference, which it reads once
        // The default profile selects every map by itself on Setup, which the user now opens from the car (the app
        // opens on its Revisions). The sessions about picking on the calibration screens come up on Calibration.
        if (!onConfiguration) navState.navigateToCalibration()
        runSkikoComposeUiTest(size = WINDOW, testTimeout = 10.minutes) {
            setContent {
                CompositionLocalProvider(
                    LocalClipboardManager provides InMemoryClipboard(),
                    LocalFileChooser provides chooser
                ) { MxTAppWithCar(navState) }
            }
            waitForIdle()
            if (onConfiguration) openRail("Setup")
            test()
        }
    }

    private fun ComposeUiTest.awaitProfileSelection(preference: MapPreference, name: String) {
        val deadline = System.currentTimeMillis() + ReplayHarness.DEFAULT_TIMEOUT_MS
        while (preference.getSelectedMap() == null) {
            assertTrue(System.currentTimeMillis() < deadline, "the default profile never selected $name")
            waitForIdle()
            Thread.sleep(50)
        }
    }

    private fun ComposeUiTest.openKfzwAndSelect() {
        openRail("Calibration")
        openTab("KFZW")
        assertEquals(2, count(NOTHING_SELECTED), "nothing is selected yet")
        pick(0, "Select KFZW Map", "KFZW")
        // KFMIOP only has to be configured for Write to be enabled; its values are not read here.
        pick(1, "Select KFMIOP Map", "KFMIOP")
        val kfzw = selected(KfzwPreferences)
        assertEquals(KFZW_Z to KFZW_X, kfzw.zAxis.address to kfzw.xAxis?.address, "the 8-bit KFZW is selected")
        assertEquals(0, count(NOTHING_SELECTED), "the screen names both maps")
    }

    /** 0x100FF = 0d ... ff x 0.75 = 9.75 ... 191.25; 0x100C2 = 0b x 40 = 440; 0x11C72 = 22 x 0.75 = 25.5. */
    private fun ComposeUiTest.assertKfzwShown(cell: String, lastLoad: String = "191.25") {
        openTab("KFZW (Input)")
        assertEquals("9.75", tagText("kfzw-input-x-0"), "KFZW first load breakpoint")
        assertEquals(lastLoad, tagText("kfzw-input-x-11"), "KFZW last load breakpoint")
        assertEquals("440", tagText("kfzw-input-y-0"), "KFZW first rpm breakpoint")
        assertEquals("25.5", tagText("kfzw-input-cell-0-0"), "KFZW z[0][0]")
        assertEquals(cell, tagText("kfzw-input-cell-0-8"), "KFZW z[0][8]")
    }

    /** Opens the screen's [button]th "Select Map" picker, clicks the row [table] and sets it. */
    private fun ComposeUiTest.pick(button: Int, title: String, table: String) {
        onAllNodes(hasText("Select Map") and hasClickAction())[button].performClick()
        waitForIdle()
        onNodeWithText(title).assertExists()
        val row = hasTestTag("map-picker-item-$table")
        runCatching { onNodeWithTag("map-picker-list").performScrollToNode(row) }
        waitForIdle()
        val empty = onAllNodes(hasText("definitions", substring = true), useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
        assertTrue(
            onAllNodes(row).fetchSemanticsNodes().isNotEmpty(),
            "'$title' does not offer the KP's map '$table'. The picker says: $empty"
        )
        onNode(row).performClick()
        onNodeWithTag("map-picker-set").performClick()
        waitForIdle()
    }

    private fun selected(preference: MapPreference) =
        assertNotNull(preference.getSelectedMap(), "no map is selected").first

    private fun assertSelected(preference: MapPreference, name: String, zAddress: Int) {
        val def = selected(preference)
        assertEquals(name to zAddress, def.tableName to def.zAxis.address, "the selected map")
    }

    private fun ComposeUiTest.count(text: String): Int =
        onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().size

    private fun ComposeUiTest.exists(tag: String): Boolean =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** The maps the shared-axis confirmation lists, one per bullet. */
    private fun ComposeUiTest.listedMaps(): List<String> {
        fun texts(node: SemanticsNode): List<String> =
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.children.flatMap(::texts)
        val list = onNodeWithTag("shared-axis-affected-list", useUnmergedTree = true).fetchSemanticsNode()
        return texts(list).joinToString("\n").split("•").map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun assertImage(want: ByteArray, got: ByteArray) {
        assertEquals(
            ReplayOracles.changedOffsets(want, got).map { "0x${it.toString(16)}" }, emptyList(),
            "bytes that differ from the expected BIN"
        )
        assertContentEquals(want, got)
    }

    private fun ByteArray.u8(at: Int) = this[at].toInt() and 0xFF

    private fun ByteArray.putU16Le(at: Int, word: Int) {
        this[at] = (word and 0xFF).toByte()
        this[at + 1] = ((word ushr 8) and 0xFF).toByte()
    }
}
