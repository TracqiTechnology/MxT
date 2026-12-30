package replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.DISPLACEMENT
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.BOOST_REQUEST
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.INJECTORS
import org.junit.jupiter.api.Tag
import replay.RevisionLogsInteractions.importOnTool
import support.runReplayUiTest
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class DisplacementReplayTest : ReplayTestBase() {
    private val bin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
    private val xdf = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
    private val write = hasText("Write 2 maps to Rev. 1") and hasClickAction() and isEnabled()
    private val bandButton = hasClickAction() and hasAnyAncestor(hasTestTag("displacement-write-band"))
    private val anyWrite = bandButton and hasText("Write", substring = true)

    @Test
    fun `scales each file constant once from stock displacement and settles after readback`() =
        assertScalingAndReadback(2.6976)

    @Test
    fun `scales each file constant once from stored displacement and settles after readback`() =
        assertScalingAndReadback(2.7)

    private fun assertScalingAndReadback(oldLitres: Double) {
        LogsCar.install(EcuPlatform.ME7, bin, xdf).use { car ->
            val fixture = car.fixture
            fixture.settings.savePrimaryFuelingSettings(fixture.settings.loadPrimaryFuelingSettings().copy(displacement = oldLitres))
            val draft = fixture.openDraft()
            val before = draft.binFile.readBytes()
            runReplayUiTest {
                showCarApp(FakeFileChooser(), NavigationState())
                openStep(DISPLACEMENT)
                onNode(anyWrite).assertDoesNotExist()
                onNodeWithTag("displacement-litres").performTextReplacement("3.0")
                waitUntil("both constants are offered", timeoutMillis = 30_000) { onAllNodes(write).fetchSemanticsNodes().size == 1 }
                val priorRead = fixture.calibration.state.value.readCommit
                onNode(write).performClick()
                waitUntil("draft readback", timeoutMillis = 30_000) {
                    fixture.calibration.state.value.readCommit > priorRead &&
                        fixture.settings.hardware.value.fileDisplacementByIntakeConstants.values.contains(3.0)
                }
                val after = draft.binFile.readBytes()
                // Stock 134 and 8029 counts, stored to the nearest count. For 2.7 L, 134 * 10/9 = 148.89 is 149 and
                // 8029 * 10/9 = 8921.1 is 8921. For 2.6976 L, the counts are 149 and 8929.
                val expected = if (oldLitres == 2.7) intArrayOf(0x95, 0xD9, 0x22) else intArrayOf(0x95, 0xE1, 0x22)
                assertContentEquals(expected, intArrayOf(after[0x10D6C].u8(), after[0x13DEA].u8(), after[0x13DEB].u8()))
                assertEquals(setOf(0x10D6C, 0x13DEA, 0x13DEB), SweepOracles.nonChecksumChangedOffsets(before, after).toSet())
                waitUntil("write offer clears after readback", timeoutMillis = 30_000) { onAllNodes(anyWrite).fetchSemanticsNodes().isEmpty() }
            }
        }
    }

    @Test
    fun `a small displacement change settles after writing KISRM alone`() {
        LogsCar.install(EcuPlatform.ME7, bin, xdf).use { car ->
            val fixture = car.fixture
            fixture.settings.savePrimaryFuelingSettings(fixture.settings.loadPrimaryFuelingSettings().copy(displacement = 2.7))
            val draft = fixture.openDraft()
            val before = draft.binFile.readBytes()
            runReplayUiTest {
                showCarApp(FakeFileChooser(), NavigationState())
                openStep(DISPLACEMENT)
                onNodeWithTag("displacement-litres").performTextReplacement("2.71")
                val single = hasText("Write KISRM to Rev. 1") and hasClickAction() and isEnabled()
                waitUntil("only KISRM is offered", timeoutMillis = 30_000) { onAllNodes(single).fetchSemanticsNodes().size == 1 }
                val priorRead = fixture.calibration.state.value.readCommit
                onNode(single).performClick()
                waitUntil("KISRM is read back", timeoutMillis = 30_000) {
                    fixture.calibration.state.value.readCommit > priorRead &&
                        fixture.settings.hardware.value.fileDisplacementByIntakeConstants.values.contains(2.71)
                }
                val after = draft.binFile.readBytes()
                // KUMSRL 134 * 2.71/2.7 = 134.496 counts. KISRM 8029 * 2.71/2.7 = 8058.737 counts,
                // stored as 8059 (0x1F7B). Only the low byte moves on this BIN.
                assertEquals(134, after[0x10D6C].u8())
                assertEquals(0x7B, after[0x13DEA].u8())
                assertEquals(0x1F, after[0x13DEB].u8())
                assertEquals(listOf(0x13DEA), SweepOracles.nonChecksumChangedOffsets(before, after))
                assertEquals(2.7, fixture.settings.hardware.value.fileDisplacementByIntakeConstants["0.001046875|0.24087"])
                waitUntil("no second write", timeoutMillis = 30_000) { onAllNodes(anyWrite).fetchSemanticsNodes().isEmpty() }
                fixture.controller.openRevision(0)
                val old = fixture.store.revisionBin(car.id, 0)
                waitUntil("the original revision still scales from 2.7 L", timeoutMillis = 30_000) {
                    fixture.calibration.state.value.mapSource == old &&
                        onAllNodes(hasTestTag("displacement-kisrm") and hasText("0.241762111"))
                            .fetchSemanticsNodes().size == 1
                }
            }
        }
    }

    @Test
    fun `typed KUMSRL is resettable and written only when encodable`() {
        LogsCar.install(EcuPlatform.ME7, bin, xdf).use { car ->
            val fixture = car.fixture
            val draft = fixture.openDraft()
            val before = draft.binFile.readBytes()
            runReplayUiTest {
                showCarApp(FakeFileChooser(), NavigationState())
                openStep(DISPLACEMENT)
                val field = onNodeWithTag("displacement-kumsrl")
                field.performTextReplacement("0.002")
                val refusal = hasText("Refusing to write 'KUMSRL': value is outside its storage range")
                waitUntil(timeoutMillis = 30_000) { onAllNodes(refusal).fetchSemanticsNodes().size == 1 }
                onNodeWithTag("displacement-by-hand").assertTextEquals("1 by hand")
                onNodeWithTag("displacement-reset").performClick()
                onNode(anyWrite).assertDoesNotExist()
                assertContentEquals(before, draft.binFile.readBytes())

                val single = hasText("Write KUMSRL to Rev. 1") and hasClickAction() and isEnabled()
                field.performTextReplacement("0.00125")
                waitUntil(timeoutMillis = 30_000) { onAllNodes(single).fetchSemanticsNodes().size == 1 }
                val priorRead = fixture.calibration.state.value.readCommit
                onNode(single).performClick()
                waitUntil("the typed constant is read back", timeoutMillis = 30_000) {
                    fixture.calibration.state.value.readCommit > priorRead &&
                        fixture.settings.hardware.value.fileDisplacementByIntakeConstants.containsKey("0.00125|0.24087")
                }
                val after = draft.binFile.readBytes()
                assertEquals(160, after[0x10D6C].u8(), "0.00125 / 0.0000078125 = 160")
                assertEquals(listOf(0x10D6C), SweepOracles.nonChecksumChangedOffsets(before, after))
                waitUntil("the typed value is not offered again", timeoutMillis = 30_000) { onAllNodes(anyWrite).fetchSemanticsNodes().isEmpty() }
            }
        }
    }

    @Test
    fun `a displacement typed on Boost Request scales the file from the one it had`() {
        LogsCar.install(EcuPlatform.ME7, bin, xdf).use { car ->
            val fixture = car.fixture
            fixture.settings.savePrimaryFuelingSettings(fixture.settings.loadPrimaryFuelingSettings().copy(displacement = 2.7))
            val draft = fixture.openDraft()
            runReplayUiTest {
                showCarApp(FakeFileChooser(), NavigationState())
                openStep(BOOST_REQUEST)
                onNode(hasSetTextAction() and hasText("2.7")).performScrollTo().performTextReplacement("3.0")
                waitUntil(timeoutMillis = 30_000) { fixture.settings.loadPrimaryFuelingSettings().displacement == 3.0 }
                openStep(DISPLACEMENT)
                waitUntil("both constants are offered", timeoutMillis = 30_000) { onAllNodes(write).fetchSemanticsNodes().size == 1 }
                val priorRead = fixture.calibration.state.value.readCommit
                onNode(write).performClick()
                waitUntil("draft readback", timeoutMillis = 30_000) {
                    fixture.calibration.state.value.readCommit > priorRead &&
                        fixture.settings.hardware.value.fileDisplacementByIntakeConstants.values.contains(3.0)
                }
                val after = draft.binFile.readBytes()
                // From 2.7 L, not from the 2.6976 L that KUMSRL alone would say: 134 x 10/9 = 149 and 8029 x 10/9 = 8921.
                assertContentEquals(intArrayOf(0x95, 0xD9, 0x22), intArrayOf(after[0x10D6C].u8(), after[0x13DEA].u8(), after[0x13DEB].u8()))
            }
        }
    }

    private fun Byte.u8(): Int = toInt() and 0xff

    @Test
    fun `Boost Request shares displacement and retains it when saving pressure or reading a log`() {
        LogsCar.install(EcuPlatform.ME7, bin, xdf).use { car ->
            val fixture = car.fixture
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val chooser = FakeFileChooser()
            fun assertSaved(expected: Double) {
                val saved = fixture.store.cars.value.single { it.id == car.id }.setup.settings
                assertEquals(expected, saved?.primaryFueling?.displacement)
                assertEquals(expected, saved?.plsol?.displacement)
            }
            runReplayUiTest {
                showCarApp(chooser, NavigationState())
                openStep(DISPLACEMENT)
                onNodeWithTag("displacement-litres").performTextReplacement("3.0")
                waitUntil(timeoutMillis = 30_000) { fixture.settings.loadPlsolSettings().displacement == 3.0 }

                openStep(BOOST_REQUEST)
                val pressure = hasSetTextAction() and hasText("1013.0")
                onNode(pressure).performScrollTo().performTextReplacement("980")
                waitUntil(timeoutMillis = 30_000) { fixture.settings.loadPlsolSettings().barometricPressure == 980.0 }
                assertSaved(3.0)

                val log = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20180722_131032.csv")
                importOnTool(chooser, listOf(log))
                waitUntil("Boost Request saved pressure from the log", timeoutMillis = 30_000) {
                    fixture.settings.loadPlsolSettings().barometricPressure != 980.0
                }
                assertSaved(3.0)

                val boostDisplacement = hasSetTextAction() and hasText("3.0")
                onNode(boostDisplacement).performScrollTo().performTextReplacement("3.2")
                waitUntil(timeoutMillis = 30_000) { fixture.settings.loadPrimaryFuelingSettings().displacement == 3.2 }
                assertSaved(3.2)

                openStep(INJECTORS, "KRKTE")
                onNode(hasSetTextAction() and hasText("3.2")).assertExists()
                openStep(DISPLACEMENT)
                onNode(hasTestTag("displacement-litres") and hasText("3.2")).assertExists()
            }
        }
    }
}
