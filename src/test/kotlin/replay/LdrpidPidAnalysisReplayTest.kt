package replay

import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import di.rememberLdrpidViewModel
import org.junit.jupiter.api.Tag
import replay.LdrpidW4Interactions.applyProfile
import replay.LdrpidW4Interactions.exists
import replay.LdrpidW4Interactions.textUnder
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runReplayUiTest
import ui.screens.ldrpid.LdrpidScreen
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.ldrpid.WithinTone
import ui.screens.ldrpid.withinText
import ui.screens.ldrpid.withinTone
import java.io.File
import java.nio.file.Files
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Boost Control log diagnostics and setpoint source on the real 551M (ME7) and 404E (MED17) logs,
 * verified through [LdrpidViewModel] and [LdrpidScreen]. Every expected row is in [LdrpidPidLiterals],
 * printed by `src/test/resources/ldrpid/derive_ldrpid_pid.py` from the raw CSV rows and the KFLDRL rpm axis.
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
        sessions(LdrpidW4.med17Pairs().filter { it.expected.label in LdrpidPidLiterals.all }) { PrivateTestData.file(it) }
    }

    @Test
    fun `a 551M log with no setpoint column leaves error metrics absent and still counts its WOT rows`() {
        val pair = LdrpidW4.me7Pairs().first()
        var session: ReplaySession? = null
        val temp = Files.createTempDirectory("mxt-no-setpoint").toFile()
        try {
            val active = DraftSessions.open(ReplayFixtures.file(pair.platform.xdf), ReplayFixtures.file(pair.bin), family = pair.platform.ecu)
                .also { session = it }
            applyProfile(pair)
            val source = ReplayFixtures.file(pair.platform.logs.first())
            val log = File(temp, source.name)
            log.writeText(
                source.readLines(Charsets.ISO_8859_1).joinToString("\n") { line ->
                    if (line.trimStart().startsWith("TimeStamp")) line.replace(Regex("""\bplsol(\s*),"""), "plsolx$1,") else line
                }
            )
            CarLogs.open(listOf(log))
            lateinit var vm: LdrpidViewModel
            runReplayUiTest(testTimeout = 10.minutes) {
                setContent {
                    active.fixture.ProvideKoin {
                        val scoped = rememberLdrpidViewModel()
                        SideEffect { vm = scoped }
                        LdrpidScreen(viewModel = scoped)
                    }
                }
                awaitLoaded()
                val state = vm.uiState.value
                assertEquals("No setpoint column in these logs", state.setpointLine)
                val byRpm = state.logDiagnostics.associateBy { it.rpm.toInt() }
                val rows = LdrpidPidLiterals.all.getValue(pair.expected.label)
                val shown = rows.map { byRpm.getValue(it.rpm).sampleCount to it.rpm }
                assertTrue(shown.any { it.first == 0 } && shown.any { it.first > 0 }, "both kinds of breakpoint: $shown")
                for ((_, rpm) in shown) {
                    val diag = byRpm.getValue(rpm)
                    assertEquals(null, diag.averageAbsolutePressureErrorMbar, "$rpm rpm avg error")
                    assertEquals(null, diag.maximumOvershootMbar, "$rpm rpm overshoot")
                    assertEquals(null, diag.percentWithinTolerance, "$rpm rpm within tolerance")
                }
                assertTrue(shown.sumOf { it.first } > 0, "the WOT rows are still counted")
            }
        } finally {
            try {
                session?.close()
            } finally {
                temp.deleteRecursively()
            }
        }
    }

    @Test
    fun `the PID header names plsol's step when the logger definition sits beside the log`() {
        val pair = LdrpidW4.me7Pairs().first()
        var session: ReplaySession? = null
        val temp = Files.createTempDirectory("mxt-ecu-beside").toFile()
        try {
            val active = DraftSessions.open(ReplayFixtures.file(pair.platform.xdf), ReplayFixtures.file(pair.bin), family = pair.platform.ecu)
                .also { session = it }
            applyProfile(pair)
            val origin = DraftSessions.originOf(active)
            val log = ReplayFixtures.file(pair.platform.logs.first()).copyTo(File(temp, "log_typical_20180722_131032.csv"))
            val definition = File(temp, "my_8D0907551M-5120.ecu").apply {
                writeText(
                    "# minimal stand-in for ME7Logger v1.20 ecus/my_8D0907551M-5120.ecu:257-258\n" +
                        "plsol           , {BoostPressureDesired}            , 0x380B43,  1,  0x0000, {mbar}    , 0, 0,           20,      0, {Soll-Ladedruck}\n" +
                        "plsol_w         , {BoostPressureDesired}            , 0x382284,  2,  0x0000, {mbar}    , 0, 0,     0.078125,      0, {Soll-Ladedruck}\n"
                )
            }
            CarLogs.open(listOf(log))
            assertTrue(File(origin.store.revisionLogDir(origin.car.id, 0), definition.name).isFile, "imported with the log")
            lateinit var vm: LdrpidViewModel
            runReplayUiTest(testTimeout = 10.minutes) {
                setContent {
                    active.fixture.ProvideKoin {
                        val scoped = rememberLdrpidViewModel()
                        SideEffect { vm = scoped }
                        LdrpidScreen(viewModel = scoped)
                    }
                }
                awaitLoaded()
                assertEquals("Setpoint from plsol on 1 of 1 log (20 hPa steps)", vm.uiState.value.setpointLine)
            }
        } finally {
            try {
                session?.close()
            } finally {
                temp.deleteRecursively()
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
        var session: ReplaySession? = null
        try {
            val active = DraftSessions.open(file(pair.platform.xdf), file(pair.bin), family = pair.platform.ecu)
                .also { session = it }
            applyProfile(pair)
            CarLogs.open(pair.platform.logs.map(file))
            val rows = LdrpidPidLiterals.all.getValue(pair.expected.label)
            lateinit var vm: LdrpidViewModel
            runReplayUiTest(testTimeout = 10.minutes) {
                setContent {
                    active.fixture.ProvideKoin {
                        val scoped = rememberLdrpidViewModel()
                        SideEffect { vm = scoped }
                        LdrpidScreen(viewModel = scoped)
                    }
                }
                awaitLoaded()
                val state = vm.uiState.value
                val byRpm = state.logDiagnostics.associateBy { it.rpm.toInt() }
                val wrong = rows.flatMap { row ->
                    val diag = byRpm.getValue(row.rpm)
                    val shownAvg = diag.averageAbsolutePressureErrorMbar?.let { "%.1f mbar".format(Locale.ROOT, it) } ?: none(row)
                    val shownOver = diag.maximumOvershootMbar?.let { "%.1f mbar".format(Locale.ROOT, it) } ?: none(row)
                    val shownWithin = diag.percentWithinTolerance?.let(::withinText) ?: none(row)
                    listOf(
                        "samples" to (diag.sampleCount.toString() to row.samples.toString()),
                        "duty-cells" to (diag.measuredDutyCells.toString() to row.dutyCells.toString()),
                        "avg-error" to (shownAvg to (row.avgError ?: none(row))),
                        "overshoot" to (shownOver to (row.overshoot ?: none(row))),
                        "within-tolerance" to (shownWithin to (row.within ?: none(row)))
                    ).mapNotNull { (column, pairVals) ->
                        val (shown, expected) = pairVals
                        if (shown == expected) null else "${row.rpm} rpm $column: shows '$shown', hand-derived '$expected'"
                    }
                }
                assertTrue(wrong.isEmpty(), "${pair.expected.label}:\n" + wrong.joinToString("\n"))

                val tones = rows.associate { row ->
                    row.rpm to byRpm.getValue(row.rpm).percentWithinTolerance?.let { withinTone(it) }
                }
                assertTrue(tones.values.contains(WithinTone.POOR), "${pair.expected.label}: the oracle has an amber row")
                if (pair.platform.ecu == data.model.EcuPlatform.MED17) {
                    assertEquals(
                        listOf(WithinTone.GOOD, WithinTone.MIXED, WithinTone.POOR),
                        listOf(6000, 4300, 3800).map { tones.getValue(it) }
                    )
                }

                // The views are Linearization, PID gains, and (when fault maps are in the definition) Faults.
                val expectedViews = if (pair.platform.ecu == data.model.EcuPlatform.ME7) {
                    listOf("Linearization", "PID gains", "Faults")
                } else {
                    listOf("Linearization", "PID gains")
                }
                assertEquals(expectedViews, expectedViews.indices.map { textUnder("ldrpid-view-$it") })
                onNodeWithTag("ldrpid-view-0").assertIsSelected()

                // The header counts the logs and the WOT rows of the table.
                val wot = rows.sumOf { it.samples }
                val line = with(RevisionLogsInteractions) { toolLogsLabel() }
                assertTrue(
                    Regex("${pair.platform.logs.size} logs from Rev\\. 0 · ${"%,d".format(Locale.ROOT, wot)} WOT rows").matches(line ?: ""),
                    "the logs line: $line (hand-derived $wot WOT rows)"
                )
                if (pair.platform.ecu == data.model.EcuPlatform.ME7) {
                    assertEquals(
                        "Setpoint from plsol_w on 1 of 2 logs, plsol on 1 of 2 logs (byte resolution)",
                        state.setpointLine
                    )
                } else {
                    assertEquals(null, state.setpointLine, "MED17 has no setpoint line: the column is pvds_w")
                }
            }
        } finally {
            session?.close()
        }
    }

    private fun none(row: LdrpidPidLiterals.Row) = if (row.samples == 0) "\u2014" else "Not logged"

    private fun ComposeUiTest.awaitLoaded() {
        waitUntil(timeoutMillis = 180_000) {
            exists("ldrpid-linear-cell-0-0") || textUnder("ldrpid-log-status")?.startsWith("Error") == true
        }
        assertEquals(null, textUnder("ldrpid-log-status"), "the logs must load")
    }
}
