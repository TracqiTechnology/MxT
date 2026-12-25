package ui.screens.fueling

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.model.EcuPlatform
import data.project.CarDefinitions
import di.FakeCalibrationRepository
import di.TestDispatcherProvider
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CalibrationState
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.io.TempDir
import org.koin.dsl.module
import support.TestCarFixture
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class FuelingInjectorsLayoutTest {

    private fun simpleKrkteDef() = di.fakeTableDef("KRKTE", "Primary fueling constant", "ms/%", rows = 1, cols = 1, zAddress = 0x100)

    @Test
    fun `ME7 shows KRKTE write band with Rev label, Calculated caption, and hides prerequisite rows`(@TempDir dir: File) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val def = simpleKrkteDef()
        val map = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0258)))
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(def to map), binFile = bin, mapSource = bin))
            .apply { assignSlot(CalibrationMapSlot.KRKTE, def to map) }
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { cal } }),
        ).use { fixture ->
            fixture.openCar(family = EcuPlatform.ME7, bin = bin, openDraft = true)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = true) { FuelingScreen() }
                    }
                }
                waitForIdle()
                onNodeWithTag("fueling-tab-krkte").assertExists()
                onNodeWithTag("fueling-tab-injector-scaling").assertExists()
                onNodeWithTag("fueling-tab-fkkvs").assertExists()
                onNodeWithTag("krkte-write-band").assertExists()
                onNodeWithText("In Rev. 1").assertExists()
                onNodeWithText("0.0258").assertExists()
                onNodeWithText("Calculated").assertExists()
                onNodeWithText("→").assertExists()
                onNodeWithText("BIN file:").assertDoesNotExist()
                onNodeWithText("KRKTE map:").assertDoesNotExist()
                onNode(hasText("Write KRKTE to Rev. 1") and hasClickAction()).assertIsEnabled()
            }
        }
    }

    @Test
    fun `when BIN value is unknown write band omits arrow and shows only calculated side`(@TempDir dir: File) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val cal = FakeCalibrationRepository(CalibrationState(tables = emptyList(), binFile = bin, mapSource = bin))
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { cal } }),
        ).use { fixture ->
            fixture.openCar(family = EcuPlatform.ME7, bin = bin, openDraft = true)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = false) { FuelingScreen() }
                    }
                }
                waitForIdle()
                onNodeWithText("Calculated").assertExists()
                onNodeWithText("→").assertDoesNotExist()
                assert(onAllNodesWithText("KRKTE is not in this definition").fetchSemanticsNodes().size == 2) {
                    "Expected KRKTE missing message in both body plate and write band"
                }
                onNodeWithText("Open Setup").assertExists()
                onNode(hasText("Write KRKTE to Rev. 1") and hasClickAction()).assertIsNotEnabled()
            }
        }
    }

    @Test
    fun `Motronic uses FGAT0 dot KHFM pill, hides FKKVS, and disables band write`(@TempDir dir: File) {
        val bin = File(dir, "motronic.bin").apply { writeBytes(ByteArray(256)) }
        val cal = FakeCalibrationRepository(CalibrationState(tables = emptyList(), binFile = bin, mapSource = bin))
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { cal } }),
        ).use { fixture ->
            fixture.openCar(family = EcuPlatform.MOTRONIC, bin = bin, openDraft = true)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = true) { FuelingScreen() }
                    }
                }
                waitForIdle()
                onNodeWithTag("fueling-tab-fgat0").assertExists()
                onNodeWithTag("fueling-tab-fkkvs").assertDoesNotExist()
                onNodeWithTag("krkte-motronic-warning").assertExists()
                onNodeWithTag("write-target-reason").assertExists()
                onNode(hasText("Write KRKTE to Rev. 1") and hasClickAction()).assertIsNotEnabled()
            }
        }
    }

    @Test
    fun `FKKVS missing definition shows Open Setup and sets band reason without logs`(@TempDir dir: File) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val cal = FakeCalibrationRepository(CalibrationState(tables = emptyList(), binFile = bin, mapSource = bin))
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { cal } }),
        ).use { fixture ->
            val customer = fixture.ensureCustomer("You")
            val car = fixture.store.createCar(customer.id, "ME7", EcuPlatform.ME7, bin, CarDefinitions(), null, null)
            fixture.controller.openCar(car.id)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = true) { FuelingScreen() }
                    }
                }
                waitForIdle()
                onNodeWithTag("fueling-tab-fkkvs").performClick()
                waitForIdle()
                onNodeWithTag("fkkvs-write-band").assertExists()
                onNodeWithTag("write-target-reason").assertExists()
                onNodeWithText("Open Setup").assertExists()
            }
        }
    }

    @Test
    fun `FKKVS with map configured and no logs keeps reason null and disables write button`(@TempDir dir: File) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val fkkvsDef = di.fakeTableDef("FKKVS", "Fuel supply linearization", "-", rows = 2, cols = 2, zAddress = 0x100)
        val fkkvsMap = Map3d(arrayOf(1.0, 2.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(1.0, 1.0), arrayOf(1.0, 1.0)))
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(fkkvsDef to fkkvsMap), binFile = bin, mapSource = bin))
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { cal } }),
        ).use { fixture ->
            fixture.openCar(family = EcuPlatform.ME7, bin = bin, openDraft = true)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = true) { FuelingScreen() }
                    }
                }
                waitForIdle()
                onNodeWithTag("fueling-tab-fkkvs").performClick()
                waitForIdle()
                onNodeWithTag("write-target-reason").assertDoesNotExist()
                onNode(hasText("Write FKKVS (0 cells) to Rev. 1") and hasClickAction()).assertIsNotEnabled()
                onNodeWithTag("fkkvs-original-cell-0-0").assertExists()
                onNodeWithTag("fkkvs-calculated-cell-0-0").assertExists()
            }
        }
    }
}
