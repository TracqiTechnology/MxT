package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import data.model.EcuPlatform
import data.project.CarContext
import di.ProvideCarScope
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import support.runReplayUiTest
import ui.screens.simulator.SimulatorScreen
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@Tag("private-a2l")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class SimulatorStockDefinitionReplayTest {
    @Test
    fun `a native MED17 definition does not expose DS1 bank or slot controls`(@TempDir temp: File) {
        val stock = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin").copyTo(File(temp, "stock.bin"))
        val a2l = PrivateTestData.file("technical/vag/a2l/med17/D17162A01C000_MY17I0.a2l").copyTo(File(temp, "stock.a2l"))
        TestCarFixture().use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.MED17, bin = stock, a2l = a2l)
            val context = CarContext.forCar(opened.car)
            runReplayUiTest(size = Size(1440f, 1050f), testTimeout = 2.minutes) {
                setContent {
                    MxTTheme { fixture.ProvideKoin { ProvideCarScope(context, "native-med17-sim") { SimulatorScreen() } } }
                }
                waitForIdle()
                onNodeWithTag("sim-kpi-boost").assertExists()
                for (bank in listOf("ethanol", "gasoline")) {
                    assertTrue(onAllNodesWithTag("sim-ds1-bank-$bank", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
                }
                for (slot in 0..9) {
                    assertTrue(onAllNodesWithTag("sim-ds1-slot-$slot", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
                }
            }
        }
    }
}
