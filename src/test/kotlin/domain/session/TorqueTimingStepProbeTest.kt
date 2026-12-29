package domain.session

import data.project.CarContext
import di.MxTKoin
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot.KFMIOP
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.MAP_SENSOR
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.TORQUE_TIMING
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import replay.RawXdf
import replay.SweepOracles
import support.RealWiringTestBase.Companion.ME7_PROFILE
import support.TestCarFixture
import ui.components.MapCellCommit
import ui.screens.me7maps.Me7ProtectionViewModel
import ui.screens.torquetiming.TorqueTimingViewModel
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TorqueTimingStepProbeTest {
    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val raw by lazy { RawXdf(xdf) }
    private val iop get() = raw.tables.single { it.name == "KFMIOP" }
    private val monitor get() = raw.tables.single { it.name == "KFMI_UM" }

    @Test
    fun `sensor change waits before and after Air Model writes until Torque and Timing writes`(@TempDir tmp: File) =
        withCar(tmp) { fixture, draft ->
            withPage(fixture) { session, flow, vm, sensor ->
                val original = draft.readBytes()
                vm.requestWrite()
                assertNull(vm.uiState.value.pendingWrite, "an empty hardware range and legacy 2550 setting leave the file unchanged")
                assertNotEquals(StepStatus.READY, flow.state.await { it.settled }.status(TORQUE_TIMING))
                assertContentEquals(original, draft.readBytes())

                sensor.updateRange("2500")
                vm.uiState.await { it.kfmiopState.desiredMaxMapPressure == "2500" }
                assertFalse(vm.uiState.value.batchSummary.canWrite)
                assertContentEquals(original, draft.readBytes())

                sensor.updateRange("3000")
                val pending = flow.state.await { it.settled && it.status(TORQUE_TIMING) == StepStatus.READY }
                assertEquals(StepStatus.READY, pending.status(MAP_SENSOR))
                val offered = vm.uiState.await { it.batchSummary.canWrite }
                assertTrue(offered.batchSummary.labels.containsAll(listOf("KFMIOP", "KFMIRL", "MDNORM", "KFMDS", "KFMI_UM")), offered.batchSummary.labels.toString())
                assertNotNull(offered.kfmiUmPreview)

                val beforeSensor = fixture.calibration.state.value.readCommit
                sensor.requestMapSensorWrite(session.binWriter.resolveWriteTarget())
                assertEquals(BinWriteOutcome.Success, sensor.confirmWrite())
                fixture.awaitCalibrationState { it.readCommit > beforeSensor && !it.isRereadPending && !it.isReading }
                val sensorWritten = draft.readBytes()
                assertChangedOnly(original, sensorWritten, setOf("DSLGRAD", "DSLOFS"))
                assertEquals(StepStatus.READY, flow.state.await {
                    it.settled && it.status(MAP_SENSOR) != StepStatus.READY
                }.status(TORQUE_TIMING))

                val beforeTorque = fixture.calibration.state.value.readCommit
                vm.requestWrite()
                val question = assertNotNull(vm.uiState.value.pendingWrite)
                val writtenNames = question.plan.buildBatch().map { it.first.tableName }.toSet()
                assertTrue(writtenNames.containsAll(setOf("KFMIOP", "KFMDS", "MDNORM", "KFMI_UM", "KFZWOP", "KFZWOP2")), writtenNames.toString())
                assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
                fixture.awaitCalibrationState { it.readCommit > beforeTorque && !it.isRereadPending && !it.isReading }
                val written = draft.readBytes()
                assertChangedOnly(sensorWritten, written, writtenNames)
                assertNotEquals(iop.otherAxis(original).values(original), iop.otherAxis(written).values(written))
                assertEquals(iop.otherAxis(written).values(written).flatten().last(), monitor.otherAxis(written).values(written).flatten().last(), 0.1)
                flow.state.await { it.settled && it.status(TORQUE_TIMING) != StepStatus.READY }
                assertFalse(vm.uiState.value.batchSummary.canWrite)
            }

            reopen(fixture, draft)
            withPage(fixture) { _, flow, vm, _ ->
                assertNotEquals(StepStatus.READY, flow.state.await { it.settled }.status(TORQUE_TIMING))
                assertFalse(vm.uiState.value.batchSummary.canWrite)
            }
        }

    @Test
    fun `hand editing the peak torque cell pins the file sensor scale across reopening`(@TempDir tmp: File) =
        withCar(tmp) { fixture, draft ->
            val original = draft.readBytes()
            val peakRow = iop.z.values(original).indices.maxBy { iop.z.values(original)[it].max() }
            val peakCol = iop.z.values(original)[peakRow].indices.maxBy { iop.z.values(original)[peakRow][it] }
            val peak = iop.z.value(234.0)
            withPage(fixture) { _, _, vm, sensor ->
                sensor.updateRange("2500")
                val page = assertNotNull(vm.kfmiop)
                page.commitKfmiopCells(listOf(MapCellCommit(peakRow, peakCol, peak)))
                assertEquals(1, page.uiState.value.kfmiopEdits?.count)

                vm.requestWrite()
                assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
                assertEquals(234L, iop.z.raw(draft.readBytes(), peakRow, peakCol))
            }
            val written = draft.readBytes()
            assertEquals(iop.otherAxis(original).values(original), iop.otherAxis(written).values(written))
            assertEquals(listOf(2500.0), fixture.settings.hardware.value.fileMapSensorRangeByKfmiop.values.toList())
            reopen(fixture, draft)
            withPage(fixture) { _, flow, vm, _ ->
                assertNotEquals(StepStatus.READY, flow.state.await { it.settled }.status(TORQUE_TIMING))
                val state = vm.uiState.value
                assertFalse(state.batchSummary.canWrite)
                assertEquals(peak, state.kfmiopState.writableKfmiop?.zAxis?.get(peakRow)?.get(peakCol))
                assertContentEquals(written, draft.readBytes())
            }
        }

    @Test
    fun `an unknown original sensor uses the file transfer line to recognize its range`(@TempDir tmp: File) =
        withCar(tmp, change = { bytes ->
            // 600 hPa/V, zero offset: the file reports 2700 to 3000 mbar at 4.5 to 5 V.
            bytes[0x13DEC] = 0
            bytes[0x13DED] = 0x96.toByte()
            bytes[0x13DEE] = 0
            bytes[0x13DEF] = 0
        }) { fixture, draft ->
            val before = draft.readBytes()
            withPage(fixture) { _, flow, vm, sensor ->
                // No preset is involved, so Air Model leaves the file's line in effect.
                sensor.updateRange("2800")
                vm.uiState.await { it.kfmiopState.desiredMaxMapPressure == "2800" }
                assertFalse(vm.uiState.value.batchSummary.canWrite)
                assertNotEquals(StepStatus.READY, flow.state.await { it.settled }.status(TORQUE_TIMING))

                sensor.updateRange("3200")
                flow.state.await { it.settled && it.status(TORQUE_TIMING) == StepStatus.READY }
                assertTrue(vm.uiState.await { it.batchSummary.canWrite }.kfmiopState.mapSensorPending)
                assertContentEquals(before, draft.readBytes())
            }
        }

    @Test
    fun `a file with lagging KFMI UM offers just the monitor write`(@TempDir tmp: File) =
        withCar(tmp, change = { bytes -> monitor.z.bytes!!.forEach { bytes[it] = 220.toByte() } }) { fixture, draft ->
            withPage(fixture) { _, flow, vm, _ ->
                assertEquals(StepStatus.READY, flow.state.await { it.settled }.status(TORQUE_TIMING))
                val before = draft.readBytes()
                val shown = vm.uiState.value
                assertNull(shown.kfmiopState.kfmiopWrite)
                assertEquals(listOf("KFMI_UM"), shown.batchSummary.labels)
                assertFalse(shown.includeTorqueMonitor)
                assertNotNull(shown.kfmiUmPreview)
                vm.requestWrite()
                assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
                val after = draft.readBytes()
                assertChangedOnly(before, after, setOf("KFMI_UM"))
                monitor.assertFollows(iop, before, after, "monitor-only write")
            }
        }

    private fun withCar(tmp: File, change: (ByteArray) -> Unit = {}, block: (TestCarFixture, File) -> Unit) {
        val path = File(tmp, "551M.bin").apply {
            writeBytes(File("example/me7/bin/8D0907551M-0002.bin").readBytes().also(change))
        }
        TestCarFixture.unconfined().use { fixture ->
            val opened = fixture.openCar(bin = path, xdf = xdf, openDraft = true)
            fixture.applyBundledProfile(ME7_PROFILE)
            fixture.awaitCalibrationState { it.binLoaded && fixture.findMap(KFMIOP) != null }
            block(fixture, checkNotNull(opened.draft).binFile)
        }
    }

    private fun reopen(fixture: TestCarFixture, draft: File) {
        val id = checkNotNull(fixture.openCar).id
        fixture.controller.closeCar()
        fixture.controller.openCar(id)
        fixture.awaitCalibrationState { it.mapSource == draft && it.tables.isNotEmpty() && fixture.findMap(KFMIOP) != null }
    }

    private fun withPage(fixture: TestCarFixture, block: (CarSession, CarFlowService, TorqueTimingViewModel, Me7ProtectionViewModel) -> Unit) {
        val context = CarContext.forCar(checkNotNull(fixture.openCar))
        val (scope, session) = MxTKoin.openCarScope(fixture.koin, context)
        try {
            val vm = scope.get<TorqueTimingViewModel> { parametersOf(context) }
            val sensor = scope.get<Me7ProtectionViewModel> { parametersOf(context) }
            val flow = scope.get<CarFlowService>()
            flow.start()
            block(session, flow, vm, sensor)
        } finally {
            scope.close()
        }
    }

    private fun <T> StateFlow<T>.await(predicate: (T) -> Boolean): T = runBlocking { withTimeout(30_000) { first { predicate(it) } } }

    private fun assertChangedOnly(before: ByteArray, after: ByteArray, maps: Set<String>) {
        val addresses = raw.tables.filter { it.name in maps }.flatMap { listOfNotNull(it.x?.bytes, it.y?.bytes, it.z.bytes) }
        val offsets = SweepOracles.nonChecksumChangedOffsets(before, after)
        assertTrue(offsets.isNotEmpty())
        assertTrue(offsets.all { address -> addresses.any { address in it } }, "A byte outside the proposed maps changed")
    }
}
