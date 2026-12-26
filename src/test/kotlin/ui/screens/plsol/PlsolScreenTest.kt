package ui.screens.plsol

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runSkikoComposeUiTest
import data.model.EcuPlatform
import data.project.CarDefinitions
import support.TestCarFixture
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Compose UI tests for Boost Request ([PlsolScreen]) across ME7 (RPM request, unit toggle,
 * read-only LDRXN table) and MED17 (mbar absolute only, Boost for the target load, #314 notes)
 * in both dark and light themes at 1100 × 800.
 */
@OptIn(ExperimentalTestApi::class)
class PlsolScreenTest {

    private val bin551m = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf551m = File("example/me7/xdf/8D0907551M-20190711.xdf")

    @Test
    fun `ME7 Boost Request renders Request Airflow Horsepower pills, unit switch, LDRXN switch, and read-only table in dark and light themes`() {
        for (dark in listOf(true, false)) {
            TestCarFixture.unconfined().use { me7 ->
                me7.openCar(
                    family = EcuPlatform.ME7,
                    bin = bin551m,
                    xdf = xdf551m,
                )
                runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                    setContent {
                        MxTTheme(darkTheme = dark) {
                            me7.ProvideKoin {
                                PlsolScreen()
                            }
                        }
                    }
                    waitForIdle()

                    onNodeWithTag("plsol-pill-REQUEST").assertExists()
                    onNodeWithTag("plsol-pill-AIRFLOW").assertExists()
                    onNodeWithTag("plsol-pill-HORSEPOWER").assertExists()
                    onNodeWithTag("plsol-unit-toggle").assertExists()
                    onNodeWithTag("plsol-source-ldrxn").assertExists()
                    onNodeWithTag("plsol-source-ldrxnzk").assertExists()
                    onNodeWithTag("plsol-source-by-load").assertExists()
                    onNodeWithTag("plsol-ldrxn-root").assertExists()

                    // Switching units and pills works cleanly
                    onNodeWithTag("plsol-unit-mbar").performClick()
                    waitForIdle()
                    onNodeWithTag("plsol-pill-AIRFLOW").performClick()
                    waitForIdle()
                    onNodeWithTag("plsol-pill-HORSEPOWER").performClick()
                    waitForIdle()
                    onNodeWithTag("plsol-pill-REQUEST").performClick()
                    waitForIdle()
                }
            }
        }
    }

    @Test
    fun `MED17 Boost Request is mbar absolute only and computes Boost for the target load from Plsol psrs`() {
        TestCarFixture.unconfined().use { med17 ->
            med17.openCar(family = EcuPlatform.MED17, bin = null)
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent {
                    MxTTheme(darkTheme = true) {
                        med17.ProvideKoin {
                            PlsolScreen()
                        }
                    }
                }
                waitForIdle()

                onNodeWithTag("plsol-pill-REQUEST").assertExists()
                onNodeWithTag("plsol-pill-AIRFLOW").assertExists()
                onNodeWithTag("plsol-pill-HORSEPOWER").assertExists()
                assertTrue(
                    onAllNodesWithTag("plsol-unit-toggle").fetchSemanticsNodes().isEmpty(),
                    "MED17 Boost Request must not offer a PSI/mbar toggle"
                )
                onNodeWithText("mbar abs").assertExists()

                // Default fupsrls = 0.1037, pbrints = 0.0 -> at targetLoad 200%, psrs = 200 / 0.1037 = 1928.64 -> "1,929"
                onNodeWithTag("plsol-target-load").performTextReplacement("200")
                waitForIdle()
                val boostText = onNodeWithTag("plsol-target-boost").fetchSemanticsNode()
                    .config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString("") { it.text }
                assertEquals("1,929", boostText, "Plsol.psrs(200, 0.1037, 0.0) = 1928.64 mbar abs")
            }
        }
    }

    @Test
    fun `pbrintsNote matrix distinguishes no-log wording from log-loaded wording (#314)`() {
        val noLogMissing = PlsolUiMapper.pbrintsNote(PbrintsSource.MISSING, "0.0", hasLogs = false)
        assertTrue("from the log" !in noLogMissing && "this log" !in noLogMissing, noLogMissing)
        assertTrue("reads low" in noLogMissing, noLogMissing)

        val noLogSaved = PlsolUiMapper.pbrintsNote(PbrintsSource.SAVED, "340.0", hasLogs = false)
        assertEquals("Using saved pbrints_w: 340.0 hPa", noLogSaved)

        val withLogMissing = PlsolUiMapper.pbrintsNote(PbrintsSource.MISSING, "0.0", hasLogs = true)
        assertTrue("pbrints_w is missing from the log" in withLogMissing, withLogMissing)

        val withLogSaved = PlsolUiMapper.pbrintsNote(PbrintsSource.SAVED, "340.0", hasLogs = true)
        assertEquals("pbrints_w is not in this log: using the saved 340.0 hPa", withLogSaved)

        assertEquals(
            "pbrints_w entered by hand: using 0.0 hPa",
            PlsolUiMapper.pbrintsNote(PbrintsSource.TYPED, "0", hasLogs = false),
        )
        assertEquals(
            "pbrints_w entered by hand: using 0.0 hPa",
            PlsolUiMapper.pbrintsNote(PbrintsSource.TYPED, "0", hasLogs = true),
        )
    }
}
