package di

import data.model.EcuPlatform
import org.junit.jupiter.api.Test
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CalibrationStatePublicationTest {
    @Test
    fun `saving ME7 injector size keeps the loaded calibration snapshot`() {
        TestCarFixture.unconfined().use { fixture ->
            fixture.openCar(
                family = EcuPlatform.ME7,
                bin = File("example/me7/bin/8D0907551M-0002.bin"),
                xdf = File("example/me7/xdf/8D0907551M-20190711.xdf"),
            )
            val before = fixture.awaitCalibrationState { it.tables.isNotEmpty() }

            fixture.settings.updateHardware { it.copy(injectorCcMin = 550.0) }

            assertEquals(550.0, fixture.settings.hardware.value.injectorCcMin)
            assertTrue(before === fixture.calibration.state.value, "Injector save published a different calibration snapshot")
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `saving the MED17 sensor range keeps the loaded calibration snapshot`() {
        TestCarFixture.unconfined().use { fixture ->
            fixture.openCar(
                family = EcuPlatform.MED17,
                bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin"),
                xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf"),
            )
            val before = fixture.awaitCalibrationState { it.tables.isNotEmpty() }

            fixture.settings.updateHardware { it.copy(pressureSensorsBar = 4) }

            assertEquals(4, fixture.settings.hardware.value.pressureSensorsBar)
            assertTrue(before === fixture.calibration.state.value, "Sensor range save published a different calibration snapshot")
        }
    }
}
