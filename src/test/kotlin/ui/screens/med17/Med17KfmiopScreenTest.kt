package ui.screens.med17

import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.*
import domain.port.CalibrationMapSlot
import replay.RawXdf
import replay.SweepOracles
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import support.runComposeUiTest

/**
 * End-to-end Compose UI test for the KFMIOP screen on MED17.
 *
 * With the corrected profile mapping (KFMIOP → "Opt eng tq"), KFMIOP is a
 * 14×16 2D table on standard (non-DS1) XDFs, with a single Max Load target.
 *
 * When a DS1 XDF is loaded where DS1 has collapsed KFMIOP to a 1×1 scalar,
 * the isScalar detection still triggers the simplified scalar UI automatically.
 */
@OptIn(ExperimentalTestApi::class)
class Med17KfmiopScreenTest : Med17ScreenTestBase() {

    @Test
    fun profileResolvesKfmiopPreference() {
        val selected = selectedMap(CalibrationMapSlot.KFMIOP)
        assertNotNull(selected, "Profile should resolve KFMIOP map preference")
        assertEquals(
            KFMIOP_TITLE, selected.first.tableName,
            "KFMIOP table name should be '$KFMIOP_TITLE', got '${selected.first.tableName}'"
        )
    }

    @Test
    fun kfmiopMapIs2DOnStandardXdf() {
        val selected = selectedMap(CalibrationMapSlot.KFMIOP)!!
        val map = selected.second
        assertTrue(
            map.xAxis.isNotEmpty() && map.yAxis.isNotEmpty(),
            "KFMIOP on a standard (non-DS1) XDF should be 2D, got x=${map.xAxis.size} y=${map.yAxis.size}"
        )
        // 404E has 14 x-axis breakpoints (load) and 16 y-axis breakpoints (RPM)
        assertEquals(14, map.xAxis.size, "KFMIOP x-axis (load) should have 14 breakpoints")
        assertEquals(16, map.yAxis.size, "KFMIOP y-axis (RPM) should have 16 breakpoints")
    }

    @Test
    fun kfmiopScreenConfiguredShowsNoNotConfigured() = runComposeUiTest {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }
        onNodeWithTag("torque-timing-map-plate").assertExists()
        onAllNodesWithText("is not in this definition", substring = true).assertCountEquals(0)
    }

    @Test
    fun kfmiopScreen2DModeShowsSelectMap() = runComposeUiTest {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }
        // 2D mode: Select Map button is visible for manual map selection
        onAllNodesWithText("Select Map").assertCountEquals(1)
    }

    @Test
    fun kfmiopScreenShowsMaxLoadWithoutPressureOrMdnormFields() = runComposeUiTest {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }
        onNodeWithTag("med17-max-load").assertIsEnabled().assertContentDescriptionEquals("Max Load")
        listOf("kfmiop-target-map-pressure", "kfmiop-target-boost-pressure", "kfmiop-target-mdnorm", "kfmiop-mdnorm-autofit")
            .forEach { onNodeWithTag(it).assertDoesNotExist() }
    }

    @Test
    fun kfmiopHasNoWriteButtonUntilTargetChanged() = runComposeUiTest {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }
        onNode(hasText("Write ", substring = true) and hasClickAction()).assertDoesNotExist()
    }

    @Test
    fun kfmiopWriteProducesValidBinaryOutput() = runComposeUiTest {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }
        val stockImage = stockBinCopy.readBytes()
        val raw = RawXdf(XDF_FILE)
        val iop = raw.tables.first { it.description.startsWith("KFMIOP ") }
        val mdnorm = raw.tables.first { it.description.startsWith("MDNORM ") }
        val fileMd = mdnorm.z.values(stockImage).single().single()
        val fileLoad = iop.otherAxis(stockImage).values(stockImage).flatten().last()
        val target = fileLoad * (fileMd + 5 * mdnorm.z.oneCount(stockImage)) / fileMd - 0.125
        onNodeWithTag("med17-max-load").performTextReplacement(target.toString())
        onNodeWithTag("med17-monitor-tick").assertIsOn().performClick().assertIsOff()
        val ignition = onNodeWithTag("med17-ignition-axis-tick")
        if (ignition.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ToggleableState] ==
            androidx.compose.ui.state.ToggleableState.On
        ) ignition.performClick()
        onNode(hasText("Write ", substring = true) and hasClickAction()).performClick()
        onNodeWithTag("write-confirm-yes").performClick()
        waitForIdle()

        val after = tempBinFile.readBytes()
        val expected = raw.tables.filter { map ->
            Regex("""\b(?:KFMIOP|KFMIRL|MDNORM|MoF_trqNorm_C|MoX_trqNorm_C|AccPed_trqEng\w*_MAP|AccPed_tqEngDO_MAP|KLMDMXNMOT\w*|KFMDMAXNMOT\w*|KFMDRLMXNMOT)\b""")
                .containsMatchIn("${map.name} ${map.description}")
        }
        val ranges = expected.flatMap { listOfNotNull(it.x?.bytes, it.y?.bytes, it.z.bytes) }
        val changed = SweepOracles.nonChecksumChangedOffsets(stockImage, after)
        assertTrue(changed.isNotEmpty() && changed.all { byte -> ranges.any { byte in it } })
        for (slot in listOf(CalibrationMapSlot.KFMIOP, CalibrationMapSlot.KFMIRL)) {
            val map = raw.tables.first { it.z.address == selectedMap(slot)!!.first.zAxis.address }
            assertTrue(map.z.bytes!!.any { stockImage[it] != after[it] }, "$slot must be written")
        }
    }

    @Test
    fun kfmiopScreenUnconfiguredShowsMissingMap() = runComposeUiTest {
        clearMap(CalibrationMapSlot.KFMIOP)
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }
        onNodeWithText("KFMIOP is not in this definition").assertExists()
        onNodeWithText("Open Setup").assertExists()
        onNodeWithText("Write", substring = true).assertIsNotEnabled()
    }

    @Test
    fun kfmiopScreenDoesNotExplainDs1() = runComposeUiTest {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }
        onNodeWithText("DS1 Note", substring = true).assertDoesNotExist()
    }

    @Test
    fun kfmiopScreenShowsPlatformAwareLabel() = runComposeUiTest {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }
        val nodes = onAllNodesWithText("KFMIOP", substring = true)
        assertTrue(
            nodes.fetchSemanticsNodes().size >= 2,
            "Expected at least 2 nodes containing 'KFMIOP', got ${nodes.fetchSemanticsNodes().size}"
        )
    }
}
