package ui.screens.openloop

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.model.EcuPlatform
import data.project.ProjectStore
import support.TestCarFixture
import ui.theme.MxTTheme
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Open Loop filter saves the injector size and the filter together: both, or neither. */
@OptIn(ExperimentalTestApi::class)
class OpenLoopFilterSaveTest {

    private lateinit var fixture: TestCarFixture
    private val mover = ProjectStore.atomicMover
    private lateinit var carId: String

    @BeforeTest
    fun setUp() {
        fixture = TestCarFixture.unconfined()
        carId = fixture.openCar(family = EcuPlatform.ME7, carName = "2000 S4").car.id
    }

    @AfterTest
    fun tearDown() {
        ProjectStore.atomicMover = mover
        fixture.close()
    }

    private fun ComposeUiTest.openFilter() {
        setContent { MxTTheme { fixture.ProvideKoin { OpenLoopScreen() } } }
        waitForIdle()
        onNodeWithTag("ol-configure-filter").performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.typeSizeAndStoich(size: String, stoich: String) {
        onNode(hasText("349.0") and hasSetTextAction()).performScrollTo().performTextReplacement(size)
        onNode(hasTestTag("ol-filter-stoich") and hasSetTextAction()).performScrollTo().performTextReplacement(stoich)
        waitForIdle()
    }

    private fun ComposeUiTest.apply() {
        onNodeWithTag("ol-filter-apply").performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.dialogOpen() =
        onAllNodes(hasTestTag("ol-filter-apply")).fetchSemanticsNodes().isNotEmpty()

    /** Size and stoich as a restart would read them. */
    private fun onDisk(): Pair<Double?, Double?> {
        val car = ProjectStore(fixture.root).cars.value.single { it.id == carId }
        return car.setup.hardware.injectorCcMin to car.setup.settings?.openLoopFueling?.stoichAfr
    }

    @Test
    fun `a save that fails changes nothing, keeps the dialog open with the reason, and a retry saves both`() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            openFilter()
            typeSizeAndStoich("720", "9.765")
            val before = onDisk()
            ProjectStore.atomicMover = { _, _ -> throw IOException("disk full") }

            apply()

            assertTrue(dialogOpen(), "The dialog stays open")
            assertTrue(
                onAllNodes(hasText("disk full", substring = true)).fetchSemanticsNodes().isNotEmpty(),
                "The reason is shown",
            )
            assertEquals(before, onDisk())
            assertNull(fixture.settings.hardware.value.injectorCcMin)
            assertEquals(14.7, fixture.settings.loadOpenLoopSettings().stoichAfr)

            ProjectStore.atomicMover = mover
            apply()

            assertTrue(!dialogOpen(), "The dialog closes once both are saved")
            assertEquals(720.0 to 9.765, onDisk())
        }

    @Test
    fun `the size and the filter are one save, never one without the other`() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            openFilter()
            typeSizeAndStoich("720", "9.765")
            var saves = 0
            ProjectStore.atomicMover = { source, target ->
                if (++saves > 1) throw IOException("disk full")
                mover(source, target)
            }

            apply()

            assertEquals(720.0 to 9.765, onDisk())
        }
}
