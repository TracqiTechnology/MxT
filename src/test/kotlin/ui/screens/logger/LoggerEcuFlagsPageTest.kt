package ui.screens.logger

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import data.logger.LoggerConfig
import data.logger.LoggerManager
import data.logger.MockLoggerProcess
import data.model.EcuPlatform
import data.project.CarDefinitions
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import replay.LoggerInteractions.backToLoggerPage
import replay.LoggerInteractions.openLoggerConnection
import replay.RevisionLogsInteractions.textUnderTag
import replay.click
import replay.typeInto
import support.TestCarFixture
import support.runDesktopComposeUiTest
import ui.navigation.CarSection
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class LoggerEcuFlagsPageTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `legacy flags warn that recording uses whole bytes`() {
        recordWithEcu("Valve_bEnabled", expectWarning = true)
        if (System.getenv("MXT_LOGGER_FLAGS_SCREENSHOTS") == "1") {
            recordWithEcu("Valve_bEnabled", expectWarning = true, darkTheme = false)
        }
    }

    @Test
    fun `legacy B prefix flags warn and recording starts`() {
        recordWithEcu("B_lr", expectWarning = true)
    }

    @Test
    fun `a mask anywhere suppresses the warning and recording starts`() {
        recordWithEcu("Valve_bEnabled", rpmMask = "0xFFFF")
    }

    @Test
    fun `no flag names means no warning and recording starts`() {
        recordWithEcu("Valve_bcounter")
    }

    @Test
    fun `standard UDS ignores an unused legacy ECU definition`() {
        recordWithEcu("Valve_bEnabled", standardUds = true)
    }

    private fun recordWithEcu(
        channel: String,
        rpmMask: String = "0x0000",
        expectWarning: Boolean = false,
        standardUds: Boolean = false,
        darkTheme: Boolean = true,
    ) {
        val ecu = directory.resolve("example.ecu").apply {
            writeText("""
                [Measurements]
                nmot_w, {}, 0xD0000000, 2, $rpmMask, {rpm}, 0, 0, 1, 0, {}
                $channel, {}, 0xD0000002, 1, 0x0000, {}, 0, 0, 1, 0, {}
            """.trimIndent())
        }
        val cfg = directory.resolve("example.cfg").apply {
            writeText("[Configuration]\nECUCharacteristics = example.ecu\n[LogVariables]\nnmot_w\n")
        }
        val csv = directory.resolve("recording.csv").apply {
            writeText("TimeStamp,nmot_w\nsec.ms,rpm\nTIME,Engine speed\n0.00,2000\n0.05,2100\n")
        }
        val replay = MockLoggerProcess(replayDelayMs = 3, holdAfterSamples = 1)
        val logger = object : LoggerManager by replay {
            override suspend fun connect(config: LoggerConfig) = replay.connectWithFile(csv)
        }
        TestCarFixture().use { fixture ->
            val customer = fixture.ensureCustomer("You")
            val car = fixture.controller.createCarWithoutBin(
                customerId = customer.id, name = "Test car", family = EcuPlatform.MED17,
                workingBin = null, definitions = CarDefinitions(), profileName = null, partNumber = null,
            )
            fixture.controller.openCustomer(customer.id)
            fixture.controller.openCar(car.id)
            val nav = NavigationState()
            try {
                runDesktopComposeUiTest(width = 1100, height = 800, testTimeout = 2.minutes) {
                    setContent {
                        fixture.ProvideKoin {
                            CompositionLocalProvider(LocalLoggerManager provides logger) {
                                MxTTheme(darkTheme = darkTheme) { MxTApp(nav) }
                            }
                        }
                    }
                    runOnUiThread { nav.openCarSection(CarSection.Logger) }
                    waitForIdle()
                    openLoggerConnection()
                    onNodeWithTag("logger-uds-method-RAM_ADDRESS_2C").performClick()
                    typeInto(".ecu File", ecu.absolutePath)
                    typeInto(".cfg File (optional)", cfg.absolutePath)
                    if (standardUds) onNodeWithTag("logger-uds-method-STANDARD_DID").performClick()
                    click("Connect")
                    backToLoggerPage()
                    waitUntil(timeoutMillis = 10_000) { textUnderTag("logger-state") == "Connected" }
                    onNodeWithTag("logger-start").performClick()
                    waitUntil(timeoutMillis = 10_000) { textUnderTag("logger-rows") == "1 row" }
                    onNodeWithTag("logger-state").assertTextEquals("Recording")

                    val warning = onNodeWithTag("logger-ecu-flags")
                    if (expectWarning) {
                        warning.assertTextEquals("Flags are logged as whole bytes: make this file again with A2L to ECU")
                        warning.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "amber"))
                        if (System.getenv("MXT_LOGGER_FLAGS_SCREENSHOTS") == "1") {
                            val output = File("build/reports/logger-flags").apply { mkdirs() }
                            val theme = if (darkTheme) "dark" else "light"
                            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", output.resolve("recording-1100x800-$theme.png"))
                        }
                    } else {
                        warning.assertDoesNotExist()
                    }
                }
            } finally {
                runBlocking { replay.disconnect() }
            }
        }
    }
}
