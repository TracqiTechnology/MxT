package ui.screens.ldrpid

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.project.CarContext
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.MxTKoin
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import ecu.api.EcuLogAdapter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import di.TestDispatcherProvider
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #316: a log load that is still running when the car's BIN or definition changes must not put its tables on the
 * page. Both BINs hold the same KFLDRL and KFLDIMX here, so nothing about the two maps gives the switch away.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LdrpidBinSwitchRaceTest {

    @Test
    fun `a load started on one BIN does not land on the next one`(@TempDir tmp: File) = runTest {
        race(tmp) { cal, directory ->
            val other = File(directory, "4Z7907551R.bin").apply { writeBytes(ByteArray(64)) }
            cal.updateState { it.copy(binFile = other, mapSource = other) }
        }
    }

    @Test
    fun `a load started under one definition does not land under the next one`(@TempDir tmp: File) = runTest {
        race(tmp) { cal, directory ->
            cal.updateState { it.copy(xdfSource = File(directory, "8D0907551M-other.xdf")) }
        }
    }

    private fun TestScope.race(tmp: File, switch: (FakeCalibrationRepository, File) -> Unit) {
        val bin = File(tmp, "8D0907551M.bin").apply { writeBytes(ByteArray(64)) }
        val drlDef = fakeTableDef("KFLDRL", "KFLDRL", "%", rows = 1, cols = 3, xUnit = "%", yUnit = "1/min")
        val drl = Map3d(arrayOf(20.0, 50.0, 80.0), arrayOf(4000.0), arrayOf(arrayOf(20.0, 50.0, 80.0)))
        val imxDef = fakeTableDef("KFLDIMX", "KFLDIMX", "%", rows = 1, cols = 3, xUnit = "mbar", yUnit = "1/min")
        val imx = Map3d(arrayOf(400.0, 800.0, 1200.0), arrayOf(4000.0), arrayOf(arrayOf(30.0, 55.0, 80.0)))
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(drlDef to drl, imxDef to imx),
                tableDefinitions = listOf(drlDef, imxDef),
                binFile = bin,
                mapSource = bin,
                xdfSource = File(tmp, "8D0907551M.xdf")
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
        cal.assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)

        val logs = FakeLogSessionRepository().apply {
            nextLdrpidLogs = EcuLogAdapter.ParsedLdrpidLogs(
                me7FormatValues = mapOf(
                    Header.TIME_STAMP_COLUMN_HEADER to listOf(0.0, 0.1, 0.2),
                    Header.RPM_COLUMN_HEADER to List(3) { 4000.0 },
                    Header.THROTTLE_PLATE_ANGLE_HEADER to List(3) { 99.5 },
                    Header.WASTEGATE_DUTY_CYCLE_HEADER to listOf(20.0, 50.0, 80.0),
                    Header.BAROMETRIC_PRESSURE_HEADER to List(3) { 990.0 },
                    Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(1390.0, 1880.0, 2310.0),
                    Header.REQUESTED_PRESSURE_HEADER to List(3) { 2200.0 }
                )
            )
        }
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, logsFactory = { logs }))
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "ldrpid-316")
            val vm = scope.get<LdrpidViewModel> { parametersOf(context) }

            val first = CompletableDeferred<Unit>()
            logs.suspendGate = first
            vm.onToolLogsChanged("rev0:wot.csv", listOf(File(tmp, "wot.csv")), "1 log from Rev. 0", hasLogs = true)
            runCurrent()
            assertEquals(1, logs.ldrpidParseCalls, "the first load must be in flight")

            val second = CompletableDeferred<Unit>()
            logs.suspendGate = second
            switch(cal, tmp)
            runCurrent()
            first.complete(Unit)
            advanceUntilIdle()

            assertNull(vm.uiState.value.nonLinearMap, "the load of the BIN that is gone put its tables on the page")
            assertEquals(2, logs.ldrpidParseCalls, "the logs must be read again for what is open now")
            assertTrue(vm.uiState.value.showProgress, "the second load is still running")

            second.complete(Unit)
            advanceUntilIdle()
            assertNotNull(vm.uiState.value.nonLinearMap, "the second load must land")

            vm.close()
            scope.close()
        } finally {
            koin.close()
        }
    }
}
