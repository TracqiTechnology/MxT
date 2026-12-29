package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import di.ProvideCarScope
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import di.rememberLdrpidViewModel
import di.rememberSignalChainViewModel
import di.rememberTorqueTimingViewModel
import di.rememberVeModelViewModel
import domain.port.BinWriteOutcome
import ui.screens.ldrpid.BoostControlView
import ui.screens.ldrpid.LdrpidScreen
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.signalchain.SignalChainViewModel
import ui.screens.vemodel.VeModelScreen
import ui.screens.vemodel.VeModelViewModel
import data.project.CarContext
import data.project.ProjectStore
import data.project.draft.DraftCar
import di.MxTKoin
import domain.port.CalibrationMapSlot
import domain.model.me7.Me7Checksum
import domain.port.CarLogLibraryRepository.ToolLogChoice
import domain.session.CarFlowService
import domain.session.StepStatus
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.SIGNAL_CHAIN
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import replay.OptimizerW9Interactions.applyProfile
import support.firstWriteCopy
import support.runReplayUiTest
import ui.navigation.LocalNavigationState
import ui.navigation.NavigationState
import ui.screens.signalchain.SignalChainScreen
import ui.screens.torquetiming.TorqueTimingPill
import ui.screens.torquetiming.TorqueTimingScreen
import ui.screens.torquetiming.TorqueTimingViewModel
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * What Signal Chain writes, and the KFMIOP it hands to Torque & Timing, over the public 551M files: every write is
 * judged over the whole file.
 *
 * The expected words come from the BIN's bytes and the CSV columns alone. A KFMIOP row (0x16186, 16 rows x 11, u16
 * LSB first) is scaled where a WOT row within 250 rpm, at 3500 rpm or more, has rlsol_w under 95 % of LDRXN at
 * its own rpm (0x1DCD4, 0x1DCF4): by the mean of those rows' LDRXN over the mean of their rlsol_w, at most 1.3, and only above 1.005. A
 * scaled row is written as its words times the factor with the fraction dropped. A row whose largest word would pass
 * 65535 keeps the BIN's words and is named.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class SignalChainWriteReplayTest {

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
                else -> stock.map { Math.rint(it * factor).toInt() }.also { scaled += rpmAxis[r] }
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
    fun `a torque handoff alone gives Signal Chain no dot`() = session { open, app ->
        val before = open.bytes()
        chooseVeForScan(open, selected = false)
        app.awaitWritableSteps("TORQUE")
        assertEquals(StepStatus.NONE, signalChainStatus(open, app))
        assertContentEquals(before, open.bytes())
    }

    @Test
    fun `a torque handoff does not mask ready VE writes on Signal Chain`() = session { open, app ->
        val before = open.bytes()
        chooseVeForScan(open, selected = true)
        app.awaitWritableSteps("TORQUE", "VE")
        assertEquals(StepStatus.READY, signalChainStatus(open, app))
        assertContentEquals(before, open.bytes())
    }

    @Test
    fun `written VE maps give Signal Chain a lime dot while the torque handoff waits`() = session { open, app ->
        chooseVeForScan(open, selected = true)
        app.awaitWritableSteps("TORQUE", "VE")
        val before = open.bytes()
        app.ui.onNodeWithTag("sc-tick-TORQUE").performClick()
        app.writeBand()
        app.awaitWritableSteps("TORQUE")
        assertTrue(!before.contentEquals(open.bytes()), "The VE write must change the draft")
        assertEquals(StepStatus.DONE, signalChainStatus(open, app))
    }

    private fun chooseVeForScan(open: ReplaySession, selected: Boolean) {
        val fixture = open.fixture
        val car = checkNotNull(fixture.openCar)
        val library = fixture.logLibrary
        val default = checkNotNull(library.defaultRevision(car)).number
        val ids = if (selected) library.listCarCached(car).byRevision.values.flatten().map { it.id }.toSet() else emptySet()
        library.setChoice(car.id, "ldrpid", ToolLogChoice(default, emptySet()))
        library.setChoice(car.id, "ve-model", ToolLogChoice(default, ids))
    }

    private fun signalChainStatus(open: ReplaySession, app: App): StepStatus {
        val fixture = open.fixture
        val (scope, _) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(checkNotNull(fixture.openCar)))
        return try {
            val scanner = scope.get<CarFlowService>()
            scanner.start()
            app.ui.waitUntil(timeoutMillis = 60_000) { scanner.state.value.settled }
            scanner.state.value.status(SIGNAL_CHAIN)
        } finally {
            scope.close()
        }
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

    /** What the three pages' own write buttons store after the chain's torque link, one after the other. */
    private fun throughThePages(tick: Set<String>, typed: (App) -> Unit = {}): ByteArray {
        lateinit var bytes: ByteArray
        session { open, app ->
            if ("TORQUE" in tick) {
                app.followTorqueLink()
                app.write()
            }
            if ("VE" in tick) app.writeOnPage(Page.VE)
            if ("BOOST" in tick) {
                app.open(Page.BOOST)
                typed(app)
                app.writeOnPage(Page.BOOST)
            }
            bytes = open.bytes()
        }
        return bytes
    }

    @Test
    fun `one write from the chain stores what the three pages store`() {
        val pages = throughThePages(setOf("TORQUE", "VE", "BOOST"))
        session { open, app ->
            val stock = open.bytes()
            app.awaitBand()
            app.writeBand()
            val written = open.bytes()
            assertEquals("Write KFMIOP, KFMIRL, KFURL, KFPRG, KFPBRK, KFLDRL and KFLDIMX to Rev. 1?", app.question)
            assertTrue(!written.contentEquals(stock), "the band writes")
            assertContentEquals(pages, written, "one write from the chain and the pages' own writes")
        }
    }

    @Test
    fun `an unticked step is not written`() {
        val pages = throughThePages(setOf("TORQUE", "BOOST"))
        session { open, app ->
            app.awaitBand()
            app.ui.onNodeWithTag("sc-tick-VE").performClick()
            app.ui.waitForIdle()
            app.writeBand()
            assertContentEquals(pages, open.bytes())
        }
    }

    @Test
    fun `saying no writes nothing and takes the KFMIOP back`() = session { open, app ->
        val stock = open.bytes()
        app.awaitBand()
        app.pressBand()
        app.ui.onNodeWithTag("write-confirm-no").performClick()
        app.ui.waitForIdle()

        assertContentEquals(stock, open.bytes())
        assertEquals(null, app.torque.uiState.value.kfmiopState.handoff)
    }

    private val draftChanged = "The draft changed while the question was open. Nothing was written."

    private fun draftCar(open: ReplaySession) =
        open.fixture.openCar!!.let { DraftCar(it.id, open.fixture.store.carDir(it.id)) }

    /**
     * Rev. 1 is finished while the question about it is open and Rev. 2, byte for byte the same, is started. The pages
     * read Rev. 2 and would write the same maps, so only the draft differs from what was asked. The yes belongs to
     * Rev. 1: it writes nowhere, and no page counts it as written.
     */
    @Test
    fun `a yes to one draft writes nothing into the draft that replaced it`() = session { open, app ->
        val car = draftCar(open)
        app.awaitBand()
        app.ui.onNodeWithTag("sc-tick-TORQUE").performClick()
        app.ui.waitForIdle()
        app.pressBand()
        open.fixture.drafts.finish(car, "bench")
        val second = open.fixture.drafts.create(car)
        assertEquals(2, second.number)
        val finished = open.fixture.store.revisionBin(car.id, 1)
        val untouched = finished.readBytes()
        assertContentEquals(untouched, second.binFile.readBytes(), "the two are byte-identical")
        app.awaitPagesRead(open, second.binFile, listOf("VE", "BOOST"))
        val stillAsked = with(TunerSession404e) { app.ui.allTexts() }.single { "Write " in it && it.endsWith("?") }

        app.ui.onNodeWithTag("write-confirm-yes").performClick()
        app.ui.waitForIdle()

        assertContentEquals(untouched, second.binFile.readBytes(), "Rev. 2")
        assertContentEquals(untouched, finished.readBytes(), "Rev. 1")
        assertEquals("Write KFURL, KFPRG, KFPBRK, KFLDRL and KFLDIMX to Rev. 1?", stillAsked)
        app.ui.onNodeWithText(draftChanged).assertIsDisplayed()
        assertEquals(null, app.chain.band.value.outcome, "no write was made")
        assertEquals(null, app.veModel.uiState.value.writeOutcome, "VE Model")
        assertEquals(null, app.boost.uiState.value.writeOutcome, "Boost Control")

        // Asked again, the question is about Rev. 2 and its yes writes there.
        app.writeBand()
        assertEquals("Write KFURL, KFPRG, KFPBRK, KFLDRL and KFLDIMX to Rev. 2?", app.question)
        assertTrue(!untouched.contentEquals(second.binFile.readBytes()), "Rev. 2 is written")
        assertContentEquals(untouched, finished.readBytes(), "Rev. 1 stays as it was finished")
    }

    /**
     * What mxt_project can do while the question is open: the draft is discarded and another is started from another
     * revision. It has the same number and the same file, so only its parent and its creation time tell them apart.
     */
    @Test
    fun `a yes to a draft replaced from another revision writes nothing and takes the KFMIOP back`() = session { open, app ->
        val car = draftCar(open)
        val stock = open.fixture.store.revisionBin(car.id, 0).readBytes()
        open.fixture.drafts.finish(car, "bench")
        val asked = open.fixture.drafts.create(car)
        assertEquals(2 to 1, asked.number to asked.parent)
        // Signal Chain reads its own revision's logs until the tuner picks others.
        val library = open.fixture.logLibrary
        val logCar = open.fixture.openCar!!
        val ids = library.listCar(logCar).values.flatten().map { it.id }.toSet()
        library.setChoice(logCar.id, "optimizer", ToolLogChoice(library.defaultRevision(logCar)!!.number, ids))
        app.awaitBand()
        app.pressBand()
        open.fixture.drafts.discard(car)
        val next = open.fixture.drafts.create(car, fromParent = 0)
        assertEquals(2 to 0, next.number to next.parent)
        assertEquals(asked.binFile, next.binFile, "the same file")
        assertContentEquals(stock, next.binFile.readBytes(), "byte-identical")
        app.awaitPagesRead(open, next.binFile, listOf("TORQUE", "VE", "BOOST"))

        app.ui.onNodeWithTag("write-confirm-yes").performClick()
        app.ui.waitForIdle()

        assertContentEquals(stock, next.binFile.readBytes(), "the new draft")
        assertContentEquals(stock, open.fixture.store.revisionBin(car.id, 1).readBytes(), "Rev. 1")
        app.ui.onNodeWithText(draftChanged).assertIsDisplayed()
        assertEquals(null, app.torque.uiState.value.kfmiopState.handoff, "the KFMIOP handed over for that question")
        assertEquals(null, app.veModel.uiState.value.writeOutcome, "VE Model")
        assertEquals(null, app.boost.uiState.value.writeOutcome, "Boost Control")

        app.awaitBand()
        app.writeBand()
        assertEquals("Write KFMIOP, KFMIRL, KFURL, KFPRG, KFPBRK, KFLDRL and KFLDIMX to Rev. 2?", app.question)
        assertTrue(!stock.contentEquals(next.binFile.readBytes()), "the new draft is written")
    }

    @Test
    fun `a cell typed on Boost Control is what the chain writes`() {
        val cell = "ldrpid-kfldrl-calculated-cell-12-5"
        val type: (App) -> Unit = { app ->
            app.boost.selectView(BoostControlView.LINEARIZATION)
            app.ui.waitUntil(timeoutMillis = 60_000) {
                app.ui.onAllNodes(hasTestTag(cell)).fetchSemanticsNodes().isNotEmpty()
            }
            with(ComposeInteractions) { app.ui.editCell(cell, "60.00") }
        }
        val asMeasured = throughThePages(setOf("BOOST"))
        val typedOnThePage = throughThePages(setOf("BOOST"), type)
        assertTrue(!asMeasured.contentEquals(typedOnThePage), "the typed cell must change what is written")
        session { open, app ->
            app.awaitBand()
            app.open(Page.BOOST)
            type(app)
            app.open(Page.CHAIN)
            app.ui.onNodeWithTag("sc-tick-TORQUE").performClick()
            app.ui.onNodeWithTag("sc-tick-VE").performClick()
            app.ui.waitForIdle()
            app.writeBand()
            assertContentEquals(typedOnThePage, open.bytes())
        }
    }

    @Test
    fun `opening Boost Control does not read again the logs Signal Chain handed it`() = session { _, app ->
        app.awaitBand()
        val read = assertNotNull(app.boost.uiState.value.proposal, "Signal Chain's logs were not read for Boost Control")
        app.open(Page.BOOST)
        assertSame(read, app.boost.uiState.value.proposal, "The same logs were read again when the page opened")
    }

    @Test
    fun `a change of logs on Signal Chain drops the map handed to the page, also while the page is closed`() =
        session { open, app ->
            app.followTorqueLink()
            app.open(Page.CHAIN)
            val car = open.fixture.openCar!!
            val library = open.fixture.logLibrary
            val kept = library.listCar(car).values.flatten().first().id
            val before = app.chain.uiState.value.outcome
            library.setChoice(car.id, "optimizer", ToolLogChoice(library.defaultRevision(car)!!.number, setOf(kept)))
            app.ui.waitUntil(timeoutMillis = 60_000) {
                val state = app.chain.uiState.value
                !state.analysing && state.outcome != null && state.outcome !== before
            }
            app.ui.waitForIdle()

            assertEquals(null, app.torque.uiState.value.kfmiopState.handoff, "the map of the other logs is still handed")
        }

    @Test
    fun `a typed target writes from the chain what the page writes, its timing maps included`() {
        val type: (App) -> Unit = { app ->
            app.openTorqueDirectly()
            app.type("kfmiop-target-map-pressure", "2900")
            app.type("kfmiop-target-boost-pressure", "2700")
        }
        lateinit var alone: ByteArray
        session { open, app ->
            val stock = open.bytes()
            type(app)
            app.write()
            alone = open.bytes()
            assertTrue(!alone.contentEquals(stock), "the typed target must change the file")
        }
        session { open, app ->
            type(app)
            app.open(Page.CHAIN)
            app.awaitBand()
            app.ui.onNodeWithTag("sc-tick-VE").performClick()
            app.ui.onNodeWithTag("sc-tick-BOOST").performClick()
            app.ui.waitForIdle()
            val row = app.text("sc-maps-TORQUE")!!.split(" · ")
            app.writeBand()
            assertContentEquals(alone, open.bytes(), "the chain's torque step and the page's own write")
            val asked = app.question.substringAfter("Write ").substringBefore(" to Rev.").split(", ", " and ")
            val timing = asked.filter { it.startsWith("KFZW") && !it.endsWith("_UM") }
            assertTrue(timing.isNotEmpty(), app.question)
            assertEquals(timing, row.filter { it.startsWith("KFZW") }, "the row's timing maps")
        }
    }

    /** The chain writes what the page writes, a timing cell typed there included, so the row names that map. */
    @Test
    fun `the Torque row names a timing map typed on its page, which the chain writes`() {
        for (typed in listOf(false, true)) session { open, app ->
            val stock = open.bytes()
            app.awaitBand()
            if (typed) {
                app.openTorqueDirectly()
                app.torque.selectPill(TorqueTimingPill.KFZW)
                app.ui.waitForIdle()
                with(ComposeInteractions) { app.ui.editCell("kfzw-calculated-cell-0-0", "20.25") }
                app.open(Page.CHAIN)
                app.awaitBand()
            }
            val maps = if (typed) "KFMIOP · KFMIRL · KFZW" else "KFMIOP · KFMIRL"
            assertEquals(maps, app.text("sc-maps-TORQUE"), "before the link is followed, typed=$typed")
            app.followTorqueLink()
            app.open(Page.CHAIN)
            app.awaitBand()
            assertEquals(maps, app.text("sc-maps-TORQUE"), "with the link followed, typed=$typed")
            app.ui.onNodeWithTag("sc-tick-VE").performClick()
            app.ui.onNodeWithTag("sc-tick-BOOST").performClick()
            app.ui.waitForIdle()
            val kfzw = app.torque.kfzw!!.uiState.value.kfzwPair!!.first.zAxis
            app.writeBand()
            assertEquals(typed, Regex("\\bKFZW\\b").containsMatchIn(app.question), app.question)
            val written = open.bytes()
            val size = kfzw.sizeBits / 8
            val changed = (0 until kfzw.rowCount * kfzw.columnCount).filter { cell ->
                (0 until size).any { stock[kfzw.address + cell * size + it] != written[kfzw.address + cell * size + it] }
            }
            assertEquals(if (typed) listOf(0) else emptyList(), changed, "KFZW's cells that changed, typed=$typed")
        }
    }

    @Test
    fun `with KFMIOP kept on its page the chain offers no torque step`() = session { open, app ->
        app.openTorqueDirectly()
        app.ui.onNodeWithTag("kfmiop-keep").performScrollTo().performClick()
        app.ui.waitForIdle()
        app.open(Page.CHAIN)
        app.awaitChain()
        app.ui.waitUntil(timeoutMillis = 60_000) {
            !app.veModel.uiState.value.logsLoading && app.chain.band.value.steps.any { it.step.name == "BOOST" }
        }
        app.ui.waitForIdle()

        assertEquals(listOf("VE", "BOOST"), app.chain.band.value.steps.map { it.step.name })
    }

    private fun keptText(rows: List<Double>) =
        "${rows.joinToString(", ") { it.toInt().toString() }} rpm keep the file's torque: the load asked is above KFMIOP's maximum of 100.006 %"

    /** The bytes of the KFMIOP rows at [rpm]. */
    private fun rowBytes(bytes: ByteArray, rpmAxis: List<Double>, rpm: List<Double>): List<List<Int>> =
        rpm.map { speed -> rpmAxis.indexOf(speed).also { assertTrue(it >= 0, "no KFMIOP row at $speed rpm") } }
            .map { row -> (0 until columns).map { word(bytes, kfmiop + (row * columns + it) * 2) } }

    @Test
    fun `rows KFMIOP cannot hold are named on Signal Chain as on Torque and Timing`() = session { open, app ->
        val stock = open.bytes()
        app.awaitBand()
        val note = app.text("sc-note-TORQUE")
        assertEquals("KFMIOP · KFMIRL", app.text("sc-maps-TORQUE"), "both change, also before the link is followed")
        app.ui.onNodeWithTag("sc-tick-TORQUE").assertIsOn().assertIsEnabled()

        app.followTorqueLink()
        val speeds = app.kfmiopRpm()
        val oracle = expected(stock, speeds)
        assertEquals(listOf(3520.0, 6520.0), oracle.kept)
        assertEquals(keptText(oracle.kept), note, "Signal Chain's Torque row")
        assertEquals(note, app.text("torque-timing-kept-rows"), "the same words on both pages")

        app.open(Page.CHAIN)
        app.awaitBand()
        assertEquals("KFMIOP · KFMIRL", app.text("sc-maps-TORQUE"), "with the link followed")
        app.ui.onNodeWithTag("sc-tick-VE").performClick()
        app.ui.onNodeWithTag("sc-tick-BOOST").performClick()
        app.ui.waitForIdle()
        app.writeBand()
        assertTrue("KFMIRL" in app.question, app.question)
        val kfmirl = OptimizerKfmiopWrites.region(OptimizerKfmiopWrites.ME7_KFMIRL)
        assertTrue(!stock.sliceArray(kfmirl).contentEquals(open.bytes().sliceArray(kfmirl)), "KFMIRL is written")
        assertEquals(rowBytes(stock, speeds, oracle.kept), rowBytes(open.bytes(), speeds, oracle.kept), "the named rows")
        assertTrue(rowBytes(stock, speeds, oracle.scaled) != rowBytes(open.bytes(), speeds, oracle.scaled), "the other rows are written")
    }

    @Test
    fun `a typed target on the page leaves Signal Chain's Torque row without the note`() = session { _, app ->
        app.openTorqueDirectly()
        app.type("kfmiop-target-boost-pressure", "1900")
        app.open(Page.CHAIN)
        app.awaitBand()
        assertEquals(null, app.text("sc-note-TORQUE"))
        assertEquals(null, app.text("sc-reason-TORQUE"))
    }

    /** Every row's last cell is at the u16 maximum, so no row the logs scale can be stored. */
    @Test
    fun `with every row the logs ask for past the maximum the Torque row says so and cannot be ticked`(@TempDir dir: File) {
        val bin = File(dir, "551M_full.bin")
        bin.writeBytes(ReplayFixtures.file(pair.bin).readBytes().also { bytes ->
            for (row in 0 until rows) {
                val at = kfmiop + (row * columns + columns - 1) * 2
                bytes[at] = 0xFF.toByte()
                bytes[at + 1] = 0xFF.toByte()
            }
        })
        session(bin) { open, app ->
            val stock = open.bytes()
            app.awaitBand()
            val reason = app.text("sc-reason-TORQUE")
            app.ui.onNodeWithTag("sc-tick-TORQUE").assertIsOff().assertIsNotEnabled()
            assertEquals(null, app.text("sc-maps-TORQUE"))

            app.followTorqueLink()
            val speeds = app.kfmiopRpm()
            val oracle = expected(stock, speeds)
            assertEquals(emptyList<Double>() to listOf(3520.0, 6000.0, 6520.0), oracle.scaled to oracle.kept)
            assertEquals(keptText(oracle.kept), reason, "Signal Chain's Torque row")
            assertEquals(reason, app.text("torque-timing-kept-rows"), "the same words on both pages")

            app.open(Page.CHAIN)
            app.awaitBand()
            app.writeBand()
            assertEquals("Write KFURL, KFPRG, KFPBRK, KFLDRL and KFLDIMX to Rev. 1?", app.question)
            assertEquals(rowBytes(stock, speeds, oracle.kept), rowBytes(open.bytes(), speeds, oracle.kept), "the named rows")
        }
    }

    /**
     * LDRXN lowered so that only KFMIOP's 6520 rpm row asks for more. KFMIRL's top rows are 6000 and 7000 rpm, so that
     * row does not reach its inverse. The stock words of KFMIRL are still a count off the ones MxT stores, so the first
     * write changes them; a file that already holds MxT's words keeps them, and the write leaves KFMIRL out.
     */
    @Test
    fun `the Torque row names KFMIRL only where the write changes it`(@TempDir dir: File) {
        // LDRXN's 16 words of 0.023438 %: 60 % up to 6000 rpm, 95 % at 6700.
        val lowered = ReplayFixtures.file(pair.bin).readBytes().also { bytes ->
            for (i in 0 until 16) {
                val raw = ((if (i < 15) 60.0 else 95.0) / 0.023438).toInt()
                bytes[0x1DCF4 + 2 * i] = raw.toByte()
                bytes[0x1DCF4 + 2 * i + 1] = (raw shr 8).toByte()
            }
        }
        val kfmirl = OptimizerKfmiopWrites.region(OptimizerKfmiopWrites.ME7_KFMIRL)

        lateinit var asStored: ByteArray
        session(File(dir, "stock_kfmirl.bin").apply { writeBytes(lowered) }) { open, app ->
            val stock = open.bytes()
            app.awaitBand()
            assertEquals("KFMIOP · KFMIRL", app.text("sc-maps-TORQUE"), "stock KFMIRL")
            app.ui.onNodeWithTag("sc-tick-VE").performClick()
            app.ui.onNodeWithTag("sc-tick-BOOST").performClick()
            app.ui.waitForIdle()
            app.writeBand()
            assertTrue("KFMIRL" in app.question, app.question)
            asStored = open.bytes().sliceArray(kfmirl)
            assertTrue(!stock.sliceArray(kfmirl).contentEquals(asStored), "the stock words are rewritten")
        }

        val settled = lowered.copyOf().also { asStored.copyInto(it, kfmirl.first) }
        session(File(dir, "settled_kfmirl.bin").apply { writeBytes(settled) }) { open, app ->
            val stock = open.bytes()
            app.awaitBand()
            assertEquals("KFMIOP", app.text("sc-maps-TORQUE"), "before the link is followed")
            app.followTorqueLink()
            app.open(Page.CHAIN)
            app.awaitBand()
            assertEquals("KFMIOP", app.text("sc-maps-TORQUE"), "with the link followed")
            app.ui.onNodeWithTag("sc-tick-VE").performClick()
            app.ui.onNodeWithTag("sc-tick-BOOST").performClick()
            app.ui.waitForIdle()
            app.writeBand()
            assertTrue("KFMIOP" in app.question && "KFMIRL" !in app.question, app.question)
            val written = open.bytes()
            assertContentEquals(stock.sliceArray(kfmirl), written.sliceArray(kfmirl), "KFMIRL")
            val raised = (0 until rows).filter { row ->
                (0 until columns).any { word(stock, kfmiop + (row * columns + it) * 2) != word(written, kfmiop + (row * columns + it) * 2) }
            }
            assertEquals(listOf(rows - 1), raised, "KFMIOP's rows that changed")
        }
    }

    private enum class Page { CHAIN, TORQUE, VE, BOOST }

    /** The pages in one window, sharing the car's view models as the app does. */
    private class App(val ui: ComposeUiTest, private val navigation: NavigationState) {
        var page by mutableStateOf(Page.CHAIN)
        lateinit var chain: SignalChainViewModel
        lateinit var torque: TorqueTimingViewModel
        lateinit var veModel: VeModelViewModel
        lateinit var boost: LdrpidViewModel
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

        fun openTorqueDirectly() = open(Page.TORQUE)

        fun open(target: Page) {
            page = target
            ui.waitForIdle()
        }

        /** Every page has read its logs: the band offers the three steps. */
        fun awaitBand() {
            awaitChain()
            ui.waitUntil(timeoutMillis = 60_000) {
                !veModel.uiState.value.logsLoading &&
                    chain.band.value.steps.map { it.step.name } == listOf("TORQUE", "VE", "BOOST")
            }
            ui.waitForIdle()
        }

        fun awaitWritableSteps(vararg steps: String) {
            awaitChain()
            fun writable() = chain.band.value.steps.filter { it.writable }.map { it.step.name }
            try {
                ui.waitUntil(timeoutMillis = 20_000) {
                    !veModel.uiState.value.logsLoading && !chain.uiState.value.analysing && writable() == steps.toList()
                }
            } catch (e: ComposeTimeoutException) {
                throw AssertionError("Expected writable Signal Chain steps ${steps.toList()}, saw ${writable()}", e)
            }
        }

        /** The app shows [bin] and every page has read it: the band offers [steps]. */
        fun awaitPagesRead(open: ReplaySession, bin: File, steps: List<String>) {
            ui.waitUntil(timeoutMillis = 60_000) {
                open.fixture.calibration.state.value.binFile?.canonicalFile == bin.canonicalFile &&
                    !open.fixture.calibration.state.value.isReading &&
                    !veModel.uiState.value.logsLoading && !chain.uiState.value.analysing &&
                    chain.band.value.steps.map { it.step.name } == steps
            }
            ui.waitForIdle()
        }

        fun pressBand() {
            ui.onNode(ComposeInteractions.bandWriteButton("sc-write-band")).performClick()
            ui.waitUntil(timeoutMillis = 60_000) {
                ui.onAllNodes(hasTestTag("write-confirm-yes")).fetchSemanticsNodes().isNotEmpty()
            }
        }

        fun writeBand() {
            pressBand()
            question = with(TunerSession404e) { ui.allTexts() }.single { "Write " in it && it.endsWith("?") }
            ui.onNodeWithTag("write-confirm-yes").performClick()
            ui.waitUntil(timeoutMillis = 60_000) { chain.band.value.pending == null }
            ui.waitForIdle()
            assertTrue(
                chain.band.value.outcome is BinWriteOutcome.Success || chain.band.value.outcome == null,
                "the band's write: ${chain.band.value.outcome}"
            )
        }

        /** VE Model's or Boost Control's own write button and question. */
        fun writeOnPage(target: Page) {
            open(target)
            val band = if (target == Page.VE) "vemodel-write-band" else "ldrpid-write-band"
            if (band == "ldrpid-write-band") with(LdrpidW4Interactions) { ui.useExistingBoostLogs() }
            val button = ComposeInteractions.bandWriteButton(band)
            ui.waitUntil(timeoutMillis = 60_000) {
                ui.onAllNodes(button and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNode(button).performClick()
            ui.waitForIdle()
            ui.onNode(hasText("Yes") or hasText("Write anyway")).performClick()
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

    @Test
    fun `the first Signal Chain write stores the handed torque batch in the new draft`() =
        session(openDraft = false) { open, app ->
            val car = requireNotNull(open.fixture.openCar)
            val stock = open.fixture.store.revisionBin(car.id, 0)
            val original = stock.readBytes()
            val rpm = (0 until rows).map { word(original, 0x12B04 + 2 * it) * 0.25 }
            val oracle = expected(original, rpm)
            val writer = open.fixture.binWriter
            val commits = writer.commitCount.value
            app.awaitBand()
            app.ui.onNodeWithTag("sc-tick-VE").performClick()
            app.ui.onNodeWithTag("sc-tick-BOOST").performClick()
            app.pressBand()
            app.ui.onNodeWithText("Write KFMIOP and KFMIRL to Rev. 1?").assertIsDisplayed()
            assertTrue(app.torque.uiState.value.kfmiopState.handoff != null)
            assertTrue(!File(open.binFile.parentFile, "draft.json").exists(), "the question does not publish a draft")
            app.ui.mainClock.autoAdvance = false
            app.ui.onNodeWithTag("write-confirm-yes").performClick()
            app.ui.mainClock.advanceTimeByFrame()
            app.ui.onNodeWithText("Written successfully").assertIsDisplayed()
            app.ui.mainClock.autoAdvance = true
            app.ui.waitForIdle()

            assertEquals(commits + 1, writer.commitCount.value)
            assertEquals(open.binFile.absolutePath, open.fixture.openCar?.workingBin)
            val written = open.bytes()
            assertEquals(oracle.words, rowBytes(written, rpm, rpm))
            // 551M 6000-rpm KFMIRL row. The one eligible log row gives factor 1.1243973262490359.
            // In raw counts the inverse linearly interpolates the KFMIOP load axis between
            // the scaled torque words. For example torque 6554 lies between 4968 and 7369,
            // so 416 + (6554 - 4968) * (768 - 416) / (7369 - 4968) truncates to 648.
            val inverseRow = (0 until 12).map { word(written, 0x14D3E + 2 * it) }
            assertEquals(listOf(185, 648, 975, 1296, 2102, 2795, 3442, 4168, 4860, 5872, 7075, 8149), inverseRow)
            val allowed = OptimizerKfmiopWrites.torqueRegions() + Me7Checksum.checksumByteRanges(written)
            assertEquals(emptyList(), ReplayOracles.changedOffsets(original, written).filter { at -> allowed.none { at in it } })
            assertContentEquals(original, stock.readBytes())
        }

    @Test
    fun `a refused first Signal Chain write removes its copy and takes back the handed torque map`() =
        session(openDraft = false) { open, app ->
            val car = draftCar(open)
            val stock = open.fixture.store.revisionBin(car.id, 0)
            val original = stock.readBytes()
            val commits = open.fixture.binWriter.commitCount.value
            app.awaitBand()
            app.ui.onNodeWithTag("sc-tick-VE").performClick()
            app.ui.onNodeWithTag("sc-tick-BOOST").performClick()
            app.pressBand()
            assertTrue(app.torque.uiState.value.kfmiopState.handoff != null)
            val copy = firstWriteCopy(open.fixture.store.carDir(car.id))
            assertContentEquals(original, copy.readBytes(), "the prepared BIN still matches the parent")
            // Force publication to fail after the batch is written into the staged BIN.
            val dir = open.binFile.parentFile
            val mover = ProjectStore.atomicMover
            try {
                ProjectStore.atomicMover = { from, to ->
                    if (to == File(dir, "draft.json").toPath()) throw IOException("disk full")
                    mover(from, to)
                }
                app.ui.onNodeWithTag("write-confirm-yes").performClick()
                app.ui.waitForIdle()
            } finally {
                ProjectStore.atomicMover = mover
            }

            val outcome = app.chain.band.value.outcome
            assertTrue(outcome is BinWriteOutcome.Error && "Could not create the draft: disk full" in outcome.message, "$outcome")
            assertEquals(commits, open.fixture.binWriter.commitCount.value)
            assertEquals(stock.absolutePath, open.fixture.openCar?.workingBin)
            assertTrue(!File(dir, "draft.json").exists() && !open.binFile.exists() && !copy.exists())
            assertContentEquals(original, stock.readBytes())
            assertEquals(null, app.torque.uiState.value.kfmiopState.handoff)
            app.pressBand()
            app.ui.onNodeWithText("Write KFMIOP and KFMIRL to Rev. 1?").assertIsDisplayed()
        }

    private fun session(bin: File = ReplayFixtures.file(pair.bin), openDraft: Boolean = true, test: (ReplaySession, App) -> Unit) {
        var directory: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val open = DraftSessions.open(ReplayFixtures.file(pair.xdf), bin, family = pair.platform)
                    .also { session = it }
                applyProfile(pair)
                if (!openDraft) open.fixture.drafts.discard(requireNotNull(open.fixture.drafts.car.value))
                directory = OptimizerW9Interactions.logDirectory(logs)
                OptimizerW9Interactions.openCarWithLogs(directory!!)
                assertTrue(open.fixture.findMap(CalibrationMapSlot.KFMIOP) != null, "KFMIOP is assigned")
                val navigation = NavigationState(initialEcuPlatform = pair.platform, initialCarOpen = true)
                runReplayUiTest(size = Size(1600f, 1600f), testTimeout = 10.minutes) {
                    val app = App(this, navigation)
                    setContent {
                        open.fixture.ProvideKoin {
                            ProvideCarScope(CarContext.forCar(open.fixture.openCar!!), "signal-chain-test") {
                                CompositionLocalProvider(LocalNavigationState provides navigation) {
                                    app.chain = rememberSignalChainViewModel()
                                    app.torque = rememberTorqueTimingViewModel()
                                    app.veModel = rememberVeModelViewModel()
                                    app.boost = rememberLdrpidViewModel()
                                    when (app.page) {
                                        Page.CHAIN -> SignalChainScreen(app.chain)
                                        Page.TORQUE -> TorqueTimingScreen(
                                            navState = null, viewModel = app.torque, initialPill = TorqueTimingPill.KFMIOP
                                        )
                                        Page.VE -> VeModelScreen(app.veModel)
                                        Page.BOOST -> LdrpidScreen(app.boost)
                                    }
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
