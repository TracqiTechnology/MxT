package replay

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.isEnabled
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import data.model.EcuPlatform
import domain.model.optimizer.OptimizerCalculator
import domain.port.CalibrationMapSlot
import domain.port.OptimizerSettings
import org.apache.commons.csv.CSVFormat
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.min
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Screen steps of the Signal Chain real-app workflow (W9), kept out of the shared replay helpers. */
object OptimizerW9Interactions {

    private const val TIMEOUT_MS = 180_000L

    /** Applies the profile on the Setup screen, resets Optimizer settings to defaults, and assigns KFURL if requested. */
    fun applyProfile(pair: OptimizerW9.Pair, assignKfurl: Boolean = true) {
        val fixture = ReplayHarness.currentFixture()
        fixture.applyBundledProfile(pair.profile)
        fixture.settings.saveOptimizerSettings(OptimizerSettings())
        if (assignKfurl) assignKfurl(pair) else fixture.clearMap(CalibrationMapSlot.KFURL)
    }

    /**
     * The Setup choice of the KFURL table: the 551M XDF holds KFURL twice at one address (at Bosch's scale, and
     * "2x value" at half of it), and nothing reads either unless the car's setup names one. A BIN with
     * a 5120 hPa MAP sensor stores the words doubled, so it gets the "2x value" table, the stock BIN the other.
     * MED17 has no KFURL.
     */
    fun assignKfurl(pair: OptimizerW9.Pair) {
        if (pair.platform != EcuPlatform.ME7) return
        val fixture = ReplayHarness.currentFixture()
        val doubled = "5120" in pair.bin
        val table = fixture.tables.map { it.first }
            .single { it.tableName == "KFURL" && ("2x value" in it.tableDescription) == doubled }
        fixture.selectMap(CalibrationMapSlot.KFURL, table)
    }

    /** Runs [block] with the active car's Optimizer parameters at their defaults, restoring them afterwards if active. */
    fun <T> withDefaultParameters(block: () -> T): T {
        val active = ReplayHarness.activeFixture
        val before = active?.settings?.optimizerSettings?.value
        active?.settings?.saveOptimizerSettings(OptimizerSettings())
        return try {
            block()
        } finally {
            if (active != null && before != null) {
                active.settings.saveOptimizerSettings(before)
            }
        }
    }

    /** A temporary directory holding copies of [logs]: what the user picks in "Load Log Directory". */
    fun logDirectory(logs: List<File>): File {
        val dir = Files.createTempDirectory("mxt-w9-logs").toFile()
        for (log in logs) log.copyTo(File(dir, log.name))
        return dir
    }

    /** The open car's R0 holds [dir]'s logs and the Optimizer reads them as they are. */
    fun openCarWithLogs(dir: File) {
        CarLogs.open(dir.listFiles()!!.filter { it.isFile }.sortedBy { it.name })
    }

    /** "Reload" on the logs bar: the same logs are read again with the current parameters and BIN. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.reloadLogs() {
        with(RevisionLogsInteractions) { reloadTool() }
        waitForIdle()
    }

    /** The logs bar of a car's Optimizer: "<n> logs from R0 · <rows> WOT rows · <lo>–<hi> rpm", n counted by the test. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertLogsBar(files: Int, wotRows: Int) {
        val noun = if (files == 1) "log" else "logs"
        val shown = with(RevisionLogsInteractions) { toolLogsLabel() }.orEmpty()
        kotlin.test.assertTrue(
            Regex("$files $noun from Rev\\. 0 \\u00B7 ${"%,d".format(java.util.Locale.ROOT, wotRows)} WOT rows \\u00B7 [0-9,]+\\u2013[0-9,]+ rpm").matches(shown),
            "the logs bar: $shown"
        )
    }

    /** The chain has judged [wotRows] rows: its logs bar counts them and nothing is being read. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.awaitAnalysis(wotRows: Int) {
        val counted = " \u00B7 ${"%,d".format(java.util.Locale.ROOT, wotRows)} WOT rows \u00B7 "
        fun shown() = textUnder("tool-logs-label")
        // Logs with no WOT row are judged too: the chain says so and the logs bar counts nothing.
        if (wotRows == 0) {
            waitUntil("no row reached WOT", timeoutMillis = TIMEOUT_MS) { textUnder("sc-empty") == "No row reached WOT" }
            return
        }
        try {
            waitUntil(timeoutMillis = TIMEOUT_MS) {
                onAllNodes(hasTestTag("sc-analysing"), useUnmergedTree = true).fetchSemanticsNodes().isEmpty() &&
                    shown()?.contains(counted) == true
            }
        } catch (e: Throwable) {
            throw AssertionError("the chain counts no $wotRows WOT rows; the logs bar shows ${shown()}", e)
        }
    }

    /** The rows the chain counts, once nothing is being read and the count has stood for a second. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.settledWotRows(): Int {
        fun rows() = Regex("([0-9,]+) WOT rows").find(textUnder("tool-logs-label").orEmpty())
            ?.groupValues?.get(1)?.replace(",", "")?.toInt()
        var last = rows()
        var since = System.nanoTime()
        waitUntil("the chain's row count settles", timeoutMillis = TIMEOUT_MS) {
            val read = rows()
            if (read != last || onAllNodes(hasTestTag("sc-analysing"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()) {
                last = read
                since = System.nanoTime()
            }
            read != null && System.nanoTime() - since > 1_000_000_000L
        }
        return last!!
    }

    /**
     * [awaitAnalysis] for a session that reads KFLDIMX as the duty the logs held, with KFLDRL as the file has it:
     * ticks "KFLDIMX from steady duty" on Boost Control where it is not ticked yet, and returns to Signal Chain.
     */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.awaitSteadyDutyAnalysis(wotRows: Int) {
        awaitAnalysis(wotRows)
        openStep(CalibrationStepId.BOOST_CONTROL)
        steadyDutyOnBoostControl()
        openStep(CalibrationStepId.SIGNAL_CHAIN)
        awaitAnalysis(wotRows)
    }

    /** On Boost Control, ticks "KFLDIMX from steady duty" in its options where it is not ticked. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.steadyDutyOnBoostControl() {
        val box = hasTestTag("ldrpid-kfldimx-steady-duty")
        fun shown() = onAllNodes(box).fetchSemanticsNodes().firstOrNull()
        waitUntil("Boost Control's options are offered", timeoutMillis = TIMEOUT_MS) {
            shown() != null || onAllNodes(hasTestTag("ldrpid-options-toggle")).fetchSemanticsNodes().isNotEmpty()
        }
        val opened = shown() == null
        if (opened) toggleBoostOptions()
        waitUntil("the steady duty can be chosen", timeoutMillis = TIMEOUT_MS) {
            shown()?.config?.getOrNull(SemanticsProperties.Disabled) == null
        }
        if (shown()!!.config.getOrNull(SemanticsProperties.ToggleableState) != ToggleableState.On) {
            onNode(box).scrolledToIfScrollable().performClick()
            waitForIdle()
        }
        if (opened) toggleBoostOptions()
    }

    /** Scrolls to the node where something around it scrolls; Boost Control's options stand outside its scroll. */
    fun SemanticsNodeInteraction.scrolledToIfScrollable(): SemanticsNodeInteraction {
        var parent = fetchSemanticsNode().parent
        while (parent != null && parent.config.getOrNull(SemanticsActions.ScrollBy) == null) parent = parent.parent
        if (parent != null) performScrollTo()
        return this
    }

    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.toggleBoostOptions() {
        onNodeWithTag("ldrpid-options-toggle").scrolledToIfScrollable().performClick()
        waitForIdle()
    }

    /** Reads the chosen pressure basis of Boost Control without changing it. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.boostUses20C(): Boolean {
        val toggle = hasTestTag("ldrpid-at-20c")
        val opened = onAllNodes(toggle).fetchSemanticsNodes().isEmpty()
        if (opened) toggleBoostOptions()
        val checked = onNode(toggle).fetchSemanticsNode().config[SemanticsProperties.ToggleableState] == ToggleableState.On
        if (opened) toggleBoostOptions()
        return checked
    }

    /** The text drawn under [tag] (table headers do not merge their text into the tagged node). */
    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.textUnder(tag: String): String? {
        fun texts(node: SemanticsNode): List<String> =
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.children.flatMap(::texts)
        val node = onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull() ?: return null
        return texts(node).joinToString("")
    }

    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.number(tag: String): Double? = textUnder(tag)?.toDoubleOrNull()

    private val steps = listOf("TORQUE", "VE", "BOOST")

    /** The maps the band offers per step, once no step's page has changed its offer for a second. */
    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.bandSteps(): Map<String, List<String>> {
        fun now() = steps.mapNotNull { step ->
            textUnder("sc-maps-$step")?.let { step to it.split(" \u00B7 ") }
        }.toMap()
        var last = now()
        var since = System.nanoTime()
        waitUntil("the band offers a settled set of maps", timeoutMillis = TIMEOUT_MS) {
            val read = now()
            val analysing = onAllNodes(hasTestTag("sc-analysing"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            if (read != last || analysing) {
                last = read
                since = System.nanoTime()
            }
            // No band at all is an answer too, once it has stood long enough for the step pages to have calculated.
            System.nanoTime() - since > if (read.isEmpty()) 10_000_000_000L else 1_000_000_000L
        }
        return last
    }

    /** MED17's KFLMIOP and KFLMIRL under the keys the sessions use. */
    private fun key(map: String) = map.lowercase(java.util.Locale.ROOT).replace("kflmi", "kfmi")

    /** The maps Signal Chain's band offers to write. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.offeredExports(): List<String> = bandSteps().values.flatten().map(::key)

    /** Unticks the step that writes [map]; its other maps go with it. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.uncheckExport(map: String) {
        val step = bandSteps().entries.first { (_, maps) -> maps.any { key(it) == map } }.key
        val tick = onNodeWithTag("sc-tick-$step")
        if (tick.fetchSemanticsNode().config.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On) {
            tick.scrolledToIfScrollable().performClick()
            waitForIdle()
        }
        tick.assertIsOff()
    }

    /**
     * Writes the ticked steps, which name [maps] maps, to Rev. [draftNumber]'s draft, confirmed with "Yes";
     * returns what the band then says.
     */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.exportSelected(maps: Int, draftNumber: Int = 1, asked: (String) -> Unit = {}): String {
        val ticked = bandSteps().filterKeys {
            onNodeWithTag("sc-tick-$it").fetchSemanticsNode().config.getOrNull(SemanticsProperties.ToggleableState) ==
                ToggleableState.On
        }.values.flatten().distinct()
        assertEquals(maps, ticked.size, "the ticked steps' maps: $ticked")
        askWrite()
        val question = with(TunerSession404e) { allTexts() }.single { "Write " in it && it.endsWith("?") }
        assertTrue("Rev. $draftNumber" in question && ticked.all { it in question }, "the question: $question")
        asked(question)
        return confirmWrite()
    }

    /** Presses the band's Write and returns the warnings its question carries, null where it carries none. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.askWrite(): String? {
        bandSteps()
        onNode(ComposeInteractions.bandWriteButton("sc-write-band")).performClick()
        waitForIdle()
        waitUntil("the band asks before writing", timeoutMillis = TIMEOUT_MS) {
            onAllNodes(hasTestTag("write-confirm-yes")).fetchSemanticsNodes().isNotEmpty()
        }
        return textUnder("sc-write-warnings")
    }

    /** Answers the band's question with "Yes" and returns what the band then says. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.confirmWrite(): String = confirmed(hasTestTag("write-confirm-yes"), "sc-write-band")

    /** Presses [confirm] and returns what the band [band] then says; the clock is held so success cannot time out. */
    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.confirmed(confirm: SemanticsMatcher, band: String): String {
        fun status(): String? {
            val texts = onAllNodes(hasAnyAncestor(hasTestTag(band)), useUnmergedTree = true).fetchSemanticsNodes()
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
            return texts.firstOrNull { it == "Written successfully" || it.startsWith("Write failed") }
                ?: "no status line after confirming; the band reads $texts".takeIf { texts.isNotEmpty() }
        }
        mainClock.autoAdvance = false
        try {
            onNode(confirm).performClick()
            mainClock.advanceTimeBy(500)
            return status() ?: "no status line after confirming"
        } finally {
            mainClock.autoAdvance = true
            waitForIdle()
        }
    }

    /** Every cell text of the KFLDIMX table under [prefix]. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.kfldimxTexts(prefix: String): List<String?> =
        List(OptimizerW9.ROWS * OptimizerW9.COLS) { textOfTag("$prefix-cell-${it / OptimizerW9.COLS}-${it % OptimizerW9.COLS}") }

    /** The KFLDIMX axis headers against the breakpoints derived from the BIN's words. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertKfldimxAxes(prefix: String, pair: OptimizerW9.Pair) {
        pair.xWords.forEachIndexed { c, word ->
            val expected = word * pair.xFactor
            val shown = number("$prefix-x-$c")
            assertTrue(shown != null && abs(shown - expected) <= 0.011, "$prefix x[$c]: shows $shown, BIN holds $expected hPa")
        }
        pair.rpm.forEachIndexed { r, expected ->
            val shown = number("$prefix-y-$r")
            assertTrue(shown == expected.toDouble(), "$prefix y[$r]: shows $shown, BIN holds $expected rpm")
        }
    }

    /** The asserted cells of the table under [prefix] show [expected] (% duty), to the two shown decimals. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertKfldimxCells(
        what: String,
        prefix: String,
        pair: OptimizerW9.Pair,
        expected: (OptimizerW9.Cell) -> Double
    ) {
        val wrong = pair.cells.mapNotNull { cell ->
            val shown = number("$prefix-cell-${cell.row}-${cell.col}")
            val want = expected(cell)
            if (shown != null && abs(shown - want) <= 0.006) null
            else "(${cell.row},${cell.col}) ${pair.rpm[cell.row]} rpm / x[${cell.col}] shows $shown, expected $want"
        }
        assertTrue(wrong.isEmpty(), "$what:\n${wrong.joinToString("\n")}")
    }

    fun suggestedDuty(cell: OptimizerW9.Cell, overheadPercent: Double): Double =
        if (cell.logged) min(cell.duty * (1.0 + overheadPercent / 100.0), 100.0) else cell.duty

    /** The chain's boost node names the signal the actual boost came from. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertBoostChannel(expected: String?) {
        if (expected == null) return
        val signal = Regex("Actual boost: (\\w+)").find(expected)!!.groupValues[1]
        assertEquals(signal, textOfTag("sc-node-3"), "the boost signal the chain names")
    }

    /**
     * A copy of the DS1 [log] without its pvdg1_w column, in a directory of its own:
     * what a tuner who did not log pvdg1_w loads.
     */
    fun logDirectoryWithoutPvdg1(log: File): File {
        val records = log.reader().use { CSVFormat.RFC4180.parse(it).map { record -> record.toList() } }
        val column = records[1].indexOfFirst { "(pvdg1_w)" in it }
        assertTrue(column >= 0, "${log.name} must log pvdg1_w")
        val dir = Files.createTempDirectory("mxt-w9-psrg").toFile()
        File(dir, log.name).writer().use { out ->
            val printer = CSVFormat.RFC4180.print(out)
            records.forEachIndexed { line, record ->
                printer.printRecord(if (line == 0) record else record.filterIndexed { i, _ -> i != column })
            }
        }
        return dir
    }

    /**
     * On Boost Control: KFLDRL is not proposed, and the page says why. KFLDRL linearises the
     * controller's duty (ME7 Funktionsrahmen, me7-raw.txt:144358-144359): "Dies wird mit dem
     * Kennfeld KFLDRL erreicht, welches ein vom Regler eingehendes Tastverhältnis über eine
     * entgegengesetzt applizierte Nichtlinearität so transformiert, daß aus Reglersicht die
     * Regelstrecke linear erscheint." APP LDRPID 25.10 (:144430-144442): at the dyno, with the
     * duty steered by CWMDAPP at fully open throttle beyond maximum boost, a line is drawn through
     * the 0 % and 95 % points of pvdkds = f(ldtvm), and the ldtvm read at each grid duty is entered
     * into KFLDRL.
     */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertNoKfldrlSuggestion() {
        waitUntil("Boost Control says why KFLDRL is kept", timeoutMillis = TIMEOUT_MS) {
            textUnder("ldrpid-kfldrl-note") != null
        }
        assertEquals(OptimizerW9.NO_KFLDRL_SUGGESTION, textUnder("ldrpid-kfldrl-note"))
        assertTrue(
            onAllNodes(hasTestTag("ldrpid-write-kfldrl-tick")).fetchSemanticsNodes()
                .all { it.config.getOrNull(SemanticsProperties.Disabled) != null },
            "Boost Control offers a KFLDRL write although KFLDRL's x axis is the controller duty"
        )
    }

    /** The band's Boost step writes KFLDIMX alone, and Boost Control's KFLDRL view says why. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertBoostStepWritesKfldimxAlone() {
        assertEquals(listOf("kfldimx"), bandSteps()["BOOST"]?.map(::key))
        openStep(CalibrationStepId.BOOST_CONTROL)
        openView("KFLDRL")
        assertNoKfldrlSuggestion()
        openStep(CalibrationStepId.SIGNAL_CHAIN)
    }

    /** Opens the rows behind a link card of the chain ([id] is the LinkId name: TORQUE, PLSOL, BOOST, VE). */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.selectLink(id: String) {
        onNodeWithTag("sc-rows-$id").performScrollTo().performClick()
        waitForIdle()
    }

    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.openView(title: String) {
        val inStepContent = onAllNodes(hasTestTag("step-content")).fetchSemanticsNodes().isNotEmpty()
        val scope = if (inStepContent) hasAnyAncestor(hasTestTag("step-content")) else SemanticsMatcher("any") { true }
        val legacyBoostLinearization = setOf(
            "Measured", "KFLDRL", "KFLDIMX", "KFDLULS", "KFDPVDPU", "KFLDRL low lift", "Protection"
        )
        val effective = if (title in legacyBoostLinearization &&
            onAllNodes(scope and hasText(title) and hasClickAction()).fetchSemanticsNodes().isEmpty() &&
            onAllNodes(scope and hasText("Linearization") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        ) "Linearization" else title
        val tab = scope and hasText(effective) and hasClickAction()
        // Page scrolled past the tab row: the user scrolls up.
        var swipes = 0
        while (onNode(tab).fetchSemanticsNode().boundsInRoot.height <= 0f && swipes++ < 20) {
            onRoot().performTouchInput { swipeDown() }
            waitForIdle()
        }
        onNode(tab).performScrollTo().performClick()
        waitForIdle()
    }

    /** Chooses Bosch PID or Feed-forward on Boost Control, where the page offers the choice. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.selectBoostControlMode(mode: OptimizerCalculator.BoostControlMode) {
        val feedForward = mode == OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL
        val tag = "ldrpid-strategy-${if (feedForward) "feed-forward" else "bosch-pid"}"
        val opened = onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isEmpty() &&
            onAllNodes(hasTestTag("ldrpid-options-toggle")).fetchSemanticsNodes().isNotEmpty()
        if (opened) toggleBoostOptions()
        waitUntil("Boost Control offers its strategy", timeoutMillis = TIMEOUT_MS) {
            onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag(tag).scrolledToIfScrollable().performClick()
        waitForIdle()
        onNodeWithTag(tag).assertIsSelected()
        if (opened) toggleBoostOptions()
    }

    /**
     * Feed-forward on logs that would need more than 100 % duty between two KFLDRL columns: nothing of KFLDRL is
     * offered, and the page names the speeds and cells.
     */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertFeedForwardRefused() {
        openView("KFLDRL")
        waitUntil("Boost Control says why", timeoutMillis = TIMEOUT_MS) {
            textUnder("ldrpid-kfldrl-note")?.contains("more than 100 % duty") == true
        }
        val note = textUnder("ldrpid-kfldrl-note")!!
        assertTrue(
            "No feed-forward KFLDRL: the logs need more than 100 % duty at " in note && " rpm (" in note,
            "the refusal: $note"
        )
        assertTrue(
            onAllNodes(ldrpidWrite and isEnabled()).fetchSemanticsNodes().isEmpty() ||
                onAllNodes(hasTestTag("ldrpid-write-kfldrl-tick")).fetchSemanticsNodes()
                    .all { it.config.getOrNull(SemanticsProperties.Disabled) != null },
            "a refused KFLDRL must not be offered"
        )
    }

    /** What Boost Control offers under Feed-forward: KFLDRL, and KFLDIMX kept with the reason. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertFeedForwardOffers() {
        waitUntil("Boost Control offers KFLDRL", timeoutMillis = TIMEOUT_MS) { enabledTick("kfldrl") }
        assertTrue(!enabledTick("kfldimx"), "Feed-forward must keep KFLDIMX unchanged")
        openView("KFLDIMX")
        assertEquals(
            OptimizerCalculator.KFLDIMX_FEED_FORWARD_NOTE,
            textUnder("ldrpid-kfldimx-note"),
            "Feed-forward must say why KFLDIMX is kept unchanged"
        )
    }

    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.enabledTick(map: String): Boolean =
        onAllNodes(hasTestTag("ldrpid-write-$map-tick") and isEnabled()).fetchSemanticsNodes().isNotEmpty()

    private val ldrpidWrite get() = hasClickAction() and hasText("Write", substring = true) and
        hasAnyAncestor(hasTestTag("ldrpid-write-band"))

    /**
     * Writes Boost Control's feed-forward KFLDRL of a car whose KFLDIMX differs by rpm, and has [LogOracle] check the
     * written bytes against the logs' CSV text: no code of MxT's says what they should be.
     */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.writeFeedForwardKfldrlCheckedAgainstLogs(
        open: ReplaySession, platform: String, label: String, definition: File, bin: File, logs: List<File>
    ) {
        val xdf = RawXdf(definition)
        fun table(slot: CalibrationMapSlot): RawXdf.Table {
            val address = checkNotNull(open.fixture.findMap(slot)) { "$label: no $slot" }.first.zAxis.address
            return xdf.tables.first { it.z.address == address }
        }
        val drl = table(CalibrationMapSlot.KFLDRL)
        val imx = table(CalibrationMapSlot.KFLDIMX)
        val before = open.bytes()
        val rows = imx.z.values(before).let { v -> if (imx.speedAxis(before) === imx.x) v.first().indices.map { c -> v.map { it[c] } } else v }
        assertTrue(rows.distinct().size > 1, "$label: KFLDIMX must differ by engine speed for this check")
        // The note that names speeds is on KFLDRL's own view.
        openView("KFLDRL")
        val at20C = boostUses20C()
        val note = if (onAllNodes(hasTestTag("ldrpid-kfldrl-note")).fetchSemanticsNodes().isNotEmpty()) {
            textUnder("ldrpid-kfldrl-note").orEmpty()
        } else ""
        // The speeds the screen names as ones the table does not serve as the logs ask.
        val named = Regex("(\\d+) rpm").findAll(note.substringAfter("KFLDRL misses", "").substringBefore("KFLDRL cells kept"))
            .map { it.groupValues[1].toDouble() }.toSet()
        writeKfldrl()
        val proof = TuneProof(BinPair(platform, label, definition.path, bin.path), Tune.MORE, xdf)
        LogOracle(proof, logs, 1.0).feedForward(drl, imx, before, open.bytes(), named, at20C)
    }

    /** Writes KFLDRL alone from Boost Control and fails with the page's own reason when the write is refused. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.writeKfldrl() = assertEquals("Written", with(LdrpidW4Interactions) { write("KFLDRL") })

    /** Writes KFLDIMX alone from Boost Control and fails with the page's own reason when the write is refused. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.writeKfldimx() = assertEquals("Written", with(LdrpidW4Interactions) { write("KFLDIMX") })
}
