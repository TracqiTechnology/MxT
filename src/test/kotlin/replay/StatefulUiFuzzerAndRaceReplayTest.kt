package replay

import replay.ComposeInteractions.setMe7MapRange
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.AnnotatedString
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.project.draft.DraftCar
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.keepOnly
import replay.TunerSession404e.allTexts
import replay.TunerSession404e.sha256
import support.GatedDispatchers
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.WorkGate
import ui.components.FileChooser
import ui.components.LocalFileChooser
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.File
import java.io.FileInputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * Round 3B: Seeded non-linear stateful UI fuzzer + async mid-parse interruption race torture.
 *
 * Catches bugs that linear "textbook workflow" tests miss:
 *  1. Out-of-order tab switching, draft branching from older revisions, partial edits, bad TSV pastes,
 *     and read-only vs draft transitions on ME7 and MED17 — checking hard invariants after EVERY step.
 *  2. Async interruption races: clicking Finish Draft / switching to a 0-log revision IMMEDIATELY
 *     after triggering a multi-log IO parse on Fuel Trim, LDRPID, Closed Loop, PLSOL, and Optimizer,
 *     verifying stale background `Dispatchers.IO` results NEVER overwrite the new 0-log revision's UI.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class StatefulUiFuzzerAndRaceReplayTest : ProjectReplayTest() {

    private companion object {
        val FUZZ_WINDOW = Size(1600f, 1200f)
        val PROJECT_ROOT = File(System.getProperty("user.dir"))
        val FORBIDDEN_UI_TOKENS = listOf(
            "NaN",
            "Infinity",
            "empty String",
            "For input string"
        )
    }

    private fun appWithClipboard(
        chooser: FileChooser,
        clipboard: InMemoryClipboard,
        window: Size = FUZZ_WINDOW,
        test: SkikoComposeUiTest.() -> Unit
    ) {
        val active = projectFixture ?: ReplayHarness.currentFixture()
        val navState = NavigationState()
        runReplayUiTest(size = window, testTimeout = 10.minutes) {
            setContent {
                active.ProvideKoin {
                    CompositionLocalProvider(
                        LocalFileChooser provides chooser,
                        LocalClipboardManager provides clipboard
                    ) { MxTApp(navState) }
                }
            }
            waitForIdle()
            test()
        }
    }

    private fun prepareMe7CarFiles(prefix: String): Pair<File, File> {
        val dir = tempDir(prefix)
        val bin = File(dir, "8D0907551M-0002.bin")
        val xdf = File(dir, "8D0907551M-20190711.xdf")
        File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin").copyTo(bin)
        File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf").copyTo(xdf)
        return bin to xdf
    }

    private fun prepareMed17CarFiles(prefix: String): Pair<File, File> {
        val dir = tempDir(prefix)
        val bin = File(dir, "MED17_1_62_STOCK.bin")
        val xdf = File(dir, "404E_normal.xdf")
        PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin").copyTo(bin)
        PrivateTestData.file("example/med17/404E/404E_normal.xdf").copyTo(xdf)
        return bin to xdf
    }

    private fun openDraftOf(carId: String) =
        projectFixture!!.drafts.draftOf(DraftCar(carId, projectFixture!!.store.carDir(carId)))

    private fun SkikoComposeUiTest.createDraftAndWait() {
        waitForTag("draft-create")
        click("draft-create")
        waitForTag("draft-finish")
    }

    private fun SkikoComposeUiTest.finishDraftAndWait(note: String) {
        waitForTag("draft-finish")
        click("draft-finish")
        waitForTag("draft-finish-name")
        typeInto("draft-finish-name", note)
        click("draft-finish-confirm")
        waitUntil(timeoutMillis = WAIT_MS) { !exists("draft-banner") }
        waitForIdle()
    }

    /** Clicks Reload and does [meanwhile] while the load it started is unfinished; returns once that load has ended. */
    private fun SkikoComposeUiTest.reloadHeldUntil(gate: WorkGate, meanwhile: () -> Unit) {
        gate.holdOnly { click("tool-logs-reload") }
        meanwhile()
        gate.release()
        gate.awaitQuiescent()
        waitForIdle()
    }

    /** Universal invariants checked after EVERY fuzzer action. */
    private fun SkikoComposeUiTest.checkInvariants(
        stepLabel: String,
        frozenHashes: Map<File, String>,
        xdfFile: File
    ) {
        waitForIdle()
        // 1. No NaN / Infinity / raw JVM NumberFormatException strings anywhere on screen
        val texts = allTexts()
        for (token in FORBIDDEN_UI_TOKENS) {
            val bad = texts.firstOrNull { it.contains(token) }
            assertTrue(
                bad == null,
                "[$stepLabel] Forbidden token '$token' rendered in UI: '$bad'"
            )
        }
        // 2. Project persistence must never throw (e.g. JsonEncodingException on non-finite settings)
        projectFixture!!.openCar?.let { open ->
            projectFixture!!.store.updateCar(open.id) { it }
        }

        // 3. Every frozen revision BIN on disk must stay byte-identical
        for ((file, expectedSha) in frozenHashes) {
            assertEquals(
                expectedSha,
                sha256(file.readBytes()),
                "[$stepLabel] Frozen revision ${file.name} mutated on disk!"
            )
        }

        // 4. Active BIN must parse cleanly via BinParser
        val currentBin = projectFixture!!.controller.openBinFlow.value
        if (currentBin.isFile) {
            val (_, defs) = FileInputStream(xdfFile).use { XdfParser.parseToList(it) }
            val parsed = FileInputStream(currentBin).use { BinParser.parseToList(it, defs) }
            assertEquals(defs.size, parsed.size, "[$stepLabel] Active BIN failed clean re-parse")
        }
    }

    // ── 1. Seeded ME7 Stateful UI Fuzzer (35 chaotic non-linear steps) ──

    @Test
    fun `ME7 seeded stateful UI fuzzer preserves invariants across 35 chaotic tab, edit, paste, log, and revision transitions`() {
        val (bin, xdf) = prepareMe7CarFiles("mxt-r3-fuzz-me7-car")
        val clLog = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20200825_141742.csv")
        val ldrLog = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20180722_131032.csv")
        val storeRoot = tempDir("mxt-r3-fuzz-me7-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()
        val clipboard = InMemoryClipboard()
        val rng = Random(0x5510_0001L)

        val calSteps: List<Pair<CalibrationStepId, String?>> = listOf(
            CalibrationStepId.INJECTORS to null,
            CalibrationStepId.MAF to null,
            CalibrationStepId.MAF to null,
            CalibrationStepId.BOOST_REQUEST to null,
            CalibrationStepId.TORQUE_TIMING to "KFMIOP",
            CalibrationStepId.TORQUE_TIMING to "KFMIRL",
            CalibrationStepId.TORQUE_TIMING to "KFZWOP",
            CalibrationStepId.TORQUE_TIMING to "KFZW",
            CalibrationStepId.THROTTLE_HANDOFF to null,
            CalibrationStepId.ALPHA_N to null,
            CalibrationStepId.BOOST_CONTROL to null,
        )

        appWithClipboard(chooser, clipboard) {
            addCustomer("FuzzCustomer")
            val car = createCar(chooser, bin, "Fuzz ME7 S4")
            val r0Bin = projectFixture!!.store.revisionBin(car.id, 0)
            val frozenHashes = linkedMapOf(r0Bin to sha256(r0Bin.readBytes()))

            openStep(CalibrationStepId.INJECTORS)
            waitUntil(timeoutMillis = WAIT_MS) {
                projectFixture!!.tables.isNotEmpty() && projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null
            }

            var logsImportedOnR0 = false
            var draftCount = 0

            for (step in 1..35) {
                val action = rng.nextInt(10)
                val stepDesc: String
                when (action) {
                    in 0..3 -> {
                        // Random Calibration step visit + occasional poke
                        val (calStep, view) = calSteps[rng.nextInt(calSteps.size)]
                        openStep(calStep, view)
                        stepDesc = "step=$step openStep($calStep, $view)"
                        when {
                            view == "KFMIOP" -> if (exists("kfmiop-target-boost-pressure")) {
                                val probe = listOf("2200", "NaN", "-50", "2550", "")[rng.nextInt(5)]
                                typeInto("kfmiop-target-boost-pressure", probe)
                            }
                            view == "KFZW" -> if (exists("kfzw-calculated-cell-0-0")) {
                                onNodeWithTag("kfzw-calculated-cell-0-0").performClick()
                                waitForIdle()
                                clipboard.setText(AnnotatedString(if (rng.nextBoolean()) "15.0\t16.5" else "NaN\tbad"))
                                onNodeWithTag("kfzw-calculated-root").performKeyInput {
                                    withKeyDown(Key.MetaLeft) { pressKey(Key.V) }
                                }
                                mainClock.advanceTimeBy(150)
                                waitForIdle()
                            }
                            calStep == CalibrationStepId.MAF -> if (!logsImportedOnR0 && exists("tool-logs-import") && openDraftOf(car.id) == null) {
                                importOnTool(chooser, listOf(clLog, ldrLog), revision = 0)
                                logsImportedOnR0 = true
                            }
                        }
                    }
                    4 -> {
                        openStep(CalibrationStepId.SIGNAL_CHAIN)
                        stepDesc = "step=$step openStep(SIGNAL_CHAIN)"
                    }
                    5 -> {
                        openSection("Setup")
                        stepDesc = "step=$step openSection(Setup)"
                    }
                    6 -> {
                        openSection("Tools")
                        stepDesc = "step=$step openSection(Tools)"
                    }
                    7 -> {
                        // Draft lifecycle toggle: create or finish
                        if (exists("draft-create")) {
                            createDraftAndWait()
                            draftCount++
                            stepDesc = "step=$step createDraft(#$draftCount)"
                        } else if (exists("draft-finish")) {
                            val openDraftNum = openDraftOf(car.id)?.number
                            finishDraftAndWait("Fuzz R$openDraftNum")
                            if (openDraftNum != null) {
                                val finBin = projectFixture!!.store.revisionBin(car.id, openDraftNum)
                                if (finBin.isFile) frozenHashes[finBin] = sha256(finBin.readBytes())
                            }
                            stepDesc = "step=$step finishDraft(R$openDraftNum)"
                        } else {
                            stepDesc = "step=$step draftNoOp"
                        }
                    }
                    8 -> {
                        // Revisions jump: reopen R0 (read-only) if no draft open
                        openSection("Revisions")
                        if (exists("revision-open-0")) {
                            click("revision-open-0")
                            stepDesc = "step=$step reopenRevision(R0)"
                        } else {
                            stepDesc = "step=$step openSection(Revisions)"
                        }
                    }
                    else -> {
                        // Attempt write on KFMIOP when draft open with valid pressure, else verify read-only disabled
                        openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                        if (openDraftOf(car.id) != null && exists("kfmiop-target-boost-pressure")) {
                            setMe7MapRange("2550")
                            typeInto("kfmiop-target-boost-pressure", "2200")
                            val writeMatcher = hasText("Write KFMIOP", substring = true) and hasClickAction() and isEnabled()
                            if (onAllNodes(writeMatcher).fetchSemanticsNodes().isNotEmpty()) {
                                val before = projectFixture!!.binWriter.commitCount.value
                                val btn = onAllNodes(writeMatcher)[0]
                                runCatching { btn.performScrollTo() }
                                btn.performClick()
                                waitForIdle()
                                if (exists("write-confirm-yes")) {
                                    click("write-confirm-yes")
                                    waitUntil(timeoutMillis = WAIT_MS) {
                                        val commits = projectFixture!!.binWriter.commitCount.value
                                        commits > before && projectFixture!!.calibration.state.value.readCommit >= commits
                                    }
                                }
                            }
                            stepDesc = "step=$step writeKfmiopOnDraft"
                        } else {
                            val writeNodes = onAllNodes(hasText("Write KFMIOP", substring = true) and hasClickAction())
                            if (writeNodes.fetchSemanticsNodes().isNotEmpty()) {
                                writeNodes[0].assertIsNotEnabled()
                            }
                            stepDesc = "step=$step assertKfmiopReadOnlyDisabled"
                        }
                    }
                }
                checkInvariants(stepDesc, frozenHashes, xdf)
            }
        }
    }

    // ── 2. Seeded MED17 Stateful UI Fuzzer (25 chaotic non-linear steps) ──

    @Test
    @RequiresPrivateTestData
    fun `MED17 seeded stateful UI fuzzer preserves invariants across 25 chaotic tab, log, edit, and revision transitions`() {
        val (bin, xdf) = prepareMed17CarFiles("mxt-r3-fuzz-med17-car")
        val ds1Log = PrivateTestData.file("example/med17/logs/2023-05-19_21.08.33_log.csv")
        val storeRoot = tempDir("mxt-r3-fuzz-med17-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()
        val clipboard = InMemoryClipboard()
        val rng = Random(0x404E_0002L)

        val calSteps: List<Pair<CalibrationStepId, String?>> = listOf(
            CalibrationStepId.INJECTORS to null,
            CalibrationStepId.PFI_SHARE to null,
            CalibrationStepId.FUEL_TRIM to null,
            CalibrationStepId.BOOST_REQUEST to null,
            CalibrationStepId.TORQUE_TIMING to "KFLMIOP",
            CalibrationStepId.TORQUE_TIMING to "KFLMIRL",
            CalibrationStepId.TORQUE_TIMING to "KFZWOP",
            CalibrationStepId.TORQUE_TIMING to "KFZW",
            CalibrationStepId.BOOST_CONTROL to null,
        )

        appWithClipboard(chooser, clipboard) {
            addCustomer("FuzzCustomer")
            val car = createCar(chooser, bin, "Fuzz MED17 RS3", chooseProfileOption = 0)
            val r0Bin = projectFixture!!.store.revisionBin(car.id, 0)
            val frozenHashes = linkedMapOf(r0Bin to sha256(r0Bin.readBytes()))

            openStep(CalibrationStepId.INJECTORS)
            waitUntil(timeoutMillis = WAIT_MS) {
                projectFixture!!.tables.isNotEmpty() && projectFixture!!.findMap(CalibrationMapSlot.RKW) != null
            }

            var logsImportedOnR0 = false

            for (step in 1..25) {
                val action = rng.nextInt(8)
                val stepDesc: String
                when (action) {
                    in 0..3 -> {
                        val (calStep, view) = calSteps[rng.nextInt(calSteps.size)]
                        openStep(calStep, view)
                        stepDesc = "step=$step openStep($calStep, $view)"
                        when {
                            calStep == CalibrationStepId.FUEL_TRIM -> if (!logsImportedOnR0 && exists("tool-logs-import") && openDraftOf(car.id) == null) {
                                val currentCar = projectFixture!!.openCar!!
                                val targetRev = currentCar.activeRevision ?: currentCar.latestRevision!!.number
                                importOnTool(chooser, listOf(ds1Log), revision = targetRev)
                                logsImportedOnR0 = true
                            }
                            view == "KFLMIOP" -> if (exists("kfmiop-target-boost-pressure")) {
                                val probe = listOf("3100", "NaN", "-1", "3400", "Infinity")[rng.nextInt(5)]
                                typeInto("kfmiop-target-boost-pressure", probe)
                            }
                            calStep == CalibrationStepId.PFI_SHARE -> {
                                if (exists("pfi-on-time-open")) {
                                    click("pfi-on-time-open")
                                    if (exists("pfi-calculate")) click("pfi-calculate")
                                    click("pfi-on-time-dialog-done")
                                }
                            }
                        }
                    }
                    4 -> {
                        openStep(CalibrationStepId.SIGNAL_CHAIN)
                        stepDesc = "step=$step openStep(SIGNAL_CHAIN)"
                    }
                    5 -> {
                        openSection("Revisions")
                        if (exists("revision-open-0")) {
                            click("revision-open-0")
                            stepDesc = "step=$step reopenRevision(R0)"
                        } else {
                            stepDesc = "step=$step openSection(Revisions)"
                        }
                    }
                    6 -> {
                        if (exists("draft-create")) {
                            createDraftAndWait()
                            stepDesc = "step=$step createDraft"
                        } else if (exists("draft-finish")) {
                            val openDraftNum = openDraftOf(car.id)?.number
                            finishDraftAndWait("Fuzz MED17 R$openDraftNum")
                            if (openDraftNum != null) {
                                val finBin = projectFixture!!.store.revisionBin(car.id, openDraftNum)
                                if (finBin.isFile) frozenHashes[finBin] = sha256(finBin.readBytes())
                            }
                            stepDesc = "step=$step finishDraft(R$openDraftNum)"
                        } else {
                            stepDesc = "step=$step draftNoOp"
                        }
                    }
                    else -> {
                        openSection("Setup")
                        stepDesc = "step=$step openSection(Setup)"
                    }
                }
                checkInvariants(stepDesc, frozenHashes, xdf)
            }
        }
    }

    // ── 3. Async Interruption Race Torture: Finish Draft MID-PARSE (Fuel Trim, LDRPID, Closed Loop) ──

    @Test
    @RequiresPrivateTestData
    fun `finishing a draft mid-parse on Fuel Trim and LDRPID never lets stale background IO callbacks overwrite 0-log revision`() {
        val (bin, _) = prepareMed17CarFiles("mxt-r3-race-med17-car")
        val ds1Log1 = PrivateTestData.file("example/med17/logs/2023-05-19_21.08.33_log.csv")
        val ds1Log2 = PrivateTestData.file("example/med17/logs/2023-05-19_21.31.12_log.csv")
        val ds1Log3 = PrivateTestData.file("example/med17/logs/2024-10-25_17.50.39_log.csv")
        // Distinct copies (with unique trailing newline) so RevisionLogStore treats R0/R1/R2 imports as separate runs
        val raceLogDir = tempDir("mxt-r3-race-logs")
        val ds1Log2Rev1 = File(raceLogDir, "r1_2023-05-19_21.31.12_log.csv").apply {
            writeBytes(ds1Log2.readBytes() + "\n".toByteArray())
        }
        val ds1Log3Rev1 = File(raceLogDir, "r1_2024-10-25_17.50.39_log.csv").apply {
            writeBytes(ds1Log3.readBytes() + "\n".toByteArray())
        }
        val ds1Log2Rev2 = File(raceLogDir, "r2_2023-05-19_21.31.12_log.csv").apply {
            writeBytes(ds1Log2.readBytes() + "\n\n".toByteArray())
        }
        val ds1Log3Rev2 = File(raceLogDir, "r2_2024-10-25_17.50.39_log.csv").apply {
            writeBytes(ds1Log3.readBytes() + "\n\n".toByteArray())
        }
        val storeRoot = tempDir("mxt-r3-race-med17-store")
        val gate = WorkGate()
        fixtureDispatchers = GatedDispatchers(gate)
        firstStart(storeRoot)
        val chooser = FakeFileChooser()
        val clipboard = InMemoryClipboard()

        appWithClipboard(chooser, clipboard) {
            addCustomer("RaceCustomer")
            val car = createCar(chooser, bin, "Async Race RS3", chooseProfileOption = 0)
            val r0Bin = projectFixture!!.store.revisionBin(car.id, 0)
            val stockSha = sha256(r0Bin.readBytes())

            // Create draft R1 from R0, open Fuel Trim, import DS1 logs on R0
            createDraftAndWait()
            openStep(CalibrationStepId.INJECTORS)
            waitUntil(timeoutMillis = WAIT_MS) {
                projectFixture!!.tables.isNotEmpty() &&
                    projectFixture!!.findMap(CalibrationMapSlot.RKW) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFLDRL) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFLDIMX) != null
            }

            // ── Race A: Fuel Trim — trigger Reload (starts background IO parse) and IMMEDIATELY Finish R1 ──
            openStep(CalibrationStepId.FUEL_TRIM)
            importOnTool(chooser, listOf(ds1Log1, ds1Log2, ds1Log3), revision = 0)
            // Wait for initial load so Reload link is present
            waitUntil(timeoutMillis = WAIT_MS) { exists("tool-logs-reload") }
            // Finish R1 while the parse that Reload started is unfinished; then let it end and try to overwrite state!
            // R1 has R0's fueling maps, so without a log of its own it reads R0's three. Supersede that set with one
            // log while its parse is held: the late parse must not replace that log's analysis.
            reloadHeldUntil(gate) {
                finishDraftAndWait("R1 MidParse FT")
                keepOnly(ds1Log1.name)
                waitUntil(timeoutMillis = WAIT_MS) {
                    exists("fuel-trim-status") && text("fuel-trim-status").startsWith("✓ Loaded 1 file(s)")
                }
                assertEquals("1 log from Rev. 0", text("tool-logs-label"))
            }
            assertTrue(
                text("fuel-trim-status").startsWith("✓ Loaded 1 file(s)"),
                "RACE BUG: stale Fuel Trim IO callback replaced the one log's analysis with '${text("fuel-trim-status")}'"
            )

            // ── Race B: LDRPID — import DS1 logs on R1 while editing R2, fire Reload and IMMEDIATELY Finish R2 ──
            createDraftAndWait()
            openStep(CalibrationStepId.BOOST_CONTROL)
            importOnTool(chooser, listOf(ds1Log2Rev1, ds1Log3Rev1), revision = 1)
            waitUntil(timeoutMillis = WAIT_MS) { exists("tool-logs-reload") }
            // Boost Control pools every revision that agrees, so R2, without a log of its own, reads the earlier ones.
            // Supersede that set with one log while its parse is held: the late parse must not replace that log's rows.
            var oneLog = ""
            reloadHeldUntil(gate) {
                finishDraftAndWait("R2 MidParse LDRPID")
                keepOnly(ds1Log2Rev1.name)
                waitUntil(timeoutMillis = WAIT_MS) { text("tool-logs-label").startsWith("1 log from Rev. 1 · ") }
                oneLog = text("tool-logs-label")
            }
            assertEquals(
                oneLog, text("tool-logs-label"),
                "RACE BUG: stale LDRPID IO callback replaced the one log's rows with the superseded set's"
            )

            // ── Race C: Signal Chain — rapid Reload + Finish R3 mid-analysis ──
            createDraftAndWait()
            openStep(CalibrationStepId.SIGNAL_CHAIN)
            importOnTool(chooser, listOf(ds1Log2Rev2, ds1Log3Rev2), revision = 2)
            waitUntil(timeoutMillis = WAIT_MS) { exists("tool-logs-reload") && exists("sc-headline") }
            reloadHeldUntil(gate) { finishDraftAndWait("R3 MidParse Chain") }
            assertFalse(
                exists("sc-headline"),
                "RACE BUG: stale Signal Chain IO callback painted old results onto 0-log R3!"
            )

            assertEquals(stockSha, sha256(r0Bin.readBytes()), "R0.bin must remain untouched after async races")
        }
    }

    @Test
    fun `finishing a draft mid-parse on ME7 Closed Loop never lets stale ClosedLoopLogParser emit overwrite 0-log revision`() {
        val (bin, _) = prepareMe7CarFiles("mxt-r3-race-me7-car")
        val clLog = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20200825_141742.csv")
        val storeRoot = tempDir("mxt-r3-race-me7-store")
        val gate = WorkGate()
        fixtureDispatchers = GatedDispatchers(gate)
        firstStart(storeRoot)
        val chooser = FakeFileChooser()
        val clipboard = InMemoryClipboard()

        appWithClipboard(chooser, clipboard) {
            addCustomer("RaceCustomer")
            createCar(chooser, bin, "Async Race ME7")
            createDraftAndWait()
            openStep(CalibrationStepId.INJECTORS)
            waitUntil(timeoutMillis = WAIT_MS) {
                projectFixture!!.tables.isNotEmpty() && projectFixture!!.findMap(CalibrationMapSlot.MLHFM) != null
            }

            openStep(CalibrationStepId.MAF)
            importOnTool(chooser, listOf(clLog), revision = 0)
            waitUntil(timeoutMillis = WAIT_MS) { exists("tool-logs-reload") }
            // Nothing is flashed in this scenario: the first log marked a revision, so take the mark off.
            projectFixture!!.store.setOnTheCar(projectFixture!!.openCar!!.id, null)
            // Finish R1 while the ClosedLoopLogParser.loadFiles that Reload started is unfinished!
            reloadHeldUntil(gate) { finishDraftAndWait("R1 MidParse CL") }
            onNodeWithTag("maf-fit-mlhfm").assertIsNotEnabled()
        }
    }
}
