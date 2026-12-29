package replay

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import data.model.EcuPlatform
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.ComposeInteractions.editCell
import replay.ComposeInteractions.pasteBlock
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
import replay.LdrpidW4Interactions.refusedWrite
import replay.LdrpidW4Interactions.writeStatus
import replay.LdrpidW4Interactions.showApp
import replay.LdrpidW4Interactions.textUnder
import replay.LdrpidW4Interactions.texts
import replay.LdrpidW4Interactions.write
import ui.screens.axisrescaler.InMemoryClipboard
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import java.nio.file.Files
import java.text.DecimalFormat
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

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
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            session = DraftSessions.open(PrivateTestData.file(pair.platform.xdf), PrivateTestData.file(pair.bin), family = pair.platform.ecu)
            applyProfile(pair)
            val directory = LdrpidW4Interactions.logDirectory(pair.platform.logs.map(PrivateTestData::file))
                .also { logs = it }
            val chooser = FakeFileChooser()
            runReplayUiTest(size = APP_WINDOW, testTimeout = 5.minutes) {
                showApp(chooser, mutableStateOf(0))
                openLdrpid()
                loadLogs(chooser, directory, pair.platform.loadButton)
                refusedWrite("KFLDRL")
                refusedWrite("KFLDIMX")
                assertEquals(LdrpidW4.NOTHING_TO_WRITE, writeStatus(), "the band's status")
                val bounds = onNodeWithText(LdrpidW4.NOTHING_TO_WRITE, useUnmergedTree = true).getUnclippedBoundsInRoot()
                assertTrue(
                    bounds.right - bounds.left >= 300.dp && bounds.bottom - bounds.top <= 80.dp &&
                        bounds.bottom <= APP_WINDOW.height.dp,
                    "the reason must be readable in a ${APP_WINDOW.width} x ${APP_WINDOW.height} window, " +
                        "it is drawn at $bounds"
                )
                val lastRow = "ldrpid-nonlinear-cell-${ROWS - 1}-0"
                assertTrue(exists(lastRow), "the boost tables must stay on the page under the reason")
                onNodeWithTag("ldrpid-nonlinear-root").performScrollTo()
                onNodeWithTag(lastRow, useUnmergedTree = true).assertIsDisplayed()
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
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
            val imxOracle = buildImxOracle(pair, xdf, stock, pair.platform.logs.map(file))

            val directory = LdrpidW4Interactions.logDirectory(pair.platform.logs.map(file)).also { logs = it }
            val chooser = FakeFileChooser()
            val generation = mutableStateOf(0)
            val clipboard = InMemoryClipboard()
            val button = pair.platform.loadButton

            runReplayUiTest(size = WINDOW, testTimeout = 15.minutes) {
                showApp(chooser, generation, clipboard)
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
                applyEdits(pair, clipboard)
                assertTrue(
                    expected.computed.isNotEmpty() || writeStatus() == null,
                    "the refusal must go once the fix makes a row writable, it still reads: ${writeStatus()}"
                )
                val computed = expected.computedAfterEdit
                val boost = assertBoostTables("after the edit", pair, computed, edited = true)
                assertKeptNotes("after the edit", pair, computed)

                // ── 3. Write KFLDRL ──
                openView("KFLDRL")
                val drlShown = assertShownKfldrl("KFLDRL after the edit", pair, boost, computed, stock)
                assertEquals("Written", write("KFLDRL"), "KFLDRL write status")
                val afterDrl = open.bytes()
                assertWrittenKfldrl("KFLDRL write", pair, boost, drlShown, computed, stock, afterDrl)
                assertOnlyChanged("KFLDRL write", stock, afterDrl, drlBytes(pair))
                open.awaitShownMatchesDisk()
                awaitCleared()

                // ── 4. Load again on the written BIN: rows kept from it show the written words ──
                loadLogs(chooser, directory, button)
                openView("KFLDRL")
                assertSameOrFromBin(
                    "KFLDRL reloaded", kfldrlCells(), drlShown, expected.computed, wordsAt(afterDrl, pair.platform.drlZ, DRL_COLS)
                )
                openView("Measured")
                applyEdits(pair, clipboard)
                openView("KFLDRL")
                assertGrid("KFLDRL reloaded and fixed again", drlShown, kfldrlCells())

                // ── 5. Write KFLDIMX ──
                openView("KFLDIMX")
                val imxShown = assertShownKfldimx("KFLDIMX after the edit", pair, boost, computed, imxOracle)
                assertEquals("Written", write("KFLDIMX"), "KFLDIMX write status")
                val afterImx = open.bytes()
                assertWrittenKfldimx("KFLDIMX write", pair, imxShown, computed, afterImx, imxOracle)
                assertOnlyChanged("KFLDIMX write", afterDrl, afterImx, imxBytes(pair))
                open.awaitShownMatchesDisk()
                awaitCleared()

                // ── 6. The same logs and fix on the written BIN write the same bytes ──
                loadLogs(chooser, directory, button)
                applyEdits(pair, clipboard)
                openView("KFLDRL")
                assertGrid("KFLDRL before writing again", drlShown, kfldrlCells())
                assertEquals("Written", write("KFLDRL"), "second KFLDRL write status")
                assertUnchanged("writing KFLDRL again", afterImx, open.bytes())
                openView("KFLDIMX")
                assertEquals(imxAxisTexts(pair, imxOracle), kfldimxAxis(), "KFLDIMX load axis before writing again")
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
                openView("KFLDRL")
                assertSameOrFromBin(
                    "KFLDRL reopened (same car)", kfldrlCells(), drlShown, expected.computed, wordsAt(drafted, pair.platform.drlZ, DRL_COLS)
                )
                openView("KFLDIMX")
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
                openView("KFLDRL")
                assertSameOrFromBin(
                    "KFLDRL reopened", kfldrlCells(), drlShown, expected.computed, wordsAt(image, pair.platform.drlZ, DRL_COLS)
                )
                openView("KFLDIMX")
                assertEquals(imxAxisTexts(pair, imxOracle), kfldimxAxis(), "KFLDIMX load axis reopened")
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
            }
        }
    }

    private fun ComposeUiTest.applyEdits(pair: LdrpidW4.Pair, clipboard: InMemoryClipboard) {
        openView("Measured")
        for (edit in pair.expected.edits) {
            val tag = "ldrpid-nonlinear-cell-${edit.row}-${edit.col}"
            if (pair.expected.label.contains("5120")) {
                pasteBlock(clipboard, "ldrpid-nonlinear-root", tag, edit.text)
            } else {
                editCell(tag, edit.text)
            }
        }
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
            val span = rowSpan(pair, row)
            val lo = span.first
            val hi = span.last
            val first = linear[row][lo].toDouble()
            val last = linear[row][hi].toDouble()
            // Each logged end of the row's span is an end of its line.
            val ends = listOf(lo to first, hi to last).mapNotNull { (col, value) ->
                val text = edits[row to col] ?: expected.measured.find { it.row == row && it.col == col }?.shown
                if (text == null || text.toDouble() == value) null
                else "row $row: the line ends at $value psi although $text psi was measured at ${tv[col]} %"
            }
            ends + (0 until DRL_COLS).mapNotNull { col ->
                val want = lineAt(first, last, tv, lo, hi, col)
                val shown = linear[row][col].toDouble()
                if (abs(shown - want) <= SHOWN_TOLERANCE) null
                else "row $row (${expected.rpm[row]} rpm) at ${tv[col]} % duty: shows $shown psi, " +
                    "the line over ${tv[lo]}..${tv[hi]} % ($first..$last psi) is at ${"%.3f".format(java.util.Locale.ROOT, want)}"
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

    private fun ComposeUiTest.kfldrlCells() = cells("ldrpid-kfldrl-calculated", ROWS, DRL_COLS)

    /**
     * The duty range (%) in which KFLDRL[row][col] must lie: between the two points of the
     * measured curve whose boost brackets the line's pressure at that breakpoint.
     */
    private fun dutyBracket(pair: LdrpidW4.Pair, boost: Boost, row: Int, col: Int): ClosedFloatingPointRange<Double> {
        val tv = tvAxis(pair)
        val span = rowSpan(pair, row)
        val curve = boost.nonLinear[row]
        val target = lineAt(boost.linear[row][span.first], boost.linear[row][span.last], tv, span.first, span.last, col)
        val below = span.lastOrNull { curve[it] < target - SHOWN_TOLERANCE } ?: span.first
        val above = span.firstOrNull { curve[it] > target + SHOWN_TOLERANCE } ?: span.last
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
                val span = rowSpan(pair, row)
                val duty = shown[row].map(String::toDouble)
                val ends = listOfNotNull(
                    "row $row falls with boost: $duty".takeIf { duty.zipWithNext().any { (a, b) -> b < a } }
                ) + (0..span.first).mapNotNull { col ->
                    "row $row col $col below logged span must hold ${tv[span.first]} %, shows ${duty[col]}"
                        .takeIf { duty[col] != tv[span.first] }
                } + (span.last until DRL_COLS).mapNotNull { col ->
                    "row $row col $col above logged span must hold ${tv[span.last]} %, shows ${duty[col]}"
                        .takeIf { duty[col] != tv[span.last] }
                }
                ends + ((span.first + 1) until span.last).mapNotNull { col ->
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
                val span = rowSpan(pair, row)
                val ends = (0..span.first).mapNotNull { col ->
                    "row $row word $col is ${written[row][col]}, logged span starts at ${tvWords[span.first]}"
                        .takeIf { written[row][col] != tvWords[span.first] }
                } + (span.last until DRL_COLS).mapNotNull { col ->
                    "row $row word $col is ${written[row][col]}, logged span ends at ${tvWords[span.last]}"
                        .takeIf { written[row][col] != tvWords[span.last] }
                }
                ends + (0 until DRL_COLS).mapNotNull { col -> wordShownAs(row, col, written[row][col], shown[row][col]) }
            }
        }
        assertNone("$what: words on disk", wrong)
        assertTrue(computed.any { written[it] != before[it] }, "$what changed no computed row")
    }

    // ── KFLDIMX ───────────────────────────────────────────────────────────

    /**
     * Hand-derived KFLDIMX expectations for Decision 3 (I-limit correction subtraction + pressure axis reaching
     * the file's boost request), computed directly from [RawXdf], the stock BIN bytes, and raw CSV rows.
     */
    private class ImxOracle(
        val xWords: List<Int>,
        val keptWords: Map<Int, List<Int>>,
        val rowOffsets: List<Double>,
        val axisMoved: Boolean,
    )

    private fun buildImxOracle(
        pair: LdrpidW4.Pair,
        xdfFile: File,
        stock: ByteArray,
        logFiles: List<File>,
    ): ImxOracle {
        val rawXdf = RawXdf(xdfFile)
        val expected = pair.expected
        val factor = pair.platform.imxXFactor

        val xWords: List<Int> = if (pair.platform.ecu == EcuPlatform.MED17) {
            val stdBaro = 1013.25
            val ceilingAbs = rawXdf.tables.firstOrNull {
                Regex("""^\s*PVDSRXABS\b""").containsMatchIn(it.description)
            }?.z?.values(stock)?.singleOrNull()?.singleOrNull()
            var maxAbs = Double.NEGATIVE_INFINITY
            for (table in rawXdf.tables) {
                if (!Regex("""^\s*KFVNTUXS\b""").containsMatchIn(table.description)) continue
                val speeds = table.speedAxis(stock).values(stock).flatten()
                for (rpm in speeds) {
                    val ratio = table.at(stock, stdBaro, rpm)
                    val absMbar = ratio * stdBaro
                    val capped = if (ceilingAbs != null && ceilingAbs > stdBaro) minOf(absMbar, ceilingAbs) else absMbar
                    if (capped > maxAbs) maxAbs = capped
                }
            }
            val requestTop = if (maxAbs.isFinite() && maxAbs > stdBaro) ceil((maxAbs - stdBaro) / 100.0) * 100.0 else 0.0
            val baseMin = expected.newImxX.first() * factor
            val baseMax = expected.newImxX.last() * factor
            val top = maxOf(baseMax, requestTop)
            val interval = (top - baseMin) / (IMX_COLS - 1)
            List(IMX_COLS) { i -> ((baseMin + interval * i) / factor).toInt() }
        } else {
            expected.newImxX
        }
        val axisMoved = xWords != expected.newImxX
        val keptWords: Map<Int, List<Int>> = if (!axisMoved) {
            expected.keptImx
        } else {
            val stockX = expected.stockImxX.map { it * factor }
            val newX = xWords.map { it * factor }
            expected.keptImx.keys.associateWith { row ->
                val stockRow = expected.stockImx[row].map { it * DUTY_FACTOR }
                newX.map { target ->
                    val duty = when {
                        target <= stockX.first() -> stockRow.first()
                        target >= stockX.last() -> stockRow.last()
                        else -> {
                            val idx = stockX.indexOfLast { it <= target }.coerceIn(0, stockX.size - 2)
                            val frac = (target - stockX[idx]) / (stockX[idx + 1] - stockX[idx])
                            stockRow[idx] + frac * (stockRow[idx + 1] - stockRow[idx])
                        }
                    }
                    (duty / DUTY_FACTOR).toInt()
                }
            }
        }

        val speeds = expected.rpm.map { it.toDouble() }
        fun nearestRpm(rpm: Double) = speeds.indices.minWith(compareBy({ abs(speeds[it] - rpm) }, { -speeds[it] }))
        fun findBySymbol(symbol: String): RawXdf.Table? = rawXdf.tables.firstOrNull { t ->
            t.name.equals(symbol, ignoreCase = true) ||
                t.description.trim().takeWhile { !it.isWhitespace() }.equals(symbol, ignoreCase = true)
        }
        val kfldiopu = findBySymbol("KFLDIOPU")
        val kfldiopuHalf = kfldiopu?.otherAxis(stock)?.values(stock)?.flatten()?.maxOrNull()?.let { it < 650.0 } == true
        val ldiata = findBySymbol("LDIATA")
        val kfldiwl = findBySymbol("KFLDIWL")
        val kfldibs = findBySymbol("KFLDIBS")
        val cwldimxAboveZero = (findBySymbol("CWLDIMX")?.z?.values(stock)?.singleOrNull()?.singleOrNull() ?: 0.0) > 0.0
        val stockImxTable = rawXdf.tables.firstOrNull { it.z.address == pair.platform.imxZ }

        fun lookup1d(table: RawXdf.Table, x: Double): Double {
            val axis = (table.x ?: table.y)!!.values(stock).flatten()
            val vals = if (table.x != null) table.z.values(stock).first() else table.z.values(stock).map { it.first() }
            val clamped = x.coerceIn(axis.min(), axis.max())
            val i = axis.indexOfLast { it <= clamped }.coerceIn(0, axis.size - 2)
            val span = axis[i + 1] - axis[i]
            val f = if (span == 0.0) 0.0 else (clamped - axis[i]) / span
            return vals[i] + (vals[i + 1] - vals[i]) * f
        }
        val kfldiwlWarm = kfldiwl?.let { t ->
            val xs = t.x!!.values(stock).flatten()
            val ys = t.y!!.values(stock).flatten()
            t.z.values(stock)[ys.indices.maxBy { ys[it] }][xs.indices.maxBy { xs[it] }]
        } ?: 0.0
        val kfldiwlWarmThresh = kfldiwl?.y?.values(stock)?.flatten()?.maxOrNull() ?: 70.0
        val kfldibsMv = (kfldibs?.otherAxis(stock)?.values(stock)?.flatten()?.maxOrNull() ?: 0.0) > 100.0
        val kfldiopuStandalone = kfldiopu != null && kfldiwl == null && run {
            val xs = kfldiopu.otherAxis(stock).values(stock).flatten()
            val maxIdx = xs.indices.maxBy { xs[it] }
            val z = kfldiopu.z.values(stock)
            val onX = kfldiopu.speedAxis(stock) === kfldiopu.x
            val colVals = if (onX) z[maxIdx] else z.map { it[maxIdx] }
            colVals.all { abs(it) <= 0.5 }
        }

        val sums = DoubleArray(ROWS)
        val counts = IntArray(ROWS)
        val isMed17 = pair.platform.ecu == EcuPlatform.MED17
        for (log in logFiles) {
            val lines = log.readLines(Charsets.ISO_8859_1).map { line -> line.split(',').map(String::trim) }
            val headerIdx = lines.indexOfFirst { row ->
                row.any { it.contains("wdkba", ignoreCase = true) } &&
                    row.any { it.contains("nmot", ignoreCase = true) }
            }
            if (headerIdx < 0) continue
            val hdr = lines[headerIdx]
            fun col(vararg tokens: String): Int = hdr.indexOfFirst { cell ->
                tokens.any { tok ->
                    cell.equals(tok, ignoreCase = true) || cell.contains("($tok)", ignoreCase = true)
                }
            }
            val cWdk = col("wdkba")
            val cRpm = col("nmot_w", "nmot")
            val cPvd = if (isMed17) col("pvdg1_w", "pvd_w") else col("pvdks_w")
            val cPus = if (isMed17) col("pu_w", "pus_w") else col("pus_w")
            val cReq = if (isMed17) col("pvds_w") else col("plsol_w", "plsol")
            val cPlsolr = col("plsolr_w", "plsolr")
            val cPlgru = col("plgru_w", "plgru")
            val cTans = col("tans")
            val cTmot = col("tmot")
            val cUb = col("ubsq", "wub", "ub")
            val cRef = col("ldimxr_w")
            val cCorr = col("ldimxrk_w")
            for (cells in lines.drop(headerIdx + 1)) {
                val throttle = cells.getOrNull(cWdk)?.toDoubleOrNull() ?: continue
                val rpm = cells.getOrNull(cRpm)?.toDoubleOrNull() ?: continue
                val actual = cells.getOrNull(cPvd)?.toDoubleOrNull() ?: continue
                val ambient = cells.getOrNull(cPus)?.toDoubleOrNull() ?: continue
                if (throttle < 80.0 || actual <= ambient) continue
                val req = cells.getOrNull(cReq)?.toDoubleOrNull() ?: Double.NaN
                val plsolr = cells.getOrNull(cPlsolr)?.toDoubleOrNull() ?: Double.NaN
                val plgru = cells.getOrNull(cPlgru)?.toDoubleOrNull() ?: Double.NaN
                val tans = cells.getOrNull(cTans)?.toDoubleOrNull() ?: Double.NaN
                val tmot = cells.getOrNull(cTmot)?.toDoubleOrNull() ?: Double.NaN
                val ub = cells.getOrNull(cUb)?.toDoubleOrNull() ?: Double.NaN
                val ldimxr = cells.getOrNull(cRef)?.toDoubleOrNull() ?: Double.NaN
                val ldimxrk = cells.getOrNull(cCorr)?.toDoubleOrNull() ?: Double.NaN

                val relReq = when {
                    plsolr.isFinite() -> plsolr
                    cwldimxAboveZero -> if (req.isFinite() && plgru.isFinite()) req - plgru else Double.NaN
                    else -> if (req.isFinite()) req - ambient else Double.NaN
                }
                val adapt = if (ldimxr.isFinite() && ldimxrk.isFinite()) ldimxrk - ldimxr else 0.0
                val stat = if (ldimxr.isFinite() && stockImxTable != null && relReq.isFinite()) {
                    val mapRel = if (pair.expected.label.contains("5120")) relReq * 0.5 else relReq
                    ldimxr - stockImxTable.at(stock, mapRel, rpm)
                } else {
                    val puTerm = when {
                        kfldiopu == null -> 0.0
                        kfldiwl != null -> if (tmot.isFinite() && (tmot >= 70.0 || tmot >= kfldiwlWarmThresh)) {
                            kfldiopu.at(stock, if (kfldiopuHalf) ambient * 0.5 else ambient, rpm) + kfldiwlWarm
                        } else 0.0
                        kfldiopuStandalone -> kfldiopu.at(stock, if (kfldiopuHalf) ambient * 0.5 else ambient, rpm)
                        else -> 0.0
                    }
                    val iatTerm = if (ldiata != null && tans.isFinite()) lookup1d(ldiata, tans) else 0.0
                    val battTerm = if (kfldibs != null && ub.isFinite()) {
                        val v = if (kfldibsMv && ub < 100.0) ub * 1000.0 else if (!kfldibsMv && ub > 100.0) ub / 1000.0 else ub
                        kfldibs.at(stock, v, rpm)
                    } else 0.0
                    puTerm + iatTerm + battTerm
                }
                val offset = stat + adapt
                val idx = nearestRpm(rpm)
                sums[idx] += offset
                counts[idx]++
            }
        }
        val measured = counts.indices.filter { counts[it] > 0 }
        val means = DoubleArray(ROWS) { i -> if (counts[i] > 0) sums[i] / counts[i] else Double.NaN }
        val offsets = List(ROWS) { i ->
            if (counts[i] > 0) means[i]
            else {
                val lo = measured.lastOrNull { it < i }
                val hi = measured.firstOrNull { it > i }
                when {
                    lo != null && hi != null -> means[lo] + (means[hi] - means[lo]) * (speeds[i] - speeds[lo]) / (speeds[hi] - speeds[lo])
                    lo != null -> means[lo]
                    hi != null -> means[hi]
                    else -> 0.0
                }
            }
        }
        return ImxOracle(xWords, keptWords, offsets, axisMoved)
    }

    private fun ComposeUiTest.kfldimxCells() = cells("ldrpid-kfldimx-calculated", ROWS, IMX_COLS)

    private fun ComposeUiTest.kfldimxAxis() = texts("ldrpid-kfldimx-x_cell_0_", IMX_COLS)

    private fun imxAxisTexts(pair: LdrpidW4.Pair, oracle: ImxOracle): List<String> =
        // #187: a zero breakpoint reads "0.00", the old "#.00" pattern showed it as ".00".
        oracle.xWords.map { DecimalFormat("0.00", java.text.DecimalFormatSymbols(java.util.Locale.ROOT)).format(it * pair.platform.imxXFactor) }

    private fun ComposeUiTest.assertShownKfldimx(
        what: String,
        pair: LdrpidW4.Pair,
        boost: Boost,
        computed: List<Int>,
        oracle: ImxOracle,
    ): List<List<String>> {
        val expected = pair.expected
        val x = oracle.xWords.map { it * pair.platform.imxXFactor }
        assertEquals(imxAxisTexts(pair, oracle), kfldimxAxis(), "$what: load axis (hPa)")
        assertEquals(x.map(::cell), texts("ldrpid-kfldimx-calculated-x-", IMX_COLS), "$what: table load axis")
        assertEquals(expected.rpm.map { it.toString() }, texts("ldrpid-kfldimx-calculated-y-", ROWS), "$what: rpm axis")
        val shown = kfldimxCells()
        val tv = tvAxis(pair)
        var onLine = 0
        val wrong = (0 until ROWS).flatMap { row ->
            val offset = oracle.rowOffsets[row]
            (0 until IMX_COLS).mapNotNull { col ->
                val duty = shown[row][col].toDouble()
                if (row !in computed) {
                    val word = oracle.keptWords.getValue(row)[col]
                    return@mapNotNull wordShownAs(row, col, word, shown[row][col])
                        ?.let { "kept row $row col $col: shows $duty %, the BIN's row at ${x[col]} hPa is ${word * DUTY_FACTOR}" }
                }
                if (!oracle.axisMoved) {
                    expected.literalImx.find { it.row == row && it.col == col }?.let { literal ->
                        val want = (literal.word * DUTY_FACTOR - offset).coerceIn(0.0, 100.0)
                        if (abs(duty - want) > SHOWN_TOLERANCE) {
                            return@mapNotNull "row $row col $col: shows $duty %, the log rows less offset $offset give $want"
                        }
                    }
                }
                val span = rowSpan(pair, row)
                val loDuty = (tv[span.first] - offset).coerceIn(0.0, 100.0)
                val hiDuty = (tv[span.last] - offset).coerceIn(0.0, 100.0)
                // The line read backwards over the row's logged span, held at the ends, less the row's I-limit offset.
                val starts = listOf(-0.005, 0.005).map { (boost.linear[row][span.first] + it) * HPA_PER_PSI }
                val ends = listOf(-0.005, 0.005).map { (boost.linear[row][span.last] + it) * HPA_PER_PSI }
                val physicalPressure = x[col] * if (pair.expected.label.contains("5120")) 2.0 else 1.0
                if (physicalPressure <= starts.min()) {
                    return@mapNotNull if (abs(duty - loDuty) <= SHOWN_TOLERANCE) null
                    else "row $row (${expected.rpm[row]} rpm) at ${x[col]} hPa below logged span: shows $duty %, expected $loDuty %"
                }
                if (physicalPressure >= ends.max()) {
                    return@mapNotNull if (abs(duty - hiDuty) <= SHOWN_TOLERANCE) null
                    else "row $row (${expected.rpm[row]} rpm) at ${x[col]} hPa above logged span: shows $duty %, expected $hiDuty %"
                }
                if (physicalPressure <= starts.max() || physicalPressure >= ends.min()) return@mapNotNull null
                val duties = starts.flatMap { a ->
                    ends.map { b -> (tv[span.first] + (tv[span.last] - tv[span.first]) * (physicalPressure - a) / (b - a) - offset).coerceIn(0.0, 100.0) }
                }
                onLine++
                if (duty >= duties.min() - SHOWN_TOLERANCE && duty <= duties.max() + SHOWN_TOLERANCE) null
                else "row $row (${expected.rpm[row]} rpm) at ${x[col]} hPa: shows $duty %, the linearized loop less offset needs " +
                    "${"%.3f".format(java.util.Locale.ROOT, (duties.min() + duties.max()) / 2)}"
            }
        }
        assertNone(what, wrong)
        assertTrue(onLine >= 1, "$what: no computed cells lie on their row's line")
        return shown
    }

    private fun assertWrittenKfldimx(
        what: String,
        pair: LdrpidW4.Pair,
        shown: List<List<String>>,
        computed: List<Int>,
        after: ByteArray,
        oracle: ImxOracle,
    ) {
        val expected = pair.expected
        assertEquals(
            oracle.xWords, List(IMX_COLS) { u16(after, pair.platform.imxX + it * 2) }, "$what: load axis words"
        )
        val written = wordsAt(after, pair.platform.imxZ, IMX_COLS)
        val wrong = (0 until ROWS).flatMap { row ->
            if (row !in computed) {
                val wantRow = oracle.keptWords.getValue(row)
                val diff = written[row].indices.mapNotNull { col ->
                    "kept row $row col $col holds ${written[row][col]}, stock at new breakpoints is ${wantRow[col]}"
                        .takeIf { abs(written[row][col] - wantRow[col]) > 1 }
                }
                diff
            } else {
                val offset = oracle.rowOffsets[row]
                val literals = if (oracle.axisMoved) emptyList() else expected.literalImx.filter { it.row == row }.mapNotNull { literal ->
                    val wantWord = ((literal.word * DUTY_FACTOR - offset).coerceIn(0.0, 100.0) / DUTY_FACTOR).roundToInt()
                    val word = written[row][literal.col]
                    "row $row col ${literal.col} holds $word, the log rows less offset give $wantWord"
                        .takeIf { abs(word - wantWord) > 1 }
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
        val outside = SweepOracles.nonChecksumChangedOffsets(before, after).filter { at -> allowed.none { at in it } }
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
        val active = ReplayHarness.currentFixture()
        fun addresses(slot: CalibrationMapSlot): List<Int?> {
            val definition = active.findMap(slot)?.first
            return listOf(definition?.zAxis?.address, definition?.xAxis?.address, definition?.yAxis?.address)
        }
        assertEquals(listOf(platform.drlZ, platform.drlX, platform.rpmAxis), addresses(CalibrationMapSlot.KFLDRL), "KFLDRL")
        assertEquals(listOf(platform.imxZ, platform.imxX, platform.rpmAxis), addresses(CalibrationMapSlot.KFLDIMX), "KFLDIMX")
    }

    // ── what the screen should write ──────────────────────────────────────

    private fun tvAxis(pair: LdrpidW4.Pair) = pair.expected.tvWords.map { it * DUTY_FACTOR }

    /** The logged duty-column span of [row]. */
    private fun rowSpan(pair: LdrpidW4.Pair, row: Int): IntRange {
        val cols = pair.expected.measured.filter { it.row == row }.map { it.col }.sorted()
        return cols.first()..cols.last()
    }

    /** The pressure at breakpoint [col] of the straight line over logged span [lo]..[hi], held outside it. */
    private fun lineAt(first: Double, last: Double, tv: List<Double>, lo: Int, hi: Int, col: Int): Double = when {
        col <= lo -> first
        col >= hi -> last
        else -> first + (last - first) * (tv[col] - tv[lo]) / (tv[hi] - tv[lo])
    }

    /** A table cell: at most two decimals. */
    private fun cell(value: Double): String = DecimalFormat("#.##", java.text.DecimalFormatSymbols(java.util.Locale.ROOT)).format(value)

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
