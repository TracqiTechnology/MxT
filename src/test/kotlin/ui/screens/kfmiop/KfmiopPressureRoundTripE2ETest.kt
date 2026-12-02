package ui.screens.kfmiop

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runSkikoComposeUiTest
import data.preferences.kfmiop.KfmiopPreferences
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import ui.screens.me7.Me7TestBase
import ui.screens.med17.Med17ScreenTestBase

/**
 * Bug 14, end to end: the user types the same max pressure into "MAP Sensor Max" and
 * "Boost Pressure Max" on the KFMIOP screen and reads it back from the screen.
 *
 * Each test loads a real XDF and BIN through the shared test base, renders the real
 * [KfmiopScreen], types into its Target (Desired) fields, switches to the Boost tab in
 * mbar abs, and reads the rendered "Boost (Rescaled)" table cells. Nothing in the
 * conversion chain is copied into the test, so if the screen's pressure-to-load step or
 * the domain's load-to-pressure step drifts, these tests see it.
 *
 * The beta tester's December report showed 5186.58 mbar on 404E after typing 5200.
 */
@OptIn(ExperimentalTestApi::class)
internal object KfmiopScreenRoundTrip {

    const val TYPED_MBAR = 5200.0
    const val TOLERANCE_MBAR = 1.0

    private const val OUTPUT_CELL_TAG = "kfmiop-output-cell-"

    /** The two editable "mbar" fields are the Target (Desired) column; MAP Sensor Max is above Boost Pressure Max. */
    fun ComposeUiTest.typeTargetPressures(mbar: String) {
        val fields = onAllNodes(hasText("mbar") and hasSetTextAction()).fetchSemanticsNodes()
            .sortedBy { it.boundsInRoot.top }
        assertEquals(2, fields.size, "Expected exactly two editable mbar fields (Target MAP Sensor Max, Target Boost Pressure Max)")
        val (mapField, boostField) = fields
        onNode(SemanticsMatcher("node ${mapField.id}") { it.id == mapField.id }).performTextReplacement(mbar)
        onNode(SemanticsMatcher("node ${boostField.id}") { it.id == boostField.id }).performTextReplacement(mbar)
        waitForIdle()
    }

    /** Switch to Boost tab, mbar abs, and read every rendered cell of "Boost (Rescaled)". */
    fun ComposeUiTest.readBoostRescaledMbar(): Map<Pair<Int, Int>, Double> {
        onNodeWithText("Boost").performClick()
        waitForIdle()
        onNodeWithText("mbar abs").performClick()
        waitForIdle()
        onNodeWithText("Boost (Rescaled) — mbar abs").assertExists()

        val cells = onAllNodes(
            SemanticsMatcher("testTag starts with $OUTPUT_CELL_TAG") {
                it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(OUTPUT_CELL_TAG) == true
            },
            useUnmergedTree = false
        ).fetchSemanticsNodes()
        assertTrue(cells.isNotEmpty(), "Boost (Rescaled) table rendered no cells")

        return cells.associate { node ->
            val (r, c) = node.config[SemanticsProperties.TestTag].removePrefix(OUTPUT_CELL_TAG)
                .split("-").map(String::toInt)
            val text = node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
            val value = text?.toDoubleOrNull()
            assertNotNull(value, "Cell [$r,$c] shows non-numeric text '$text'")
            (r to c) to value
        }
    }

    fun assertTypedEqualsShown(cells: Map<Pair<Int, Int>, Double>, platform: String) {
        val peak = cells.values.max()
        val lastCol = cells.keys.maxOf { it.second }
        val lastColumnPeak = cells.filterKeys { it.second == lastCol }.values.max()
        assertTrue(
            abs(peak - TYPED_MBAR) <= TOLERANCE_MBAR,
            "$platform: typed $TYPED_MBAR mbar, Boost (Rescaled) table peaks at $peak mbar abs"
        )
        assertTrue(
            abs(lastColumnPeak - TYPED_MBAR) <= TOLERANCE_MBAR,
            "$platform: typed $TYPED_MBAR mbar, last (max-load) column of Boost (Rescaled) peaks at $lastColumnPeak mbar abs"
        )
    }
}

private class SavedKfmiopPressures {
    private val map = KfmiopPreferences.maxMapPressure
    private val boost = KfmiopPreferences.maxBoostPressure
    fun restore() {
        KfmiopPreferences.maxMapPressure = map
        KfmiopPreferences.maxBoostPressure = boost
    }
}

/** 404E MED17 (example/med17/404E/404E_normal.xdf + MED17_1_62_STOCK.bin), KFMIOP = "Opt eng tq". */
@OptIn(ExperimentalTestApi::class)
class Med17KfmiopPressureRoundTripE2ETest : Med17ScreenTestBase() {

    private lateinit var saved: SavedKfmiopPressures

    @BeforeTest
    override fun setUp() {
        super.setUp()
        saved = SavedKfmiopPressures()
    }

    @AfterTest
    override fun tearDown() {
        if (::saved.isInitialized) saved.restore()
        super.tearDown()
    }

    @Test
    fun `typing 5200 mbar on 404E shows 5200 mbar in Boost Rescaled`() = with(KfmiopScreenRoundTrip) {
        // Bug #15: at 5200 mbar one 404E torque cell exceeds the 16-bit maximum
        // (99.998 %), so the screen shows the torque-cap note above the write
        // section. On the default 1024x768 surface that squeezes the tab area to
        // zero height and the "mbar abs" chip cannot be clicked; a taller surface
        // keeps every control on screen.
        runSkikoComposeUiTest(size = Size(1800f, 1400f)) {
            setContent { KfmiopScreen() }
            waitForIdle()
            typeTargetPressures("5200")
            assertTypedEqualsShown(readBoostRescaledMbar(), "MED17 404E")
        }
    }
}

/** ME7 551M (example/me7/xdf/8D0907551M-20190711.xdf + example/me7/bin/8D0907551M-0002.bin), MBox profile. */
@OptIn(ExperimentalTestApi::class)
class Me7KfmiopPressureRoundTripE2ETest : Me7TestBase() {

    private lateinit var saved: SavedKfmiopPressures

    @BeforeTest
    override fun setUp() {
        super.setUp()
        saved = SavedKfmiopPressures()
    }

    @AfterTest
    override fun tearDown() {
        if (::saved.isInitialized) saved.restore()
        super.tearDown()
    }

    @Test
    fun `typing 5200 mbar on ME7 551M shows 5200 mbar in Boost Rescaled`() = with(KfmiopScreenRoundTrip) {
        runComposeUiTest {
            setContent { KfmiopScreen() }
            waitForIdle()
            typeTargetPressures("5200")
            assertTypedEqualsShown(readBoostRescaledMbar(), "ME7 551M")
        }
    }
}
