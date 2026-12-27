package replay

import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import domain.math.map.Map3d
import domain.model.platform.CalibrationPlatform
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.GatedDispatchers
import support.TestCarFixture
import support.runReplayUiTest
import ui.navigation.CarSection
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class PlatformContextReplayTest {
    @TempDir
    lateinit var directory: File

    private val definition get() = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
    private val stock get() = ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin")
    private val converted get() = ReplayFixtures.file("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin")

    @Test
    fun `the open car loads its platform off the UI thread before mounting Setup`() {
        val dispatchers = GatedDispatchers(gateDefault = false)
        TestCarFixture(dispatchers = dispatchers).use { fixture ->
            dispatchers.gate.hold()
            try {
                val bin = converted.copyTo(File(directory, "converted.bin"))
                val xdf = definition.copyTo(File(directory, "cold.xdf"))
                fixture.openCar(bin = bin, xdf = xdf, awaitParse = false, awaitDefinitions = false)
                runReplayUiTest {
                    setContent { MxTAppWithCar(rememberSetup(), fixture = fixture) }
                    waitUntil(timeoutMillis = 30_000) { onAllNodesWithTag("car-platform-loading").fetchSemanticsNodes().isNotEmpty() }
                    onNodeWithTag("project-rail").assertExists()
                    onNodeWithTag("setup-car-name").assertDoesNotExist()
                    assertEquals(CalibrationPlatform.CANNOT_TELL, fixture.calibration.state.value.platformPair.binary)

                    dispatchers.gate.release()
                    waitUntil(timeoutMillis = 30_000) { onAllNodesWithTag("setup-car-name").fetchSemanticsNodes().isNotEmpty() }
                    openStep(CalibrationStepId.BOOST_REQUEST)
                    onNodeWithTag("plsol-5120-badge").assertExists()
                }
            } finally {
                dispatchers.gate.release()
            }
        }
    }

    @Test
    fun `the draft scale waits for background reads when open, written, or paused`() {
        val dispatchers = GatedDispatchers(gateDefault = false)
        TestCarFixture(dispatchers = dispatchers).use { fixture ->
            dispatchers.gate.hold()
            try {
                val xdf = definition.copyTo(File(directory, "draft.xdf"))
                val opened = fixture.openCar(bin = stock, xdf = xdf, openDraft = true, awaitParse = false, awaitDefinitions = false)
                val draft = assertNotNull(opened.draft).binFile
                converted.copyTo(draft, overwrite = true)

                runReplayUiTest {
                    setContent { MxTAppWithCar(rememberSetup(), fixture = fixture) }
                    waitUntil(timeoutMillis = 30_000) { onAllNodesWithTag("car-platform-loading").fetchSemanticsNodes().isNotEmpty() }
                    val workspace = runOnIdle { fixture.workspace }
                    assertEquals(CalibrationPlatform.CANNOT_TELL, fixture.calibration.state.value.platformPair.binary)
                    assertEquals(false, assertNotNull(workspace.state.value.openDraft).hack5120, "cold draft while IO is held")

                    dispatchers.gate.release()
                    waitUntil(timeoutMillis = 30_000) {
                        workspace.state.value.openDraft?.hack5120 == true &&
                            onAllNodesWithTag("setup-car-name").fetchSemanticsNodes().isNotEmpty()
                    }

                    val (table, original) = assertNotNull(fixture.findMap(CalibrationMapSlot.KFLDRL))
                    val edit = Map3d(original).apply { zAxis[0][0] += 1.0 }
                    val before = fixture.calibration.state.value.readCommit
                    dispatchers.gate.hold()
                    assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(table, edit))
                    assertEquals(before, fixture.calibration.state.value.readCommit)
                    assertEquals(true, assertNotNull(workspace.state.value.openDraft).hack5120, "published draft scale during reread")
                    dispatchers.gate.release()
                    fixture.awaitCalibrationState { it.readCommit > before && !it.isRereadPending }
                    assertEquals(true, assertNotNull(workspace.state.value.openDraft).hack5120, "draft scale after reread")

                    dispatchers.gate.hold()
                    // Give the paused draft a new file stamp, as an external save would.
                    check(draft.setLastModified(draft.lastModified() - 10_000))
                    fixture.controller.openRevision(0)
                    assertEquals(opened.r0Bin, workspace.state.value.binFile)
                    assertEquals(false, assertNotNull(workspace.state.value.openDraft).hack5120, "uncached paused draft while IO is held")
                    dispatchers.gate.release()
                    waitUntil(timeoutMillis = 30_000) {
                        fixture.calibration.state.value.platformPair.binary == CalibrationPlatform.STOCK &&
                            workspace.state.value.openDraft?.hack5120 == true
                    }
                    assertEquals(false, workspace.state.value.openCarHack5120)
                }
            } finally {
                dispatchers.gate.release()
            }
        }
    }

    @Test
    fun `switching cars before the first read finishes only mounts the new car`() {
        val dispatchers = GatedDispatchers(gateDefault = false)
        TestCarFixture(dispatchers = dispatchers).use { fixture ->
            dispatchers.gate.hold()
            try {
                fixture.openCar(bin = converted, xdf = definition, carName = "First car", awaitParse = false, awaitDefinitions = false)
                runReplayUiTest {
                    setContent { MxTAppWithCar(rememberSetup(), fixture = fixture) }
                    waitUntil(timeoutMillis = 30_000) { onAllNodesWithTag("car-platform-loading").fetchSemanticsNodes().isNotEmpty() }
                    val next = fixture.openCar(bin = stock, xdf = definition, carName = "Second car", awaitParse = false, awaitDefinitions = false)
                    waitUntil(timeoutMillis = 30_000) { onAllNodesWithTag("rail-car-${next.car.id}").fetchSemanticsNodes().isNotEmpty() }
                    onNodeWithTag("setup-car-name").assertDoesNotExist()
                    dispatchers.gate.release()
                    waitUntil(timeoutMillis = 30_000) { onAllNodesWithTag("setup-car-name").fetchSemanticsNodes().isNotEmpty() }
                    assertEquals("Second car", onNodeWithTag("setup-car-name").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
                    assertEquals(CalibrationPlatform.STOCK, fixture.calibration.state.value.platformPair.binary)
                    openStep(CalibrationStepId.BOOST_REQUEST)
                    onNodeWithTag("plsol-5120-badge").assertDoesNotExist()
                }
            } finally {
                dispatchers.gate.release()
            }
        }
    }

    @Test
    fun `Setup opens with inconclusive inputs, including unreadable definitions`() {
        val malformed = File(directory, "broken.xdf").apply { writeText("not an XDF") }
        for ((bin, xdf) in listOf(null to null, stock to null, stock to malformed)) {
            TestCarFixture().use { fixture ->
                val opened = fixture.openCar(bin = bin, xdf = xdf, awaitParse = false, awaitDefinitions = false)
                fixture.controller.setHack5120ForCar(opened.car.id, true)
                runReplayUiTest {
                    setContent { MxTAppWithCar(rememberSetup(), fixture = fixture) }
                    waitUntil(timeoutMillis = 30_000) { onAllNodesWithTag("setup-car-name").fetchSemanticsNodes().isNotEmpty() }
                    assertEquals(CalibrationPlatform.CANNOT_TELL, fixture.calibration.state.value.platformPair.binary)
                    waitUntil(timeoutMillis = 30_000) { fixture.settings.hack5120.value }
                    onNodeWithTag("car-platform-loading").assertDoesNotExist()
                    if (bin == null) onNodeWithTag("setup-no-bin-notice").assertExists()
                    if (xdf == malformed) fixture.awaitCalibrationState { it.xdfParseError != null }
                }
            }
        }
    }

    @Test
    fun `a map write preserves the spring input and a changed BIN scale rebuilds the page`() {
        TestCarFixture().use { fixture ->
            val opened = fixture.openCar(bin = stock, xdf = definition, openDraft = true)
            val draft = assertNotNull(opened.draft).binFile
            runReplayUiTest {
                setContent { MxTAppWithCar(rememberSetup(), fixture = fixture) }
                waitUntil(timeoutMillis = 30_000) { onAllNodesWithTag("setup-car-name").fetchSemanticsNodes().isNotEmpty() }
                openStep(CalibrationStepId.BOOST_CONTROL)
                onNodeWithTag("ldrpid-options-toggle").performClick()
                val spring = onNodeWithTag("ldrpid-wg-spring-psi")
                spring.performTextInput("3.5")

                val (definition, original) = assertNotNull(fixture.findMap(CalibrationMapSlot.KFLDRL))
                val edit = Map3d(original).apply { zAxis[0][0] += 1.0 }
                val firstCommit = fixture.calibration.state.value.readCommit
                assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(definition, edit))
                fixture.awaitCalibrationState { it.readCommit > firstCommit && !it.isRereadPending }
                assertEquals("3.5", spring.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)

                converted.copyTo(draft, overwrite = true)
                fixture.controller.setWorkingBin(draft)
                fixture.awaitCalibrationState { it.platformPair.binary == CalibrationPlatform.ME7_5120 }
                waitUntil(timeoutMillis = 30_000) { onAllNodesWithTag("ldrpid-wg-spring-psi").fetchSemanticsNodes().isEmpty() }
                onNodeWithTag("ldrpid-options-toggle").performClick()
                assertEquals("", spring.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
                openStep(CalibrationStepId.BOOST_REQUEST)
                onNodeWithTag("plsol-5120-badge").assertExists()
            }
        }
    }

    @androidx.compose.runtime.Composable
    private fun rememberSetup(): NavigationState = remember {
        NavigationState(initialCarOpen = true).apply { openCarSection(CarSection.Setup) }
    }
}
