package replay

import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.model.EcuPlatform
import domain.model.fueltrim.FuelTrimSettings
import org.junit.jupiter.api.Tag
import replay.RevisionLogsInteractions.pickFirstDrive
import support.RequiresPrivateTestData
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * The Fuel trim grid (screens.md section 8) on the real 404E: the three views, the inspector's old to new,
 * change and reason, "Keep R0", and "Write N cells to Rev. 1 draft", with bytes and the app's own re-read checked
 * after every write. Stock and OTS Stage 1 BINs; the log is 2024-10-25_17.50.39, whose cells are derived by
 * hand in [FuelTrimW3] (REGRESSION_CELLS).
 *
 * The corrections are computed on R0, the revision the log was taken on, never on the draft's cells (ruling):
 *   (5,5)  31945 * (0.839..0.847) = 26802..27057
 *   (6,3)  31458 * (0.7872..0.7942) = 24764..24984
 *   (9,7), (10,7)  no row qualifies: 32919 and 31957 stay.
 */
@Tag("replay")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class FuelTrimGridReplayTest {

    private val z = FuelTrimW3.INPUT_Z
    private fun at(row: Int, col: Int) = z + (row * 16 + col) * 2

    @Test
    fun `the grid shows R0, the draft and the change, and a write puts only the shown cells in the draft`() {
        val failures = FuelTrimW3.bins.mapNotNull { path ->
            runCatching { session(path) }.exceptionOrNull()?.let { path.substringAfterLast('/') to it }
        }
        if (failures.isNotEmpty()) {
            throw AssertionError(
                failures.joinToString("\n") { (bin, cause) -> "$bin: ${cause.message}" }, failures.first().second
            )
        }
    }

    private fun session(binPath: String) {
        var session: ReplaySession? = null
        try {
            val open = DraftSessions.open(FuelTrimW3.file(FuelTrimW3.XDF), FuelTrimW3.file(binPath), family = EcuPlatform.MED17)
                .also { session = it }
            FuelTrimW3.applyProfile()
            val stock = open.bytes()
            assertEquals(31945, FuelTrimW3.u16(stock, at(5, 5)), "stock (5,5)")
            assertEquals(31458, FuelTrimW3.u16(stock, at(6, 3)), "stock (6,3)")
            CarLogs.open(listOf(FuelTrimW3.fixedGridLog(FuelTrimW3.REGRESSION_LOG)))

            val activeFixture = mutableStateOf(open.fixture)
            runReplayUiTest(testTimeout = 10.minutes) {
                setContent {
                    val f = activeFixture.value
                    key(f) { f.ProvideKoin { FuelTrimOnFileAxesScreen() } }
                }
                awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 1 file(s)") || it.startsWith("Error") }
                assertEquals("1 log from Rev. 0", with(RevisionLogsInteractions) { toolLogsLabel() })
                pickMapSwitch(0) // the offsets below are map switch 0's

                // ── R0 | Draft | Change ──
                for (view in listOf("parent", "draft", "change")) onNodeWithTag("fuel-trim-view-$view").assertExists()
                showView("parent")
                assertEquals(FuelTrimW3.shownText(31945), gridCellText(5, 5), "R0 view (5,5)")
                assertEquals(FuelTrimW3.shownText(31458), gridCellText(6, 3), "R0 view (6,3)")
                assertEquals(FuelTrimW3.shownText(32919), gridCellText(9, 7), "R0 view (9,7)")
                assertOutputCells("regression log", FuelTrimW3.REGRESSION_CELLS)
                showView("change")
                assertTrue(Regex("−1[56]\\.\\d").matches(gridCellText(5, 5).orEmpty()), "change (5,5): ${gridCellText(5, 5)}")
                assertTrue(Regex("−2[01]\\.\\d").matches(gridCellText(6, 3).orEmpty()), "change (6,3): ${gridCellText(6, 3)}")
                assertEquals("·", gridCellText(9, 7), "an unchanged cell shows a dot")
                assertTrue(textOfTag("fuel-trim-legend-min")!!.startsWith("−"), "legend min ${textOfTag("fuel-trim-legend-min")}")

                // ── The inspector: old → new, change, reason in words ──
                selectGridCell(5, 5)
                assertEquals("2,000 rpm · 30 % load", textOfTag("fuel-trim-inspector-title"))
                assertEquals(FuelTrimW3.shownText(31945), textOfTag("fuel-trim-inspector-old"))
                val newValue = textOfTag("fuel-trim-inspector-new")!!.toDouble()
                assertTrue(newValue in 0.8179 - 0.0005..0.8257 + 0.0005, "inspector new (5,5) $newValue")
                assertTrue(Regex("−1[56]\\.\\d %").matches(textOfTag("fuel-trim-inspector-change").orEmpty()))
                // N is the rows that give the cell any weight: rpm between 1750 and 2400 (exclusive) and load between
                // 25.01 and 40.01, after the Funktionsrahmen's learning conditions. Hand-derived from the raw rows by
                // src/test/resources/fueltrim/derive_fuel_trim_counts.py (it also gives the 11 rows / mean -15.54 of
                // the nearest cell that FuelTrimW3 documents): 23 for (5,5), 14 for (6,3).
                val reason = Regex("Corrected from (\\d+) samples averaging −1[56]\\.\\d % trim\\.")
                    .matchEntire(textOfTag("fuel-trim-inspector-reason").orEmpty())
                assertEquals(23, reason?.groupValues?.get(1)?.toInt(), "reason (5,5): ${textOfTag("fuel-trim-inspector-reason")}")
                assertEquals("In Rev. 1 now: " + FuelTrimW3.shownText(31945), textOfTag("fuel-trim-inspector-in-draft"))
                onNodeWithTag("fuel-trim-keep").assertTextEquals("Keep Rev. 0").assertIsEnabled()

                selectGridCell(6, 3)
                assertEquals(
                    14,
                    Regex("Corrected from (\\d+) samples averaging −2[01]\\.\\d % trim\\.")
                        .matchEntire(textOfTag("fuel-trim-inspector-reason").orEmpty())?.groupValues?.get(1)?.toInt(),
                    "reason (6,3): ${textOfTag("fuel-trim-inspector-reason")}"
                )
                selectGridCell(5, 5)

                // A cell no row qualified for: it stays, and says why.
                selectGridCell(9, 7)
                assertEquals("No change", textOfTag("fuel-trim-inspector-change"))
                // #252: the 146 raw rows that reach (9,7) all ask a lambda target of 1.02 or more (counted from the CSV).
                assertEquals(
                    "146 samples here, all lambda target outside stoichiometric",
                    textOfTag("fuel-trim-inspector-reason")
                )
                onNodeWithTag("fuel-trim-keep").assertIsNotEnabled()

                // Cells the rows reach with too little weight (min 3): the reason names the rows and the weight. By
                // derive_fuel_trim_counts.py: (4,6) is reached by 2 rows with weights summing to 0.01, (5,6) by 13 rows
                // summing to 1.05 (the screen's effective weight is that sum less two down-weighted outliers: 1.04).
                selectGridCell(4, 6)
                assertEquals(
                    "Too few consistent samples here to trust a correction (2 samples, effective 0.01)",
                    textOfTag("fuel-trim-inspector-reason")
                )
                assertEquals("No change", textOfTag("fuel-trim-inspector-change"))
                selectGridCell(5, 6)
                val few = Regex("Too few consistent samples here to trust a correction \\((\\d+) samples, effective (\\d\\.\\d\\d)\\)")
                    .matchEntire(textOfTag("fuel-trim-inspector-reason").orEmpty())
                assertEquals(13, few?.groupValues?.get(1)?.toInt(), "reason (5,6): ${textOfTag("fuel-trim-inspector-reason")}")
                assertTrue(few!!.groupValues[2].toDouble() in 1.00..1.06, "effective weight (5,6): ${few.groupValues[2]}")
                onNodeWithTag("fuel-trim-keep").assertIsNotEnabled()
                selectGridCell(5, 5)

                // ── The write button counts the cells that differ from the draft ──
                val n = writeButtonCount() ?: error("no write count: ${textOfTag("fuel-trim-changed-cells")}")
                assertTrue(n >= 2, "(5,5) and (6,3) at least: $n")

                // Keep (5,5) at R0: the count drops by one and the cell shows R0's value in the Draft view.
                selectGridCell(5, 5)
                onNodeWithTag("fuel-trim-keep").performScrollTo().performClick()
                waitForIdle()
                assertEquals(n - 1, writeButtonCount(), "keeping a cell takes it out of the write")
                showView("draft")
                assertEquals(FuelTrimW3.shownText(31945), gridCellText(5, 5), "kept (5,5) shows R0's value")
                selectGridCell(5, 5)
                assertEquals("No change", textOfTag("fuel-trim-inspector-change"))
                onNodeWithTag("fuel-trim-unkeep").assertExists()

                // ── Write (the kept cell excluded): status, bytes, the app's re-read ──
                writeFuelTrim(6)
                onNode(
                    hasText("Written successfully") and hasAnyAncestor(hasTestTag("fuel-trim-write-status")),
                    useUnmergedTree = true
                ).assertExists()
                val written = open.bytes()
                val moved = changedCells(stock, written, setOf(5 to 5))
                assertEquals(n - 1, moved.size, "the draft holds exactly the cells the button counted")
                assertTrue(FuelTrimW3.u16(written, at(6, 3)) in 24764..24984, "(6,3) = stock * f: ${FuelTrimW3.u16(written, at(6, 3))}")
                assertEquals(31945, FuelTrimW3.u16(written, at(5, 5)), "kept (5,5) is R0's word")
                assertEquals(32919, FuelTrimW3.u16(written, at(9, 7)))
                assertEquals(31957, FuelTrimW3.u16(written, at(10, 7)))
                assertSwitch0Write(stock, written)
                open.awaitShownMatchesDisk()
                assertInputShows(mapOf((5 to 5) to 31945, (6 to 3) to FuelTrimW3.u16(written, at(6, 3))))

                // ── Nothing is left to write; "Undo keep" brings (5,5) back, once, at stock * f ──
                awaitTag("fuel-trim-no-cells", 120_000) { it == "Nothing to write" }
                onNode(fuelTrimWriteButton()).assertDoesNotExist()
                selectGridCell(5, 5)
                onNodeWithTag("fuel-trim-unkeep").performScrollTo().performClick()
                waitForIdle()
                assertEquals(1, writeButtonCount(), "one cell differs from the draft now")
                writeFuelTrim(6)
                val again = open.bytes()
                assertTrue(FuelTrimW3.u16(again, at(5, 5)) in 26802..27057, "(5,5) = stock * f, not f squared: ${FuelTrimW3.u16(again, at(5, 5))}")
                assertEquals(
                    listOf(5 to 5), changedCells(written, again, emptySet()),
                    "the second write moves the one cell and no other"
                )
                assertSwitch0Write(written, again)
                open.awaitShownMatchesDisk()
                awaitTag("fuel-trim-no-cells", 120_000) { it == "Nothing to write" }
                // The same logs, written once more, change no byte.
                assertTrue(again.contentEquals(open.bytes()))

                // ── The car after a restart shows what was written ──
                DraftSessions.reopenSameCar(open)
                FuelTrimW3.applyProfile()
                activeFixture.value = open.fixture
                waitForIdle()
                pickMapSwitch(0)
                assertInputShows(mapOf((5 to 5) to FuelTrimW3.u16(again, at(5, 5)), (6 to 3) to FuelTrimW3.u16(again, at(6, 3))))
                assertTrue(again.contentEquals(open.bytes()), "reopening must not change the draft")
            }
        } finally {
            session?.close()
        }
    }

    @Test
    fun `the reason words follow the settings - within the threshold, too few samples`() {
        var session: ReplaySession? = null
        try {
            val open = DraftSessions.open(
                FuelTrimW3.file(FuelTrimW3.XDF), FuelTrimW3.file(FuelTrimW3.bins.first()), family = EcuPlatform.MED17
            ).also { session = it }
            val stock = open.bytes()
            CarLogs.open(listOf(FuelTrimW3.fixedGridLog(FuelTrimW3.REGRESSION_LOG)))

            for ((settings, reason) in listOf(
                // (5,5) trims -15.7 %: a 25 % threshold leaves it alone.
                FuelTrimSettings(trimThresholdPercent = 25.0) to
                    Regex("Trims here were within ±25 %, so the cell stays\\."),
                // A minimum of 1000 samples is more than any cell of the log has.
                FuelTrimSettings(minimumSamples = 1000) to
                    Regex("Too few consistent samples here to trust a correction \\((\\d+) samples, effective \\d+\\.\\d\\d\\)")
            )) {
                FuelTrimW3.applyProfile()
                open.fixture.settings.saveFuelTrimSettings(settings)
                runReplayUiTest(testTimeout = 10.minutes) {
                    setContent { open.fixture.ProvideKoin { FuelTrimOnFileAxesScreen() } }
                    awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 1 file(s)") || it.startsWith("Error") || it.startsWith("Reanalyzed") }
                    selectGridCell(5, 5)
                    val shown = textOfTag("fuel-trim-inspector-reason").orEmpty()
                    assertTrue(reason.matches(shown), "(5,5) with $settings: '$shown'")
                    assertEquals("No change", textOfTag("fuel-trim-inspector-change"))
                    // Nothing to write: the draft is R0's map and no cell is to change.
                    awaitTag("fuel-trim-no-cells", 60_000) { it == "Nothing to write" }
                    onNode(fuelTrimWriteButton()).assertDoesNotExist()
                }
                assertTrue(stock.contentEquals(open.bytes()), "no write was made")
            }
        } finally {
            session?.close()
        }
    }

    @Test
    fun `logs taken on another revision than the draft's parent are refused on screen`() {
        var session: ReplaySession? = null
        try {
            val open = DraftSessions.open(
                FuelTrimW3.file(FuelTrimW3.XDF), FuelTrimW3.file(FuelTrimW3.bins.first()), family = EcuPlatform.MED17
            ).also { session = it }
            FuelTrimW3.applyProfile()
            val origin = DraftSessions.originOf(open)
            val stock = open.bytes()
            // A second revision, R1 (from R0, with another rk_w word: a revision with R0's fueling maps would share
            // its logs with R0): the draft becomes R2 and still starts from R0.
            val other = File.createTempFile("mxt-other-tune", ".bin").also { f ->
                f.deleteOnExit()
                f.writeBytes(otherFuel(stock))
            }
            origin.store.importRevision(origin.car.id, other, "Other tune", null, false, parent = 0)
            other.delete()
            val car = open.fixture.openCar ?: error("no open car")
            open.fixture.logLibrary.import(car, 1, listOf(FuelTrimW3.fixedGridLog(FuelTrimW3.REGRESSION_LOG))).forEach {
                check(it is data.logs.ImportResult.Imported) { "import: $it" }
            }
            open.fixture.drafts.open(origin.car)

            runReplayUiTest(testTimeout = 10.minutes) {
                setContent { open.fixture.ProvideKoin { FuelTrimOnFileAxesScreen() } }
                pickFirstDrive(1)
                awaitTag("fuel-trim-base-refused", 120_000) { it.isNotEmpty() }
                val said = textOfTag("fuel-trim-base-refused").orEmpty()
                assertTrue(
                    said.startsWith("These logs were taken on Rev. 1, but the draft Rev. 2 starts from Rev. 0."),
                    "Fuel Trim must explain the mismatch between the log revision and the draft base",
                )
                onNode(fuelTrimWriteButton()).assertIsNotEnabled()
            }
            assertTrue(stock.contentEquals(open.bytes()), "nothing was written")
        } finally {
            session?.close()
        }
    }

    /**
     * Captain ruling (uncorrected cells): new = the logs' revision's cell for a cell with no correction, so a cell
     * an earlier pass corrected goes back to R0 when the same logs no longer correct it. The first pass writes at
     * the default threshold; the second runs on the same draft with the threshold at 25 %, which leaves every
     * cell of the regression log alone (its largest trim is -20.9 %).
     */
    @Test
    fun `a cell an earlier pass corrected goes back to R0 when this pass no longer corrects it`() {
        var session: ReplaySession? = null
        try {
            val open = DraftSessions.open(
                FuelTrimW3.file(FuelTrimW3.XDF), FuelTrimW3.file(FuelTrimW3.bins.first()), family = EcuPlatform.MED17
            ).also { session = it }
            FuelTrimW3.applyProfile()
            val stock = open.bytes()
            CarLogs.open(listOf(FuelTrimW3.fixedGridLog(FuelTrimW3.REGRESSION_LOG)))

            // First pass, default threshold: (5,5) and (6,3) are corrected and written.
            var written = 0
            runReplayUiTest(testTimeout = 10.minutes) {
                setContent { open.fixture.ProvideKoin { FuelTrimOnFileAxesScreen() } }
                awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 1 file(s)") || it.startsWith("Error") }
                pickMapSwitch(0)
                written = writeButtonCount() ?: error("no write count: ${textOfTag("fuel-trim-changed-cells")}")
                writeFuelTrim(6)
                open.awaitShownMatchesDisk()
            }
            val first = open.bytes()
            assertTrue(FuelTrimW3.u16(first, at(5, 5)) in 26802..27057, "(5,5) was corrected: ${FuelTrimW3.u16(first, at(5, 5))}")
            assertEquals(written, changedCells(stock, first, emptySet()).size, "the first pass wrote the cells the button counted")

            // Second pass, threshold 25 %: nothing is corrected. The draft's corrected cells are no longer this
            // pass's, so the grid says "No change" against R0 and the write puts R0's words back.
            open.fixture.settings.saveFuelTrimSettings(FuelTrimSettings(trimThresholdPercent = 25.0))
            runReplayUiTest(testTimeout = 10.minutes) {
                setContent { open.fixture.ProvideKoin { FuelTrimOnFileAxesScreen() } }
                awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 1 file(s)") || it.startsWith("Error") || it.startsWith("Reanalyzed") }
                pickMapSwitch(0)
                showView("draft")
                assertEquals(FuelTrimW3.shownText(31945), gridCellText(5, 5), "the Draft view shows R0's (5,5)")
                showView("change")
                assertEquals("·", gridCellText(5, 5), "no change against R0")
                selectGridCell(5, 5)
                assertEquals("No change", textOfTag("fuel-trim-inspector-change"))
                assertTrue(
                    Regex("Trims here were within ±25 %, so the cell stays\\.").matches(textOfTag("fuel-trim-inspector-reason").orEmpty()),
                    "reason: ${textOfTag("fuel-trim-inspector-reason")}"
                )
                assertEquals(written, writeButtonCount(), "every corrected cell of the draft is to be restored")
                writeFuelTrim(6)
                open.awaitShownMatchesDisk()
                awaitTag("fuel-trim-no-cells", 120_000) { it == "Nothing to write" }
            }
            assertTrue(stock.contentEquals(open.bytes()), "the draft is R0 again, byte for byte")
        } finally {
            session?.close()
        }
    }

    /** The same ruling through "Apply to selected": the revision's tables come back where no correction applies. */
    @Test
    fun `bulk apply puts R0's cells back where this pass no longer corrects them`() {
        var session: ReplaySession? = null
        try {
            val open = DraftSessions.open(
                FuelTrimW3.file(FuelTrimW3.XDF), FuelTrimW3.file(FuelTrimW3.bins.first()), family = EcuPlatform.MED17
            ).also { session = it }
            FuelTrimW3.applyProfile()
            val stock = open.bytes()
            CarLogs.open(listOf(FuelTrimW3.fixedGridLog(FuelTrimW3.REGRESSION_LOG)))

            fun applyToAll() = runReplayUiTest(testTimeout = 10.minutes) {
                setContent { open.fixture.ProvideKoin { FuelTrimOnFileAxesScreen() } }
                awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 1 file(s)") || it.startsWith("Error") || it.startsWith("Reanalyzed") }
                tickAllFuelTrimTables()
                waitForIdle()
                writeFuelTrim(FuelTrimW3.RKW_TABLES)
                assertTrue(
                    textOfTag("fuel-trim-bulk-status") == FuelTrimW3.BULK_DONE,
                    "Fuel Trim must report that every selected table was written",
                )
                open.awaitShownMatchesDisk()
            }
            applyToAll()
            val first = open.bytes()
            assertTrue(FuelTrimW3.u16(first, at(5, 5)) in 26802..27057, "(5,5) was corrected: ${FuelTrimW3.u16(first, at(5, 5))}")

            open.fixture.settings.saveFuelTrimSettings(FuelTrimSettings(trimThresholdPercent = 25.0))
            applyToAll()
            assertTrue(stock.contentEquals(open.bytes()), "every table is R0's again, byte for byte")
        } finally {
            session?.close()
        }
    }

    /**
     * "Change logs" can tick logs of two revisions. A correction is computed against one revision's map, so the
     * screen says so, offers no write and no bulk apply, and the draft is not touched.
     */
    @Test
    fun `logs ticked from two revisions are refused on screen and nothing is written`() {
        var session: ReplaySession? = null
        try {
            val open = DraftSessions.open(
                FuelTrimW3.file(FuelTrimW3.XDF), FuelTrimW3.file(FuelTrimW3.bins.first()), family = EcuPlatform.MED17
            ).also { session = it }
            FuelTrimW3.applyProfile()
            val origin = DraftSessions.originOf(open)
            val stock = open.bytes()
            // R0 holds the regression log (CarLogs puts it in the revision on the car), R1 the warm log.
            CarLogs.open(listOf(FuelTrimW3.fixedGridLog(FuelTrimW3.REGRESSION_LOG)))
            val other = File.createTempFile("mxt-other-tune", ".bin").also { f ->
                f.deleteOnExit()
                f.writeBytes(otherFuel(stock))
            }
            origin.store.importRevision(origin.car.id, other, "Other tune", null, false, parent = 0)
            other.delete()
            val car = open.fixture.openCar ?: error("no open car")
            open.fixture.logLibrary.import(car, 1, listOf(FuelTrimW3.fixedGridLog(FuelTrimW3.WARM_LOG))).forEach {
                check(it is data.logs.ImportResult.Imported) { "import: $it" }
            }
            open.fixture.drafts.open(origin.car)

            runReplayUiTest(testTimeout = 10.minutes) {
                setContent { open.fixture.ProvideKoin { FuelTrimOnFileAxesScreen() } }
                pickFirstDrive(1)
                awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 1 file(s)") || it.startsWith("Error") }
                // Use only the regression log of the revision the draft starts from.
                val regressionLog = File(FuelTrimW3.REGRESSION_LOG).name
                pickFirstDrive(1, false, regressionLog)
                awaitFuelTrimWrite()
                assertEquals("1 log from Rev. 0", with(RevisionLogsInteractions) { toolLogsLabel() })
                assertTrue(writeButtonCount()!! >= 2, "the R0 log gives a write: ${textOfTag("fuel-trim-changed-cells")}")

                // Tick both revisions' logs in Change logs.
                pickFirstDrive(1, true, regressionLog)
                awaitTag("fuel-trim-base-refused", 120_000) { it.isNotEmpty() }
                assertEquals("2 logs · 2 revisions", with(RevisionLogsInteractions) { toolLogsLabel() })
                val expectedRefusal = "These logs come from Rev. 0, Rev. 1. A correction is computed against one revision's map; " +
                    "Change logs and pick logs from one revision."
                assertTrue(
                    textOfTag("fuel-trim-base-refused") == expectedRefusal,
                    "Fuel Trim must explain why logs from different revisions cannot be used together",
                )
                // Both logs are read (the numbers exist), and still no write is offered.
                awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 2 file(s)") || it.startsWith("Error") }
                onNode(fuelTrimWriteButton()).assertIsNotEnabled()
                // Every table, not only the switch's, is refused too.
                tickAllFuelTrimTables()
                waitForIdle()
                onNode(fuelTrimWriteButton()).assertIsNotEnabled()

                // Back to one revision's logs: the refusal goes and the write is offered again.
                pickFirstDrive(1, false, regressionLog)
                waitForIdle()
                assertEquals("1 log from Rev. 0", with(RevisionLogsInteractions) { toolLogsLabel() })
                awaitFuelTrimWrite()
                assertTrue(onAllNodesWithTag("fuel-trim-base-refused").fetchSemanticsNodes().isEmpty(), "the refusal is gone")
            }
            assertTrue(stock.contentEquals(open.bytes()), "nothing was written")
        } finally {
            session?.close()
        }
    }

    /**
     * R1 differs from R0 in a byte outside the fueling maps, so both ran the same rk_w and their logs count together.
     * R2 has another rk_w word: its log is left out, and the logs bar names it.
     */
    @Test
    fun `logs of two revisions with the same fueling maps are read together and written, one with other maps is left out`() {
        var session: ReplaySession? = null
        try {
            val open = DraftSessions.open(
                FuelTrimW3.file(FuelTrimW3.XDF), FuelTrimW3.file(FuelTrimW3.bins.first()), family = EcuPlatform.MED17
            ).also { session = it }
            FuelTrimW3.applyProfile()
            val origin = DraftSessions.originOf(open)
            val stock = open.bytes()
            CarLogs.open(listOf(FuelTrimW3.fixedGridLog(FuelTrimW3.REGRESSION_LOG)))
            fun addRevision(name: String, bytes: ByteArray, parent: Int, onTheCar: Boolean) {
                val bin = File.createTempFile("mxt-revision", ".bin").also { it.deleteOnExit() }
                bin.writeBytes(bytes)
                origin.store.importRevision(origin.car.id, bin, name, null, onTheCar, parent = parent)
                bin.delete()
            }
            addRevision("Same fuel", stock.copyOf().also { it[0x10] = (it[0x10] + 1).toByte() }, parent = 0, onTheCar = true)
            addRevision("Other fuel", otherFuel(stock), parent = 1, onTheCar = false)
            val car = open.fixture.openCar ?: error("no open car")
            for ((revision, log) in listOf(1 to FuelTrimW3.WARM_LOG, 2 to FuelTrimW3.COLD_LOG)) {
                open.fixture.logLibrary.import(car, revision, listOf(FuelTrimW3.file(log))).forEach {
                    check(it is data.logs.ImportResult.Imported) { "import: $it" }
                }
            }
            // The log on the newer Rev. 2 marked it on the car. Rev. 1 is what is flashed here.
            origin.store.setOnTheCar(origin.car.id, 1)
            open.fixture.drafts.open(origin.car)

            runReplayUiTest(testTimeout = 10.minutes) {
                setContent { open.fixture.ProvideKoin { FuelTrimOnFileAxesScreen() } }
                waitUntil("the logs of Rev. 0 and Rev. 1 are read", 120_000) {
                    with(RevisionLogsInteractions) { toolLogsLabel() } == "2 logs · 2 revisions"
                }
                assertEquals("Rev. 2 left out", with(RevisionLogsInteractions) { textUnderTag("tool-logs-warning-0") })
                awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 2 file(s)") || it.startsWith("Error") }
                assertTrue(onAllNodesWithTag("fuel-trim-base-refused").fetchSemanticsNodes().isEmpty(), "no refusal")

                pickMapSwitch(0)
                writeFuelTrim(6, "Rev. 3")
            }
            assertTrue(changedCells(stock, open.bytes(), emptySet()).isNotEmpty(), "the draft's rk_w is corrected")
            assertSwitch0Write(stock, open.bytes())
        } finally {
            session?.close()
        }
    }

    /** [stock] with another word in the Input table's (0,0): a revision that ran another rk_w. */
    private fun otherFuel(stock: ByteArray): ByteArray =
        stock.copyOf().also { it[at(0, 0)] = (it[at(0, 0)] + 1).toByte() }

    /** (row, col) of the cells of the Input table whose word differs between [before] and [after], leaving out [except]. */
    private fun changedCells(before: ByteArray, after: ByteArray, except: Set<Pair<Int, Int>>): List<Pair<Int, Int>> =
        (0 until 16).flatMap { r -> (0 until 16).map { c -> r to c } }
            .filter { (r, c) -> (r to c) !in except && FuelTrimW3.u16(before, at(r, c)) != FuelTrimW3.u16(after, at(r, c)) }

}
