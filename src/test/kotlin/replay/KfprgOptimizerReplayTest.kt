package replay

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import data.parser.me7log.Me7LogParser
import domain.math.map.Map3d
import domain.model.optimizer.OptimizerCalculator
import org.junit.jupiter.api.Tag
import replay.OptimizerW9Interactions.applyProfile
import replay.OptimizerW9Interactions.awaitAnalysis
import replay.OptimizerW9Interactions.openTab
import support.GlobalTestStateSnapshot
import ui.screens.optimizer.OptimizerScreen
import java.io.File
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The Optimizer screen's "KFPRG solver suggests N hPa" on the two committed public 551M logs, through the
 * app's own wiring (#219, #221): the 5120 BIN and its XDF opened as a car's draft, the logs imported, the
 * "2x value" KFURL table named in the setup (as [OptimizerChainReplayTest] does), the screen rendered.
 *
 * The expected N is the closed-form least-squares KFPRG over the screen's own 1488 WOT rows, for the KFURL the
 * KFURL Solver card shows and the stock KFPBRK, from the ME7 Funktionsrahmen (me7-internal me7/me7-raw.txt):
 *
 *     rl = (ps * fpbrkds - KFPRG * pu / 1013) * KFURL * ftbr      (l.53540-53580, l.54322; no vpsspls, l.130343)
 *     KFPRG* = sum(fho * (ps * fpbrkds * c - rl)) / (c * sum(fho^2)),  c = KFURL * ftbr,  fho = pu / 1013
 *
 * The solver's 1 hPa grid lands on round(KFPRG*). Deriving N from the KFURL on screen keeps the test valid
 * whatever the KFURL Solver finds: before #219 the screen shows 194.0 for KFURL 0.0900, and for a KFURL past
 * about 0.091 the optimum is past the old 200 hPa search limit (#221).
 *
 * Stock KFPBRK of 8D0907551M-002_5120-stock_map-nyet.bin (identical in 8D0907551M-0002.bin), decoded by hand:
 * x = rl % at 0x1BB3A (u16 little-endian, x 0.023438), y = rpm at 0x1BB26 (x 0.25), z at 0x1BB4E (x 0.000030517578125 =
 * 1/32768, Bosch's DAMOS factor since #192; it was 0.000031 and read every cell 1.6 % high): word 32768 = 1.0 in every cell
 * except the three rows set in [stockKfpbrk] (words 33152, 33280, 33408 and 33536).
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class KfprgOptimizerReplayTest {

    private val ftbr = 273.0 / (20.0 + 76.0 * 0.02 + 273.0) * (20.0 + 673.425) / 731.334

    private fun stockKfpbrk(): Map3d {
        val loads = arrayOf(40.0, 60.0, 80.0, 90.0, 100.0, 110.0, 120.0, 130.0, 140.0, 170.0)
        val rpms = arrayOf(680.0, 1000.0, 1280.0, 1520.0, 2000.0, 2520.0, 3000.0, 3800.0, 5000.0, 6000.0)
        // word / 32768: 32768 = 1.0, 33152 = 1.01171875, 33280 = 1.015625, 33408 = 1.01953125, 33536 = 1.0234375
        val z = Array(10) { Array(10) { 1.0 } }
        z[5][8] = 1.01953125; z[5][9] = 1.01953125
        z[6][4] = 1.015625; for (c in 5..9) z[6][c] = 1.01953125
        z[7][3] = 1.01171875; for (c in 4..9) z[7][c] = 1.0234375
        return Map3d(loads, rpms, z)
    }

    private fun bilinear(map: Map3d, x: Double, y: Double): Double {
        fun cell(axis: Array<Double>, v: Double): Pair<Int, Double> {
            val c = v.coerceIn(axis.first(), axis.last())
            val i = (0 until axis.size - 1).first { c <= axis[it + 1] }
            return i to (c - axis[i]) / (axis[i + 1] - axis[i])
        }
        val (xi, xf) = cell(map.xAxis, x)
        val (yi, yf) = cell(map.yAxis, y)
        val z = map.zAxis
        val lo = z[yi][xi] + (z[yi][xi + 1] - z[yi][xi]) * xf
        val hi = z[yi + 1][xi] + (z[yi + 1][xi + 1] - z[yi + 1][xi]) * xf
        return lo + (hi - lo) * yf
    }

    private fun closedFormKfprg(entries: List<OptimizerCalculator.WotLogEntry>, kfurl: Double): Double {
        val kfpbrk = stockKfpbrk()
        val c = kfurl * ftbr
        var num = 0.0
        var den = 0.0
        for (e in entries) {
            val fho = e.barometricPressure / 1013.0
            val fp = bilinear(kfpbrk, e.actualLoad, e.rpm)
            num += fho * (e.actualMap * fp * c - e.actualLoad)
            den += c * fho * fho
        }
        return num / den
    }

    /** RMSE (% load) of the FR relation at [kfprg] over [entries], for the stock KFPBRK. */
    private fun rmse(entries: List<OptimizerCalculator.WotLogEntry>, kfurl: Double, kfprg: Double): Double {
        val kfpbrk = stockKfpbrk()
        val sum = entries.sumOf { e ->
            val fp = bilinear(kfpbrk, e.actualLoad, e.rpm)
            val rl = (e.actualMap * fp - kfprg * e.barometricPressure / 1013.0) * kfurl * ftbr
            (rl - e.actualLoad) * (rl - e.actualLoad)
        }
        return Math.sqrt(sum / entries.size)
    }

    private fun ComposeUiTest.textContaining(fragment: String): String? =
        onAllNodes(hasText(fragment, substring = true), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
            ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

    @Test
    fun `551M Optimizer KFPRG suggestion is the closed-form fit for the shown KFURL, past the old limit when it is`() {
        val pair = OptimizerW9.me7Pairs.single { "5120" in it.bin }
        val globalState = GlobalTestStateSnapshot.capture()
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                session = DraftSessions.open(ReplayFixtures.file(pair.xdf), ReplayFixtures.file(pair.bin), family = pair.platform)
                applyProfile(pair)
                val logFiles = pair.logs.map { ReplayFixtures.file(it) }
                for (f in logFiles) assertTrue(f.exists(), "the committed fixture ${f.path} must exist")
                val directory = OptimizerW9Interactions.logDirectory(logFiles).also { logs = it }
                OptimizerW9Interactions.openCarWithLogs(directory)

                // The rows the screen analyses, read the way it reads them (a reader only: no maths is taken from it)
                val values = Me7LogParser().parseLogFiles(Me7LogParser.LogType.OPTIMIZER, logFiles) { _, _ -> }
                val entries = OptimizerCalculator.filterWotEntries(values, 80.0)
                assertEquals(pair.wotRows, entries.size, "WOT rows")

                runComposeUiTest(testTimeout = 10.minutes) {
                    setContent { OptimizerScreen() }
                    waitForIdle()
                    awaitAnalysis(pair.wotRows)
                    openTab("Details")

                    val kfurlText = textContaining("Optimal KFURL (scalar):")
                    assertNotNull(kfurlText, "the KFURL Solver card is not shown (error reduction not above 5 %)")
                    val kfurl = kfurlText.substringAfter(":").trim().toDouble()
                    val exact = closedFormKfprg(entries, kfurl)
                    assertTrue(exact > 0.0 && exact < 400.0, "the oracle is inside the search range: $exact")
                    val expected = exact.roundToInt().toDouble()

                    // The Optimizer shows the line only when it cuts the VE RMSE by more than 5 % against the default 70 hPa.
                    // At KFURL 0.0900 (the KFURL Solver's value today) the cut is 4.6 %, so the line is not shown.
                    val reduction = (rmse(entries, kfurl, 70.0) - rmse(entries, kfurl, expected)) / rmse(entries, kfurl, 70.0) * 100.0
                    val suggestion = textContaining("KFPRG solver suggests")
                    val shown = suggestion?.let { Regex("""KFPRG solver suggests ([0-9.]+) hPa""").find(it)?.groupValues?.get(1)?.toDouble() }
                    if (reduction > 5.0) {
                        assertEquals(expected, shown, "KFPRG shown for KFURL $kfurl, oracle ${"%.2f".format(exact)}, $reduction % cut")
                    } else {
                        assertEquals(null, shown, "no KFPRG line below the 5 % gate (KFURL $kfurl, oracle ${"%.2f".format(exact)}, $reduction % cut): $suggestion")
                    }
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
                globalState.restore()
                // The setup's KFURL table is named by applyProfile; the next test starts with none named.
                data.preferences.kfurl.KfurlPreferences.setSelectedMap(null)
            }
        }
    }
}
