package ui.screens.logger

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import org.koin.core.module.Module
import replay.FakeFileChooser
import replay.ReplayHarness
import replay.RevisionLogsInteractions.textUnderTag
import replay.showCarApp
import support.TestCarFixture
import support.runReplayUiTest
import ui.navigation.AppScreen
import ui.navigation.CarSection
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/** An open ME7 car over fake gateways, for the pages under the Logger's Variables. */
@OptIn(ExperimentalTestApi::class)
object SubPageCar {

    const val PART_NUMBER = "8D0907551M"

    /** The car has its stock BIN as Rev. 0, on the car, unless [withBin] is false. */
    fun run(
        fakes: Module,
        chooser: FakeFileChooser,
        withBin: Boolean = true,
        a2l: File? = null,
        test: SkikoComposeUiTest.(NavigationState) -> Unit,
    ) {
        TestCarFixture(extraModules = listOf(fakes)).use { fixture ->
            val customer = fixture.ensureCustomer("You")
            val definitions = CarDefinitions(
                xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").absolutePath,
                a2l = a2l?.absolutePath,
            )
            val car: Car = if (withBin) {
                fixture.controller.createCar(
                    customerId = customer.id, name = "Test car", family = EcuPlatform.ME7,
                    stockBin = File("example/me7/bin/8D0907551M-0002.bin").absoluteFile, definitions = definitions,
                    profileName = null, partNumber = PART_NUMBER,
                ).also { fixture.store.setOnTheCar(it.id, 0) }
            } else {
                fixture.controller.createCarWithoutBin(
                    customerId = customer.id, name = "Test car", family = EcuPlatform.ME7, workingBin = null,
                    definitions = definitions, profileName = null, partNumber = PART_NUMBER,
                )
            }
            fixture.controller.openCustomer(customer.id)
            fixture.controller.openCar(car.id)
            ReplayHarness.setActiveFixture(fixture)
            try {
                val nav = NavigationState()
                runReplayUiTest(size = Size(1500f, 1300f), testTimeout = 5.minutes) {
                    showCarApp(chooser, nav, fixture = fixture)
                    runOnUiThread { nav.openCarSection(CarSection.Logger) }
                    waitForIdle()
                    test(nav)
                }
            } finally {
                ReplayHarness.setActiveFixture(null)
            }
        }
    }

    fun SkikoComposeUiTest.press(tag: String) {
        onNodeWithTag(tag).performClick()
        waitForIdle()
    }

    /** What is typed in the field tagged [tag]. */
    fun SkikoComposeUiTest.fieldText(tag: String): String =
        onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    fun SkikoComposeUiTest.awaitTag(tag: String, text: String) {
        try {
            waitUntil(timeoutMillis = 30_000) { textUnderTag(tag) == text }
        } catch (_: Throwable) {
            // the assertion below says what the tag shows instead
        }
        assertEquals(text, textUnderTag(tag), tag)
    }
}
