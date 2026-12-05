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
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.File
import java.nio.file.Files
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
 * C22mb31g gives them, derived in [ConfigurationW6] and [Me7SessionW5]) and from WinOLS's CSV export of the KP
 * (`example/me7/kp/8D0907551M-20190711.csv`). On this KP only KFZW and KFZW2 are read as the DAMOS has them; the
 * KFMIOP, KFMIRL, KFVPDKSD and KFZWOP tests therefore only select the map and pin none of its values (#138).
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

        /** KFZWMS: 16 x 12 signed bytes x 0.75 (DAMOS C22mb31g; this KP's CSV minimum -95.25 is byte 0x81). */
        val KFZWMS_BYTES = 0x11BB0 until 0x11C70

        /** KFZWMS z[7][2] = 0x81 and z[7][3] = 0x01, on load breakpoints 27 and 39. */
        const val KFZWMS_CELL = 0x11C06

        const val REFUSAL = "MxT can't yet read this KP map's layout reliably; waits on #138"

        /**
         * The writer's own refusal with the KP loaded. On this BIN the app reads "KFZW 16" and "KFZW2 16" on the
         * load axis the ECU stores, 0x100ff (DamosW2Known, KFZW 16 AxisType x), not the 0x10032 the KP names, so the
         * writer wants them in the batch; the screen does not list them on that axis.
         */
        const val KFZW_16_REFUSAL = "Refusing to write 'KFZW': its x-axis at 0x100ff is shared by 4 other map(s); " +
            "the batch is missing: 'KFZW 16', 'KFZW2 16'"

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
     * MxT reads the KP's "KFZWMS (AR 12147)" as unsigned bytes where the DAMOS has it signed (DamosW2Known, pending
     * #138), so resampling it onto a new load breakpoint would store wrong cells. The confirmation still names it;
     * confirming is refused for that reason and nothing is written.
     *
     * Without this refusal the writer also refuses, but only because of [KFZW_16_REFUSAL]. Once the writer accepts
     * "KFZW 16" as the same data as KFZW, this refusal is what keeps KFZWMS from being written. Expected to change
     * when #138 lands.
     */
    @Test
    fun `KP only - a new KFZW load breakpoint that would resample KFZWMS is refused and nothing is written`() =
        kpOnly { s ->
            val stock = s.bytes()
            assertLoadBreakpointPremise(stock)
            app {
                openKfzwAndSelect()
                assertKfzwShown("-10.5")
                writeNewLoadBreakpoint()

                val status = tagText("kfzw-write-status")
                assertTrue(
                    status.contains("'KFZWMS'") && status.contains(REFUSAL),
                    "the write must be refused naming KFZWMS; status '$status'"
                )
                assertImage(stock, s.bytes())
                assertStockLoadAxisHeld(s)
            }
            reopened(s) { fresh ->
                app {
                    openRail("Calibration")
                    openTab("KFZW")
                    assertKfzwShown("-10.5")
                    assertEquals("27", tagText("kfzw-input-x-2"), "the third load breakpoint after reopening")
                }
                assertImage(stock, fresh.bytes())
            }
        }

    /**
     * With the XDF loaded as well, every map the screen lists on 0x100ff comes from the XDF, which has KFZWMS signed
     * (`mmedtypeflags` 0x01), so the KP rule does not apply. The writer refuses over the KP's "KFZW 16" and "KFZW2 16",
     * as it did before the screens read the KP. Expected to change when the writer accepts those as the same data as
     * KFZW and KFZW2: the write then goes through and resamples the XDF's signed KFZWMS, as
     * `XDF only - a new KFZW load breakpoint is written and KFZWMS is resampled as signed` has it.
     */
    @Test
    fun `XDF with the KP - a new KFZW load breakpoint is refused over KFZW 16 and nothing is written`() =
        xdfSession(withKp = true) { s, xdf ->
            val stock = s.bytes()
            assertLoadBreakpointPremise(stock)
            app {
                openRail("Calibration")
                openTab("KFZW")
                assertKfzwShown("-10.5")
                writeNewLoadBreakpoint()

                assertEquals("Write failed: $KFZW_16_REFUSAL", tagText("kfzw-write-status"), "write status")
                assertImage(stock, s.bytes())
                assertStockLoadAxisHeld(s)
            }
            reopenedWithTheXdf(s, xdf, withKp = true) { fresh ->
                app {
                    openRail("Calibration")
                    openTab("KFZW")
                    assertKfzwShown("-10.5")
                    assertEquals("27", tagText("kfzw-input-x-2"), "the third load breakpoint after reopening")
                }
                assertImage(stock, fresh.bytes())
            }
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
                writeNewLoadBreakpoint()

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
    private fun xdfSession(withKp: Boolean, block: (ReplaySession, File) -> Unit) = ConfigurationW6.withOwnPreferences {
        val xdf = PrivateTestData.file(XDF)
        AxisRescalerKfzwSession.open(AxisRescalerKfzwSession.ME7, xdf, PrivateTestData.file(BIN)).use { s ->
            assertTrue(s.xdfLoaded, "the app never finished loading ${xdf.name}")
            if (withKp) addKp(s) else awaitNoKp(s)
            val kfzw = AxisRescalerKfzwSession.kfzwDefinition()
            assertEquals(KFZW_Z to KFZW_X, kfzw.zAxis.address to kfzw.xAxis?.address, "the 8-bit KFZW is selected")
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
    private fun ComposeUiTest.writeNewLoadBreakpoint() {
        assertEquals("27.00", tagText("kfzw-input-x_cell_0_2"), "the stock third load breakpoint")
        editCell("kfzw-input-x_cell_0_2", "33")
        onNodeWithTag("kfzw-write-button").assertIsEnabled().performClick()
        waitForIdle()
        assertEquals(
            KFZW_LOAD_SHARERS, if (exists("shared-axis-affected-list")) listedMaps().sorted() else emptyList(),
            "maps listed in the confirmation"
        )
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
            // This screen reads a newly picked map when the tab is entered again, with an XDF too.
            openTab("WDKUGDN")
            openTab("KFVPDKSD/E")
            openTab("KFVPDKSD Table")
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

    // ── a map the screen cannot calculate from ────────────────────────────

    /**
     * The app as it starts: on Configuration, whose default profile selects KFZWOP from the KP. The KP reader
     * does not give this map strictly increasing axes (DamosW2Known, KFZWOP AxisType x and y, pending #138).
     * Expected to change when #138 lands: once the axes read right the guard no longer fires. The guard itself
     * stays covered by [KfzwopUnusableAxisReplayTest]. No axis or cell value of the map is asserted.
     */
    @Test
    fun `KP only - the KFZWOP screen opens on the profile's map, says why it cannot calculate and writes nothing`() =
        kpOnly { s ->
            val stock = s.bytes()
            app(onConfiguration = true) {
                awaitProfileSelection(KfzwopPreferences, "KFZWOP")
                openRail("Calibration")
                openTab("KFZWOP")
                onNodeWithText("axes are not strictly increasing", substring = true).assertExists()
                onNodeWithTag("kfzwop-write-button").assertIsNotEnabled()
            }
            assertImage(stock, s.bytes())
        }

    /**
     * The app as it starts, as above: the default profile selects KFVPDKSD from the KP, which is read without
     * usable axes (DamosW2Known, KFVPDKSD AxisUnread x and y, pending #138). Loading logs used to throw. Expected
     * to change when #138 lands: once the axes read, the guard no longer fires. No value of the map is asserted.
     */
    @Test
    fun `KP only - the KFVPDKSD screen loads logs on the profile's map, says why it cannot calculate and writes nothing`() =
        kpOnly { s ->
            val stock = s.bytes()
            val logs = Files.createTempDirectory("mxt-kp-logs").toFile().also { it.deleteOnExit() }
            ThrottleW10.ME7_LOGS.map { PrivateTestData.file(it) }.forEach { it.copyTo(File(logs, it.name)).deleteOnExit() }
            val chooser = FakeFileChooser(openAnswers = listOf(logs))
            app(onConfiguration = true, chooser = chooser) {
                awaitProfileSelection(KfvpdksdPreferences, "KFVPDKSD")
                openRail("Calibration")
                openTab("KFVPDKSD/E")
                onNodeWithTag("kfvpdksd-load-logs").performClick()
                val deadline = System.currentTimeMillis() + ReplayHarness.DEFAULT_TIMEOUT_MS
                while (count("Loading logs...") > 0) {
                    assertTrue(System.currentTimeMillis() < deadline, "the logs never finished loading")
                    waitForIdle()
                    Thread.sleep(50)
                }
                Thread.sleep(500) // the parsed log reaches the screen after the progress bar is gone
                waitForIdle()
                assertEquals(listOf("Select Log Directory"), chooser.openTitles)
                onNodeWithText("axis has no values", substring = true).assertExists()
                onNode(hasText("Write KFVPDKSD") and hasClickAction()).assertIsNotEnabled()
            }
            assertImage(stock, s.bytes())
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
        ReplayHarness.open(xdf, PrivateTestData.file(BIN)).use { s ->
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
    private fun kpOnly(block: (ReplaySession) -> Unit) = ConfigurationW6.withOwnPreferences {
        EcuPlatformPreference.platform = EcuPlatform.ME7
        ConfigurationW6.openKp(ReplayFixtures.file(KP), ReplayFixtures.file(BIN)).use { s ->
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
        // The app opens on Configuration, whose default profile selects every map by itself. The sessions about
        // picking on the calibration screens come up on Calibration instead.
        if (!onConfiguration) navState.navigateToCalibration()
        runSkikoComposeUiTest(size = WINDOW, testTimeout = 10.minutes) {
            setContent {
                CompositionLocalProvider(
                    LocalClipboardManager provides InMemoryClipboard(),
                    LocalFileChooser provides chooser
                ) { MxTApp(navState) }
            }
            waitForIdle()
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
    private fun ComposeUiTest.assertKfzwShown(cell: String) {
        openTab("KFZW (Input)")
        assertEquals("9.75", tagText("kfzw-input-x-0"), "KFZW first load breakpoint")
        assertEquals("191.25", tagText("kfzw-input-x-11"), "KFZW last load breakpoint")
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
}
