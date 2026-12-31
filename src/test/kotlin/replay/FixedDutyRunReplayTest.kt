package replay

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import data.logs.ImportResult
import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.DraftCar
import data.project.draft.WriteTarget
import di.rememberLdrpidViewModel
import di.MxTKoin
import domain.math.map.Map3d
import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import domain.port.BinWriteOutcome
import domain.port.CarLogLibraryRepository.ToolLogChoice
import domain.session.CarCardState
import domain.session.CarFlow
import domain.session.CarFlowService
import domain.session.FlowStop
import domain.session.StepStatus
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.BOOST_CONTROL
import support.TestCarFixture
import support.runReplayUiTest
import ui.components.LocalFileChooser
import ui.screens.ldrpid.BoostMap
import ui.screens.ldrpid.FixedDutyBandMode
import ui.screens.ldrpid.FixedDutyMap
import ui.screens.ldrpid.LdrpidScreen
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.logs.LogTool
import ui.theme.MxTTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class FixedDutyRunReplayTest : ReplayTestBase() {
    @Test
    fun `ME7 baseline and ten percent run write only the documented bytes`() {
        val tune = loadMe7()
        val stock = tune.binFile.readBytes()
        // Against a 100 hPa request at three rpm breakpoints, log 550 hPa at the valve's 1.2% minimum and 600 hPa at 10%.
        val baseline = log(tune, "baseline.csv", 1.2, 1550)
        val ten = log(tune, "ten.csv", 10.0, 1600)
        val chooser = FakeFileChooser().also {
            it.queueOpenMultiple(listOf(baseline))
            it.queueOpenMultiple(listOf(ten))
        }
        val car = requireNotNull(draftCar)
        val dark = mutableStateOf(false)
        lateinit var viewModel: LdrpidViewModel
        runReplayUiTest(size = Size(1100f, 800f), paint = true) {
            setFixtureContent {
                MxTTheme(dark.value) {
                    CompositionLocalProvider(LocalFileChooser provides chooser) {
                        val vm = rememberLdrpidViewModel()
                        SideEffect { viewModel = vm }
                        Surface(Modifier.fillMaxSize()) { LdrpidScreen(viewModel = vm) }
                    }
                }
            }

            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                onAllNodes(hasTestTag("ldrpid-fixed-duty-run-tick")).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(FixedDutyBandMode.Finish, viewModel.uiState.value.bandMode)
            onNodeWithTag("ldrpid-fixed-duty-run-tick").performClick()
            awaitAction("Write 0 % run to Rev. 1")
            onNodeWithTag("ldrpid-empty").assertTextEquals("No logs yet")
            capture("next-run-light")
            runOnIdle { viewModel.requestRunWrite(tune.fixture.binWriter.resolveWriteTarget(), duty = 10) }
            assertEquals(BinWriteOutcome.Error("With no logs, only a 0 % run is offered."), viewModel.uiState.value.writeOutcome)
            awaitText("Write failed: With no logs, only a 0 % run is offered.")
            assertContentEquals(stock, tune.binFile.readBytes())
            writeRun(0, 1)
            capture("run-written-light")
            assertDoseAndCut(stock, tune.binFile.readBytes(), dutyWord = 0, cutMinimum = 0)
            finishAndImport(1, "Wastegate baseline")
            assertEquals(listOf("Import logs into Rev. 1"), chooser.openTitles)
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                tune.fixture.logLibrary.list(car.car.id, 1).isNotEmpty()
            }

            val fixture = tune.fixture
            val parent = fixture.store.revisionBin(car.car.id, 1)
            assertNull(fixture.drafts.draftOf(car.car))
            val inherited = parent.readBytes()
            val measured = FlowStop(BOOST_CONTROL, "Linearization")
            val beforeScan = fixture.binWriter.commitCount.value
            assertEquals(StepStatus.READY, scanCar(fixture).stops[measured])
            assertEquals(beforeScan, fixture.binWriter.commitCount.value)
            assertContentEquals(inherited, parent.readBytes())
            // The baseline's 550 hPa at the one measured duty predicts 550 hPa at the next duty.
            // 550 over ambient - 100 over ambient + 150 margin = 600 hPa = 0x3c.
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                !viewModel.uiState.value.showProgress && !viewModel.uiState.value.fixedDutyLoading &&
                    viewModel.uiState.value.sweep.reach == 0
            }
            assertEquals(FixedDutyBandMode.Finish, viewModel.uiState.value.bandMode)
            onNodeWithTag("ldrpid-fixed-duty-run-tick").performClick()
            try {
                awaitAction("Write 10 % run to Rev. 2")
            } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
                val state = viewModel.uiState.value
                capture("baseline-load-error-light")
                throw AssertionError(
                    "Expected the imported baseline to unlock 10%. Band=${state.bandMode}, " +
                        "reach=${state.sweep.reach}, log status=${state.logDirName}, " +
                        "revision=${state.fixedDuty?.revision}, write status=${state.writeOutcome}", e
                )
            }
            runOnIdle { viewModel.requestRunWrite(tune.fixture.binWriter.resolveWriteTarget(), duty = 15) }
            val gapReason = "A run may be at most 10 % above the 0 % already logged."
            assertEquals(BinWriteOutcome.Error(gapReason), viewModel.uiState.value.writeOutcome)
            awaitText("Write failed: $gapReason")
            assertContentEquals(inherited, parent.readBytes())
            capture("no-draft-10-percent-light")
            dark.value = true
            onNodeWithTag("ldrpid-run-less").requestFocus().assertIsFocused()
                .performKeyInput { pressKey(Key.Enter) }
            awaitAction("Write 5 % run to Rev. 2")
            onNodeWithTag("ldrpid-run-more").requestFocus().assertIsFocused()
                .performKeyInput { pressKey(Key.Enter) }
            awaitAction("Write 10 % run to Rev. 2")
            capture("no-draft-10-percent-dark")
            val commitsBefore = fixture.binWriter.commitCount.value
            writeRun(10, 2)
            assertEquals(commitsBefore + 1, fixture.binWriter.commitCount.value)
            capture("run-written-dark")
            val nextDraft = assertNotNull(fixture.drafts.draftOf(car.car))
            assertEquals(2, nextDraft.number)
            assertEquals(1, nextDraft.parent)
            assertContentEquals(inherited, parent.readBytes())
            assertDoseAndCut(inherited, nextDraft.binFile.readBytes(), dutyWord = 2000, cutMinimum = 60)
            val held = scanCar(fixture)
            assertEquals(StepStatus.DONE, held.stops[measured])
            assertEquals(CarCardState.FixedDutyRun(2, 10), held.card)
            onNodeWithText("10 % run").assertIsDisplayed()
            finishAndImport(2, "Ten percent run")
            val runParent = fixture.store.revisionBin(car.car.id, 2)
            val runBytes = runParent.readBytes()
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { viewModel.uiState.value.sweep.reach == 10 }
            onNodeWithTag("ldrpid-holds-run").assertTextEquals("Rev. 2 holds a 10 % run.")
            assertContentEquals(runBytes, runParent.readBytes())

            onNodeWithTag("ldrpid-fixed-duty-run-tick").performClick()
            writeRun(20, 3)
            val discarded = assertNotNull(fixture.drafts.draftOf(car.car))
            // 600 + (600 − 550) predicts 650 hPa at 20 %. With 100 hPa requested and a
            // 150 hPa margin the cut floor is 700 hPa (0x46).
            assertDoseAndCut(stock, discarded.binFile.readBytes(), dutyWord = 4000, cutMinimum = 70)
            assertNotNull(fixture.drafts.discard(car.car))
            assertNull(fixture.drafts.draftOf(car.car))
            assertContentEquals(runBytes, runParent.readBytes())
            awaitAction("Write 3 maps to Rev. 3")
            onNodeWithTag("ldrpid-kfdluls-calculated-root").performScrollTo().assertIsDisplayed()
            capture("kfdluls-dark")
            onNodeWithText("Write 3 maps to Rev. 3").performClick()
            val changedBatch = runOnIdle {
                viewModel.tick(BoostMap.KFLDIMX, false)
                viewModel.confirmSweepWrite()
            }
            assertEquals(BinWriteOutcome.Error("The page changed while the question was open. Nothing was written."), changedBatch)
            assertNull(fixture.drafts.draftOf(car.car))
            assertContentEquals(runBytes, runParent.readBytes())
            runOnIdle { viewModel.tick(BoostMap.KFLDIMX, true) }
            onNodeWithText("Write 3 maps to Rev. 3").performClick()
            onNode(hasText("Yes") or hasText("Write anyway")).performClick()
            val finish = awaitDraft(fixture, car.car)
            assertEquals(3, finish.number)
            assertEquals(2, finish.parent)
            assertContentEquals(runBytes, runParent.readBytes())
            assertFinishedBytes(stock, runBytes, finish.binFile.readBytes(), wroteIntegralLimit = true)
        }
        assertContentEquals(stock, car.r0.readBytes())
    }

    @Test
    fun `MED9 baseline writes only the flat KFLDRL without optional scalars or a cut`() {
        val tune = loadTune(
            EcuPlatform.MED9,
            File(PROJECT_ROOT, "binaries/med9/1K0907115S.xdf"),
            File(PROJECT_ROOT, "binaries/med9/1K0907115S_STOCK.bin"),
            "/profiles/MED9_Golf_GTI_2_0_TFSI.mxtprofile.json",
            xdfReady = { definitions -> definitions.any { it.tableName == "Boost Linearization (KFLDRL)" } },
            mapsReady = { tables -> tables.any { it.first.tableName == "Boost Linearization (KFLDRL)" } }
        )
        val before = tune.binFile.readBytes()
        lateinit var vm: LdrpidViewModel
        runReplayUiTest(size = Size(1100f, 800f)) {
            setFixtureContent {
                val scoped = rememberLdrpidViewModel()
                SideEffect { vm = scoped }
                MxTTheme(false) { Surface(Modifier.fillMaxSize()) { LdrpidScreen(viewModel = scoped) } }
            }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                onAllNodes(hasTestTag("ldrpid-fixed-duty-run-tick")).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithTag("ldrpid-fixed-duty-run-tick").performClick()
            awaitAction("Write 0 % run to Rev. 1")
            onNodeWithText("Write 0 % run to Rev. 1").performClick()
            assertTrue(vm.uiState.value.pendingSweepWrite != null, "Baseline write refused: ${vm.uiState.value.writeOutcome}")
            onNodeWithText("Yes").performClick()
            assertIs<BinWriteOutcome.Success>(vm.uiState.value.writeOutcome)
            awaitText("In Rev. 1")
        }
        val actual = tune.binFile.readBytes()
        // 1K0907115S XDF: KFLDRL stores 10 x 16 sixteen-bit counts at 0x1CF644.
        // With 0.005 % per count, 0 % is zero in both bytes.
        val duty = 0x1CF644 until 0x1CF784
        assertContentEquals(ByteArray(320), actual.copyOfRange(duty.first, duty.last + 1))
        assertTrue(ReplayOracles.changedOffsets(before, actual).all { it in duty })
    }

    @Test
    fun `Feed-forward finishing restores public ME7 protection and unlogged rows`() {
        val tune = loadMe7()
        val fixture = tune.fixture
        val car = assertNotNull(draftCar).car
        val stock = tune.binFile.readBytes()
        // Seed a finished 10 % run with the literal count 2000 and 600 hPa minimum.
        val held = stock.copyOf()
        for (offset in 0x1D7AE until 0x1D8EE step 2) {
            held[offset] = 0xD0.toByte()
            held[offset + 1] = 0x07
        }
        for (offset in 0x19905 until 0x19945) held[offset] = maxOf(0x3C, held[offset].toInt() and 0xFF).toByte()
        tune.binFile.writeBytes(SweepOracles.expectedChecksummedImage(held))
        fixture.drafts.finish(car, "Ten percent run")
        val parent = fixture.store.revisionBin(car.id, 1)
        val before = parent.readBytes()
        val baseline = log(tune, "stock-baseline.csv", 1.2, 1550)
        val measured = log(tune, "ten.csv", 10.0, 1550)
        val ids = listOf(0 to baseline, 1 to measured).map { (revision, csv) ->
            assertIs<ImportResult.Imported>(fixture.logLibrary.import(assertNotNull(fixture.openCar), revision, listOf(csv)).single()).log.id
        }
        fixture.logLibrary.setChoice(car.id, LogTool.LDRPID.key, ToolLogChoice(1, ids.toSet()))

        lateinit var vm: LdrpidViewModel
        runReplayUiTest(size = Size(1100f, 800f)) {
            setFixtureContent { boostControl { vm = it } }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                !vm.uiState.value.showProgress && !vm.uiState.value.fixedDutyLoading && vm.uiState.value.sweep.reach == 10
            }
            onNodeWithTag("ldrpid-fixed-duty-run-tick").performClick()
            awaitAction("Write 20 % run to Rev. 2")
            val product = Map3d(assertNotNull(vm.uiState.value.fixedDuty?.current?.cut).table.second)
            runOnIdle {
                vm.editSweepMap(FixedDutyMap.CUT, product)
                vm.tickSweepMap(FixedDutyMap.CUT, false)
                val measuredTable = Map3d(assertNotNull(vm.uiState.value.nonLinearMap))
                val row = measuredTable.yAxis.indexOf(3000.0)
                val zero = measuredTable.xAxis.indexOf(0.0)
                measuredTable.zAxis[row][zero] = 9.0
                vm.recomputeFromNonLinear(measuredTable)
                vm.stepDuty(-5)
                vm.requestRunWrite(fixture.binWriter.resolveWriteTarget(), duty = 10)
            }
            assertNotNull(vm.uiState.value.pendingSweepWrite, vm.uiState.value.writeOutcome.toString())
            onNodeWithText("Write 10 % run to Rev. 2?").assertIsDisplayed()
            onNodeWithText("Yes").performClick()
            awaitText("Finish Rev. 2")
            val rerun = assertNotNull(fixture.drafts.draftOf(car))
            assertEquals(1, rerun.parent)
            assertDoseAndCut(stock, rerun.binFile.readBytes(), dutyWord = 2000, cutMinimum = 60)
            assertEquals(product, vm.uiState.value.sweepEdits[FixedDutyMap.CUT])
            val reloaded = vm.uiState.value
            assertEquals(false, reloaded.sweepTicks[FixedDutyMap.CUT])
            assertEquals(false, reloaded.fixedDutyRun)
            assertNull(reloaded.chosenDuty, "Writing a run clears the chosen duty")
            val measuredTable = assertNotNull(reloaded.nonLinearMap)
            assertEquals(9.0, measuredTable.zAxis[measuredTable.yAxis.indexOf(3000.0)][measuredTable.xAxis.indexOf(0.0)], 1e-9)
            assertNotNull(fixture.drafts.discard(car))
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { vm.uiState.value.fixedDuty?.revision == 1 }

            runOnIdle { vm.setFeedForward(true) }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                vm.uiState.value.proposal?.strategy == BoostControlMode.FEED_FORWARD_PRECONTROL
            }
            awaitAction("Write 2 maps to Rev. 2")
            assertTrue(vm.uiState.value.feedForward)
            assertEquals(BoostControlMode.FEED_FORWARD_PRECONTROL, vm.uiState.value.proposal?.strategy)
            onNodeWithText("Write 2 maps to Rev. 2").performClick()
            awaitText("Write KFLDRL and KFDLULS to Rev. 2?")
            onNode(hasText("Yes") or hasText("Write anyway")).performClick()
            val finish = awaitDraft(fixture, car)
            assertEquals(1, finish.parent)
            assertContentEquals(before, parent.readBytes())
            assertFinishedBytes(stock, before, finish.binFile.readBytes(), wroteIntegralLimit = false)
        }
    }

    @Test
    fun `first run from the original file viewed by a legacy car leaves both parent copies intact`() {
        val tune = loadMe7()
        val fixture = tune.fixture
        val car = assertNotNull(draftCar)
        assertNotNull(fixture.drafts.discard(car.car))
        val stock = car.r0.readBytes()
        val importedFile = car.r0.copyTo(File(fixture.root, "original-file.bin"))
        fixture.controller.setWorkingBin(importedFile)
        awaitFlow(fixture.calibration.state, "original viewed BIN") { it.mapSource == importedFile && !it.isReading }
        assertEquals(WriteTarget.ToNewDraft(car.car.id, 1, 0), fixture.binWriter.resolveWriteTarget())

        lateinit var vm: LdrpidViewModel
        runReplayUiTest(size = Size(1100f, 800f)) {
            setFixtureContent { boostControl { vm = it } }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                onAllNodes(hasTestTag("ldrpid-fixed-duty-run-tick")).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithTag("ldrpid-fixed-duty-run-tick").performClick()
            awaitAction("Write 0 % run to Rev. 1")
            onNodeWithText("Write 0 % run to Rev. 1").performClick()
            waitForIdle()
            assertNotNull(vm.uiState.value.pendingSweepWrite, vm.uiState.value.writeOutcome.toString())
            onNodeWithText("Write 0 % run to Rev. 1?").assertIsDisplayed()
            onNodeWithText("Yes").performClick()
            awaitText("Finish Rev. 1")
        }
        val newDraft = assertNotNull(fixture.drafts.draftOf(car.car))
        assertEquals(0, newDraft.parent)
        assertDoseAndCut(stock, newDraft.binFile.readBytes(), dutyWord = 0, cutMinimum = 0)
        assertContentEquals(stock, car.r0.readBytes())
        assertContentEquals(stock, importedFile.readBytes())
    }

    // Verify-Guard: replay.FixedDutyRunReplayTest#a replacement draft with the same name and file rejects the old question - pins existing draft identity rejection
    @Test
    fun `a replacement draft with the same name and file rejects the old question`() = staleQuestion(openDraft = true)

    @Test
    fun `a draft opened after a first-write question rejects the old question`() = staleQuestion(openDraft = false)

    private fun staleQuestion(openDraft: Boolean) {
        val tune = loadMe7()
        val fixture = tune.fixture
        val car = assertNotNull(draftCar).car
        if (!openDraft) assertNotNull(fixture.drafts.discard(car))
        lateinit var vm: LdrpidViewModel
        runReplayUiTest(size = Size(1100f, 800f)) {
            setFixtureContent { boostControl { vm = it } }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                onAllNodes(hasTestTag("ldrpid-fixed-duty-run-tick")).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithTag("ldrpid-fixed-duty-run-tick").performClick()
            awaitAction("Write 0 % run to Rev. 1")
            val asked = fixture.binWriter.resolveWriteTarget()
            if (openDraft) assertIs<WriteTarget.ToDraft>(asked) else assertIs<WriteTarget.ToNewDraft>(asked)
            onNodeWithText("Write 0 % run to Rev. 1").performClick()
            waitForIdle()
            assertNotNull(vm.uiState.value.pendingSweepWrite, vm.uiState.value.writeOutcome.toString())
            onNodeWithText("Write 0 % run to Rev. 1?").assertIsDisplayed()
            if (openDraft) assertNotNull(fixture.drafts.discard(car))
            val replacement = fixture.drafts.create(car, fromParent = 0)
            if (openDraft) {
                val original = assertIs<WriteTarget.ToDraft>(asked).draft
                assertEquals(original.binFile, replacement.binFile)
                assertEquals(original.number, replacement.number)
            }
            val bytes = replacement.binFile.readBytes()
            val commits = fixture.binWriter.commitCount.value
            mainClock.autoAdvance = false
            onNodeWithText("Yes").performClick()
            assertEquals(WriteTarget.DRAFT_CHANGED, assertFailsWith<AssertionError> { awaitWriteSuccess(vm) }.message)
            mainClock.advanceTimeBy(3200)
            awaitText("Write failed: ${WriteTarget.DRAFT_CHANGED}")
            assertEquals(BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED), vm.uiState.value.writeOutcome)
            assertEquals(commits, fixture.binWriter.commitCount.value)
            assertContentEquals(bytes, replacement.binFile.readBytes())
        }
    }

    @Test
    fun `ordinary logs without a zero percent run allow highest plus ten and restore pre-run threshold`() {
        val tune = loadMe7()
        val fixture = tune.fixture
        val car = assertNotNull(draftCar).car
        val stock = tune.binFile.readBytes()
        val cutRange = 0x19905 until 0x19945
        val log30 = log(tune, "pull30.csv", 30.0, 1700)
        val log40 = log(tune, "pull40.csv", 40.0, 1900)
        val ids = listOf(log30, log40).map { csv ->
            assertIs<ImportResult.Imported>(fixture.logLibrary.import(assertNotNull(fixture.openCar), 0, listOf(csv)).single()).log.id
        }
        fixture.logLibrary.setChoice(car.id, LogTool.LDRPID.key, ToolLogChoice(0, ids.toSet()))

        lateinit var vm: LdrpidViewModel
        runReplayUiTest(size = Size(1100f, 800f), paint = true) {
            setFixtureContent { boostControl { vm = it } }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                !vm.uiState.value.showProgress && !vm.uiState.value.fixedDutyLoading &&
                    vm.uiState.value.sweep.highestLogged == 40
            }
            assertEquals(-1, vm.uiState.value.sweep.reach)
            assertEquals(FixedDutyBandMode.Finish, vm.uiState.value.bandMode)
            // Finishing without a 0 % run writes KFLDRL and KFLDIMX only; KFDLULS is untouched.
            awaitAction("Write 2 maps to Rev. 1")

            // Turning on Fixed-duty run allows 50 % (40 + 10) without a 0 % baseline and refuses 55 %.
            onNodeWithTag("ldrpid-fixed-duty-run-tick").performClick()
            assertEquals(50, vm.uiState.value.sweep.hi)
            runOnIdle { vm.requestRunWrite(fixture.binWriter.resolveWriteTarget(), duty = 55) }
            assertEquals(
                BinWriteOutcome.Error("A run may be at most 10 % above the 40 % already logged."),
                vm.uiState.value.writeOutcome
            )
            runOnIdle { vm.requestRunWrite(fixture.binWriter.resolveWriteTarget(), duty = 50) }
            assertNotNull(vm.uiState.value.pendingSweepWrite, vm.uiState.value.writeOutcome.toString())
            onNodeWithText("Yes").performClick()
            awaitText("Finish Rev. 1")
            // 50 % run raises KFDLULS over stock.
            assertTrue(
                cutRange.any { tune.binFile.readBytes()[it] != stock[it] },
                "50 % run must raise KFDLULS for safety"
            )
            fixture.drafts.finish(car, "Fifty percent run")
            val runDraft = fixture.drafts.create(car, fromParent = 1)
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                !vm.uiState.value.showProgress && !vm.uiState.value.fixedDutyLoading &&
                    vm.uiState.value.fixedDuty?.revision == runDraft.number
            }
            // Finishing without a 0 % run restores pre-run stock KFDLULS bytes exactly.
            awaitAction("Write 3 maps to Rev. 2")
            onNodeWithText("Write 3 maps to Rev. 2").performClick()
            val answer = hasText("Yes") or hasText("Write anyway")
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                val state = vm.uiState.value
                failOnWriteRefusal(state.writeOutcome)
                state.pendingSweepWrite != null && onAllNodes(answer).fetchSemanticsNodes().isNotEmpty()
            }
            mainClock.autoAdvance = false
            onNode(answer).performClick()
            awaitWriteSuccess(vm)
            val commit = fixture.binWriter.commitCount.value
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                val state = vm.uiState.value
                fixture.calibration.state.value.readCommit == commit &&
                    !state.fixedDutyLoading && !state.showProgress &&
                    state.fixedDuty?.revision == runDraft.number && state.fixedDuty.activeDuty == null
            }
            val notice = onNode(hasAnyAncestor(hasTestTag("ldrpid-write-band")) and hasText("Written successfully"))
            mainClock.advanceTimeBy(250)
            notice.assertIsDisplayed()
            capture("finish-write-success-light")
            mainClock.advanceTimeBy(2600)
            notice.assertIsDisplayed()
            mainClock.advanceTimeBy(350)
            notice.assertDoesNotExist()
            val finishedBytes = runDraft.binFile.readBytes()
            assertContentEquals(
                stock.copyOfRange(cutRange.first, cutRange.last + 1),
                finishedBytes.copyOfRange(cutRange.first, cutRange.last + 1),
                "Without a 0 % run, KFDLULS must return to the pre-run file's exact bytes"
            )
        }
    }

    private fun ComposeUiTest.awaitWriteSuccess(vm: LdrpidViewModel) {
        var outcome: BinWriteOutcome? = null
        waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
            outcome = vm.uiState.value.writeOutcome
            failOnWriteRefusal(outcome)
            outcome != null
        }
        assertEquals(BinWriteOutcome.Success, outcome)
    }

    private fun failOnWriteRefusal(outcome: BinWriteOutcome?) {
        if (outcome is BinWriteOutcome.Error) throw AssertionError(outcome.message)
    }

    @Composable
    private fun boostControl(onViewModel: (LdrpidViewModel) -> Unit) {
        val vm = rememberLdrpidViewModel()
        SideEffect { onViewModel(vm) }
        MxTTheme(false) { Surface(Modifier.fillMaxSize()) { LdrpidScreen(viewModel = vm) } }
    }

    private fun loadMe7() = loadTune(
        EcuPlatform.ME7,
        File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"),
        File(PROJECT_ROOT, "binaries/me7/8D0907551M-0002.bin"),
        "/profiles/MBox.mxtprofile.json",
        xdfReady = { definitions -> definitions.any { it.tableName == "KFLDRL" } },
        mapsReady = { tables -> tables.any { it.first.tableName == "KFLDRL" } }
    )

    private fun ComposeUiTest.scanCar(fixture: TestCarFixture): CarFlow {
        val context = CarContext.forCar(requireNotNull(fixture.openCar))
        val (scope, _) = MxTKoin.openCarScope(fixture.koin, context)
        return try {
            val scanner = scope.get<CarFlowService>()
            scanner.start()
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { scanner.state.value.settled }
            scanner.state.value
        } finally {
            scope.close()
        }
    }

    private fun log(tune: LoadedTune, name: String, duty: Double, absolute: Int): File =
        File(tune.fixture.root, name).apply {
            writeText(buildString {
                appendLine("TimeStamp,TIME,nmot,wdkba,pus_w,ldtvm,pvdks_w,plsol_w,tans,gangi")
                listOf(2000, 3000, 4000).forEachIndexed { row, rpm ->
                    repeat(4) { line ->
                        val time = row * 4 + line
                        appendLine("$time,$time,$rpm,95,1000,$duty,$absolute,1100,20,3")
                    }
                }
            })
        }

    private fun ComposeUiTest.finishAndImport(revision: Int, name: String) {
        awaitText("Finish Rev. $revision")
        onNodeWithText("Finish Rev. $revision").performClick()
        onNodeWithTag("draft-finish-name").performTextReplacement(name)
        onNodeWithTag("draft-finish-confirm").performClick()
        val action = hasText("Import logs into Rev. $revision…") and hasAnyAncestor(hasTestTag("ldrpid-write-band"))
        waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { onAllNodes(action).fetchSemanticsNodes().isNotEmpty() }
        onNode(action).performClick()
    }

    private fun ComposeUiTest.writeRun(duty: Int, revision: Int) {
        val label = "Write $duty % run to Rev. $revision"
        awaitAction(label)
        onNode(hasText(label) and isEnabled()).performClick()
        awaitText("$label?")
        onNodeWithText("Yes").performClick()
        awaitText("In Rev. $revision")
    }

    /** The draft on disk: `drafts.current` follows it a moment later. */
    private fun ComposeUiTest.awaitDraft(fixture: TestCarFixture, car: DraftCar): Draft {
        waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { fixture.drafts.draftOf(car) != null }
        return assertNotNull(fixture.drafts.draftOf(car))
    }

    private fun ComposeUiTest.awaitAction(text: String) {
        val selector = hasText(text) and hasAnyAncestor(hasTestTag("ldrpid-write-band")) and isEnabled()
        waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { onAllNodes(selector).fetchSemanticsNodes().isNotEmpty() }
        onNode(selector).assertIsDisplayed()
    }

    private fun ComposeUiTest.capture(state: String) {
        val directory = File(PROJECT_ROOT, "build/reports/ui-verification-screenshots").apply { mkdirs() }
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(directory, "boost-control-1100x800-$state.png"))
    }

    private fun ComposeUiTest.awaitText(text: String) {
        waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun assertFinishedBytes(stock: ByteArray, before: ByteArray, after: ByteArray, wroteIntegralLimit: Boolean) {
        val cut = 0x19905 until 0x19945
        val duty = 0x1D7AE until 0x1D8EE
        // With 1550 hPa base at 2000/3000/4000 rpm, KFDLULS rpm rows 3..5 are supported.
        // The first three columns (800/1400/1500 hPa) get 1050 hPa (0x69), the others 350 hPa (0x23).
        val expectedCut = stock.copyOfRange(cut.first, cut.last + 1)
        for (row in 3..5) for (column in 0..7) {
            expectedCut[row * 8 + column] = if (column < 3) 0x69 else 0x23
        }
        assertContentEquals(expectedCut, after.copyOfRange(cut.first, cut.last + 1))
        // KFLDRL uses the 16 rpm rows at 0x12AE2. Rows 4..10 can be measured or bracketed
        // by the pulls at 2000, 3000 and 4000 rpm. Assert every row outside that span.
        for (row in (0..15) - (4..10)) {
            val start = duty.first + row * 20
            assertContentEquals(stock.copyOfRange(start, start + 20), after.copyOfRange(start, start + 20), "KFLDRL row $row")
        }
        // The 551M XDF gives KFLDIMX 16 x 8 words at 0x1D65C and eight 16-bit
        // request breakpoints at 0x12B26. The rpm axis is unchanged.
        val integralLimit = listOf(0x1D65C until 0x1D75C, 0x12B26 until 0x12B36)
        val allowed = listOf(cut, duty) + if (wroteIntegralLimit) integralLimit else emptyList()
        val outside = SweepOracles.nonChecksumChangedOffsets(before, after).filterNot { offset -> allowed.any { offset in it } }
        assertEquals(emptyList(), outside, "Unexpected finishing changes")
    }

    private fun assertDoseAndCut(before: ByteArray, after: ByteArray, dutyWord: Int, cutMinimum: Int) {
        // 551M XDF: 160 little-endian words at 0x1D7AE, each count 0.005%. KFDLULS has 64 bytes at 0x19905.
        val duty = 0x1D7AE until 0x1D7AE + 320
        val cut = 0x19905 until 0x19905 + 64
        assertContentEquals(
            ByteArray(320) { if (it % 2 == 0) dutyWord.toByte() else (dutyWord shr 8).toByte() },
            after.copyOfRange(duty.first, duty.last + 1)
        )
        assertContentEquals(
            ByteArray(64) { maxOf(before[cut.first + it].toInt() and 255, cutMinimum).toByte() },
            after.copyOfRange(cut.first, cut.last + 1)
        )
        val outside = SweepOracles.nonChecksumChangedOffsets(before, after).filterNot { it in duty || it in cut }
        assertTrue(outside.isEmpty(), "Unexpected BIN changes at ${outside.take(12)}")
    }
}
