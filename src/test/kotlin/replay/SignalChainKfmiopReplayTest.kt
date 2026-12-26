package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import di.rememberTorqueTimingViewModel
import domain.port.CalibrationMapSlot
import domain.model.me7.Me7Checksum
import domain.port.CarLogLibraryRepository.ToolLogChoice
import org.junit.jupiter.api.Tag
import replay.OptimizerW9Interactions.applyProfile
import support.runReplayUiTest
import ui.navigation.LocalNavigationState
import ui.navigation.NavigationState
import ui.screens.signalchain.SignalChainScreen
import ui.screens.torquetiming.TorqueTimingPill
import ui.screens.torquetiming.TorqueTimingScreen
import ui.screens.torquetiming.TorqueTimingViewModel
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The KFMIOP Signal Chain hands to Torque & Timing, over the public 551M files, every write judged over the whole file.
 *
 * The expected words come from the BIN's bytes and the CSV columns alone. A KFMIOP row (0x16186, 16 rows x 11, u16
 * LSB first) is scaled where a WOT row within 250 rpm, at 3500 rpm or more, has rlsol_w under 95 % of LDRXN at
 * its own rpm (0x1DCD4, 0x1DCF4): by the mean of those rows' LDRXN over the mean of their rlsol_w, at most 1.3, and only above 1.005. A
 * scaled row is written as its words times the factor with the fraction dropped. A row whose largest word would pass
 * 65535 keeps the BIN's words and is named.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class SignalChainKfmiopReplayTest {

    private val pair = OptimizerW9.me7Pairs.single { it.label == "551M stock" }
    private val logs get() = pair.logs.map { ReplayFixtures.file(it) }
    private val rows = 16
    private val columns = 11
    private val kfmiop = 0x16186

    private class Expected(val words: List<List<Int>>, val scaled: List<Double>, val kept: List<Double>)

    private fun word(bytes: ByteArray, address: Int) =
        (bytes[address].toInt() and 0xFF) or ((bytes[address + 1].toInt() and 0xFF) shl 8)

    /** WOT rows as (rpm, rlsol_w), from ME7-Logger's own column names. A log without one of them gives no row. */
    private fun wotRows(): List<Pair<Double, Double>> = logs.flatMap { log ->
        val lines = log.readLines(Charsets.ISO_8859_1).dropWhile { !it.startsWith("TimeStamp,") }
        val names = lines.first().split(',').map { it.trim() }
        val wanted = listOf("nmot", "wdkba", "rlsol_w", "rl_w", "pssol_w", "pvdks_w").map { names.indexOf(it) }
        if (wanted.any { it < 0 }) return@flatMap emptyList()
        lines.drop(1).mapNotNull { line ->
            val cells = line.split(',')
            val values = wanted.map { cells.getOrNull(it)?.trim()?.toDoubleOrNull() ?: return@mapNotNull null }
            if (values[1] < 80.0) null else values[0] to values[2]
        }
    }

    private fun expected(bytes: ByteArray, rpmAxis: List<Double>): Expected {
        val x = (0 until 16).map { word(bytes, 0x1DCD4 + 2 * it) * 0.25 }
        val z = (0 until 16).map { word(bytes, 0x1DCF4 + 2 * it) * 0.023438 }
        fun ldrxn(rpm: Double): Double {
            if (rpm <= x.first()) return z.first()
            if (rpm >= x.last()) return z.last()
            val low = x.indexOfLast { it <= rpm }
            return z[low] + (z[low + 1] - z[low]) * (rpm - x[low]) / (x[low + 1] - x[low])
        }
        val wot = wotRows()
        assertEquals(1488, wot.size, "the pulls the figures were worked out on")
        val scaled = mutableListOf<Double>()
        val kept = mutableListOf<Double>()
        val words = (0 until rows).map { r ->
            val stock = (0 until columns).map { word(bytes, kfmiop + (r * columns + it) * 2) }
            val capped = wot.filter { (rpm, load) -> abs(rpm - rpmAxis[r]) < 250.0 && rpm >= 3500.0 && load < 0.95 * ldrxn(rpm) }
            if (capped.isEmpty()) return@map stock
            val factor = minOf(1.3, capped.map { ldrxn(it.first) }.average() / capped.map { it.second }.average())
            when {
                factor <= 1.005 -> stock
                stock.max() * factor > 65535.0 -> stock.also { kept += rpmAxis[r] }
                else -> stock.map { (it * factor).toInt() }.also { scaled += rpmAxis[r] }
            }
        }
        return Expected(words, scaled, kept)
    }

    @Test
    fun `following the torque link shows the logs' KFMIOP and one write stores exactly its words`() = session { open, app ->
        val stock = open.bytes()
        app.followTorqueLink()
        val oracle = expected(stock, app.kfmiopRpm())
        assertEquals(listOf(6000.0) to listOf(3520.0, 6520.0), oracle.scaled to oracle.kept)

        app.ui.onNodeWithTag("torque-timing-from-signal-chain").assertExists()
        assertEquals(
            "3520, 6520 rpm keep the file's torque: the load asked is above KFMIOP's maximum of 100.006 %",
            app.text("torque-timing-kept-rows"),
        )
        assertContentEquals(stock, open.bytes(), "following the link writes nothing")

        app.write()
        assertEquals("Are you sure you want to write KFMIOP and KFMIRL to the binary?", app.question)
        val written = open.bytes()
        val wrong = (0 until rows).flatMap { r ->
            (0 until columns).mapNotNull { c ->
                val at = kfmiop + (r * columns + c) * 2
                if (word(written, at) == oracle.words[r][c]) null
                else "row $r col $c holds ${word(written, at)}, expected ${oracle.words[r][c]}"
            }
        }
        assertTrue(wrong.isEmpty(), "KFMIOP after the write (scaled rows ${oracle.scaled}):\n${wrong.take(12).joinToString("\n")}")
        // Over the whole file: only the two maps named in the question and the checksums the write recalculates.
        val allowed = OptimizerKfmiopWrites.torqueRegions() + Me7Checksum.checksumByteRanges(written)
        val outside = ReplayOracles.changedOffsets(stock, written).filter { at -> allowed.none { at in it } }
        assertEquals(emptyList(), outside.map { "0x${it.toString(16)}" }, "bytes changed outside the named maps")
        app.ui.onNodeWithTag("torque-timing-from-signal-chain").assertDoesNotExist()
    }

    @Test
    fun `taking it back restores the page and leaves nothing to write`() = session { open, app ->
        val stock = open.bytes()
        app.followTorqueLink()
        app.ui.onNodeWithTag("torque-timing-take-back").performScrollTo().performClick()
        app.ui.waitForIdle()

        app.ui.onNodeWithTag("torque-timing-from-signal-chain").assertDoesNotExist()
        assertTrue(!app.torque.uiState.value.kfmiopState.actedOnKfmiop, "nothing on the page is acted on")
        assertEquals(null, app.torque.uiState.value.kfmiopState.kfmiopWrite)
        assertContentEquals(stock, open.bytes())
    }

    @Test
    fun `what the tuner types on the page replaces the handed map, and one write equals the page's own`() {
        lateinit var throughChain: ByteArray
        session { open, app ->
            app.followTorqueLink()
            app.type("kfmiop-target-boost-pressure", "1900")
            app.ui.onNodeWithTag("torque-timing-from-signal-chain").assertDoesNotExist()
            app.write()
            throughChain = open.bytes()
        }
        session { open, app ->
            val stock = open.bytes()
            app.openTorqueDirectly()
            app.type("kfmiop-target-boost-pressure", "1900")
            app.write()
            val alone = open.bytes()
            assertTrue(!alone.contentEquals(stock), "the typed target must change the file")
            assertContentEquals(alone, throughChain, "the page alone and the page after the chain write the same file")
        }
    }

    @Test
    fun `opening the page without following the link changes nothing on it`() = session { open, app ->
        val stock = open.bytes()
        app.awaitChain()
        app.openTorqueDirectly()

        app.ui.onNodeWithTag("torque-timing-from-signal-chain").assertDoesNotExist()
        assertEquals(null, app.torque.uiState.value.kfmiopState.kfmiopWrite)
        assertContentEquals(stock, open.bytes())
    }

    @Test
    fun `another choice of logs drops the handed map`() = session { open, app ->
        val stock = open.bytes()
        app.followTorqueLink()
        val car = open.fixture.openCar!!
        val library = open.fixture.logLibrary
        val kept = library.listCar(car).values.flatten().first().id
        library.setChoice(car.id, "optimizer", ToolLogChoice(library.defaultRevision(car)!!.number, setOf(kept)))
        app.ui.waitUntil(timeoutMillis = 60_000) { app.torque.uiState.value.kfmiopState.handoff == null }
        app.ui.waitForIdle()

        app.ui.onNodeWithTag("torque-timing-from-signal-chain").assertDoesNotExist()
        assertEquals(null, app.torque.uiState.value.kfmiopState.kfmiopWrite)
        assertContentEquals(stock, open.bytes())
    }

    /** The two pages in one window, sharing the car's Torque & Timing as the app does. */
    private class App(val ui: ComposeUiTest, private val navigation: NavigationState) {
        var onTorque by mutableStateOf(false)
        lateinit var torque: TorqueTimingViewModel
        lateinit var question: String

        fun awaitChain() {
            ui.waitUntil(timeoutMillis = 60_000) {
                ui.onAllNodes(hasTestTag("sc-headline")).fetchSemanticsNodes().isNotEmpty()
            }
        }

        fun followTorqueLink() {
            awaitChain()
            ui.onNodeWithTag("sc-link-TORQUE").performScrollTo().performClick()
            ui.waitForIdle()
            openTorqueDirectly()
        }

        fun openTorqueDirectly() {
            onTorque = true
            ui.waitForIdle()
        }

        fun text(tag: String): String? = ui.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes()
            .firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

        fun kfmiopRpm(): List<Double> = torque.uiState.value.kfmiopState.normalizedKfmiop!!.yAxis.toList()

        fun type(tag: String, value: String) {
            ui.onNodeWithTag(tag).performScrollTo().performTextReplacement(value)
            ui.waitForIdle()
        }

        fun write() {
            torque.requestWrite()
            ui.waitUntil(timeoutMillis = 60_000) {
                ui.onAllNodes(hasTestTag("write-confirm-yes")).fetchSemanticsNodes().isNotEmpty()
            }
            question = with(TunerSession404e) { ui.allTexts() }.single { "to the binary" in it }
            ui.onNodeWithTag("write-confirm-yes").performClick()
            ui.waitForIdle()
        }
    }

    private fun session(test: (ReplaySession, App) -> Unit) {
        var directory: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val open = DraftSessions.open(ReplayFixtures.file(pair.xdf), ReplayFixtures.file(pair.bin), family = pair.platform)
                    .also { session = it }
                applyProfile(pair)
                directory = OptimizerW9Interactions.logDirectory(logs)
                OptimizerW9Interactions.openCarWithLogs(directory!!)
                assertTrue(open.fixture.findMap(CalibrationMapSlot.KFMIOP) != null, "KFMIOP is assigned")
                val navigation = NavigationState(initialEcuPlatform = pair.platform, initialCarOpen = true)
                runReplayUiTest(testTimeout = 10.minutes) {
                    val app = App(this, navigation)
                    setContent {
                        open.fixture.ProvideKoin {
                            CompositionLocalProvider(LocalNavigationState provides navigation) {
                                app.torque = rememberTorqueTimingViewModel()
                                if (app.onTorque) {
                                    TorqueTimingScreen(navState = null, viewModel = app.torque, initialPill = TorqueTimingPill.KFMIOP)
                                } else {
                                    SignalChainScreen(torqueViewModel = app.torque)
                                }
                            }
                        }
                    }
                    test(open, app)
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                directory?.deleteRecursively()
            }
        }
    }
}
