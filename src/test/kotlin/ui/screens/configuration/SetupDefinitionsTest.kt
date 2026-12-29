package ui.screens.configuration

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.model.EcuPlatform
import data.project.CarDefinitions
import data.project.draft.DraftCar
import replay.FakeFileChooser
import support.TestCarFixture
import support.runDesktopComposeUiTest
import ui.components.LocalFileChooser
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import ui.theme.TqTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What Setup's Definitions list holds after a file is added or attached. */
@OptIn(ExperimentalTestApi::class)
class SetupDefinitionsTest {

    private lateinit var fixture: TestCarFixture
    private lateinit var xdf: File
    private lateinit var kp: File
    private lateinit var a2l: File

    @BeforeTest
    fun setUp() {
        fixture = TestCarFixture.unconfined()
        xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        kp = File(fixture.root, "added-damos.kp").apply { File("example/me7/kp/8D0907551M-20190711.kp").copyTo(this) }
        a2l = File(fixture.root, "added-damos.a2l").apply { File("src/test/resources/a2l/med9_sample.a2l").copyTo(this) }
    }

    @AfterTest
    fun tearDown() {
        fixture.close()
    }

    private fun ComposeUiTest.openSetup(vararg picks: File, kpOverlay: File? = null): String {
        val bin = File(fixture.root, "stock.bin").apply { File("example/me7/bin/8D0907551M-0002.bin").copyTo(this) }
        val car = fixture.openCar(
            family = EcuPlatform.ME7,
            bin = bin,
            xdf = xdf,
            kp = kpOverlay,
            carName = "2001 Audi S4",
        ).car
        setContent {
            MxTTheme {
                CompositionLocalProvider(LocalFileChooser provides FakeFileChooser(openAnswers = picks.toList())) {
                    fixture.ProvideKoin { ConfigurationScreen(NavigationState()) }
                }
            }
        }
        awaitTag("setup-add-definition")
        return car.id
    }

    private fun ComposeUiTest.awaitTag(tag: String) = waitUntil(timeoutMillis = 30_000) {
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    private fun ComposeUiTest.click(tag: String) {
        onNodeWithTag(tag).performScrollTo().performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.textUnder(tag: String): String {
        fun walk(n: SemanticsNode): List<String> =
            n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + n.children.flatMap(::walk)
        return walk(onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()).joinToString(" | ")
    }

    private fun car(id: String) = fixture.controller.cars.value.first { it.id == id }

    private fun libraryNames(id: String) = car(id).effectiveLibrary().map { it.displayName }

    private fun addingIsItsOwnDefinition(added: File, expected: CarDefinitions) =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            val carId = openSetup(added)

            click("setup-add-definition")

            assertEquals(expected.normalized(), car(carId).definitions.normalized(), "the added file alone is in use")
            assertEquals(listOf(xdf.name, added.name), libraryNames(carId))
            assertEquals(added.name, textUnder("setup-active-definition-name"))
            assertTrue(xdf.name in textUnder("setup-definition-row-0"), textUnder("setup-definition-row-0"))
        }

    @Test
    fun `adding a KP to an XDF car registers and uses it as its own definition`() =
        addingIsItsOwnDefinition(kp, CarDefinitions(kp = kp.absolutePath))

    @Test
    fun `adding an A2L to an XDF car registers and uses it as its own definition`() =
        addingIsItsOwnDefinition(a2l, CarDefinitions(a2l = a2l.absolutePath))

    @Test
    fun `adding an XDF leaves the old KP overlay with the definition it was attached to`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            val other = File(fixture.root, "other.xdf").apply { xdf.copyTo(this) }
            val carId = openSetup(other, kpOverlay = kp)

            click("setup-add-definition")

            assertEquals(CarDefinitions(xdf = other.absolutePath).normalized(), car(carId).definitions.normalized())
        }

    @Test
    fun `a definition added while viewing a revision is the one that revision reopens with`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            val carId = openSetup(kp)
            fixture.controller.openRevision(0)

            click("setup-add-definition")
            fixture.controller.openRevision(0)
            waitForIdle()

            assertEquals(CarDefinitions(kp = kp.absolutePath).normalized(), car(carId).definitions.normalized())
        }

    @Test
    fun `a definition added before the first draft is the one the draft opens with`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            // As New car leaves it: the open BIN is still the picked file, not Rev. 0's copy.
            val carId = openSetup(kp)

            click("setup-add-definition")
            val draftCar = DraftCar(carId, fixture.store.carDir(carId))
            fixture.drafts.create(draftCar)
            fixture.drafts.open(draftCar)
            waitForIdle()

            assertEquals(CarDefinitions(kp = kp.absolutePath).normalized(), car(carId).definitions.normalized())
        }

    @Test
    fun `an attached A2L joins the definition in use and its row names it`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            val carId = openSetup(a2l)

            click("setup-attach-overlay")

            assertEquals(
                CarDefinitions(xdf = xdf.absolutePath, a2l = a2l.absolutePath).normalized(),
                car(carId).definitions.normalized(),
            )
            val rows = car(carId).effectiveLibrary().indices.map { textUnder("setup-definition-row-$it") }
            assertEquals(2, rows.size, rows.toString())
            assertTrue(a2l.name !in rows[0] && a2l.name in rows[1], "only the merged row names the A2L: $rows")
        }

    /** Setup on a car with a WinOLS CSV and, beside it, what [withXdf] and [withKp] say. */
    private fun ComposeUiTest.openSetupWithCsv(withXdf: Boolean = false, withKp: Boolean = false): Pair<String, File> {
        val csv = File("example/me7/kp/8D0907551M-20190711.csv").copyTo(File(fixture.root, "added-damos.csv"))
        val car = fixture.openCar(
            family = EcuPlatform.ME7,
            bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(fixture.root, "stock.bin")),
            xdf = xdf.takeIf { withXdf },
            kp = kp.takeIf { withKp },
            winOlsCsv = csv,
            carName = "2001 Audi S4",
        ).car
        setContent {
            MxTTheme(darkTheme = true) {
                Box(Modifier.fillMaxSize().background(TqTheme.colors.bg)) {
                    fixture.ProvideKoin { ConfigurationScreen(NavigationState()) }
                }
            }
        }
        awaitTag("setup-add-definition")
        return car.id to csv
    }

    @Test
    fun `a car with only a CSV has its name in the library and no Clear for it`() =
        runDesktopComposeUiTest(width = 1440, height = 900) {
            val (_, csv) = openSetupWithCsv()

            assertTrue(csv.name in textUnder("setup-definition-row-0"), textUnder("setup-definition-row-0"))
            onNodeWithTag("setup-clear-csv").assertDoesNotExist()
            System.getenv("MXT_SCREENSHOT_DIR")?.let { directory ->
                onNodeWithTag("setup-attach-overlay").performScrollTo()
                val folder = File(directory).apply { mkdirs() }
                ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(folder, "csv-only-setup-1440x900-dark.png"))
            }
        }

    private fun clearingTheCsvLeaves(expected: CarDefinitions, withXdf: Boolean = false, withKp: Boolean = false) =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            val (carId, _) = openSetupWithCsv(withXdf, withKp)
            awaitTag("setup-clear-csv")

            click("setup-clear-csv")

            assertEquals(expected.normalized(), car(carId).definitions.normalized())
            onNodeWithTag("setup-clear-csv").assertDoesNotExist()
        }

    @Test
    fun `a CSV beside an XDF can be cleared`() =
        clearingTheCsvLeaves(CarDefinitions(xdf = xdf.absolutePath), withXdf = true)

    @Test
    fun `a CSV beside a KP can be cleared`() =
        clearingTheCsvLeaves(CarDefinitions(kp = kp.absolutePath), withKp = true)
}
