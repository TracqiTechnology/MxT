package replay

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import data.logs.ImportResult
import data.model.EcuPlatform
import data.parser.a2l.A2lParser
import data.project.CarContext
import data.project.draft.Draft
import di.MxTKoin
import di.rememberLdrpidViewModel
import di.rememberPidGainsViewModel
import domain.math.map.Map3d
import domain.model.pidgains.OscillationDetector
import domain.model.pidgains.SteadyGainMaps
import domain.model.pidgains.SteadyGains
import domain.port.BinWriteOutcome
import domain.port.CarLogLibraryRepository.ToolLogChoice
import domain.session.CarFlowService
import domain.session.FlowStop
import domain.session.StepStatus
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.BOOST_CONTROL
import ecu.registry.EcuModules
import org.junit.jupiter.api.io.TempDir
import replay.ComposeInteractions.bandWriteButton
import replay.ComposeInteractions.clickWriteAndConfirm
import replay.ComposeInteractions.editCell
import support.DraftTestCar
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import support.runReplayUiTest
import ui.components.LocalFileChooser
import ui.components.MapCellTypedKey
import ui.screens.ldrpid.BoostControlView
import ui.screens.ldrpid.BoostMap
import ui.screens.ldrpid.LdrpidScreen
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.ldrpid.OscillationBandMode
import ui.screens.ldrpid.PidGainMethod
import ui.screens.ldrpid.PidGainsViewModel
import ui.screens.logs.LogTool
import ui.theme.MxTTheme
import java.io.File
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Real-wiring end-to-end tests for dynamic PID gains from the sweep and Ziegler-Nichols oscillation runs.
 */
@OptIn(ExperimentalTestApi::class)
class PidGainsOscillationReplayTest : ReplayTestBase() {

    private val me7UmdyldrOffset = 0x197A9
    private val me7Ldrq0sOffset = 0x1D978
    private val me7Ldrq1stOffset = 0x1D99A

    @Test
    fun `ME7 full flow - baseline, dynamic gains, oscillation run, sine log, restore, and refused cases`() {
        val tune = loadTune(
            platform = EcuPlatform.ME7,
            xdfSource = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"),
            binSource = File(PROJECT_ROOT, "binaries/me7/8D0907551M-0002.bin"),
            profileResource = "/profiles/MBox.mxtprofile.json",
            xdfReady = { it.any { d -> d.tableName == "UMDYLDR" } },
            mapsReady = { it.any { (d, _) -> d.tableName == "UMDYLDR" } }
        )
        val stock = tune.binFile.readBytes()
        val stockUmdyldr = stock[me7UmdyldrOffset]
        val baselineLog = me7PullLog(tune.fixture.root, "baseline.csv", duty = 0.0, actualMbar = 1450.0, requestedMbar = 2250.0)
        val sineLog = me7SineLog(tune.fixture.root, "osc_sine.csv", freqHz = 2.0, rateHz = 20.0, durationSec = 3.0, ampHpa = 80.0)
        val rampLog = me7RampLog(tune.fixture.root, "osc_ramp.csv")

        val car = requireNotNull(draftCar)
        val fixture = tune.fixture
        val dark = mutableStateOf(true)
        val chooser = FakeFileChooser()
        lateinit var ldrVm: LdrpidViewModel
        lateinit var pidVm: PidGainsViewModel

        runReplayUiTest(size = Size(1100f, 800f), paint = true) {
            setFixtureContent {
                MxTTheme(dark.value) {
                    CompositionLocalProvider(LocalFileChooser provides chooser) {
                        val lvm = rememberLdrpidViewModel()
                        val pvm = rememberPidGainsViewModel()
                        SideEffect {
                            ldrVm = lvm
                            pidVm = pvm
                        }
                        Surface(Modifier.fillMaxSize()) { LdrpidScreen(viewModel = lvm, pidGainsViewModel = pvm) }
                    }
                }
            }

            // 1. Write 0 % baseline run on Rev. 1, finish it, import baseline log.
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { ldrVm.uiState.value.fixedDuty != null && !ldrVm.uiState.value.fixedDutyLoading }
            runOnIdle { ldrVm.requestRunWrite(fixture.binWriter.resolveWriteTarget(), duty = 0) }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { ldrVm.uiState.value.pendingSweepWrite != null }
            runOnIdle { assertEquals(BinWriteOutcome.Success, ldrVm.confirmSweepWrite()) }
            awaitDraft(fixture, car)
            fixture.drafts.finish(assertNotNull(fixture.drafts.car.value), "Baseline 0%")
            selectLogs(fixture, car, revision = 1, files = listOf(baselineLog))

            // 2. Open PID gains while still on Rev. 1 (0 % held run): Captain point 5 must block the tick!
            runOnIdle { ldrVm.selectView(BoostControlView.PID_GAINS) }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                pidVm.uiState.value.runContext?.revision == 1 &&
                    pidVm.uiState.value.hasBaselineRun && pidVm.uiState.value.suggested("LDRQ0DY") != null
            }
            assertTrue(pidVm.uiState.value.isFixedDutyBlocked, "Rev. 1 holds a 0 % run")
            assertFalse(pidVm.uiState.value.canOfferSteadyTick, "Held 0 % run must block the oscillation tick (point 5)")
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(requireNotNull(fixture.openCar)))
            try {
                val flow = scope.get<CarFlowService>()
                flow.start()
                waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { flow.state.value.settled }
                assertEquals(
                    StepStatus.READY, flow.state.value.stops[FlowStop(BOOST_CONTROL, "PID gains")],
                    "The selected 0 % log produces a writable sweep P gain",
                )
            } finally {
                scope.close()
            }

            // Restore closed-loop KFLDRL into Rev. 2 (keeping Rev. 1's baseline log selected).
            runOnIdle {
                ldrVm.useTheseLogs()
                ldrVm.requestFinishingWrite(fixture.binWriter.resolveWriteTarget())
            }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { ldrVm.uiState.value.pendingSweepWrite != null }
            runOnIdle { assertEquals(BinWriteOutcome.Success, ldrVm.confirmSweepWrite()) }
            awaitDraft(fixture, car)
            fixture.drafts.finish(assertNotNull(fixture.drafts.car.value), "Closed-loop after baseline")
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                pidVm.uiState.value.runContext?.revision == 2 && pidVm.uiState.value.runContext?.draft == false &&
                    !pidVm.uiState.value.isFixedDutyBlocked && pidVm.uiState.value.canOfferSteadyTick
            }
            val dynState = pidVm.uiState.value
            assertTrue(dynState.canOfferSteadyTick, "ME7 with baseline, closed loop, and UMDYLDR must offer steady-state tick")
            assertFalse(dynState.isFileOnly("LDRQ1DY"))
            assertNull(dynState.suggested("LDRQ1DY"))
            assertFalse("LDRQ1DY" in dynState.bandMapNames)

            // Dark and light screenshots of dynamic gains at 1100 x 800.
            // No button or link inside the PID gains write band opens another page.
            val pidBandTexts = onAllNodes(
                hasClickAction() and hasAnyAncestor(hasTestTag("ldrpid-pid-write-band"))
            ).fetchSemanticsNodes().flatMap { node ->
                node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text).orEmpty().map { it.text }
            }
            assertTrue(
                pidBandTexts.none { it.contains("Setup", ignoreCase = true) || it.contains("Open", ignoreCase = true) },
                "PID gains write band must not contain links opening another page: $pidBandTexts",
            )
            capture("pid-gains-dynamic-dark")
            dark.value = false
            waitForIdle()
            capture("pid-gains-dynamic-light")
            dark.value = true
            waitForIdle()

            // 3. Tick steady-state gains, verify unencodable gain refuses with nothing written.
            runOnIdle {
                pidVm.setSteadyTicked(true)
                pidVm.setGainForRunText("10.02") // between 0.05 steps
            }
            waitForIdle()
            assertEquals(OscillationBandMode.Run, pidVm.uiState.value.bandMode)
            capture("pid-gains-run-band-dark")
            val beforeRefused = fixture.store.revisionBin(car.car.id, 2).readBytes()
            runOnIdle { pidVm.requestOscillationRunWrite(fixture.binWriter.resolveWriteTarget()) }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { pidVm.uiState.value.writeOutcome is BinWriteOutcome.Error }
            assertNull(fixture.drafts.draftOf(car.car))
            assertContentEquals(beforeRefused, fixture.store.revisionBin(car.car.id, 2).readBytes())

            // 4. Write valid oscillation run (gain = 10.0 -> raw 200 = 0x00C8).
            runOnIdle { pidVm.setGainForRunText("10") }
            waitForIdle()
            runOnIdle { pidVm.requestOscillationRunWrite(fixture.binWriter.resolveWriteTarget()) }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { pidVm.uiState.value.pendingWrite != null }
            runOnIdle { assertEquals(BinWriteOutcome.Success, pidVm.confirmWrite()) }
            val runDraft = awaitDraft(fixture, car)
            assertEquals(3, runDraft.number)
            val runBytes = runDraft.binFile.readBytes()
            assertEquals(0xFF.toByte(), runBytes[me7UmdyldrOffset], "UMDYLDR must be at max (2550 hPa)")
            assertEquals(0xC8.toByte(), runBytes[me7Ldrq0sOffset], "LDRQ0S low byte for 10.0")
            assertEquals(0x00.toByte(), runBytes[me7Ldrq0sOffset + 1], "LDRQ0S high byte for 10.0")
            assertContentEquals(ByteArray(32), runBytes.copyOfRange(me7Ldrq1stOffset, me7Ldrq1stOffset + 32), "LDRQ1ST must be all 0")

            // 5. Finish Rev. 3 and import a non-periodic ramp log -> must warn and refuse steady result.
            fixture.drafts.finish(assertNotNull(fixture.drafts.car.value), "Oscillation run")
            selectLogs(fixture, car, revision = 3, files = listOf(rampLog))
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                // The page learns which revisions have logs apart from reading the log, so wait for both.
                pidVm.uiState.value.holdsOscillationRun && 3 in pidVm.uiState.value.loggedRevisions &&
                    pidVm.uiState.value.oscillationResult is OscillationDetector.Result.Refused
            }
            assertNull(pidVm.uiState.value.steadyResult)
            assertEquals(OscillationBandMode.Run, pidVm.uiState.value.bandMode)
            onNodeWithText(OscillationDetector.REFUSED_MESSAGE, useUnmergedTree = true).assertExists()
            capture("pid-gains-refused-dark")

            // 6. Replace with periodic 2 Hz sine log -> detects 0.5 s period, Kkrit = 10 -> LDRQ0S = 4.0, LDRQ1ST = 0.5.
            //    Also verify oscillation-run logs do NOT feed KFLDRL or KFLDIMX!
            selectLogs(fixture, car, revision = 3, files = listOf(sineLog))
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                pidVm.uiState.value.steadyResult != null && !ldrVm.uiState.value.showProgress
            }
            val oscState = pidVm.uiState.value
            assertTrue(oscState.runWarning?.contains("Rev. 3 holds an oscillation run.") == true)
            assertNull(oscState.suggested("LDRQ0DY"), "No dynamic suggestions from oscillation run logs")
            assertNull(oscState.suggested("KFLDRQ2"), "No dynamic suggestions from oscillation run logs")
            val steady = assertNotNull(oscState.steadyResult)
            assertEquals(4.0, steady.steadyP, 0.05)
            assertEquals(0.5, assertNotNull(steady.steadyI), 0.05)
            assertFalse(ldrVm.uiState.value.proposes(BoostMap.KFLDRL), "Oscillation logs must not feed KFLDRL")
            assertFalse(ldrVm.uiState.value.proposes(BoostMap.KFLDIMX), "Oscillation logs must not feed KFLDIMX")

            // 7. Write steady result -> verify Rev. 4 restores UMDYLDR to stock and writes LDRQ0S = 4.0, LDRQ1ST = 0.5.
            runOnIdle {
                pidVm.setSteadyTicked(true)
                pidVm.requestWrite(fixture.binWriter.resolveWriteTarget())
            }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { pidVm.uiState.value.pendingWrite != null }
            runOnIdle { assertEquals(BinWriteOutcome.Success, pidVm.confirmWrite()) }
            val resultDraft = awaitDraft(fixture, car)
            val resultBytes = resultDraft.binFile.readBytes()
            assertEquals(stockUmdyldr, resultBytes[me7UmdyldrOffset], "UMDYLDR must be restored to base")
            val q0sRaw = (resultBytes[me7Ldrq0sOffset].toInt() and 0xFF) or ((resultBytes[me7Ldrq0sOffset + 1].toInt() and 0xFF) shl 8)
            assertEquals(4.0, q0sRaw * 0.05, 0.1, "LDRQ0S must be ~4.0 %/100 hPa")
            val q1stRaw = (resultBytes[me7Ldrq1stOffset].toInt() and 0xFF) or ((resultBytes[me7Ldrq1stOffset + 1].toInt() and 0xFF) shl 8)
            assertEquals(0.5, q1stRaw * 0.05, 0.1, "LDRQ1ST must be ~0.5 %/100 hPa")
        }
    }

    @Test
    fun `PID gains counts hand edits by map and a second write stores only the edited gain`(@TempDir tmp: File) {
        // KFLDRQ2's 8×4 words start at 0x1D8EE. A file with those cells already at zero
        // has no independent D-gain proposal during these two P-gain writes.
        val stock = File(PROJECT_ROOT, "binaries/me7/8D0907551M-0002.bin").readBytes()
        stock.fill(0, fromIndex = 0x1D8EE, toIndex = 0x1D8EE + 8 * 4 * 2)
        val preparedBin = File(tmp, "551m-zero-d-gain.bin").apply { writeBytes(stock) }
        val tune = loadTune(
            platform = EcuPlatform.ME7,
            xdfSource = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"),
            binSource = preparedBin,
            profileResource = "/profiles/MBox.mxtprofile.json",
            xdfReady = { it.any { d -> d.tableName == "LDRQ0DY" } },
            mapsReady = { it.any { (d, _) -> d.tableName == "LDRQ0DY" } }
        )
        val car = requireNotNull(draftCar)
        val fixture = tune.fixture
        val baselineLog = me7PullLog(fixture.root, "baseline.csv", duty = 0.0, actualMbar = 1450.0, requestedMbar = 2250.0)
        val gain = "ldrpid-pid-ldrq0dy"
        val firstCell = "$gain-calculated-cell-0-0"
        val secondCell = "$gain-calculated-cell-0-1"
        val band = "ldrpid-pid-write-band"
        // The MBox XDF's 16-bit LDRQ0DY starts at 0x1D958 and stores 0.05 per count.
        val gainOffset = 0x1D958
        lateinit var ldrVm: LdrpidViewModel
        lateinit var pidVm: PidGainsViewModel

        runReplayUiTest(size = Size(1100f, 800f), paint = true) {
            setFixtureContent {
                MxTTheme(darkTheme = false) {
                    val lvm = rememberLdrpidViewModel()
                    val pvm = rememberPidGainsViewModel()
                    SideEffect {
                        ldrVm = lvm
                        pidVm = pvm
                    }
                    Surface(Modifier.fillMaxSize()) { LdrpidScreen(viewModel = lvm, pidGainsViewModel = pvm) }
                }
            }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { ldrVm.uiState.value.fixedDuty != null && !ldrVm.uiState.value.fixedDutyLoading }
            runOnIdle { ldrVm.requestRunWrite(fixture.binWriter.resolveWriteTarget(), duty = 0) }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { ldrVm.uiState.value.pendingSweepWrite != null }
            runOnIdle { assertEquals(BinWriteOutcome.Success, ldrVm.confirmSweepWrite()) }
            awaitDraft(fixture, car)
            fixture.drafts.finish(assertNotNull(fixture.drafts.car.value), "Baseline 0%")
            selectLogs(fixture, car, revision = 1, files = listOf(baselineLog))

            runOnIdle { ldrVm.selectView(BoostControlView.PID_GAINS) }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { pidVm.uiState.value.suggested("LDRQ0DY") != null }
            runOnIdle {
                ldrVm.useTheseLogs()
                ldrVm.requestFinishingWrite(fixture.binWriter.resolveWriteTarget())
            }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { ldrVm.uiState.value.pendingSweepWrite != null }
            runOnIdle { assertEquals(BinWriteOutcome.Success, ldrVm.confirmSweepWrite()) }
            val draft = awaitDraft(fixture, car)
            assertEquals(2, draft.number)
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                val state = pidVm.uiState.value
                !state.isFixedDutyBlocked && !state.showProgress && state.suggested("LDRQ0DY") != null
            }

            // The baseline log's 2250 - 1450 mbar error gives 10000 / 800 = 12.5.
            onNodeWithTag(firstCell).performScrollTo().assertTextEquals("12.5")
            onNodeWithTag(secondCell).performScrollTo().assertTextEquals("12.5")
            editCell(firstCell, "10")
            editCell(secondCell, "11")
            onNodeWithTag("$gain-by-hand").performScrollTo().assertTextEquals("2 by hand")
            for ((tag, value) in listOf(firstCell to "10", secondCell to "11")) {
                val cell = onNodeWithTag(tag).performScrollTo().assertTextEquals(value)
                assertEquals(true, cell.fetchSemanticsNode().config.getOrNull(MapCellTypedKey))
                val layouts = mutableListOf<TextLayoutResult>()
                onNode(hasText(value) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val textStyle = layouts.single().layoutInput.style
                assertEquals(Color(0xFF7A5000), textStyle.color)
                assertEquals(FontWeight.Bold, textStyle.fontWeight)
            }
            onNodeWithTag("ldrpid-pid-kfldrq2-calculated-cell-0-0").performScrollTo().assertTextEquals("0")
            onNodeWithTag("ldrpid-pid-kfldrq2-by-hand").assertDoesNotExist()

            val dynamicI = "ldrpid-pid-ldrq1dy"
            onNodeWithTag("$dynamicI-original-root").assertExists()
            onNodeWithTag("$dynamicI-calculated-root").assertExists()
            onNodeWithTag("$dynamicI-by-hand").assertDoesNotExist()
            onNodeWithTag("$dynamicI-reset").assertDoesNotExist()

            onNodeWithTag("$gain-by-hand").performScrollTo().assertIsDisplayed()
            onNodeWithTag("$gain-reset").performScrollTo().assertIsDisplayed()
            capture("typed-light")
            onNodeWithTag("$gain-reset").performClick()
            onNodeWithTag("$gain-by-hand").assertDoesNotExist()
            onNodeWithTag("$gain-reset").assertDoesNotExist()
            for (tag in listOf(firstCell, secondCell)) {
                val cell = onNodeWithTag(tag).assertTextEquals("12.5")
                assertNull(cell.fetchSemanticsNode().config.getOrNull(MapCellTypedKey))
            }

            val writeP = "Write LDRQ0DY to Rev. 2"
            val writePQuestion = "Are you sure you want to write LDRQ0DY to the binary?"
            editCell(firstCell, "10")
            onNode(bandWriteButton(band) and hasText(writeP)).assertIsEnabled()
            clickWriteAndConfirm(writeP, writePQuestion)
            val readonlyCell = "$gain-original-cell-0-0"
            waitUntil("the first gain write is read back", timeoutMillis = REPARSE_TIMEOUT_MS) {
                onAllNodes(hasTestTag(readonlyCell) and hasText("10")).fetchSemanticsNodes().size == 1
            }
            onNode(bandWriteButton(band)).assertDoesNotExist()
            val beforeSecondWrite = draft.binFile.readBytes()
            assertContentEquals(byteArrayOf(0xC8.toByte(), 0), beforeSecondWrite.copyOfRange(gainOffset, gainOffset + 2))

            editCell(firstCell, "9.5")
            onNode(bandWriteButton(band) and hasText(writeP)).assertIsEnabled()
            onNodeWithTag("$gain-reset").performScrollTo().performClick()
            onNode(bandWriteButton(band)).assertDoesNotExist()
            editCell(firstCell, "9.5")
            clickWriteAndConfirm(writeP, writePQuestion)
            waitUntil("the second gain write is read back", timeoutMillis = REPARSE_TIMEOUT_MS) {
                onAllNodes(hasTestTag(readonlyCell) and hasText("9.5")).fetchSemanticsNodes().size == 1
            }
            val afterSecondWrite = draft.binFile.readBytes()
            assertContentEquals(byteArrayOf(0xBE.toByte(), 0), afterSecondWrite.copyOfRange(gainOffset, gainOffset + 2))
            assertEquals(setOf(gainOffset), SweepOracles.nonChecksumChangedOffsets(beforeSecondWrite, afterSecondWrite).toSet())
        }
    }

    @Test
    fun `ME7 PID gains is settled after a write and keeps a KFLDRQ2 typed back to the file`() {
        val tune = loadTune(
            platform = EcuPlatform.ME7,
            xdfSource = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"),
            binSource = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin"),
            profileResource = "/profiles/MBox.mxtprofile.json",
            xdfReady = { it.any { d -> d.tableName == "UMDYLDR" } },
            mapsReady = { it.any { (d, _) -> d.tableName == "UMDYLDR" } }
        )
        // emax = 2860 - 1450 = 1410 hPa: P = 7.09, stored as 7.05; 0.6 * 7.05 = 4.23, stored as 4.20.
        val baselineLog = me7PullLog(tune.fixture.root, "baseline.csv", duty = 0.0, actualMbar = 1450.0, requestedMbar = 2860.0)
        val car = requireNotNull(draftCar)
        val fixture = tune.fixture
        val chooser = FakeFileChooser()
        lateinit var ldrVm: LdrpidViewModel
        lateinit var pidVm: PidGainsViewModel

        runReplayUiTest(size = Size(1100f, 800f), paint = true) {
            setFixtureContent {
                MxTTheme(true) {
                    CompositionLocalProvider(LocalFileChooser provides chooser) {
                        val lvm = rememberLdrpidViewModel()
                        val pvm = rememberPidGainsViewModel()
                        SideEffect {
                            ldrVm = lvm
                            pidVm = pvm
                        }
                        Surface(Modifier.fillMaxSize()) { LdrpidScreen(viewModel = lvm, pidGainsViewModel = pvm) }
                    }
                }
            }
            fun names() = pidVm.uiState.value.writes.map { it.first.tableName }
            fun suggestedD() = pidVm.uiState.value.suggested("KFLDRQ2")?.zAxis?.get(5)?.get(1)
            fun settleAt(revision: Int) {
                waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                    ldrVm.uiState.value.fixedDuty?.revision == revision && !ldrVm.uiState.value.showProgress &&
                        !pidVm.uiState.value.showProgress && suggestedD() != null &&
                        pidVm.uiState.value.method("KFLDRQ2") == PidGainMethod.FR_SWEEP
                }
                waitForIdle()
            }
            fun write() {
                runOnIdle { pidVm.requestWrite(fixture.binWriter.resolveWriteTarget()) }
                waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { pidVm.uiState.value.pendingWrite != null }
                runOnIdle { assertEquals(BinWriteOutcome.Success, pidVm.confirmWrite()) }
            }

            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { ldrVm.uiState.value.fixedDuty != null && !ldrVm.uiState.value.fixedDutyLoading }
            runOnIdle { ldrVm.requestRunWrite(fixture.binWriter.resolveWriteTarget(), duty = 0) }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { ldrVm.uiState.value.pendingSweepWrite != null }
            runOnIdle { assertEquals(BinWriteOutcome.Success, ldrVm.confirmSweepWrite()) }
            awaitDraft(fixture, car)
            fixture.drafts.finish(assertNotNull(fixture.drafts.car.value), "Baseline 0%")
            selectLogs(fixture, car, revision = 1, files = listOf(baselineLog))
            runOnIdle { ldrVm.selectView(BoostControlView.PID_GAINS) }
            settleAt(1)
            runOnIdle {
                ldrVm.useTheseLogs()
                ldrVm.requestFinishingWrite(fixture.binWriter.resolveWriteTarget())
            }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { ldrVm.uiState.value.pendingSweepWrite != null }
            runOnIdle { assertEquals(BinWriteOutcome.Success, ldrVm.confirmSweepWrite()) }
            awaitDraft(fixture, car)
            fixture.drafts.finish(assertNotNull(fixture.drafts.car.value), "Closed-loop after baseline")
            settleAt(2)
            assertEquals(4.20, assertNotNull(suggestedD()), 1e-9)
            assertPidScan(fixture, StepStatus.READY)

            // Type KFLDRQ2 back to the file's values: only LDRQ0DY is written.
            runOnIdle { pidVm.edit("KFLDRQ2", assertNotNull(pidVm.uiState.value.maps["KFLDRQ2"]).second) }
            assertEquals(listOf("LDRQ0DY"), names())
            write()
            awaitDraft(fixture, car)
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                pidVm.uiState.value.maps["LDRQ0DY"]?.second?.zAxis?.get(0)?.get(10)?.let { it < 7.2 } == true
            }
            settleAt(3)
            assertEquals(emptyList(), names())

            // Reset offers it again, and after that write nothing is left.
            runOnIdle { pidVm.reset("KFLDRQ2") }
            assertEquals(listOf("KFLDRQ2"), names())
            write()
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                pidVm.uiState.value.maps["KFLDRQ2"]?.second?.zAxis?.get(5)?.get(1)?.let { it < 5.0 } == true
            }
            settleAt(3)
            assertEquals(emptyList(), names())
            assertPidScan(fixture, StepStatus.DONE, repeatScan = true)
        }
    }

    private fun ComposeUiTest.assertPidScan(
        fixture: TestCarFixture,
        expected: StepStatus,
        repeatScan: Boolean = false,
    ) {
        val open = assertNotNull(fixture.openCar)
        val (scope, _) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(open))
        try {
            val flow = scope.get<CarFlowService>()
            flow.start()
            val stop = FlowStop(BOOST_CONTROL, "PID gains")
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { flow.state.value.settled }
            assertEquals(expected, flow.state.value.stops[stop])
            if (repeatScan) {
                val prior = flow.state.value
                fixture.logLibrary.bumpReload(open.id, LogTool.LDRPID.key)
                waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                    flow.state.value !== prior && flow.state.value.settled
                }
                assertEquals(expected, flow.state.value.stops[stop])
            }
        } finally {
            scope.close()
        }
    }

    @Test
    fun `ME7 oscillation run ignores clearer oscillation from another revision and shows no result without its own log`() {
        val tune = loadTune(
            platform = EcuPlatform.ME7,
            xdfSource = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"),
            binSource = File(PROJECT_ROOT, "binaries/me7/8D0907551M-0002.bin"),
            profileResource = "/profiles/MBox.mxtprofile.json",
            xdfReady = { it.any { d -> d.tableName == "UMDYLDR" } },
            mapsReady = { it.any { (d, _) -> d.tableName == "UMDYLDR" } }
        )
        val car = requireNotNull(draftCar)
        val fixture = tune.fixture
        // Other revision log: 2.5 Hz (T = 0.4 s, ~11 cycles, 120 hPa) -> would give steady I = 0.5 * 10 * 0.05 / 0.4 = 0.625.
        val otherRevLog = me7SineLog(fixture.root, "other_rev_2_5hz.csv", freqHz = 2.5, rateHz = 20.0, durationSec = 5.0, ampHpa = 120.0)
        // Run revision's own log: 1.25 Hz (T = 0.8 s, ~5 cycles, 80 hPa) -> Kkrit 10 gives P = 4.0, I = 0.5 * 10 * 0.05 / 0.8 = 0.3125.
        val ownRunLog = me7SineLog(fixture.root, "run_rev_1_25hz.csv", freqHz = 1.25, rateHz = 20.0, durationSec = 5.0, ampHpa = 80.0)
        lateinit var ldrVm: LdrpidViewModel
        lateinit var pidVm: PidGainsViewModel

        runReplayUiTest(size = Size(1100f, 800f)) {
            setFixtureContent {
                MxTTheme(true) {
                    val lvm = rememberLdrpidViewModel()
                    val pvm = rememberPidGainsViewModel()
                    SideEffect {
                        ldrVm = lvm
                        pidVm = pvm
                    }
                    Surface(Modifier.fillMaxSize()) { LdrpidScreen(viewModel = lvm, pidGainsViewModel = pvm) }
                }
            }

            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { ldrVm.uiState.value.fixedDuty != null && !ldrVm.uiState.value.fixedDutyLoading }
            runOnIdle { ldrVm.selectView(BoostControlView.PID_GAINS) }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { pidVm.uiState.value.runContext != null }
            runOnIdle {
                pidVm.setGainForRunText("10")
                pidVm.requestOscillationRunWrite(fixture.binWriter.resolveWriteTarget())
            }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { pidVm.uiState.value.pendingWrite != null }
            runOnIdle { assertEquals(BinWriteOutcome.Success, pidVm.confirmWrite()) }
            val runDraft = awaitDraft(fixture, car)
            assertEquals(1, runDraft.number)
            fixture.drafts.finish(assertNotNull(fixture.drafts.car.value), "Oscillation run")

            val otherId = importLog(fixture, revision = 0, otherRevLog)
            val ownId = importLog(fixture, revision = 1, ownRunLog)

            // Only the other revision's log selected while Rev. 1 is open: no result, no tracking, no warning.
            chooseLogs(fixture, car, defaultRevision = 1, ids = setOf(otherId))
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                pidVm.uiState.value.holdsOscillationRun && pidVm.uiState.value.runContext?.draft == false &&
                    1 in pidVm.uiState.value.loggedRevisions &&
                    !ldrVm.uiState.value.fixedDutyLoading &&
                    !pidVm.uiState.value.showProgress
            }
            waitForIdle()
            val withoutOwn = pidVm.uiState.value
            assertNull(withoutOwn.steadyResult, "Other revision's log must not produce a steady result on Rev. 1")
            assertNull(withoutOwn.oscillationResult, "Other revision's log must not be analysed on Rev. 1")
            assertTrue(withoutOwn.tracking.isEmpty(), "Other revision's log must not produce tracking on Rev. 1")
            assertFalse(withoutOwn.noClearOscillation)

            // Both logs selected while Rev. 1 is open: result must come from Rev. 1's own 1.25 Hz (0.8 s) log.
            chooseLogs(fixture, car, defaultRevision = 1, ids = setOf(otherId, ownId))
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                pidVm.uiState.value.steadyResult != null && !pidVm.uiState.value.showProgress
            }
            val oscState = pidVm.uiState.value
            val periodic = assertIs<OscillationDetector.Result.Periodic>(oscState.oscillationResult)
            assertEquals(0.8, periodic.periodSec, 0.03, "Must detect period from Rev. 1's 1.25 Hz log, not Rev. 0's 2.5 Hz log")
            val steady = assertNotNull(oscState.steadyResult)
            assertEquals(4.0, steady.steadyP, 0.05)
            assertEquals(0.3125, assertNotNull(steady.steadyI), 0.02, "steady I = 0.5 * 10 * 0.05 / 0.8 = 0.3125")
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `MED17 404E offers oscillation run with KLUMDYLDRL and KLUMDYLDRR, writes and restores both`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val tune = loadTune(
            platform = EcuPlatform.MED17,
            xdfSource = xdf,
            binSource = bin,
            profileResource = "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json",
            xdfReady = { it.any { d -> SteadyGainMaps.matchesSymbol(d, "KLUMDYLDRL") } },
            mapsReady = { it.any { (d, _) -> SteadyGainMaps.matchesSymbol(d, "KLUMDYLDRL") } }
        )
        val spec = assertNotNull(EcuModules.forPlatform(EcuPlatform.MED17).workflow.oscillationRun)
        val stockMaps = SteadyGainMaps.resolve(tune.mapList, hack5120 = false, spec = spec)
        assertTrue(stockMaps.isComplete, "Expected complete MED17 steady maps: ${stockMaps.missingReason}")
        assertEquals(listOf("KLUMDYLDRL", "KLUMDYLDRR"), stockMaps.limiters.map { it.symbol })

        val leftOrig = stockMaps.limiters[0].table.second
        val rightOrig = stockMaps.limiters[1].table.second
        val car = requireNotNull(draftCar)
        val fixture = tune.fixture
        val sineLog = med17SineLog(fixture.root, "med17_osc.csv")
        val baselineLog = med17BaselineLog(fixture.root, "med17_base.csv")
        lateinit var ldrVm: LdrpidViewModel
        lateinit var pidVm: PidGainsViewModel

        runReplayUiTest(size = Size(1100f, 800f)) {
            setFixtureContent {
                MxTTheme(true) {
                    val lvm = rememberLdrpidViewModel()
                    val pvm = rememberPidGainsViewModel()
                    SideEffect {
                        ldrVm = lvm
                        pidVm = pvm
                    }
                    Surface(Modifier.fillMaxSize()) { LdrpidScreen(viewModel = lvm, pidGainsViewModel = pvm) }
                }
            }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { ldrVm.uiState.value.fixedDuty != null && !ldrVm.uiState.value.fixedDutyLoading }
            runOnIdle { ldrVm.requestRunWrite(fixture.binWriter.resolveWriteTarget(), duty = 0) }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { ldrVm.uiState.value.pendingSweepWrite != null }
            runOnIdle { assertEquals(BinWriteOutcome.Success, ldrVm.confirmSweepWrite()) }
            awaitDraft(fixture, car)
            fixture.drafts.finish(assertNotNull(fixture.drafts.car.value), "Baseline 0%")
            selectLogs(fixture, car, revision = 1, files = listOf(baselineLog))
            runOnIdle { ldrVm.selectView(BoostControlView.PID_GAINS) }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                pidVm.uiState.value.runContext?.revision == 1 && pidVm.uiState.value.hasBaselineRun
            }
            assertFalse(pidVm.uiState.value.canOfferSteadyTick, "Held 0 % run must block the oscillation tick (point 5)")

            // Restore closed-loop KFLDRL into Rev. 2 so the oscillation run is offered.
            runOnIdle {
                ldrVm.useTheseLogs()
                ldrVm.requestFinishingWrite(fixture.binWriter.resolveWriteTarget())
            }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { ldrVm.uiState.value.pendingSweepWrite != null }
            runOnIdle { assertEquals(BinWriteOutcome.Success, ldrVm.confirmSweepWrite()) }
            awaitDraft(fixture, car)
            fixture.drafts.finish(assertNotNull(fixture.drafts.car.value), "Closed-loop after baseline")
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                pidVm.uiState.value.runContext?.revision == 2 && pidVm.uiState.value.runContext?.draft == false &&
                    pidVm.uiState.value.canOfferSteadyTick
            }

            // Write oscillation run with gain = 10.
            runOnIdle {
                pidVm.setSteadyTicked(true)
                pidVm.setGainForRunText("10")
                pidVm.requestOscillationRunWrite(fixture.binWriter.resolveWriteTarget())
            }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { pidVm.uiState.value.pendingWrite != null }
            runOnIdle { assertEquals(BinWriteOutcome.Success, pidVm.confirmWrite()) }
            val runDraft = awaitDraft(fixture, car)
            val runTables = fixture.calibration.readTablesFromBin(runDraft.binFile, stockMaps.definitions).getOrThrow()
            val runMaps = SteadyGainMaps.resolve(runTables, hack5120 = false, spec = spec)
            assertTrue(runMaps.isSteadyIZero(), "MED17 LDRQ1ST must be 0 in all cells")
            assertEquals(10.0, assertNotNull(runMaps.criticalGain()), 0.01)
            assertTrue(
                runMaps.areAllLimitersAtMax { fixture.binWriter.encodableRange(it.zAxis)?.endInclusive },
                "Both KLUMDYLDRL and KLUMDYLDRR must be at their max"
            )

            // Finish Rev. 3, import sine log, write result, verify both limiters restored.
            fixture.drafts.finish(assertNotNull(fixture.drafts.car.value), "MED17 osc run")
            selectLogs(fixture, car, revision = 3, files = listOf(sineLog))
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { pidVm.uiState.value.holdsOscillationRun && pidVm.uiState.value.steadyResult != null }
            runOnIdle {
                pidVm.setSteadyTicked(true)
                pidVm.requestWrite(fixture.binWriter.resolveWriteTarget())
            }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { pidVm.uiState.value.pendingWrite != null }
            runOnIdle { assertEquals(BinWriteOutcome.Success, pidVm.confirmWrite()) }
            val afterDraft = awaitDraft(fixture, car)
            val afterTables = fixture.calibration.readTablesFromBin(afterDraft.binFile, stockMaps.definitions).getOrThrow()
            val afterMaps = SteadyGainMaps.resolve(afterTables, hack5120 = false, spec = spec)
            assertEquals(leftOrig.zAxis.map { it.toList() }, afterMaps.limiters[0].table.second.zAxis.map { it.toList() })
            assertEquals(rightOrig.zAxis.map { it.toList() }, afterMaps.limiters[1].table.second.zAxis.map { it.toList() })
            assertEquals(4.0, assertNotNull(afterMaps.criticalGain()), 0.05)
            assertTrue(afterMaps.hasNonZeroSteadyI())
        }
    }

    @Test
    fun `MED9 XDF offers no oscillation run tick`() {
        val tune = loadTune(
            platform = EcuPlatform.MED9,
            xdfSource = File(PROJECT_ROOT, "binaries/med9/1K0907115S.xdf"),
            binSource = File(PROJECT_ROOT, "binaries/med9/1K0907115S_STOCK.bin"),
            profileResource = "/profiles/MED9_Golf_GTI_2_0_TFSI.mxtprofile.json",
            xdfReady = { it.isNotEmpty() },
            mapsReady = { it.isNotEmpty() }
        )
        val spec = assertNotNull(EcuModules.forPlatform(EcuPlatform.MED9).workflow.oscillationRun)
        val maps = SteadyGainMaps.resolve(tune.mapList, hack5120 = false, spec = spec)
        assertFalse(maps.isComplete, "Public MED9 XDF carries no steady gains or UMDYLDR")
    }

    @Test
    @RequiresPrivateTestData
    fun `MED9 private A2L defines LDRQ0S, LDRQ1ST, and UMDYLDR with 0_05 s sample time`() {
        val a2l = PrivateTestData.file("example/med9/a2l/D915A_N43J050.A2L")
        val defs = A2lParser.parse(a2l).toTableDefinitions()
        val spec = assertNotNull(EcuModules.forPlatform(EcuPlatform.MED9).workflow.oscillationRun)
        assertEquals(0.05, spec.sampleTimeSec)
        val dummyTables = defs.map { d ->
            val rows = maxOf(1, d.zAxis.rowCount)
            val cols = maxOf(1, d.zAxis.columnCount)
            d to Map3d(Array(cols) { it.toDouble() }, Array(rows) { it.toDouble() }, Array(rows) { Array(cols) { 1.0 } })
        }
        val maps = SteadyGainMaps.resolve(dummyTables, hack5120 = false, spec = spec)
        assertTrue(maps.isComplete, "Expected MED9 A2L to define steady gains and UMDYLDR: ${maps.missingReason}")
        val result = assertNotNull(SteadyGains.fromOscillation(criticalGain = 10.0, periodSec = 0.5, sampleTimeSec = spec.sampleTimeSec))
        assertEquals(4.0, result.steadyP, 1e-9)
        assertEquals(0.5, assertNotNull(result.steadyI), 1e-9)
    }

    private fun importLog(fixture: TestCarFixture, revision: Int, file: File): String {
        val openCar = assertNotNull(fixture.openCar)
        return assertIs<ImportResult.Imported>(fixture.logLibrary.import(openCar, revision, listOf(file)).single()).log.id
    }

    private fun chooseLogs(fixture: TestCarFixture, car: DraftTestCar, defaultRevision: Int, ids: Set<String>) {
        fixture.logLibrary.setChoice(car.car.id, LogTool.LDRPID.key, ToolLogChoice(defaultRevision, ids))
        fixture.logLibrary.bumpReload(car.car.id, LogTool.LDRPID.key)
    }

    private fun selectLogs(fixture: TestCarFixture, car: DraftTestCar, revision: Int, files: List<File>) {
        val ids = files.map { file -> importLog(fixture, revision, file) }
        chooseLogs(fixture, car, revision, ids.toSet())
    }

    private fun me7PullLog(dir: File, name: String, duty: Double, actualMbar: Double, requestedMbar: Double): File =
        File(dir, name).apply {
            writeText(buildString {
                appendLine("TimeStamp,TIME,nmot,wdkba,pus_w,ldtvm,pvdks_w,plsol_w,tans,gangi")
                listOf(2500, 3500, 4500).forEachIndexed { row, rpm ->
                    repeat(6) { i ->
                        val t = row * 6 + i
                        appendLine("$t,$t,$rpm,95,1000,$duty,$actualMbar,$requestedMbar,20,3")
                    }
                }
            })
        }

    private fun me7SineLog(dir: File, name: String, freqHz: Double, rateHz: Double, durationSec: Double, ampHpa: Double): File =
        File(dir, name).apply {
            val count = (durationSec * rateHz).toInt()
            writeText(buildString {
                appendLine("TimeStamp,TIME,nmot,wdkba,pus_w,ldtvm,pvdks_w,plsol_w,tans,gangi")
                repeat(count) { i ->
                    val t = i / rateHz
                    val actual = 2400.0 - ampHpa * sin(2.0 * PI * freqHz * t)
                    appendLine(String.format(Locale.ROOT, "%.3f,%.3f,4000,98,1000,60,%.1f,2400.0,20,3", t, t, actual))
                }
            })
        }

    private fun me7RampLog(dir: File, name: String): File =
        File(dir, name).apply {
            writeText(buildString {
                appendLine("TimeStamp,TIME,nmot,wdkba,pus_w,ldtvm,pvdks_w,plsol_w,tans,gangi")
                repeat(40) { i ->
                    val t = i * 0.05
                    appendLine(String.format(Locale.ROOT, "%.3f,%.3f,4000,98,1000,60,%.1f,2400.0,20,3", t, t, 1800.0 + i * 20.0))
                }
            })
        }

    private fun med17BaselineLog(dir: File, name: String): File =
        File(dir, name).apply {
            writeText(buildString {
                appendLine("DS1 firmware:test,MED17")
                appendLine("Time(s),Engine speed(nmot_w) (1/min),Throttle(wdkba) (%),Baro(pu_w) (hPa),WGDC(tvldste_w) (%),Manifold abs press(psrg_w) (hPa),Requested pressure(pvds_w) (hPa),Gear(gangi)")
                listOf(2500, 3500, 4500).forEachIndexed { row, rpm ->
                    repeat(6) { i ->
                        val t = row * 6 + i
                        appendLine("$t,$rpm,98,1013,0,1450,2450,3")
                    }
                }
            })
        }

    private fun med17SineLog(dir: File, name: String): File =
        File(dir, name).apply {
            writeText(buildString {
                appendLine("DS1 firmware:test,MED17")
                appendLine("Time(s),Engine speed(nmot_w) (1/min),Throttle(wdkba) (%),Baro(pu_w) (hPa),WGDC(tvldste_w) (%),Manifold abs press(psrg_w) (hPa),Requested pressure(pvds_w) (hPa),Gear(gangi)")
                repeat(60) { i ->
                    val t = i * 0.05
                    val actual = 2500.0 - 80.0 * sin(2.0 * PI * 2.0 * t)
                    appendLine(String.format(Locale.ROOT, "%.3f,4000,98,1013,60,%.1f,2500.0,3", t, actual))
                }
            })
        }

    private fun ComposeUiTest.awaitDraft(fixture: TestCarFixture, car: DraftTestCar): Draft {
        waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { fixture.drafts.draftOf(car.car) != null }
        return assertNotNull(fixture.drafts.draftOf(car.car))
    }

    private fun ComposeUiTest.capture(state: String) {
        val directory = File(PROJECT_ROOT, "build/reports/ui-verification-screenshots").apply { mkdirs() }
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(directory, "pidgains-1100x800-$state.png"))
    }
}
