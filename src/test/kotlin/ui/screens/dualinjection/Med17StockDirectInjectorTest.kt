package ui.screens.dualinjection

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.model.EcuPlatform
import di.rememberDualInjectionViewModel
import domain.model.presets.InjectorPreset
import domain.model.presets.InjectorPresets
import domain.port.CalibrationMapSlot
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The direct-injector constant against the stock BINs: the stock injector's flow is its flow at the 100 bar the
 * ECU's KRKATE is calibrated at, so picking it must give the constant the file already holds.
 */
@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
class Med17StockDirectInjectorTest {

    @Test
    fun `picking the stock 404E injector gives the KRKATE in the file`() =
        assertStockInjector("404E", InjectorPresets.DAZA_GDI)

    @Test
    fun `picking the stock 404H injector gives the KRKATE in the file`() =
        assertStockInjector("404H", InjectorPresets.DNWA_GDI)

    @Test
    fun `a typed size is taken at 100 bar and no ECU reference pressure is asked for`() = onDirectView("404E") { viewModel ->
        onNodeWithTag("med17-injector-flow").performTextReplacement("1700")
        waitForIdle()

        onAllNodesWithTag("med17-injector-ref-pressure").assertCountEquals(0)
        val e0 = assertNotNull(viewModel().uiState.value.direct.result).krkteE0MsPerPct
        assertTrue(abs(e0 - 0.020393) < 1e-5, "1700 cc/min rated at 100 bar must give 0.020393 ms/%, got $e0")
    }

    private fun assertStockInjector(variant: String, preset: InjectorPreset) =
        onDirectView(variant) { viewModel ->
            onNodeWithTag("med17-injector-preset").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText(preset.name, substring = true).performClick()
            waitForIdle()

            val inFile = assertNotNull(fixtureMapValue, "KRKATE of the direct injectors in the stock $variant BIN")
            val offered = assertNotNull(viewModel().uiState.value.direct.result).krkteE0MsPerPct
            assertTrue(
                abs(offered - inFile) / inFile < 0.005,
                "stock $variant: the BIN holds $inFile ms/%, picking ${preset.name} gives $offered",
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
