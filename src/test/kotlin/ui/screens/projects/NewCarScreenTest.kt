package ui.screens.projects

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runDesktopComposeUiTest
import support.TestCarFixture
import support.onAllNodesWithTagExists
import ui.components.FileChooser
import ui.components.LocalFileChooser
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class NewCarScreenTest {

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
    fun `NewCarScreen omits explanatory paragraphs, renders Create car right-aligned, and handles Replace`() = runDesktopComposeUiTest(
        width = 1100,
        height = 900,
    ) {
        val customer = fixture.controller.addCustomer("Marco Ruiz")
        fixture.controller.openCustomer(customer.id)
        val me7Bin = File("example/me7/bin/8D0907551M-0002.bin")
        val tmpDir = File(fixture.root, "user-bins").apply { mkdirs() }
        val bin1 = File(tmpDir, "first-stock.bin").apply { me7Bin.copyTo(this) }
        val bin2 = File(tmpDir, "second-stock.bin").apply { me7Bin.copyTo(this) }
        val queue = ArrayDeque(listOf(bin1, bin2))
        val chooser = object : FileChooser {
            override fun open(title: String, filter: ((String) -> Boolean)?): File? = queue.removeFirstOrNull()
            override fun save(title: String, suggestedName: String?): File? = null
        }

        val nav = NavigationState().apply { navigateToNewCar() }
        setContent {
            MxTTheme {
                CompositionLocalProvider(LocalFileChooser provides chooser) {
                    fixture.ProvideKoin { NewCarScreen(nav) }
                }
            }
        }
        waitForIdle()

        // No explanatory sentences from the legacy screen.
        assertFalse(onAllNodesWithTagExists("new-car-lead"))
        assertFalse(onAllNodesWithTagExists("new-car-note"))

        // Drop zone, CAR kicker, and right-aligned Cancel + Create car buttons.
        onNodeWithTag("new-car-dropzone").assertExists()
        onNodeWithText("Car").assertExists()
        onNodeWithTag("new-car-create").assertTextEquals("Create car")
        onNodeWithTag("new-car-create").assertIsNotEnabled()
        val cancelBounds = onNodeWithTag("new-car-cancel").fetchSemanticsNode().boundsInRoot
        val createBounds = onNodeWithTag("new-car-create").fetchSemanticsNode().boundsInRoot
        val dropBounds = onNodeWithTag("new-car-dropzone").fetchSemanticsNode().boundsInRoot
        assertTrue(createBounds.left > cancelBounds.right, "Create car sits to the right of Cancel")
        assertTrue(createBounds.right >= dropBounds.right - 2f, "Footer buttons are right-aligned with the form")

        // Choose BIN -> shows filename & Replace button -> Replace swaps file.
        onNodeWithTag("new-car-choose-bin").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTagExists("new-car-detection") }
        onNodeWithTag("new-car-file-name").assertTextEquals("first-stock.bin")
        onNodeWithTag("new-car-replace-bin").performClick()
        waitUntil(timeoutMillis = 5_000) {
            runCatching { onNodeWithTag("new-car-file-name").assertTextEquals("second-stock.bin"); true }.getOrDefault(false)
        }

        // Fill car name -> Create car becomes enabled. The field returns once the new BIN is detected.
        waitUntil(timeoutMillis = 30_000) { onAllNodesWithTagExists("new-car-name") }
        onNodeWithTag("new-car-name").performTextReplacement("2001 Audi S4")
        waitForIdle()
        onNodeWithTag("new-car-create").assertIsEnabled()
    }
}
