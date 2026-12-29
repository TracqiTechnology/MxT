package ui.screens.maf

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.requestFocus
import data.model.EcuPlatform
import di.FakeCalibrationRepository
import di.TestDispatcherProvider
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CalibrationState
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.io.TempDir
import org.koin.dsl.module
import replay.MafPublicCar
import support.TestCarFixture
import support.runDesktopComposeUiTest
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The MAF page's cards, map and write band in the light theme, by width, keyboard and definition. */
@OptIn(ExperimentalTestApi::class)
class MafLayoutAndStatesTest {

    private val parts = listOf("maf-correction", "maf-limits", "maf-kfkhfm", "maf-write-band")

    @Test
    fun `the cards, KFKHFM and the write band fit at 1100, 1440 and 2000 wide`() = MafPublicCar.install().use { car ->
        val log = MafPublicCar.log(File(car.root, "pull.csv"), (196..214).map { MafPublicCar.Run(it, 8, 3000, 50.25, 1.1) })
        MafPublicCar.import(car, log)

        for (width in listOf(1100, 1440, 2000)) {
            runDesktopComposeUiTest(width = width, height = 1900) {
                setContent { car.fixture.ProvideKoin { MxTTheme(darkTheme = false) { MafScreen() } } }
                waitUntil(timeoutMillis = 60_000) { texts("maf-highest-airflow").any { "kg/h" in it } }

                val bounds = parts.associateWith { onNodeWithTag(it).fetchSemanticsNode().boundsInRoot }
                for ((tag, box) in bounds) {
                    assertTrue(box.left >= 0f && box.right <= width, "$tag at $width wide: $box")
                    assertTrue(box.height > 0f && box.bottom <= 1900f, "$tag at $width wide: $box")
                }
                for ((i, first) in parts.withIndex()) {
                    for (second in parts.drop(i + 1)) {
                        assertTrue(!bounds.getValue(first).overlaps(bounds.getValue(second)), "$first over $second at $width")
                    }
                }
            }
        }
    }

    @Test
    fun `Tab walks from the closed loop filter to the open loop filter`(@TempDir dir: File) = trimmed(dir) {
        onNodeWithTag("cl-configure-filter").requestFocus()
        onNodeWithTag("cl-configure-filter").performKeyInput { keyDown(Key.Tab); keyUp(Key.Tab) }
        waitForIdle()

        val focused = onNode(isFocused()).fetchSemanticsNode()
        assertEquals("ol-configure-filter", focused.config.getOrNull(SemanticsProperties.TestTag))
    }

    @Test
    fun `a definition with only MLHFM opens the page, names what it lacks and writes MLHFM`(@TempDir dir: File) =
        trimmed(dir) {
            assertEquals(listOf("KFKHFM, KFMLDMX, MLMAX not in this definition"), texts("maf-missing-maps"))
            assertTrue("Not in this definition" in texts("maf-kfmldmx"))
            assertTrue("Not in this definition" in texts("maf-mlmax"))
            onNodeWithTag("maf-kfkhfm").assertDoesNotExist()
            onNodeWithTag("maf-write-band").assertExists()
        }

    /** The page of an ME7 car whose definition holds MLHFM and none of the other three maps, 1440 wide. */
    private fun trimmed(dir: File, check: SkikoComposeUiTest.() -> Unit) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val curve = Map3d(emptyArray(), Array(4) { 0.5 + it * 0.5 }, Array(4) { arrayOf(10.0 + it * 20.0) })
        val mlhfm = di.fakeTableDef("MLHFM", "MAF curve", "kg/h", rows = 4, cols = 1) to curve
        val calibration = FakeCalibrationRepository(CalibrationState(tables = listOf(mlhfm), binFile = bin, mapSource = bin))
            .apply { assignSlot(CalibrationMapSlot.MLHFM, mlhfm) }
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { calibration } }),
        ).use { fixture ->
            fixture.openCar(family = EcuPlatform.ME7, bin = bin, openDraft = true)
            runDesktopComposeUiTest(width = 1440, height = 1100) {
                setContent { fixture.ProvideKoin { MxTTheme(darkTheme = false) { MafScreen() } } }
                waitForIdle()
                check()
            }
        }
    }

    private fun SkikoComposeUiTest.texts(tag: String): List<String> {
        fun walk(node: androidx.compose.ui.semantics.SemanticsNode): List<String> =
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.children.flatMap(::walk)
        return onAllNodes(androidx.compose.ui.test.hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().flatMap(::walk)
    }
}
