package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import data.model.EcuPlatform
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import org.junit.jupiter.api.Tag
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runReplayUiTest
import ui.navigation.NavigationState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/** PFI Share is Dual Injection opened on its Split Calculator tab, not on Port Injector. */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class PfiShareStepReplayTest : ReplayTestBase() {

    @Test
    @RequiresPrivateTestData
    fun `PFI Share opens Dual Injection with the Split Calculator tab selected`() {
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        LogsCar.install(EcuPlatform.MED17, bin, xdf).use {
            val nav = NavigationState()
            runReplayUiTest(size = Size(1600f, 1100f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), nav)
                openStep(CalibrationStepId.PFI_SHARE)
                val inner = hasAnyAncestor(hasTestTag("step-content"))
                waitUntil("the Dual Injection tabs", timeoutMillis = 30_000) {
                    onAllNodes(inner and hasText("Split Calculator")).fetchSemanticsNodes().isNotEmpty()
                }
                waitForIdle()
                val selected = listOf("Port Injector", "Direct Injector", "Split Calculator").filter { title ->
                    onAllNodes(inner and hasText(title)).fetchSemanticsNodes()
                        .any { it.config.getOrNull(SemanticsProperties.Selected) == true }
                }
                assertEquals(listOf("Split Calculator"), selected, "the tab PFI Share opens on")
            }
        }
    }
}
