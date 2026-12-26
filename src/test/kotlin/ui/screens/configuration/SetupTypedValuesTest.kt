package ui.screens.configuration

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.model.EcuPlatform
import support.TestCarFixture
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** What Setup keeps of the values typed into it. */
@OptIn(ExperimentalTestApi::class)
class SetupTypedValuesTest {

    private lateinit var fixture: TestCarFixture

    @BeforeTest
    fun setUp() {
        fixture = TestCarFixture.unconfined()
    }

    @AfterTest
    fun tearDown() {
        fixture.close()
    }

    private fun ComposeUiTest.openSetup(): String {
        val bin = File(fixture.root, "stock.bin").apply { File("example/me7/bin/8D0907551M-0002.bin").copyTo(this) }
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val car = fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = xdf, carName = "2001 Audi S4").car
        setContent { MxTTheme { fixture.ProvideKoin { ConfigurationScreen(NavigationState()) } } }
        waitUntil(timeoutMillis = 30_000) {
            onAllNodes(hasTestTag("setup-map-tolerance")).fetchSemanticsNodes().isNotEmpty()
        }
        return car.id
    }

    private fun ComposeUiTest.type(tag: String, text: String) {
        onNodeWithTag(tag).performScrollTo().performTextReplacement(text)
        waitForIdle()
    }

    @Test
    fun `a large overhead or tolerance is kept as typed, not as its first digits`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            openSetup()

            // Typed one character at a time, so every prefix passes through first.
            listOf("1", "15", "150").forEach { type("setup-kfldimx-overhead", it) }
            listOf("2", "20", "200", "2000").forEach { type("setup-map-tolerance", it) }

            assertEquals(150.0, fixture.settings.optimizerSettings.value.kfldimxOverheadPercent)
            assertEquals(2000.0, fixture.settings.optimizerSettings.value.mapToleranceMbar)
        }

    @Test
    fun `erasing the car's name keeps the name it had, not its first letter`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            val carId = openSetup()

            listOf("2001 Audi", "20", "2", "").forEach { type("setup-car-name", it) }

            assertEquals("2001 Audi S4", fixture.store.cars.value.first { it.id == carId }.name)
        }
}
