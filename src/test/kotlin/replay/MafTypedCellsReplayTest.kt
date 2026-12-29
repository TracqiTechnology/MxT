package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.project.draft.DraftCar
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.session.StepStatus
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.MAF
import replay.ComposeInteractions.editCell
import replay.FuelingBandTestHelpers.clickFuelingBandWrite
import replay.FuelingBandTestHelpers.isBandWriteEnabled
import replay.RevisionLogsInteractions.markUnderTag
import replay.MafPublicCar.KFKHFM
import replay.MafPublicCar.MLHFM
import replay.MafPublicCar.Run
import replay.MafPublicCar.word
import support.runReplayUiTest
import ui.navigation.CarSection
import ui.navigation.NavigationState
import ui.screens.maf.MafUiState
import java.io.File
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A cell typed over the MAF page's proposal and written is the tuner's answer: while the car is open, the page, opened
 * again or not, and the Guided steps dot leave it alone, until the draft, the logs or the filters change. On the public
 * 8D0907551M, whose KFKHFM is one byte of 0.007813 a cell.
 */
@OptIn(ExperimentalTestApi::class)
class MafTypedCellsReplayTest : ReplayTestBase() {

    /** Eight rows at each breakpoint 196…214, 10 % rich on the trims: enough for MLHFM and KFKHFM cell [6][4]. */
    private val runs = (196..214).map { Run(it, rows = 8, rpm = 3000, load = 50.25, stft = 1.1) }

    @Test
    fun `written typed KFKHFM cells are not proposed again`() = withLog { car, stock ->
        // One cell the logs propose a value for, and one they say nothing about.
        val typed = mapOf((6 to 4) to 140, (0 to 0) to 150)
        typed.forEach { (cell, raw) -> assertNotEquals(raw, stock[at(cell)].toInt() and 0xFF, "stock holds $cell already") }
        lateinit var draft: File

        MafPublicCar.Page(car).use { page ->
            page.readPickedLogs()
            val state = page.await("the proposal is made") { it.proposal.kfkhfm != null && !it.calculating && !it.readingLogs }
            val shown = Map3d(checkNotNull(state.shownKfkhfm))
            typed.forEach { (cell, raw) -> shown.zAxis[cell.first][cell.second] = raw * 0.007813 }
            page.vm.editKfkhfm(shown)
            assertEquals(2, page.vm.uiState.value.kfkhfmEdits?.count)

            assertEquals(BinWriteOutcome.Success, page.write())
            draft = checkNotNull(MafPublicCar.draft(car))
            val reread = page.readAgain(draft)

            assertNull(reread.kfkhfmEdits, "nothing is left by hand")
            assertNothingToWrite(page, reread)

            val written = draft.readBytes()
            typed.forEach { (cell, raw) -> assertEquals(raw, written[at(cell)].toInt() and 0xFF, "KFKHFM $cell") }
            assertOpensWithNothingToWrite(page, draft, written)
        }
    }

    @Test
    fun `a written typed MLHFM point is not proposed again`() = withLog { car, stock ->
        val raw = word(stock, MLHFM + 2 * 205) + 500
        lateinit var draft: File

        MafPublicCar.Page(car).use { page ->
            page.readPickedLogs()
            val state = page.await("the proposal is made") { it.proposal.mlmax != null && !it.calculating && !it.readingLogs }
            val curve = Map3d(checkNotNull(state.shownMlhfm)).also { it.zAxis[205][0] = raw * 0.1 }
            page.vm.editMlhfm(curve)

            assertEquals(BinWriteOutcome.Success, page.write())
            draft = checkNotNull(MafPublicCar.draft(car))
            val reread = page.readAgain(draft)

            assertNull(reread.editedMlhfm, "nothing is left by hand")
            assertNothingToWrite(page, reread)

            val written = draft.readBytes()
            assertEquals(raw, word(written, MLHFM + 2 * 205))
            assertOpensWithNothingToWrite(page, draft, written)
        }
    }

    @Test
    fun `a point typed without logs is not left by hand once written`() = MafPublicCar.install().use { car ->
        val raw = word(MafPublicCar.bin.readBytes(), MLHFM + 2 * 205) + 500

        MafPublicCar.Page(car).use { page ->
            val state = page.await("the file's curve is shown") { it.shownMlhfm != null && it.tables.kfkhfm != null }
            page.vm.editMlhfm(Map3d(checkNotNull(state.shownMlhfm)).also { it.zAxis[205][0] = raw * 0.1 })

            assertEquals(BinWriteOutcome.Success, page.write())
            val reread = page.readAgain(checkNotNull(MafPublicCar.draft(car)))

            assertNull(reread.editedMlhfm)
            assertEquals(emptyList(), page.vm.changedMaps(reread).map { it.first.tableName })
        }
        assertEquals(raw, word(checkNotNull(MafPublicCar.draft(car)).readBytes(), MLHFM + 2 * 205))
    }

    @Test
    fun `other logs are proposed from again, the typed cell included`() = withLog { car, stock ->
        MafPublicCar.Page(car).use { page ->
            val draft = page.writeTypedCell(car, 140)
            val more = (320..329).map { Run(it, rows = 1, rpm = 5000, load = 90.0, stft = 1.2) }
            MafPublicCar.import(car, MafPublicCar.log(File(car.root, "more.csv"), more))
            page.openAgain()

            page.assertProposesTypedCellAgain(draft)
        }
    }

    @Test
    fun `other filters are proposed from again, the typed cell included`() = withLog { car, _ ->
        MafPublicCar.Page(car).use { page ->
            val draft = page.writeTypedCell(car, 140)
            page.vm.saveClosedLoopSettings(page.vm.uiState.value.closedSettings.copy(minRpm = 900.0))

            page.assertProposesTypedCellAgain(draft)
        }
    }

    @Test
    fun `a draft discarded and made again does not take over what was typed`() = withLog { car, stock ->
        MafPublicCar.Page(car).use { page ->
            // The file's own value typed over the proposal, which a new draft from the same file holds as well.
            val own = stock[at(6 to 4)].toInt() and 0xFF
            val draft = page.writeTypedCell(car, own)
            assertEquals(StepStatus.DONE, page.dot())

            val drafted = DraftCar(car.id, car.fixture.store.carDir(car.id))
            checkNotNull(car.fixture.drafts.discard(drafted))
            page.await("the draft is gone") { it.calibration.mapSource != draft && !it.calibration.isReading }
            car.fixture.drafts.create(drafted)
            page.await("the new draft is read") {
                it.calibration.mapSource == MafPublicCar.draft(car) && !it.calibration.isReading
            }
            page.openAgain()

            page.assertProposesTypedCellAgain(checkNotNull(MafPublicCar.draft(car)))
        }
    }

    @Test
    fun `a written curve of another polynomial degree is not proposed again`() = withLog { car, _ ->
        assertFitStaysWritten(car, degree = 4, monotone = false)
    }

    @Test
    fun `a written monotone curve is not proposed again`() = withLog { car, _ ->
        // A parabola through the public curve falls at its low end, which Monotone levels out.
        assertFitStaysWritten(car, degree = 2, monotone = true)
    }

    @Test
    fun `a point typed over a fitted curve is not proposed again`() = withLog { car, stock ->
        val raw = word(stock, MLHFM + 2 * 205) + 500

        MafPublicCar.Page(car).use { page ->
            page.readPickedLogs()
            page.fit(degree = 4, monotone = false)
            page.vm.editMlhfm(Map3d(checkNotNull(page.vm.uiState.value.shownMlhfm)).also { it.zAxis[205][0] = raw * 0.1 })

            assertEquals(BinWriteOutcome.Success, page.write())
            val draft = checkNotNull(MafPublicCar.draft(car))
            assertNothingToWrite(page, page.readAgain(draft))

            val written = draft.readBytes()
            assertEquals(raw, word(written, MLHFM + 2 * 205))
            assertOpensWithNothingToWrite(page, draft, written)
        }
    }

    @Test
    fun `other filters are proposed from again, without the fit that was written`() = withLog { car, _ ->
        MafPublicCar.Page(car).use { page ->
            page.readPickedLogs()
            page.fit(degree = 4, monotone = false)
            assertEquals(BinWriteOutcome.Success, page.write())
            page.readAgain(checkNotNull(MafPublicCar.draft(car)))

            page.vm.saveClosedLoopSettings(page.vm.uiState.value.closedSettings.copy(minRpm = 900.0))
            val state = page.await("the logs are corrected from again") {
                !it.calculating && it.closedSettings.minRpm == 900.0 && it.calculation?.inputs?.closedSettings?.minRpm == 900.0
            }

            val correction = checkNotNull(state.correction)
            assertEquals(correction.correctedMlhfm, correction.fitMlhfm, "the logs' own curve is offered")
            assertTrue("MLHFM" in page.vm.changedMaps(state).map { it.first.tableName })
            page.awaitDot(StepStatus.READY)
        }
    }

    @Test
    fun `Reset goes back from a written fit to the logs' own curve, on the page and on the dot`() = withLog { car, stock ->
        val raw = word(stock, MLHFM + 2 * 205) + 500
        MafPublicCar.Page(car).use { page ->
            page.readPickedLogs()
            page.fit(degree = 4, monotone = false)
            // One point typed over the fit, and a KFKHFM cell, which this Reset does not concern.
            page.vm.editMlhfm(Map3d(checkNotNull(page.vm.uiState.value.shownMlhfm)).also { it.zAxis[205][0] = raw * 0.1 })
            page.vm.editKfkhfm(Map3d(checkNotNull(page.vm.uiState.value.shownKfkhfm)).also { it.zAxis[0][0] = 150 * 0.007813 })
            assertEquals(BinWriteOutcome.Success, page.write())
            val draft = checkNotNull(MafPublicCar.draft(car))
            assertNothingToWrite(page, page.readAgain(draft))

            page.vm.resetEditedMlhfm()

            assertOffersOwnCurve(page, page.vm.uiState.value)
            page.awaitDot(StepStatus.READY)

            page.openAgain()
            page.readPickedLogs()
            assertOffersOwnCurve(page, page.await("the logs are corrected from") {
                it.proposal.mlmax != null && !it.readingLogs && !it.calculating
            })

            assertEquals(BinWriteOutcome.Success, page.write())
            assertNothingToWrite(page, page.readAgain(draft))
            assertEquals(150, draft.readBytes()[at(0 to 0)].toInt() and 0xFF, "the KFKHFM cell typed before stays")
        }
    }

    @Test
    fun `a wideband log that cannot be read takes a written fit off the page as it does off the dot`() = withLog { car, _ ->
        MafPublicCar.Page(car).use { page ->
            page.readPickedLogs()
            page.fit(degree = 4, monotone = false)
            assertEquals(BinWriteOutcome.Success, page.write())
            assertNothingToWrite(page, page.readAgain(checkNotNull(MafPublicCar.draft(car))))

            // Other picked logs than the fit was written from, though they bring no data.
            val unreadable = File(car.root, "wideband.csv").apply { writeText("not a log") }
            page.vm.onAfrLogsChanged("unreadable", listOf(unreadable))

            assertOffersOwnCurve(page, page.await("the log is refused") { it.afrProblem != null && !it.calculating })

            page.vm.onAfrLogsChanged("none", emptyList())
            assertNothingToWrite(page, page.await("the log is taken out") { it.afrProblem == null && !it.calculating })
        }
    }

    @Test
    fun `another fit asked for after a write stays until it is written`() = withLog { car, _ ->
        MafPublicCar.Page(car).use { page ->
            page.readPickedLogs()
            page.fit(degree = 4, monotone = false)
            assertEquals(BinWriteOutcome.Success, page.write())
            val draft = checkNotNull(MafPublicCar.draft(car))
            val written = checkNotNull(page.readAgain(draft).shownMlhfm)
            page.vm.updatePolynomialDegreeText("3")
            page.vm.fitPolynomial()
            val asked = checkNotNull(page.vm.uiState.value.shownMlhfm)
            assertNotEquals(written, asked, "the page shows the fit asked for")
            assertEquals("3", page.vm.uiState.value.polynomialDegreeText)

            // The page takes its inputs again without any of them having changed the curve.
            page.vm.saveClosedLoopSettings(page.vm.uiState.value.closedSettings)
            assertEquals(asked, page.await("the page is settled") { !it.calculating }.shownMlhfm)

            assertEquals(BinWriteOutcome.Success, page.write())
            assertNothingToWrite(page, page.readAgain(draft))
            assertEquals("3", page.vm.uiState.value.polynomialDegreeText)
        }
    }

    private fun assertOffersOwnCurve(page: MafPublicCar.Page, state: MafUiState) {
        val own = checkNotNull(state.correction).correctedMlhfm
        assertEquals(own, state.shownMlhfm, "the logs' own curve is offered, without the point typed over the fit")
        assertEquals(own, state.correction?.fitMlhfm, "the chart shows no fit")
        assertTrue("MLHFM" in page.vm.changedMaps(state).map { it.first.tableName })
    }

    @Test
    fun `Reset beside MLHFM is there while a fit is applied, written or not`() = withLog { car, _ ->
        val nav = NavigationState()
        runReplayUiTest(size = Size(1440f, 1900f)) {
            showCarApp(FakeFileChooser(), nav, fixture = car.fixture)
            runOnUiThread { check(nav.openStep(MAF, "MLHFM")) }
            waitUntil("the logs produce a page write", timeoutMillis = 30_000) { isBandWriteEnabled("maf-write-band") }
            onNodeWithTag("mlhfm-reset").assertDoesNotExist()

            onNodeWithTag("maf-fit-mlhfm").performClick()
            awaitTag("mlhfm-reset")
            onNodeWithTag("mlhfm-reset").performClick()
            waitUntil("nothing is left to reset", timeoutMillis = 30_000) {
                onAllNodes(hasTestTag("mlhfm-reset")).fetchSemanticsNodes().isEmpty()
            }

            onNodeWithTag("maf-fit-mlhfm").performClick()
            awaitTag("mlhfm-reset")
            clickFuelingBandWrite("maf-write-band")
            waitUntil("the dot says done", timeoutMillis = 30_000) { markUnderTag("step-MAF") == "Written" }
            assertEquals(false, isBandWriteEnabled("maf-write-band"), "the page offers to write again")

            onNodeWithTag("mlhfm-reset").performClick()
            waitUntil("the logs' own curve can be written", timeoutMillis = 30_000) { isBandWriteEnabled("maf-write-band") }
            onNodeWithTag("mlhfm-reset").assertDoesNotExist()
        }
    }

    /** Fits, writes, and expects neither the page, opened again or not, nor the dot to offer the logs' own curve. */
    private fun assertFitStaysWritten(car: LogsCar, degree: Int, monotone: Boolean) {
        MafPublicCar.Page(car).use { page ->
            page.readPickedLogs()
            page.fit(degree, monotone)

            assertEquals(BinWriteOutcome.Success, page.write())
            val draft = checkNotNull(MafPublicCar.draft(car))
            assertNothingToWrite(page, page.readAgain(draft))

            assertOpensWithNothingToWrite(page, draft, draft.readBytes())
            val state = page.vm.uiState.value
            assertEquals(degree.toString(), state.polynomialDegreeText, "the degree of the curve shown")
            assertEquals(monotone, state.enforceMonotone, "Monotone of the curve shown")
        }
    }

    /** Asks for a fit whose curve is stored as other bytes than the logs' own, and with Monotone than without. */
    private fun MafPublicCar.Page.fit(degree: Int, monotone: Boolean) {
        val plain = await("the proposal is made") { it.proposal.mlmax != null && !it.calculating && !it.readingLogs }
        fun MafUiState.words() = checkNotNull(shownMlhfm).zAxis.map { (it[0] / 0.1).toInt() }
        vm.updatePolynomialDegreeText(degree.toString())
        vm.fitPolynomial()
        val fitted = vm.uiState.value
        assertNull(fitted.fitError)
        assertNotEquals(plain.words(), fitted.words(), "degree $degree changes the curve")
        if (!monotone) return
        vm.setEnforceMonotone(true)
        vm.fitPolynomial()
        assertNotEquals(fitted.words(), vm.uiState.value.words(), "Monotone changes the curve")
    }

    @Test
    fun `the plate says the draft holds a typed cell once it is written`() = withLog { car, _ ->
        val nav = NavigationState()
        runReplayUiTest(size = Size(1440f, 1900f)) {
            showCarApp(FakeFileChooser(), nav, fixture = car.fixture)
            runOnUiThread { check(nav.openStep(MAF, "MLHFM")) }
            waitUntil("the logs produce a page write", timeoutMillis = 30_000) { isBandWriteEnabled("maf-write-band") }

            editCell("kfkhfm-cell-6-4", "1.094")
            awaitTag("kfkhfm-by-hand")
            onNodeWithTag("kfkhfm-by-hand").assertTextEquals("1 by hand")

            clickFuelingBandWrite("maf-write-band")
            awaitTag("kfkhfm-note")
            onNodeWithTag("kfkhfm-note").assertTextEquals("In Rev. 1")
            onNodeWithTag("kfkhfm-by-hand").assertDoesNotExist()
            onNodeWithTag("kfkhfm-reset").assertDoesNotExist()
            waitUntil("the dot says done", timeoutMillis = 30_000) { markUnderTag("step-MAF") == "Written" }

            runOnUiThread { nav.openCarSection(CarSection.Logger) }
            waitForIdle()
            runOnUiThread { check(nav.openStep(MAF, "MLHFM")) }
            awaitTag("kfkhfm-note")
            waitForIdle()
            onNodeWithTag("kfkhfm-note").assertTextEquals("In Rev. 1")
            assertEquals(false, isBandWriteEnabled("maf-write-band"), "the page offers to write again")
            assertEquals("Written", markUnderTag("step-MAF"))
        }
    }

    private fun SkikoComposeUiTest.awaitTag(tag: String) = waitUntil(tag, timeoutMillis = 30_000) {
        onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun at(cell: Pair<Int, Int>) = KFKHFM + cell.first * 14 + cell.second

    private fun MafPublicCar.Page.readAgain(draft: File): MafUiState = await("the draft is read again") {
        !it.rereadPending && !it.calibration.isReading && !it.calibration.isRereadPending &&
            it.calibration.mapSource == draft && !it.calculating && !it.readingLogs
    }

    /** Types [raw] over the proposal of KFKHFM cell [6][4], writes, and returns the draft once it is read back. */
    private fun MafPublicCar.Page.writeTypedCell(car: LogsCar, raw: Int): File {
        readPickedLogs()
        val state = await("the proposal is made") { it.proposal.kfkhfm != null && !it.calculating && !it.readingLogs }
        val shown = Map3d(checkNotNull(state.shownKfkhfm)).also { it.zAxis[6][4] = raw * 0.007813 }
        vm.editKfkhfm(shown)
        assertEquals(1, vm.uiState.value.kfkhfmEdits?.count, "the typed value differs from the proposal")
        assertEquals(BinWriteOutcome.Success, write())
        val draft = checkNotNull(MafPublicCar.draft(car))
        readAgain(draft)
        return draft
    }

    private fun MafPublicCar.Page.assertProposesTypedCellAgain(draft: File) {
        val written = draft.readBytes()[at(6 to 4)].toInt() and 0xFF
        readPickedLogs()
        await("the cell is proposed again") {
            it.calibration.mapSource == draft && !it.readingLogs && !it.calculating && it.proposal.kfkhfm != null &&
                (checkNotNull(it.shownKfkhfm).zAxis[6][4] / 0.007813).roundToInt() != written
        }
        assertTrue("KFKHFM" in vm.changedMaps(vm.uiState.value).map { it.first.tableName })
        awaitDot(StepStatus.READY)
    }

    private fun assertNothingToWrite(page: MafPublicCar.Page, state: MafUiState) {
        assertEquals(state.tables.kfkhfm?.second, state.shownKfkhfm, "the plate shows what the draft holds")
        assertEquals(emptyList(), page.vm.changedMaps(state).map { it.first.tableName })
        assertEquals(StepStatus.DONE, page.dot())
    }

    /** The page opened again over the same draft and logs, the car still open. */
    private fun assertOpensWithNothingToWrite(page: MafPublicCar.Page, draft: File, written: ByteArray) {
        page.openAgain()
        page.readPickedLogs()
        val state = page.await("the logs are corrected from") {
            it.proposal.mlmax != null && !it.readingLogs && !it.calculating
        }
        assertNothingToWrite(page, state)
        assertNull(page.write())
        assertContentEquals(written, draft.readBytes())
    }

    private fun withLog(check: (LogsCar, ByteArray) -> Unit) {
        MafPublicCar.install().use { car ->
            MafPublicCar.import(car, MafPublicCar.log(File(car.root, "pull.csv"), runs))
            check(car, MafPublicCar.bin.readBytes())
        }
    }
}
