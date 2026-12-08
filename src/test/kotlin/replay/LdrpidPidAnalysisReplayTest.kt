package replay

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Tag
import replay.LdrpidW4Interactions.applyProfile
import replay.LdrpidW4Interactions.exists
import replay.LdrpidW4Interactions.textUnder
import support.GlobalTestStateSnapshot
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.screens.ldrpid.LdrpidScreen
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The LDRPID "PID analysis" table (screens.md section 5) on the real 551M (ME7) and 404E (MED17) logs, read through
 * the real screen. Every expected row is in [LdrpidPidLiterals], printed by
 * `src/test/resources/ldrpid/derive_ldrpid_pid.py` from the raw CSV rows and the KFLDRL rpm axis of the BIN.
 *
 * WOT is wdkba >= 80, the row belongs to the nearest KFLDRL rpm breakpoint; e = actual - setpoint (ME7 pvdks_w and
 * plsol_w, else plsol; MED17 pvdg1_w and pvds_w); Avg |error| = mean |e|; Overshoot = max(0, max e); Within +-50 is
 * 100 * count(|e| <= 50) / count. "Not logged" where no row of the breakpoint has a setpoint.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class LdrpidPidAnalysisReplayTest {

    @Test
    fun `PID analysis on the 551M reads the setpoint from the logs - plsol_w, else plsol`() {
        sessions(LdrpidW4.me7Pairs().filter { it.expected.label in listOf("551M stock", "551M nyet 5120") }) { ReplayFixtures.file(it) }
    }

    @Test
    @RequiresPrivateTestData
    fun `PID analysis on the 404E reads pvds_w`() {
        sessions(LdrpidW4.med17Pairs()) { PrivateTestData.file(it) }
    }

    @Test
    fun `a 551M log with no setpoint column shows Not logged in the three error columns and still counts its WOT rows`() {
        val pair = LdrpidW4.me7Pairs().first()
        val globalState = GlobalTestStateSnapshot.capture()
        var session: ReplaySession? = null
        val temp = Files.createTempDirectory("mxt-no-setpoint").toFile()
        try {
            session = DraftSessions.open(ReplayFixtures.file(pair.platform.xdf), ReplayFixtures.file(pair.bin), family = pair.platform.ecu)
            applyProfile(pair)
            // DERIVED from the tuner's 2018 log: only the header row's plsol cell is renamed; every data row is unchanged.
            val source = ReplayFixtures.file(pair.platform.logs.first())
            val log = File(temp, source.name)
            log.writeText(
                source.readLines(Charsets.ISO_8859_1).joinToString("\n") { line ->
                    if (line.trimStart().startsWith("TimeStamp")) line.replace(Regex("""\bplsol(\s*),"""), "plsolx$1,") else line
                }
            )
            CarLogs.open(listOf(log))
            runComposeUiTest(testTimeout = 10.minutes) {
                setContent { LdrpidScreen() }
                openPid()
                assertEquals("No setpoint column in these logs", textUnder("ldrpid-setpoint-source"))
                val rows = LdrpidPidLiterals.all.getValue(pair.expected.label)
                // This one log's rows: a breakpoint it has WOT rows for shows "Not logged" (no setpoint), one it has none
                // for shows a dash. Both kinds must be there for the rule to be tested.
                val shown = rows.map { textUnder("ldrpid-diagnostic-${it.rpm}-samples")!!.toInt() to it.rpm }
                assertTrue(shown.any { it.first == 0 } && shown.any { it.first > 0 }, "both kinds of breakpoint: $shown")
                for ((samples, rpm) in shown) {
                    val expected = if (samples == 0) "\u2014" else "Not logged"
                    for (column in listOf("avg-error", "overshoot", "within-tolerance")) {
                        assertEquals(expected, textUnder("ldrpid-diagnostic-$rpm-$column"), "$rpm rpm ($samples WOT rows) $column")
                    }
                }
                val counted = rows.indices.sumOf { textUnder("ldrpid-diagnostic-${rows[it].rpm}-samples")!!.toInt() }
                assertTrue(counted > 0, "the WOT rows are still counted")
            }
        } finally {
            try {
                session?.close()
            } finally {
                temp.deleteRecursively()
                globalState.restore()
            }
        }
    }

    @Test
    fun `the PID header names plsol's step when the logger definition sits beside the log`() {
        val pair = LdrpidW4.me7Pairs().first()
        val globalState = GlobalTestStateSnapshot.capture()
        var session: ReplaySession? = null
        val temp = Files.createTempDirectory("mxt-ecu-beside").toFile()
        try {
            session = DraftSessions.open(ReplayFixtures.file(pair.platform.xdf), ReplayFixtures.file(pair.bin), family = pair.platform.ecu)
            applyProfile(pair)
            val origin = DraftSessions.originOf(session)
            // The 2018 log (plsol only) copied to a temp dir, with a minimal definition beside it. The definition is
            // the one the log names (my_8D0907551M-5120.ecu); only what the app reads is in it: the plsol and plsol_w
            // lines of ME7Logger v1.20 ecus/my_8D0907551M-5120.ecu:257-258 (factors 20 and 0.078125), in its format.
            val log = ReplayFixtures.file(pair.platform.logs.first()).copyTo(File(temp, "log_typical_20180722_131032.csv"))
            val definition = File(temp, "my_8D0907551M-5120.ecu").apply {
                writeText(
                    "# minimal stand-in for ME7Logger v1.20 ecus/my_8D0907551M-5120.ecu:257-258\n" +
                        "plsol           , {BoostPressureDesired}            , 0x380B43,  1,  0x0000, {mbar}    , 0, 0,           20,      0, {Soll-Ladedruck}\n" +
                        "plsol_w         , {BoostPressureDesired}            , 0x382284,  2,  0x0000, {mbar}    , 0, 0,     0.078125,      0, {Soll-Ladedruck}\n"
                )
            }
            CarLogs.open(listOf(log))
            // The app keeps the log in the revision's logs folder; the definition goes beside that copy, as it
            // would beside a log the tuner keeps with its definition.
            definition.copyTo(File(origin.store.revisionLogDir(origin.car.id, 0), definition.name))
            runComposeUiTest(testTimeout = 10.minutes) {
                setContent { LdrpidScreen() }
                openPid()
                assertEquals("Setpoint from plsol on 1 of 1 log (20 hPa steps)", textUnder("ldrpid-setpoint-source"))
            }
        } finally {
            try {
                session?.close()
            } finally {
                temp.deleteRecursively()
                globalState.restore()
            }
        }
    }

    private fun sessions(pairs: List<LdrpidW4.Pair>, file: (String) -> File) {
        val failures = pairs.mapNotNull { pair ->
            runCatching { session(pair, file) }.exceptionOrNull()?.let { pair to it }
        }
        if (failures.isNotEmpty()) {
            throw AssertionError(
                failures.joinToString("\n") { (pair, cause) -> "$pair: ${cause.message}" }, failures.first().second
            )
        }
    }

    private fun session(pair: LdrpidW4.Pair, file: (String) -> File) {
        val globalState = GlobalTestStateSnapshot.capture()
        var session: ReplaySession? = null
        try {
            session = DraftSessions.open(file(pair.platform.xdf), file(pair.bin), family = pair.platform.ecu)
            applyProfile(pair)
            CarLogs.open(pair.platform.logs.map(file))
            val rows = LdrpidPidLiterals.all.getValue(pair.expected.label)
            runComposeUiTest(testTimeout = 10.minutes) {
                setContent { LdrpidScreen() }
                openPid()
                val wrong = rows.flatMap { row ->
                    listOf(
                        "samples" to row.samples.toString(),
                        "duty-cells" to row.dutyCells.toString(),
                        "avg-error" to (row.avgError ?: none(row)),
                        "overshoot" to (row.overshoot ?: none(row)),
                        "within-tolerance" to (row.within ?: none(row))
                    ).mapNotNull { (column, expected) ->
                        val shown = textUnder("ldrpid-diagnostic-${row.rpm}-$column")
                        if (shown == expected) null else "${row.rpm} rpm $column: shows '$shown', hand-derived '$expected'"
                    }
                }
                assertTrue(wrong.isEmpty(), "${pair.expected.label}:\n" + wrong.joinToString("\n"))

                // A breakpoint with no WOT row at all (551M 1000 rpm; 404E 1000..2000) has nothing to report: a dash, not
                // "Not logged", which would say the setpoint is missing.
                val empty = rows.filter { it.samples == 0 }
                assertTrue(empty.isNotEmpty(), "${pair.expected.label}: the oracle has a breakpoint with no WOT row")
                for (row in empty) for (column in listOf("avg-error", "overshoot", "within-tolerance")) {
                    assertEquals("\u2014", textUnder("ldrpid-diagnostic-${row.rpm}-$column"), "${row.rpm} rpm $column")
                }

                // Within ±50 is lime from 50 %, amber below 20 %, plain between (screens.md section 5); the colour
                // is the row's state on screen. The share is the hand-derived one; a row with no setpoint has no tone.
                val tones = rows.associate { row ->
                    row.rpm to row.within?.removeSuffix("%")?.toInt()?.let { pct ->
                        when {
                            pct >= 50 -> "good"
                            pct < 20 -> "poor"
                            else -> "mixed"
                        }
                    }
                }
                for ((rpm, tone) in tones) {
                    assertEquals(tone, stateOf("ldrpid-diagnostic-$rpm-within-tolerance"), "${pair.expected.label} $rpm rpm: colour")
                }
                assertTrue(tones.values.contains("poor"), "${pair.expected.label}: the oracle has an amber row")
                if (pair.platform.ecu == data.model.EcuPlatform.MED17) {
                    // 6000 rpm 71 % lime, 4300 rpm 40 % plain (a 25..50 % row would be amber under 75/25), 3800 rpm 11 % amber
                    assertEquals(listOf("good", "mixed", "poor"), listOf(6000, 4300, 3800).map { tones.getValue(it) })
                }

                // The four result views are pills with the design's labels, and the one showing is PID analysis
                assertEquals(
                    listOf("Boost tables", "KFLDRL", "KFLDIMX", "PID analysis"),
                    (0..3).map { textUnder("ldrpid-view-$it") }
                )
                onNodeWithTag("ldrpid-view-3").assertIsSelected()
                assertEquals("LDRPID", textUnder("ldrpid-title"))
                assertEquals(
                    "Feed-forward boost control: wastegate pre-control (KFLDRL) and the PID I-limiter (KFLDIMX).",
                    textUnder("ldrpid-subtitle")
                )
                // "Write KFLDIMX to Rn" (outline) then "Write KFLDRL to Rn" (primary): one row, right-aligned
                val imx = boundsOf("ldrpid-write-kfldimx")
                val drl = boundsOf("ldrpid-write-kfldrl")
                assertTrue(imx.right <= drl.left && kotlin.math.abs(imx.top - drl.top) < 2f, "side by side: $imx, $drl")
                val card = boundsOf("ldrpid-pid-note")
                assertTrue(drl.right >= card.right - 24f, "right-aligned with the card: button $drl, card text $card")
                assertEquals(
                    "Measured from these logs' WOT rows (throttle 80 % or more), by RPM. They say nothing about PID stability.",
                    textUnder("ldrpid-pid-note")
                )

                // The header counts the logs and the WOT rows of the table
                val wot = rows.sumOf { it.samples }
                val line = with(RevisionLogsInteractions) { toolLogsLabel() }
                assertTrue(
                    Regex("${pair.platform.logs.size} logs from R0 · ${"%,d".format(wot)} WOT rows").matches(line ?: ""),
                    "the logs line: $line (hand-derived $wot WOT rows)"
                )
                if (pair.platform.ecu == data.model.EcuPlatform.ME7) {
                    // 2018 log: plsol only; 2020 log: plsol_w and plsol. The 551M's definition is not beside the log,
                    // so plsol's step is not named.
                    assertEquals(
                        "Setpoint from plsol_w on 1 of 2 logs, plsol on 1 of 2 logs (byte resolution)",
                        textUnder("ldrpid-setpoint-source")
                    )
                } else {
                    assertTrue(!exists("ldrpid-setpoint-source"), "MED17 has no setpoint line: the column is pvds_w")
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                globalState.restore()
            }
        }
    }

    /** What an error column of [row] shows without a setpoint: "Not logged" for a row with WOT rows, a dash for one with none. */
    private fun none(row: LdrpidPidLiterals.Row) = if (row.samples == 0) "\u2014" else "Not logged"

    private fun ComposeUiTest.boundsOf(tag: String) = onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    /** The row state the screen puts on a node ("good", "mixed", "poor"), or null when it has none. */
    private fun ComposeUiTest.stateOf(tag: String): String? =
        onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()
            ?.config?.getOrNull(SemanticsProperties.StateDescription)

    private fun ComposeUiTest.openPid() {
        waitUntil(timeoutMillis = 180_000) { exists("ldrpid-linear-cell-0-0") || textUnder("ldrpid-log-status")?.startsWith("Error") == true }
        assertEquals(null, textUnder("ldrpid-log-status"), "the logs must load")
        onNodeWithText("PID analysis").performClick()
        waitForIdle()
    }
}
