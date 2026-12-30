package data.project

import data.model.EcuPlatform
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProjectStoreTest {

    private val temps = mutableListOf<File>()

    private fun tempDir(): File = Files.createTempDirectory("mxt-store-test").toFile().also { temps += it }

    @AfterTest
    fun cleanUp() {
        temps.forEach { dir -> dir.walkBottomUp().forEach { it.setWritable(true); it.delete() } }
        temps.clear()
    }

    /** A BIN-like file with distinct bytes so a wrong copy cannot compare equal. */
    private fun bin(dir: File, name: String, seed: Int, size: Int = 4096): File =
        File(dir, name).also { f -> f.writeBytes(ByteArray(size) { ((it * 31 + seed) and 0xFF).toByte() }) }

    @Test
    fun `a car file with a key this version does not know still opens`() {
        val root = Files.createTempDirectory("mxt-newer-car").toFile()
        File(root, "cars/newer-car").apply { mkdirs() }.resolve("car.json").writeText(
            """{"id":"newer-car","customerId":"unfiled","name":"S4","family":"ME7","createdAt":"2026-01-01T00:00:00Z",""" +
                """"aFieldOfALaterVersion":3}""",
        )

        assertEquals("S4", ProjectStore(root).cars.value.single().name)
    }

    @Test
    fun `legacy strategy assignments and draft without a definition ID reopen`() {
        val root = tempDir()
        val source = tempDir()
        val bin = File(source, "native.bin").apply { writeBytes(ByteArray(4096).apply { this[0x100] = 31 }) }
        val xdf = File(source, "native.xdf").apply {
            writeText("""<XDFFORMAT version="1.50"><XDFHEADER><BASEOFFSET offset="0" subtract="0"/></XDFHEADER>
                <XDFCONSTANT><title>KRKATE</title><EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="8"/>
                <units>ms/%</units><MATH equation="0.001 * X"><VAR id="X"/></MATH></XDFCONSTANT></XDFFORMAT>""")
        }
        val assignment = MapAssignment("KRKATE", "", "ms/%")
        val slot = domain.port.CalibrationMapSlot.KRKTE_GDI
        val legacySetup = CarSetup(
            maps = mapOf(slot.storageKey to assignment),
            calibrationStrategy = ecu.api.CalibrationStrategy.OEM,
            hardware = CarHardware(pressureSensorsBar = 4),
        )
        val carId = support.TestCarFixture.unconfined(root, deleteRootOnClose = false).use { fixture ->
            val opened = fixture.openCar(EcuPlatform.MED17, bin, xdf, setup = legacySetup, openDraft = true, profileName = Car.NO_PROFILE)
            fixture.store.updateCar(opened.car.id) { it.copy(hack5120 = true, draftHack5120 = true, setup = it.setup.copy(settings = null)) }
            val sidecar = File(opened.draft!!.binFile.parentFile, "draft.json")
            val legacy = kotlinx.serialization.json.Json.parseToJsonElement(sidecar.readText()) as kotlinx.serialization.json.JsonObject
            sidecar.writeText(kotlinx.serialization.json.JsonObject(legacy - "definitionId").toString())
            opened.car.id
        }

        support.TestCarFixture.unconfined(root, deleteRootOnClose = false).use { fixture ->
            fixture.controller.openCar(carId)
            val car = fixture.openCar!!
            val draft = assertNotNull(fixture.workspace.state.value.openDraft)
            assertContentEquals(bin.readBytes(), draft.binFile.readBytes())
            assertEquals(ecu.api.CalibrationStrategy.OEM, car.setup.calibrationStrategy)
            assertEquals(4, car.setup.hardware.pressureSensorsBar)
            assertTrue(car.hack5120)
            assertEquals(true, car.draftHack5120)
            assertEquals(assignment, car.setup.maps[slot.storageKey])
            fixture.awaitTables { maps -> maps.any { it.first.tableName == "KRKATE" } }
            assertEquals(0.031, assertNotNull(fixture.findMap(slot)).second.zAxis[0][0], 1e-9)
        }
    }

    @Test
    fun roundTripSurvivesRestart() {
        val root = tempDir()
        val src = tempDir()
        val stock = bin(src, "stock-A.bin", 1)
        val tuned = bin(src, "tuned-A.bin", 2)

        val store = ProjectStore(root)
        val customer = store.addCustomer("Customer A", "a@example.test")
        val car = store.createCar(
            customer.id, "Test car A", EcuPlatform.ME7, stock,
            CarDefinitions(xdf = "/x/a.xdf"), profileName = "Some profile", partNumber = "PN-1",
        )
        val r1 = store.importRevision(car.id, tuned, "First tune", LocalDate.of(2026, 1, 2), onTheCar = true)

        val reopened = ProjectStore(root)
        assertEquals(listOf(customer), reopened.customers.value)
        val loaded = reopened.cars.value.single()
        assertEquals(car.id, loaded.id)
        assertEquals("Test car A", loaded.name)
        assertEquals(EcuPlatform.ME7, loaded.family)
        assertEquals(stock.absolutePath, loaded.workingBin)
        assertEquals("/x/a.xdf", loaded.definitions.xdf)
        assertEquals("Some profile", loaded.profileName)
        assertEquals("PN-1", loaded.partNumber)
        assertEquals(listOf(0, 1), loaded.revisions.map { it.number })
        assertEquals(r1, loaded.revisions[1])
        assertEquals(0, r1.parent)
        assertEquals("2026-01-02", r1.flashedOn)
        assertTrue(r1.onTheCar)
        assertNull(loaded.revisions[0].parent)
        assertEquals("Stock", loaded.revisions[0].name)
        assertEquals("stock-A.bin", loaded.revisions[0].sourceFileName)
    }

    @Test
    fun revisionsAreCopiesOfTheSourceBytes_andR0IsReadOnly() {
        val root = tempDir()
        val src = tempDir()
        val stock = bin(src, "stock.bin", 7)
        val tuned = bin(src, "tuned.bin", 9)
        val store = ProjectStore(root)
        val customer = store.addCustomer("Customer A")
        val car = store.createCar(customer.id, "Car", EcuPlatform.MED9, stock, CarDefinitions(), null, null)
        store.importRevision(car.id, tuned, "Tune", null, false)

        assertContentEquals(stock.readBytes(), store.revisionBin(car.id, 0).readBytes())
        assertContentEquals(tuned.readBytes(), store.revisionBin(car.id, 1).readBytes())
        assertFalse(store.revisionBin(car.id, 0).canWrite(), "R0 is locked")
        assertTrue(store.revisionLogDir(car.id, 0).isDirectory, "R0's reserved log folder exists")
        assertTrue(store.revisionLogDir(car.id, 1).isDirectory, "R1's reserved log folder exists")
        assertEquals(emptyList(), store.revisionLogDir(car.id, 1).listFiles()!!.toList())
        // The source files are untouched
        assertTrue(stock.canWrite())
    }

    @Test
    fun importParentsTheNewestRevisionAndNumbersOnward() {
        val root = tempDir()
        val src = tempDir()
        val store = ProjectStore(root)
        val customer = store.addCustomer("Customer A")
        val car = store.createCar(customer.id, "Car", EcuPlatform.ME7, bin(src, "s.bin", 1), CarDefinitions(), null, null)
        val r1 = store.importRevision(car.id, bin(src, "a.bin", 2), "A", null, false)
        val r2 = store.importRevision(car.id, bin(src, "b.bin", 3), "B", null, false)
        assertEquals(1, r1.number); assertEquals(0, r1.parent)
        assertEquals(2, r2.number); assertEquals(1, r2.parent)
        store.setRevisionParent(car.id, 2, 0)
        assertEquals(0, store.cars.value.single().revisions.first { it.number == 2 }.parent)
        assertFailsWith<IllegalArgumentException> { store.setRevisionParent(car.id, 0, 1) }
        assertFailsWith<IllegalArgumentException> { store.setRevisionParent(car.id, 2, 2) }
    }

    @Test
    fun setOnTheCarLeavesExactlyOneRevisionFlagged() {
        val root = tempDir()
        val src = tempDir()
        val store = ProjectStore(root)
        val customer = store.addCustomer("Customer A")
        val car = store.createCar(customer.id, "Car", EcuPlatform.ME7, bin(src, "s.bin", 1), CarDefinitions(), null, null)
        store.importRevision(car.id, bin(src, "a.bin", 2), "A", null, onTheCar = true)
        store.importRevision(car.id, bin(src, "b.bin", 3), "B", null, onTheCar = true)
        fun flagged() = store.cars.value.single().revisions.filter { it.onTheCar }.map { it.number }

        assertEquals(listOf(2), flagged(), "importing with 'on the car' clears the previous flag")
        store.setOnTheCar(car.id, 0)
        assertEquals(listOf(0), flagged())
        store.setOnTheCar(car.id, 1)
        assertEquals(listOf(1), flagged())
        assertEquals(listOf(1), ProjectStore(root).cars.value.single().revisions.filter { it.onTheCar }.map { it.number })
        store.setOnTheCar(car.id, null)
        assertEquals(emptyList(), flagged())
        assertFailsWith<IllegalArgumentException> { store.setOnTheCar(car.id, 9) }
    }

    @Test
    fun settersPersistNameFlashedDate() {
        val root = tempDir()
        val src = tempDir()
        val store = ProjectStore(root)
        val customer = store.addCustomer("Customer A")
        val car = store.createCar(customer.id, "Car", EcuPlatform.ME7, bin(src, "s.bin", 1), CarDefinitions(), null, null)
        store.setRevisionName(car.id, 0, "Baseline")
        store.setFlashedOn(car.id, 0, LocalDate.of(2026, 3, 4))
        val loaded = ProjectStore(root).cars.value.single().revisions.single()
        assertEquals("Baseline", loaded.name)
        assertEquals("2026-03-04", loaded.flashedOn)
        store.setFlashedOn(car.id, 0, null)
        assertNull(ProjectStore(root).cars.value.single().revisions.single().flashedOn)
    }

    @Test
    fun aCrashLeavingATmpFileStillReadsTheOldRecord() {
        val root = tempDir()
        val src = tempDir()
        val store = ProjectStore(root)
        val customer = store.addCustomer("Customer A")
        val car = store.createCar(customer.id, "Old name", EcuPlatform.ME7, bin(src, "s.bin", 1), CarDefinitions(), null, null)
        // A crash after the .tmp was written and before it was moved over car.json
        File(store.carDir(car.id), "car.json.tmp").writeText("{ \"id\": \"half written")
        File(root, "projects.json.tmp").writeText("garbage")

        val reopened = ProjectStore(root)
        assertEquals("Old name", reopened.cars.value.single().name)
        assertTrue(reopened.unreadableCars.value.isEmpty())
        // The next write goes through the same path and replaces the leftover
        reopened.updateCar(car.id) { it.copy(name = "New name") }
        assertEquals("New name", ProjectStore(root).cars.value.single().name)
    }

    @Test
    fun aCorruptCarJsonIsListedWithAReasonAndTheRestStillLoads() {
        val root = tempDir()
        val src = tempDir()
        val store = ProjectStore(root)
        val customer = store.addCustomer("Customer A")
        val good = store.createCar(customer.id, "Good car", EcuPlatform.ME7, bin(src, "s.bin", 1), CarDefinitions(), null, null)
        val bad = store.createCar(customer.id, "Bad car", EcuPlatform.ME7, bin(src, "t.bin", 2), CarDefinitions(), null, null)
        File(store.carDir(bad.id), "car.json").writeText("{ this is not json")

        val reopened = ProjectStore(root)
        assertEquals(listOf(good.id), reopened.cars.value.map { it.id })
        val unreadable = reopened.unreadableCars.value.single()
        assertEquals(bad.id, unreadable.directoryName)
        assertTrue(unreadable.reason.isNotBlank(), "a reason is given")
        // Nothing was deleted
        assertTrue(File(reopened.carDir(bad.id), "car.json").isFile)
    }

    @Test
    fun aFailedCopyCreatesNoCarAndLeavesNoPartialFiles() {
        val src = tempDir()
        val blocker = File(src, "not-a-directory").also { it.writeText("x") }
        val store = ProjectStore(File(blocker, "store"))   // a root that can never be created
        assertFailsWith<Exception> { store.addCustomer("Customer A") }
        assertEquals(emptyList(), store.cars.value)

        val root = tempDir()
        val okStore = ProjectStore(root)
        val customer = okStore.addCustomer("Customer A")
        val missing = File(src, "missing.bin")
        assertFailsWith<Exception> {
            okStore.createCar(customer.id, "Car", EcuPlatform.ME7, missing, CarDefinitions(), null, null)
        }
        assertEquals(emptyList(), okStore.cars.value)
        assertEquals(emptyList(), File(root, "cars").listFiles().orEmpty().toList(), "no half-made car folder")
    }

    @Test
    fun aCarNeedsANameAndAnExistingCustomer() {
        val root = tempDir()
        val src = tempDir()
        val store = ProjectStore(root)
        val customer = store.addCustomer("Customer A")
        val stock = bin(src, "s.bin", 1)
        assertFailsWith<IllegalArgumentException> { store.createCar(customer.id, "  ", EcuPlatform.ME7, stock, CarDefinitions(), null, null) }
        assertFailsWith<IllegalArgumentException> { store.createCar("nobody", "Car", EcuPlatform.ME7, stock, CarDefinitions(), null, null) }
        assertFailsWith<IllegalArgumentException> { store.addCustomer("") }
    }

    @Test
    fun customerEmailIsOnlyStoredWhenEntered() {
        val store = ProjectStore(tempDir())
        assertNull(store.addCustomer("No email").email)
        assertNull(store.addCustomer("Blank email", "  ").email)
        assertEquals("b@example.test", store.addCustomer("With email", " b@example.test ").email)
    }

    @Test
    fun lastOpenedAndMigratedFlagsPersist() {
        val root = tempDir()
        val store = ProjectStore(root)
        assertFalse(store.migratedFromPreferences)
        store.lastCustomerId = "c1"; store.lastCarId = "k1"; store.markMigratedFromPreferences()
        val reopened = ProjectStore(root)
        assertEquals("c1", reopened.lastCustomerId)
        assertEquals("k1", reopened.lastCarId)
        assertTrue(reopened.migratedFromPreferences)
        assertNotNull(File(root, "projects.json").takeIf { it.isFile })
    }

    private fun carWithR0(root: File, src: File): Triple<ProjectStore, Car, File> {
        val store = ProjectStore(root)
        val customer = store.addCustomer("Customer A")
        val stock = bin(src, "stock-A.bin", 1)
        return Triple(store, store.createCar(customer.id, "Test car A", EcuPlatform.ME7, stock, CarDefinitions(), null, null), stock)
    }

    @Test
    fun importPersistsTheGivenParentInTheSameWriteAsTheRevision() {
        val root = tempDir()
        val src = tempDir()
        val (store, car, _) = carWithR0(root, src)
        val r1 = store.importRevision(car.id, bin(src, "t1.bin", 2), "One", null, onTheCar = false)
        assertEquals(0, r1.parent, "no parent given: the newest revision at import time")
        val r2 = store.importRevision(car.id, bin(src, "t2.bin", 3), "Two", null, onTheCar = false, parent = 0)
        assertEquals(0, r2.parent)
        val r3 = store.importRevision(car.id, bin(src, "t3.bin", 4), "Three", null, onTheCar = false)
        assertEquals(2, r3.parent, "the default is the newest revision, not the previous parent")
        assertEquals(listOf(0, 1, 2, 3), ProjectStore(root).cars.value.single().revisions.map { it.number })
        assertEquals(listOf(null, 0, 0, 2), ProjectStore(root).cars.value.single().revisions.map { it.parent })
        assertFailsWith<IllegalArgumentException> {
            store.importRevision(car.id, bin(src, "t4.bin", 5), "Four", null, onTheCar = false, parent = 9)
        }
        assertEquals(4, store.cars.value.single().revisions.size, "a refused import adds nothing")
    }

    @Test
    fun importCopiesAndNeverMovesTheSource() {
        val root = tempDir()
        val src = tempDir()
        val (store, car, _) = carWithR0(root, src)
        val tuned = bin(src, "tuned.bin", 7)
        val bytes = tuned.readBytes()
        store.importRevision(car.id, tuned, "Tuned", null, onTheCar = false)
        assertTrue(tuned.isFile, "the source is still where the user had it")
        assertTrue(tuned.delete())
        assertContentEquals(bytes, store.revisionBin(car.id, 1).readBytes(), "R1 outlives the source")
        assertTrue(store.revisionLogDir(car.id, 1).isDirectory)
        assertFalse(File(store.revisionBin(car.id, 1).path + ".tmp").exists(), "no .tmp is left")
    }

    @Test
    fun anOrphanBinNotInCarJsonIsOverwrittenByTheNextImportAndNeverARevision() {
        val root = tempDir()
        val src = tempDir()
        val (store, car, _) = carWithR0(root, src)
        // A crash between the move and the car.json write leaves R1.bin (read-only or not) and a .tmp
        val orphan = store.revisionBin(car.id, 1)
        orphan.writeBytes(ByteArray(10) { 0x55 })
        orphan.setReadOnly()
        File(orphan.path + ".tmp").writeBytes(ByteArray(3))
        assertEquals(listOf(0), ProjectStore(root).cars.value.single().revisions.map { it.number }, "the orphan is no revision")

        val tuned = bin(src, "tuned.bin", 8)
        val r = store.importRevision(car.id, tuned, "Tuned", null, onTheCar = false)
        assertEquals(1, r.number)
        assertContentEquals(tuned.readBytes(), store.revisionBin(car.id, 1).readBytes(), "R1 is the imported file")
    }

    @Test
    fun theDraftFolderIsNeverTouchedByTheStore() {
        val root = tempDir()
        val src = tempDir()
        val (store, car, _) = carWithR0(root, src)
        val draft = File(store.carDir(car.id), "draft").also { it.mkdirs() }
        val note = File(draft, "work.bin").also { it.writeBytes(byteArrayOf(1, 2, 3)) }
        store.importRevision(car.id, bin(src, "t.bin", 2), "One", null, onTheCar = true)
        store.setRevisionName(car.id, 1, "Renamed")
        store.reload()
        ProjectStore(root)
        assertContentEquals(byteArrayOf(1, 2, 3), note.readBytes())
        store.deleteCar(car.id)   // the rollback removes the car's own files only
        assertTrue(note.isFile, "draft/ survives a rollback")
        assertFalse(File(store.carDir(car.id), "car.json").exists())
    }

    @Test
    fun vinIsTrimmedAndUpperCasedBlankClearsItAndItSurvivesARestart() {
        val root = tempDir()
        val (store, car, _) = carWithR0(root, tempDir())
        assertNull(car.vin, "a new car has no VIN")

        assertEquals("WVWZZZ1JZXW000001", store.setVin(car.id, "  wvwzzz1jzxw000001 \t").vin)
        assertEquals("WVWZZZ1JZXW000001", ProjectStore(root).cars.value.single().vin, "persisted in car.json")
        assertEquals("NOT A REAL VIN!", store.setVin(car.id, "not a real vin!").vin, "nothing else is validated")

        assertNull(store.setVin(car.id, "   ").vin, "blank clears it")
        assertNull(ProjectStore(root).cars.value.single().vin)
        assertEquals(null, Car.normalizeVin(null))
    }

    @Test
    fun aCarJsonWrittenBeforeTheVinExistedStillLoads() {
        val root = tempDir()
        val (store, car, _) = carWithR0(root, tempDir())
        val file = File(store.carDir(car.id), "car.json")
        file.writeText(file.readText().lines().filterNot { it.contains("\"vin\"") }.joinToString("\n"))
        assertNull(ProjectStore(root).cars.value.single().vin)
    }

    @Test
    fun firstImportIntoACarWithoutRevisionsMakesALockedR0() {
        val root = tempDir()
        val src = tempDir()
        val stock = bin(src, "stock-A.bin", 1)
        val store = ProjectStore(root)
        val customer = store.addCustomer("Customer A")
        val car = store.createCarWithoutBin(
            customer.id, "Test car A", EcuPlatform.ME7, workingBin = File(src, "gone.bin").absolutePath,
            definitions = CarDefinitions(), profileName = null, partNumber = null,
        )
        assertTrue(car.revisions.isEmpty())

        val r0 = store.importRevision(car.id, stock, "Stock", null, onTheCar = false)

        assertEquals(0, r0.number)
        assertNull(r0.parent)
        assertContentEquals(stock.readBytes(), store.revisionBin(car.id, 0).readBytes())
        assertFalse(store.revisionBin(car.id, 0).canWrite(), "R0 is read-only however it was made")
        // a later import is not locked: only R0 is
        val r1 = store.importRevision(car.id, bin(src, "tuned.bin", 2), "Tune", null, onTheCar = false)
        assertEquals(1, r1.number)
        assertTrue(store.revisionBin(car.id, 1).canWrite())
    }
}
