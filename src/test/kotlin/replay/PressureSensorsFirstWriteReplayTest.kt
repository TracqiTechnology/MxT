package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import data.project.draft.DraftCar
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import org.junit.jupiter.api.Test
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import support.firstWriteCopy
import support.runReplayUiTest
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
class PressureSensorsFirstWriteReplayTest : ReplayTestBase() {
    @Test
    fun `the first pressure sensor write keeps the selected range and its success after reread`() = withStockSensors { open ->
        val gateway = open.fixture.binWriter
        val commits = gateway.commitCount.value
        val original = open.stock.readBytes()
        askForFourBar(open)
        val prepared = firstWriteCopy(open.car.dir)
        assertNull(open.fixture.drafts.draftOf(open.car))
        assertTrue(prepared.isFile, "The Write Band prepares the copy before the question")
        assertContentEquals(original, prepared.readBytes())
        onNodeWithTag("write-confirm-yes").performClick()

        waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
            val draft = open.fixture.drafts.draftOf(open.car)
            val calibration = open.fixture.calibration.state.value
            gateway.commitCount.value == commits + 1 && draft != null &&
                calibration.mapSource == draft.binFile && !calibration.isRereadPending
        }
        waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
            onAllNodes(hasText("Written successfully"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("pressure-sensors-4-bar").assertIsSelected()
        val draft = assertNotNull(open.fixture.drafts.draftOf(open.car))
        assertEquals(1, draft.number)
        assertEquals(0, draft.parent)
        assertSensorWords(open.words, original, draft.binFile.readBytes())
        assertContentEquals(original, open.stock.readBytes())
        assertContentEquals(original, open.picked.readBytes())
    }

    @Test
    fun `the pressure sensor confirmation refuses a competing draft and keeps both files`() = withStockSensors { open ->
        val gateway = open.fixture.binWriter
        val commits = gateway.commitCount.value
        val original = open.stock.readBytes()
        askForFourBar(open)
        val competing = open.fixture.openDraft()
        val before = competing.binFile.readBytes()
        onNodeWithTag("write-confirm-yes").performClick()
        waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
            onAllNodes(
                hasText("The draft changed while the question was open. Nothing was written.", substring = true),
                useUnmergedTree = true,
            ).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(commits, gateway.commitCount.value)
        assertEquals(competing, open.fixture.drafts.draftOf(open.car))
        assertContentEquals(before, competing.binFile.readBytes())
        assertContentEquals(original, open.stock.readBytes())
        assertContentEquals(original, open.picked.readBytes())
    }

    private fun SkikoComposeUiTest.askForFourBar(open: StockSensors) {
        waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
            onAllNodes(hasText("Before the throttle")).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("pressure-sensors-4-bar").performClick()
        val action = hasText("Write ${open.words.size} values to Rev. 1") and hasClickAction()
        waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
            onAllNodes(action and isEnabled()).fetchSemanticsNodes().size == 1
        }
        onNode(action).performClick()
        waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
            onAllNodes(hasText("Write ${open.words.size} values to Rev. 1?")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun withStockSensors(check: SkikoComposeUiTest.(StockSensors) -> Unit) = PublicLog.only(emptyList()) {
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        TestCarFixture().use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.MED17, bin = bin, xdf = xdf)
            fixture.controller.openRevision(0)
            val stock = assertNotNull(opened.r0Bin)
            fixture.awaitCalibrationState { it.mapSource == stock && it.tables.isNotEmpty() }
            val car = DraftCar(opened.car.id, fixture.store.carDir(opened.car.id))
            val open = StockSensors(fixture, car, bin, stock, expectedSensorWords(RawXdf(xdf), analog = false))
            runReplayUiTest(size = Size(1440f, 940f)) {
                showCarApp(FakeFileChooser(), NavigationState(), fixture = fixture)
                openStep(CalibrationStepId.PRESSURE_SENSORS)
                check(open)
            }
        }
    }

    private data class StockSensors(
        val fixture: TestCarFixture,
        val car: DraftCar,
        val picked: File,
        val stock: File,
        val words: List<Pair<RawXdf.Table, Long>>,
    )
}
