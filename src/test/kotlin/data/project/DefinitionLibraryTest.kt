package data.project

import data.model.EcuPlatform
import data.project.draft.DraftCar
import data.repository.AppProjectController
import data.repository.StoreCarLogLibraryRepository
import domain.port.CalibrationMapSlot
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

class DefinitionLibraryTest {
    private lateinit var root: File
    private lateinit var srcDir: File
    private lateinit var xdfA: File
    private lateinit var xdfB: File
    private lateinit var bin0: File
    private lateinit var bin1: File
    private lateinit var bin2: File

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("mxt_deflib_store_").toFile()
        srcDir = Files.createTempDirectory("mxt_deflib_src_").toFile()
        xdfA = File(srcDir, "551M-5120-8bit.xdf").also { it.writeText("<XDFFORMAT/>") }
        xdfB = File(srcDir, "551M-16bit-kfzw.xdf").also { it.writeText("<XDFFORMAT/>") }
        bin0 = File(srcDir, "stock.bin").also { it.writeBytes(ByteArray(64) { 0 }) }
        bin1 = File(srcDir, "rev1.bin").also { it.writeBytes(ByteArray(64) { 1 }) }
        bin2 = File(srcDir, "rev2.bin").also { it.writeBytes(ByteArray(64) { 2 }) }
    }

    @AfterTest
    fun tearDown() {
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
        srcDir.deleteRecursively()
    }

    @Test
    fun `addDefinition deduplicates paths and revisions reference library entries without copying`() {
        val store = ProjectStore(root)
        val customer = store.addCustomer("Kaleb")
        val car = store.createCar(
            customerId = customer.id,
            name = "2000 Audi S4",
            family = EcuPlatform.ME7,
            stockBin = bin0,
            definitions = CarDefinitions(xdf = xdfA.absolutePath),
            profileName = null,
            partNumber = "8D0907551M",
        )
        assertEquals(1, car.definitionLibrary.size)
        val defA = car.definitionLibrary.single()
        assertEquals(defA.id, car.revisions.single().definitionId)

        // Adding the same XDF path again returns the existing entry (no duplication)
        val dup = store.addDefinition(car.id, CarDefinitions(xdf = xdfA.absolutePath))
        assertEquals(defA.id, dup.id)
        assertEquals(1, store.cars.value.single().definitionLibrary.size)

        // Adding a second XDF registers it once
        val defB = store.addDefinition(
            car.id,
            CarDefinitions(xdf = xdfB.absolutePath),
            maps = mapOf(CalibrationMapSlot.KFZW.storageKey to MapAssignment("KFZW (16-bit load)", "Ignition angle map", "grad KW")),
        )
        assertNotEquals(defA.id, defB.id)
        assertEquals(2, store.cars.value.single().definitionLibrary.size)

        // R1 inherits R0's definition (defA); R2 explicitly selects defB
        val r1 = store.importRevision(car.id, bin1, "v0.2.2", LocalDate.of(2017, 11, 11), onTheCar = false)
        val r2 = store.importRevision(car.id, bin2, "v1.9.6", LocalDate.of(2019, 6, 22), onTheCar = true, definitionId = defB.id)
        assertEquals(defA.id, r1.definitionId)
        assertEquals(defB.id, r2.definitionId)

        // Persists across store reload
        val reloaded = ProjectStore(root).cars.value.single()
        assertEquals(2, reloaded.definitionLibrary.size)
        assertEquals(defA.id, reloaded.definitionFor(0)?.id)
        assertEquals(defA.id, reloaded.definitionFor(1)?.id)
        assertEquals(defB.id, reloaded.definitionFor(2)?.id)
    }

    @Test
    fun `the workspace says which revisions the open definition describes`() {
        val store = ProjectStore(root)
        val controller = AppProjectController(store)
        try {
            val car = store.createCar(
                customerId = store.addCustomer("Shop").id, name = "2000 Audi S4", family = EcuPlatform.ME7, stockBin = bin0,
                definitions = CarDefinitions(xdf = xdfA.absolutePath), profileName = null, partNumber = null,
            )
            val defB = store.addDefinition(car.id, CarDefinitions(xdf = xdfB.absolutePath))
            store.importRevision(car.id, bin1, "R1", null, onTheCar = false)
            store.importRevision(car.id, bin2, "R2", null, onTheCar = false, definitionId = defB.id)
            controller.openCar(car.id)
            val workspace = data.repository.StoreProjectWorkspaceRepository(
                controller, di.FakeCalibrationRepository(), data.repository.StoreDraftRepository(controller.draftService, controller.logStore), data.preferences.InMemoryUiPreferencesStore()
            )
            fun described() = workspace.state.value.revisions.filter { it.hasOpenDefinition }.map { it.number }.toSet()
            // The workspace may still be handling an earlier change on another thread when openRevision returns.
            fun assertDescribes(expected: Set<Int>) {
                runBlocking { withTimeoutOrNull(5_000) { workspace.state.first { described() == expected } } }
                assertEquals(expected, described())
            }
            controller.openRevision(0)
            assertDescribes(setOf(0, 1))
            controller.openRevision(2)
            assertDescribes(setOf(2))
        } finally {
            controller.close()
        }
    }

    @Test
    fun `openRevision and markRevisionOnTheCar switch binary, definition, map assignments, and default logs together`() {
        val store = ProjectStore(root)
        val controller = AppProjectController(store)
        val logLibrary = StoreCarLogLibraryRepository(controller)
        try {
            val customer = store.addCustomer("Kaleb")
            val setupA = CarSetup(
                maps = mapOf(CalibrationMapSlot.KFZW.storageKey to MapAssignment("KFZW", "8-bit ignition", "grad KW"))
            )
            val car = store.createCar(
                customerId = customer.id,
                name = "2000 Audi S4",
                family = EcuPlatform.ME7,
                stockBin = bin0,
                definitions = CarDefinitions(xdf = xdfA.absolutePath),
                profileName = null,
                partNumber = "8D0907551M",
                setup = setupA,
            )
            val defB = store.addDefinition(
                car.id,
                CarDefinitions(xdf = xdfB.absolutePath),
                maps = mapOf(CalibrationMapSlot.KFZW.storageKey to MapAssignment("KFZW (16-bit load)", "16-bit ignition", "grad KW")),
            )
            store.importRevision(car.id, bin1, "v1.9.6", LocalDate.of(2019, 6, 22), onTheCar = false, definitionId = defB.id)
            controller.openCar(car.id)

            // Marking R1 on the car (with no draft open) activates R1's binary + defB + R1 default logs
            controller.markRevisionOnTheCar(1)
            val afterMark = assertNotNull(controller.openCar.value)
            assertEquals(1, afterMark.activeRevision)
            assertEquals(1, logLibrary.onTheCar(afterMark)?.number)
            assertEquals(1, logLibrary.defaultRevision(afterMark)?.number)
            assertEquals(store.revisionBin(car.id, 1).canonicalFile, File(afterMark.workingBin!!).canonicalFile)
            assertEquals(store.revisionBin(car.id, 1).canonicalFile, controller.openBinFlow.value.canonicalFile)
            assertEquals(xdfB.canonicalFile, File(afterMark.definitions.xdf!!).canonicalFile)
            assertEquals("KFZW (16-bit load)", afterMark.setup.maps[CalibrationMapSlot.KFZW.storageKey]?.title)

            // Opening R0 switches binary + definition + map assignments + default logs to R0 without unmarking R1 as on the car
            controller.openRevision(0)
            val afterOpen = assertNotNull(controller.openCar.value)
            assertEquals(0, afterOpen.activeRevision)
            assertEquals(1, logLibrary.onTheCar(afterOpen)?.number, "R1 stays marked on the car for Logger")
            assertEquals(0, logLibrary.defaultRevision(afterOpen)?.number, "Tools read active R0's logs")
            assertEquals(store.revisionBin(car.id, 0).canonicalFile, File(afterOpen.workingBin!!).canonicalFile)
            assertEquals(store.revisionBin(car.id, 0).canonicalFile, controller.openBinFlow.value.canonicalFile)
            assertEquals(xdfA.canonicalFile, File(afterOpen.definitions.xdf!!).canonicalFile)
            assertEquals("KFZW", afterOpen.setup.maps[CalibrationMapSlot.KFZW.storageKey]?.title)

            // Creating a draft while R0 is open branches from R0 (the active revision), and switching the draft's
            // definition to defB does not mutate R0's recorded definition
            val draftCar = DraftCar(car.id, store.carDir(car.id))
            val draft = controller.draftService.create(draftCar)
            assertEquals(0, draft.parent)
            assertEquals(2, draft.number)
            controller.selectActiveDefinition(defB.id)
            val finished = controller.draftService.finish(draftCar, "Migrated to 16-bit")
            assertEquals(2, finished.number)
            val finalCar = assertNotNull(controller.openCar.value)
            assertEquals(car.definitionLibrary.first().id, finalCar.revisions.first { it.number == 0 }.definitionId, "R0 keeps its original XDF")
            assertEquals(defB.id, finalCar.revisions.first { it.number == 2 }.definitionId, "Finished R2 records the draft's XDF")
            assertTrue(finalCar.activeRevision == 2)
        } finally {
            controller.close()
        }
    }

    private val winOlsCsv = File("example/me7/kp/8D0907551M-20190711.csv").absoluteFile

    @Test
    fun `a WinOLS CSV alone is a definition source, and no file or a blank path is none`() {
        assertTrue(CarDefinitions(winOlsCsv = winOlsCsv.path).hasDefinitionSource)
        assertFalse(CarDefinitions().hasDefinitionSource)
        assertFalse(CarDefinitions(winOlsCsv = "  ").normalized().hasDefinitionSource)
    }

    @Test
    fun `a new car with only a WinOLS CSV has it in its library, with or without a BIN`() {
        val store = ProjectStore(root)
        val customer = store.addCustomer("Kaleb")
        val csv = CarDefinitions(winOlsCsv = winOlsCsv.path)
        val withBin = store.createCar(
            customerId = customer.id, name = "With BIN", family = EcuPlatform.ME7, stockBin = bin0,
            definitions = csv, profileName = null, partNumber = null,
        )
        val withoutBin = store.createCarWithoutBin(
            customerId = customer.id, name = "Without BIN", family = EcuPlatform.ME7, workingBin = null,
            definitions = csv, profileName = null, partNumber = null,
        )

        val saved = ProjectStore(root).cars.value.associateBy { it.id }
        for (car in listOf(withBin, withoutBin)) {
            val entry = saved.getValue(car.id).definitionLibrary.single()
            assertEquals("8D0907551M-20190711.csv", entry.name)
            assertEquals(winOlsCsv.path, entry.definitions.winOlsCsv)
        }
        val revision = saved.getValue(withBin.id).revisions.single()
        assertEquals(saved.getValue(withBin.id).definitionLibrary.single().id, revision.definitionId)
    }

    @Test
    fun `a WinOLS CSV is added to the library once, and no file at all is refused`() {
        val store = ProjectStore(root)
        val car = store.createCar(
            customerId = store.addCustomer("Kaleb").id, name = "S4", family = EcuPlatform.ME7, stockBin = bin0,
            definitions = CarDefinitions(xdf = xdfA.absolutePath), profileName = null, partNumber = null,
        )

        val added = store.addDefinition(car.id, CarDefinitions(winOlsCsv = winOlsCsv.path))
        val again = store.addDefinition(car.id, CarDefinitions(winOlsCsv = winOlsCsv.path))

        assertEquals(added.id, again.id)
        assertEquals(2, store.cars.value.single().definitionLibrary.size)
        val refused = assertFailsWith<IllegalArgumentException> { store.addDefinition(car.id, CarDefinitions()) }
        assertTrue("WinOLS CSV" in refused.message.orEmpty(), refused.message)
    }

    @Test
    fun `Setup's map assignments on a car with only a WinOLS CSV are on its library entry`() {
        val store = ProjectStore(root)
        val controller = AppProjectController(store)
        try {
            val car = store.createCar(
                customerId = store.addCustomer("Kaleb").id, name = "S4", family = EcuPlatform.ME7, stockBin = bin0,
                definitions = CarDefinitions(winOlsCsv = winOlsCsv.path), profileName = null, partNumber = null,
            )
            val assigned = mapOf(CalibrationMapSlot.KFZW.storageKey to MapAssignment("KFZW", "Ignition", "grad KW"))

            controller.updateCarSetup(car.id) { it.copy(maps = assigned) }

            assertEquals(assigned, ProjectStore(root).cars.value.single().definitionLibrary.singleOrNull()?.maps)
        } finally {
            controller.close()
        }
    }
}
