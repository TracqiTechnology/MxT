package di

import data.model.EcuPlatform
import data.project.CarDefinitions
import data.project.draft.Draft
import data.project.draft.DraftCar
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FirstDraftCalibrationTransitionTest {
    @TempDir
    lateinit var root: File

    private val stockSource get() = File("example/me7/bin/8D0907551M-0002.bin")
    private val definitionSource get() = File("example/me7/xdf/8D0907551M-20190711.xdf")

    @Test
    fun `only the first write from a picked BIN keeps the loaded maps through its reread`() {
        assertFirstWriteKeepsLoadedMaps(registered = false)
    }

    @Test
    fun `only the first write from a registered revision keeps the loaded maps through its reread`() {
        assertFirstWriteKeepsLoadedMaps(registered = true)
    }

    private fun assertFirstWriteKeepsLoadedMaps(registered: Boolean) {
        withStock(registered) { fixture, car, openedBin, xdf ->
            val initial = fixture.calibration.state.value
            val stockBytes = openedBin.readBytes()
            val draft = whileHoldingParse(fixture) {
                writeFirstDraft(fixture, car).also {
                    val pending = fixture.awaitCalibrationState { state -> state.binFile == it.binFile }
                    assertTrue(pending.isReading)
                    assertEquals(openedBin.canonicalFile, pending.mapSource?.canonicalFile)
                    assertEquals(initial.tables, pending.tables)
                    assertEquals(initial.tableDefinitions, pending.tableDefinitions)
                    val draftBytes = it.binFile.readBytes()
                    assertEquals(
                        BinWriteOutcome.Error("Waiting for the BIN to re-read. Nothing was written."),
                        writeKrkte(fixture, 0.0766),
                    )
                    assertContentEquals(draftBytes, it.binFile.readBytes())
                }
            }
            val written = fixture.awaitCalibrationState { it.mapSource == draft.binFile && !it.isRereadPending }
            assertTrue(written.tables.isNotEmpty())
            assertEquals(BinWriteOutcome.Success, writeKrkte(fixture, 0.0766))
            fixture.awaitCalibrationState { !it.isRereadPending }
            assertContentEquals(stockBytes, openedBin.readBytes())

            val r0 = fixture.store.revisionBin(car.id, 0)
            whileHoldingParse(fixture) {
                fixture.controller.openRevision(0)
                assertMapsCleared(fixture, r0)
            }
            fixture.awaitCalibrationState { it.mapSource == r0 }
            whileHoldingParse(fixture) {
                fixture.drafts.open(car)
                assertMapsCleared(fixture, draft.binFile)
            }
            fixture.awaitCalibrationState { it.mapSource == draft.binFile }

            val otherDefinition = xdf.copyTo(File(root, "other.xdf"))
            val entry = fixture.controller.addDefinition(car.id, CarDefinitions(xdf = otherDefinition.absolutePath))
            whileHoldingParse(fixture) {
                fixture.controller.selectActiveDefinition(entry.id)
                assertMapsCleared(fixture, draft.binFile)
            }
            fixture.awaitCalibrationState { it.mapSource == draft.binFile && it.xdfSource == otherDefinition }

            val otherBin = stockSource.copyTo(File(root, "other-car.bin"))
            whileHoldingParse(fixture) {
                fixture.openCar(
                    family = EcuPlatform.ME7, bin = otherBin, xdf = otherDefinition,
                    awaitParse = false, awaitDefinitions = false,
                )
                assertMapsCleared(fixture, otherBin)
            }
        }
    }

    @Test
    fun `a first draft that cannot be read drops the retained maps and reports a read error`() {
        withStock(registered = true) { fixture, car, _, _ ->
            val definition = assertNotNull(fixture.findMap(CalibrationMapSlot.KRKTE)).first
            val draft = whileHoldingParse(fixture) {
                writeFirstDraft(fixture, car).also {
                    fixture.awaitCalibrationState { state -> state.binFile == it.binFile && state.isReading }
                    assertTrue(it.binFile.delete())
                }
            }
            val failed = fixture.awaitCalibrationState { it.binFile == draft.binFile && it.binParseError != null }
            assertTrue(failed.tables.isEmpty())
            assertNull(failed.mapSource)
            val refusal = assertIs<WriteTarget.Refused>(fixture.binWriter.resolveWriteTarget())
            val value = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0766)))
            assertEquals(BinWriteOutcome.Error(refusal.reason), fixture.binWriter.writeToDraft(definition, value))
        }
    }

    @Test
    fun `switching cars while reading the first draft clears its maps and ends the pending write guard`() {
        withStock(registered = true) { fixture, car, _, xdf ->
            val otherBin = stockSource.copyTo(File(root, "other-car.bin"))
            val other = whileHoldingParse(fixture) {
                val draft = writeFirstDraft(fixture, car)
                fixture.awaitCalibrationState { it.binFile == draft.binFile && it.isReading }
                fixture.openCar(
                    family = EcuPlatform.ME7, bin = otherBin, xdf = xdf,
                    awaitParse = false, awaitDefinitions = false,
                ).also {
                    assertMapsCleared(fixture, otherBin)
                }
            }
            fixture.awaitCalibrationState { it.mapSource == otherBin && !it.isRereadPending }
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            assertEquals(BinWriteOutcome.Success, writeKrkte(fixture, 0.0766))
            assertEquals(other.car.id, assertIs<WriteTarget.ToDraft>(fixture.binWriter.resolveWriteTarget()).draft.carId)
        }
    }

    private fun withStock(registered: Boolean, run: (TestCarFixture, DraftCar, File, File) -> Unit) {
        val picked = stockSource.copyTo(File(root, "picked.bin"))
        val xdf = definitionSource.copyTo(File(root, "definition.xdf"))
        TestCarFixture().use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = picked, xdf = xdf)
            if (registered) fixture.controller.openRevision(0)
            val source = if (registered) requireNotNull(opened.r0Bin) else picked
            fixture.awaitCalibrationState { it.mapSource == source && it.tables.isNotEmpty() }
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            run(fixture, DraftCar(opened.car.id, fixture.store.carDir(opened.car.id)), source, xdf)
        }
    }

    private fun writeFirstDraft(fixture: TestCarFixture, car: DraftCar): Draft {
        assertEquals(BinWriteOutcome.Success, writeKrkte(fixture, 0.0666))
        return assertNotNull(fixture.drafts.draftOf(car))
    }

    private fun writeKrkte(fixture: TestCarFixture, value: Double): BinWriteOutcome {
        val definition = assertNotNull(fixture.findMap(CalibrationMapSlot.KRKTE)).first
        return fixture.binWriter.writeToDraft(definition, Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(value))))
    }

    private fun assertMapsCleared(fixture: TestCarFixture, bin: File) {
        val pending = fixture.awaitCalibrationState { it.binFile == bin && it.isReading }
        assertTrue(pending.tables.isEmpty())
        assertNull(pending.mapSource)
    }

    private fun <T> whileHoldingParse(fixture: TestCarFixture, run: () -> T): T {
        val mutex = fixture.storeCalibration.parseMutex
        runBlocking { mutex.lock() }
        try {
            return run()
        } finally {
            mutex.unlock()
        }
    }
}
