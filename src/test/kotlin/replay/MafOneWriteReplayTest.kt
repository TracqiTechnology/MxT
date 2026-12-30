package replay

import domain.model.me7.Me7Checksum
import domain.port.BinWriteOutcome
import domain.port.CarLogLibraryRepository.ToolLogChoice
import domain.port.ClosedLoopFilterSettings
import domain.port.OpenLoopFilterSettings
import domain.session.StepStatus
import replay.MafPublicCar.KFKHFM
import replay.MafPublicCar.KFMLDMX
import replay.MafPublicCar.MLHFM
import replay.MafPublicCar.MLMAX
import replay.MafPublicCar.Run
import replay.MafPublicCar.word
import java.io.File
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The MAF page's one write on the public 8D0907551M, from a log made so that every byte it may change can be worked
 * out by hand from the stock BIN.
 */
class MafOneWriteReplayTest : ReplayTestBase() {

    /** Eight rows at each of the nineteen breakpoints 196…214, 10 % rich on the trims, in KFKHFM cell 3000 rpm / 50.25 %. */
    private fun curveRuns(stft: Double) = (196..214).map { Run(it, rows = 8, rpm = 3000, load = 50.25, stft = stft) }

    /**
     * One row at each of ten breakpoints, too few for MLHFM, together enough for KFKHFM cell 2000 rpm / 90 %.
     */
    private fun factorRuns(stft: Double) = (300..309).map { Run(it, rows = 1, rpm = 2000, load = 90.0, stft = stft, throttle = 100.0) }

    /** Three rows at breakpoint 430, about 777 kg/h: over MLMAX and within a tenth of KFMLDMX at 4000 rpm, full throttle. */
    private val limitRun = Run(430, rows = 3, rpm = 4000, load = 159.75, stft = 1.0, throttle = 100.0)

    /**
     * MLHFM's correction at breakpoint [i]: 10 % at 196…214, none elsewhere, smoothed with the five-point moving
     * average the guide names.
     */
    private fun correction(i: Int): Double = 0.1 * (i - 2..i + 2).count { it in 196..214 } / 5

    @Test
    fun `one write puts MLHFM, KFKHFM, KFMLDMX and MLMAX into the draft and nothing else`() = MafPublicCar.install().use { car ->
        val stock = MafPublicCar.bin.readBytes()
        MafPublicCar.import(car, MafPublicCar.log(File(car.root, "pull.csv"), curveRuns(1.1) + factorRuns(1.2) + limitRun))

        MafPublicCar.Page(car).use { page ->
            page.readPickedLogs()
            val state = page.await("the proposal is made") { it.proposal.mlmax != null && !it.calculating && !it.readingLogs }
            assertEquals(
                setOf("MLHFM", "KFKHFM", "KFMLDMX", "MLMAX"),
                page.vm.changedMaps(state).map { it.first.tableName }.toSet(),
            )
            assertEquals(StepStatus.READY, page.dot())
            assertEquals(BinWriteOutcome.Success, page.write())
        }

        val written = checkNotNull(MafPublicCar.draft(car)).readBytes()

        for (i in 194..216) {
            val expected = word(stock, MLHFM + 2 * i) * (1 + correction(i))
            assertCount(expected, word(written, MLHFM + 2 * i), "MLHFM[$i]")
        }
        // Cell [row 6][column 4]: the mean of 1.1 over what MLHFM took at each breakpoint.
        val left = (196..214).map { 1.1 / (1 + correction(it)) }.average()
        val curveCell = KFKHFM + 6 * 14 + 4
        assertEquals((unsigned(stock, curveCell) * left).roundToInt(), unsigned(written, curveCell))
        // Cell [row 4][column 8]: MLHFM did not move there, so all 20 % is left.
        val factorCell = KFKHFM + 4 * 14 + 8
        assertEquals((unsigned(stock, factorCell) * 1.2).roundToInt(), unsigned(written, factorCell))

        // Breakpoint 430 is not corrected: its airflow is the stock word, and the limit leaves a tenth above it.
        val airflow = word(stock, MLHFM + 2 * 430)
        assertTrue(airflow > word(stock, MLMAX), "the log runs past MLMAX")
        val limitCell = KFMLDMX + 2 * (7 * 8 + 6)
        assertEquals(ceil(airflow / 0.9).toInt(), word(written, limitCell))
        // The logged voltage is a hair off the breakpoint, and MLMAX is never set below the airflow.
        assertTrue(word(written, MLMAX) in airflow..airflow + 1, "MLMAX ${word(written, MLMAX)}, not $airflow")

        val allowed = listOf(
            MLHFM + 2 * 194 until MLHFM + 2 * 217,
            curveCell..curveCell,
            factorCell..factorCell,
            limitCell..limitCell + 1,
            MLMAX..MLMAX + 1,
        ) + Me7Checksum.checksumByteRanges(written)
        val outside = ReplayOracles.changedOffsets(stock, written).filter { at -> allowed.none { at in it } }
        assertEquals(emptyList(), outside.map { "0x" + it.toString(16) })
    }

    @Test
    fun `writing again into the same draft changes nothing`() = MafPublicCar.install().use { car ->
        MafPublicCar.import(car, MafPublicCar.log(File(car.root, "pull.csv"), curveRuns(1.1) + factorRuns(1.2) + limitRun))

        MafPublicCar.Page(car).use { page ->
            page.readPickedLogs()
            page.await("the proposal is made") { it.proposal.mlmax != null && !it.calculating && !it.readingLogs }
            assertEquals(BinWriteOutcome.Success, page.write())
            val draft = checkNotNull(MafPublicCar.draft(car))
            val first = draft.readBytes()

            val reread = page.await("the draft is read again") {
                !it.rereadPending && !it.calibration.isReading && it.calibration.mapSource == draft &&
                    it.proposal.mlmax != null && !it.calculating && !it.readingLogs
            }

            assertEquals(emptyList(), page.vm.changedMaps(reread).map { it.first.tableName })
            assertNull(page.write())
            assertContentEquals(first, draft.readBytes())
        }
    }

    @Test
    fun `the dot works KFKHFM out with the offset the page does when only the open loop filter names one`() =
        MafPublicCar.install().use { car ->
            MafPublicCar.import(car, MafPublicCar.log(File(car.root, "pull.csv"), curveRuns(1.1)))
            MafPublicCar.import(car, File(ClosedOpenLoopW8.OPEN_LOG))
            MafPublicCar.import(car, File(ClosedOpenLoopW8.AFR_LOG))
            car.fixture.settings.saveOpenLoopSettings(OpenLoopFilterSettings(mlofsKgH = 40.0))

            MafPublicCar.Page(car).use { page ->
                page.readPickedLogs()
                page.await("both loops are corrected from") {
                    it.correction?.open != null && it.correction?.closed != null && !it.calculating && !it.readingLogs
                }
                assertEquals(BinWriteOutcome.Success, page.write())

                page.awaitDot(StepStatus.DONE)
            }
        }

    @Test
    fun `a typed value KFKHFM cannot store refuses the whole write`() {
        MafPublicCar.install().use { car ->
            val stock = MafPublicCar.bin.readBytes()
            MafPublicCar.import(car, MafPublicCar.log(File(car.root, "pull.csv"), curveRuns(1.1)))

            MafPublicCar.Page(car).use { page ->
                page.readPickedLogs()
                val state = page.await("the proposal is made") { it.proposal.kfkhfm != null && !it.calculating && !it.readingLogs }
                val shown = checkNotNull(state.shownKfkhfm)
                val typed = domain.math.map.Map3d(shown).also { it.zAxis[0][0] = 2.5 }
                page.vm.editKfkhfm(typed)

                val outcome = assertIs<BinWriteOutcome.Error>(page.vm.write())

                assertTrue("KFKHFM" in outcome.message, outcome.message)
            }

            assertContentEquals(stock, car.fixture.store.revisionBin(car.id, 0).readBytes())
            MafPublicCar.draft(car)?.let { assertContentEquals(stock, it.readBytes()) }
        }
    }

    @Test
    fun `trims that ask for nothing leave nothing to write`() = MafPublicCar.install().use { car ->
        MafPublicCar.import(car, MafPublicCar.log(File(car.root, "pull.csv"), curveRuns(1.0) + factorRuns(1.0)))

        MafPublicCar.Page(car).use { page ->
            page.readPickedLogs()
            val state = page.await("the proposal is made") { it.proposal.mlmax != null && !it.calculating && !it.readingLogs }

            assertEquals(emptyList(), page.vm.changedMaps(state).map { it.first.tableName })
            assertNull(page.write())
        }

        assertNull(MafPublicCar.draft(car), "no draft was opened")
    }

    @Test
    fun `logs from before a new housing drive no correction and the scaled MLHFM is written alone`() =
        MafPublicCar.install().use { car ->
            val stock = MafPublicCar.bin.readBytes()
            MafPublicCar.import(car, MafPublicCar.log(File(car.root, "pull.csv"), curveRuns(1.1) + limitRun))
            MafPublicCar.saidInFile(car, 73.0)
            MafPublicCar.setHousingOnCar(car, 85.0)

            MafPublicCar.Page(car).use { page ->
                page.readPickedLogs()
                val state = page.await("the starting curve is shown") { it.startingMlhfm != null && !it.readingLogs }

                assertNull(state.correction)
                assertEquals(listOf("MLHFM"), page.vm.changedMaps(state).map { it.first.tableName })
                assertEquals(BinWriteOutcome.Success, page.write())
            }

            val written = checkNotNull(MafPublicCar.draft(car)).readBytes()
            val area = (85.0 / 73.0).pow(2)
            for (i in 0 until 512) {
                val expected = word(stock, MLHFM + 2 * i) * area
                assertCount(expected, word(written, MLHFM + 2 * i), "MLHFM[$i]")
            }
            val allowed = listOf(MLHFM until MLHFM + 1024) + Me7Checksum.checksumByteRanges(written)
            val outside = ReplayOracles.changedOffsets(stock, written).filter { at -> allowed.none { at in it } }
            assertEquals(emptyList(), outside.map { "0x" + it.toString(16) })
        }

    @Test
    fun `after the new housing's curve is written, logs never correct the parent's curve for the old housing`() =
        MafPublicCar.install().use { car ->
            val runs = curveRuns(1.1)
            val old = MafPublicCar.import(car, MafPublicCar.log(File(car.root, "old.csv"), runs))
            // R1 was flashed with a curve made for the 85 mm housing, and has a log of its own.
            val other = File(car.root, "85mm.bin").apply {
                writeBytes(MafPublicCar.bin.readBytes().also { it[MLHFM + 2 * 400]++ })
            }
            car.fixture.store.importRevision(car.id, other, "85 mm", null, onTheCar = false)
            MafPublicCar.saidInFile(car, 73.0)
            car.fixture.controller.openRevision(1)
            car.edit { it }
            awaitFlow(car.fixture.calibration.state, "R1's calibration") {
                !it.isReading && it.mapSource == car.fixture.store.revisionBin(car.id, 1)
            }
            MafPublicCar.saidInFile(car, 85.0)
            val later = MafPublicCar.import(car, MafPublicCar.log(File(car.root, "new.csv"), runs + limitRun), revision = 1)
            car.fixture.controller.openRevision(0)
            car.edit { it }
            awaitFlow(car.fixture.calibration.state, "R0's calibration") {
                !it.isReading && it.mapSource == car.fixture.store.revisionBin(car.id, 0)
            }
            MafPublicCar.setHousingOnCar(car, 85.0)
            // The log on Rev. 1 marked it on the car, and a pick belongs to the revision on the car.
            for (loop in listOf("closed-loop", "open-loop")) {
                car.fixture.logLibrary.setChoice(car.id, loop, ToolLogChoice(1, setOf(old.id, later.id)))
            }

            MafPublicCar.Page(car).use { page ->
                page.readPickedLogs()
                page.await("the starting curve is shown") { it.startingMlhfm != null && !it.readingLogs }
                assertEquals(BinWriteOutcome.Success, page.write())
                val draft = checkNotNull(MafPublicCar.draft(car))
                val written = draft.readBytes()
                page.await("the draft is read again") {
                    !it.rereadPending && !it.calibration.isReading && it.calibration.mapSource == draft && it.startingMlhfm == null
                }
                page.readPickedLogs()
                val state = page.await("the logs are read") { it.logsOfAnotherHousing == 1 && !it.readingLogs && !it.calculating }

                assertEquals(emptyList(), page.vm.changedMaps(state).map { it.first.tableName })
                assertNull(state.correction)
                assertNull(page.write())
                assertContentEquals(written, draft.readBytes())
                assertNotEquals(StepStatus.READY, page.dot())
            }
        }

    @Test
    fun `while the file's housing is unsaid the logs are still read and nothing can be written`() =
        MafPublicCar.install().use { car ->
            MafPublicCar.import(car, MafPublicCar.log(File(car.root, "pull.csv"), curveRuns(1.1)))
            MafPublicCar.setHousingOnCar(car, 73.0)

            MafPublicCar.Page(car).use { page ->
                page.await("the car's housing is read") { it.housing.onCarMm == 73.0 }
                page.readPickedLogs()
                val state = page.await("the logs are corrected from") { it.correction != null && !it.calculating && !it.readingLogs }

                assertEquals(0, state.logsOfAnotherHousing)
                assertIs<BinWriteOutcome.Error>(page.vm.write())
            }

            assertNull(MafPublicCar.draft(car), "no draft was opened")
        }

    @Test
    fun `the filters saved for each loop before are the ones the page opens with`() = MafPublicCar.install().use { car ->
        val closed = ClosedLoopFilterSettings(minThrottleAngle = 3.0, minRpm = 900.0, maxDerivative = 1.5)
        car.fixture.settings.saveClosedLoopSettings(closed)
        car.fixture.settings.saveOpenLoopSettings(OpenLoopFilterSettings(minThrottleAngle = 70.0, minRpm = 1800.0))
        car.reopen()
        car.fixture.awaitTables()

        MafPublicCar.Page(car).use { page ->
            val state = page.vm.uiState.value
            assertEquals(closed, state.closedSettings)
            assertEquals(70.0 to 1800.0, state.openSettings.minThrottleAngle to state.openSettings.minRpm)
        }
    }

    /** Within one count of the word the arithmetic gives: the writer may round it down. */
    private fun assertCount(expected: Double, written: Int, what: String) =
        assertTrue(abs(written - expected) < 1.0, "$what $written, not $expected")

    private fun unsigned(bytes: ByteArray, at: Int) = bytes[at].toInt() and 0xFF
}
