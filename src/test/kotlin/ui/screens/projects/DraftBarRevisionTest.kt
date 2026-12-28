package ui.screens.projects

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.project.Car
import data.project.CarDefinitions
import support.TestCarFixture
import support.runDesktopComposeUiTest
import ui.navigation.CarSection
import ui.navigation.CarSectionContent
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DraftBarRevisionTest {
    @Test
    fun `opening a revision after a failed draft pick shows the read-only hint`() =
        runDesktopComposeUiTest(width = 1100, height = 700) {
            TestCarFixture.unconfined().use { fixture ->
                val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(fixture.root, "original.xdf"))
                val otherXdf = xdf.copyTo(File(fixture.root, "other.xdf"))
                val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(fixture.root, "stock.bin"))
                val car = fixture.openCar(bin = bin, xdf = xdf, profileName = Car.NO_PROFILE, openDraft = true).car
                fixture.controller.addDefinition(car.id, CarDefinitions(xdf = otherXdf.absolutePath))
                val blocker = fixture.store.carDir(car.id).resolve("draft/draft.json.tmp/held")
                assertTrue(blocker.mkdirs())

                val nav = NavigationState(initialCustomerOpen = true, initialCarOpen = true)
                setContent {
                    MxTTheme {
                        fixture.ProvideKoin { CarSectionContent(CarSection.Revisions, car, nav) }
                    }
                }
                onNodeWithTag("draft-context-def").performClick()
                val otherDefinition = onNodeWithTag("draft-def-option-1")
                otherDefinition.assertTextContains("other.xdf", substring = true)
                otherDefinition.performClick()
                onNodeWithTag("draft-error").assertTextContains("Could not use other.xdf", substring = true)

                onNodeWithTag("revision-open-0").performClick()

                onNodeWithTag("draft-bar-reason").assertIsDisplayed().assertTextEquals("Open the draft Rev. 1 to write")
                onNodeWithTag("draft-context-def").assertTextContains("original.xdf", substring = true)
                System.getenv("MXT_SCREENSHOT_DIR")?.let { directory ->
                    val folder = File(directory).apply { mkdirs() }
                    val image = onNodeWithTag("draft-bar").captureToImage().toAwtImage()
                    ImageIO.write(image, "png", File(folder, "draft-revision-hint-1100-dark.png"))
                }

                onNodeWithTag("draft-continue").performClick()
                onNodeWithTag("draft-banner").assertIsDisplayed()
                onNodeWithTag("draft-error").assertDoesNotExist()
            }
        }
}
