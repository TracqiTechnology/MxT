package replay

import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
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
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PressureSensorsLayoutReplayTest : ReplayTestBase() {
    @TempDir
    lateinit var scratch: File

    @Test
    fun wideDarkPreview() = preview(1440, 940, true, 1f)

    @Test
    fun laptopWidthLightPreview() = preview(1440, 940, false, 1f)

    @Test
    fun largeMonitorLightPreview() = preview(2000, 1100, false, 1f)

    @Test
    fun wideLightLargeTextPreview() = preview(1440, 940, false, 1.3f)

    @Test
    fun laptopLightPreview() = preview(1100, 800, false, 1f)

    @Test
    fun laptopDarkLargeTextPreview() = preview(1100, 800, true, 1.3f)

    @Test
    fun aDefinitionWithoutOneConstantOpensAndNamesIt() = page(setOf("PIntkVUs_pADCVltgTrfPresOfs_C")) { _, _, _ ->
        onNodeWithText("PIntkVUs_pADCVltgTrfPresOfs_C is not in this definition").assertExists()
        onNodeWithTag("pressure-sensors-band-missing").assertIsDisplayed()
        onNode(hasText("Write 7 values to Rev. 1") and hasClickAction()).assertIsEnabled()
    }

    @Test
    fun aDefinitionWithNoSensorConstantOffersSetup() {
        val all = PressureSensorsModelTest.analogTables().map { it.first.tableName }.toSet() - setOf("PVDMX", "PSRMX")
        withSyntheticCar(all) { fixture, _, _ ->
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
                    onAllNodes(hasText("Pressure sensor constants are not in this definition")).fetchSemanticsNodes().isNotEmpty()
                }
                assertGreyedWrite("Pressure sensor constants are not in this definition")
                onNodeWithText("Open Setup").assertIsDisplayed()
                save(onRoot().captureToImage().toAwtImage(), "1100x800-light-refusal")
                onNodeWithText("Open Setup").performClick()
                assertTrue(opened)
            }
        }
    }

    @Test
    fun aCarWithNoBinKeepsTheButtonGreyedAndSaysWhy() = withSyntheticCar { _, _, _ ->
        TestCarFixture().use { fixture ->
            fixture.openCar(EcuPlatform.MED17, bin = null, xdf = File(scratch, "public-test.xdf"))
            runReplayUiTest(size = Size(1100f, 800f), density = Density(1f, 1f), paint = true) {
                setContent { fixture.ProvideKoin { MxTTheme(darkTheme = false) { ScreenGround { PressureSensorsScreen {} } } } }
                waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(hasText("No BIN is loaded")).fetchSemanticsNodes().isNotEmpty()
                }
                assertGreyedWrite("No BIN is loaded")
                save(onRoot().captureToImage().toAwtImage(), "1100x800-light-no-bin")
            }
        }
    }

    @Test
    fun constantsThatCannotBeReadGreyTheButtonWithAShortReason() = withSyntheticCar(unit = "psi") { fixture, _, _ ->
        runReplayUiTest(size = Size(1100f, 800f), density = Density(1f, 1f), paint = true) {
            setContent { fixture.ProvideKoin { MxTTheme(darkTheme = false) { ScreenGround { PressureSensorsScreen {} } } } }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                onAllNodes(hasText("Open Setup") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
            }
            // The page lists all ten; the band does not repeat them.
            onNodeWithText("PIntkVUs_facCnvnSlopAdc_C cannot be read as a pressure sensor constant", substring = true)
                .assertExists()
            assertGreyedWrite("No pressure sensor constant can be read")
        }
    }

    private fun ComposeUiTest.assertGreyedWrite(reason: String) {
        onNode(hasText("Write", substring = true) and hasClickAction()).assertIsDisplayed().assertIsNotEnabled()
        onNodeWithTag("write-target-reason").assertIsDisplayed().assertTextEquals(reason)
    }

    /** The most the band can name at once: all eight changed, on the smallest window. */
    @Test
    fun allEightChangedLeaveTheCardsInReach() = withSyntheticCar { fixture, _, _ ->
        runReplayUiTest(size = Size(1100f, 800f), density = Density(1f, 1f), paint = true) {
            setContent {
                fixture.ProvideKoin {
                    MxTTheme(darkTheme = false) {
                        ScreenGround(modifier = Modifier.padding(start = 232.dp)) { PressureSensorsScreen {} }
                    }
                }
            }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                onAllNodes(hasText("Manifold")).fetchSemanticsNodes().isNotEmpty()
            }
            for (card in listOf("manifold", "throttle")) {
                for ((field, text) in listOf("factor" to "1000", "offset" to "-100", "upper" to "4.8", "lower" to "0.5")) {
                    onNodeWithTag("pressure-sensors-$card-$field").performScrollTo().performTextReplacement(text)
                }
            }
            waitForIdle()
            onNodeWithTag("pressure-sensors-manifold-factor").performScrollTo().assertIsDisplayed()
            onNode(hasText("Write 8 values to Rev. 1") and hasClickAction()).assertIsDisplayed()
            save(onRoot().captureToImage().toAwtImage(), "1100x800-light-all-eight")
        }
    }

    @Test
    fun whatCannotBeStoredGreysTheButtonAndSaysWhy() = page { _, _, _ ->
        onNodeWithTag("pressure-sensors-manifold-factor").performTextReplacement("0")
        waitForIdle()
        onNodeWithText("Manifold factor above 0", substring = true).assertExists()
        onNode(hasText("Write", substring = true) and hasClickAction()).assertIsNotEnabled()
    }

    /** At 0.078125 hPa and 0.001 V a count: -621 is stored as count -7949, which is -621.015625, and 4.8004 as 4800. */
    @Test
    fun theBandShowsWhatTheFileWillHold() = page { _, _, _ ->
        onNodeWithTag("pressure-sensors-manifold-offset").performScrollTo().performTextReplacement("-621")
        onNodeWithTag("pressure-sensors-manifold-upper").performScrollTo().performTextReplacement("4,8004")
        waitForIdle()
        val band = hasAnyAncestor(hasTestTag("pressure-sensors-write-band"))
        onNode(hasText("-621.02") and band).assertExists()
        onNode(hasText("4.8000") and band).assertExists()
        // What was typed stays in the fields.
        onNodeWithTag("pressure-sensors-manifold-offset").assertTextEquals("-621")
    }

    /** 4801 counts of 0.001 V in the file, 4.8 typed: one count less, which two decimals do not show. */
    @Test
    fun theBandShowsAChangeOfOneCount() = page(words = ANALOG_WORDS.toMutableList().also { it[7] = 4801 }) { _, _, _ ->
        onNodeWithTag("pressure-sensors-manifold-upper").performScrollTo().performTextReplacement("4.8")
        waitForIdle()
        val band = hasAnyAncestor(hasTestTag("pressure-sensors-write-band"))
        onNode(hasText("4.801") and band).assertExists()
        onNode(hasText("4.800") and band).assertExists()
    }

    /** The manifold factor is stored twice, here as 0.8056640625 and 1.25: only the second changes. */
    @Test
    fun theBandOfADigitalSensor() = page(
        tables = PressureSensorsModelTest.sentTables(), words = SENT_WORDS.toMutableList().also { it[6] = 1024 },
    ) { _, _, _ ->
        // The field already reads 0.8057, so it is edited and typed back.
        for (text in listOf("0.9", "0.8057")) {
            onNodeWithTag("pressure-sensors-manifold-factor").performScrollTo().performTextReplacement(text)
        }
        onNodeWithTag("pressure-sensors-manifold-type").performScrollTo().performTextReplacement("12.0")
        waitForIdle()
        val band = hasAnyAncestor(hasTestTag("pressure-sensors-write-band"))
        // One value, not the same one before and after.
        onAllNodes(hasText("0.8057") and band).assertCountEquals(1)
        onNode(hasText("12") and band).assertExists()
    }

    @Test
    fun tabGoesDownTheManifoldCardThenTheOtherOne() = page { _, _, _ ->
        onNodeWithTag("pressure-sensors-manifold-factor").requestFocus()
        for (next in listOf("manifold-offset", "manifold-upper", "manifold-lower", "throttle-factor", "throttle-offset")) {
            onRoot().performKeyInput { pressKey(Key.Tab) }
            waitForIdle()
            onNodeWithTag("pressure-sensors-$next").assertIsFocused()
        }
    }

    @Test
    fun withoutLimitsThePageOpensAndWritesOnlyTheTypedWords() =
        page(missing = setOf("PVDMX", "PSRMX")) { fixture, draft, original ->
            onNodeWithText("Limit ·", substring = true).assertDoesNotExist()
            mapOf("manifold-factor" to "1250", "manifold-offset" to "-625", "manifold-upper" to "4.8",
                "throttle-lower" to "0.5").forEach { (field, text) ->
                onNodeWithTag("pressure-sensors-$field").performScrollTo().performTextReplacement(text)
            }
            waitForIdle()
            onNode(hasText("Write 4 values to Rev. 1") and hasClickAction()).performClick()
            onNodeWithTag("write-confirm-yes").performClick()
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { fixture.binWriter.commitCount.value == 1L }

            // 1250 / 0.025, -625 / 0.078125, 4.8 V and 0.5 V / 0.001, at the four words of the synthetic file.
            val expected = ByteBuffer.wrap(original.copyOf()).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(28, 50000.toShort()).putShort(32, (-8000).toShort())
                .putShort(44, 4800.toShort()).putShort(48, 500.toShort()).array()
            assertContentEquals(expected, draft.readBytes())
        }

    private fun page(
        missing: Set<String> = emptySet(),
        tables: List<Pair<TableDefinition, Map3d>> = PressureSensorsModelTest.analogTables(),
        words: List<Int> = ANALOG_WORDS,
        check: ComposeUiTest.(TestCarFixture, File, ByteArray) -> Unit,
    ) = withSyntheticCar(missing, tables = tables, words = words) { fixture, draft, original ->
        runReplayUiTest(size = Size(1100f, 800f)) {
            setContent { fixture.ProvideKoin { MxTTheme(darkTheme = false) { ScreenGround { PressureSensorsScreen {} } } } }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                onAllNodes(hasText("Manifold")).fetchSemanticsNodes().isNotEmpty()
            }
            check(fixture, draft, original)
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
                // The file's own manifold top, 3000, is above its limit, 2875: said, and the button stays.
                onNodeWithTag("pressure-sensors-manifold-limit-warning").assertExists()
                val unchanged = hasText("Write 8 values to Rev. 1") and hasClickAction()
                onNode(unchanged).assertIsDisplayed().assertIsEnabled()
                onNodeWithTag("pressure-sensors-manifold-factor").performScrollTo().performTextReplacement("1250")
                onNodeWithTag("pressure-sensors-manifold-offset").performScrollTo().performTextReplacement("-625")
                val action = hasText("Write 2 values to Rev. 1") and hasClickAction()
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
        missing: Set<String> = emptySet(),
        /** Every constant's unit, in place of its own. */
        unit: String? = null,
        tables: List<Pair<TableDefinition, Map3d>> = PressureSensorsModelTest.analogTables(),
        words: List<Int> = ANALOG_WORDS,
        block: (TestCarFixture, File, ByteArray) -> Unit,
    ) {
        val definitions = tables.map { it.first }.filterNot { it.tableName in missing }
        val bytes = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
        words.forEachIndexed { index, word -> bytes.putShort(16 + index * 4, word.toShort()) }
        val bin = File(scratch, "public-test.bin").apply { writeBytes(bytes.array()) }
        val xdf = File(scratch, "public-test.xdf")
        xdf.writeText(buildString {
            appendLine("<XDFFORMAT version=\"1.60\"><XDFHEADER><DEFAULTS lsbfirst=\"1\"/></XDFHEADER>")
            definitions.forEach { table ->
                val z = table.zAxis
                appendLine("<XDFCONSTANT><title>${table.tableName}</title><units>${unit ?: z.unit}</units>")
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

    private companion object {
        /** Synthetic stock at the addresses used by analogTables(), worked out by hand. */
        val ANALOG_WORDS = listOf(30000, -512, 40320, 36000, -7680, 36800, 4500, 4000, 200, 250)

        /** The same for sentTables(): 0.8056640625 / 0.001220703125, -140.625 and 3125 / 0.078125, sensor type 5. */
        val SENT_WORDS = listOf(660, -1800, 5, 40000, 660, -1800, 660, -1800, 5, 40000)
    }
}
