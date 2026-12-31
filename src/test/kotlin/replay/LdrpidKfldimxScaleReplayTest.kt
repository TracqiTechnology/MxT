package replay

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import ui.components.ChartSeriesKey
import data.project.CarContext
import di.CarScopeOwner
import domain.port.DispatcherProvider
import org.koin.core.module.Module
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import ui.screens.ldrpid.PidGainsViewModel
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
import replay.LdrpidW4Interactions.showApp
import replay.LdrpidW4Interactions.textUnder
import replay.LdrpidW4Interactions.texts
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import support.AppDispatchers
import support.GatedDispatchers
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.WorkGate
import java.io.File
import java.nio.file.Files
import java.text.DecimalFormat
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest
import support.publicSteadyDutyMe7Logs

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
            openView("KFLDIMX")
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
            openView("KFLDIMX")
            val notice = textUnder(NOTICE)
            assertTrue(notice != null, "the stock BIN's KFLDIMX tab must show the notice too")
            for (part in listOf("0x12B26", "'SPL08LDUW'", "250\u20131000 hPa", "500\u20132000 hPa")) {
                assertTrue(part in notice, "the notice must contain $part, it reads: $notice")
            }
            // Hand: stock 551M flat prefix ends at col 0 (word 6400 * 0.039063 = 250.00 hPa; col 1 at 300 hPa
            // is non-zero in rows 0, 1, 15), logs start at 412.1 hPa -> floor 400 hPa at col 1, top 25600 * 0.039063 = 1000.01.
            val axis = texts("ldrpid-kfldimx-x_cell_0_", 8)
            assertEquals("250.00" to "1000.01", axis.first() to axis.last(), "the default reading keeps KFLDIMX's own scale")
        }
    }

    @Test
    fun `Write KFLDIMX on the 5120 BIN asks with both readings and the scale it writes`() {
        val pair = LdrpidW4.me7Pair("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin", "551M stock MAP 5120")
        withSession(pair) {
            openView("KFLDIMX")
            with(LdrpidW4Interactions) { pressWrite("KFLDIMX") }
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
            openView("KFLDIMX")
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
            val chooser = FakeFileChooser()
            val generation = mutableStateOf(0)
            // #187: "0.00" pattern, "#.00" showed a zero breakpoint as ".00".
            val axisHpa = expected.newImxX.map { DecimalFormat("0.00", java.text.DecimalFormatSymbols(java.util.Locale.ROOT)).format(it * 0.078126) }

            runReplayUiTest(size = WINDOW, testTimeout = 15.minutes) {
                showApp(chooser, generation)
                openLdrpid()
                loadLogs(chooser, directory, pair.platform.loadButton)

                // Choose SPL08LDUW's reading of the load axis, then fix the outlier.
                openView("KFLDIMX")
                clickBoostOption("ldrpid-kfldimx-axis-choice-1")
                // The choice itself re-derives the tables from the logs as loaded (the edit does not move the axis).
                assertEquals(axisHpa, texts("ldrpid-kfldimx-x_cell_0_", IMX_COLS), "load axis right after the choice")
                openView("Measured")
                for (edit in expected.edits) editCell("ldrpid-nonlinear-cell-${edit.row}-${edit.col}", edit.text)
                openView("KFLDIMX")
                assertEquals(axisHpa, texts("ldrpid-kfldimx-x_cell_0_", IMX_COLS), "load axis shown at SPL08LDUW's scale")
                val shown = cells("ldrpid-kfldimx-calculated", ROWS, IMX_COLS)

                assertEquals("Written", with(LdrpidW4Interactions) { write("KFLDIMX") }, "KFLDIMX write status")
                val written = open.bytes()
                assertEquals(expected.newImxX, words(written, pair.platform.imxX, IMX_COLS), "x words written")
                for (word in expected.literalImx) {
                    val actualWord = words(written, pair.platform.imxZ + 2 * (word.row * IMX_COLS), IMX_COLS)[word.col]
                    assertEquals(word.word, actualWord, "KFLDIMX z row ${word.row} column ${word.col}")
                }
                for ((row, kept) in expected.keptImx) {
                    val actualRow = words(written, pair.platform.imxZ + 2 * (row * IMX_COLS), IMX_COLS)
                    for (col in kept.indices) {
                        val allowed = expected.acceptedKeptImxWords(row, col)
                        assertTrue(
                            actualRow[col] in allowed,
                            "kept row $row col $col holds ${actualRow[col]}, expected " +
                                if (allowed.first == allowed.last) "${allowed.first}" else "${allowed.first} or ${allowed.last}"
                        )
                    }
                }
                val changed = stock.indices.filter { stock[it] != written[it] }
                val allowed = listOf(pair.platform.imxX until pair.platform.imxX + 2 * IMX_COLS,
                    pair.platform.imxZ until pair.platform.imxZ + 2 * IMX_COLS * ROWS) +
                    domain.model.me7.Me7Checksum.checksumByteRanges(written)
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
                openView("KFLDIMX")
                clickBoostOption("ldrpid-kfldimx-axis-choice-1")
                openView("Measured")
                for (edit in expected.edits) editCell("ldrpid-nonlinear-cell-${edit.row}-${edit.col}", edit.text)
                openView("KFLDIMX")
                assertEquals(axisHpa, texts("ldrpid-kfldimx-x_cell_0_", IMX_COLS), "load axis reopened")
                val reopened = cells("ldrpid-kfldimx-calculated", ROWS, IMX_COLS)
                val editMap = expected.edits.associate { (it.row to it.col) to it.text.toDouble() }
                val fmt = DecimalFormat("#.##", java.text.DecimalFormatSymbols(java.util.Locale.ROOT))
                for (row in 0 until ROWS) {
                    val wordsOnDisk = words(image, pair.platform.imxZ + 2 * (row * IMX_COLS), IMX_COLS)
                    if (row in expected.computedAfterEdit) {
                        val lowCell = expected.measured.filter { it.row == row }.minBy { it.col }
                        val lowHpa = (editMap[row to lowCell.col] ?: lowCell.shown.toDouble()) * LdrpidW4.HPA_PER_PSI
                        val expectedRow = List(IMX_COLS) { col ->
                            if (expected.newImxX[col] * 0.078126 < lowHpa - 0.01) {
                                fmt.format(wordsOnDisk[col] * 0.005)
                            } else {
                                shown[row][col]
                            }
                        }
                        assertEquals(expectedRow, reopened[row], "KFLDIMX row $row reopened (computed)")
                    } else {
                        // A row kept from the BIN shows the written words, 0.005 % each, at two decimals.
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
        val axisHpa = expected.newImxX.map { DecimalFormat("0.00", java.text.DecimalFormatSymbols(java.util.Locale.ROOT)).format(it * 0.078126) }
        val gate = WorkGate()
        withSession(pair, dispatchers = GatedDispatchers(gate)) { open ->
            openView("KFLDIMX")
            gate.hold()
            onNodeWithTag("tool-logs-reload").performClick()
            // the log read runs off the UI thread and is held: the tables are dropped until it lands
            clickBoostOption("ldrpid-kfldimx-axis-choice-1")
            assertTrue(
                !exists("ldrpid-kfldimx-x_cell_0_0"),
                "the choice must be made while the logs are still loading (the tables must be gone)"
            )
            gate.release()
            waitUntil(timeoutMillis = 120_000) { exists("ldrpid-kfldimx-x_cell_0_0") }
            waitForIdle()
            assertEquals(axisHpa, texts("ldrpid-kfldimx-x_cell_0_", IMX_COLS), "load axis once the reload lands")
            assertEquals("Written", with(LdrpidW4Interactions) { write("KFLDIMX") }, "KFLDIMX write status")
            val written = open.bytes()
            assertEquals(expected.newImxX, words(written, pair.platform.imxX, IMX_COLS), "x words written")
        }
    }

    /**
     * The scale chosen while the logs reload is also the scale of KFLDIMX from the steady duty on request: the
     * load rows are binned on SPL08LDUW's breakpoints, and the file's own x words stay as they are. A table made
     * at KFLDIMX's own scale and written at SPL08LDUW's would halve those words.
     */
    @Test
    fun `scale chosen while the logs reload is the scale of KFLDIMX from steady duty`() {
        steadyDutyOnTheChosenScale(option = "ldrpid-kfldimx-steady-duty", throughKfldrl = false)
    }

    /** The same with the inversion: the duty on request, taken back through the BIN's KFLDRL. */
    @Test
    fun `scale chosen while the logs reload is the scale of the inverted KFLDIMX`() {
        steadyDutyOnTheChosenScale(option = "ldrpid-invert-kfldrl", throughKfldrl = true)
    }

    @Test
    fun `a typed low KFLDIMX value replaces the file value kept by steady duty`() {
        val pair = LdrpidW4.me7Pairs().first { it.expected.label == "551M stock" }
        withSession(pair, logPaths = publicSteadyDutyMe7Logs) { open ->
            openView("KFLDIMX")
            clickBoostOption("ldrpid-kfldimx-steady-duty")
            waitUntil(timeoutMillis = 120_000) { exists("ldrpid-kfldimx-calculated-cell-10-7") }
            waitForIdle()

            val tag = "ldrpid-kfldimx-calculated-cell-10-7"
            val at = 0x1D70A // 4000 rpm, 1000 hPa; initial LE word 18 31, scale 0.005%.
            assertEquals(listOf(12568), words(open.bytes(), at, 1))
            assertEquals("62.84", textUnder(tag), "automatic steady-duty limit")
            editCell(tag, "7.25")
            assertEquals("7.25", textUnder(tag), "typed limit takes precedence")

            assertEquals("Written", with(LdrpidW4Interactions) { write("KFLDIMX") })
            assertEquals(listOf(1450), words(open.bytes(), at, 1), "typed limit was written to the draft")
        }
    }

    private fun steadyDutyOnTheChosenScale(option: String, throughKfldrl: Boolean) {
        val pair = LdrpidW4.me7Pair(HALVED_BIN, "551M stock MAP 5120")
        val gate = WorkGate()
        withSession(pair, dispatchers = GatedDispatchers(gate)) { open ->
            val stock = open.bytes()
            val xdf = RawXdf(ReplayFixtures.file(pair.platform.xdf))
            val imx = xdf.tables.single { it.name == "KFLDIMX" }
            // KFLDIMX's load breakpoints as SPL08LDUW reads the same words: the XDF's own two equations.
            val loads = imx.x!!.copy(equation = xdf.tables.single { it.name == "SPL08LDUW" }.z.equation)
                .values(stock).flatten()
            val expected = steadyKfldimx(pair, xdf, stock, loads, throughKfldrl)
            val axisHpa = loads.map(::twoDecimals)

            openView("KFLDIMX")
            clickBoostOption(option)
            waitUntil(timeoutMillis = 120_000) { exists("ldrpid-kfldimx-x_cell_0_0") }
            waitForIdle()
            gate.hold()
            onNodeWithTag("tool-logs-reload").performClick()
            clickBoostOption("ldrpid-kfldimx-axis-choice-1")
            assertTrue(
                !exists("ldrpid-kfldimx-x_cell_0_0"),
                "the choice must be made while the logs are still loading (the tables must be gone)"
            )
            gate.release()
            waitUntil(timeoutMillis = 120_000) { exists("ldrpid-kfldimx-x_cell_0_0") }
            waitForIdle()

            assertEquals(axisHpa, texts("ldrpid-kfldimx-x_cell_0_", IMX_COLS), "load axis once the reload lands")
            val shown = cells("ldrpid-kfldimx-calculated", ROWS, IMX_COLS)
            for (row in 0 until ROWS) for (col in 0 until IMX_COLS) {
                assertEquals(
                    expected[row][col], shown[row][col].toDouble(), 0.0101, "KFLDIMX shown at row $row column $col"
                )
            }

            assertEquals("Written", with(LdrpidW4Interactions) { write("KFLDIMX") }, "KFLDIMX write status")
            val written = open.bytes()
            assertEquals(
                words(stock, pair.platform.imxX, IMX_COLS), words(written, pair.platform.imxX, IMX_COLS),
                "the steady duty does not move the load axis"
            )
            for (row in 0 until ROWS) {
                val wordsOnDisk = words(written, pair.platform.imxZ + 2 * (row * IMX_COLS), IMX_COLS)
                for (col in 0 until IMX_COLS) {
                    // One stored count is 0.005 %.
                    assertEquals(expected[row][col], wordsOnDisk[col] * 0.005, 0.0051, "KFLDIMX word at row $row column $col")
                }
            }
        }
    }

    /**
     * KFLDIMX from the steady duty by hand, from the CSV text and the BIN: a full-throttle row (wdkba >= 80) with
     * boost over ambient and within 30 hPa of its boost request (plsol_w, else plsol) can qualify. Once the run
     * holds its request, its rows go to the nearest rpm row and to the load column nearest their relative
     * request (plsolr_w, else the request less ambient). The cell takes
     * the highest of their duties (ldtvm) plus 8 %. With [throughKfldrl] the duty is first taken back
     * through the straight lines of the BIN's KFLDRL row. The ECU adds its I-limit terms in front of KFLDRL: without
     * [throughKfldrl] they come off there too, and what is left goes forward through the row again. Past the ends of the
     * row a percent stays a percent. A cell without such a row keeps the BIN's.
     */
    private fun steadyKfldimx(
        pair: LdrpidW4.Pair, xdf: RawXdf, bin: ByteArray, loads: List<Double>, throughKfldrl: Boolean
    ): List<List<Double>> {
        val imx = xdf.tables.single { it.name == "KFLDIMX" }
        val drl = xdf.tables.single { it.name == "KFLDRL" }
        val speeds = imx.y!!.values(bin).flatten()
        val drlSpeeds = drl.y!!.values(bin).flatten()
        val drlDuties = drl.x!!.values(bin).flatten()
        val drlRows = drl.z.values(bin)
        fun nearest(axis: List<Double>, value: Double) =
            axis.indexOf(axis.minWith(compareBy({ abs(it - value) }, { -it })))
        fun controllerDuty(rpm: Double, duty: Double): Double {
            val row = drlRows[nearest(drlSpeeds, rpm)]
            if (duty <= row.first()) return drlDuties.first()
            if (duty >= row.last()) return drlDuties.last()
            val i = (0 until row.size - 1).first { row[it + 1] > row[it] && duty >= row[it] && duty <= row[it + 1] }
            return drlDuties[i] + (drlDuties[i + 1] - drlDuties[i]) * (duty - row[i]) / (row[i + 1] - row[i])
        }

        fun dutyLess(rpm: Double, duty: Double, offset: Double): Double {
            val row = drlRows[nearest(drlSpeeds, rpm)]
            val past = if (duty < row.first()) duty - row.first() else if (duty > row.last()) duty - row.last() else 0.0
            val left = controllerDuty(rpm, duty) + past - offset
            if (left <= drlDuties.first()) return row.first() + left - drlDuties.first()
            if (left >= drlDuties.last()) return row.last() + left - drlDuties.last()
            val i = (0 until drlDuties.size - 1).first { drlDuties[it + 1] > drlDuties[it] && left <= drlDuties[it + 1] }
            return row[i] + (row[i + 1] - row[i]) * (left - drlDuties[i]) / (drlDuties[i + 1] - drlDuties[i])
        }

        val highest = HashMap<kotlin.Pair<Int, Int>, Double>()
        data class DutyRow(val sample: SteadyRequestOracle.Sample, val rpm: Double, val duty: Double,
            val ambient: Double, val tans: Double)
        var pull = 0
        val wot = pair.platform.logs.flatMap { path ->
            val lines = ReplayFixtures.file(path).readLines(Charsets.ISO_8859_1)
                .map { line -> line.split(',').map(String::trim) }
            val header = lines.indexOfFirst { "wdkba" in it && "nmot" in it }
            fun column(name: String) = lines[header].indexOf(name)
            val setpoint = column("plsol_w").takeIf { it >= 0 } ?: column("plsol")
            val columns = listOf("wdkba", "nmot", "ldtvm", "pvdks_w", "pus_w").map(::column) + setpoint
            val relative = column("plsolr_w")
            val tansCol = column("tans")
            val gearCol = column("gangi")
            val timeCol = column("TimeStamp")
            var last: DutyRow? = null
            var previousGear: Double? = null
            lines.drop(header + 1).mapNotNull { cells ->
                val values = columns.map { cells.getOrNull(it)?.toDoubleOrNull() }
                if (values.any { it == null }) return@mapNotNull null
                val (throttle, rpm, duty, pressure, ambient) = values.map { it!! }
                if (throttle < 80) last = null
                val request = values[5]!!
                if (throttle < 80 || request <= 0) return@mapNotNull null
                val load = cells.getOrNull(relative)?.toDoubleOrNull() ?: (request - ambient)
                val tans = cells.getOrNull(tansCol)?.toDoubleOrNull() ?: Double.NaN
                val gear = cells.getOrNull(gearCol)?.toDoubleOrNull()?.takeIf { it > 0 }
                val time = cells.getOrNull(timeCol)?.toDoubleOrNull()
                val previous = last
                val oldTime = previous?.sample?.time
                if (previous == null || previous.rpm - rpm > 400 ||
                    (gear != null && previousGear != null && gear != previousGear) ||
                    (time != null && oldTime != null && time < oldTime)
                ) pull++
                val sample = SteadyRequestOracle.Sample(pull, time, load, pressure > ambient && abs(request - pressure) <= 30)
                DutyRow(sample, rpm, duty, ambient, tans).also {
                    last = it
                    previousGear = gear
                }
            }
        }
        val held = SteadyRequestOracle.heldIndices(wot.map { it.sample })
        for (index in held) {
            val (sample, rpm, duty, ambient, tans) = wot[index]
            val cell = nearest(speeds, rpm) to nearest(loads, sample.request)
            val offset = me7IlimitOffset(xdf, bin, rpm, ambient, tans)
            val mapDuty = (if (throughKfldrl) controllerDuty(rpm, duty) - offset else dutyLess(rpm, duty, offset)).coerceIn(0.0, 100.0)
            highest[cell] = maxOf(highest[cell] ?: 0.0, mapDuty)
        }
        assertTrue(held.size >= 10, "the logs hold ${held.size} rows on their request, too few to tune from")
        val stockRows = imx.z.values(bin)
        return List(ROWS) { row ->
            List(IMX_COLS) { col -> highest[row to col]?.let { minOf(it * 1.08, 100.0) } ?: stockRows[row][col] }
        }
    }

    /** Hand-derived ME7 I-limit offset `KFLDIOPU(pus_w, rpm) + LDIATA(tans)` read directly from XDF + BIN. */
    private fun me7IlimitOffset(xdf: RawXdf, bin: ByteArray, rpm: Double, baroHpa: Double, tansC: Double): Double {
        val kfldiopu = xdf.tables.firstOrNull { it.name.equals("KFLDIOPU", ignoreCase = true) }
        val kfldiopuVal = if (kfldiopu != null && baroHpa.isFinite()) {
            val pressureAxis = kfldiopu.otherAxis(bin).values(bin).flatten()
            val baroForMap = if ((pressureAxis.maxOrNull() ?: 1000.0) < 650.0) baroHpa * 0.5 else baroHpa
            kfldiopu.at(bin, baroForMap, rpm)
        } else 0.0
        val ldiata = xdf.tables.firstOrNull { it.name.equals("LDIATA", ignoreCase = true) }
        val ldiataVal = if (ldiata != null && tansC.isFinite()) {
            val axis = ldiata.x!!.values(bin).flatten()
            val values = ldiata.z.values(bin).first()
            val clamped = tansC.coerceIn(axis.min(), axis.max())
            val i = axis.indexOfLast { it <= clamped }.coerceIn(0, axis.size - 2)
            val span = axis[i + 1] - axis[i]
            val f = if (span == 0.0) 0.0 else (clamped - axis[i]) / span
            values[i] + (values[i + 1] - values[i]) * f
        } else 0.0
        return kfldiopuVal + ldiataVal
    }

    /**
     * On a car set up as 5120 the same words decide how the logs are read: at KFLDIMX's own scale the logged
     * pressures are halved into the BIN's units, at SPL08LDUW's they are read as logged. So the choice has to read
     * the logs again, not only re-derive the tables: with SPL08LDUW's scale the result is the one of
     * `derive_ldrpid_w4.py`'s "551M stock MAP 5120 at SPL08LDUW scale".
     */
    @Test
    fun `on a 5120 car the chosen scale is also the scale the logs are read at`() {
        halvedCarAtSecondScale(duringReload = false)
    }

    @Test
    fun `on a 5120 car the scale chosen while the logs reload is the scale they are read at`() {
        halvedCarAtSecondScale(duringReload = true)
    }

    private fun halvedCarAtSecondScale(duringReload: Boolean) {
        val pair = LdrpidW4.me7Pair(HALVED_BIN, "551M stock MAP 5120")
        val expected = LdrpidW4.me7Pair(HALVED_BIN, "551M stock MAP 5120 at SPL08LDUW scale").expected
        val axisHpa = expected.newImxX.map { twoDecimals(it * 0.078126) }
        val gate = WorkGate()
        withSession(pair, dispatchers = GatedDispatchers(gate), carIs5120 = true) { open ->
            openView("KFLDIMX")
            if (duringReload) {
                gate.hold()
                onNodeWithTag("tool-logs-reload").performClick()
            }
            clickBoostOption("ldrpid-kfldimx-axis-choice-1")
            if (duringReload) gate.release()
            waitUntil(timeoutMillis = 120_000) { exists("ldrpid-kfldimx-x_cell_0_0") }
            waitForIdle()
            openView("Measured")
            for (edit in expected.edits) editCell("ldrpid-nonlinear-cell-${edit.row}-${edit.col}", edit.text)
            openView("KFLDIMX")
            assertEquals(axisHpa, texts("ldrpid-kfldimx-x_cell_0_", IMX_COLS), "load axis at SPL08LDUW's scale")
            assertEquals("Written", with(LdrpidW4Interactions) { write("KFLDIMX") }, "KFLDIMX write status")
            val written = open.bytes()
            assertEquals(expected.newImxX, words(written, pair.platform.imxX, IMX_COLS), "x words written")
            for (word in expected.literalImx) {
                val actualWord = words(written, pair.platform.imxZ + 2 * (word.row * IMX_COLS), IMX_COLS)[word.col]
                assertEquals(word.word, actualWord, "KFLDIMX z row ${word.row} column ${word.col}")
            }
        }
    }

    /**
     * PID gains rereads the logs in the selected KFLDIMX pressure unit. The chart shows physical pressure
     * with either selection, from the raw log means of pvdks_w - pus_w at the nearest KFLDRL speed.
     */
    @Test
    fun `PID gains reads the logs at the chosen KFLDIMX scale`() {
        val pair = LdrpidW4.me7Pair(HALVED_BIN, "551M stock MAP 5120")
        val pidGains = AtomicReference<PidGainsViewModel>()
        val observePidGains = module {
            scope<CarScopeOwner> {
                factory { (context: CarContext) ->
                    PidGainsViewModel(session = get { parametersOf(context) }).also(pidGains::set)
                }
            }
        }
        withSession(pair, carIs5120 = true, extraModules = listOf(observePidGains)) { open ->
            val xdf = RawXdf(ReplayFixtures.file(pair.platform.xdf))
            val speeds = xdf.tables.single { it.name == "KFLDRL" }.y!!.values(open.bytes()).flatten()
            val logged = pair.platform.logs.map(ReplayFixtures::file).flatMap { log ->
                val lines = log.readLines(Charsets.ISO_8859_1).map { line -> line.split(',').map(String::trim) }
                val header = lines.indexOfFirst { "wdkba" in it && "nmot" in it }
                val setpoint = lines[header].indexOf("plsol_w").takeIf { it >= 0 } ?: lines[header].indexOf("plsol")
                val columns = listOf("wdkba", "nmot", "pvdks_w", "pus_w").map(lines[header]::indexOf) + setpoint
                lines.drop(header + 1).mapNotNull { cells ->
                    val values = columns.map { cells.getOrNull(it)?.toDoubleOrNull() ?: return@mapNotNull null }
                    val (throttle, rpm, pressure, ambient, request) = values
                    if (throttle < 80 || request <= 0) return@mapNotNull null
                    speeds.indexOf(speeds.minWith(compareBy({ abs(it - rpm) }, { -it }))) to pressure - ambient
                }
            }.groupBy({ it.first }, { it.second }).toSortedMap()

            fun loggedOnPidGains(unit: Double): List<kotlin.Pair<Double, Double>> {
                openView("PID gains")
                waitUntil("PID gains reads tracking in pressure unit $unit", timeoutMillis = 120_000) {
                    val state = pidGains.get()?.uiState?.value ?: return@waitUntil false
                    !state.showProgress && state.tracking.isNotEmpty() && state.tracking.all { it.pressureUnit == unit }
                }
                waitUntil(timeoutMillis = 120_000) { exists("ldrpid-pid-chart") }
                waitForIdle()
                return onNode(
                    SemanticsMatcher.keyIsDefined(ChartSeriesKey) and hasTestTag("ldrpid-pid-chart"),
                    useUnmergedTree = true
                ).fetchSemanticsNode().config[ChartSeriesKey].single { it.name == "Logged" }.points
            }

            fun assertMeans(points: List<kotlin.Pair<Double, Double>>, what: String) {
                assertEquals(logged.keys.map { speeds[it] }, points.map { it.first }, "$what: the speeds drawn")
                logged.values.zip(points).forEach { (rows, point) ->
                    // 1 hPa = 0.0145038 psi.
                    assertEquals(rows.average() * 0.0145038, point.second, 0.001, "$what at ${point.first} rpm")
                }
            }

            assertMeans(loggedOnPidGains(0.5), "at KFLDIMX's own scale")
            openView("KFLDIMX")
            clickBoostOption("ldrpid-kfldimx-axis-choice-1")
            assertMeans(loggedOnPidGains(1.0), "at SPL08LDUW's scale")
        }
    }

    private fun ComposeUiTest.clickBoostOption(tag: String) {
        val opened = !exists(tag)
        if (opened) {
            onNodeWithTag("ldrpid-options-toggle").performClick()
            waitForIdle()
        }
        onNodeWithTag(tag, useUnmergedTree = true).performClick()
        waitForIdle()
        if (opened) {
            onNodeWithTag("ldrpid-options-toggle").performClick()
            waitForIdle()
        }
    }

    private fun twoDecimals(value: Double): String =
        DecimalFormat("0.00", java.text.DecimalFormatSymbols(java.util.Locale.ROOT)).format(value)

    /** [count] little-endian words at [at]. */
    private fun words(image: ByteArray, at: Int, count: Int): List<Int> =
        List(count) { (image[at + 2 * it].toInt() and 0xFF) or ((image[at + 2 * it + 1].toInt() and 0xFF) shl 8) }

    private fun withSession(
        pair: LdrpidW4.Pair,
        file: (String) -> File = ReplayFixtures::file,
        dispatchers: DispatcherProvider = AppDispatchers,
        carIs5120: Boolean = false,
        extraModules: List<Module> = emptyList(),
        logPaths: List<String> = pair.platform.logs,
        body: ComposeUiTest.(ReplaySession) -> Unit
    ) {
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            val xdf = file(pair.platform.xdf)
            session = DraftSessions.open(xdf, file(pair.bin), family = pair.platform.ecu, dispatchers = dispatchers)
            if (extraModules.isNotEmpty()) session.fixture.koin.loadModules(extraModules, allowOverride = true)
            assertTrue(session.xdfLoaded, "the app must load ${xdf.name}")
            applyProfile(pair)
            if (carIs5120) session.fixture.settings.setHack5120(true)
            val directory = LdrpidW4Interactions.logDirectory(logPaths.map(file)).also { logs = it }
            val chooser = FakeFileChooser()
            runReplayUiTest(size = WINDOW, testTimeout = 15.minutes) {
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
            }
        }
    }

    private companion object {
        const val HALVED_BIN = "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin"
        val WINDOW = Size(2200f, 1500f)
        const val NOTICE = "ldrpid-kfldimx-axis-notice"
    }
}
