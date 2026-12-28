package ui.screens.projects

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.Customer
import support.TestCarFixture
import support.runDesktopComposeUiTest
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** The car pages name a WinOLS CSV where they name the other definition files (#538). */
@OptIn(ExperimentalTestApi::class)
class CsvOnlyCarPagesTest {

    @Test
    fun `the Revisions page of a car with only a CSV names the CSV`() {
        TestCarFixture.unconfined().use { fixture ->
            val csv = File("example/me7/kp/8D0907551M-20190711.csv").copyTo(File(fixture.root, "8D0907551M-only.csv"))
            fixture.openCar(
                family = EcuPlatform.ME7,
                bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(fixture.root, "stock.bin")),
                winOlsCsv = csv,
                profileName = Car.NO_PROFILE,
            )

            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    MxTTheme {
                        fixture.ProvideKoin { RevisionsScreen(NavigationState()) }
                    }
                }

                onNodeWithTag("revisions-sub").assertTextContains("8D0907551M-only.csv", substring = true)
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
