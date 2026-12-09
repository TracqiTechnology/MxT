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
 * KP-only and XDF-only write guards on the KFZW and KFMIRL screens, with the same real wiring as
 * [KpOnlyCalibrationScreensReplayTest] (its own helpers are private, so the few needed are repeated here):
 *  - #210: Write on KFMIRL, and Apply on KFZW's KFMIOP sync banners, while the KP's "(AR …)" KFMIOP axes are misread (#138);
 *  - #212: the empty map picker's message;
 *  - #193: a load write through one of two KFZW definitions over the same values names the other.
 * Expected values come from the BIN bytes (`xxd`) and the 2019 XDF/KP CSV, as in that class.
 */
@Tag("replay")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class KpOnlyWriteGuardsReplayTest : ReplayTestBase() {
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

        /** KFZWMS: 16 x 12 signed bytes x 0.75 (DAMOS C22mb31g; this KP's CSV minimum -95.25 is byte 0x81). */
        val KFZWMS_BYTES = 0x11BB0 until 0x11C70

        /** KFZWMS z[7][2] = 0x81 and z[7][3] = 0x01, on load breakpoints 27 and 39. */
        const val KFZWMS_CELL = 0x11C06

        /** The dialog's sentence when Confirm rewrites the listed maps; else it says "Confirming does not resample the listed maps:". */
        const val RESAMPLES_LISTED = "Confirming includes the listed maps in the same write, resampled onto the new breakpoints:"

        /** The 16-bit KFZW load axis: count word 0x10030, 12 x u16 LoHi from 0x10032. */
        const val KFZW_X_16BIT = 0x10032
        const val BIN_16BIT = "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"

        const val REFUSAL = "MxT can't yet read this KP map's layout reliably; waits on #138"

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
    }

    /**
     * #210: the KP's "KFMIOP (AR 167FE)" and "KFMIRL (AR 14A1C)" carry the address note: MxT cannot yet read their
     * axes (#138). KFMIRL is calculated from KFMIOP's axes, so Write is refused with that reason; nothing is written.
     */
    @Test
    fun `KP only - Write on the KFMIRL screen is refused while the KP's KFMIOP axes are misread`() = kpOnly { s ->
        val stock = s.bytes()
        app {
            openRail("Calibration")
            openTab("KFMIRL")
            pick(0, "Select KFMIOP Map", "KFMIOP")
            pick(1, "Select KFMIRL Map", "KFMIRL")
            assertTrue(selected(KfmiopPreferences).kpAddressNote, "the KP's KFMIOP row carries '(AR 167FE)'")
            assertTrue(selected(KfmirlPreferences).kpAddressNote, "the KP's KFMIRL row carries '(AR 14A1C)'")
            onNodeWithTag("kfmirl-write-button").assertIsNotEnabled()
            val said = tagText("kfmirl-write-status")
            assertTrue("#138" in said, "Write says why it is refused; it said '$said'")
        }
        assertImage(stock, s.bytes())
    }

    /**
     * #210: on a KP-only load KFZW reaches KFMIOP's axes only through the sync banners, which would apply breakpoints
     * misread from the KP's "KFMIOP (AR 167FE)". They give the reason and no Apply; KFZW's own cell edits still write.
     */
    @Test
    fun `KP only - KFZW offers no sync from the KFMIOP the KP misreads, and still writes its own edit`() = kpOnly { s ->
        val stock = s.bytes()
        app {
            openKfzwAndSelect()
            assertTrue(selected(KfmiopPreferences).kpAddressNote, "the KP's KFMIOP row carries '(AR 167FE)'")
            // The KFMIOP screen publishes its axes as soon as it computes them.
            openTab("KFMIOP")
            waitForIdle()
            openTab("KFZW")
            waitForIdle()
            assertTrue(!exists("kfzw-sync-x-apply"), "no Apply for the load axis recalculated from the KP's KFMIOP")
            assertTrue(!exists("kfzw-sync-y-apply"), "no Apply for the rpm axis from the KP's KFMIOP")
            assertTrue(
                exists("kfzw-sync-x-kp-refused") || exists("kfzw-sync-y-kp-refused"),
                "the KFZW screen says it will not take the KFMIOP axes from this KP"
            )
            editCell("kfzw-input-cell-0-8", "-9.75")
            onNodeWithTag("kfzw-write-button").assertIsEnabled()
        }
        assertImage(stock, s.bytes())
    }

    /**
     * #212: Calibration opens only with a BIN and a definition source, so the picker is empty when the source holds no
     * map: here an XDF with no tables, with the KP closed. Its message must not name the XDF alone.
     */
    @Test
    fun `an empty map picker names every definition file it could be given`() = kpOnly { s ->
        val empty = File(s.binFile.parentFile, "no-tables.xdf").apply {
            writeText("<?xml version=\"1.0\"?>\n<XDFFORMAT version=\"1.60\">\n</XDFFORMAT>\n")
        }
        XdfFilePreferences.setFile(empty)
        KpFilePreferences.clear()
        val deadline = System.currentTimeMillis() + ReplayHarness.DEFAULT_TIMEOUT_MS
        while (KpHintParser.definitions.value.isNotEmpty() || BinParser.mapList.value.isNotEmpty()) {
            assertTrue(System.currentTimeMillis() < deadline, "the app kept the closed KP's maps")
            Thread.sleep(50)
        }
        app {
            openRail("Calibration")
            openTab("KFZW")
            onAllNodes(hasText("Select Map") and hasClickAction())[0].performClick()
            waitForIdle()
            val said = onAllNodes(hasText("definitions", substring = true), useUnmergedTree = true).fetchSemanticsNodes()
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
            assertEquals(
                listOf("No table definitions available. Load a definition file (XDF, KP, WinOLS CSV or A2L) first."),
                said.filter { it.startsWith("No table definitions") }, "the picker's message; the screen said $said"
            )
        }
    }

    // ── KFZW: two definitions over the same values, on different load axes (#193) ──────────────────────────────

    /**
     * The 16-bit KFZW BIN, with the 2019 XDF's two KFZW definitions over z 0x11C72: "Ignition angle map" (load axis
     * 0x100FF, u8) and "Ignition angle map, 16 bit load" (0x10032, u16). On this BIN the 16-bit axis is the one the
     * ECU is said to read, and the 8-bit one is stale but still ascending (`xxd -s 0x100fe`: 0c 0d 18 24 ...;
     * `xxd -s 0x10030`: 0c 00 a0 01 00 03 ...). A load write through the 8-bit definition resamples z onto the new
     * breakpoints and leaves 0x10032 as it is, so MxT says so first and asks. Confirming writes what it writes today:
     * 0x100FF + 2 and the same columns as on the stock BIN, whose z at 0x11C72 is the same bytes (`cmp`).
     */
    @Test
    fun `XDF on the 16-bit KFZW BIN - a load write through the 8-bit KFZW names the 16-bit KFZW before it resamples`() =
        xdfSession(withKp = false, bin = BIN_16BIT, loadAt = KFZW_X_16BIT) { s, xdf ->
            val stock = s.bytes()
            assertLoadBreakpointPremise(stock)
            assertEquals(0x0C to 0xA0, stock.u8(KFZW_X_16BIT - 2) to stock.u8(KFZW_X_16BIT), "16-bit load axis: count and first u16")
            val want = stock.copyOf().also { image ->
                image[LOAD_2] = 0x2C
                for ((z, column) in COLUMN_2_AFTER) {
                    column.split(" ").forEachIndexed { row, byte -> image[z + row * 12 + 2] = byte.toInt(16).toByte() }
                }
            }
            app {
                openRail("Calibration")
                openTab("KFZW")
                pickKfzw8Bit()
                assertKfzwShown("-10.5")
                editCell("kfzw-input-x_cell_0_2", "33")
                onNodeWithTag("kfzw-write-button").assertIsEnabled().performClick()
                waitForIdle()
                assertTrue(
                    exists("kfzw-other-axis-warning"),
                    "the dialog names the other KFZW over these values; it shows ${dialogTexts()}"
                )
                val said = tagText("kfzw-other-axis-warning")
                for (part in listOf("Ignition angle map, 16 bit load", "load axis at 0x10032", "0x100FF", "can't tell")) {
                    assertTrue(part in said, "the warning says '$part'; it said '$said'")
                }

                // No: nothing is written.
                onNode(hasText("No") and hasClickAction()).performClick()
                waitForIdle()
                assertImage(stock, s.bytes())

                // Write anyway: the write is the one the stock BIN takes, and the 16-bit axis stays as it is.
                onNodeWithTag("kfzw-write-button").assertIsEnabled().performClick()
                waitForIdle()
                assertTrue(exists("kfzw-other-axis-warning"), "the warning is shown again")
                onNode(hasTestTag("write-confirm-yes") and hasText("Write anyway")).performClick()
                waitForIdle()
                assertEquals("Written successfully", tagText("kfzw-write-status"), "write status")
                assertImage(want, s.bytes())
                assertContentEquals(
                    stock.copyOfRange(0x10030, 0x1004A), s.bytes().copyOfRange(0x10030, 0x1004A), "the 16-bit load axis"
                )
                s.awaitShownMatchesDisk(listOf(selected(KfzwPreferences)))
                waitForIdle()
                openTab("KFZW (Comparison)")
                assertEquals("33", tagText("kfzw-original-x-2"), "the re-read third load breakpoint")
            }
        }

    /** Guard: on the stock BIN the 2019 XDF's 16-bit definitions are read from 0x100FF too, so no other axis is left alone. */
    @Test
    fun `XDF on the stock BIN - a load write through the 8-bit KFZW names no other KFZW`() =
        xdfSession(withKp = false) { s, _ ->
            val stock = s.bytes()
            app {
                openRail("Calibration")
                openTab("KFZW")
                assertKfzwShown("-10.5")
                editCell("kfzw-input-x_cell_0_2", "33")
                onNodeWithTag("kfzw-write-button").assertIsEnabled().performClick()
                waitForIdle()
                assertTrue(exists("write-confirm-yes"), "the write confirmation is open")
                assertTrue(!exists("kfzw-other-axis-warning"), "no other KFZW reads a different load axis on this BIN")
                onNode(hasText("No") and hasClickAction()).performClick()
                waitForIdle()
            }
            assertImage(stock, s.bytes())
        }

    /** Guard: both KFZW definitions read the rpm axis 0x100C2, so an rpm write leaves no other axis alone. */
    @Test
    fun `XDF on the 16-bit KFZW BIN - an rpm write through the 16-bit KFZW names no other KFZW`() =
        xdfSession(withKp = false, bin = BIN_16BIT, loadAt = KFZW_X_16BIT) { s, _ ->
            val stock = s.bytes()
            app {
                openRail("Calibration")
                openTab("KFZW")
                openTab("KFZW (Input)")
                assertEquals("5000.00", tagText("kfzw-output-y_cell_0_12"), "the stock 13th rpm breakpoint")
                editCell("kfzw-output-y_cell_0_12", "4760")
                onNodeWithTag("kfzw-write-button").assertIsEnabled().performClick()
                waitForIdle()
                assertTrue(exists("write-confirm-yes"), "the write confirmation is open")
                assertTrue(!exists("kfzw-other-axis-warning"), "both KFZW read the same rpm axis")
                onNode(hasText("No") and hasClickAction()).performClick()
                waitForIdle()
            }
            assertImage(stock, s.bytes())
        }

    /** Picks the 8-bit "KFZW: Ignition angle map" in the KFZW picker, not the 16-bit variants listed beside it. */
    private fun ComposeUiTest.pickKfzw8Bit() {
        onAllNodes(hasText("Select Map") and hasClickAction())[0].performClick()
        waitForIdle()
        val row = hasTestTag("map-picker-item-KFZW") and hasText("KFZW: Ignition angle map - ", substring = true)
        runCatching { onNodeWithTag("map-picker-list").performScrollToNode(row) }
        waitForIdle()
        onNode(row).performClick()
        onNodeWithTag("map-picker-set").performClick()
        waitForIdle()
        val kfzw = selected(KfzwPreferences)
        assertEquals(KFZW_Z to KFZW_X, kfzw.zAxis.address to kfzw.xAxis?.address, "the 8-bit KFZW is selected")
    }

    /** What the open write confirmation shows, for a failure message. */
    private fun ComposeUiTest.dialogTexts(): List<String> =
        onAllNodes(hasText("", substring = true), useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }.filter { it.length > 20 }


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

    /** `xxd -s 0x100ff -l 12` = 0d 18 24 34 43 ...; `xxd -s 0x11c04 -l 4` = 81 81 81 01. */
    private fun assertLoadBreakpointPremise(stock: ByteArray) {
        assertEquals(0x24 to 0x34, stock.u8(LOAD_2) to stock.u8(LOAD_2 + 1), "load breakpoints 27 and 39")
        assertEquals(0x81 to 0x01, stock.u8(KFZWMS_CELL) to stock.u8(KFZWMS_CELL + 1), "KFZWMS z[7][2] and z[7][3]")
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

    /** The KP and the BIN through their file preferences, no XDF, and no map selected. */
    private fun kpOnly(block: (ReplaySession) -> Unit) = ConfigurationW6.withOwnPreferences {
        EcuPlatformPreference.platform = EcuPlatform.ME7
        ConfigurationW6.openKp(ReplayFixtures.file(KP), ReplayFixtures.file(BIN)).use { s ->
            assertTrue(XdfParser.tableDefinitions.value.isEmpty(), "no XDF is open")
            awaitKpMapListOnly(s)
            assertNull(KfzwPreferences.getSelectedMap(), "no map is selected before the user picks one")
            block(s)
        }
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


    private fun ComposeUiTest.count(text: String): Int =
        onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().size

    private fun ComposeUiTest.exists(tag: String): Boolean =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun assertImage(want: ByteArray, got: ByteArray) {
        assertEquals(
            ReplayOracles.changedOffsets(want, got).map { "0x${it.toString(16)}" }, emptyList(),
            "bytes that differ from the expected BIN"
        )
        assertContentEquals(want, got)
    }

    private fun ByteArray.u8(at: Int) = this[at].toInt() and 0xFF

}
