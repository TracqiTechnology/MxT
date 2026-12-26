package replay

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.jupiter.api.Tag
import replay.LdrpidW4.DRL_COLS
import replay.LdrpidW4.ROWS
import replay.LdrpidW4Interactions.applyProfile
import replay.LdrpidW4Interactions.cells
import replay.LdrpidW4Interactions.exists
import replay.LdrpidW4Interactions.openLdrpid
import replay.LdrpidW4Interactions.showApp
import support.runReplayUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Boost Control as a tuner finds it: "At 20 °C" on. The 551M reads two of the owner's own pulls, logged with tans
 * from 29 to 63 °C. The expected means are worked out from the CSV rows by
 * `src/test/resources/ldrpid/derive_ldrpid_tans.py`, not by MxT.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class LdrpidTansReplayTest {

    private data class Cell(val row: Int, val column: Int, val psi: String)

    private val cellsAt20C = listOf(
        Cell(1, 9, "0.71"),
        Cell(2, 9, "1.02"),
        Cell(3, 7, "0.83"),
        Cell(3, 8, "0.69"),
        Cell(3, 9, "1.13"),
        Cell(4, 1, "1.01"),
        Cell(4, 2, "1.23"),
        Cell(4, 6, "1.48"),
        Cell(4, 7, "1.2"),
        Cell(4, 8, "0.72"),
        Cell(4, 9, "1.5"),
        Cell(5, 1, "1.44"),
        Cell(5, 2, "1.6"),
        Cell(5, 3, "1.77"),
        Cell(5, 6, "1.93"),
        Cell(5, 7, "1.5"),
        Cell(5, 8, "1.44"),
        Cell(5, 9, "2.25"),
        Cell(6, 1, "1.7"),
        Cell(6, 2, "2.41"),
        Cell(6, 3, "2.49"),
        Cell(6, 5, "0.3"),
        Cell(6, 9, "3.11"),
        Cell(7, 0, "3.11"),
        Cell(7, 1, "2.38"),
        Cell(7, 2, "3.44"),
        Cell(7, 3, "3.64"),
        Cell(7, 9, "3.89"),
        Cell(8, 0, "4.59"),
        Cell(8, 1, "4.55"),
        Cell(8, 8, "6.99"),
        Cell(8, 9, "6.59"),
        Cell(9, 0, "6.14"),
        Cell(9, 8, "8.02"),
        Cell(9, 9, "9.29"),
        Cell(10, 9, "16.02"),
        Cell(11, 6, "29.69"),
        Cell(11, 7, "28.84"),
        Cell(11, 8, "28.51"),
        Cell(11, 9, "24.47"),
        Cell(12, 6, "31.92"),
        Cell(12, 7, "31.94"),
        Cell(12, 8, "31.31"),
        Cell(13, 6, "32.53"),
        Cell(13, 7, "32.93"),
        Cell(13, 8, "33.26"),
        Cell(14, 4, "31.48"),
        Cell(14, 6, "32.39"),
        Cell(14, 8, "33.34"),
        Cell(14, 9, "33.51"),
        Cell(15, 5, "32.57"),
        Cell(15, 8, "33.81")
    )

    @Test
    fun `the measured boost of real warm pulls is pooled at 20 degrees without being asked`() {
        val pair = LdrpidW4.me7Pairs().first()
        val session = DraftSessions.open(
            ReplayFixtures.file(pair.platform.xdf), ReplayFixtures.file(pair.bin), family = pair.platform.ecu
        )
        val logs = LdrpidW4Interactions.logDirectory(pair.platform.logs.map(ReplayFixtures::file))
        try {
            applyProfile(pair)
            val chooser = FakeFileChooser()
            runReplayUiTest(size = Size(1480f, 1080f), testTimeout = 5.minutes) {
                showApp(chooser, mutableStateOf(0))
                openLdrpid()
                openView("Measured")
                with(RevisionLogsInteractions) { provideLogs(chooser, logs.listFiles()!!.toList()) }
                waitUntil(timeoutMillis = 180_000) { exists("ldrpid-linear-cell-0-0") }

                onNodeWithTag("ldrpid-options-toggle").performClick()
                waitForIdle()
                assertEquals(
                    ToggleableState.On,
                    onNodeWithTag("ldrpid-at-20c").fetchSemanticsNode()
                        .config.getOrNull(SemanticsProperties.ToggleableState),
                    "At 20 °C is on unless it is turned off"
                )
                assertTrue(!exists("ldrpid-without-tans"), "every row of these logs has tans")

                val shown = cells("ldrpid-nonlinear", ROWS, DRL_COLS)
                val wrong = cellsAt20C.filter { shown[it.row][it.column] != it.psi }
                    .map { "row ${it.row} column ${it.column}: ${shown[it.row][it.column]}, expected ${it.psi}" }
                assertEquals(emptyList(), wrong, "measured boost at 20 °C, psi")
            }
        } finally {
            try {
                session.close()
            } finally {
                logs.deleteRecursively()
            }
        }
    }
}
