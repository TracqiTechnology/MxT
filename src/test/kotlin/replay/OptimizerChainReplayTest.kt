package replay

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import domain.model.optimizer.OptimizerCalculator
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.OptimizerW9Interactions.openView
import replay.OptimizerW9Interactions.applyProfile
import replay.OptimizerW9Interactions.assertKfldimxCells
import replay.OptimizerW9Interactions.awaitAnalysis
import replay.OptimizerW9Interactions.assertFeedForwardOffers
import replay.OptimizerW9Interactions.assertFeedForwardRefused
import replay.OptimizerW9Interactions.awaitSteadyDutyAnalysis
import replay.OptimizerW9Interactions.exportSelected
import replay.OptimizerW9Interactions.logDirectoryWithoutPvdg1
import replay.OptimizerW9Interactions.offeredExports
import replay.OptimizerW9Interactions.reloadLogs
import replay.OptimizerW9Interactions.selectBoostControlMode
import replay.OptimizerW9Interactions.selectLink
import replay.OptimizerW9Interactions.assertBoostStepWritesKfldimxAlone
import replay.LdrpidW4Interactions.textUnder
import replay.OptimizerW9Interactions.uncheckExport
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import ui.components.ChartSeries
import ui.components.ChartSeriesKey
import ui.navigation.NavigationState
import ui.screens.signalchain.SignalChainScreen
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * Signal Chain on real logs and BINs, through the project flow: a car with a
 * draft, the logs imported into its revision, the maps written into the draft from the band. The chain of each
 * family, the load reached against LDRXN, each link's share of rows OK, the kickers, the selected
 * link's chart, and the changes written. Expected values and how they were derived are in
 * [OptimizerChain]; the writes' cell words are the hand-derived ones of [OptimizerW9].
 *
 * The 551M logs were recorded on the 5120 hPa BIN (the logs name my_8D0907551M-5120.ecu), so the
 * chain sessions open that BIN. Its XDF holds KFURL twice, so a session names the table in the
 * car's setup, as [OptimizerW9Interactions.assignKfurl] does.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class OptimizerChainReplayTest {

    @Test
    fun `551M chain, link cards, charts and the write of KFLDIMX into the draft`() {
        sessions(OptimizerW9.me7Pairs.filter { "5120" in it.bin }) { ReplayFixtures.file(it) }
    }

    @Test
    @RequiresPrivateTestData
    fun `404E chain with pvdg1_w, link cards, charts and the write of KFLDIMX into the draft`() {
        sessions(OptimizerW9.med17Pairs) { PrivateTestData.file(it) }
    }

    /** The same DS1 log without pvdg1_w: the chain's boost node and link say psrg_w. */
    @Test
    @RequiresPrivateTestData
    fun `404E chain without pvdg1_w names psrg_w`() {
        val pair = OptimizerW9.med17Pairs.first()
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val open = DraftSessions.open(PrivateTestData.file(pair.xdf), PrivateTestData.file(pair.bin), family = pair.platform)
                    .also { session = it }
                applyProfile(pair)
                val log = PrivateTestData.file(pair.logs.single { it.endsWith(OptimizerW9.PVDG1_LOG) })
                val directory = logDirectoryWithoutPvdg1(log).also { logs = it }
                OptimizerW9Interactions.openCarWithLogs(directory)
                runReplayUiTest(testTimeout = 5.minutes) {
                    setContent { App(open.fixture, pair.platform) }
                    showSignalChain()
                    awaitSteadyDutyAnalysis(OptimizerChain.MED17_PSRG.wotRows)
                    val problems = mutableListOf<String>()
                    chainProblems(OptimizerChain.MED17_PSRG, problems)
                    assertTrue(problems.isEmpty(), problems.joinToString("\n"))
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
            }
        }
    }

    /**
     * The log ran Ethanol 1, so its rows' targets are read from that slot's KFRLXTSRN, the slot Simulate runs. Ten of
     * the 189 rows from 3500 rpm ask for less than that map allows while the torque limit is far above it: they are
     * counted apart, no row is held back by torque and no KFMIOP is asked for. 213.3 %, 189 and 10 were worked out from
     * the XDF's equations, the BIN's words and the CSV.
     */
    @Test
    @RequiresPrivateTestData
    fun `404E Stage 1 reads the map slot its log ran and blames torque for no row below the temperature limit`() {
        val pair = OptimizerW9.med17Pairs.first()
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val open = DraftSessions.open(PrivateTestData.file(pair.xdf), PrivateTestData.file(pair.bin), family = pair.platform)
                    .also { session = it }
                applyProfile(pair)
                val log = PrivateTestData.file(pair.logs.single { it.endsWith(OptimizerW9.PVDG1_LOG) })
                val directory = OptimizerW9Interactions.logDirectory(listOf(log)).also { logs = it }
                OptimizerW9Interactions.openCarWithLogs(directory)
                runReplayUiTest(testTimeout = 5.minutes) {
                    setContent { App(open.fixture, pair.platform) }
                    showSignalChain()
                    awaitAnalysis(OptimizerW9.PVDG1_LOG_WOT_ROWS)
                    assertEquals("Average load reached 220.8 % of the 213.3 % target", textOfTag("sc-headline"))
                    assertEquals("100 % of 179 rows OK", cardText("sc-ok-TORQUE"))
                    assertEquals("10 of 189 WOT rows ask for less than KFRLXTSRN allows", cardText("sc-besides-TORQUE"))
                    assertEquals(null, kicker("TORQUE"))
                    val offered = offeredExports()
                    assertTrue("kfmiop" !in offered, "no row is held back by torque, but the band offers $offered")

                    onNodeWithTag("rail-sub-Simulate").performClick()
                    waitUntil("Simulate reads the log's slot", timeoutMillis = 120_000) {
                        selected("sim-ds1-bank-ethanol") && selected("sim-ds1-slot-1")
                    }
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
            }
        }
    }

    /**
     * The 551M XDF holds KFURL twice. With no table named in the car's setup MxT does not pick one: the
     * PLSOL and VE cards read "Can't check", with no % and no kicker, and KFPBRK (fitted through the VE
     * model) is not offered. Torque and Boost are judged exactly as with the table named.
     */
    @Test
    fun `551M with KFURL defined twice and none assigned does not judge PLSOL or VE`() {
        val pair = OptimizerW9.me7Pairs.single { it.label == "551M nyet 5120" }
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val xdf = ReplayFixtures.file(pair.xdf)
                val open = DraftSessions.open(xdf, ReplayFixtures.file(pair.bin), family = pair.platform)
                    .also { session = it }
                applyProfile(pair, assignKfurl = false)
                val directory = OptimizerW9Interactions.logDirectory(pair.logs.map { ReplayFixtures.file(it) }).also { logs = it }
                OptimizerW9Interactions.openCarWithLogs(directory)
                runReplayUiTest(testTimeout = 10.minutes) {
                    setContent { App(open.fixture, pair.platform) }
                    showSignalChain()
                    awaitSteadyDutyAnalysis(pair.wotRows)
                    val expect = OptimizerChain.ME7
                    val twice = "Can't check: KFURL is defined twice in the definition file"
                    for (link in listOf("PLSOL", "VE")) {
                        assertEquals(twice, cardText("sc-ok-$link"), "$link card")
                        assertEquals(0, count("sc-rows-$link"), "$link has no rows to show")
                        assertEquals(null, kicker(link), "$link carries no kicker")
                    }
                    assertEquals(okText(expect.torquePercent, expect.torqueRows), cardText("sc-ok-TORQUE"))
                    assertEquals(okText(expect.boostPercent, expect.boostRows), cardText("sc-ok-BOOST"))
                    // Boost is the only judged link under 80 %: it is the one to fix first
                    assertEquals("fix first", kicker("BOOST"))
                    assertTrue("kfpbrk" !in offeredExports(), "KFPBRK is fitted through the VE model: not offered, got ${offeredExports()}")
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
            }
        }
    }

    /**
     * Logs with no WOT rows (three public 551M logs read at part throttle: the Logger's "3 logs from R1"
     * case) leave nothing to correct: no map is listed and there is no write band, where it used to
     * offer "KFLDIMX · 0 cells" and "Write 1 map".
     */
    @Test
    fun `551M logs with no WOT rows offer no map and no write button`() {
        val pair = OptimizerW9.me7Pairs.single { it.label == "551M nyet 5120" }
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val open = DraftSessions.open(ReplayFixtures.file(pair.xdf), ReplayFixtures.file(pair.bin), family = pair.platform)
                    .also { session = it }
                applyProfile(pair)
                val directory = OptimizerW9Interactions.logDirectory(
                    listOf("log_typical_20190714_085416.csv", "log_typical_20200829_210803.csv", "log_typical_20200906_111205.csv")
                        .map { File("example/me7/logs/me7/$it") }
                ).also { logs = it }
                OptimizerW9Interactions.openCarWithLogs(directory)
                runReplayUiTest(testTimeout = 10.minutes) {
                    setContent { App(open.fixture, pair.platform) }
                    showSignalChain()
                    awaitAnalysis(0)
                    assertEquals("No row reached WOT", textOfTag("sc-empty"))
                    assertExists("sc-node-0")
                    assertTrue(offeredExports().isEmpty(), "no map is offered, got ${offeredExports()}")
                    assertEquals(0, count("sc-write-band"), "no write band")
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
            }
        }
    }

    /** MED9 has the code's four links and the MAF check before any log is loaded; Motronic has no chain. */
    @Test
    fun `551M takes Feed-forward on a KFLDIMX that differs by rpm and gives Bosch PID back as it was`() {
        val pair = OptimizerW9.me7Pairs.single { it.label == "551M stock" }
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val xdf = ReplayFixtures.file(pair.xdf)
                val open = DraftSessions.open(xdf, ReplayFixtures.file(pair.bin), family = pair.platform).also { session = it }
                assertTrue(open.xdfLoaded, "the app must load ${xdf.name}")
                applyProfile(pair)
                val files = pair.logs.map(ReplayFixtures::file)
                val directory = OptimizerW9Interactions.logDirectory(files).also { logs = it }
                OptimizerW9Interactions.openCarWithLogs(directory)

                runReplayUiTest(testTimeout = 10.minutes) {
                    setContent { App(open.fixture, pair.platform) }
                    showSignalChain()
                    awaitAnalysis(pair.wotRows)
                    fun boostMaps(expected: String) = waitUntil("the band offers $expected for boost", timeoutMillis = 120_000) {
                        textUnder("sc-maps-BOOST") == expected
                    }
                    fun press(tag: String) = with(OptimizerW9Interactions) {
                        onNodeWithTag(tag).scrolledToIfScrollable().performClick()
                    }
                    fun cells(map: String): List<List<String>> {
                        openBoost(map)
                        waitUntil("Boost Control shows $map", timeoutMillis = 120_000) {
                            textUnder("ldrpid-${map.lowercase()}-calculated-cell-0-0") != null
                        }
                        val size = checkNotNull(open.fixture.findMap(CalibrationMapSlot.valueOf(map))).second
                        return LdrpidW4Interactions.run {
                            cells("ldrpid-${map.lowercase()}-calculated", size.yAxis.size, size.xAxis.size)
                        }
                    }

                    // Under Bosch PID: a typed cell, and KFLDIMX left out of the write.
                    cells("KFLDRL")
                    ComposeInteractions.run { editCell("ldrpid-kfldrl-calculated-cell-0-1", "12.5") }
                    cells("KFLDIMX")
                    with(LdrpidW4Interactions) { awaitMapOffered("KFLDIMX") }
                    press("ldrpid-write-kfldimx-tick")
                    val boschDrl = cells("KFLDRL")
                    val boschImx = cells("KFLDIMX")
                    showSignalChain()
                    boostMaps("KFLDRL")

                    press("sc-strategy-feed-forward")
                    waitUntil("Signal Chain takes Feed-forward") { selected("sc-strategy-feed-forward") }
                    openStep(CalibrationStepId.BOOST_CONTROL)
                    assertFeedForwardOffers()
                    assertTrue(selected("ldrpid-strategy-feed-forward"), "one choice for both pages")
                    assertTrue(cells("KFLDRL") != boschDrl, "Feed-forward reads the logs its own way")

                    showSignalChain()
                    press("sc-strategy-bosch-pid")
                    boostMaps("KFLDRL")
                    assertEquals(boschDrl, cells("KFLDRL"), "KFLDRL, typed cell and all")
                    assertEquals(boschImx, cells("KFLDIMX"), "KFLDIMX")
                    assertTrue(selected("ldrpid-strategy-bosch-pid"))
                    showSignalChain()
                    boostMaps("KFLDRL")

                    // The same choice made on Boost Control, and its KFLDRL written.
                    openStep(CalibrationStepId.BOOST_CONTROL)
                    selectBoostControlMode(OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL)
                    cells("KFLDRL")
                    showSignalChain()
                    assertTrue(selected("sc-strategy-feed-forward"), "changed on one page, changed on the other")
                    openBoost("KFLDRL")
                    with(OptimizerW9Interactions) {
                        writeFeedForwardKfldrlCheckedAgainstLogs(open, "ME7", pair.label, xdf, ReplayFixtures.file(pair.bin), files)
                    }
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
            }
        }
    }

    /**
     * 404E Stage 4's logs would need more than 100 % duty, so Feed-forward is refused. Signal Chain keeps the Boost
     * Control row, unticked and disabled, with the refusal Boost Control shows.
     */
    @Test
    @RequiresPrivateTestData
    fun `404E Stage 4 with Feed-forward refused keeps a disabled Boost Control row with Boost Control's words`() {
        val pair = OptimizerW9.med17Pairs.single { it.label == "404E Stage 4" }
        val file = PrivateTestData::file
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val open = DraftSessions.open(file(pair.xdf), file(pair.bin), family = pair.platform).also { session = it }
                applyProfile(pair)
                val stock = open.bytes()
                logs = OptimizerW9Interactions.logDirectory(pair.logs.map(file))
                OptimizerW9Interactions.openCarWithLogs(logs!!)
                runReplayUiTest(testTimeout = 10.minutes) {
                    fun press(tag: String) = with(OptimizerW9Interactions) {
                        onNodeWithTag(tag).scrolledToIfScrollable().performClick()
                    }
                    setContent { App(open.fixture, pair.platform) }
                    showSignalChain()
                    fun boostRow() = textUnder("sc-maps-BOOST") to textUnder("sc-reason-BOOST")
                    waitUntil("the band has a Boost Control row", timeoutMillis = 120_000) {
                        count("sc-tick-BOOST") == 1 && count("sc-analysing") == 0
                    }
                    val before = boostRow()

                    press("sc-strategy-feed-forward")
                    waitUntil("the band says why Feed-forward is refused", timeoutMillis = 120_000) {
                        "more than 100 % duty" in textUnder("sc-reason-BOOST").orEmpty()
                    }
                    val reason = checkNotNull(textUnder("sc-reason-BOOST"))
                    assertTrue("more than 100 % duty" in reason && " rpm (" in reason, reason)
                    assertEquals(0, count("sc-maps-BOOST"), "a refused step names no map")
                    onNodeWithTag("sc-tick-BOOST").assertIsOff().assertIsNotEnabled()

                    openBoost("KFLDRL")
                    waitUntil("Boost Control shows its refusal", timeoutMillis = 120_000) {
                        textUnder("ldrpid-kfldrl-note") != null
                    }
                    assertEquals(textUnder("ldrpid-kfldrl-note"), reason, "the words are Boost Control's")

                    showSignalChain()
                    press("sc-strategy-bosch-pid")
                    waitUntil("the Boost Control row is as before", timeoutMillis = 120_000) {
                        boostRow() == before
                    }
                    assertTrue(stock.contentEquals(open.bytes()), "nothing was written")
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
            }
        }
    }

    @Test
    fun `MED9 shows its chain without logs and Motronic says it has none`() {
        try {
            ReplayHarness.setActiveFixture(null)
            CarLogs.open(emptyList(), EcuPlatform.MED9)
            val med9Fixture = ReplayHarness.currentFixture()
            runReplayUiTest {
                setContent { med9Fixture.ProvideKoin { SignalChainScreen() } }
                waitForIdle()
                assertEquals(OptimizerChain.ME7.nodes, nodes(), "MED9 chain nodes")
                for (link in listOf("TORQUE", "PLSOL", "BOOST", "VE")) assertExists("sc-link-$link")
                assertEquals("No logs yet", textOfTag("sc-empty"), "MED9 empty state")
                assertTrue(count("sc-ok-TORQUE") == 0, "no % of rows OK before a log is loaded")
            }
            med9Fixture.close()
            ReplayHarness.setActiveFixture(null)
            CarLogs.open(emptyList(), EcuPlatform.MOTRONIC)
            val motronicFixture = ReplayHarness.currentFixture()
            runReplayUiTest {
                setContent { motronicFixture.ProvideKoin { SignalChainScreen() } }
                waitForIdle()
                assertEquals(1, onAllNodes(hasText(OptimizerChain.MOTRONIC)).fetchSemanticsNodes().size, "Motronic message")
                assertTrue(count("sc-node-0") == 0, "Motronic must not show a chain")
                assertTrue(count("sc-link-TORQUE") == 0, "Motronic must not show a link")
            }
        } finally {
            ReplayHarness.activeFixture?.close()
            ReplayHarness.setActiveFixture(null)
        }
    }

    /** The app on [fixture]'s car, Signal Chain open. */
    @Composable
    private fun App(fixture: TestCarFixture, platform: EcuPlatform) {
        val navigation = remember {
            NavigationState(initialEcuPlatform = platform, initialCarOpen = true)
                .also { it.openStep(CalibrationStepId.SIGNAL_CHAIN) }
        }
        MxTAppWithCar(navigation, fixture = fixture)
    }

    private fun ComposeUiTest.showSignalChain() {
        openStep(CalibrationStepId.SIGNAL_CHAIN)
        waitForIdle()
    }

    private fun ComposeUiTest.openBoost(view: String) {
        openStep(CalibrationStepId.BOOST_CONTROL)
        openView(view)
    }

    // Plain tests over the BINs in scope (not a factory): scripts/verify-test-catches-bug
    // matches results by method name.
    private fun sessions(pairs: List<OptimizerW9.Pair>, file: (String) -> File) {
        val failures = pairs.mapNotNull { pair ->
            runCatching {
                if (pair.isFeedForward) {
                    feedForwardChainSession(pair, file)
                }
                if (pair.label == "404E Stage 1") {
                    feedForwardChainWriteSession(pair, file)
                }
                session(pair, file)
            }.exceptionOrNull()?.let { pair.label to it }
        }
        if (failures.isNotEmpty()) {
            throw AssertionError(
                failures.joinToString("\n") { (label, cause) -> "$label: ${cause.message}" }, failures.first().second
            )
        }
    }

    /**
     * Signal chain tab end-to-end with Feed-forward chosen on 404E Stage 4: chain link counts, the BOOST link
     * without a KFLDRL or KFLDIMX fix because these logs would need over 100 % duty, the write of what is offered,
     * and the reopen.
     */
    private fun feedForwardChainSession(pair: OptimizerW9.Pair, file: (String) -> File) {
        val expect = OptimizerChain.med17(pair)
        val snapshots = Files.createTempDirectory("mxt-chain-ff").toFile()
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val xdf = file(pair.xdf)
                var open = DraftSessions.open(xdf, file(pair.bin), family = pair.platform).also { session = it }
                assertTrue(open.xdfLoaded, "the app must load ${xdf.name}")
                applyProfile(pair)
                val stock = open.bytes()
                val directory = OptimizerW9Interactions.logDirectory(pair.logs.map(file)).also { logs = it }
                val generation = mutableStateOf(0)
                val activeFixture = mutableStateOf<TestCarFixture?>(open.fixture)

                OptimizerW9Interactions.openCarWithLogs(directory)
                runReplayUiTest(testTimeout = 10.minutes) {
                    setContent {
                        activeFixture.value?.let { f ->
                            key(generation.value) { App(f, pair.platform) }
                        }
                    }
                    showSignalChain()
                    awaitSteadyDutyAnalysis(pair.wotRows)
                    // Stage 4's KFLDIMX is equal at every rpm; Feed-forward is the tuner's choice, never picked for them.
                    openStep(CalibrationStepId.BOOST_CONTROL)
                    selectBoostControlMode(OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL)
                    // These logs would need more than 100 % duty, so neither boost map is offered.
                    openView("KFLDRL")
                    assertFeedForwardRefused()
                    openView("KFLDIMX")
                    waitUntil(timeoutMillis = 120_000) { textUnder("ldrpid-kfldimx-note") != null }
                    assertEquals(
                        OptimizerCalculator.KFLDIMX_FEED_FORWARD_NOTE, textUnder("ldrpid-kfldimx-note"),
                        "${pair.label} (Feed-Forward): Boost Control says why KFLDIMX is kept"
                    )
                    showSignalChain()
                    val problems = mutableListOf<String>()
                    chainProblems(expect, problems)
                    val offered = offeredExports()
                    if ("kfldrl" in offered || "kfldimx" in offered) {
                        problems += "${pair.label} (Feed-Forward): the band offers $offered"
                    }
                    assertTrue(problems.isEmpty(), problems.joinToString("\n"))

                    if (offered.isNotEmpty()) {
                        assertEquals(OptimizerW9.written(offered.size), exportSelected(offered.size), "Feed-Forward Signal chain write status")
                    }
                    val written = open.bytes()
                    val torque = OptimizerKfmiopWrites.torqueRegions()
                    val outside = SweepOracles.nonChecksumChangedOffsets(stock, written).filter { at -> torque.none { at in it } }
                    assertTrue(outside.isEmpty(), "Feed-Forward write changed ${outside.size} bytes outside the torque maps")
                    if (offered.isEmpty()) assertTrue(stock.contentEquals(written), "nothing offered, so the BIN must not change")

                    val copy = File(snapshots, "written-ff-${File(pair.bin).name}").apply { writeBytes(written) }
                    activeFixture.value = null
                    waitForIdle()
                    open.close()
                    open = DraftSessions.open(xdf, copy, family = pair.platform).also { session = it }
                    applyProfile(pair)
                    activeFixture.value = open.fixture
                    generation.value++
                    showSignalChain()
                    OptimizerW9Interactions.openCarWithLogs(directory)
                    reloadLogs()
                    awaitSteadyDutyAnalysis(pair.wotRows)
                    assertTrue(written.contentEquals(open.bytes()), "Feed-Forward reopen must not change the BIN")
                }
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

    /**
     * Signal chain with Feed-forward chosen on a car whose logs prove no duty over 100 %: the BOOST link offers
     * KFLDRL and not KFLDIMX, only KFLDRL and torque bytes change, and the choice survives a restart.
     */
    private fun feedForwardChainWriteSession(pair: OptimizerW9.Pair, file: (String) -> File) {
        val expect = OptimizerChain.med17(pair)
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val xdf = file(pair.xdf)
                val open = DraftSessions.open(xdf, file(pair.bin), family = pair.platform).also { session = it }
                assertTrue(open.xdfLoaded, "the app must load ${xdf.name}")
                applyProfile(pair)
                val stock = open.bytes()
                val kfldrlDef = checkNotNull(open.fixture.findMap(CalibrationMapSlot.KFLDRL)?.first)
                val kfldrlRange = kfldrlDef.zAxis.address until
                    (kfldrlDef.zAxis.address + kfldrlDef.zAxis.rowCount * kfldrlDef.zAxis.columnCount * (kfldrlDef.zAxis.sizeBits / 8))
                // The tuner's choice, saved with the car as Boost Control saves it.
                open.fixture.settings.setFeedForward(true)
                val directory = OptimizerW9Interactions.logDirectory(pair.logs.map(file)).also { logs = it }
                val generation = mutableStateOf(0)
                val activeFixture = mutableStateOf<TestCarFixture?>(open.fixture)

                OptimizerW9Interactions.openCarWithLogs(directory)
                runReplayUiTest(testTimeout = 10.minutes) {
                    setContent {
                        activeFixture.value?.let { f ->
                            key(generation.value) { App(f, pair.platform) }
                        }
                    }
                    showSignalChain()
                    awaitAnalysis(pair.wotRows)
                    openStep(CalibrationStepId.BOOST_CONTROL)
                    selectBoostControlMode(OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL)
                    openView("KFLDIMX")
                    waitUntil(timeoutMillis = 120_000) { textUnder("ldrpid-kfldimx-note") != null }
                    assertEquals(
                        OptimizerCalculator.KFLDIMX_FEED_FORWARD_NOTE, textUnder("ldrpid-kfldimx-note"),
                        "${pair.label} (Feed-Forward): Boost Control says why KFLDIMX is kept"
                    )
                    showSignalChain()
                    val problems = mutableListOf<String>()
                    chainProblems(expect, problems)
                    val offered = offeredExports()
                    if ("kfldrl" !in offered || "kfldimx" in offered) {
                        problems += "${pair.label} (Feed-Forward): the band offers $offered"
                    }
                    assertTrue(problems.isEmpty(), problems.joinToString("\n"))

                    assertEquals(OptimizerW9.written(offered.size), exportSelected(offered.size), "Feed-Forward Signal chain write status")
                    val written = open.bytes()
                    val torque = OptimizerKfmiopWrites.torqueRegions()
                    val outside = SweepOracles.nonChecksumChangedOffsets(stock, written)
                        .filter { at -> at !in kfldrlRange && torque.none { at in it } }
                    assertTrue(outside.isEmpty(), "Feed-Forward write changed ${outside.size} bytes outside KFLDRL and torque maps")
                    assertTrue(ReplayOracles.changedOffsets(stock, written).isNotEmpty(), "Feed-Forward write changed nothing")

                    // The app restarted on the same car: the choice and the bytes are still there.
                    activeFixture.value = null
                    waitForIdle()
                    DraftSessions.reopenSameCar(open)
                    activeFixture.value = open.fixture
                    generation.value++
                    showSignalChain()
                    awaitAnalysis(pair.wotRows)
                    assertTrue(open.fixture.settings.feedForward.value, "the car must still have Feed-forward chosen")
                    openStep(CalibrationStepId.BOOST_CONTROL)
                    openView("KFLDRL")
                    assertFeedForwardOffers()
                    assertTrue(written.contentEquals(open.bytes()), "Feed-Forward reopen must not change the BIN")
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
            }
        }
    }

    private fun session(pair: OptimizerW9.Pair, file: (String) -> File) {
        val expect = if (pair.platform == EcuPlatform.MED17) OptimizerChain.med17(pair) else OptimizerChain.ME7
        val snapshots = Files.createTempDirectory("mxt-chain").toFile()
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val xdf = file(pair.xdf)
                var open = DraftSessions.open(xdf, file(pair.bin), family = pair.platform).also { session = it }
                assertTrue(open.xdfLoaded, "the app must load ${xdf.name}")
                applyProfile(pair)
                val stock = open.bytes()
                val directory = OptimizerW9Interactions.logDirectory(pair.logs.map(file)).also { logs = it }
                val generation = mutableStateOf(0)
                val activeFixture = mutableStateOf<TestCarFixture?>(open.fixture)

                // ── The chain before any log: its shape, no counts ──
                runReplayUiTest(testTimeout = 10.minutes) {
                    setContent {
                        activeFixture.value?.let { f ->
                            key(generation.value) { App(f, pair.platform) }
                        }
                    }
                    showSignalChain()
                    assertEquals(expect.nodes.size, nodes().size, "nodes before a log is loaded")
                    assertTrue(count("sc-ok-TORQUE") == 0, "no % of rows OK before a log is loaded")
                }

                // ── The chain on the car's logs (imported into R0) ──
                OptimizerW9Interactions.openCarWithLogs(directory)
                runReplayUiTest(testTimeout = 10.minutes) {
                    setContent {
                        activeFixture.value?.let { f ->
                            key(generation.value) { App(f, pair.platform) }
                        }
                    }
                    showSignalChain()
                    awaitSteadyDutyAnalysis(pair.wotRows)
                    if (pair.isFeedForward) {
                        // Explicitly exercise the Bosch Linearized PID (KFLDIMX) Signal Chain path on a Feed-Forward BIN.
                        openStep(CalibrationStepId.BOOST_CONTROL)
                        selectBoostControlMode(OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID)
                        showSignalChain()
                    }
                    val problems = mutableListOf<String>()
                    chainProblems(expect, problems)
                    assertTrue(problems.isEmpty(), problems.joinToString("\n"))

                    // ── What is offered for the draft, the refusal, the write ──
                    assertBoostStepWritesKfldimxAlone()

                    // #170: a KFMIOP row whose scaled words would pass u16 stays as the BIN has it, so the batch is
                    // written, not refused ("Refusing to write 'KFMIOP' ... 100.00641").
                    val offered = offeredExports()
                    if (pair.platform == EcuPlatform.ME7) {
                        assertEquals(listOf("kfmiop", "kfmirl", "kfurl", "kfpbrk", "kfldimx"), offered, "maps offered")
                        uncheckExport("kfpbrk")
                        assertEquals(OptimizerW9.written(3), exportSelected(3), "status of the write of KFMIOP, KFMIRL and KFLDIMX")
                    } else {
                        assertTrue("kfldimx" in offered, "maps offered: $offered")
                        assertEquals(OptimizerW9.written(offered.size), exportSelected(offered.size), "status of the write")
                    }
                    val written = open.bytes()
                    val wrong = pair.cells.mapNotNull { cell ->
                        val at = OptimizerW9.cellAddress(pair, cell.row, cell.col)
                        val word = OptimizerW9.u16(written, at)
                        if (word == cell.raw8) null else "0x${at.toString(16)} (${cell.row},${cell.col}) holds $word, expected ${cell.raw8}"
                    }
                    assertTrue(wrong.isEmpty(), "KFLDIMX words after the write:\n${wrong.joinToString("\n")}")
                    val torque = if (pair.platform == EcuPlatform.ME7) listOf(
                        OptimizerKfmiopWrites.region(OptimizerW9.ME7_KFMIOP),
                        OptimizerKfmiopWrites.region(OptimizerKfmiopWrites.ME7_KFMIRL)
                    ) else OptimizerKfmiopWrites.torqueRegions()
                    val outside = SweepOracles.nonChecksumChangedOffsets(stock, written)
                        .filter { at -> at !in pair.z until pair.z + OptimizerW9.Z_BYTES && torque.none { at in it } }
                    assertTrue(outside.isEmpty(), "the write changed ${outside.size} bytes outside KFLDIMX, KFMIOP and KFMIRL z (KFURL and KFPBRK included)")
                    assertTrue(ReplayOracles.changedOffsets(stock, written).isNotEmpty(), "the write changed nothing")

                    // ── The app re-parses the draft's BIN and shows the written words ──
                    open.awaitShownMatchesDisk()
                    waitForIdle()
                    openBoost("KFLDIMX")
                    assertKfldimxCells("Current KFLDIMX after the write", "ldrpid-kfldimx-original", pair) { it.raw8 * OptimizerW9.Z_FACTOR }

                    // ── Reopen the written BIN in a fresh session (a new car, its R0 given the same logs) ──
                    val copy = File(snapshots, "written-${File(pair.bin).name}").apply { writeBytes(written) }
                    activeFixture.value = null
                    waitForIdle()
                    open.close()
                    open = DraftSessions.open(xdf, copy, family = pair.platform).also { session = it }
                    applyProfile(pair)
                    activeFixture.value = open.fixture
                    generation.value++
                    showSignalChain()
                    OptimizerW9Interactions.openCarWithLogs(directory)
                    reloadLogs()
                    awaitSteadyDutyAnalysis(pair.wotRows)
                    openBoost("KFLDIMX")
                    assertKfldimxCells("Current KFLDIMX, reopened", "ldrpid-kfldimx-original", pair) { it.raw8 * OptimizerW9.Z_FACTOR }
                    assertTrue(written.contentEquals(open.bytes()), "reopening must not change the BIN")
                }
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

    // ── What Signal Chain shows ─────────────────────────────────────────

    private fun okText(percent: Int, rows: Int) = "$percent % of ${"%,d".format(java.util.Locale.ROOT, rows)} rows OK"

    /** Collects every difference of the open chain from [expect] into [problems]. */
    private fun ComposeUiTest.chainProblems(expect: OptimizerChain.Expect, problems: MutableList<String>) {
        fun check(what: String, expected: Any?, actual: Any?) {
            if (expected != actual) problems += "${expect.label} $what: shows $actual, expected $expected"
        }
        check("headline", expect.headline, textOfTag("sc-headline"))
        check("nodes", expect.nodes, nodes())
        val torqueCard = if (expect.torqueRows == 0) "No rows to check" else okText(expect.torquePercent, expect.torqueRows)
        check("Torque % of rows OK", torqueCard, cardText("sc-ok-TORQUE"))
        check("Torque rows counted apart", expect.torqueBesides, cardText("sc-besides-TORQUE"))
        check("Boost % of rows OK", okText(expect.boostPercent, expect.boostRows), cardText("sc-ok-BOOST"))

        // Torque is at 80 % or more: no kicker. Boost is below: the only MED17 link to fix is "Fix first".
        val med17 = expect.nodes.contains("pvdg1_w") || expect.nodes.contains("psrg_w")
        check("Torque kicker", null, kicker("TORQUE"))
        if (med17) {
            check("Boost kicker", "fix first", kicker("BOOST"))
            check("PLSOL card", 0, count("sc-link-PLSOL"))
            check("VE card", 0, count("sc-link-VE"))
            check("dashed steps", 2, count("sc-adapted-1") + count("sc-adapted-3"))
        } else {
            // ME7: Boost (7 %) is below 80 %, so it carries a kicker; one link is "Fix first".
            check("Boost has a kicker", true, kicker("BOOST") != null)
            val firsts = listOf("TORQUE", "PLSOL", "BOOST", "VE").count { kicker(it) == "fix first" }
            check("links marked Fix first", 1, firsts)
            // The screen lists only limits that were reached, and the 509 g/s peak of these logs does not reach the MAF's.
            val warnings = (0..9).mapNotNull { textOfTag("sc-limit-$it") }
            check("MAF warnings", emptyList<String>(), warnings.filter { "MAF" in it })
        }

        if (expect.torqueRows == 0) {
            check("Torque has no rows to show", 0, count("sc-rows-TORQUE"))
        } else {
            selectLink("TORQUE")
            check("Torque finding", expect.torqueFinding, textOfTag("sc-finding"))
            plotProblems(expect, expect.torquePlots, problems)
        }
        selectLink("BOOST")
        check("Boost finding", expect.boostFinding, textOfTag("sc-finding"))
        plotProblems(expect, expect.boostPlots, problems)
        if (!med17) {
            check("PLSOL card", expect.plsolCard.grouped(expect.wotRows), cardText("sc-ok-PLSOL"))
            selectLink("PLSOL")
            check("PLSOL finding", expect.plsolFinding, textOfTag("sc-finding"))
            check("VE card", expect.veCard.grouped(expect.wotRows), cardText("sc-ok-VE"))
            selectLink("VE")
            check("VE finding", expect.veFinding, textOfTag("sc-finding"))
            plotProblems(expect, expect.vePlots, problems)
        }
    }

    /** The card writes its row count with a thousands separator. */
    private fun String.grouped(rows: Int) = replace("of $rows rows", "of ${"%,d".format(java.util.Locale.ROOT, rows)} rows")

    /** Every series of [plots] is on the selected link's chart with its hand-derived size, mean and a named point. */
    private fun ComposeUiTest.plotProblems(
        expect: OptimizerChain.Expect, plots: List<OptimizerChain.Plot>, problems: MutableList<String>
    ) {
        val shown = onAllNodes(SemanticsMatcher.keyIsDefined(ChartSeriesKey), useUnmergedTree = true)
            .fetchSemanticsNodes().flatMap { it.config[ChartSeriesKey] }
        for (plot in plots) {
            val series: ChartSeries? = shown.firstOrNull { it.name == plot.name }
            if (series == null) {
                problems += "${expect.label}: no chart series '${plot.name}'; the charts draw ${shown.map { it.name }}"
                continue
            }
            if (series.points.size != plot.points) {
                problems += "${expect.label} '${plot.name}': ${series.points.size} points, expected ${plot.points}"
            }
            val mean = series.points.map { it.second }.average()
            if (plot.meanY != null && abs(mean - plot.meanY) > 0.0005) {
                problems += "${expect.label} '${plot.name}': mean ${"%.4f".format(mean)}, expected ${plot.meanY}"
            }
            plot.point?.let { (x, y) ->
                if (series.points.none { abs(it.first - x) < 1e-9 && abs(it.second - y) < 1e-9 }) {
                    problems += "${expect.label} '${plot.name}': no point ($x, $y)"
                }
            }
        }
    }

    /** The text of a part of a link card: the card is one clickable node, so its parts live in the unmerged tree. */
    private fun ComposeUiTest.cardText(tag: String): String? =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
            ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

    /** The first text under [tag]: an uppercased label also holds its drawn child. */
    private fun ComposeUiTest.firstTextUnder(tag: String): String? {
        fun first(node: SemanticsNode): String? =
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
                ?: node.children.firstNotNullOfOrNull(::first)
        return onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()?.let(::first)
    }

    /** A link card's kicker, lower case; null where it has none. */
    private fun ComposeUiTest.kicker(link: String): String? =
        firstTextUnder("sc-kicker-$link")?.trim()?.lowercase(java.util.Locale.ROOT)?.ifEmpty { null }

    private fun ComposeUiTest.nodes(): List<String> =
        (0..9).mapNotNull { textOfTag("sc-node-$it") }

    private fun ComposeUiTest.count(tag: String): Int =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().size

    private fun ComposeUiTest.selected(tag: String): Boolean =
        onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().singleOrNull()?.config?.getOrNull(SemanticsProperties.Selected) == true

    private fun ComposeUiTest.assertExists(tag: String) {
        assertTrue(count(tag) >= 1, "no node tagged $tag")
    }
}
