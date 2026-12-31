package replay

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.logs.ImportResult
import data.model.EcuPlatform
import data.project.CarContext
import di.MxTKoin
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import org.junit.jupiter.api.Test
import org.koin.core.parameter.parametersOf
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import ui.components.ChartSeriesKey
import ui.screens.intaketemp.IntakeTempViewModel
import ui.screens.intaketemp.Med17IntakeTempViewModel
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PlantLogHeadersReplayTest : ProjectReplayTest() {

    @Test
    fun `ME7 Knock shows the retard from the renamed log`() = checkKnock(EcuPlatform.ME7)

    @Test
    @RequiresPrivateTestData
    fun `MED17 Knock shows the retard from the renamed log`() = checkKnock(EcuPlatform.MED17)

    @Test
    fun `ME7 Intake Temp charts pressure and charge temperature from the renamed log`() = checkIntake(EcuPlatform.ME7)

    @Test
    @RequiresPrivateTestData
    fun `MED17 Intake Temp charts pressure and charge temperature from the renamed log`() = checkIntake(EcuPlatform.MED17)

    @Test
    fun `ME7 Simulate uses the pull from the renamed log`() = checkSimulate(EcuPlatform.ME7)

    @Test
    @RequiresPrivateTestData
    fun `MED17 Simulate uses the pull from the renamed log`() = checkSimulate(EcuPlatform.MED17)

    @Test
    fun `ME7 Intake Temp re-reads the same log after Setup changes RPM`() = checkIntakeReload(EcuPlatform.ME7)

    @Test
    @RequiresPrivateTestData
    fun `MED17 Intake Temp re-reads the same log after Setup changes RPM`() = checkIntakeReload(EcuPlatform.MED17)

    private fun checkKnock(family: EcuPlatform) {
        prepare(family)
        app(FakeFileChooser()) {
            openStep(CalibrationStepId.TORQUE_TIMING, "Knock")
            assertTrue(exists("kfzw-knock-summary"), "the imported log should produce a knock grid")
            assertTrue("up to 3.00°" in text("kfzw-knock-summary"))
            val cell = SemanticsMatcher("knock grid cell") {
                it.config.getOrNull(SemanticsProperties.TestTag)?.contains("-knock-grid-cell-") == true
            }
            val retard = hasText("3.00") or hasText("3.0") or hasText("3")
            val shown = onAllNodes((cell or hasAnyAncestor(cell)) and retard, useUnmergedTree = true).fetchSemanticsNodes()
            assertTrue(shown.isNotEmpty(), "one grid cell shows the log's three degrees of retard")
        }
    }

    private fun checkIntake(family: EcuPlatform) {
        prepare(family)
        app(FakeFileChooser()) {
            openStep(CalibrationStepId.INTAKE_TEMP)
            click("iat-unit-mbar")
            assertEquals(List(3) { 13.0 to 370.0 }, loggedBoost())
        }
    }

    private fun checkSimulate(family: EcuPlatform) {
        prepare(family)
        app(FakeFileChooser()) {
            openSection("Simulate")
            // Sixteen full-pedal rows, 2500 to 4000 rpm over 1.5 s, make one pull.
            onNode(hasText("1 WOT pulls · 16 WOT pts", substring = true)).assertExists()
        }
    }

    private fun SkikoComposeUiTest.loggedBoost(): List<Pair<Double, Double>> =
        onAllNodes(hasAnyAncestor(hasTestTag("iat-boost-chart")), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .flatMap { it.config.getOrNull(ChartSeriesKey).orEmpty() }
            .singleOrNull { it.name == "Logged" }?.points.orEmpty()

    private fun checkIntakeReload(family: EcuPlatform) {
        val fx = prepare(family, dualSpeed = true)
        val car = assertNotNull(fx.openCar)
        val log = fx.logLibrary.listCar(car).getValue(0).single().file
        val context = CarContext.forCar(car)
        val (scope, _) = MxTKoin.openCarScope(fx.koin, context)
        try {
            if (family == EcuPlatform.ME7) {
                scope.get<IntakeTempViewModel> { parametersOf(context) }.use { page ->
                    page.onToolLogsChanged(listOf(log))
                    val before = awaitFlow(page.uiState, "first Intake Temp analysis") { !it.isAnalyzing && it.boostChart != null }
                    assertEquals(listOf(13.0 to 370.0), before.boostChart?.loggedPointsMbar)
                    fx.workspace.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "AlternateRpm")
                    page.onToolLogsChanged(listOf(log))
                    val after = awaitFlow(page.uiState, "second Intake Temp analysis") { !it.isAnalyzing && it.boostChart !== before.boostChart }
                    assertEquals(listOf(12.0 to 350.0), after.boostChart?.loggedPointsMbar)
                }
            } else {
                scope.get<Med17IntakeTempViewModel> { parametersOf(context) }.use { page ->
                    page.onToolLogsChanged(listOf(log))
                    val before = awaitFlow(page.uiState, "first Intake Temp analysis") { !it.isAnalyzing && it.boostChart != null }
                    assertEquals(listOf(13.0 to 370.0), before.boostChart?.loggedPointsMbar)
                    fx.workspace.setMed17LogHeader(Med17LogFileContract.Header.RPM_COLUMN_HEADER, "AlternateRpm")
                    page.onToolLogsChanged(listOf(log))
                    val after = awaitFlow(page.uiState, "second Intake Temp analysis") { !it.isAnalyzing && it.boostChart !== before.boostChart }
                    assertEquals(listOf(12.0 to 350.0), after.boostChart?.loggedPointsMbar)
                }
            }
        } finally {
            scope.close()
        }
    }

    private fun prepare(family: EcuPlatform, dualSpeed: Boolean = false): TestCarFixture {
        val med17 = family == EcuPlatform.MED17
        val bin = if (med17) PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
            else ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin")
        val xdf = if (med17) PrivateTestData.file("example/med17/404E/404E_normal.xdf")
            else ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
        firstStart()
        val fx = assertNotNull(projectFixture)
        val folder = tempDir("plant-log-names")
        fx.openCar(family, bin.copyTo(File(folder, "stock.bin")), xdf.copyTo(File(folder, "definition.xdf")), openDraft = false)
        fx.applyBundledProfile(if (med17) "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json" else "/profiles/ME7_27T_A4_A6.mxtprofile.json")
        if (!dualSpeed) {
            if (med17) {
                fx.workspace.setMed17LogHeader(Med17LogFileContract.Header.RPM_COLUMN_HEADER, "CustomRpm")
                fx.workspace.setMed17LogHeader(Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER, "PlateAngle")
                fx.workspace.setMed17LogHeader(Med17LogFileContract.Header.INTAKE_TEMPERATURE_HEADER, "ChargeTemp")
            } else {
                fx.workspace.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "CustomRpm")
                fx.workspace.setLogHeader(Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER, "PlateAngle")
                fx.workspace.setLogHeader(Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER, "ChargeTemp")
            }
        }
        val log = File(folder, "session.csv").apply { writeText(logText(med17, dualSpeed)) }
        val car = assertNotNull(fx.openCar)
        assertTrue(fx.logLibrary.import(car, 0, listOf(log)).single() is ImportResult.Imported, "the car accepts the test log")
        return fx
    }

    private fun logText(med17: Boolean, dualSpeed: Boolean): String = buildString {
        val speed = if (!dualSpeed) "CustomRpm" else if (med17) "nmot_w" else "nmot"
        val throttle = if (dualSpeed) "wdkba" else "PlateAngle"
        val temperature = if (dualSpeed) "tans" else "ChargeTemp"
        val alternate = if (dualSpeed) ",AlternateRpm" else ""
        if (med17) {
            appendLine("DS1 firmware:test,TESTCAR,MED17")
            appendLine("Time(s),$speed,$throttle,$temperature,pu_w,pvdg1_w,rl_w,wkrv_1,mapswitch,ethanolpercent$alternate")
        } else {
            appendLine("TIME,$speed,$throttle,$temperature,pus_w,pvdks_w,rl_w,dwkrz_1,unused1,unused2$alternate")
        }
        if (dualSpeed) {
            appendLine("0.0,2500,100,12,1000,1350,115,0,0,0,4000")
            appendLine("0.1,4000,100,13,1000,1370,115,3,0,0,2500")
        } else {
            repeat(16) { n ->
                appendLine("${n / 10.0},${2500 + 100 * n},100,13,1000,1370,115,${if (n == 15) 3 else 0},0,0")
            }
        }
    }
}
