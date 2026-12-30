package ui.screens.torquetiming

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.FakeSharedAxisWorkspace
import di.MxTKoin
import di.ProvideCarScope
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.model.kfzw.KfzwKnockOverlay
import domain.model.simulator.plant.EngineLogSample
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import ecu.registry.EcuModules
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.runDesktopComposeUiTest
import ui.theme.MxTTheme
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class TorqueTimingKnockAndUiTest {

    @Test
    fun `ds1 knock partitions logged mapSwitch and ethanolPct cleanly`() {
        val policy = EcuModules.forPlatform(EcuPlatform.MED17).writeTargetPolicy
        val load = arrayOf(20.0, 100.0, 200.0)
        val rpm = arrayOf(2000.0, 5000.0)
        fun slot(fuel: String, z: Int) = "Ignition GDI ex cam control/std valve lift (MAIN) $fuel".let { name ->
            fakeTableDef(name, name, "deg", rows = 2, cols = 3, zAddress = z) to Map3d(load, rpm, Array(2) { Array(3) { 15.0 } })
        }
        val tables = listOf(slot("Gasoline 0", 0x100), slot("Gasoline 2", 0x200), slot("Ethanol 0", 0x300), slot("Ethanol 2", 0x400))
        val petrol = EngineLogSample(timeSec = 0.0, rpm = 5000.0, throttlePct = 100.0, actualLoadPct = 200.0, maxKnockRetardDeg = 3.0, mapSwitch = 0, ethanolPct = 10.0, ignitionBlendPct = 0.0)
        val ethanol = EngineLogSample(timeSec = 0.1, rpm = 5000.0, throttlePct = 100.0, actualLoadPct = 200.0, maxKnockRetardDeg = 1.5, mapSwitch = 2, ethanolPct = 85.0, ignitionBlendPct = 100.0)

        val targeted = KfzwKnockOverlay.partitionDs1KnockTargets(policy, tables, listOf(petrol, ethanol))

        assertEquals(
            listOf("Gasoline 0" to listOf(petrol), "Ethanol 2" to listOf(ethanol)),
            targeted.map { it.first.first.tableName.substringAfter("(MAIN) ") to it.second },
            "each switch's knock goes to the table of the fuel it was logged on, and to no other",
        )
    }

    @Test
    fun `stale knock generation and scope close do not mutate state`(@TempDir tmp: File) = runTest {
        val bin = File(tmp, "r1.bin").apply { writeBytes(ByteArray(64)) }
        val kfzw = fakeTableDef("KFZW", "KFZW", "deg", rows = 2, cols = 3, zAddress = 0x120) to
            Map3d(arrayOf(50.0, 100.0, 150.0), arrayOf(2000.0, 5000.0), Array(2) { Array(3) { 15.0 } })
        val kfmiop = fakeTableDef("KFMIOP", "KFMIOP", "%", rows = 2, cols = 3, zAddress = 0x220) to
            Map3d(arrayOf(50.0, 100.0, 150.0), arrayOf(2000.0, 5000.0), Array(2) { Array(3) { 50.0 } })
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(kfzw, kfmiop), tableDefinitions = listOf(kfzw.first, kfmiop.first), binFile = bin, mapSource = bin))
        cal.assignSlot(CalibrationMapSlot.KFZW, kfzw)
        cal.assignSlot(CalibrationMapSlot.KFMIOP, kfmiop)
        val logs = FakeLogSessionRepository()
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, FakeBinWriteGateway(WriteTarget.ToDraft(Draft("c", 1, 0, bin, Instant.EPOCH))), sharedAxes = FakeSharedAxisWorkspace(), logsFactory = { logs }))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "knock-stale")
            val ttVm = scope.get<TorqueTimingViewModel> { parametersOf(ctx) }
            val gate = CompletableDeferred<Unit>()
            logs.suspendGate = gate
            ttVm.kfzw!!.refreshKnockOverlay(listOf(File("pull1.csv")))
            testScheduler.runCurrent()
            scope.close()
            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(false, ttVm.kfzw!!.uiState.value.knockIsRead)
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `missing map empty state and narrow 1100 viewport dark and light render cleanly`(@TempDir tmp: File) {
        val bin = File("example/motronic/06A906018CG.bin").copyTo(File(tmp, "r1.bin"))
        val definitions = File("example/motronic/06A906018CG.xdf").inputStream().use { XdfParser.parseToList(it).second }
        val tables = bin.inputStream().use { BinParser.parseToList(it, definitions) }
        assertEquals(listOf("MLHFM"), tables.map { it.first.tableName })
        val cal = FakeCalibrationRepository(CalibrationState(tables = tables, tableDefinitions = definitions, binFile = bin, mapSource = bin))
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(Draft("c", 1, 0, bin, Instant.EPOCH)))
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(kotlinx.coroutines.Dispatchers.Unconfined), cal, writer, sharedAxes = FakeSharedAxisWorkspace()))
        )
        try {
            for (dark in listOf(true, false)) {
                runDesktopComposeUiTest(width = 1100, height = 800) {
                    setContent {
                        MxTTheme(darkTheme = dark) {
                            androidx.compose.runtime.CompositionLocalProvider(
                                di.LocalMxTKoin provides koinApp.koin
                            ) {
                                ProvideCarScope(CarContext.forPlatform(EcuPlatform.MOTRONIC), "ui-$dark") {
                                    TorqueTimingScreen(navState = null, initialPill = TorqueTimingPill.KFMIOP)
                                }
                            }
                        }
                    }
                    onNodeWithTag("torque-timing-page").assertIsDisplayed()
                    onNodeWithText("KFMDOPT is not in this definition").assertIsDisplayed()
                    onNodeWithText("Open Setup").assertIsDisplayed()
                    onNodeWithTag("torque-timing-mode-charts").assertDoesNotExist()
                    onNodeWithTag("torque-timing-pill-kfzwop").performClick()
                    onNodeWithText("KFZWOPT is not in this definition").assertIsDisplayed()
                }
            }
        } finally {
            koinApp.close()
        }
    }
}
