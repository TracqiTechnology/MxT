package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import domain.model.me7.Me7ProtectionMaps
import domain.model.me7.Me7ProtectionMaps.Me7MapSpec
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runReplayUiTest
import ui.navigation.NavigationState
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class LambdaTargetReplayTest : ReplayTestBase() {

    private companion object {
        const val WAIT_MS = 60_000L
    }

    @Test
    fun `ME7 551M edits LAMFA full-load target and writes directly to draft without confirmation dialog`() {
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val tune = loadTune(
            platform = EcuPlatform.ME7,
            xdfSource = xdf,
            binSource = bin,
            profileResource = "/profiles/MBox.mxtprofile.json",
            xdfReady = { it.isNotEmpty() },
            mapsReady = { it.isNotEmpty() },
        )

        runReplayUiTest(size = Size(1440f, 940f)) {
            showCarApp(FakeFileChooser(), NavigationState(), fixture = tune.fixture)
            openStep(CalibrationStepId.LAMBDA_TARGET)

            waitUntil("lambda-target-input", timeoutMillis = WAIT_MS) {
                onAllNodes(hasTestTag("lambda-target-input"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }

            // Empty diff: no Write LAMFA button yet.
            assertTrue(
                onAllNodes(
                    hasAnyAncestor(hasTestTag("lambda-target-write-band")) and hasText("Write LAMFA", substring = true),
                    useUnmergedTree = true,
                ).fetchSemanticsNodes().isEmpty(),
                "Empty diff must not show a Write LAMFA button",
            )

            // Type 0.85 full-load target and write directly (no confirmation dialog).
            onNode(hasText("Lambda at full load")).assertIsDisplayed()
            onNodeWithTag("lambda-target-file-value").assertIsDisplayed()
            onNodeWithTag("lambda-target-input").performTextReplacement("0.85")
            waitForIdle()
            // File value stays visible beside the proposal after typing.
            onNodeWithTag("lambda-target-file-value").assertIsDisplayed()
            val writeLamfa = hasAnyAncestor(hasTestTag("lambda-target-write-band")) and
                hasText("Write LAMFA", substring = true) and hasClickAction()
            waitUntil("Write LAMFA button enabled", timeoutMillis = WAIT_MS) {
                onAllNodes(writeLamfa and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            onNode(writeLamfa).performClick()

            waitUntil("Written successfully", timeoutMillis = WAIT_MS) {
                onAllNodesWithText("Written successfully").fetchSemanticsNodes().isNotEmpty()
            }

            // Verify written draft on disk.
            val (_, defs) = XdfParser.parseToList(ByteArrayInputStream(xdf.readBytes()))
            val parsed = BinParser.parseToList(ByteArrayInputStream(tune.binFile.readBytes()), defs)
            val lamfa = Me7ProtectionMaps.resolve(parsed, Me7MapSpec.LAMFA)!!.second
            val lastR = lamfa.zAxis.lastIndex
            val lastC = lamfa.zAxis[lastR].lastIndex
            assertEquals(0.85, lamfa.zAxis[lastR][lastC], 0.02, "Full-load LAMFA written to draft")
            assertEquals(1.0, lamfa.zAxis[0][0], 0.01, "Cruise cell untouched")
        }
    }

    @Test
    fun `the keyboard reaches Lambda Target field and write button, and commits a LAMFA cell with Enter`() {
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val tune = loadTune(
            platform = EcuPlatform.ME7,
            xdfSource = xdf,
            binSource = bin,
            profileResource = "/profiles/MBox.mxtprofile.json",
            xdfReady = { it.isNotEmpty() },
            mapsReady = { it.isNotEmpty() },
        )

        runReplayUiTest(size = Size(1440f, 940f)) {
            showCarApp(FakeFileChooser(), NavigationState(), fixture = tune.fixture)
            openStep(CalibrationStepId.LAMBDA_TARGET)

            waitUntil("lambda-target-input and prior logs control", timeoutMillis = WAIT_MS) {
                onAllNodes(hasTestTag("lambda-target-input"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    onAllNodes(hasTestTag("tool-logs-import"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }

            // Start focus on the logs bar control BEFORE lambda-target-input (never click the field first),
            // then press Tab until lambda-target-input receives focus.
            onNodeWithTag("tool-logs-import").requestFocus()
            waitForIdle()
            onNodeWithTag("tool-logs-import").assertIsFocused()

            val reachedBeforeWrite = mutableListOf<String>()
            var inputReached = false
            repeat(12) {
                if (inputReached) return@repeat
                if (onAllNodes(isFocused()).fetchSemanticsNodes().isEmpty()) return@repeat
                onNode(isFocused()).performKeyInput { pressKey(Key.Tab) }
                waitForIdle()
                onAllNodes(isFocused()).fetchSemanticsNodes().forEach { node ->
                    val tag = node.config.getOrNull(SemanticsProperties.TestTag)
                    if (tag != null) reachedBeforeWrite += tag
                    node.config.getOrNull(SemanticsProperties.Text)?.forEach { reachedBeforeWrite += it.text }
                    if (tag == "lambda-target-input") inputReached = true
                }
            }
            assertTrue(
                inputReached,
                "Tab from tool-logs-import never reached lambda-target-input, only $reachedBeforeWrite",
            )
            onNodeWithTag("lambda-target-input").assertIsFocused()

            // Type target into the Tab-focused input so the Write LAMFA button enables, then Tab to Write LAMFA.
            onNode(isFocused() and hasTestTag("lambda-target-input")).performTextReplacement("0.85")
            waitForIdle()
            val writeLamfa = hasAnyAncestor(hasTestTag("lambda-target-write-band")) and
                hasText("Write LAMFA", substring = true) and hasClickAction()
            waitUntil("Write LAMFA enabled", timeoutMillis = WAIT_MS) {
                onAllNodes(writeLamfa and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }

            // PROBE: Enter on the focused target must keep the proposal and focus.
            onNode(isFocused() and hasTestTag("lambda-target-input")).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            onNodeWithTag("lambda-target-input").assertIsFocused()
            val afterEnter = onNodeWithTag("lambda-target-input").fetchSemanticsNode()
                .config.getOrNull(SemanticsProperties.EditableText)?.text
            assertEquals("0.85", afterEnter, "Enter on the target dropped the typed proposal")
            waitUntil("Write LAMFA still enabled after Enter", timeoutMillis = WAIT_MS) {
                onAllNodes(writeLamfa and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }

            val reachedAfterInput = mutableListOf<String>()
            repeat(24) {
                if (onAllNodes(isFocused()).fetchSemanticsNodes().isEmpty()) return@repeat
                onNode(isFocused()).performKeyInput { pressKey(Key.Tab) }
                waitForIdle()
                onAllNodes(isFocused()).fetchSemanticsNodes().forEach { node ->
                    node.config.getOrNull(SemanticsProperties.TestTag)?.let(reachedAfterInput::add)
                    node.config.getOrNull(SemanticsProperties.Text)?.forEach { reachedAfterInput += it.text }
                }
            }
            assertTrue(
                reachedAfterInput.any { it.contains("Write LAMFA") },
                "Tab from lambda-target-input never reached Write LAMFA button, only $reachedAfterInput",
            )

            // Clear target and commit a single LAMFA grid cell [14, 5] = 0.82 via Enter, then write.
            onNodeWithTag("lambda-target-input").performTextReplacement("")
            waitForIdle()
            val cellTag = "lambda-target-lamfa-cell-14-5"
            waitUntil("LAMFA cell 14-5", timeoutMillis = WAIT_MS) {
                onAllNodes(hasTestTag(cellTag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithTag(cellTag).performScrollTo().performClick()
            waitForIdle()
            // Bring the grid into the page's viewport (the cell's own scroll only moves inside the table), then
            // open the cell's editor with a second click, so 0.82 is typed into the cell and not the target field.
            onNodeWithTag("lambda-target-lamfa-root").performScrollTo()
            waitForIdle()
            onNodeWithTag(cellTag).performClick()
            waitForIdle()
            onNodeWithTag(cellTag).performClick()
            waitForIdle()
            onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(cellTag))).assertIsFocused()
            waitUntil("cell editor focused", timeoutMillis = WAIT_MS) {
                onAllNodes(hasSetTextAction() and isFocused()).fetchSemanticsNodes().isNotEmpty()
            }
            onNode(hasSetTextAction() and isFocused()).performTextReplacement("0.82")
            onNode(hasSetTextAction() and isFocused()).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()

            waitUntil("Write LAMFA enabled after grid Enter commit", timeoutMillis = WAIT_MS) {
                onAllNodes(writeLamfa and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(
                "",
                onNodeWithTag("lambda-target-input").fetchSemanticsNode()
                    .config.getOrNull(SemanticsProperties.EditableText)?.text,
                "The grid value must not land in the target field",
            )
            onNode(writeLamfa).performClick()
            waitUntil("Written successfully", timeoutMillis = WAIT_MS) {
                onAllNodesWithText("Written successfully").fetchSemanticsNodes().isNotEmpty()
            }

            val (_, defs) = XdfParser.parseToList(ByteArrayInputStream(xdf.readBytes()))
            val parsed = BinParser.parseToList(ByteArrayInputStream(tune.binFile.readBytes()), defs)
            val lamfa = Me7ProtectionMaps.resolve(parsed, Me7MapSpec.LAMFA)!!.second
            assertEquals(0.82, lamfa.zAxis[14][5], 0.01, "Grid cell [14, 5] committed with Enter must be written")
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `MED17 DAZA DS1 writes switch 0 gasoline target and lowers KLTAIKRBTS threshold to 300C`() {
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val tune = loadTune(
            platform = EcuPlatform.MED17,
            xdfSource = xdf,
            binSource = bin,
            profileResource = "/profiles/MED17_162_RS3_TTRS_2_5T_DAZA.mxtprofile.json",
            xdfReady = { it.isNotEmpty() },
            mapsReady = { it.isNotEmpty() },
        )

        runReplayUiTest(size = Size(1440f, 940f)) {
            showCarApp(FakeFileChooser(), NavigationState(), fixture = tune.fixture)
            openStep(CalibrationStepId.LAMBDA_TARGET)

            waitUntil("DS1 controls and threshold input", timeoutMillis = WAIT_MS) {
                onAllNodes(hasTestTag("lambda-target-fuel-gasoline"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                    onAllNodes(hasTestTag("lambda-target-threshold-input"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }

            onNode(hasText("Lambda at full load")).assertIsDisplayed()
            onNode(hasText("Applies above exhaust")).assertIsDisplayed()
            onNodeWithTag("lambda-target-input").performTextReplacement("0.78")
            onNodeWithTag("lambda-target-threshold-input").performTextReplacement("300")
            waitForIdle()
            val writeTwoMaps = hasAnyAncestor(hasTestTag("lambda-target-write-band")) and
                hasText("Write 2 maps", substring = true) and hasClickAction()
            waitUntil("Write 2 maps enabled with Lambda target · Threshold title", timeoutMillis = WAIT_MS) {
                onAllNodes(writeTwoMaps and isEnabled()).fetchSemanticsNodes().isNotEmpty() &&
                    onAllNodes(
                        hasAnyAncestor(hasTestTag("lambda-target-write-band")) and
                            hasText("Lambda target · Threshold"),
                        useUnmergedTree = true,
                    ).fetchSemanticsNodes().isNotEmpty()
            }
            onNode(writeTwoMaps).performClick()

            waitUntil("Written successfully", timeoutMillis = WAIT_MS) {
                onAllNodesWithText("Written successfully").fetchSemanticsNodes().isNotEmpty()
            }

            // Threshold dropped to 300 C -> field hides after reread.
            waitUntil("threshold field hides after write", timeoutMillis = WAIT_MS) {
                onAllNodes(hasTestTag("lambda-target-threshold-input"), useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
            }
        }
    }
}
