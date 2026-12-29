package data.logs

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.MapAssignment
import data.project.ProjectStore
import data.repository.AppProjectController
import data.repository.StoreCarLogLibraryRepository
import di.TestDispatcherProvider
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.UnreadableFile
import java.io.File
import java.io.FileInputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A log or revision BIN that was locked during background analysis must not permanently
 * cache an empty analysis: once unlocked while the car is open, analysis retries and
 * populates the real boost cells / BIN fingerprints (#549).
 */
class LockedAnalysisRetryTest {
    @TempDir
    lateinit var root: File

    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val sourceLog = File("example/me7/logs/me7/log_typical_20200825_141742.csv")

    private fun lock(file: File): UnreadableFile.Unreadable {
        val held = UnreadableFile.make(file)
        if (held.skipped) held.close()
        assumeFalse(held.skipped, "this user reads a file whatever its permissions")
        return held
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun TestCoroutineScheduler.at(millis: Long) {
        advanceTimeBy(millis - currentTime)
        runCurrent()
    }

    @Test
    fun `a log locked during analysis gets its real boost cells once unlocked while the car is open`() {
        val project = ProjectStore(File(root, "p-log"))
        val customer = project.addCustomer("You")
        val car = project.createCar(customer.id, "S4", EcuPlatform.ME7, bin, CarDefinitions(), null, null)
        val controller = AppProjectController(project)
        val clock = TestCoroutineScheduler()
        val library = StoreCarLogLibraryRepository(controller, TestDispatcherProvider(StandardTestDispatcher(clock)))
        try {
            controller.openCar(car.id)
            val imported = (library.import(car, 0, listOf(sourceLog)).single() as ImportResult.Imported).log
            // Discovery already succeeded when importing; now lock the stored copy before analysis reads it.
            val locked = lock(imported.file)
            try {
                val initial = library.analysisSnapshot(car)
                assertTrue(!initial.ready, "initial snapshot waits for background analysis")
                clock.runCurrent()

                val whileLocked = library.analysisSnapshot(car)
                assertTrue(whileLocked.ready, "a locked log must not leave analysis stuck unready")
                assertEquals(emptyMap(), whileLocked.boostCells[imported.id], "locked log has no boost cells yet")

                // Repeated polling and backoff ticks while still locked must not spin changes in a loop.
                val tickWhileLocked = library.changes.value
                repeat(3) { library.analysisSnapshot(car) }
                clock.at(15_000)
                assertEquals(tickWhileLocked, library.changes.value, "still-locked retries must not bump changes")
            } finally {
                locked.close()
            }

            // Once unlocked, the scheduled retry picks up the real boost cells without any file change.
            clock.at(40_000)
            val afterUnlock = library.analysisSnapshot(car)
            assertTrue(afterUnlock.ready)
            val cells = assertNotNull(afterUnlock.boostCells[imported.id], "boost cells map present")
            assertTrue(cells.isNotEmpty(), "unlocked log must be re-analyzed and yield real boost cells")
        } finally {
            library.close()
            controller.close()
        }
    }

    @Test
    fun `a revision BIN locked during analysis gets its fueling fingerprint once unlocked while the car is open`() {
        val project = ProjectStore(File(root, "p-bin"))
        val customer = project.addCustomer("You")
        val setup = CarSetup(maps = mapOf(CalibrationMapSlot.KRKTE.storageKey to MapAssignment("KRKTE", null, null)))
        val car0 = project.createCar(customer.id, "S4", EcuPlatform.ME7, bin, CarDefinitions(), null, null, setup = setup)
        project.importRevision(car0.id, bin, "Rev 1", null, onTheCar = true)
        val car = project.cars.value.single { it.id == car0.id }
        val defs = FileInputStream(xdf).use { XdfParser.parseToList(it) }.second
        val tables = FileInputStream(bin).use { BinParser.parseToList(it, defs) }
        val calState = MutableStateFlow(CalibrationState(tableDefinitions = defs, tables = tables))
        val controller = AppProjectController(project)
        val clock = TestCoroutineScheduler()
        val library = StoreCarLogLibraryRepository(
            controller = controller,
            dispatchers = TestDispatcherProvider(StandardTestDispatcher(clock)),
            calibrationState = { calState },
        )
        try {
            controller.openCar(car.id)
            // Populate cached 5120 platform detection for both revisions before locking R1.bin.
            library.analysisSnapshot(car)
            clock.runCurrent()

            // Fresh analyzer on the same store so R1.bin is uncached when locked.
            val freshLibrary = StoreCarLogLibraryRepository(
                controller = controller,
                dispatchers = TestDispatcherProvider(StandardTestDispatcher(clock)),
                calibrationState = { calState },
            )
            try {
                val r1Bin = project.revisionBin(car.id, 1)
                val locked = lock(r1Bin)
                try {
                    freshLibrary.analysisSnapshot(car)
                    clock.runCurrent()

                    val whileLocked = freshLibrary.analysisSnapshot(car)
                    assertTrue(whileLocked.ready, "a locked BIN must not leave analysis stuck unready")
                    val rev0FpWhileLocked = whileLocked.correctionFingerprints[CorrectionMapGroup.FUELING]?.get(0)
                    val rev1FpWhileLocked = whileLocked.correctionFingerprints[CorrectionMapGroup.FUELING]?.get(1)
                    assertNotNull(rev0FpWhileLocked, "unlocked R0.bin must already have its fueling fingerprint")
                    assertEquals(null, rev1FpWhileLocked, "locked R1.bin has no fingerprint yet")
                } finally {
                    locked.close()
                }

                // Once R1.bin is unlocked, the scheduled retry computes its fingerprint and marks R0/R1 agreeing.
                clock.at(10_000)
                val afterUnlock = freshLibrary.analysisSnapshot(car)
                assertTrue(afterUnlock.ready)
                val rev1FpAfter = afterUnlock.correctionFingerprints[CorrectionMapGroup.FUELING]?.get(1)
                assertNotNull(rev1FpAfter, "unlocked R1.bin must produce a fueling fingerprint")
                assertEquals(setOf(0, 1), afterUnlock.fuelAgreeingRevisions, "R0 and R1 share the same BIN bytes")
            } finally {
                freshLibrary.close()
            }
        } finally {
            library.close()
            controller.close()
        }
    }

    @Test
    fun `closing the car stops analysis retries and reopening restarts them`() {
        val project = ProjectStore(File(root, "p-close"))
        val customer = project.addCustomer("You")
        val car = project.createCar(customer.id, "S4", EcuPlatform.ME7, bin, CarDefinitions(), null, null)
        val controller = AppProjectController(project)
        val clock = TestCoroutineScheduler()
        val library = StoreCarLogLibraryRepository(
            controller = controller,
            dispatchers = TestDispatcherProvider(StandardTestDispatcher(clock)),
        )
        try {
            controller.openCar(car.id)
            val imported = (library.import(car, 0, listOf(sourceLog)).single() as ImportResult.Imported).log
            val locked = lock(imported.file)
            try {
                library.analysisSnapshot(car)
                clock.runCurrent()
                controller.closeCar()
            } finally {
                locked.close()
            }

            // Unlocked while closed: retries were cancelled, so advancing time must not populate cells.
            clock.at(600_000)
            assertEquals(emptyMap(), library.analysisSnapshot(car).boostCells[imported.id], "no retry while closed")

            // Reopening the car and requesting a snapshot restarts retries and populates real boost cells.
            controller.openCar(car.id)
            library.analysisSnapshot(car)
            clock.at(610_000)
            val cells = assertNotNull(library.analysisSnapshot(car).boostCells[imported.id])
            assertTrue(cells.isNotEmpty(), "reopening the car must restart analysis retries")
        } finally {
            library.close()
            controller.close()
        }
    }
}
