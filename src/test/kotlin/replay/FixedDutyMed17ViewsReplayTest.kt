package replay

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runReplayUiTest
import ui.screens.ldrpid.LdrpidScreen
import ui.theme.MxTTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
class FixedDutyMed17ViewsReplayTest : ReplayTestBase() {
    @Test
    fun `404E base boost and protection views fit at 1100 pixels in both themes`() {
        loadTune(
            EcuPlatform.MED17,
            PrivateTestData.file("example/med17/404E/404E_normal.xdf"),
            PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin"),
            "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json",
            xdfReady = { it.isNotEmpty() },
            mapsReady = { it.isNotEmpty() }
        )
        val dark = mutableStateOf(false)
        runReplayUiTest(size = Size(1100f, 800f), paint = true) {
            setFixtureContent { MxTTheme(dark.value) { Surface(Modifier.fillMaxSize()) { LdrpidScreen() } } }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                onAllNodes(hasText("KFDPVDPU")).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("KFDPVDPU").performClick()
            onNodeWithTag("ldrpid-kfdpvdpu-original-root").assertIsDisplayed()
            onNodeWithText("Protection").performClick()
            onNodeWithTag("ldrpid-kldlul-original-root").assertIsDisplayed()
            val directory = File(PROJECT_ROOT, "build/reports/ui-verification-screenshots").apply { mkdirs() }
            for (theme in listOf(false, true)) {
                dark.value = theme
                waitForIdle()
                val label = if (theme) "dark" else "light"
                ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(directory, "boost-control-1100x800-med17-protection-$label.png"))
            }
        }
    }
}
