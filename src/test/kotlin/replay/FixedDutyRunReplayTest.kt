package replay

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import di.rememberLdrpidViewModel
import domain.port.BinWriteOutcome
import support.runReplayUiTest
import ui.components.LocalFileChooser
import ui.screens.ldrpid.BoostMap
import ui.screens.ldrpid.LdrpidScreen
import ui.screens.ldrpid.LdrpidViewModel
import ui.theme.MxTTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class FixedDutyRunReplayTest : ReplayTestBase() {
    @Test
    fun `ME7 baseline and ten percent run write only the documented bytes`() {
        val tune = loadTune(
            EcuPlatform.ME7,
            File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"),
            File(PROJECT_ROOT, "binaries/me7/8D0907551M-0002.bin"),
            "/profiles/MBox.mxtprofile.json",
            xdfReady = { definitions -> definitions.any { it.tableName == "KFLDRL" } },
            mapsReady = { tables -> tables.any { it.first.tableName == "KFLDRL" } }
        )
        val stock = tune.binFile.readBytes()
        // Against a 100 hPa request at three rpm breakpoints, log 550 hPa at the valve's 1.2% minimum and 600 hPa at 10%.
        val baseline = log(tune, "baseline.csv", 1.2, 1550)
        val ten = log(tune, "ten.csv", 10.0, 1600)
        val chooser = FakeFileChooser().also {
            it.queueOpenMultiple(listOf(baseline))
            it.queueOpenMultiple(listOf(ten))
        }
        val car = requireNotNull(draftCar)
        val dark = mutableStateOf(false)
        lateinit var viewModel: LdrpidViewModel
        runReplayUiTest(size = Size(1100f, 800f), paint = true) {
            setFixtureContent {
                MxTTheme(dark.value) {
                    CompositionLocalProvider(LocalFileChooser provides chooser) {
                        val vm = rememberLdrpidViewModel()
                        androidx.compose.runtime.SideEffect { viewModel = vm }
                        Surface(Modifier.fillMaxSize()) { LdrpidScreen(viewModel = vm) }
                    }
                }
            }

            awaitAction("Write 0 % run to Rev. 1")
            onNodeWithTag("ldrpid-empty").assertTextEquals("No logs yet")
            capture("next-run-light")
            runOnIdle { viewModel.requestRunWrite(tune.fixture.binWriter.resolveWriteTarget(), duty = 10) }
            assertEquals(BinWriteOutcome.Error("Write the 0 % baseline run first."), viewModel.uiState.value.writeOutcome)
            awaitText("Write failed: Write the 0 % baseline run first.")
            assertContentEquals(stock, tune.binFile.readBytes())
            writeRun(0, 1)
            capture("run-written-light")
            assertDoseAndCut(stock, tune.binFile.readBytes(), dutyWord = 0, cutMinimum = 0)
            finishAndImport(1, "Wastegate baseline")
            assertEquals(listOf("Import logs into Rev. 1"), chooser.openTitles)
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                tune.fixture.logLibrary.list(car.car.id, 1).isNotEmpty()
            }

            val nextDraft = tune.fixture.drafts.create(car.car, fromParent = 1)
            // The baseline's 550 hPa at the one measured duty predicts 550 hPa at the next duty.
            // 550 over ambient - 100 over ambient + 150 margin = 600 hPa = 0x3c.
            try {
                awaitAction("Write 10 % run to Rev. 2")
            } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
                val state = viewModel.uiState.value
                capture("baseline-load-error-light")
                throw AssertionError(
                    "Expected the imported baseline to unlock 10%. Band=${state.bandMode}, " +
                        "reach=${state.sweep.reach}, log status=${state.logDirName}, " +
                        "revision=${state.fixedDuty?.revision}, write status=${state.writeOutcome}", e
                )
            }
            val inherited = nextDraft.binFile.readBytes()
            runOnIdle { viewModel.requestRunWrite(tune.fixture.binWriter.resolveWriteTarget(), duty = 15) }
            val gapReason = "A run may be at most 10 % above the 0 % already measured."
            assertEquals(BinWriteOutcome.Error(gapReason), viewModel.uiState.value.writeOutcome)
            awaitText("Write failed: $gapReason")
            assertContentEquals(inherited, nextDraft.binFile.readBytes())
            dark.value = true
            onNodeWithTag("ldrpid-run-less").requestFocus().assertIsFocused()
                .performKeyInput { pressKey(Key.Enter) }
            awaitAction("Write 5 % run to Rev. 2")
            onNodeWithTag("ldrpid-run-more").requestFocus().assertIsFocused()
                .performKeyInput { pressKey(Key.Enter) }
            awaitAction("Write 10 % run to Rev. 2")
            capture("next-run-dark")
            writeRun(10, 2)
            capture("run-written-dark")
            assertDoseAndCut(stock, nextDraft.binFile.readBytes(), dutyWord = 2000, cutMinimum = 60)
            onNodeWithText("10 % run").assertIsDisplayed()
            finishAndImport(2, "Ten percent run")
            val finish = tune.fixture.drafts.create(car.car, fromParent = 2)
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                onAllNodes(hasTestTag("ldrpid-use-these-logs")).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithTag("ldrpid-use-these-logs").performClick()
            awaitAction("Write 3 maps to Rev. 3")
            onNodeWithText("KFDLULS").performClick()
            onNodeWithTag("ldrpid-kfdluls-calculated-root").assertIsDisplayed()
            capture("kfdluls-dark")
            onNodeWithText("Write 3 maps to Rev. 3").performClick()
            val uncommitted = finish.binFile.readBytes()
            val changedBatch = runOnIdle {
                viewModel.tick(BoostMap.KFLDIMX, false)
                viewModel.confirmSweepWrite()
            }
            assertEquals(BinWriteOutcome.Error("The page changed while the question was open. Nothing was written."), changedBatch)
            assertContentEquals(uncommitted, finish.binFile.readBytes())
            runOnIdle { viewModel.tick(BoostMap.KFLDIMX, true) }
            onNodeWithText("Write 3 maps to Rev. 3").performClick()
            onNode(hasText("Yes") or hasText("Write anyway")).performClick()
            val finalBytes = finish.binFile.readBytes()
            // With 1550 hPa base at 2000/3000/4000 rpm, the first three columns (800/1400/1500 hPa)
            // get 1050 hPa (0x69). The other columns get 350 hPa (0x23). All other rows return to stock.
            val expectedCut = stock.copyOfRange(0x19905, 0x19945)
            for (row in 3..5) for (column in 0..7) {
                expectedCut[row * 8 + column] = if (column < 3) 0x69 else 0x23
            }
            assertContentEquals(expectedCut, finalBytes.copyOfRange(0x19905, 0x19945))
            // The unlogged first KFLDRL rpm row was kept from the original, not the 10% run.
            assertContentEquals(stock.copyOfRange(0x1D7AE, 0x1D7C2), finalBytes.copyOfRange(0x1D7AE, 0x1D7C2))
        }
        assertContentEquals(stock, car.r0.readBytes())
    }

    private fun log(tune: LoadedTune, name: String, duty: Double, absolute: Int): File =
        File(tune.fixture.root, name).apply {
            writeText(buildString {
                appendLine("TimeStamp,TIME,nmot,wdkba,pus_w,ldtvm,pvdks_w,plsol_w,tans,gangi")
                listOf(2000, 3000, 4000).forEachIndexed { row, rpm ->
                    repeat(4) { line ->
                        val time = row * 4 + line
                        appendLine("$time,$time,$rpm,95,1000,$duty,$absolute,1100,20,3")
                    }
                }
            })
        }

    private fun ComposeUiTest.finishAndImport(revision: Int, name: String) {
        awaitText("Finish Rev. $revision")
        onNodeWithText("Finish Rev. $revision").performClick()
        onNodeWithTag("draft-finish-name").performTextReplacement(name)
        onNodeWithTag("draft-finish-confirm").performClick()
        val action = hasText("Import logs into Rev. $revision…") and hasAnyAncestor(hasTestTag("ldrpid-write-band"))
        waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { onAllNodes(action).fetchSemanticsNodes().isNotEmpty() }
        onNode(action).performClick()
    }

    private fun ComposeUiTest.writeRun(duty: Int, revision: Int) {
        val label = "Write $duty % run to Rev. $revision"
        awaitAction(label)
        onNode(hasText(label) and isEnabled()).performClick()
        onNodeWithText("Yes").performClick()
        awaitText("In Rev. $revision")
    }

    private fun ComposeUiTest.awaitAction(text: String) {
        val selector = hasText(text) and hasAnyAncestor(hasTestTag("ldrpid-write-band")) and isEnabled()
        waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { onAllNodes(selector).fetchSemanticsNodes().isNotEmpty() }
        onNode(selector).assertIsDisplayed()
    }

    private fun ComposeUiTest.capture(state: String) {
        val directory = File(PROJECT_ROOT, "build/reports/ui-verification-screenshots").apply { mkdirs() }
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(directory, "boost-control-1100x800-$state.png"))
    }

    private fun ComposeUiTest.awaitText(text: String) {
        waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun assertDoseAndCut(before: ByteArray, after: ByteArray, dutyWord: Int, cutMinimum: Int) {
        // 551M XDF: 160 little-endian words at 0x1D7AE, each count 0.005%. KFDLULS has 64 bytes at 0x19905.
        val duty = 0x1D7AE until 0x1D7AE + 320
        val cut = 0x19905 until 0x19905 + 64
        assertContentEquals(
            ByteArray(320) { if (it % 2 == 0) dutyWord.toByte() else (dutyWord shr 8).toByte() },
            after.copyOfRange(duty.first, duty.last + 1)
        )
        assertContentEquals(
            ByteArray(64) { maxOf(before[cut.first + it].toInt() and 255, cutMinimum).toByte() },
            after.copyOfRange(cut.first, cut.last + 1)
        )
        val outside = SweepOracles.nonChecksumChangedOffsets(before, after).filterNot { it in duty || it in cut }
        assertTrue(outside.isEmpty(), "Unexpected BIN changes at ${outside.take(12)}")
    }
}
