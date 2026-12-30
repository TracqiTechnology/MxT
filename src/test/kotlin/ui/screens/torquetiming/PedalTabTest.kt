package ui.screens.torquetiming

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import data.model.EcuPlatform
import data.project.Car
import data.project.CarContext
import di.MxTKoin
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import domain.session.CarFlowService
import domain.session.StepStatus
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.TORQUE_TIMING
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import replay.BinPair
import replay.BinSweepPairs
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runDesktopComposeUiTest
import support.TestCarFixture
import ui.screens.torquetiming.pedal.PedalViewModel
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Where the Pedal pill shows, what its page holds, and that the step stays quiet until something is written. */
@OptIn(ExperimentalTestApi::class)
class PedalTabTest {
    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val bin = File("example/me7/bin/8D0907551M-0002.bin")

    /** The ME7 definitions under this folder are private test data; the BINs they open are public. */
    private val privateMe7 = "example/me7/s4/"
    private val me7Examples = BinSweepPairs.all.filter { it.platform == "ME7" && it.binPath.startsWith("example/") }

    private fun <T> onCar(
        family: EcuPlatform,
        definition: File,
        source: File,
        dir: File,
        block: (TestCarFixture, TorqueTimingViewModel, PedalViewModel, CarFlowService) -> T,
    ): T = TestCarFixture.unconfined().use { fixture ->
        dir.mkdirs()
        val copy = source.copyTo(File(dir, "source.bin"))
        val kp = definition.extension.equals("kp", ignoreCase = true)
        fixture.openCar(
            family, bin = copy, xdf = definition.takeIf { !kp }, kp = definition.takeIf { kp },
            openDraft = true, profileName = Car.NO_PROFILE,
        )
        val context = CarContext.forCar(checkNotNull(fixture.openCar))
        val (scope, _) = MxTKoin.openCarScope(fixture.koin, context)
        try {
            val flow = scope.get<CarFlowService>()
            flow.start()
            block(
                fixture,
                scope.get<TorqueTimingViewModel> { parametersOf(context) },
                scope.get<PedalViewModel> { parametersOf(context) },
                flow,
            )
        } finally {
            scope.close()
        }
    }

    private fun pills(vm: TorqueTimingViewModel) = vm.uiState.value.visibleLeadingPills

    private fun CarFlowService.settled(until: StepStatus? = null) = runBlocking {
        withTimeout(30_000) { state.first { it.settled && (until == null || it.status(TORQUE_TIMING) == until) }.status(TORQUE_TIMING) }
    }

    private fun assertPedalPill(vm: TorqueTimingViewModel) {
        val pills = pills(vm)
        val pedal = pills.indexOf(TorqueTimingPill.PEDAL)
        assertTrue(pedal >= 0, "$pills")
        assertEquals(TorqueTimingPill.KNOCK, pills.getOrNull(pedal + 1), "$pills")
        assertTrue(pills.indexOf(TorqueTimingPill.KFZWOP) < pedal, "$pills")
    }

    @Test
    fun `the M-box has a Pedal pill before Knock with its page and band`(@TempDir dir: File) =
        onCar(EcuPlatform.ME7, xdf, bin, dir) { fixture, vm, _, _ ->
            assertPedalPill(vm)
            runDesktopComposeUiTest(width = 1440, height = 900) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme {
                            di.ProvideCarScope(CarContext.forCar(checkNotNull(fixture.openCar)), "pedal-ui") {
                                TorqueTimingScreen(navState = null, initialPill = TorqueTimingPill.PEDAL)
                            }
                        }
                    }
                }
                waitUntil(timeoutMillis = 20_000) { onAllNodes(hasTestTag("pedal-view")).fetchSemanticsNodes().isNotEmpty() }
                for (tag in listOf("pedal-knobs", "pedal-line-chart", "pedal-table-0", "pedal-write-band")) {
                    onNodeWithTag(tag).assertExists()
                }
                onNodeWithTag("pedal-write-band").assertIsDisplayed()
            }
        }

    /** Opens every one of [pairs], definition and BIN from [file], and returns how many of them hold KFPED. */
    private fun assertOpenUntouched(pairs: List<BinPair>, dir: File, file: (String) -> File): Int {
        var held = 0
        for ((index, pair) in pairs.withIndex()) {
            onCar(EcuPlatform.ME7, file(pair.xdfPath), file(pair.binPath), File(dir, "case-$index")) { _, vm, pedal, _ ->
                if (TorqueTimingPill.PEDAL !in pills(vm)) return@onCar
                held++
                val state = pedal.uiState.value
                assertEquals(emptyList(), state.notices, pair.label)
                assertTrue(!state.tickOffered && !state.canWrite && !state.edited, pair.label)
                assertTrue(state.maps.single().changed.isEmpty(), pair.label)
            }
        }
        return held
    }

    @Test
    fun `every public ME7 file opens Pedal with no count, no tick and nothing to write`(@TempDir dir: File) {
        val pairs = me7Examples.filterNot { it.xdfPath.startsWith(privateMe7) }
        val held = assertOpenUntouched(pairs, dir) { path ->
            File(path).also { assertTrue(it.isFile, "$it is missing") }
        }
        assertTrue(held >= 8, "only $held of ${pairs.size} hold KFPED")
    }

    @Test
    @RequiresPrivateTestData
    fun `every private ME7 definition opens Pedal with no count, no tick and nothing to write`(@TempDir dir: File) {
        val pairs = me7Examples.filter { it.xdfPath.startsWith(privateMe7) }
        val held = assertOpenUntouched(pairs, dir, PrivateTestData::file)
        assertTrue(held >= 2, "only $held of ${pairs.size} hold KFPED")
    }

    @Test
    fun `a pedal table counts its cells typed by hand and takes them back`(@TempDir dir: File) =
        onCar(EcuPlatform.ME7, xdf, bin, dir) { fixture, _, pedal, _ ->
            runDesktopComposeUiTest(width = 1440, height = 900) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme {
                            di.ProvideCarScope(CarContext.forCar(checkNotNull(fixture.openCar)), "pedal-typed") {
                                TorqueTimingScreen(navState = null, initialPill = TorqueTimingPill.PEDAL, pedalViewModel = pedal)
                            }
                        }
                    }
                }
                waitUntil(timeoutMillis = 20_000) { onAllNodes(hasTestTag("pedal-view")).fetchSemanticsNodes().isNotEmpty() }
                onNodeWithTag("pedal-map-0-by-hand").assertDoesNotExist()
                val opened = pedal.uiState.value.maps.single()
                val address = opened.definition.zAxis.address
                fun cell(value: Double) = Map3d(opened.shown).also { it.zAxis[9][7] = value }

                pedal.editMap(address, cell(opened.shown.zAxis[9][7] - 6.0))
                waitForIdle()
                onNodeWithTag("pedal-map-0-by-hand").assertTextEquals("1 by hand")
                onNodeWithTag("pedal-map-0-reset").performScrollTo().performClick()
                waitForIdle()
                onNodeWithTag("pedal-map-0-by-hand").assertDoesNotExist()
                assertTrue(!pedal.uiState.value.canWrite && !pedal.uiState.value.edited)

                // Typed back to what it was, a cell is not counted.
                pedal.editMap(address, cell(opened.shown.zAxis[9][7] - 6.0))
                pedal.editMap(address, cell(opened.shown.zAxis[9][7]))
                waitForIdle()
                onNodeWithTag("pedal-map-0-by-hand").assertDoesNotExist()
            }
        }

    @Test
    fun `typing leaves the step dark and a written pedal map shows it done`(@TempDir dir: File) =
        onCar(EcuPlatform.ME7, xdf, bin, dir) { fixture, _, pedal, flow ->
            val before = flow.settled()
            val knob = pedal.uiState.value.boostFrom.first()
            pedal.setBoostFrom(knob.rpm, (knob.value * 0.6).toString())
            assertTrue(pedal.uiState.value.canWrite)
            assertEquals(before, flow.settled())
            assertEquals(StepStatus.NONE, before)

            val read = fixture.calibration.state.value.readCommit
            pedal.requestWrite(fixture.koin.get<BinWriteGateway>().writeTargetFlow.value)
            assertEquals(BinWriteOutcome.Success, pedal.confirmWrite())
            fixture.awaitCalibrationState { it.readCommit > read && !it.isRereadPending }
            assertEquals(StepStatus.DONE, flow.settled(StepStatus.DONE))
        }

    @Test
    fun `a MED9 definition gets no Pedal pill`(@TempDir dir: File) =
        onCar(EcuPlatform.MED9, File("example/med9/1K090711S.xdf"), File("example/med9/MED9_STOCK.bin"), dir) { _, vm, _, _ ->
            assertTrue(pills(vm).isNotEmpty())
            assertTrue(TorqueTimingPill.PEDAL !in pills(vm), "${pills(vm)}")
        }

    @Test
    @RequiresPrivateTestData
    fun `a MED17 definition that holds driver pedal maps has the pill`(@TempDir dir: File) {
        val pair = BinSweepPairs.all.first { it.platform == "MED17" && it.quick }
        val definition = PrivateTestData.file(pair.xdfPath).copyTo(File(dir, "definition.xdf"))
        onCar(EcuPlatform.MED17, definition, PrivateTestData.file(pair.binPath), File(dir, "car")) { _, vm, _, _ ->
            assertPedalPill(vm)
        }
    }
}
