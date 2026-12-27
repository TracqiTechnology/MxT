package ui.screens.configuration

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.model.EcuPlatform
import data.project.CarHardware
import di.FakeCalibrationRepository
import di.LocalMxTKoin
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import kotlinx.coroutines.test.StandardTestDispatcher
import support.TestCarFixture
import ui.theme.MxTTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** A MED17 car keeps a port injector size; its row is there only while the definition can have port injectors. */
@OptIn(ExperimentalTestApi::class)
class PortInjectorRowTest {

    @Test
    fun `a saved port size is hidden once the definition that is read has no port injection, and kept`() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            val fixture = TestCarFixture.unconfined()
            val car = fixture.openCar(family = EcuPlatform.MED17, carName = "RS3").car
            val direct = fakeTableDef("KRKATE", "Direct injector constant", "ms/%", rows = 1, cols = 1, zAddress = 0x100)
            val port = fakeTableDef("KRKATE PFI", "Port injector constant", "ms/%", rows = 1, cols = 1, zAddress = 0x200)
            val constant = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0322)))
            val calibration = FakeCalibrationRepository(CalibrationState())
            val koin = MxTKoin.createApplication(
                listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher()), calibration)),
            )
            var saved = CarHardware(portCcMinAt3Bar = 450.0)
            fun portRows() = onAllNodesWithTag("setup-port-injectors").fetchSemanticsNodes().size
            try {
                setContent {
                    MxTTheme {
                        CompositionLocalProvider(LocalMxTKoin provides koin.koin) {
                            OnTheCarPlate(car, ConfigurationUiState(hardware = saved), onChange = { saved = it(saved) })
                        }
                    }
                }
                waitForIdle()
                assertEquals(1, portRows(), "Nothing is read yet, so the saved size shows")

                calibration.updateState { it.copy(tables = listOf(direct to constant, port to constant)) }
                calibration.assignSlot(CalibrationMapSlot.KRKTE_PFI, port to constant)
                waitForIdle()
                assertEquals(1, portRows(), "A definition with port injectors")

                calibration.assignSlot(CalibrationMapSlot.KRKTE_PFI, null)
                calibration.updateState { it.copy(tables = listOf(direct to constant)) }
                waitForIdle()
                assertEquals(0, portRows(), "A direct-only definition has no port injector")
                assertEquals(450.0, saved.portCcMinAt3Bar)
            } finally {
                koin.close()
                fixture.close()
            }
        }
}
