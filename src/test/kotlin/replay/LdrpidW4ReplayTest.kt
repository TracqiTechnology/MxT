package replay

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.unit.dp
import data.preferences.MapPreference
import data.preferences.kfldimx.KfldimxPreferences
import data.preferences.kfldrl.KfldrlPreferences
import data.preferences.ldrpid.LdrpidPreferences
import org.junit.jupiter.api.Tag
import replay.ComposeInteractions.editCell
import replay.LdrpidW4.DRL_COLS
import replay.LdrpidW4.DUTY_FACTOR
import replay.LdrpidW4.HPA_PER_PSI
import replay.LdrpidW4.IMX_COLS
import replay.LdrpidW4.ROWS
import replay.LdrpidW4Interactions.applyProfile
import replay.LdrpidW4Interactions.awaitCleared
import replay.LdrpidW4Interactions.cells
import replay.LdrpidW4Interactions.exists
import replay.LdrpidW4Interactions.loadLogs
import replay.LdrpidW4Interactions.openLdrpid
import replay.LdrpidW4Interactions.openTab
import replay.LdrpidW4Interactions.refusedWrite
import replay.LdrpidW4Interactions.showApp
import replay.LdrpidW4Interactions.textUnder
import replay.LdrpidW4Interactions.texts
import replay.LdrpidW4Interactions.write
import support.GlobalTestStateSnapshot
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import java.nio.file.Files
import java.text.DecimalFormat
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Workflow 4, LDRPID, as a tuner runs it: load a directory of WOT logs, fix an outlier in the
 * measured boost, write KFLDRL, load again, write KFLDIMX, write both once more and reopen the
 * BIN. Expected values and their derivations are in [LdrpidW4].
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class LdrpidW4ReplayTest {

    @Test
    fun `LDRPID session on the 551M - load, fix, write KFLDRL and KFLDIMX, reopen`() {
        sessions(LdrpidW4.me7Pairs()) { ReplayFixtures.file(it) }
    }

    @Test
    @RequiresPrivateTestData
    fun `LDRPID session on the 404E - load, fix, write KFLDRL and KFLDIMX, reopen`() {
        sessions(LdrpidW4.med17Pairs()) { PrivateTestData.file(it) }
    }

    @Test
    @RequiresPrivateTestData
    fun `LDRPID refusals in the app's window leave both reasons and the boost tables readable`() {
        val pair = LdrpidW4.med17Pairs().first()
        val globalState = GlobalTestStateSnapshot.capture()
        val lastDirectory = LdrpidPreferences.lastDirectory
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            session = DraftSessions.open(PrivateTestData.file(pair.platform.xdf), PrivateTestData.file(pair.bin), family = pair.platform.ecu)
            applyProfile(pair)
            val directory = LdrpidW4Interactions.logDirectory(pair.platform.logs.map(PrivateTestData::file))
                .also { logs = it }
            LdrpidPreferences.lastDirectory = ""
            val chooser = FakeFileChooser()
            runSkikoComposeUiTest(size = APP_WINDOW, testTimeout = 5.minutes) {
                showApp(chooser, mutableStateOf(0))
                openLdrpid()
                loadLogs(chooser, directory, pair.platform.loadButton)
                refusedWrite("KFLDRL")
                refusedWrite("KFLDIMX")
                for (map in listOf("kfldrl", "kfldimx")) {
                    val tag = "ldrpid-$map-write-status"
                    assertEquals(LdrpidW4.NOTHING_TO_WRITE, textUnder(tag), "$map status")
                    val bounds = onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot()
                    assertTrue(
                        bounds.right - bounds.left >= 300.dp && bounds.bottom - bounds.top <= 80.dp &&
                            bounds.bottom <= APP_WINDOW.height.dp,
                        "the $map reason must be readable in a ${APP_WINDOW.width} x ${APP_WINDOW.height} window, " +
                            "it is drawn at $bounds"
                    )
                }
                val lastRow = "ldrpid-nonlinear-cell-${ROWS - 1}-0"
                assertTrue(exists(lastRow), "the boost tables must stay on screen under the two reasons")
                onNodeWithTag(lastRow, useUnmergedTree = true).assertIsDisplayed()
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

    // Plain tests over the BINs in scope (not a factory): scripts/verify-test-catches-bug
    // matches results by method name.
    private fun sessions(pairs: List<LdrpidW4.Pair>, file: (String) -> File) {
        val failures = pairs.mapNotNull { pair ->
            val started = System.currentTimeMillis()
            val failure = runCatching { session(pair, file) }.exceptionOrNull()
            println("$pair: ${(System.currentTimeMillis() - started) / 1000} s")
            failure?.let { pair to it }
        }
        if (failures.isNotEmpty()) {
            throw AssertionError(
                failures.joinToString("\n") { (pair, cause) -> "$pair: ${cause.message}" }, failures.first().second
            )
        }
    }

    private fun session(pair: LdrpidW4.Pair, file: (String) -> File) {
        val expected = pair.expected
        val globalState = GlobalTestStateSnapshot.capture()
        val lastDirectory = LdrpidPreferences.lastDirectory
        val snapshots = Files.createTempDirectory("mxt-w4").toFile()
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            val xdf = file(pair.platform.xdf)
            var open = DraftSessions.open(xdf, file(pair.bin), family = pair.platform.ecu).also { session = it }
            assertTrue(open.xdfLoaded, "the app must load ${xdf.name}")
            applyProfile(pair)
            assertSelectedMaps(pair)
            val stock = open.bytes()
            assertStockWords(pair, stock)

            val directory = LdrpidW4Interactions.logDirectory(pair.platform.logs.map(file)).also { logs = it }
            LdrpidPreferences.lastDirectory = ""
            val chooser = FakeFileChooser()
            val generation = mutableStateOf(0)
            val button = pair.platform.loadButton

            runSkikoComposeUiTest(size = WINDOW, testTimeout = 15.minutes) {
                showApp(chooser, generation)
                openLdrpid()

                // ── 1. Load the logs ──
                loadLogs(chooser, directory, button)
                assertBoostTables("as loaded", pair, expected.computed, edited = false)
                assertKeptNotes("as loaded", pair, expected.computed)
                if (expected.computed.isEmpty()) {
                    assertEquals(LdrpidW4.NOTHING_TO_WRITE, refusedWrite("KFLDRL"), "KFLDRL status with no usable row")
                    assertEquals(LdrpidW4.NOTHING_TO_WRITE, refusedWrite("KFLDIMX"), "KFLDIMX status with no usable row")
                    assertTrue(stock.contentEquals(open.bytes()), "a refused write must leave the BIN byte-identical")
                }

                // ── 2. Fix the outlier ──
                applyEdits(pair)
                for (map in listOf("kfldrl", "kfldimx")) {
                    assertTrue(
                        expected.computed.isNotEmpty() || !exists("ldrpid-$map-write-status"),
                        "the $map refusal must go once the fix makes a row writable, " +
                            "it still reads: ${textUnder("ldrpid-$map-write-status")}"
                    )
                }
                val computed = expected.computedAfterEdit
                val boost = assertBoostTables("after the edit", pair, computed, edited = true)
                assertKeptNotes("after the edit", pair, computed)

                // ── 3. Write KFLDRL ──
                openTab("KFLDRL")
                val drlShown = assertShownKfldrl("KFLDRL after the edit", pair, boost, computed, stock)
                assertEquals("Written", write("KFLDRL"), "KFLDRL write status")
                val afterDrl = open.bytes()
                assertWrittenKfldrl("KFLDRL write", pair, boost, drlShown, computed, stock, afterDrl)
                assertOnlyChanged("KFLDRL write", stock, afterDrl, drlBytes(pair))
                open.awaitShownMatchesDisk()
                awaitCleared()

                // ── 4. Load again on the written BIN: rows kept from it show the written words ──
                loadLogs(chooser, directory, button)
                openTab("KFLDRL")
                assertSameOrFromBin(
                    "KFLDRL reloaded", kfldrlCells(), drlShown, expected.computed, wordsAt(afterDrl, pair.platform.drlZ, DRL_COLS)
                )
                openTab("Boost tables")
                applyEdits(pair)
                openTab("KFLDRL")
                assertGrid("KFLDRL reloaded and fixed again", drlShown, kfldrlCells())

                // ── 5. Write KFLDIMX ──
                openTab("KFLDIMX")
                val imxShown = assertShownKfldimx("KFLDIMX after the edit", pair, boost, computed)
                assertEquals("Written", write("KFLDIMX"), "KFLDIMX write status")
                val afterImx = open.bytes()
                assertWrittenKfldimx("KFLDIMX write", pair, imxShown, computed, afterImx)
                assertOnlyChanged("KFLDIMX write", afterDrl, afterImx, imxBytes(pair))
                open.awaitShownMatchesDisk()
                awaitCleared()

                // ── 6. The same logs and fix on the written BIN write the same bytes ──
                loadLogs(chooser, directory, button)
                applyEdits(pair)
                openTab("KFLDRL")
                assertGrid("KFLDRL before writing again", drlShown, kfldrlCells())
                assertEquals("Written", write("KFLDRL"), "second KFLDRL write status")
                assertUnchanged("writing KFLDRL again", afterImx, open.bytes())
                openTab("KFLDIMX")
                assertEquals(imxAxisTexts(pair), kfldimxAxis(), "KFLDIMX load axis before writing again")
                assertSameOrFromBin(
                    "KFLDIMX before writing again", kfldimxCells(), imxShown, computed,
                    wordsAt(afterImx, pair.platform.imxZ, IMX_COLS)
                )
                mainClock.advanceTimeBy(4_000) // the first success line times out
                assertEquals("Written", write("KFLDIMX"), "second KFLDIMX write status")
                assertUnchanged("writing KFLDIMX again", afterImx, open.bytes())
                open.awaitShownMatchesDisk()

                // ── 7a. The same car after a restart: its draft is open again and shows what was written ──
                val drafted = open.bytes()
                DraftSessions.reopenSameCar(open)
                applyProfile(pair)
                generation.value++
                waitForIdle()
                openLdrpid()
                loadLogs(chooser, directory, button)
                assertKeptNotes("reopened (same car)", pair, expected.computed)
                openTab("KFLDRL")
                assertSameOrFromBin(
                    "KFLDRL reopened (same car)", kfldrlCells(), drlShown, expected.computed, wordsAt(drafted, pair.platform.drlZ, DRL_COLS)
                )
                openTab("KFLDIMX")
                assertSameOrFromBin(
                    "KFLDIMX reopened (same car)", kfldimxCells(), imxShown, expected.computed, wordsAt(drafted, pair.platform.imxZ, IMX_COLS)
                )
                assertUnchanged("reopening the car", drafted, open.bytes())

                // ── 7. Reopen the written BIN in a fresh session ──
                val image = open.bytes()
                val copy = File(snapshots, "written-${File(pair.bin).name}").apply { writeBytes(image) }
                open.close()
                open = DraftSessions.open(xdf, copy, family = pair.platform.ecu).also { session = it }
                applyProfile(pair)
                generation.value++
                waitForIdle()
                openLdrpid()
                loadLogs(chooser, directory, button)
                assertKeptNotes("reopened", pair, expected.computed)
                openTab("KFLDRL")
                assertSameOrFromBin(
                    "KFLDRL reopened", kfldrlCells(), drlShown, expected.computed, wordsAt(image, pair.platform.drlZ, DRL_COLS)
                )
                openTab("KFLDIMX")
                assertEquals(imxAxisTexts(pair), kfldimxAxis(), "KFLDIMX load axis reopened")
                assertSameOrFromBin(
                    "KFLDIMX reopened", kfldimxCells(), imxShown, expected.computed, wordsAt(image, pair.platform.imxZ, IMX_COLS)
                )
                assertUnchanged("reopening", image, open.bytes())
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

    private fun ComposeUiTest.applyEdits(pair: LdrpidW4.Pair) {
        openTab("Boost tables")
        for (edit in pair.expected.edits) editCell("ldrpid-nonlinear-cell-${edit.row}-${edit.col}", edit.text)
    }

    // ── the Boost Tables tab ──────────────────────────────────────────────

    /** The two boost tables as shown, psi. */
    private class Boost(val nonLinear: List<List<Double>>, val linear: List<List<Double>>)

    private fun ComposeUiTest.assertBoostTables(
        what: String,
        pair: LdrpidW4.Pair,
        computed: List<Int>,
        edited: Boolean
    ): Boost {
        val expected = pair.expected
        val tv = tvAxis(pair)
        for (table in listOf("ldrpid-nonlinear", "ldrpid-linear")) {
            assertEquals(tv.map(::cell), texts("$table-x-", DRL_COLS), "$what: $table duty axis")
            assertEquals(expected.rpm.map { it.toString() }, texts("$table-y-", ROWS), "$what: $table rpm axis")
        }
        val nonLinear = cells("ldrpid-nonlinear", ROWS, DRL_COLS)
        val edits = if (edited) expected.edits.associate { (it.row to it.col) to it.text } else emptyMap()
        val wrong = expected.measured.mapNotNull { measured ->
            val want = edits[measured.row to measured.col] ?: measured.shown
            val shown = nonLinear[measured.row][measured.col]
            if (shown == want) null
            else "(${measured.row},${measured.col}) ${expected.rpm[measured.row]} rpm / ${tv[measured.col]} %: " +
                "shows $shown, the log rows give $want psi"
        }
        assertNone("$what: measured non-linear boost", wrong)

        val linear = cells("ldrpid-linear", ROWS, DRL_COLS)
        val offLine = computed.flatMap { row ->
            val first = linear[row].first().toDouble()
            val last = linear[row].last().toDouble()
            // A measured end of the row is an end of its line.
            val ends = listOf(0 to first, DRL_COLS - 1 to last).mapNotNull { (col, value) ->
                val text = edits[row to col] ?: expected.measured.find { it.row == row && it.col == col }?.shown
                if (text == null || text.toDouble() == value) null
                else "row $row: the line ends at $value psi although $text psi was measured at ${tv[col]} %"
            }
            ends + (0 until DRL_COLS).mapNotNull { col ->
                val want = lineAt(first, last, tv, col)
                val shown = linear[row][col].toDouble()
                if (abs(shown - want) <= SHOWN_TOLERANCE) null
                else "row $row (${expected.rpm[row]} rpm) at ${tv[col]} % duty: shows $shown psi, " +
                    "the line from $first to $last psi is at ${"%.3f".format(want)}"
            }
        }
        assertNone("$what: linear boost", offLine)

        expected.lineStartBelowHpa?.takeIf { computed.isNotEmpty() }?.let { limit ->
            val start = computed.minOf { linear[it].first().toDouble() * HPA_PER_PSI }
            assertTrue(start < limit, "$what: the lowest line starts at $start hPa; the load axis was derived for < $limit")
        }
        return Boost(nonLinear.map { row -> row.map(String::toDouble) }, linear.map { row -> row.map(String::toDouble) })
    }

    private fun ComposeUiTest.assertKeptNotes(what: String, pair: LdrpidW4.Pair, computed: List<Int>) {
        val expected = pair.expected
        fun note(reason: String, rows: List<Int>): String? =
            if (rows.isEmpty()) null else "$reason: ${rows.joinToString(", ") { expected.rpm[it].toString() }} rpm"
        val notRising = (expected.computed + expected.notRising - computed.toSet()).sorted()
        assertEquals(
            note(LdrpidW4.NOT_RISING_NOTE, notRising), textUnder("ldrpid-kept-not-rising"),
            "$what: rows kept because boost does not rise"
        )
        assertEquals(
            note(LdrpidW4.NO_DATA_NOTE, expected.noData), textUnder("ldrpid-kept-no-data"),
            "$what: rows kept for lack of data"
        )
    }

    // ── KFLDRL ────────────────────────────────────────────────────────────

    private fun ComposeUiTest.kfldrlCells() = cells("ldrpid-kfldrl", ROWS, DRL_COLS)

    /**
     * The duty range (%) in which KFLDRL[row][col] must lie: between the two points of the
     * measured curve whose boost brackets the line's pressure at that breakpoint.
     */
    private fun dutyBracket(pair: LdrpidW4.Pair, boost: Boost, row: Int, col: Int): ClosedFloatingPointRange<Double> {
        val tv = tvAxis(pair)
        val curve = boost.nonLinear[row]
        val target = lineAt(boost.linear[row].first(), boost.linear[row].last(), tv, col)
        val below = curve.indices.lastOrNull { curve[it] < target - SHOWN_TOLERANCE } ?: 0
        val above = curve.indices.firstOrNull { curve[it] > target + SHOWN_TOLERANCE } ?: curve.lastIndex
        return tv[below]..tv[above]
    }

    private fun ComposeUiTest.assertShownKfldrl(
        what: String,
        pair: LdrpidW4.Pair,
        boost: Boost,
        computed: List<Int>,
        bin: ByteArray
    ): List<List<String>> {
        val tv = tvAxis(pair)
        val shown = kfldrlCells()
        val stored = wordsAt(bin, pair.platform.drlZ, DRL_COLS)
        val wrong = (0 until ROWS).flatMap { row ->
            if (row !in computed) {
                (0 until DRL_COLS).mapNotNull { col ->
                    val want = cell(stored[row][col] * DUTY_FACTOR)
                    if (shown[row][col] == want) null else "kept row $row col $col: shows ${shown[row][col]}, the BIN holds $want %"
                }
            } else {
                val duty = shown[row].map(String::toDouble)
                val ends = listOfNotNull(
                    "row $row: 0 % duty must stay 0, shows ${duty.first()}".takeIf { duty.first() != 0.0 },
                    "row $row: the last breakpoint must stay ${tv.last()} %, shows ${duty.last()}"
                        .takeIf { duty.last() != tv.last() },
                    "row $row falls with boost: $duty".takeIf { duty.zipWithNext().any { (a, b) -> b < a } }
                )
                ends + (1 until DRL_COLS - 1).mapNotNull { col ->
                    val range = dutyBracket(pair, boost, row, col)
                    if (duty[col] >= range.start - SHOWN_TOLERANCE && duty[col] <= range.endInclusive + SHOWN_TOLERANCE) null
                    else "row $row col $col: shows ${duty[col]} %, the measured curve reaches the line's boost within $range %"
                }
            }
        }
        assertNone(what, wrong)
        return shown
    }

    private fun assertWrittenKfldrl(
        what: String,
        pair: LdrpidW4.Pair,
        boost: Boost,
        shown: List<List<String>>,
        computed: List<Int>,
        stock: ByteArray,
        after: ByteArray
    ) {
        val written = wordsAt(after, pair.platform.drlZ, DRL_COLS)
        val before = wordsAt(stock, pair.platform.drlZ, DRL_COLS)
        val tvWords = pair.expected.tvWords
        val wrong = (0 until ROWS).flatMap { row ->
            if (row !in computed) {
                listOfNotNull(
                    "kept row $row holds ${written[row]}, stock ${before[row]}".takeIf { written[row] != before[row] }
                )
            } else {
                val ends = listOfNotNull(
                    "row $row word 0 is ${written[row].first()}".takeIf { written[row].first() != 0 },
                    "row $row last word is ${written[row].last()}, the axis ends at ${tvWords.last()}"
                        .takeIf { written[row].last() != tvWords.last() }
                )
                ends + (0 until DRL_COLS).mapNotNull { col -> wordShownAs(row, col, written[row][col], shown[row][col]) }
            }
        }
        assertNone("$what: words on disk", wrong)
        assertTrue(computed.any { written[it] != before[it] }, "$what changed no computed row")
    }

    // ── KFLDIMX ───────────────────────────────────────────────────────────

    private fun ComposeUiTest.kfldimxCells() = cells("ldrpid-kfldimx", ROWS, IMX_COLS)

    private fun ComposeUiTest.kfldimxAxis() = texts("ldrpid-kfldimx-x_cell_0_", IMX_COLS)

    private fun imxAxisTexts(pair: LdrpidW4.Pair): List<String> =
        // #187: a zero breakpoint reads "0.00", the old "#.00" pattern showed it as ".00".
        pair.expected.newImxX.map { DecimalFormat("0.00").format(it * pair.platform.imxXFactor) }

    private fun ComposeUiTest.assertShownKfldimx(
        what: String,
        pair: LdrpidW4.Pair,
        boost: Boost,
        computed: List<Int>
    ): List<List<String>> {
        val expected = pair.expected
        val x = expected.newImxX.map { it * pair.platform.imxXFactor }
        assertEquals(imxAxisTexts(pair), kfldimxAxis(), "$what: load axis (hPa)")
        assertEquals(x.map(::cell), texts("ldrpid-kfldimx-x-", IMX_COLS), "$what: table load axis")
        assertEquals(expected.rpm.map { it.toString() }, texts("ldrpid-kfldimx-y-", ROWS), "$what: rpm axis")
        val shown = kfldimxCells()
        val lastDuty = tvAxis(pair).last()
        var onLine = 0
        val wrong = (0 until ROWS).flatMap { row ->
            (0 until IMX_COLS).mapNotNull { col ->
                val duty = shown[row][col].toDouble()
                if (row !in computed) {
                    val word = expected.keptImx.getValue(row)[col]
                    return@mapNotNull wordShownAs(row, col, word, shown[row][col])
                        ?.let { "kept row $row col $col: shows $duty %, the BIN's row at ${x[col]} hPa is ${word * DUTY_FACTOR}" }
                }
                expected.literalImx.find { it.row == row && it.col == col }?.let { literal ->
                    if (abs(duty - literal.word * DUTY_FACTOR) > SHOWN_TOLERANCE) {
                        return@mapNotNull "row $row col $col: shows $duty %, the log rows give ${literal.word * DUTY_FACTOR}"
                    }
                }
                // The line read backwards, with the room the two shown decimals of its ends leave.
                val starts = listOf(-0.005, 0.005).map { (boost.linear[row].first() + it) * HPA_PER_PSI }
                val ends = listOf(-0.005, 0.005).map { (boost.linear[row].last() + it) * HPA_PER_PSI }
                if (x[col] <= starts.max() || x[col] >= ends.min()) return@mapNotNull null
                val duties = starts.flatMap { a -> ends.map { b -> lastDuty * (x[col] - a) / (b - a) } }
                onLine++
                if (duty >= duties.min() - SHOWN_TOLERANCE && duty <= duties.max() + SHOWN_TOLERANCE) null
                else "row $row (${expected.rpm[row]} rpm) at ${x[col]} hPa: shows $duty %, the linearized loop needs " +
                    "${"%.3f".format((duties.min() + duties.max()) / 2)}"
            }
        }
        assertNone(what, wrong)
        assertTrue(onLine >= computed.size, "$what: only $onLine computed cells lie on their row's line")
        return shown
    }

    private fun assertWrittenKfldimx(
        what: String,
        pair: LdrpidW4.Pair,
        shown: List<List<String>>,
        computed: List<Int>,
        after: ByteArray
    ) {
        val expected = pair.expected
        assertEquals(
            expected.newImxX, List(IMX_COLS) { u16(after, pair.platform.imxX + it * 2) }, "$what: load axis words"
        )
        val written = wordsAt(after, pair.platform.imxZ, IMX_COLS)
        val wrong = (0 until ROWS).flatMap { row ->
            if (row !in computed) {
                listOfNotNull(
                    "kept row $row holds ${written[row]}, the stock row at the new breakpoints is ${expected.keptImx[row]}"
                        .takeIf { written[row] != expected.keptImx[row] }
                )
            } else {
                val literals = expected.literalImx.filter { it.row == row }.mapNotNull { literal ->
                    // One count of room: the screen carries the boost in psi and the axis in hPa.
                    val word = written[row][literal.col]
                    "row $row col ${literal.col} holds $word, the log rows give ${literal.word}"
                        .takeIf { abs(word - literal.word) > 1 }
                }
                literals + (0 until IMX_COLS).mapNotNull { col -> wordShownAs(row, col, written[row][col], shown[row][col]) }
            }
        }
        assertNone("$what: words on disk", wrong)
    }

    // ── bytes ─────────────────────────────────────────────────────────────

    private fun u16(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xff) or ((bytes[at + 1].toInt() and 0xff) shl 8)

    private fun wordsAt(bytes: ByteArray, at: Int, cols: Int): List<List<Int>> =
        List(ROWS) { row -> List(cols) { col -> u16(bytes, at + (row * cols + col) * 2) } }

    private fun drlBytes(pair: LdrpidW4.Pair) = listOf(pair.platform.drlZ until pair.platform.drlZ + ROWS * DRL_COLS * 2)

    private fun imxBytes(pair: LdrpidW4.Pair) = listOf(
        pair.platform.imxZ until pair.platform.imxZ + ROWS * IMX_COLS * 2,
        pair.platform.imxX until pair.platform.imxX + IMX_COLS * 2
    )

    private fun assertOnlyChanged(what: String, before: ByteArray, after: ByteArray, allowed: List<IntRange>) {
        val outside = ReplayOracles.changedOffsets(before, after).filter { at -> allowed.none { at in it } }
        assertTrue(
            outside.isEmpty(),
            "$what changed ${outside.size} bytes outside its own table, first at " +
                outside.take(5).joinToString { "0x" + it.toString(16) }
        )
    }

    private fun assertUnchanged(what: String, before: ByteArray, after: ByteArray) {
        val changed = ReplayOracles.changedOffsets(before, after)
        assertTrue(
            changed.isEmpty(),
            "$what changed ${changed.size} bytes, first at " + changed.take(5).joinToString { "0x" + it.toString(16) }
        )
    }

    private fun assertStockWords(pair: LdrpidW4.Pair, bytes: ByteArray) {
        val expected = pair.expected
        val platform = pair.platform
        assertEquals(expected.stockDrl, wordsAt(bytes, platform.drlZ, DRL_COLS), "stock KFLDRL words")
        assertEquals(expected.tvWords, List(DRL_COLS) { u16(bytes, platform.drlX + it * 2) }, "KFLDRL duty axis words")
        assertEquals(expected.stockImx, wordsAt(bytes, platform.imxZ, IMX_COLS), "stock KFLDIMX words")
        assertEquals(expected.stockImxX, List(IMX_COLS) { u16(bytes, platform.imxX + it * 2) }, "KFLDIMX load axis words")
        assertEquals(expected.rpm.map { it * 4 }, List(ROWS) { u16(bytes, platform.rpmAxis + it * 2) }, "rpm axis words")
    }

    /** The profile selects the maps the literals were derived for. */
    private fun assertSelectedMaps(pair: LdrpidW4.Pair) {
        val platform = pair.platform
        fun addresses(preference: MapPreference): List<Int?> {
            val definition = preference.getSelectedMap()?.first
            return listOf(definition?.zAxis?.address, definition?.xAxis?.address, definition?.yAxis?.address)
        }
        assertEquals(listOf(platform.drlZ, platform.drlX, platform.rpmAxis), addresses(KfldrlPreferences), "KFLDRL")
        assertEquals(listOf(platform.imxZ, platform.imxX, platform.rpmAxis), addresses(KfldimxPreferences), "KFLDIMX")
    }

    // ── what the screen should write ──────────────────────────────────────

    private fun tvAxis(pair: LdrpidW4.Pair) = pair.expected.tvWords.map { it * DUTY_FACTOR }

    /** The pressure at breakpoint [col] of the straight line from [first] (first breakpoint) to [last]. */
    private fun lineAt(first: Double, last: Double, tv: List<Double>, col: Int) =
        first + (last - first) * (tv[col] - tv.first()) / (tv.last() - tv.first())

    /** A table cell: at most two decimals. */
    private fun cell(value: Double): String = DecimalFormat("#.##").format(value)

    /** The writer drops what the word cannot hold, and the table shows two decimals. */
    private fun wordShownAs(row: Int, col: Int, word: Int, shown: String): String? =
        "row $row col $col: word $word is ${word * DUTY_FACTOR} %, the screen showed $shown"
            .takeIf { abs(word * DUTY_FACTOR - shown.toDouble()) > SHOWN_TOLERANCE }

    private fun assertGrid(what: String, expected: List<List<String>>, actual: List<List<String>>) {
        assertNone(what, expected.indices.flatMap { r ->
            expected[r].indices.mapNotNull { c ->
                "($r,$c) shows ${actual[r][c]}, expected ${expected[r][c]}".takeIf { expected[r][c] != actual[r][c] }
            }
        })
    }

    /** Computed rows come out of the logs as before; every other row is what the BIN now holds. */
    private fun assertSameOrFromBin(
        what: String,
        actual: List<List<String>>,
        before: List<List<String>>,
        computed: List<Int>,
        stored: List<List<Int>>
    ) {
        assertGrid(what, List(ROWS) { row ->
            if (row in computed) before[row] else stored[row].map { cell(it * DUTY_FACTOR) }
        }, actual)
    }

    private fun assertNone(what: String, problems: List<String>) {
        assertTrue(
            problems.isEmpty(),
            "$what (${problems.size}):\n${problems.take(8).joinToString("\n")}"
        )
    }

    private companion object {
        val WINDOW = Size(2200f, 1500f)

        /** The size Main.kt opens the window at. */
        val APP_WINDOW = Size(1480f, 1080f)

        /** Half of the second decimal from each of the two values compared. */
        const val SHOWN_TOLERANCE = 0.0101
    }
}
