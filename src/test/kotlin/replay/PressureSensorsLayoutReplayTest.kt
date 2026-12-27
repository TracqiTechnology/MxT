package replay

import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import data.model.EcuPlatform
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import support.runReplayUiTest
import ui.components.tq.ScreenGround
import ui.screens.pressuresensors.PressureSensorsScreen
import ui.screens.pressuresensors.PressureSensorsModelTest
import ui.theme.MxTTheme
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PressureSensorsLayoutReplayTest : ReplayTestBase() {
    @TempDir
    lateinit var scratch: File

    @Test
    fun wideDarkPreview() = preview(1440, 940, true, 1f)

    @Test
    fun wideLightLargeTextPreview() = preview(1440, 940, false, 1.3f)

    @Test
    fun laptopLightPreview() = preview(1100, 800, false, 1f)

    @Test
    fun laptopDarkLargeTextPreview() = preview(1100, 800, true, 1.3f)

    @Test
    fun incompleteDefinitionOffersSetup() {
        withSyntheticCar(missing = "PIntkVUs_pADCVltgTrfPresOfs_C") { fixture, _, _ ->
            var opened = false
            runReplayUiTest(size = Size(1100f, 800f), density = Density(1f, 1.3f), paint = true) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = false) {
                            ScreenGround { PressureSensorsScreen { opened = true } }
                        }
                    }
                }
                waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(hasText("PIntkVUs_pADCVltgTrfPresOfs_C is not in this definition")).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText("Open Setup").assertIsDisplayed()
                save(onRoot().captureToImage().toAwtImage(), "1100x800-light-refusal")
                onNodeWithText("Open Setup").performClick()
                assertTrue(opened)
            }
        }
    }

    private fun preview(width: Int, height: Int, dark: Boolean, font: Float) {
        withSyntheticCar { fixture, draft, original ->
            runReplayUiTest(size = Size(width.toFloat(), height.toFloat()), density = Density(1f, font), paint = true) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = dark) {
                            ScreenGround(modifier = Modifier.padding(start = 232.dp)) { PressureSensorsScreen {} }
                        }
                    }
                }
                waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(hasText("Manifold")).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("pressure-sensors-5-bar").performClick()
                val action = hasText("Write 6 values to Rev. 1") and hasClickAction()
                waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(action and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                onNode(action).assertIsDisplayed()
                val label = "${width}x$height-${if (dark) "dark" else "light"}-font-$font"
                save(onRoot().captureToImage().toAwtImage(), label)

                onNode(action).performClick()
                onNodeWithTag("write-confirm-yes").assertIsDisplayed()
                fixture.controller.openRevision(0)
                waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(hasText("No") and hasClickAction()).fetchSemanticsNodes().isEmpty()
                }
                assertTrue(original.contentEquals(draft.readBytes()))
                assertEquals(0L, fixture.binWriter.commitCount.value)
            }
        }
    }

    private fun withSyntheticCar(
        missing: String? = null,
        block: (TestCarFixture, File, ByteArray) -> Unit,
    ) {
        val definitions = PressureSensorsModelTest.analogTables().map { it.first }.filter { it.tableName != missing }
        // Synthetic stock at the addresses used by analogTables(), independent of the preset code.
        val words = listOf(30000, -512, 40320, 36000, -7680, 36800, 4500, 4000)
        val bytes = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
        words.forEachIndexed { index, word -> bytes.putShort(16 + index * 4, word.toShort()) }
        val bin = File(scratch, "public-test.bin").apply { writeBytes(bytes.array()) }
        val xdf = File(scratch, "public-test.xdf")
        xdf.writeText(buildString {
            appendLine("<XDFFORMAT version=\"1.60\"><XDFHEADER><DEFAULTS lsbfirst=\"1\"/></XDFHEADER>")
            definitions.forEach { table ->
                val z = table.zAxis
                appendLine("<XDFCONSTANT><title>${table.tableName}</title><units>${z.unit}</units>")
                appendLine("<EMBEDDEDDATA mmedaddress=\"${z.address}\" mmedelementsizebits=\"16\" mmedtypeflags=\"${z.type + 2}\"/>")
                appendLine("<MATH equation=\"${z.equation}\"><VAR id=\"X\"/></MATH></XDFCONSTANT>")
            }
            appendLine("</XDFFORMAT>")
        })
        TestCarFixture().use { fixture ->
            val car = fixture.openCar(EcuPlatform.MED17, bin, xdf, openDraft = true)
            block(fixture, checkNotNull(car.draft).binFile, bytes.array())
        }
    }

    private fun save(image: java.awt.image.BufferedImage, label: String) {
        val folder = File("build/reports/pressure-sensors").apply { mkdirs() }
        ImageIO.write(image, "png", File(folder, "$label.png"))
    }
}
