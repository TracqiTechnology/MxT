package ui.screens.configuration

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import data.model.EcuPlatform
import support.TestCarFixture
import support.runDesktopComposeUiTest
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** Setup names the plate of MAP tolerance, KFLDIMX overhead and throttle angle after the page that reads them all. */
@OptIn(ExperimentalTestApi::class)
class SetupPlateNameTest {

    @Test
    fun `the parameters plate is Boost Control's`() = runDesktopComposeUiTest(width = 1440, height = 6000) {
        TestCarFixture.unconfined().use { fixture ->
            val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(fixture.root, "stock.bin"))
            fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = File("example/me7/xdf/8D0907551M-20190711.xdf"))
            setContent { MxTTheme { fixture.ProvideKoin { ConfigurationScreen(NavigationState()) } } }
            waitForIdle()

            onNodeWithText("Boost Control Parameters").assertExists()
            val named = onAllNodes(hasText("Signal Chain", substring = true, ignoreCase = true), useUnmergedTree = true)
            assertEquals(0, named.fetchSemanticsNodes().size)
        }
    }
}
