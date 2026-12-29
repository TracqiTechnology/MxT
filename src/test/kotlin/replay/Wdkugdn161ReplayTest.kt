package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.grid
import replay.AxisRescalerKfzwSession.openRail
import replay.AxisRescalerKfzwSession.tagText
import replay.ComposeInteractions.clickWriteAndConfirm
import replay.ComposeInteractions.editCell
import ui.components.LocalFileChooser
import ui.components.MapCellRingedKey
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * #161: WDKUGDN is the Funktionsrahmen's wdkugd (me7-raw.txt l.52965, l.52943, l.52995-53010, l.130380-130418), not the
 * choked-flow model. Public data only: the stock 8D0907551M 0002 BIN, the 2019 XDF, and logs cut from a public ME7Logger log.
 * Every expected value comes from `src/test/resources/wdkugdn/derive_wdkugdn_161.py` (the stock bytes and the DAMOS layout,
 * no MxT code), through the equations of the definition file each test loads:
 *
 *   R1  2019 XDF, no logs (first cam row), KLAF read from the BIN (#192: the bundled XDF has Bosch's KFURL, KUMSRL, KFPRG
 *       and KLAF, so it gives the DAMOS reading, 58.63 % at 6000 rpm; before #192 it gave 64.03 % with the isentropic curve)
 *   R2  the old rounded 2019 scales, but KFURL's, which MxT puts back at 0.3/65536, with a KLAF definition at 0x14766
 *       (test-only XDF, unchanged by #192)
 *   R3  R1 with cam 20 at 4000 / 5000 / 6000 rpm
 *
 * The stock BIN holds 3308 ... 32899 (50.20 % at 6000 rpm) and the old model computed 53.73 % there.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class Wdkugdn161ReplayTest {

    private companion object {
        val WINDOW = Size(1800f, 2400f)
        const val PROFILE = "/profiles/MBox.mxtprofile.json"
        const val XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
        const val BIN = "example/me7/bin/8D0907551M-0002.bin"
        const val KLAF_XDF = "src/test/resources/wdkugdn/8D0907551M-0002-wdkugdn-klaf.xdf"
        const val LOG = "example/me7/logs/me7/log_typical_20200922_105012.csv"
        const val WRITE = "Write WDKUGDN to Rev. 1"
        const val QUESTION = "Are you sure you want to write WDKUGDN to the binary?"
        const val WDKUGDN_Z = 0x14B56

        val STOCK = intArrayOf(3308, 8412, 11924, 14680, 18565, 20900, 23322, 25166, 27105, 28705, 31523, 32899)
        val RPM = listOf(240, 520, 760, 1000, 1520, 2000, 2520, 3000, 3520, 4000, 5000, 6000)

        // #192: R1, R3 and R5 are derive_wdkugdn_161.py's N1, N3 and N5 (the bundled XDF as shipped, KLAF from the BIN);
        // N1 equals the oracle's D1 (the DAMOS scales).
        val R1 = listOf(7.0744, 12.8631, 16.6378, 22.5654, 28.6325, 32.0974, 36.3424, 39.8973, 42.7682, 45.6928, 53.4783, 58.6273)
        val R1_WORDS = intArrayOf(4636, 8430, 10904, 14788, 18765, 21035, 23817, 26147, 28029, 29945, 35048, 38422)
        val R2 = listOf(7.2144, 13.0515, 16.9364, 23.0173, 28.9618, 32.5694, 36.7516, 40.2948, 43.2027, 46.2331, 54.5612, 59.8342)
        val R2_WORDS = intArrayOf(4728, 8553, 11099, 15083, 18979, 21343, 24084, 26405, 28311, 30297, 35754, 39210)
        val R3 = R1.take(9) + listOf(44.6063, 49.9237, 58.1527)
        val R3_WORDS = R1_WORDS.take(9).toIntArray() + intArrayOf(29233, 32718, 38111)
        val R5 = R1.take(9) + listOf(45.1462, R1[10], R1[11])
    }

    // ── the bug: the stock BIN through the app ────────────────────────────

    @Test
    fun `WDKUGDN is the Funktionsrahmen's and has no Write after read-back`() = session(File(XDF)) { s ->
        val stock = s.bytes()
        assertContentEquals(STOCK, words(stock, WDKUGDN_Z), "the BIN is the stock 0002")
        app(s) {
            openWdkugdn()
            assertOutput("the FR's wdkugd, the bundled XDF's scales, KLAF from the BIN, no logs", R1)
            // Where each input came from, on screen. #192: the bundled XDF defines KLAF, so it is not the isentropic curve (0.4493).
            val klafSource = tagText("wdkugdn-klaf-source")
            assertTrue(klafSource.startsWith("KLAF from KLAF") && "0.4450" in klafSource, klafSource)
            assertFalse("isentropic" in klafSource, klafSource)
            assertEquals("pspvdk 0.95, pvdk 1013 hPa, 0 °C (FR BGMSZS / FUEDK)", tagText("wdkugdn-reference"))
            val kumsrl = tagText("wdkugdn-kumsrl")
            // #192: KUMSRL is Bosch's 1/128000 now: 134 / 128000 = 0.001047, / (1.293e-3 * 0.3) = 2.70 L
            assertTrue("0.001047" in kumsrl && "2.70 L" in kumsrl, kumsrl)
            val fallback = tagText("wdkugdn-cam-fallback")
            assertTrue(RPM.all { it.toString() in fallback } && "No log" in fallback, fallback)
            assertTrue("first cam row" in tagText("wdkugdn-cam") && "wnwsrm_w" in tagText("wdkugdn-cam"), tagText("wdkugdn-cam"))

            val first = write(s, stock)
            assertContentEquals(R1_WORDS, words(first, WDKUGDN_Z), "the 24 bytes at 0x14B56 hold the FR's values")
            assertFalse(STOCK.contentEquals(words(first, WDKUGDN_Z)), "the write changed the stock values")
            assertChangedOnly(stock, first)
            assertOutput("the output after the app re-read the BIN", R1)

            // The file already holds the calculated result, so the band has no second write.
            mainClock.advanceTimeBy(3500)
            waitForIdle()
            onNodeWithText(WRITE).assertDoesNotExist()
            assertContentEquals(first, s.bytes(), "the saved result stays byte-identical")
        }
        // Reopen: a fresh session over the written BIN reads the same words and calculates the same row.
        session(File(XDF), s.binFile) { fresh ->
            assertContentEquals(R1_WORDS, words(fresh.bytes(), WDKUGDN_Z))
            val z = fresh.shown(definition(fresh, WDKUGDN_Z)).zAxis[0]
            // #192: the XDF's WDKUGDN scale is 100/65536
            R1_WORDS.forEachIndexed { i, w -> assertEquals(w * 0.00152587890625, z[i], 1e-9, "WDKUGDN[$i] as the app reads it") }
            app(fresh) {
                openWdkugdn()
                assertOutput("the output over the written BIN", R1)
            }
        }
    }

    @Test
    fun `a hand edit after writing WDKUGDN writes only that cell and reads back`() = session(File(XDF)) { s ->
        val stock = s.bytes()
        app(s) {
            openWdkugdn()
            val first = write(s, stock)
            assertContentEquals(R1_WORDS, words(first, WDKUGDN_Z))

            editCell("wdkugdn-calculated-cell-0-0", "50")
            assertEquals("1 by hand", tagText("wdkugdn-by-hand"))
            onNodeWithText(WRITE).assertIsEnabled()
            val edited = onNodeWithTag("wdkugdn-calculated-cell-0-0")
            assertEquals(true, edited.fetchSemanticsNode().config.getOrNull(MapCellRingedKey))
            onNodeWithTag("wdkugdn-reset").performScrollTo().performClick()
            onNodeWithText(WRITE).assertDoesNotExist()
            assertOutput("Reset restores the calculated row", R1)
            for (column in R1.indices) {
                val cell = onNodeWithTag("wdkugdn-calculated-cell-0-$column").fetchSemanticsNode()
                assertFalse(cell.config.getOrNull(MapCellRingedKey) == true, "saved cell $column must have no ring")
            }
            editCell("wdkugdn-calculated-cell-0-0", "50")
            val second = write(s, first)
            // WDKUGDN stores an unsigned word at 0x14B56 with scale 100/65536. 50 % = 0x8000.
            val expected = R1_WORDS.copyOf().also { it[0] = 0x8000 }
            assertContentEquals(expected, words(second, WDKUGDN_Z))
            assertChangedOnly(first, second)
            assertEquals("50", tagText("wdkugdn-original-cell-0-0"))
        }
    }

    // ── KLAF from a definition ────────────────────────────────────────────

    @Test
    fun `a KLAF in the definition file is read at 0_95, named on screen, and changes the values`() = session(File(KLAF_XDF)) { s ->
        val stock = s.bytes()
        app(s) {
            openWdkugdn()
            assertOutput("R2: KLAF from the definition (0.44501)", R2)
            val source = tagText("wdkugdn-klaf-source")
            assertTrue(source.startsWith("KLAF from KLAF") && "0.4450" in source, source)
            val after = write(s, stock)
            assertContentEquals(R2_WORDS, words(after, WDKUGDN_Z))
            assertChangedOnly(stock, after)
        }
        session(File(KLAF_XDF), s.binFile) { fresh ->
            assertContentEquals(R2_WORDS, words(fresh.bytes(), WDKUGDN_Z))
            app(fresh) {
                openWdkugdn()
                assertOutput("R2 over the written BIN", R2)
            }
        }
    }

    // ── cam angle from the logs ───────────────────────────────────────────

    @Test
    fun `two logs give the mean cam angle per breakpoint, part throttle is ignored, the rest uses the first cam row`() {
        val a = log("a", listOf("wnwsrm_w"), wot(4000, 95, 10.0, 3) + wot(1000, 30, 40.0, 3))
        val b = log("b", listOf("wnwsrm_w"), wot(4000, 95, 30.0, 3) + wot(5000, 95, 20.0, 3) + wot(6000, 95, 20.0, 3))
        session(File(XDF), logs = listOf(a, b)) { s ->
            val stock = s.bytes()
            app(s) {
                openWdkugdn()
                awaitScreen("cam 20.0 at 4000 rpm once the logs are read") { tagTextOrNull("wdkugdn-cam-9") == "4000: 20.0" }
                assertEquals("5000: 20.0", tagText("wdkugdn-cam-10"))
                assertEquals("6000: 20.0", tagText("wdkugdn-cam-11"))
                assertTrue("wnwsrm_w" in tagText("wdkugdn-cam"), tagText("wdkugdn-cam"))
                assertOutput("R3", R3)
                val note = tagText("wdkugdn-cam-fallback")
                assertTrue(
                    "240, 520, 760, 1000, 1520, 2000, 2520, 3000, 3520 rpm" in note, "1000 rpm is in it: part throttle was ignored; $note"
                )
                assertTrue("4000" !in note, note)
                val after = write(s, stock)
                assertContentEquals(R3_WORDS, words(after, WDKUGDN_Z))
                assertChangedOnly(stock, after)
            }
        }
        // Control: log A alone gives its own 10 °KW (47.50 at 4000), so the two-log result is the mean across files.
        session(File(XDF), logs = listOf(a)) { s ->
            app(s) {
                openWdkugdn()
                awaitScreen("cam 10.0 at 4000 rpm") { tagTextOrNull("wdkugdn-cam-9") == "4000: 10.0" }
                assertOutput("log A alone", R5)
            }
        }
    }

    @Test
    fun `the cam column is the one Setup - Log Headers names, wnwsrm_w by default`() {
        // wnwsrm_w holds 20, wnwi_w 40: the default reads 20 (R3), a header changed to wnwi_w reads 40.
        val c = log("c", listOf("wnwsrm_w", "wnwi_w"), wot(4000, 95, 20.0, 3, second = 40.0) + wot(5000, 95, 20.0, 3, second = 40.0) + wot(6000, 95, 20.0, 3, second = 40.0))
        session(File(XDF), logs = listOf(c)) { s ->
            val stock = s.bytes()
            app(s) {
                openWdkugdn()
                awaitScreen("cam 20.0 at 4000 rpm") { tagTextOrNull("wdkugdn-cam-9") == "4000: 20.0" }
                assertTrue(tagText("wdkugdn-cam").startsWith("cam: wnwsrm_w"), tagText("wdkugdn-cam"))
                assertOutput("R3 from the default wnwsrm_w", R3)
                assertContentEquals(R3_WORDS, words(write(s, stock), WDKUGDN_Z))
            }
        }
        val header = Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER
        session(File(XDF), logs = listOf(c), configure = { s ->
            s.fixture.workspace.setLogHeader(header, "wnwi_w") // what Setup -> Log Headers does
        }) { s ->
            app(s) {
                openWdkugdn()
                awaitScreen("cam 40.0 at 4000 rpm") { tagTextOrNull("wdkugdn-cam-9") == "4000: 40.0" }
                assertTrue(tagText("wdkugdn-cam").startsWith("cam: wnwi_w"), tagText("wdkugdn-cam"))
                // wnwi_w (40 °KW) gives 10.37 / 12.33 / 14.13 % at 4000 / 5000 / 6000 rpm (derive_wdkugdn_161.py, N-series at cam 40; #192).
                val shown = grid("wdkugdn-calculated", 1, 12)[0].map { it.toDouble() }
                assertTrue(shown[9] < R3[9] - 5 && shown[10] < R3[10] - 5 && shown[11] < R3[11] - 5, "wnwi_w gives a smaller angle: $shown")
            }
        }
    }

    @Test
    fun `logs without the configured cam column are excluded while logs with it are included`() {
        val good = log("good", listOf("wnwsrm_w"), wot(4000, 95, 20.0, 3) + wot(5000, 95, 20.0, 3) + wot(6000, 95, 20.0, 3))
        val bad = log("bad", listOf("wnwi_w"), wot(4000, 95, 10.0, 3))
        // Mixed logs: good (with wnwsrm_w) is included and produces R3; bad (without wnwsrm_w) is excluded without refusing.
        session(File(XDF), logs = listOf(good, bad)) { s ->
            val stock = s.bytes()
            app(s) {
                openWdkugdn()
                awaitScreen("cam 20.0 at 4000 rpm from good log only") { tagTextOrNull("wdkugdn-cam-9") == "4000: 20.0" }
                assertFalse(exists("wdkugdn-refusal"), "excluded non-cam log must not refuse WDKUGDN")
                assertEquals("5000: 20.0", tagText("wdkugdn-cam-10"))
                assertEquals("6000: 20.0", tagText("wdkugdn-cam-11"))
                assertOutput("R3 from good log with bad excluded", R3)
                val excluded = tagText("wdkugdn-excluded-logs")
                assertTrue(bad.name in excluded && "wnwsrm_w" in excluded && "Setup → Log Headers" in excluded, excluded)
                assertTrue(good.name !in excluded, excluded)
                onNodeWithText(WRITE).assertIsEnabled()
                val after = write(s, stock)
                assertContentEquals(R3_WORDS, words(after, WDKUGDN_Z))
                assertChangedOnly(stock, after)
            }
        }
        // Only non-cam log: excluded cleanly -> falls back to first cam row (R1) and remains writable.
        session(File(XDF), logs = listOf(bad)) { s ->
            app(s) {
                openWdkugdn()
                awaitScreen("excluded-logs note") { tagTextOrNull("wdkugdn-excluded-logs") != null }
                assertFalse(exists("wdkugdn-refusal"), "only non-cam logs must not refuse WDKUGDN")
                assertOutput("R1 base cam row when all logs lack wnwsrm_w", R1)
                val excluded = tagText("wdkugdn-excluded-logs")
                assertTrue(bad.name in excluded && "wnwsrm_w" in excluded, excluded)
                assertTrue("first cam row" in tagText("wdkugdn-cam"), tagText("wdkugdn-cam"))
                onNodeWithText(WRITE).assertIsEnabled()
            }
        }
    }

    // ── KFURL defined twice ───────────────────────────────────────────────

    @Test
    fun `the stock pressure view is selected on a dual definition without a manual assignment`() =
        session(File(XDF), assignKfurl = false) { s ->
            val stock = s.bytes()
            app(s) {
                openWdkugdn()
                awaitScreen("the output with the stock KFURL") { exists("wdkugdn-calculated-cell-0-11") }
                assertFalse(exists("wdkugdn-kfurl-picker"))
                val kfurl = s.fixture.tables.single { it.first.tableName == "KFURL" }.first
                // Bosch's exact 0.3/65536 coefficient replaces the rounded WinOLS expression.
                assertTrue(kfurl.zAxis.equation.startsWith("0.0000045776"), "the stock KFURL view")
                assertOutput("R1 with the detected stock pressure view", R1)
                onNodeWithText(WRITE).assertIsEnabled()
            }
            assertContentEquals(stock, s.bytes(), "nothing was written without the tuner asking")
        }

    // ── harness ───────────────────────────────────────────────────────────

    /** A session on private copies of [xdf] and [bin], ME7, with the profile applied and KFURL / KFPRG assigned as the car's setup does. */
    private fun session(
        xdf: File,
        bin: File = File(BIN),
        logs: List<File> = emptyList(),
        assignKfurl: Boolean = true,
        configure: (ReplaySession) -> Unit = {},
        test: (ReplaySession) -> Unit
    ) {
        DraftSessions.open(xdf, bin, family = EcuPlatform.ME7).use { s ->
            assertTrue(s.xdfLoaded, "the app never finished loading ${xdf.name}")
            s.awaitShownMatchesDisk()
            s.applyBundledProfile(PROFILE)
            // The car's setup: the 551M definitions hold KFURL and KFPRG twice, the plain ones suit the stock BIN.
            val maps = s.fixture.tables.map { it.first }
            if (assignKfurl) {
                plain(maps, "KFURL", "2x value")?.let { s.fixture.selectMap(CalibrationMapSlot.KFURL, it) }
            } else {
                s.fixture.clearMap(CalibrationMapSlot.KFURL)
            }
            plain(maps, "KFPRG", "1/2 value")?.let { s.fixture.selectMap(CalibrationMapSlot.KFPRG, it) }
            configure(s)
            if (logs.isNotEmpty()) CarLogs.open(logs, fixture = s.fixture)
            test(s)
        }
    }

    /** The one table of [name] whose description does not say [variant] (null when the file defines it once). */
    private fun plain(maps: List<TableDefinition>, name: String, variant: String): TableDefinition? =
        maps.filter { it.tableName == name }.let { all -> if (all.size == 1) all.single() else all.single { variant !in it.tableDescription } }

    private fun app(s: ReplaySession, test: SkikoComposeUiTest.() -> Unit) {
        val navState = NavigationState()
        runReplayUiTest(size = WINDOW, testTimeout = 10.minutes) {
            setContent {
                CompositionLocalProvider(
                    LocalClipboardManager provides InMemoryClipboard(),
                    LocalFileChooser provides FakeFileChooser()
                ) { MxTAppWithCar(navState, fixture = s.fixture) }
            }
            waitForIdle()
            test()
        }
    }

    private fun ComposeUiTest.openWdkugdn() {
        openStep(CalibrationStepId.ALPHA_N)
        waitForIdle()
    }

    /** Writes from the screen and returns the BIN after it; the app's re-parse is awaited. */
    private fun ComposeUiTest.write(s: ReplaySession, before: ByteArray): ByteArray {
        awaitScreen("the Write button to be enabled") { runCatching { onNodeWithText(WRITE).assertIsEnabled() }.isSuccess }
        clickWriteAndConfirm(WRITE, QUESTION)
        assertEquals("Written successfully", tagText("wdkugdn-write-status"))
        val after = s.bytes()
        s.awaitShownMatchesDisk(listOf(definition(s, WDKUGDN_Z)))
        waitForIdle()
        return after
    }

    /** The output row as the screen shows it, against the script's values to the two decimals the grid shows. */
    private fun ComposeUiTest.assertOutput(what: String, expected: List<Double>) {
        awaitScreen("the output table") { exists("wdkugdn-calculated-cell-0-11") }
        val shown = grid("wdkugdn-calculated", 1, 12)[0].map { it.toDouble() }
        expected.indices.forEach { assertEquals(expected[it], shown[it], 0.0051, "$what: ${RPM[it]} rpm (shown $shown)") }
    }

    private fun ComposeUiTest.exists(tag: String): Boolean =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun ComposeUiTest.tagTextOrNull(tag: String): String? = if (exists(tag)) tagText(tag) else null

    private fun ComposeUiTest.awaitScreen(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 120_000
        while (System.currentTimeMillis() < deadline) {
            waitForIdle()
            if (condition()) return
            Thread.sleep(50)
        }
        throw AssertionError("the screen never showed $what")
    }

    private fun assertChangedOnly(before: ByteArray, after: ByteArray) {
        val outside = SweepOracles.nonChecksumChangedOffsets(before, after).filter { it !in WDKUGDN_Z until WDKUGDN_Z + 24 }
        assertTrue(outside.isEmpty(), "the write changed ${outside.size} bytes outside WDKUGDN, first at 0x${outside.firstOrNull()?.toString(16)}")
    }

    private fun definition(s: ReplaySession, zAddress: Int): TableDefinition =
        s.shown.firstOrNull { it.first.zAxis.address == zAddress }?.first
            ?: throw AssertionError("no map with z at 0x${zAddress.toString(16)} in the app's map list")

    private fun words(bytes: ByteArray, at: Int): IntArray =
        IntArray(12) { (bytes[at + 2 * it].toInt() and 0xFF) or ((bytes[at + 2 * it + 1].toInt() and 0xFF) shl 8) }

    // ── logs cut from the public ME7Logger log ────────────────────────────

    /** [count] rows at [rpm] and wdkba [throttle]; [cam] is the first extra column, [second] the second. */
    private class Row(val rpm: Int, val throttle: Int, val cam: Double?, val second: Double?)

    private fun wot(rpm: Int, throttle: Int, cam: Double?, count: Int, second: Double? = null) =
        List(count) { Row(rpm, throttle, cam, second) }

    /**
     * A log with the preamble, header, units and title rows of [LOG], the extra [columns] appended (wnwsrm_w, wnwi_w ...), and
     * [rows] in place of its data: each is a data row of the original with nmot and wdkba replaced.
     */
    private fun log(name: String, columns: List<String>, rows: List<Row>): File {
        val lines = File(LOG).readLines(Charsets.ISO_8859_1)
        val names = lines.indexOfFirst { l -> l.split(',').map { it.trim() }.let { "nmot" in it && "wdkba" in it } }
        val header = lines[names].split(',').map { it.trim() }
        val rpmAt = header.indexOf("nmot")
        val throttleAt = header.indexOf("wdkba")
        val template = lines[names + 3].split(',').toMutableList()
        val out = ArrayList<String>(lines.subList(0, names + 3))
        out[names] = out[names] + columns.joinToString("") { ", $it" }
        out[names + 1] = out[names + 1] + columns.joinToString("") { ", °KW" }
        out[names + 2] = out[names + 2] + columns.joinToString("") { ", \"$it\"" }
        rows.forEachIndexed { i, row ->
            val cells = template.toMutableList()
            cells[0] = String.format(java.util.Locale.ROOT, "%.3f", i * 0.05)
            cells[rpmAt] = row.rpm.toString()
            cells[throttleAt] = row.throttle.toString()
            val extra = columns.indices.map { k -> (if (k == 0) row.cam else row.second) ?: 0.0 }
            out.add((cells + extra.map { it.toString() }).joinToString(", "))
        }
        val dir = Files.createTempDirectory("mxt-wdkugdn-logs").toFile().also { it.deleteOnExit() }
        return File(dir, "log_wdkugdn_$name.csv").also { it.writeText(out.joinToString("\n") + "\n", Charsets.ISO_8859_1); it.deleteOnExit() }
    }
}
