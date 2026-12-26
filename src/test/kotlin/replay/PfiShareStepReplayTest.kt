package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import data.model.EcuPlatform
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import org.junit.jupiter.api.Tag
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runReplayUiTest
import ui.navigation.NavigationState
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

/** The PFI Share step opens its own page, not the injector constants. */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class PfiShareStepReplayTest : ReplayTestBase() {

    @Test
    @RequiresPrivateTestData
    fun `PFI Share opens the PFI Share page and not the Injectors page`() {
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        LogsCar.install(EcuPlatform.MED17, bin, xdf).use {
            val nav = NavigationState()
            runReplayUiTest(size = Size(1600f, 1100f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), nav)
                openStep(CalibrationStepId.PFI_SHARE)
                val inner = hasAnyAncestor(hasTestTag("step-content"))
                waitUntil("the PFI Share page", timeoutMillis = 30_000) {
                    onAllNodes(inner and hasTestTag("med17-pfi-share-write-band")).fetchSemanticsNodes().isNotEmpty()
                }
                waitForIdle()
                onAllNodes(hasTestTag("med17-injectors-page")).assertCountEquals(0)
            }
        }
    }
}
