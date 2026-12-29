package ui.screens.dualinjection

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import di.rememberDualInjectionViewModel
import domain.port.CalibrationMapSlot
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import support.runDesktopComposeUiTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The direct-injector constant against the stock BINs: the stock injector's flow is typed at the 100 bar the
 * ECU's KRKATE is calibrated at, and Bosch's stock BINs used 0.755 g/cc test fuel while new cars default to 0.7135 g/cc.
 */
@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
class Med17StockDirectInjectorTest {

    @Test
    fun `typing the stock 404E injector with Bosch test fuel gives the KRKATE in the file`() =
        assertStockInjector("404E", flowCcPerMin = "1077")

    @Test
    fun `typing the stock 404H injector with Bosch test fuel gives the KRKATE in the file`() =
        assertStockInjector("404H", flowCcPerMin = "1333")

    @Test
    fun `a typed size is taken at 100 bar and no ECU reference pressure or preset picker is shown`() = onDirectView("404E") { viewModel ->
        onNodeWithTag("med17-injector-flow").performTextReplacement("1700")
        waitForIdle()

        onAllNodesWithTag("med17-injector-ref-pressure").assertCountEquals(0)
        onAllNodesWithTag("med17-injector-preset").assertCountEquals(0)
        onAllNodesWithTag("med17-fuel-preset").assertCountEquals(0)
        onAllNodesWithTag("med17-engine-preset").assertCountEquals(0)
        onAllNodesWithTag("med17-injector-adjustments").assertCountEquals(0)

        // 1.2929 * (2.48 / 5) / (100 * 1.6667e-5 * 14.7 * 1700 * 0.7135) = 0.021579 ms/%
        val e0 = assertNotNull(viewModel().uiState.value.direct.result).krkteE0MsPerPct
        assertTrue(abs(e0 - 0.021579) < 1e-5, "1700 cc/min rated at 100 bar with 0.7135 g/cc must give 0.021579 ms/%, got $e0")
    }

    private fun assertStockInjector(variant: String, flowCcPerMin: String) =
        onDirectView(variant) { viewModel ->
            // Stock Bosch calibration used 0.755 g/cc test fuel; typing 0.755 must match the stock BIN word.
            onNodeWithTag("med17-e0-density").performTextReplacement("0.755")
            onNodeWithTag("med17-injector-flow").performTextReplacement(flowCcPerMin)
            waitForIdle()

            val inFile = assertNotNull(fixtureMapValue, "KRKATE of the direct injectors in the stock $variant BIN")
            val offered = assertNotNull(viewModel().uiState.value.direct.result).krkteE0MsPerPct
            assertTrue(
                abs(offered - inFile) / inFile < 0.005,
                "stock $variant: the BIN holds $inFile ms/%, typing $flowCcPerMin cc/min at 0.755 g/cc gives $offered",
            )
        }

    private var fixtureMapValue: Double? = null

    private fun onDirectView(
        variant: String,
        block: androidx.compose.ui.test.ComposeUiTest.(viewModel: () -> DualInjectionViewModel) -> Unit,
    ) {
        val fixture = TestCarFixture.unconfined()
        try {
            fixture.openCar(
                family = EcuPlatform.MED17,
                bin = PrivateTestData.file("example/med17/$variant/MED17_1_62_STOCK.bin"),
                xdf = PrivateTestData.file("example/med17/$variant/${variant}_normal.xdf"),
                openDraft = true,
            )
            fixture.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json")
            fixtureMapValue = fixture.findMap(CalibrationMapSlot.KRKTE_GDI)?.second?.zAxis?.firstOrNull()?.firstOrNull()

            runDesktopComposeUiTest(width = 1280, height = 900) {
                var captured: DualInjectionViewModel? = null
                setContent {
                    fixture.ProvideKoin {
                        val vm = rememberDualInjectionViewModel()
                        captured = vm
                        Med17InjectorsScreen(initialView = Med17InjectorsView.DIRECT_INJECTOR, viewModel = vm)
                    }
                }
                waitForIdle()
                block { assertNotNull(captured) }
            }
        } finally {
            fixture.close()
        }
    }
}
