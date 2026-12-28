package ui.screens.a2lecu

import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextReplacement
import data.parser.xdf.TableDefinition
import data.parser.a2l.EcuEntry
import domain.port.A2lToolsGateway
import org.koin.dsl.module
import replay.FakeFileChooser
import replay.LoggerInteractions.textsUnderTag
import replay.ReplayHarness
import replay.ReplayTestBase
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.textUnderTag
import support.OldStyleA2l
import ui.screens.logger.SubPageCar
import ui.screens.logger.SubPageCar.awaitTag
import ui.screens.logger.SubPageCar.fieldText
import ui.screens.logger.SubPageCar.press
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** "Make from an A2L": what it takes from the car and from the Logger's `.ecu`, and what a failed save leaves. */
@OptIn(ExperimentalTestApi::class)
class A2lToEcuPageTest : ReplayTestBase() {

    private class FakeA2lTools(private val refusal: Exception? = null) : A2lToolsGateway {
        var parses = 0
        var header: List<String>? = null

        override fun parseA2lForEcu(file: File): A2lToolsGateway.A2lEcuBuildResult {
            parses++
            return A2lToolsGateway.A2lEcuBuildResult(
                compuMethodCount = 1_200,
                measurementCount = 3,
                entries = listOf(
                    EcuEntry("nmot_w", "EngineSpeed", 0x380B26, 2, 0, "rpm", 0, 0, 0.25, 0.0, "Engine speed"),
                    EcuEntry("fzdash", "", 0x380C8E, 1, 0, "-", 0, 1, 128.0, 0.0, "Divisor"),
                ),
            )
        }

        override fun writeEcuAndDefaultCfgs(
            entries: List<EcuEntry>, ecuFile: File, partNumber: String, swNumber: String, engineId: String,
        ): Triple<File, File, Pair<Int, Int>> {
            refusal?.let { throw it }
            header = listOf(partNumber, swNumber, engineId)
            return Triple(File(ecuFile.parentFile, "none_basic.cfg"), File(ecuFile.parentFile, "none_ldrpid.cfg"), 0 to 0)
        }

        override fun generateXdf(tableDefinitions: List<TableDefinition>, title: String): String = ""
    }

    private val temp = Files.createTempDirectory("mxt-a2l-page-").toFile()
    private val carA2l = File(temp, "car.a2l").apply { writeText("a2l") }
    private val currentEcu = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.ecu").absoluteFile

    @AfterTest
    fun cleanUp() { temp.deleteRecursively() }

    private fun run(tools: FakeA2lTools, chooser: FakeFileChooser, test: SkikoComposeUiTest.() -> Unit) =
        SubPageCar.run(module { single<A2lToolsGateway> { tools } }, chooser, a2l = carA2l) { _ -> test() }

    @Test
    fun `the car gives the A2L and part number, the Logger's ecu the software number and engine`() {
        val tools = FakeA2lTools()
        val saved = File(temp, "made.ecu")
        val chooser = FakeFileChooser(openAnswers = listOf(currentEcu), saveAnswers = listOf(saved))
        run(tools, chooser) {
            press("logger-edit-signals")
            press("logger-ecu-choose")
            awaitTag("logger-variables-count", "70 variables · 25 logged")
            press("logger-ecu-picker")
            press("logger-ecu-from-a2l")

            awaitTag("a2l-ecu-parsed", "1,200 COMPU_METHODs · 3 MEASUREMENTs")
            assertEquals("car.a2l", textsUnderTag("a2l-ecu-source").first())
            assertEquals("2 variables", textUnderTag("a2l-ecu-count"))
            // As written in the header of the canonical .ecu.
            assertEquals(SubPageCar.PART_NUMBER, fieldText("a2l-ecu-part-number"))
            assertEquals("1037360857", fieldText("a2l-ecu-sw-number"))
            assertEquals("2.7l V6/5VT", fieldText("a2l-ecu-engine-id"))
            assertEquals("1/128", textsUnderTag("a2l-ecu-row-fzdash")[5])

            onNodeWithTag("a2l-ecu-engine-id").performTextReplacement("2.7T")
            press("a2l-ecu-save")
            waitUntil(timeoutMillis = 30_000) { tools.header != null }
            assertEquals(listOf(SubPageCar.PART_NUMBER, "1037360857", "2.7T"), tools.header)
            assertEquals("ME7_1037360857.ecu", chooser.saveSuggestions.single())
        }
    }

    @Test
    fun `a save that fails says why and keeps what was read, also after the page was left`() {
        val tools = FakeA2lTools(refusal = IOException("disk full"))
        run(tools, FakeFileChooser(saveAnswers = listOf(File(temp, "made.ecu")))) {
            press("logger-edit-signals")
            press("logger-ecu-from-a2l")
            awaitTag("a2l-ecu-parsed", "1,200 COMPU_METHODs · 3 MEASUREMENTs")
            press("a2l-ecu-save")
            awaitTag("a2l-ecu-error", "Could not save: disk full")

            press("variables-back")
            assertTrue(!tagExists("a2l-ecu-page"))
            assertEquals("No .ecu file chosen yet", textUnderTag("logger-variables-empty"))
            press("logger-ecu-from-a2l")
            assertEquals("2 variables", textUnderTag("a2l-ecu-count"))
            assertEquals(1, tools.parses, "the car's A2L is read once")
        }
    }

    @Test
    fun `a car given another A2L has that one read`() {
        val tools = FakeA2lTools()
        val other = File(temp, "other.a2l").apply { writeText("a2l") }
        run(tools, FakeFileChooser()) {
            press("logger-edit-signals")
            press("logger-ecu-from-a2l")
            awaitTag("a2l-ecu-parsed", "1,200 COMPU_METHODs · 3 MEASUREMENTs")

            val fixture = ReplayHarness.currentFixture()
            fixture.store.updateCar(fixture.openCar!!.id) { it.copy(definitions = it.definitions.copy(a2l = other.absolutePath)) }
            waitUntil(timeoutMillis = 30_000) { textsUnderTag("a2l-ecu-source").firstOrNull() == "other.a2l" }
            waitForIdle()
            assertEquals(2, tools.parses)
        }
    }

    @Test
    fun `an A2L whose addresses MxT cannot read says so, and one with IF_DATA lines lists them`() {
        val blocks = File(temp, "blocks.a2l").apply { writeText(OldStyleA2l.noReadableAddress) }
        val lines = File(temp, "lines.a2l").apply { writeText(OldStyleA2l.lineForm) }
        // The app's own parser, not a fake.
        SubPageCar.run(module {}, FakeFileChooser(openAnswers = listOf(lines)), a2l = blocks) { _ ->
            press("logger-edit-signals")
            press("logger-ecu-from-a2l")
            awaitTag("a2l-ecu-error", "No addresses MxT can read")
            assertTrue(!tagExists("a2l-ecu-empty") && !tagExists("a2l-ecu-parsed"))
            onNodeWithTag("a2l-ecu-save").assertIsNotEnabled()

            press("a2l-ecu-source")
            press("a2l-ecu-source-choose")
            awaitTag("a2l-ecu-parsed", "1 COMPU_METHODs · 1 MEASUREMENTs")
            assertEquals(listOf("ext_word", "", "0x381234", "2"), textsUnderTag("a2l-ecu-row-ext_word").take(4))
            assertTrue(!tagExists("a2l-ecu-error"))
            onNodeWithTag("a2l-ecu-save").assertIsEnabled()
        }
    }

    @Test
    fun `the maker opens without a feature maturity label`() {
        run(FakeA2lTools(), FakeFileChooser()) {
            press("logger-edit-signals")
            press("logger-ecu-from-a2l")
            onNodeWithTag("a2l-ecu-page").assertExists()
            onNodeWithText("Alpha", ignoreCase = true, useUnmergedTree = true).assertDoesNotExist()
            onNodeWithText("Beta", ignoreCase = true, useUnmergedTree = true).assertDoesNotExist()
        }
    }
}
