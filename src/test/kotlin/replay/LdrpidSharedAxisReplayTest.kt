package replay

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import org.junit.jupiter.api.Tag
import replay.LdrpidW4Interactions.cells
import replay.LdrpidW4Interactions.loadLogs
import replay.LdrpidW4Interactions.openLdrpid
import replay.LdrpidW4Interactions.openTab
import replay.LdrpidW4Interactions.showApp
import replay.LdrpidW4Interactions.textUnder
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runReplayUiTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * On the 404H and 404L, KFLDIMX and its low-valve-lift map read one load axis. LDRPID moves that axis, so its write
 * has to take the other map along, resampled onto the new breakpoints; the writer refuses KFLDIMX alone.
 *
 * Addresses, sizes and factors are the definitions' own (`<EMBEDDEDDATA>`, `<MATH>`; file offset = address - 0x980000).
 * What the BIN must hold is worked out here from its words, not read back through MxT.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class LdrpidSharedAxisReplayTest {

    private class Ecu(val name: String, val xdf: String, val bin: String, val z: Int, val lowLiftZ: Int, val loadAxis: Int)

    @Test
    @RequiresPrivateTestData
    fun `KFLDIMX from the logs is written on the 404H together with the low valve lift map on its load axis`() =
        session(Ecu("404H", "example/med17/404H/404H_normal.xdf", "example/med17/404H/MED17_1_62_STOCK.bin", 0x54C4E, 0x5499A, 0x5667A))

    @Test
    @RequiresPrivateTestData
    fun `KFLDIMX from the logs is written on the 404L together with the low valve lift map on its load axis`() =
        session(Ecu("404L", "example/med17/404L/404L_normal.xdf", "example/med17/404L/MED17_1_62_8S0907404L__0001_STOCK.bin", 0x55766, 0x554B2, 0x57192))

    private fun session(ecu: Ecu) {
        val logs = LdrpidW4Interactions.logDirectory(LOGS.map(PrivateTestData::file))
        var session: ReplaySession? = null
        try {
            val open = DraftSessions.open(PrivateTestData.file(ecu.xdf), PrivateTestData.file(ecu.bin), family = EcuPlatform.MED17).also { session = it }
            ReplayHarness.currentFixture().applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json")
            val stock = open.bytes()
            val chooser = FakeFileChooser()
            runReplayUiTest(size = Size(1600f, 1600f), testTimeout = 5.minutes) {
                showApp(chooser, mutableStateOf(0))
                openLdrpid()
                loadLogs(chooser, logs, "Load DS1 Logs")
                openTab("KFLDIMX")
                val shown = cells("ldrpid-kfldimx", ROWS, COLS)
                val (listed, status) = write()
                assertEquals("Written", status, "${ecu.name}: KFLDIMX write status")
                assertTrue(LOW_LIFT in listed.orEmpty(), "${ecu.name}: the confirmation names the map on the same axis: $listed")

                val written = open.bytes()
                val oldLoad = words(stock, ecu.loadAxis, COLS); val newLoad = words(written, ecu.loadAxis, COLS)
                assertNotEquals(oldLoad, newLoad, "${ecu.name}: these logs give KFLDIMX other load breakpoints")
                for (r in 0 until ROWS) {
                    val duty = words(written, ecu.z + r * ROW_BYTES, COLS)
                    for (c in 0 until COLS) {
                        val cell = shown[r][c].toDouble()
                        assertTrue(abs(duty[c] * DUTY - cell) <= DUTY + SHOWN, "${ecu.name}: KFLDIMX[$r][$c] shows $cell, the BIN holds ${duty[c] * DUTY}")
                    }
                    // The low-lift map keeps its curve: its stock row read at the new breakpoints, held at both ends.
                    val before = words(stock, ecu.lowLiftZ + r * ROW_BYTES, COLS); val after = words(written, ecu.lowLiftZ + r * ROW_BYTES, COLS)
                    for (c in 0 until COLS) {
                        val want = at(newLoad[c].toDouble(), oldLoad, before)
                        assertTrue(abs(after[c] - want) <= 1.0, "${ecu.name}: low valve lift [$r][$c]: ${after[c]} counts, its stock curve gives $want at ${newLoad[c] * LOAD} hPa")
                    }
                }
                val mine = listOf(ecu.z until ecu.z + ROWS * ROW_BYTES, ecu.lowLiftZ until ecu.lowLiftZ + ROWS * ROW_BYTES, ecu.loadAxis until ecu.loadAxis + ROW_BYTES)
                val strays = stock.indices.filter { i -> stock[i] != written[i] && mine.none { i in it } }
                assertTrue(strays.isEmpty(), "${ecu.name}: bytes outside the two maps and their axis changed: ${strays.take(5).map { "0x%x".format(it) }}")
            }
        } finally {
            try { session?.close() } finally { logs.deleteRecursively() }
        }
    }

    /** Presses "Write KFLDIMX", confirms, and gives the maps the dialog listed and the status line after it. */
    private fun ComposeUiTest.write(): Pair<String?, String?> {
        onNodeWithTag("ldrpid-write-kfldimx").assertIsEnabled().performClick()
        waitForIdle()
        val listed = textUnder("shared-axis-affected-list")
        mainClock.autoAdvance = false // the success line goes after 3 s
        try {
            onNode(hasText("Yes") or hasText("Write anyway")).performClick()
            mainClock.advanceTimeBy(500)
            return listed to textUnder("ldrpid-kfldimx-write-status")
        } finally {
            mainClock.autoAdvance = true
            waitForIdle()
        }
    }

    private companion object {
        const val ROWS = 16
        const val COLS = 12
        const val ROW_BYTES = COLS * 2
        const val DUTY = 0.005 // % per count
        const val LOAD = 0.0390625 // hPa per count
        const val SHOWN = 0.0051 // the table shows two decimals
        const val LOW_LIFT = "LDR I controller limitation map during low valve lift"
        val LOGS = listOf(
            "example/med17/logs/2024-05-19_00.38.06_log.csv",
            "example/med17/logs/2024-10-25_17.50.39_log.csv",
            "example/med17/logs/2025-01-21_16.24.32_log(1).csv",
        )

        /** Unsigned 16-bit little-endian words, as the TriCore stores them. */
        fun words(bytes: ByteArray, at: Int, count: Int): List<Int> =
            List(count) { (bytes[at + 2 * it].toInt() and 0xFF) or ((bytes[at + 2 * it + 1].toInt() and 0xFF) shl 8) }

        fun at(x: Double, xs: List<Int>, ys: List<Int>): Double {
            if (x <= xs.first()) return ys.first().toDouble()
            if (x >= xs.last()) return ys.last().toDouble()
            val i = xs.indexOfLast { it <= x }
            return ys[i] + (x - xs[i]) / (xs[i + 1] - xs[i]) * (ys[i + 1] - ys[i])
        }
    }
}
