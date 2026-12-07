package replay

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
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
                for (row in rows) {
                    for (column in listOf("avg-error", "overshoot", "within-tolerance")) {
                        assertEquals("Not logged", textUnder("ldrpid-diagnostic-${row.rpm}-$column"), "${row.rpm} rpm $column")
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
                        "avg-error" to (row.avgError ?: "Not logged"),
                        "overshoot" to (row.overshoot ?: "Not logged"),
                        "within-tolerance" to (row.within ?: "Not logged")
                    ).mapNotNull { (column, expected) ->
                        val shown = textUnder("ldrpid-diagnostic-${row.rpm}-$column")
                        if (shown == expected) null else "${row.rpm} rpm $column: shows '$shown', hand-derived '$expected'"
                    }
                }
                assertTrue(wrong.isEmpty(), "${pair.expected.label}:\n" + wrong.joinToString("\n"))

                // The four result views are pills, and the one showing is PID Analysis
                for (i in 0..3) onNodeWithTag("ldrpid-view-$i").assertExists()
                onNodeWithTag("ldrpid-view-3").assertIsSelected()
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

    private fun ComposeUiTest.openPid() {
        waitUntil(timeoutMillis = 180_000) { exists("ldrpid-linear-cell-0-0") || textUnder("ldrpid-log-status")?.startsWith("Error") == true }
        assertEquals(null, textUnder("ldrpid-log-status"), "the logs must load")
        onNodeWithText("PID Analysis").performClick()
        waitForIdle()
    }
}
