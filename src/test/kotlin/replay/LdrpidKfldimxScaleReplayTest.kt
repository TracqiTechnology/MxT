package replay

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runSkikoComposeUiTest
import data.preferences.ldrpid.LdrpidPreferences
import org.junit.jupiter.api.Tag
import replay.LdrpidW4Interactions.applyProfile
import replay.ComposeInteractions.editCell
import replay.LdrpidW4.IMX_COLS
import replay.LdrpidW4.ROWS
import replay.LdrpidW4Interactions.awaitCleared
import replay.LdrpidW4Interactions.cells
import replay.LdrpidW4Interactions.exists
import replay.LdrpidW4Interactions.loadLogs
import replay.LdrpidW4Interactions.openLdrpid
import replay.LdrpidW4Interactions.openTab
import replay.LdrpidW4Interactions.showApp
import replay.LdrpidW4Interactions.textUnder
import replay.LdrpidW4Interactions.texts
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.GlobalTestStateSnapshot
import java.io.File
import java.nio.file.Files
import java.text.DecimalFormat
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * #173: the 551M XDFs define 0x12B26 twice, as KFLDIMX's load axis (0.039063 * X) and as the table SPL08LDUW
 * (0.078126 * X). The Funktionsrahmen fixes what the axis is, the relative boost setpoint in hPa
 * (me7-internal/me7/me7-raw.txt :6008-6010 SPL08LDUW feeds KFLDIMX; :143594-143611 block diagram
 * plsolr_w -> SPL08LDUW -> KFLDIMX (SNM16LDUW, SPL08LDUW)), not the sensor scale, so neither definition decides.
 *
 * The words at 0x12B26, read from the BINs with xxd:
 *   8D0907551M-0002.bin                       6400 7680 8960 10240 14080 17920 21760 25600
 *   8D0907551M-0002 (stock MAP 5120).bin      3200 3840 4480  5120  7040  8960 10880 12800   (exactly half)
 * Hand: 3200 * 0.039063 = 125.0, 12800 * 0.039063 = 500.0; 3200 * 0.078126 = 250.0, 12800 * 0.078126 = 1000.0;
 * 6400 * 0.039063 = 250.0, 25600 * 0.039063 = 1000.0, 25600 * 0.078126 = 2000.0.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class LdrpidKfldimxScaleReplayTest {

    @Test
    fun `KFLDIMX tab on the 5120 BIN says the second definition of its load axis reads it twice as large`() {
        val pair = LdrpidW4.me7Pair("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin", "551M stock MAP 5120")
        withSession(pair) {
            openTab("KFLDIMX")
            val notice = textUnder(NOTICE)
            assertTrue(notice != null, "the KFLDIMX tab must say that SPL08LDUW reads the same words at another scale")
            for (part in listOf("0x12B26", "'SPL08LDUW'", "125–500 hPa", "250–1000 hPa")) {
                assertTrue(part in notice, "the notice must contain $part, it reads: $notice")
            }
        }
    }

    // Verify-Guard: passes on master by design. The stock BIN's own axis is the right one (250-1000 hPa) and
    // SPL08LDUW's the wrong one (500-2000), but the definitions alone cannot say so, so the notice shows here too.
    @Test
    fun `KFLDIMX tab on the stock BIN names both readings, the default stays KFLDIMX's own axis`() {
        val pair = LdrpidW4.me7Pairs().first { it.expected.label == "551M stock" }
        withSession(pair) {
            openTab("KFLDIMX")
            val notice = textUnder(NOTICE)
            assertTrue(notice != null, "the stock BIN's KFLDIMX tab must show the notice too")
            for (part in listOf("0x12B26", "'SPL08LDUW'", "250\u20131000 hPa", "500\u20132000 hPa")) {
                assertTrue(part in notice, "the notice must contain $part, it reads: $notice")
            }
            // Hand: 6400 * 0.039063 = 250.0032 and 25600 * 0.039063 = 1000.0128, the stock words at KFLDIMX's own scale.
            val axis = texts("ldrpid-kfldimx-x_cell_0_", 8)
            assertEquals("250.00" to "1000.01", axis.first() to axis.last(), "the default reading keeps the stock breakpoints")
        }
    }

    @Test
    fun `Write KFLDIMX on the 5120 BIN asks with both readings and the scale it writes`() {
        val pair = LdrpidW4.me7Pair("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin", "551M stock MAP 5120")
        withSession(pair) {
            openTab("KFLDIMX")
            onNodeWithTag("ldrpid-write-kfldimx").assertIsEnabled().performClick()
            waitForIdle()
            val warning = textUnder("ldrpid-kfldimx-write-axis-warning")
            assertTrue(warning != null, "the confirmation must name the other definition of the load axis")
            for (part in listOf("'SPL08LDUW'", "0x12B26", "250\u20131000 hPa", "125\u2013500 hPa")) {
                assertTrue(part in warning, "the confirmation must contain $part, it reads: $warning")
            }
            onNodeWithText("No").performClick()
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `404E KFLDIMX tab shows no notice, nothing else defines its load axis`() {
        val pair = LdrpidW4.med17Pairs().first()
        withSession(pair, PrivateTestData::file) {
            openTab("KFLDIMX")
            assertTrue(!exists(NOTICE), "the 404E definitions give its KFLDIMX load axis one reading: ${textUnder(NOTICE)}")
        }
    }

    /**
     * The words at 0x12B26 mean 250..1000 hPa to the 5120 BIN's ECU (DSLGRAD at 0x13DEC is halved with them), so
     * the tuner reads KFLDIMX's load axis as SPL08LDUW does. The logs and the z of KFLDRL and KFLDIMX are those of
     * `8D0907551M-0002.bin`:
     *   cmp -l -i 0x1D65C:0x1D65C -n 256 "...0002.bin" "...(stock MAP 5120).bin"   (no difference)
     * so the breakpoints are the stock pair's (250.0032 + k * 750.0096 / 7 hPa), stored as words of 0.078126 hPa.
     * Expected words: `derive_ldrpid_w4.py`, the pair "551M stock MAP 5120 at SPL08LDUW scale". Written at
     * KFLDIMX's own 0.039063 the computed row 9 would sit on 125..500 hPa instead (words 3161 and 8096 in
     * columns 6 and 7, [LdrpidW4Literals] "551M stock MAP 5120"), 2 x off in pressure.
     */
    @Test
    fun `KFLDIMX written on the 5120 BIN after choosing SPL08LDUW's scale lands in the columns the ECU reads`() {
        val pair = LdrpidW4.me7Pair("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin", "551M stock MAP 5120")
        val expected = LdrpidW4.me7Pair(
            "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin", "551M stock MAP 5120 at SPL08LDUW scale"
        ).expected
        val globalState = GlobalTestStateSnapshot.capture()
        val lastDirectory = LdrpidPreferences.lastDirectory
        val snapshots = Files.createTempDirectory("mxt-173").toFile()
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            val xdf = ReplayFixtures.file(pair.platform.xdf)
            var open = DraftSessions.open(xdf, ReplayFixtures.file(pair.bin), family = pair.platform.ecu).also { session = it }
            assertTrue(open.xdfLoaded, "the app must load ${xdf.name}")
            applyProfile(pair)
            val stock = open.bytes()
            assertEquals(expected.stockImxX, words(stock, pair.platform.imxX, IMX_COLS), "the BIN's own x words")
            val directory = LdrpidW4Interactions.logDirectory(pair.platform.logs.map(ReplayFixtures::file)).also { logs = it }
            LdrpidPreferences.lastDirectory = ""
            val chooser = FakeFileChooser()
            val generation = mutableStateOf(0)
            // #187: "0.00" pattern, "#.00" showed a zero breakpoint as ".00".
            val axisHpa = expected.newImxX.map { DecimalFormat("0.00").format(it * 0.078126) }

            runSkikoComposeUiTest(size = WINDOW, testTimeout = 15.minutes) {
                showApp(chooser, generation)
                openLdrpid()
                loadLogs(chooser, directory, pair.platform.loadButton)

                // Choose SPL08LDUW's reading of the load axis, then fix the outlier.
                openTab("KFLDIMX")
                onNodeWithTag("ldrpid-kfldimx-axis-choice-1", useUnmergedTree = true).performClick()
                waitForIdle()
                // The choice itself re-derives the tables from the logs as loaded (the edit does not move the axis).
                assertEquals(axisHpa, texts("ldrpid-kfldimx-x_cell_0_", IMX_COLS), "load axis right after the choice")
                openTab("Boost tables")
                for (edit in expected.edits) editCell("ldrpid-nonlinear-cell-${edit.row}-${edit.col}", edit.text)
                openTab("KFLDIMX")
                assertEquals(axisHpa, texts("ldrpid-kfldimx-x_cell_0_", IMX_COLS), "load axis shown at SPL08LDUW's scale")
                val shown = cells("ldrpid-kfldimx", ROWS, IMX_COLS)

                assertEquals("Written", with(LdrpidW4Interactions) { write("KFLDIMX") }, "KFLDIMX write status")
                val written = open.bytes()
                assertEquals(expected.newImxX, words(written, pair.platform.imxX, IMX_COLS), "x words written")
                for (word in expected.literalImx) {
                    assertEquals(
                        word.word, words(written, pair.platform.imxZ + 2 * (word.row * IMX_COLS), IMX_COLS)[word.col],
                        "KFLDIMX z row ${word.row} column ${word.col}"
                    )
                }
                for ((row, kept) in expected.keptImx) {
                    assertEquals(kept, words(written, pair.platform.imxZ + 2 * (row * IMX_COLS), IMX_COLS), "kept row $row")
                }
                val changed = stock.indices.filter { stock[it] != written[it] }
                val allowed = listOf(pair.platform.imxX until pair.platform.imxX + 2 * IMX_COLS,
                    pair.platform.imxZ until pair.platform.imxZ + 2 * IMX_COLS * ROWS)
                assertTrue(
                    changed.all { at -> allowed.any { at in it } },
                    "KFLDIMX write changed bytes outside its x axis and z: ${changed.filter { at -> allowed.none { at in it } }.take(8)}"
                )
                open.awaitShownMatchesDisk()
                awaitCleared()

                // The written BIN in a fresh session: the same choice and fix show the same table.
                val image = open.bytes()
                val copy = File(snapshots, "written.bin").apply { writeBytes(image) }
                open.close()
                open = DraftSessions.open(xdf, copy, family = pair.platform.ecu).also { session = it }
                applyProfile(pair)
                generation.value++
                waitForIdle()
                openLdrpid()
                loadLogs(chooser, directory, pair.platform.loadButton)
                openTab("KFLDIMX")
                onNodeWithTag("ldrpid-kfldimx-axis-choice-1", useUnmergedTree = true).performClick()
                waitForIdle()
                openTab("Boost tables")
                for (edit in expected.edits) editCell("ldrpid-nonlinear-cell-${edit.row}-${edit.col}", edit.text)
                openTab("KFLDIMX")
                assertEquals(axisHpa, texts("ldrpid-kfldimx-x_cell_0_", IMX_COLS), "load axis reopened")
                val reopened = cells("ldrpid-kfldimx", ROWS, IMX_COLS)
                for (row in 0 until ROWS) {
                    if (row in expected.computedAfterEdit) {
                        assertEquals(shown[row], reopened[row], "KFLDIMX row $row reopened (computed)")
                    } else {
                        // A row kept from the BIN shows the written words, 0.005 % each, at two decimals.
                        val wordsOnDisk = words(image, pair.platform.imxZ + 2 * (row * IMX_COLS), IMX_COLS)
                        for (col in 0 until IMX_COLS) {
                            assertTrue(
                                abs(reopened[row][col].toDouble() - wordsOnDisk[col] * 0.005) <= 0.0101,
                                "KFLDIMX row $row column $col reopened shows ${reopened[row][col]}, the BIN holds ${wordsOnDisk[col]}"
                            )
                        }
                    }
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
                snapshots.deleteRecursively()
                LdrpidPreferences.lastDirectory = lastDirectory
                globalState.restore()
            }
        }
    }

    /**
     * The scale chosen while "Reload" is still reading the logs applies to the tables that load delivers, not
     * just to the write: the axis shown and the words written are SPL08LDUW's (250..1000 hPa, words of
     * `derive_ldrpid_w4.py` "551M stock MAP 5120 at SPL08LDUW scale"), not the 125..500 hPa of the scale the
     * load started with. The click must land while the tables are gone; the test fails if it did not.
     */
    @Test
    fun `scale chosen while the logs reload is the scale of the tables and of the write`() {
        val pair = LdrpidW4.me7Pair("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin", "551M stock MAP 5120")
        val expected = LdrpidW4.me7Pair(
            "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin", "551M stock MAP 5120 at SPL08LDUW scale"
        ).expected
        // #187: "0.00" pattern, "#.00" showed a zero breakpoint as ".00".
        val axisHpa = expected.newImxX.map { DecimalFormat("0.00").format(it * 0.078126) }
        withSession(pair) { open ->
            openTab("KFLDIMX")
            onNodeWithTag("tool-logs-reload").performClick()
            // no waitForIdle: the log read runs off the UI thread and the tables are dropped until it lands
            onNodeWithTag("ldrpid-kfldimx-axis-choice-1", useUnmergedTree = true).performClick()
            assertTrue(
                !exists("ldrpid-kfldimx-x_cell_0_0"),
                "the choice must be made while the logs are still loading (the tables must be gone)"
            )
            waitUntil(timeoutMillis = 120_000) { exists("ldrpid-kfldimx-x_cell_0_0") }
            waitForIdle()
            assertEquals(axisHpa, texts("ldrpid-kfldimx-x_cell_0_", IMX_COLS), "load axis once the reload lands")
            assertEquals("Written", with(LdrpidW4Interactions) { write("KFLDIMX") }, "KFLDIMX write status")
            val written = open.bytes()
            assertEquals(expected.newImxX, words(written, pair.platform.imxX, IMX_COLS), "x words written")
        }
    }

    /** [count] little-endian words at [at]. */
    private fun words(image: ByteArray, at: Int, count: Int): List<Int> =
        List(count) { (image[at + 2 * it].toInt() and 0xFF) or ((image[at + 2 * it + 1].toInt() and 0xFF) shl 8) }

    private fun withSession(
        pair: LdrpidW4.Pair,
        file: (String) -> File = ReplayFixtures::file,
        body: ComposeUiTest.(ReplaySession) -> Unit
    ) {
        val globalState = GlobalTestStateSnapshot.capture()
        val lastDirectory = LdrpidPreferences.lastDirectory
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            val xdf = file(pair.platform.xdf)
            session = DraftSessions.open(xdf, file(pair.bin), family = pair.platform.ecu)
            assertTrue(session.xdfLoaded, "the app must load ${xdf.name}")
            applyProfile(pair)
            val directory = LdrpidW4Interactions.logDirectory(pair.platform.logs.map(file)).also { logs = it }
            LdrpidPreferences.lastDirectory = ""
            val chooser = FakeFileChooser()
            runSkikoComposeUiTest(size = WINDOW, testTimeout = 15.minutes) {
                showApp(chooser, mutableStateOf(0))
                openLdrpid()
                loadLogs(chooser, directory, pair.platform.loadButton)
                body(session!!)
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
                LdrpidPreferences.lastDirectory = lastDirectory
                globalState.restore()
            }
        }
    }

    private companion object {
        val WINDOW = Size(2200f, 1500f)
        const val NOTICE = "ldrpid-kfldimx-axis-notice"
    }
}
