package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.logs.ImportResult
import data.logs.LogDateRange
import data.model.EcuPlatform
import domain.port.CalibrationMapSlot
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.textUnderTag
import support.runReplayUiTest
import ui.navigation.NavigationState
import ui.screens.ldrpid.BoostControlView
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PidGainsLogPickerReplayTest : ReplayTestBase() {
    @Test
    fun `PID gains calculates with on-car logs outside the Boost Control date range`() {
        pickerCar(LogDateRange(from = "2026-12-03", to = "2026-12-03")).use { car ->
            awaitFlow(car.fixture.calibration.state, "open Boost Control maps") { state ->
                !state.isReading && setOf("KFLDRL", "KFLDIMX").all { name ->
                    state.tables.any { (definition, _) -> definition.tableName == name }
                }
            }
            car.fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            car.edit { it }
            assertNotNull(car.fixture.findMap(CalibrationMapSlot.KFLDRL))
            assertNotNull(car.fixture.findMap(CalibrationMapSlot.KFLDIMX))
            car.importPull(1, "2026-12-02")
            val nav = NavigationState()
            runReplayUiTest(size = Size(1440f, 900f)) {
                showCarApp(FakeFileChooser(), nav, fixture = car.fixture)
                runOnUiThread { assertTrue(nav.openStep(CalibrationStepId.BOOST_CONTROL)) }
                assertEquals("No logs selected", textUnderTag("ldrpid-empty"))

                press("ldrpid-view-${BoostControlView.PID_GAINS.ordinal}")
                summary("1 log from Rev. 1", exact = true)
                waitForIdle()
                assertTrue(
                    tagExists("ldrpid-pid-chart"),
                    "The on-car pull must render PID tracking. " +
                        "PID log status: ${textUnderTag("ldrpid-pid-log-status")}. " +
                        "Calibration status: ${textUnderTag("ldrpid-platform-unsupported")}.",
                )
                assertNull(textUnderTag("ldrpid-empty"), "PID gains has a selected pull")

                press("ldrpid-view-${BoostControlView.LINEARIZATION.ordinal}")
                assertEquals("No logs selected", textUnderTag("ldrpid-empty"))
            }
        }
    }

    @Test
    fun `applying all revisions from PID gains keeps the shared selection`() {
        pickerCar().use { car ->
            for (revision in 0..2) car.importPull(revision, "2026-12-0${revision + 1}")
            val nav = NavigationState()
            runReplayUiTest(size = Size(1440f, 900f)) {
                showCarApp(FakeFileChooser(), nav, fixture = car.fixture)
                runOnUiThread { assertTrue(nav.openStep(CalibrationStepId.BOOST_CONTROL)) }
                summary("3 logs · 3 revisions")

                press("ldrpid-view-${BoostControlView.PID_GAINS.ordinal}")
                summary("1 log from Rev. 1", exact = true)
                press("tool-logs-change")
                press("change-logs-all-check")
                press("change-logs-apply")
                assertEquals("3 logs · 3 revisions", textUnderTag("tool-logs-label"))

                press("ldrpid-view-${BoostControlView.LINEARIZATION.ordinal}")
                summary("3 logs · 3 revisions")
                press("ldrpid-view-${BoostControlView.PID_GAINS.ordinal}")
                summary("3 logs · 3 revisions", exact = true)
            }
        }
    }

    @Test
    fun `the two Boost Control views share hand picks and have separate automatic log scopes`() {
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        LogsCar.install(EcuPlatform.ME7, bin, xdf).use { car ->
            car.fixture.store.importRevision(car.id, bin, "On car", null, onTheCar = true)
            car.fixture.store.importRevision(car.id, bin, "Open", null, onTheCar = false)
            car.fixture.store.setOnTheCar(car.id, 1) // Rev. 1 is what is flashed, with Rev. 2 finished
            car.fixture.store.setActiveRevision(car.id, 2)
            car.edit { it }
            assertEquals(2, car.car.resolvedActiveRevision()?.number)
            assertEquals(1, car.fixture.logLibrary.onTheCar(car.car)?.number)
            for (rev in 0..2) {
                val file = File(car.fixture.root, "rev-$rev.csv").apply {
                    writeText(buildString {
                        appendLine("; MxT Logger Export")
                        appendLine("; Log started at: 2026-12-0${rev + 1} 11:00:00")
                        appendLine("TIME,nmot,wdkba,ldtvm,pvdks_w,pus_w,plsol_w,gangi,tans")
                        for (i in 0..29) appendLine("$i,${2500 + i % 3 * 500},95,50,1650,1010,1700,3,20")
                    })
                }
                assertIs<ImportResult.Imported>(car.fixture.logLibrary.import(car.car, rev, listOf(file)).single())
            }
            val nav = NavigationState()
            runReplayUiTest(size = Size(1440f, 900f)) {
                showCarApp(FakeFileChooser(), nav, fixture = car.fixture)
                runOnUiThread { assertTrue(nav.openStep(CalibrationStepId.BOOST_CONTROL)) }
                summary("3 logs · 3 revisions")

                press("ldrpid-view-${BoostControlView.PID_GAINS.ordinal}")
                summary("1 log from Rev. 1", exact = true)
                press("tool-logs-change")
                press("change-logs-rev-check-1")
                press("change-logs-rev-check-2")
                press("change-logs-apply")
                summary("1 log from Rev. 2", exact = true)

                press("ldrpid-view-${BoostControlView.LINEARIZATION.ordinal}")
                summary("1 log from Rev. 2")
                press("tool-logs-change")
                press("change-logs-rev-check-2")
                press("change-logs-rev-check-0")
                press("change-logs-apply")
                summary("1 log from Rev. 0")

                press("ldrpid-view-${BoostControlView.PID_GAINS.ordinal}")
                summary("1 log from Rev. 0", exact = true)
            }
        }
    }

    private fun pickerCar(range: LogDateRange? = null): LogsCar {
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        return LogsCar.install(EcuPlatform.ME7, bin, xdf).apply {
            fixture.store.importRevision(id, bin, "On car", null, onTheCar = true)
            fixture.store.importRevision(id, bin, "Open", null, onTheCar = false)
            fixture.store.setOnTheCar(id, 1)
            fixture.store.setActiveRevision(id, 2)
            edit { it.copy(logRange = range) }
        }
    }

    private fun LogsCar.importPull(revision: Int, date: String) {
        val file = File(fixture.root, "pull-$revision.csv").apply {
            writeText(buildString {
                appendLine("; MxT Logger Export")
                appendLine("; Log started at: $date 11:00:00")
                appendLine("TIME,nmot,wdkba,ldtvm,pvdks_w,pus_w,plsol_w,gangi,tans")
                for (i in 0..29) appendLine("$i,${2500 + i * 100},95,50,1650,1010,1700,3,20")
            })
        }
        assertIs<ImportResult.Imported>(fixture.logLibrary.import(car, revision, listOf(file)).single())
    }

    private fun SkikoComposeUiTest.summary(label: String, exact: Boolean = false) {
        waitUntil(timeoutMillis = 30_000) {
            val actual = textUnderTag("tool-logs-label")
            if (exact) actual == label else actual?.startsWith(label) == true
        }
    }

    private fun SkikoComposeUiTest.press(tag: String) {
        onNodeWithTag(tag).performClick()
        waitForIdle()
    }
}
