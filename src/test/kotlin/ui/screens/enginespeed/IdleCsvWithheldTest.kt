package ui.screens.enginespeed

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import data.model.EcuPlatform
import data.project.CarContext
import di.ProvideCarScope
import support.TestCarFixture
import support.onAllNodesWithTagExists
import support.runDesktopComposeUiTest
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * With a WinOLS CSV alone, NLLM and NFSM have a Grad C axis whose offset is not in the CSV.
 * The Idle screen must never show bogus +48 C temperatures (e.g. 18 C instead of -30 C);
 * instead it names NLLM and NFSM as not found and shows no idle temperature table.
 */
@OptIn(ExperimentalTestApi::class)
class IdleCsvWithheldTest {

    private lateinit var fixture: TestCarFixture

    @BeforeTest
    fun setUp() {
        fixture = TestCarFixture.unconfined()
    }

    @AfterTest
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `Idle screen with CSV alone hides temperature curves and names NLLM and NFSM as not found`() =
        runDesktopComposeUiTest(width = 1200, height = 1000, testTimeout = 5.minutes) {
            val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(fixture.root, "stock.bin"))
            val csv = File("example/me7/kp/8D0907551M-20190711.csv")
            assertTrue(bin.isFile, "Missing BIN fixture")
            assertTrue(csv.isFile, "Missing CSV fixture")

            fixture.openCar(family = EcuPlatform.ME7, bin = bin, winOlsCsv = csv, carName = "csv-idle")
            val car = assertNotNull(fixture.openCar)
            fixture.awaitCalibrationState { it.tables.isNotEmpty() }
            val context = CarContext.forCar(car)

            setContent {
                MxTTheme {
                    fixture.ProvideKoin {
                        ProvideCarScope(carContext = context, scopeKey = "idle-csv-only") {
                            IdleScreen()
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 30_000) {
                onAllNodes(hasTestTag("settings-not-found") and hasText("NLLM", substring = true))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(
                onAllNodes(hasTestTag("settings-not-found") and hasText("NFSM", substring = true))
                    .fetchSemanticsNodes().isNotEmpty(),
                "NFSM must be listed as not found on Idle screen with CSV alone",
            )
            assertFalse(onAllNodesWithTagExists("idle-NLLM-NFSM-root"), "Idle temperature table must not be shown")
            assertFalse(onAllNodesWithTagExists("idle-NLLM-root"), "NLLM table must not be shown")
            assertFalse(onAllNodesWithTagExists("idle-NFSM-root"), "NFSM table must not be shown")
        }
}
