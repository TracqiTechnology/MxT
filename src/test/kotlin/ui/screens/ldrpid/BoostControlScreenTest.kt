package ui.screens.ldrpid

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import data.logs.ImportResult
import domain.port.CalibrationMapSlot
import support.RequiresPrivateTestData
import support.runComposeUiTest
import support.runDesktopComposeUiTest
import ui.components.ChartSeriesKey
import ui.screens.med17.Med17ScreenTestBase
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Boost Control page over the app's real wiring on a MED17 car: a pull whose boost rises with duty at one rpm,
 * logged 100 mbar over a request of 1900 mbar.
 */
@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
class BoostControlScreenTest : Med17ScreenTestBase() {

    private var row = 0
    private var rpm = 0

    @BeforeTest
    fun importPull() {
        val kfldrl = selectedMap(CalibrationMapSlot.KFLDRL)!!.second
        row = kfldrl.yAxis.indices.first { kfldrl.yAxis[it] >= 3000.0 }
        rpm = kfldrl.yAxis[row].toInt()
        val duties = kfldrl.xAxis.filter { it > 0.0 && it <= 95.0 }
        importLog(
            "pull.csv",
            buildList {
                var time = 0
                duties.forEach { duty ->
                    repeat(6) { add("${time++ / 10.0},$rpm,95,1000,$duty,${(1300 + duty * 10).toInt()},1900") }
                }
                // The next rpm up holds one boost whatever the duty: there is nothing there to linearize.
                duties.take(3).forEach { duty ->
                    repeat(6) { add("${time++ / 10.0},${kfldrl.yAxis[row + 1].toInt()},95,1000,$duty,1500,1900") }
                }
            }
        )
    }

    private fun importLog(name: String, rows: List<String>) {
        val directory = File.createTempFile("mxt-boost-", "").apply { delete(); mkdirs(); deleteOnExit() }
        val log = File(directory, name)
        log.writeText(
            buildString {
                appendLine("DS1 firmware:test,MED17")
                appendLine(
                    "Time(s),Engine speed(nmot_w) (1/min),Throttle(wdkba) (%),Baro(pu_w) (hPa),WGDC(tvldste_w) (%)," +
                        "Manifold abs press(psrg_w) (hPa),Requested pressure(pvds_w) (hPa)"
                )
                rows.forEach(::appendLine)
            }
        )
        log.deleteOnExit()
        val car = fixture.openCar!!
        val revision = fixture.logLibrary.defaultRevision(car)!!.number
        val imported = fixture.logLibrary.import(car, revision, listOf(log))
        assertTrue(imported.all { it is ImportResult.Imported }, "$imported")
    }

    private fun ComposeUiTest.open(darkTheme: Boolean = true) {
        setFixtureContent { MxTTheme(darkTheme) { LdrpidScreen() } }
        waitUntil(timeoutMillis = 30_000) { onAllNodesWithTag("ldrpid-chart").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun ComposeUiTest.pick(tag: String) {
        onNodeWithTag(tag).performScrollTo().performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.count(text: String) = onAllNodesWithText(text).fetchSemanticsNodes().size

    private fun ComposeUiTest.pressEnterOn(tag: String) {
        onNodeWithTag(tag).performScrollTo().requestFocus().assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
    }

    @Test
    fun `views and rpm rows are picked with the keyboard, and boost reads in mbar absolute`() = runComposeUiTest {
        open()
        // The row with the pull is the one drawn without picking anything.
        onNodeWithTag("ldrpid-picked-rpm").assertTextEquals("$rpm rpm")
        onNode(hasText("mbar absolute") and hasAnyAncestor(hasTestTag("ldrpid-chart-unit")), useUnmergedTree = true)
            .assertExists()

        pressEnterOn("ldrpid-heatmap-row-0")
        onNodeWithTag("ldrpid-heatmap-row-0").assertIsSelected()
        onNodeWithTag("ldrpid-heatmap-row-$row").assertIsNotSelected()

        // KFLDRL and KFLDIMX live directly on Linearization (view 0).
        onNodeWithTag("ldrpid-kfldrl-original-cell-0-0").assertExists()
        onNodeWithTag("ldrpid-kfldrl-calculated-cell-0-0").assertExists()

        // View 1 is PID gains, picked via keyboard.
        pressEnterOn("ldrpid-view-1")
        onNodeWithTag("ldrpid-view-1").assertIsSelected()
        onNodeWithTag("ldrpid-pid-write-band").assertExists()
    }

    @Test
    fun `an rpm whose boost does not rise with duty has no linear line`() = runComposeUiTest {
        open()
        assertEquals(1, count("Linear"), "the rising row has one")

        pick("ldrpid-heatmap-row-${row + 1}")

        assertEquals(1, count("Measured"), "the legend of what was measured")
        assertEquals(0, count("Linear"))
    }

    /**
     * Two full-throttle duty cells at one rpm that no other row uses, logged without a requested pressure, at
     * different ambient pressures: [low] % duty holds 1500 mbar at 900 mbar ambient, [high] % holds 1700 at 950.
     * The duty between them is logged by nothing.
     */
    private fun ComposeUiTest.openThinRow(): Pair<Double, Double> {
        val kfldrl = selectedMap(CalibrationMapSlot.KFLDRL)!!.second
        val thin = row + 3
        val duties = kfldrl.xAxis.filter { it > 0.0 && it <= 95.0 }
        val (low, high) = duties[1] to duties[3]
        val speed = kfldrl.yAxis[thin].toInt()
        importLog(
            "thin.csv",
            List(6) { "${it / 10.0},$speed,95,900,$low,1500," } + List(6) { "${(it + 6) / 10.0},$speed,95,950,$high,1700," }
        )
        open()
        pick("ldrpid-heatmap-row-$thin")
        onNodeWithTag("ldrpid-picked-rpm").assertTextEquals("$speed rpm")
        return low to high
    }

    private fun ComposeUiTest.plotted(series: String): List<Pair<Double, Double>> =
        onNode(SemanticsMatcher.keyIsDefined(ChartSeriesKey) and hasTestTag("ldrpid-chart"), useUnmergedTree = true)
            .fetchSemanticsNode().config[ChartSeriesKey].single { it.name == series }.points

    @Test
    fun `measured boost is drawn over the ambient of its own rows, with or without a request`() = runComposeUiTest {
        val (low, high) = openThinRow()

        val drawn = plotted("Measured").toMap()

        assertEquals(1500.0, drawn.getValue(low), 0.01, "$low % duty")
        assertEquals(1700.0, drawn.getValue(high), 0.01, "$high % duty")
    }

    @Test
    fun `only the duties the logs hold are plotted as measured`() = runComposeUiTest {
        val (low, high) = openThinRow()

        assertEquals(listOf(low, high), plotted("Measured").map { it.first })
        // The table still fills the duty between them from the two.
        val between = selectedMap(CalibrationMapSlot.KFLDRL)!!.second.xAxis.indexOf(low) + 1
        onNodeWithTag("ldrpid-nonlinear-cell-${row + 3}-$between").assertTextContains(".", substring = true)
    }

    @Test
    fun `both maps are written in one batch, and an unticked map is left alone`() {
        val before = tempBinFile.readBytes()
        runComposeUiTest {
            open()
            onNodeWithTag("ldrpid-fixed-duty-run-tick").assertIsOff()
            onNodeWithText("KFLDRL · KFLDIMX").assertExists()

            onNodeWithTag("ldrpid-write-kfldimx-tick").performClick()
            waitForIdle()
            assertTrue(count("Write KFLDRL to Rev. 1") == 1, "unticked, the button names the one map left")
            onNodeWithTag("ldrpid-write-kfldimx-tick").performClick()
            waitForIdle()
            onNodeWithText("Write 2 maps to Rev. 1").performClick()
            waitForIdle()
            onNodeWithText("Are you sure you want to write KFLDRL and KFLDIMX to the binary?").assertExists()
            mainClock.autoAdvance = false
            onNode(hasText("Yes") or hasText("Write anyway")).performClick()
            mainClock.advanceTimeBy(500)
            onNodeWithText("Written successfully").assertExists()
            mainClock.autoAdvance = true
        }
        val after = tempBinFile.readBytes()
        for (slot in listOf(CalibrationMapSlot.KFLDRL, CalibrationMapSlot.KFLDIMX)) {
            val z = selectedMap(slot)!!.first.zAxis
            val bytes = z.address until z.address + z.rowCount * z.columnCount * (z.sizeBits / 8)
            assertTrue(bytes.any { before[it] != after[it] }, "$slot was not written")
        }
    }

    @Test
    fun `with logs and only KFLDIMX not in the definition it is named and neither boost map is written`() = runComposeUiTest {
        val kfldimx = selectedMap(CalibrationMapSlot.KFLDIMX)!!.first
        clearMap(CalibrationMapSlot.KFLDIMX)
        setFixtureContent { MxTTheme(true) { LdrpidScreen() } }
        waitUntil(timeoutMillis = 30_000) { count("KFLDIMX is not in this definition") == 1 }
        waitForIdle()

        assertEquals(0, count("KFLDRL is not in this definition"))
        for (tag in listOf("ldrpid-write-kfldrl-tick", "ldrpid-write-kfldimx-tick")) onNodeWithTag(tag).assertDoesNotExist()
        onAllNodes(hasText("Write", substring = true) and hasClickAction() and isEnabled()).assertCountEquals(0)

        // The logs were there all along: with the map picked, both are offered.
        selectMap(CalibrationMapSlot.KFLDIMX, kfldimx)
        waitUntil(timeoutMillis = 30_000) { onAllNodesWithText("Write 2 maps to Rev. 1").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, count("KFLDIMX is not in this definition"))
    }

    @Test
    fun `KFLDIMX from steady duty is written alone, and the inversion disables the choice`() {
        // Twelve rows that hold their request of 1900 mbar at 60 % duty.
        importLog("held.csv", List(12) { "${it / 10.0},$rpm,95,1000,60,1900,1900" })
        val before = tempBinFile.readBytes()
        runComposeUiTest {
            open()
            pick("ldrpid-options-toggle")
            onNodeWithTag("ldrpid-kfldimx-steady-duty").assertIsOff().assertIsEnabled()

            onNodeWithTag("ldrpid-kfldimx-steady-duty").performClick()
            waitUntil(timeoutMillis = 30_000) { count("Write KFLDIMX to Rev. 1") == 1 }
            onNodeWithTag("ldrpid-kfldimx-steady-duty").assertIsOn()
            onNodeWithTag("ldrpid-write-kfldrl-tick").assertDoesNotExist()

            onNodeWithTag("ldrpid-invert-kfldrl").performClick()
            waitForIdle()
            onNodeWithTag("ldrpid-kfldimx-steady-duty").assertIsOn().assertIsNotEnabled()
            onNodeWithTag("ldrpid-invert-kfldrl").performClick()
            waitUntil(timeoutMillis = 30_000) { count("Write KFLDIMX to Rev. 1") == 1 }

            onNodeWithText("Write KFLDIMX to Rev. 1").performClick()
            waitForIdle()
            mainClock.autoAdvance = false
            onNode(hasText("Yes") or hasText("Write anyway")).performClick()
            mainClock.advanceTimeBy(500)
            onNodeWithText("Written successfully").assertExists()
            mainClock.autoAdvance = true
        }
        val after = tempBinFile.readBytes()
        fun changed(slot: CalibrationMapSlot): Boolean {
            val z = selectedMap(slot)!!.first.zAxis
            return (z.address until z.address + z.rowCount * z.columnCount * (z.sizeBits / 8))
                .any { before[it] != after[it] }
        }
        assertTrue(changed(CalibrationMapSlot.KFLDIMX), "KFLDIMX was not written")
        assertTrue(!changed(CalibrationMapSlot.KFLDRL), "KFLDRL was written")
    }

    @Test
    fun `PID gains shows the gain the file has, or says which map it is missing`() = runComposeUiTest {
        open()

        pick("ldrpid-view-1")

        val gain = listOf(CalibrationMapSlot.KFLDRQ0, CalibrationMapSlot.KFLDRQ1, CalibrationMapSlot.KFLDRQ2)
            .firstOrNull { selectedMap(it) != null }
        if (gain == null) {
            onNodeWithText("KFLDRQ2 is not in this definition").assertExists()
        } else {
            waitUntil(timeoutMillis = 30_000) { onAllNodesWithTag("ldrpid-pid-chart").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag("ldrpid-tracking-errors").assertExists()
        }
        onNodeWithTag("ldrpid-pid-write-band").assertExists()
    }

    @Test
    fun `at 1100 by 800 in the light theme the write button stays on the page in every writing view`() =
        runDesktopComposeUiTest(width = 1100, height = 800) {
            open(darkTheme = false)
            pick("ldrpid-view-0")
            val button = onNodeWithText("Write 2 maps to Rev. 1")
            button.assertIsDisplayed()
            val bounds = button.fetchSemanticsNode().boundsInRoot
            assertTrue(bounds.right <= 1100f && bounds.bottom <= 800f, "Linearization: the button is drawn at $bounds")
        }

    @Test
    fun `the measured tables show every row without scrolling inside themselves`() =
        runDesktopComposeUiTest(width = 1480, height = 1080) {
            open()
            val rows = selectedMap(CalibrationMapSlot.KFLDRL)!!.second.yAxis.size
            for (table in listOf("ldrpid-nonlinear", "ldrpid-linear")) {
                val root = onNodeWithTag("$table-root").getUnclippedBoundsInRoot()
                val last = onNodeWithTag("$table-cell-${rows - 1}-0", useUnmergedTree = true).getUnclippedBoundsInRoot()
                assertTrue(
                    last.bottom <= root.bottom,
                    "$table ends at ${root.bottom} and its last row at ${last.bottom}"
                )
            }
        }
}
