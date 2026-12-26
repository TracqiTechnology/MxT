package replay

import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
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
import replay.OptimizerW9Interactions.uncheckExport
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import ui.components.ChartSeries
import ui.components.ChartSeriesKey
import ui.screens.optimizer.OptimizerScreen
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * The Optimizer's Signal chain tab on real logs and BINs, through the project flow: a car with a
 * draft, the logs imported into its revision, the maps written into the draft. The chain of each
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
                    setContent { open.fixture.ProvideKoin { OptimizerScreen() } }
                    waitForIdle()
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
                    setContent { open.fixture.ProvideKoin { OptimizerScreen() } }
                    waitForIdle()
                    awaitSteadyDutyAnalysis(pair.wotRows)
                    openView("Signal chain")
                    val expect = OptimizerChain.ME7
                    val twice = "Can't check: KFURL is defined twice in the definition file"
                    for (link in listOf("PLSOL", "VE")) {
                        assertEquals(twice, cardText("opt-chain-norows-$link"), "$link card")
                        assertEquals(0, count("opt-chain-ok-$link"), "$link shows no % of rows OK")
                        assertEquals(null, cardText("opt-chain-kicker-$link"), "$link carries no kicker")
                    }
                    assertEquals("${expect.torquePercent} % of ${expect.torqueRows} rows OK", cardText("opt-chain-ok-TORQUE"))
                    assertEquals("${expect.boostPercent} % of ${expect.boostRows} rows OK", cardText("opt-chain-ok-BOOST"))
                    // Boost is the only judged link under 80 %: it is the one to fix first
                    assertEquals("Fix first", cardText("opt-chain-kicker-BOOST"))
                    selectLink("PLSOL")
                    assertEquals(twice, textOfTag("opt-link-finding"), "PLSOL plate")
                    assertEquals(0, count("opt-link-fixnote"), "no KFURL advice")
                    selectLink("VE")
                    assertEquals(twice, textOfTag("opt-link-finding"), "VE plate")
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
     * case) leave nothing to correct: the Changes plate lists no map and offers no write, where it used to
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
                    setContent { open.fixture.ProvideKoin { OptimizerScreen() } }
                    waitForIdle()
                    awaitAnalysis(0)
                    // With no rows there is no analysis: the screen shows the chain and its plates without tabs.
                    assertExists("opt-changes-title")
                    assertTrue(offeredExports().isEmpty(), "no map is offered, got ${offeredExports()}")
                    assertEquals(0, count("opt-export-write"), "no write button")
                    assertEquals(0, count("opt-export-status"), "no write status")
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
    fun `MED9 shows its chain without logs and Motronic says it has none`() {
        try {
            ReplayHarness.setActiveFixture(null)
            CarLogs.open(emptyList(), EcuPlatform.MED9)
            val med9Fixture = ReplayHarness.currentFixture()
            runReplayUiTest {
                setContent { med9Fixture.ProvideKoin { OptimizerScreen() } }
                waitForIdle()
                assertEquals(OptimizerChain.ME7.nodes, nodes(), "MED9 chain nodes")
                for (link in listOf("TORQUE", "PLSOL", "BOOST", "VE")) assertExists("opt-chain-link-$link")
                assertEquals(
                    "No logs yet: import logs into the revision to see how many WOT rows each link gets right.",
                    textOfTag("opt-chain-empty"), "MED9 empty state"
                )
                assertTrue(count("opt-chain-ok-TORQUE") == 0, "no % of rows OK before a log is loaded")
            }
            med9Fixture.close()
            ReplayHarness.setActiveFixture(null)
            CarLogs.open(emptyList(), EcuPlatform.MOTRONIC)
            val motronicFixture = ReplayHarness.currentFixture()
            runReplayUiTest {
                setContent { motronicFixture.ProvideKoin { OptimizerScreen() } }
                waitForIdle()
                assertEquals(OptimizerChain.MOTRONIC, textOfTag("opt-chain-unsupported"), "Motronic message")
                assertTrue(count("opt-chain-node-0") == 0, "Motronic must not show a chain")
                assertTrue(count("opt-chain-link-TORQUE") == 0, "Motronic must not show a link")
            }
        } finally {
            ReplayHarness.activeFixture?.close()
            ReplayHarness.setActiveFixture(null)
        }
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
        val expect = OptimizerChain.MED17_PVDG1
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
                            key(generation.value) { f.ProvideKoin { OptimizerScreen() } }
                        }
                    }
                    waitForIdle()
                    awaitSteadyDutyAnalysis(pair.wotRows)
                    // Stage 4's KFLDIMX is equal at every rpm; Feed-forward is the tuner's choice, never picked for them.
                    selectBoostControlMode(OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL, refused = true)
                    val problems = mutableListOf<String>()
                    chainProblems(expect, problems)
                    selectLink("BOOST")
                    // These logs would need more than 100 % duty, so neither boost map is offered.
                    if (count("opt-link-fix-KFLDRL") != 0 || count("opt-link-fix-KFLDIMX") != 0) {
                        problems += "${pair.label} (Feed-Forward): the Boost link offers a boost map"
                    }
                    if (textOfTag("opt-link-fixnote") != OptimizerCalculator.KFLDIMX_FEED_FORWARD_NOTE) {
                        problems += "${pair.label} (Feed-Forward): KFLDIMX note shows ${textOfTag("opt-link-fixnote")}"
                    }
                    val offered = offeredExports()
                    if ("kfldrl" in offered || "kfldimx" in offered) {
                        problems += "${pair.label} (Feed-Forward): Changes for draft offered $offered"
                    }
                    assertTrue(problems.isEmpty(), problems.joinToString("\n"))
                    assertFeedForwardRefused()

                    openView("Signal chain")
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
                    waitForIdle()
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
        val expect = OptimizerChain.MED17_PVDG1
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
                            key(generation.value) { f.ProvideKoin { OptimizerScreen() } }
                        }
                    }
                    waitForIdle()
                    awaitAnalysis(pair.wotRows)
                    selectBoostControlMode(OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL)
                    openView("Signal chain")
                    val problems = mutableListOf<String>()
                    chainProblems(expect, problems)
                    selectLink("BOOST")
                    val kfldrlFix = textOfTag("opt-link-fix-KFLDRL")
                    if (kfldrlFix == null || !kfldrlFix.startsWith("KFLDRL")) {
                        problems += "${pair.label} (Feed-Forward): Boost fix shows $kfldrlFix"
                    }
                    if (count("opt-link-fix-KFLDIMX") != 0) {
                        problems += "${pair.label} (Feed-Forward): Boost link offered KFLDIMX fix"
                    }
                    if (textOfTag("opt-link-fixnote") != OptimizerCalculator.KFLDIMX_FEED_FORWARD_NOTE) {
                        problems += "${pair.label} (Feed-Forward): KFLDIMX note shows ${textOfTag("opt-link-fixnote")}"
                    }
                    val offered = offeredExports()
                    if ("kfldrl" !in offered || "kfldimx" in offered) {
                        problems += "${pair.label} (Feed-Forward): Changes for draft offered $offered"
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
                    waitForIdle()
                    awaitAnalysis(pair.wotRows)
                    assertTrue(open.fixture.settings.feedForward.value, "the car must still have Feed-forward chosen")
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
        val expect = if (pair.platform == EcuPlatform.MED17) OptimizerChain.MED17_PVDG1 else OptimizerChain.ME7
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
                            key(generation.value) { f.ProvideKoin { OptimizerScreen() } }
                        }
                    }
                    waitForIdle()
                    assertEquals(expect.nodes.size, nodes().size, "nodes before a log is loaded")
                    assertTrue(count("opt-chain-ok-TORQUE") == 0, "no % of rows OK before a log is loaded")
                }

                // ── The chain on the car's logs (imported into R0) ──
                OptimizerW9Interactions.openCarWithLogs(directory)
                runReplayUiTest(testTimeout = 10.minutes) {
                    setContent {
                        activeFixture.value?.let { f ->
                            key(generation.value) { f.ProvideKoin { OptimizerScreen() } }
                        }
                    }
                    waitForIdle()
                    awaitSteadyDutyAnalysis(pair.wotRows)
                    if (pair.isFeedForward) {
                        // Explicitly exercise the Bosch Linearized PID (KFLDIMX) Signal Chain path on a Feed-Forward BIN.
                        selectBoostControlMode(OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID)
                    }
                    val problems = mutableListOf<String>()
                    chainProblems(expect, problems)
                    assertTrue(problems.isEmpty(), problems.joinToString("\n"))

                    // ── Changes for the draft: what is offered, the refusal, the write ──
                    selectLink("BOOST")
                    assertFixAndChanges(pair, problems)
                    assertTrue(problems.isEmpty(), problems.joinToString("\n"))

                    // #170: a KFMIOP row whose scaled words would pass u16 stays as the BIN has it (the Details tab
                    // names it), so the batch is written, not refused ("Refusing to write 'KFMIOP' ... 100.00641").
                    val offered = offeredExports()
                    if (pair.platform == EcuPlatform.ME7) {
                        assertEquals(listOf("kfmiop", "kfmirl", "kfpbrk", "kfldimx"), offered, "maps offered")
                        uncheckExport("kfpbrk")
                        assertEquals(OptimizerW9.written(3), exportSelected(3), "status of the write of KFMIOP, KFMIRL and KFLDIMX")
                    } else {
                        assertTrue("kfldimx" in offered, "maps offered: $offered")
                        assertEquals(OptimizerW9.written(offered.size), exportSelected(offered.size), "status of the write")
                    }
                    val written = open.bytes()
                    if (pair.platform == EcuPlatform.ME7) {
                        OptimizerKfmiopWrites.assertMe7KfmiopWords("KFMIOP words after the write", written)
                        OptimizerKfmiopWrites.assertMe7KfmirlWords("KFMIRL words after the write", stock, written)
                    }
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
                    assertTrue(outside.isEmpty(), "the write changed ${outside.size} bytes outside KFLDIMX, KFMIOP and KFMIRL z")
                    assertTrue(ReplayOracles.changedOffsets(stock, written).isNotEmpty(), "the write changed nothing")

                    // ── The app re-parses the draft's BIN and shows the written words ──
                    open.awaitShownMatchesDisk()
                    waitForIdle()
                    openView("Boost Control")
                    assertKfldimxCells("Current KFLDIMX after the write", "opt-kfldimx-current", pair) { it.raw8 * OptimizerW9.Z_FACTOR }

                    // ── Reopen the written BIN in a fresh session (a new car, its R0 given the same logs) ──
                    val copy = File(snapshots, "written-${File(pair.bin).name}").apply { writeBytes(written) }
                    activeFixture.value = null
                    waitForIdle()
                    open.close()
                    open = DraftSessions.open(xdf, copy, family = pair.platform).also { session = it }
                    applyProfile(pair)
                    activeFixture.value = open.fixture
                    generation.value++
                    waitForIdle()
                    OptimizerW9Interactions.openCarWithLogs(directory)
                    reloadLogs()
                    awaitSteadyDutyAnalysis(pair.wotRows)
                    openView("Boost Control")
                    assertKfldimxCells("Current KFLDIMX, reopened", "opt-kfldimx-current", pair) { it.raw8 * OptimizerW9.Z_FACTOR }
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

    // ── What the Signal chain tab shows ─────────────────────────────────

    /** Opens the Signal chain tab and collects every difference from [expect] into [problems]. */
    private fun ComposeUiTest.chainProblems(expect: OptimizerChain.Expect, problems: MutableList<String>) {
        openView("Signal chain")
        fun check(what: String, expected: Any?, actual: Any?) {
            if (expected != actual) problems += "${expect.label} $what: shows $actual, expected $expected"
        }
        check("headline", expect.headline, textOfTag("opt-chain-headline"))
        check("nodes", expect.nodes, nodes())
        check("Torque % of rows OK", "${expect.torquePercent} % of ${expect.torqueRows} rows OK", cardText("opt-chain-ok-TORQUE"))
        check("Boost % of rows OK", "${expect.boostPercent} % of ${expect.boostRows} rows OK", cardText("opt-chain-ok-BOOST"))

        // Torque is at 80 % or more: no kicker. Boost is below: the only MED17 link to fix is "Fix first".
        check("Torque kicker", null, cardText("opt-chain-kicker-TORQUE"))
        if (expect.nodes.contains("pvdg1_w") || expect.nodes.contains("psrg_w")) {
            check("Boost kicker", "Fix first", cardText("opt-chain-kicker-BOOST"))
            check("PLSOL card", 0, count("opt-chain-link-PLSOL"))
            check("VE card", 0, count("opt-chain-link-VE"))
            check("dashed steps", 2, count("opt-chain-adapted-1") + count("opt-chain-adapted-3"))
        } else {
            // ME7: Boost (7 %) is below 80 %, so it carries a kicker; one link is "Fix first".
            check("Boost has a kicker", true, cardText("opt-chain-kicker-BOOST") != null)
            val firsts = listOf("TORQUE", "PLSOL", "BOOST", "VE").count { cardText("opt-chain-kicker-$it") == "Fix first" }
            check("links marked Fix first", 1, firsts)
            check("first limit", expect.firstLimit, textOfTag("opt-chain-limit-0"))
        }

        selectLink("TORQUE")
        check("Torque finding", expect.torqueFinding, textOfTag("opt-link-finding"))
        plotProblems(expect, expect.torquePlots, problems)
        selectLink("BOOST")
        check("Boost finding", expect.boostFinding, textOfTag("opt-link-finding"))
        plotProblems(expect, expect.boostPlots, problems)
        if (expect.nodes.contains("pvdg1_w") || expect.nodes.contains("psrg_w")) {
            check("MED17 note", true, textOfTag("opt-chain-note")?.startsWith("Dashed steps are adapted by MED17 itself") == true)
        } else {
            check("PLSOL card", expect.plsolCard, cardText("opt-chain-ok-PLSOL"))
            selectLink("PLSOL")
            check("PLSOL finding", expect.plsolFinding, textOfTag("opt-link-finding"))
            check("VE card", expect.veCard, cardText("opt-chain-ok-VE"))
            selectLink("VE")
            check("VE finding", expect.veFinding, textOfTag("opt-link-finding"))
            plotProblems(expect, expect.vePlots, problems)
        }
    }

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

    /** The Boost link plate offers KFLDIMX as its fix, not KFLDRL; the Changes plate lists KFLDIMX with its cell count. */
    private fun ComposeUiTest.assertFixAndChanges(pair: OptimizerW9.Pair, problems: MutableList<String>) {
        val fix = textOfTag("opt-link-fix-KFLDIMX")
        if (fix == null || !fix.startsWith("KFLDIMX") || !fix.endsWith("% duty")) problems += "${pair.label}: Boost fix shows $fix"
        if (count("opt-link-fix-KFLDRL") != 0) problems += "${pair.label}: the Boost link offers a KFLDRL fix"
        if (textOfTag("opt-link-fixnote") != OptimizerW9.NO_KFLDRL_SUGGESTION) {
            problems += "${pair.label}: the KFLDRL refusal shows ${textOfTag("opt-link-fixnote")}"
        }
        if (count("opt-export-kfldimx") != 1) problems += "${pair.label}: Changes for draft does not offer KFLDIMX"
    }

    /** The text of a part of a link card: the card is one clickable node, so its parts live in the unmerged tree. */
    private fun ComposeUiTest.cardText(tag: String): String? =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
            ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

    private fun ComposeUiTest.nodes(): List<String> =
        (0..9).mapNotNull { textOfTag("opt-chain-node-$it") }

    private fun ComposeUiTest.count(tag: String): Int =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().size

    private fun ComposeUiTest.assertExists(tag: String) {
        assertTrue(count(tag) >= 1, "no node tagged $tag")
    }
}
