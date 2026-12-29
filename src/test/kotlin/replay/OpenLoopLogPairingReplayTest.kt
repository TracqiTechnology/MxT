package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import data.logs.ImportResult
import data.model.EcuPlatform
import domain.port.CarLogLibraryRepository
import domain.port.CalibrationMapSlot
import domain.port.OpenLoopFilterSettings
import org.junit.jupiter.api.Tag
import replay.RevisionLogsInteractions.screenText
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.textUnderTag
import replay.RevisionLogsInteractions.toolLogsLabel
import support.OpenLoopPair
import support.runReplayUiTest
import ui.navigation.NavigationState
import ui.screens.logs.resolveToolLogs
import ui.screens.logs.LogTool
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Open Loop pairs the car's ME7 logs with the Zeitronix log of the same drive, refuses every other pair, and lets the
 * user align a pair by hand. The pulls and offsets are those `src/test/resources/openloop/open_loop_pairing.py` finds.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class OpenLoopLogPairingReplayTest : ReplayTestBase() {

    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")

    /** Of another year than the Zeitronix export: 172 WOT rows in open loop, none of them measured by it. */
    private val otherDrive = File("example/me7/logs/me7/me7logger.csv")

    private fun openLoop(
        logs: Map<Int, List<File>>,
        onTheCar: Int = 0,
        session: SkikoComposeUiTest.() -> Unit,
    ) {
        LogsCar.install(EcuPlatform.ME7, bin, xdf, partNumber = "8D0907551M").use { car ->
            car.fixture.awaitDefs(AWAIT_TIMEOUT_MS)
            car.fixture.applyProfile(car.fixture.controller.defaultProfiles.value.first { it.ecuPlatform == EcuPlatform.ME7.name })
            car.fixture.settings.saveOpenLoopSettings(OpenLoopFilterSettings())
            for (number in 1..onTheCar) car.fixture.store.importRevision(car.id, bin, "Revision $number", flashedOn = null, onTheCar = true)
            car.edit { it }
            for ((revision, files) in logs) {
                val results = car.fixture.logLibrary.import(car.car, revision, files)
                assertTrue(results.all { it is ImportResult.Imported }, "importing into R$revision: $results")
            }
            val nav = NavigationState()
            runReplayUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), nav, fixture = car.fixture)
                runOnUiThread { nav.openStep(CalibrationStepId.MAF) }
                waitUntil(timeoutMillis = 60_000) { car.fixture.findMap(CalibrationMapSlot.MLHFM) != null }
                session()
            }
        }
    }

    private fun SkikoComposeUiTest.shiftField(): String =
        onNodeWithTag("ol-align-shift").fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun SkikoComposeUiTest.awaitText(tag: String, what: String, ok: (String) -> Boolean): String {
        runCatching { waitUntil(timeoutMillis = 60_000) { textUnderTag(tag)?.let(ok) == true } }
        val text = textUnderTag(tag)
        assertTrue(text != null && ok(text), "$what: $tag shows '$text' on ${screenText()}")
        return text
    }

    /** Whether open loop corrects anything, as the MLHFM view's card states it; comes back to the Logs view. */
    private fun SkikoComposeUiTest.awaitCorrection(enabled: Boolean) {
        onNodeWithTag("maf-tab-0").performClick()
        waitForIdle()
        fun corrected() = textUnderTag("maf-open-percent")?.endsWith("%") == true
        runCatching { waitUntil(timeoutMillis = 60_000) { corrected() == enabled } }
        assertEquals(enabled, corrected(), "an open-loop correction: ${textUnderTag("maf-open-percent")}")
        onNodeWithTag("maf-tab-2").performClick()
        waitForIdle()
    }

    /**
     * Twenty seconds of the drive around its second pull, from a computer whose clock was a minute fast: too short for
     * RPM alone, and not within the clocks' tolerance.
     */
    private fun shortLogOnAFastClock(): File {
        val short = File("src/test/resources/openloop/log_derived_openloop_rkukg.csv")
        assertTrue(short.isFile, "fixture missing: ${short.path}")
        val text = short.readText(Charsets.ISO_8859_1)
        assertTrue("10:14:23.299" in text, "the log states its start")
        return tempFile("clock_fast.csv", text.replace("10:14:23.299", "10:15:23.299"))
    }

    private fun tempFile(name: String, text: String): File {
        val dir = Files.createTempDirectory("mxt-ol-clock").toFile().also { it.deleteOnExit() }
        return File(dir, name).also { it.deleteOnExit(); it.writeText(text, Charsets.ISO_8859_1) }
    }

    @Test
    fun `an ME7 log is paired with the Zeitronix log another revision holds`() {
        openLoop(mapOf(0 to listOf(OpenLoopPair.WIDEBAND_LOG), 1 to listOf(OpenLoopPair.ME7_LOG)), onTheCar = 1) {
            onNodeWithTag("maf-tab-2").performClick()
            awaitText("ol-match-0", "the pair") {
                it == "${OpenLoopPair.ME7_LOG.name}: 5 of 5 open-loop pulls measured by ${OpenLoopPair.WIDEBAND_LOG.name}"
            }
            assertEquals("1 log from Rev. 1", toolLogsLabel())
            assertEquals("1 log from Rev. 0", toolLogsLabel("tool-logs-afr"))
            awaitCorrection(enabled = true)
            // Five pulls in one colour share one legend entry.
            for (name in listOf("Desired AFR", "Actual AFR")) onAllNodesWithText(name).assertCountEquals(1)
            onNodeWithTag("ol-log-tab-1").performClick()
            for (name in listOf("Measured airflow", "Estimated airflow")) onAllNodesWithText(name).assertCountEquals(1)
            onNodeWithTag("ol-log-tab-0").performClick()

            onNodeWithTag("ol-match-align-0").performClick()
            // 37 rpm over the drive, the clocks 0.21 s apart (18863.299 on the clock, 18863.091 by RPM).
            val status = awaitText("ol-align-status", "the fit") { it.startsWith("RPM within ") }
            assertTrue(status.startsWith("RPM within 37 rpm over "), status)
            assertEquals("-0.21", shiftField())
            onNodeWithTag("ol-align-auto").assertIsNotEnabled()
        }
    }

    @Test
    fun `a Zeitronix log of another drive is refused with the reason and corrects nothing`() {
        openLoop(mapOf(0 to listOf(otherDrive, OpenLoopPair.WIDEBAND_LOG))) {
            onNodeWithTag("maf-tab-2").performClick()
            awaitText("ol-match-0", "the refusal") {
                Regex(
                    Regex.escape(otherDrive.name) + ": \\d+ open-loop pulls?, no matching Zeitronix log. " +
                        Regex.escape(OpenLoopPair.WIDEBAND_LOG.name) + ": .+"
                ).matches(it)
            }
            awaitCorrection(enabled = false)

            // The Alignment tab opens for a refused pair too, says why, and an aligned clock does not make it a match.
            onNodeWithTag("ol-match-align-0").performClick()
            awaitText("ol-align-status", "the refusal") { it.startsWith("Refused: ") }
            onNodeWithTag("ol-align-shift").performTextReplacement("0.1")
            awaitText("ol-align-status", "the refusal at a shift by hand") { it.startsWith("Refused: ") }
            awaitCorrection(enabled = false)
        }
    }

    @Test
    fun `a pair whose clocks disagree is aligned by hand and given back to the automatic match`() {
        val fast = shortLogOnAFastClock()
        openLoop(mapOf(0 to listOf(fast, OpenLoopPair.WIDEBAND_LOG))) {
            onNodeWithTag("maf-tab-2").performClick()
            awaitText("ol-match-0", "the refusal") {
                it.startsWith("clock_fast.csv: 1 open-loop pull, no matching Zeitronix log. ${OpenLoopPair.WIDEBAND_LOG.name}: ")
            }
            awaitCorrection(enabled = false)

            onNodeWithTag("ol-log-tab-2").performClick()
            awaitText("ol-align-status", "the refusal") { it.startsWith("Refused: ") }
            assertEquals("0.00", shiftField(), "it starts where the clocks agree")
            // The minute, and the 0.2 s the clocks are apart.
            onNodeWithTag("ol-align-shift").performTextReplacement("-60.2")
            awaitText("ol-align-status", "aligned by hand") { it.startsWith("RPM within ") }
            awaitCorrection(enabled = true)

            // A step moves the shift the field shows.
            onNodeWithTag("ol-align-step0.1").performClick()
            runCatching { waitUntil(timeoutMillis = 30_000) { shiftField() == "-60.10" } }
            assertEquals("-60.10", shiftField(), "one step")
            awaitText("ol-align-status", "still the same drive") { it.startsWith("RPM within ") }

            onNodeWithTag("ol-log-tab-0").performClick()
            awaitText("ol-match-0", "the pair by hand") {
                it == "clock_fast.csv: 1 of 1 open-loop pull measured by ${OpenLoopPair.WIDEBAND_LOG.name}"
            }

            onNodeWithTag("ol-log-tab-2").performClick()
            waitUntil(timeoutMillis = 30_000) { tagExists("ol-align-auto") }
            onNodeWithTag("ol-align-auto").performClick()
            awaitText("ol-align-status", "back to automatic") { it.startsWith("Refused: ") }
            awaitCorrection(enabled = false)
        }
    }

    @Test
    fun `the Alignment tab stays on the pair the user shifts`() {
        // The same export without its first minute: another file of the same drive, so either could be shown first.
        val lines = OpenLoopPair.WIDEBAND_LOG.readLines(Charsets.ISO_8859_1)
        val first = lines.indexOfFirst { it.startsWith("05:14:12") }
        assertTrue(first > 0, "the export starts at 05:14:12")
        val cut = tempFile("zeitronix_cut.csv", (lines.take(first) + lines.drop(first + 600)).joinToString("\r\n"))

        openLoop(mapOf(0 to listOf(shortLogOnAFastClock(), OpenLoopPair.WIDEBAND_LOG, cut))) {
            onNodeWithTag("maf-tab-2").performClick()
            awaitText("ol-match-0", "both are refused") { "no matching Zeitronix log" in it }
            onNodeWithTag("ol-log-tab-2").performClick()
            awaitText("ol-align-status", "the refusal") { it.startsWith("Refused: ") }
            val shown = textUnderTag("ol-align-wideband")
            // So far off that this pair fits worst of the two.
            onNodeWithTag("ol-align-shift").performTextReplacement("5000")
            awaitText("ol-align-status", "the pair at that shift") { it == "Refused: the logs don't overlap" }
            waitForIdle()
            assertEquals(shown, textUnderTag("ol-align-wideband"), "the pair being shifted")
            assertEquals("5000", shiftField())
        }
    }

    @Test
    fun `Zeitronix logs come from every revision until the user picks some`() {
        LogsCar.install(EcuPlatform.ME7, bin, xdf, partNumber = "8D0907551M").use { car ->
            val library = car.fixture.logLibrary
            car.fixture.store.importRevision(car.id, bin, "Revision 1", flashedOn = null, onTheCar = true)
            car.edit { it }
            val cut = tempFile("zeitronix_cut.csv", OpenLoopPair.WIDEBAND_LOG.readLines(Charsets.ISO_8859_1).dropLast(100).joinToString("\r\n"))
            library.import(car.car, 0, listOf(OpenLoopPair.WIDEBAND_LOG, otherDrive))
            library.import(car.car, 1, listOf(cut, OpenLoopPair.ME7_LOG))
            fun read(tool: LogTool) = resolveToolLogs(car.car, tool, library).logs.map { it.name }

            assertEquals(listOf(OpenLoopPair.ME7_LOG.name), read(LogTool.MAF), "ME7 logs are those of the revision on the car")
            assertEquals(listOf(OpenLoopPair.WIDEBAND_LOG.name, cut.name), read(LogTool.OPEN_LOOP_AFR))

            val pick = library.list(car.id, 0).single { it.name == OpenLoopPair.WIDEBAND_LOG.name }.id
            library.setChoice(car.id, LogTool.OPEN_LOOP_AFR.key, CarLogLibraryRepository.ToolLogChoice(1, setOf(pick)))
            assertEquals(listOf(OpenLoopPair.WIDEBAND_LOG.name), read(LogTool.OPEN_LOOP_AFR))
            library.resetChoice(car.id, LogTool.OPEN_LOOP_AFR.key)
            assertEquals(listOf(OpenLoopPair.WIDEBAND_LOG.name, cut.name), read(LogTool.OPEN_LOOP_AFR))
        }
    }
}
