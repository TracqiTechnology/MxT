package ui.screens.dualinjection

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.model.EcuPlatform
import data.project.CarContext
import di.ProvideCarScope
import di.rememberDualInjectionViewModel
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.GatedDispatchers
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import support.WorkGate
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class Med17FirstWriteRaceTest {
    @Test
    @RequiresPrivateTestData
    fun `a Direct Injector click waiting for the copy cannot write to a competing draft`(@TempDir temp: File) {
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin").copyTo(File(temp, "stock.bin"))
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf").copyTo(File(temp, "definition.xdf"))
        val gate = WorkGate()
        TestCarFixture(dispatchers = GatedDispatchers(gate, gateDefault = false)).use { fixture ->
            val opened = fixture.openCar(
                family = EcuPlatform.MED17,
                bin = bin,
                xdf = xdf,
            )
            fixture.controller.openRevision(0)
            val stock = requireNotNull(opened.r0Bin)
            val before = stock.readBytes()
            fixture.awaitCalibrationState { it.mapSource == stock && it.tables.isNotEmpty() }
            fixture.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T_DAZA.mxtprofile.json")
            checkNotNull(fixture.findMap(CalibrationMapSlot.KRKTE_GDI)) { "DAZA profile did not assign the direct injector map" }

            try {
                runDesktopComposeUiTest(width = 1100, height = 800) {
                    lateinit var vm: DualInjectionViewModel
                    setContent {
                        MxTTheme {
                            fixture.ProvideKoin {
                                ProvideCarScope(CarContext.forCar(requireNotNull(fixture.openCar)), "injector-first-write-race") {
                                    vm = rememberDualInjectionViewModel()
                                    Med17InjectorsScreen(initialView = Med17InjectorsView.DIRECT_INJECTOR, viewModel = vm)
                                }
                            }
                        }
                    }
                    val write = hasText("Write KRKATE_GDI to Rev. 1") and hasClickAction()
                    waitUntil(timeoutMillis = 10_000) {
                        onAllNodes(write and isEnabled()).fetchSemanticsNodes().size == 1
                    }
                    gate.holdOnly {
                        onNode(write).performClick()
                        waitForIdle()
                    }
                    onNode(write).assertIsNotEnabled()

                    val competing = fixture.openDraft()
                    fixture.awaitCalibrationState { !it.isReading && !it.isRereadPending && it.mapSource == competing.binFile }
                    gate.release()
                    gate.awaitQuiescent()
                    waitUntil(timeoutMillis = 10_000) { vm.uiState.value.direct.writeOutcome != null }

                    assertEquals(
                        BinWriteOutcome.Error("The draft changed while the question was open. Nothing was written."),
                        vm.uiState.value.direct.writeOutcome,
                    )
                    assertContentEquals(before, competing.binFile.readBytes())
                    assertContentEquals(before, stock.readBytes())
                }
            } finally {
                gate.release()
            }
        }
    }
}
