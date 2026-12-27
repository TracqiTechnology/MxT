package replay

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import data.logs.ImportResult
import data.model.EcuPlatform
import data.parser.a2l.A2lParser
import data.project.draft.Draft
import di.rememberLdrpidViewModel
import di.rememberPidGainsViewModel
import domain.math.map.Map3d
import domain.model.pidgains.OscillationDetector
import domain.model.pidgains.SteadyGainMaps
import domain.model.pidgains.SteadyGains
import domain.port.BinWriteOutcome
import domain.port.CarLogLibraryRepository.ToolLogChoice
import ecu.registry.EcuModules
import support.DraftTestCar
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import support.runReplayUiTest
import ui.components.LocalFileChooser
import ui.screens.ldrpid.BoostControlView
import ui.screens.ldrpid.BoostMap
import ui.screens.ldrpid.LdrpidScreen
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.ldrpid.OscillationBandMode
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
                pidVm.uiState.value.hasBaselineRun && pidVm.uiState.value.suggested("LDRQ0DY") != null
            }
            assertTrue(pidVm.uiState.value.isFixedDutyBlocked, "Rev. 1 holds a 0 % run")
            assertFalse(pidVm.uiState.value.canOfferSteadyTick, "Held 0 % run must block the oscillation tick (point 5)")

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
                !pidVm.uiState.value.isFixedDutyBlocked && pidVm.uiState.value.canOfferSteadyTick
            }
            val dynState = pidVm.uiState.value
            assertTrue(dynState.canOfferSteadyTick, "ME7 with baseline, closed loop, and UMDYLDR must offer steady-state tick")
            assertTrue(dynState.isFileOnly("LDRQ1DY"))
            assertNull(dynState.suggested("LDRQ1DY"))
            assertFalse("LDRQ1DY" in dynState.bandMapNames)

            // Dark and light screenshots of dynamic gains at 1100 x 800.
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
                pidVm.uiState.value.holdsOscillationRun && pidVm.uiState.value.oscillationResult is OscillationDetector.Result.Refused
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
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { pidVm.uiState.value.hasBaselineRun }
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
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { pidVm.uiState.value.canOfferSteadyTick }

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

    private fun selectLogs(fixture: TestCarFixture, car: DraftTestCar, revision: Int, files: List<File>) {
        val openCar = assertNotNull(fixture.openCar)
        val ids = files.map { file ->
            assertIs<ImportResult.Imported>(fixture.logLibrary.import(openCar, revision, listOf(file)).single()).log.id
        }
        fixture.logLibrary.setChoice(car.car.id, LogTool.LDRPID.key, ToolLogChoice(revision, ids.toSet()))
        fixture.logLibrary.bumpReload(car.car.id, LogTool.LDRPID.key)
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
