package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import data.project.draft.DraftCar
import org.junit.jupiter.api.Tag
import support.TestCarFixture
import support.runReplayUiTest
import ui.navigation.CarSection
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * #492: a car opened with a BIN and only a WinOLS CSV must enable Calibration and Simulate on the
 * rail, open those sections without showing "Setup Required", show the Profiles and Maps plates on
 * Setup, and allow writing a real change into a draft BIN.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class CsvOnlyCarReplayTest : ReplayTestBase() {

    private val stockBin = File("example/me7/bin/8D0907551M-0002.bin")
    private val stockCsv = File("example/me7/kp/8D0907551M-20190711.csv")

    @Test
    fun `a car with a BIN and only a WinOLS CSV opens Setup plates, Calibration, Simulate and writes a draft`() {
        assertTrue(stockBin.isFile, "Missing BIN fixture: ${stockBin.path}")
        assertTrue(stockCsv.isFile, "Missing CSV fixture: ${stockCsv.path}")
        val originalBytes = stockBin.readBytes()

        val testFixture = TestCarFixture()
        ReplayHarness.setActiveFixture(testFixture)
        val binCopy = stockBin.copyTo(File(testFixture.root, "551m.bin"))
        val csvCopy = stockCsv.copyTo(File(testFixture.root, "551m.csv"))
        val opened = testFixture.openCar(
            family = EcuPlatform.ME7,
            bin = binCopy,
            winOlsCsv = csvCopy,
            carName = "csv-only",
        )
        testFixture.controller.openRevision(0)
        testFixture.awaitCalibrationState { it.tables.isNotEmpty() }
        val draftCar = DraftCar(opened.car.id, testFixture.store.carDir(opened.car.id))

        runReplayUiTest(size = Size(1440f, 1000f), testTimeout = 5.minutes) {
            val navState = NavigationState().apply {
                syncOpen(hasCustomer = true, hasCar = true)
                openCarSection(CarSection.Setup)
            }
            setContent {
                MxTTheme {
                    testFixture.ProvideKoin {
                        MxTApp(navState = navState)
                    }
                }
            }

            // 1. Setup shows the Profiles and Maps plates (hidden when filesLoaded is false).
            waitUntil("Setup plates for CSV-only car", timeoutMillis = REPARSE_TIMEOUT_MS) {
                onAllNodes(hasTestTag("config-map-count")).fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(
                onAllNodes(hasText("Maps in the definition")).fetchSemanticsNodes().isNotEmpty(),
                "MapsInDefinitionPlate must be shown for a CSV-only car",
            )
            assertTrue(
                onAllNodes(hasText("Profiles")).fetchSemanticsNodes().isNotEmpty(),
                "ProfilesPlate must be shown for a CSV-only car",
            )

            // 2. Rail enables Calibration groups and Simulate.
            onNodeWithTag("rail-sub-Engine Speed").assertIsEnabled()
            onNodeWithTag("rail-sub-Simulate").assertIsEnabled()

            // 3. Simulate opens without "Setup Required".
            onNodeWithTag("rail-sub-Simulate").performClick()
            waitForIdle()
            assertTrue(
                onAllNodes(hasText("Setup Required")).fetchSemanticsNodes().isEmpty(),
                "Simulate must not show Setup Required for a CSV-only car",
            )

            // 4. Calibration (Engine Speed -> Rev Limit) opens without "Setup Required" and writes to a draft.
            onNodeWithTag("rail-sub-Engine Speed").performClick()
            waitUntil("Rev Limit page", timeoutMillis = REPARSE_TIMEOUT_MS) {
                onAllNodes(hasText("Overspeed fault at", substring = true), useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(
                onAllNodes(hasText("Setup Required")).fetchSemanticsNodes().isEmpty(),
                "Calibration must not show Setup Required for a CSV-only car",
            )

            onNode(hasSetTextAction() and (hasTestTag("rev-limit-field") or hasAnyAncestor(hasTestTag("rev-limit-field"))))
                .performScrollTo().performTextReplacement("6960")
            waitForIdle()

            val writeBtn = hasText("Write 3 maps to Rev. 1") and hasClickAction()
            waitUntil("Write button enabled", timeoutMillis = REPARSE_TIMEOUT_MS) {
                onAllNodes(writeBtn and isEnabled()).fetchSemanticsNodes().size == 1
            }
            onNode(writeBtn).performClick()
            waitUntil("Write succeeded", timeoutMillis = REPARSE_TIMEOUT_MS) {
                onAllNodes(hasText("Written successfully", substring = true), useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }

            // The draft on disk: 6960 rpm / 0.25 = 0x6CC0 in NMAX (0x1630A) and in NMAXOG's first word (0x16312), and
            // 7260 rpm / 0.25 = 0x7170 in NMAXF (0x13B52), low byte first. Nothing else but the checksums changes.
            val draft = assertNotNull(testFixture.drafts.draftOf(draftCar), "Write must create draft Rev. 1")
            assertEquals(1, draft.number)
            val after = draft.binFile.readBytes()
            val written = mapOf(
                0x13B52 to 0x70, 0x13B53 to 0x71,
                0x1630A to 0xC0, 0x1630B to 0x6C,
                0x16312 to 0xC0, 0x16313 to 0x6C,
            )
            assertEquals(written, written.keys.associateWith { after[it].toInt() and 0xFF })
            assertEquals(written.keys.toList(), SweepOracles.nonChecksumChangedOffsets(originalBytes, after))
            assertContentEquals(originalBytes, testFixture.store.revisionBin(opened.car.id, 0).readBytes())
        }
    }
}
