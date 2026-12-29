package ui.screens.projects

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.Customer
import support.TestCarFixture
import support.runDesktopComposeUiTest
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import ui.theme.TqTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

/** The car pages name a WinOLS CSV where they name the other definition files (#538). */
@OptIn(ExperimentalTestApi::class)
class CsvOnlyCarPagesTest {

    private fun TestCarFixture.openCsvOnlyCar() = openCar(
        family = EcuPlatform.ME7,
        bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(root, "stock.bin")),
        winOlsCsv = File("example/me7/kp/8D0907551M-20190711.csv").copyTo(File(root, "8D0907551M-only.csv")),
        profileName = Car.NO_PROFILE,
    )

    /** [content] on the window's background, as the app shows it. */
    @Composable
    private fun OnPage(content: @Composable () -> Unit) {
        Box(Modifier.fillMaxSize().background(TqTheme.colors.bg)) { content() }
    }

    /** Saves what [tag] shows when MXT_SCREENSHOT_DIR names a folder. */
    private fun SemanticsNodeInteractionsProvider.shoot(tag: String?, name: String) {
        val directory = System.getenv("MXT_SCREENSHOT_DIR") ?: return
        val node = if (tag == null) onRoot() else onNodeWithTag(tag)
        val folder = File(directory).apply { mkdirs() }
        ImageIO.write(node.captureToImage().toAwtImage(), "png", File(folder, "$name.png"))
    }

    @Test
    fun `the Revisions page of a car with only a CSV names the CSV`() {
        TestCarFixture.unconfined().use { fixture ->
            fixture.openCsvOnlyCar()

            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent { MxTTheme(darkTheme = true) { fixture.ProvideKoin { OnPage { RevisionsScreen(NavigationState()) } } } }

                onNodeWithTag("revisions-sub").assertTextContains("8D0907551M-only.csv", substring = true)
                shoot(null, "csv-only-revisions-1100x800-dark")
            }
        }
    }

    @Test
    fun `the card of a car with only a CSV says to assign its maps`() {
        TestCarFixture.unconfined().use { fixture ->
            val car = fixture.openCsvOnlyCar().car

            runDesktopComposeUiTest(width = 1100, height = 500) {
                setContent { MxTTheme(darkTheme = true) { fixture.ProvideKoin { OnPage { CustomerHomeScreen(NavigationState()) } } } }

                onNodeWithTag("car-card-next-${car.id}", useUnmergedTree = true).assertTextEquals("Assign maps in Setup")
                shoot(null, "csv-only-card-1100x500-dark")
            }
        }
    }

    @Test
    fun `the customer search finds a car by the name of its CSV`() {
        val customer = Customer("u", "Kaleb", createdAt = "2026-01-01T00:00:00Z")
        val car = Car(
            id = "c", customerId = "u", name = "S4", family = EcuPlatform.ME7, createdAt = "2026-01-01T00:00:00Z",
            definitions = CarDefinitions(winOlsCsv = File("exports/stage2-export.csv").absolutePath),
        )

        assertTrue(customerMatches(customer, listOf(car), "stage2-export"))
    }
}
