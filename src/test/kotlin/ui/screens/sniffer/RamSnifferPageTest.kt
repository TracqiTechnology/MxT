package ui.screens.sniffer

import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import data.sniffer.RamVariable
import data.sniffer.SignatureDatabase
import data.sniffer.SniffResult
import data.sniffer.SnifferState
import domain.port.RamSnifferGateway
import kotlinx.coroutines.flow.MutableStateFlow
import org.koin.dsl.module
import replay.FakeFileChooser
import replay.LoggerInteractions.textsUnderTag
import replay.ReplayHarness
import replay.ReplayTestBase
import replay.RevisionLogsInteractions.markUnderTag
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.textUnderTag
import support.OldStyleA2l
import ui.navigation.CarSection
import ui.screens.logger.SubPageCar
import ui.screens.logger.SubPageCar.awaitTag
import ui.screens.logger.SubPageCar.fieldText
import ui.screens.logger.SubPageCar.press
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.LocalDate
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** "Find addresses in a BIN" over an engine whose answers the test chooses. */
@OptIn(ExperimentalTestApi::class)
class RamSnifferPageTest : ReplayTestBase() {

    /** Seven reference variables, five of them found, at these confidences. */
    private class FakeSniffer(private val refusal: Exception? = null) : RamSnifferGateway {
        override val state = MutableStateFlow(SnifferState())
        var scans = 0
        var exported: List<String>? = null

        private val database = SignatureDatabase(
            platform = EcuPlatform.ME7,
            referenceId = "fake",
            variables = ('a'..'g').associate { "var_$it" to RamVariable(name = "var_$it", address = 0x380000, size = 1) },
            signatures = ('a'..'g').associate { "var_$it" to emptyList() },
        )

        override suspend fun buildFromDamos(ref: File, bin: File, platform: EcuPlatform) = database
        override suspend fun buildFromEcu(ref: File, bin: File, platform: EcuPlatform) = database
        override suspend fun buildFromA2l(ref: File, bin: File, platform: EcuPlatform) = database

        override suspend fun sniff(targetBin: File, db: SignatureDatabase): List<SniffResult> {
            scans++
            return listOf("var_a" to 0.996, "var_b" to 0.91, "var_c" to 0.843, "var_d" to 0.729, "var_e" to 0.55)
                .mapIndexed { index, (name, confidence) -> SniffResult(name, 0x380100L + index, confidence, 3, 2, emptyMap()) }
        }

        override fun exportToEcuAndCfg(
            results: List<SniffResult>, db: SignatureDatabase, ecuFile: File,
            partNumber: String, swNumber: String, engineId: String,
        ): Pair<Int, File> {
            refusal?.let { throw it }
            exported = results.map { it.variableName }
            return results.size to File(ecuFile.parentFile, "none_basic.cfg")
        }
    }

    private val temp = Files.createTempDirectory("mxt-sniffer-page-").toFile()
    private val reference = File(temp, "reference.dam").apply { writeText("reference") }
    private val referenceBin = File(temp, "reference.bin").apply { writeText("bin") }

    @AfterTest
    fun cleanUp() { temp.deleteRecursively() }

    private fun run(
        sniffer: FakeSniffer, chooser: FakeFileChooser = FakeFileChooser(openAnswers = listOf(reference, referenceBin)),
        withBin: Boolean = true, test: SkikoComposeUiTest.(ui.navigation.NavigationState) -> Unit,
    ) = SubPageCar.run(module { single<RamSnifferGateway> { sniffer } }, chooser, withBin = withBin) { nav ->
        press("logger-edit-signals")
        press("logger-ecu-from-bin")
        test(nav)
    }

    private fun SkikoComposeUiTest.chooseReference() {
        press("sniffer-reference")
        press("sniffer-reference-bin")
    }

    @Test
    fun `only the addresses at the chosen confidence are counted and saved, and the others stay, dimmed`() {
        val sniffer = FakeSniffer()
        val saved = File(temp, "found.ecu")
        run(sniffer, FakeFileChooser(openAnswers = listOf(reference, referenceBin), saveAnswers = listOf(saved))) {
            assertEquals(SubPageCar.PART_NUMBER, fieldText("sniffer-part-number"))
            chooseReference()
            awaitTag("sniffer-found", "5 of 7 found")
            assertEquals("Rev. 0 · 8D0907551M-0002", textsUnderTag("sniffer-target").first())
            assertEquals("7 signature sets from 7 variables", textUnderTag("sniffer-built"))

            // Over 90 % is chosen to start with: 99.6 and 91.0.
            awaitTag("sniffer-count", "2 variables")
            assertNull(markUnderTag("sniffer-row-var_b"))
            assertEquals("Below Over 90 %, not saved", markUnderTag("sniffer-row-var_c"))
            assertEquals(listOf("var_c", "0x380102", "84.3 %", "3", "2"), textsUnderTag("sniffer-row-var_c"))

            press("sniffer-confidence-all")
            awaitTag("sniffer-count", "5 variables")
            assertNull(markUnderTag("sniffer-row-var_e"))

            press("sniffer-confidence-60")
            awaitTag("sniffer-count", "4 variables")
            assertNull(markUnderTag("sniffer-row-var_c"))
            assertEquals("Below Over 60 %, not saved", markUnderTag("sniffer-row-var_e"))

            press("sniffer-save")
            waitUntil(timeoutMillis = 30_000) { sniffer.exported != null }
            assertEquals(listOf("var_a", "var_b", "var_c", "var_d"), sniffer.exported)
        }
    }

    @Test
    fun `the chosen files, the results and the filter are still there after the page and the Logger were left`() {
        val sniffer = FakeSniffer()
        run(sniffer) { nav ->
            chooseReference()
            awaitTag("sniffer-found", "5 of 7 found")
            onNodeWithTag("sniffer-filter").performTextReplacement("var_b")

            press("variables-back")
            assertTrue(!tagExists("sniffer-page") && tagExists("logger-variables-empty"))
            press("logger-ecu-from-bin")
            assertEquals("5 of 7 found", textUnderTag("sniffer-found"))

            runOnUiThread { nav.openCarSection(CarSection.Revisions) }
            waitForIdle()
            assertTrue(!tagExists("sniffer-page"))
            runOnUiThread { nav.openCarSection(CarSection.Logger) }
            waitForIdle()

            assertEquals("5 of 7 found", textUnderTag("sniffer-found"))
            assertEquals("var_b", fieldText("sniffer-filter"))
            assertTrue(tagExists("sniffer-row-var_b") && !tagExists("sniffer-row-var_a"))
            assertEquals("reference.dam", textsUnderTag("sniffer-reference").first())
            assertEquals(1, sniffer.scans, "coming back does not scan again")
        }
    }

    @Test
    fun `a save that fails says why, stays on the page and leaves the Logger's ecu as it was`() {
        val sniffer = FakeSniffer(refusal = IOException("disk full"))
        val chooser = FakeFileChooser(openAnswers = listOf(reference, referenceBin), saveAnswers = listOf(File(temp, "found.ecu")))
        run(sniffer, chooser) {
            chooseReference()
            awaitTag("sniffer-found", "5 of 7 found")
            press("sniffer-save")
            awaitTag("sniffer-error", "Export failed: disk full")
            press("variables-back")
            assertEquals("No .ecu file chosen yet", textUnderTag("logger-variables-empty"))
        }
    }

    @Test
    fun `a car without a BIN has no target to scan`() {
        val sniffer = FakeSniffer()
        run(sniffer, withBin = false) {
            assertEquals("No BIN in this car", textsUnderTag("sniffer-target").first())
            onNodeWithTag("sniffer-target").assertIsNotEnabled()
            chooseReference()
            awaitTag("sniffer-built", "7 signature sets from 7 variables")
            assertEquals(0, sniffer.scans)
            assertTrue(!tagExists("sniffer-found"))
            onNodeWithTag("sniffer-save").assertIsNotEnabled()
        }
    }

    @Test
    fun `flashing another revision moves the target to its BIN and scans it`() {
        val sniffer = FakeSniffer()
        run(sniffer) {
            chooseReference()
            awaitTag("sniffer-found", "5 of 7 found")
            assertEquals(1, sniffer.scans)

            val fixture = ReplayHarness.currentFixture()
            fixture.store.importRevision(
                fixture.openCar!!.id, File("example/me7/bin/8D0907551M-0002.bin").absoluteFile,
                "Second tune", LocalDate.of(2026, 1, 2), onTheCar = true,
            )
            waitUntil(timeoutMillis = 30_000) { sniffer.scans == 2 }
            waitForIdle()
            assertEquals("Rev. 1 · 8D0907551M-0002", textsUnderTag("sniffer-target").first())
        }
    }

    @Test
    fun `a newer finished revision that waits for its first log is what the sniffer names and scans`() {
        val sniffer = FakeSniffer()
        run(sniffer) {
            chooseReference()
            awaitTag("sniffer-found", "5 of 7 found")
            assertEquals(1, sniffer.scans)

            val fixture = ReplayHarness.currentFixture()
            fixture.store.importRevision(
                fixture.openCar!!.id, File("example/me7/bin/8D0907551M-0002.bin").absoluteFile,
                "Second tune", LocalDate.of(2026, 1, 2), onTheCar = false,
            )
            waitUntil(timeoutMillis = 30_000) { sniffer.scans == 2 }
            waitForIdle()
            assertEquals("Rev. 1 · 8D0907551M-0002", textsUnderTag("sniffer-target").first())
        }
    }

    @Test
    fun `an A2L reference whose addresses MxT cannot read says so and is not scanned`() {
        val sniffer = FakeSniffer()
        val a2l = File(temp, "blocks.a2l").apply { writeText(OldStyleA2l.noReadableAddress) }
        run(sniffer, FakeFileChooser(openAnswers = listOf(a2l, referenceBin))) {
            chooseReference()
            awaitTag("sniffer-error", "No addresses MxT can read")
            assertTrue(!tagExists("sniffer-built") && !tagExists("sniffer-found") && !tagExists("sniffer-empty"))
            assertEquals(0, sniffer.scans)
        }
    }

    @Test
    fun `a revision saved from a draft is named by its own name without a feature maturity label`() {
        run(FakeSniffer()) {
            onNodeWithText("Alpha", ignoreCase = true, useUnmergedTree = true).assertDoesNotExist()
            onNodeWithText("Beta", ignoreCase = true, useUnmergedTree = true).assertDoesNotExist()

            // A finished draft's BIN is named after its own number.
            val draftBin = File(temp, "R1.bin")
            File("example/me7/bin/8D0907551M-0002.bin").copyTo(draftBin)
            val fixture = ReplayHarness.currentFixture()
            fixture.store.importRevision(
                fixture.openCar!!.id, draftBin, "Boost up", LocalDate.of(2026, 1, 2), onTheCar = true,
            )
            waitUntil(timeoutMillis = 30_000) { textsUnderTag("sniffer-target").first() != "Rev. 0 · 8D0907551M-0002" }
            waitForIdle()
            assertEquals("Rev. 1 · Boost up", textsUnderTag("sniffer-target").first())
        }
    }
}
