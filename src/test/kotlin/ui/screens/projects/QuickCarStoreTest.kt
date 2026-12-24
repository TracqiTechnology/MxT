package ui.screens.projects

import data.logs.LogFacts
import data.logs.LogFamilyDetector
import data.logs.LogDetector
import data.logs.LogKind
import data.model.EcuPlatform
import data.profile.ProfileCatalog
import data.project.CarDefinitions
import data.project.ProjectStore
import data.repository.AppProjectController
import domain.port.QuickStartRefused
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The store and controller under the quick start: old data loads unchanged, filing changes only the
 * customer, a start that fails leaves no car, and a log's family is read from what the log states.
 */
class QuickCarStoreTest {

    private val temps = mutableListOf<File>()
    private val root = File(System.getProperty("user.dir"))
    private val me7Bin = File(root, "example/me7/bin/8D0907551M-0002.bin")
    private val me7Log = File(root, "example/me7/logs/me7/me7logger.csv")
    private val zeitronixLog = File(root, "example/me7/logs/ziet/zeitronix.csv")

    private fun tempDir(): File = Files.createTempDirectory("mxt-quick-car-test").toFile().also { temps += it }

    @AfterTest
    fun cleanUp() {
        ProjectStore.atomicMover = ProjectStore::defaultAtomicMove
        temps.forEach { dir -> dir.walkBottomUp().forEach { it.setWritable(true); it.delete() } }
        temps.clear()
    }

    @Test
    fun `a car and customer written before this change load as written and loading rewrites nothing`() {
        val storeRoot = tempDir()
        File(storeRoot, "customers").mkdirs()
        val customerFile = File(storeRoot, "customers/6f1c2a52-0000-4000-8000-000000000001.json").apply {
            writeText("""{"id":"6f1c2a52-0000-4000-8000-000000000001","name":"Customer B","createdAt":"2026-01-01T00:00:00Z"}""")
        }
        val carDir = File(storeRoot, "cars/car-1").apply { mkdirs() }
        val carFile = File(carDir, "car.json").apply {
            writeText(
                """
                {
                  "id": "car-1", "customerId": "6f1c2a52-0000-4000-8000-000000000001", "name": "Old car", "family": "ME7",
                  "workingBin": "/x/R0.bin", "partNumber": "8D0907551M", "createdAt": "2026-01-02T00:00:00Z",
                  "revisions": [{"number": 0, "name": "Stock", "binFileName": "R0.bin", "sourceFileName": "stock.bin", "createdAt": "2026-01-02T00:00:00Z"}]
                }
                """.trimIndent()
            )
        }
        val customerBytes = customerFile.readBytes()
        val carBytes = carFile.readBytes()

        val store = ProjectStore(storeRoot)

        val car = store.cars.value.single()
        assertEquals("6f1c2a52-0000-4000-8000-000000000001", car.customerId)
        assertEquals("Old car", car.name)
        assertEquals("8D0907551M", car.partNumber)
        assertEquals("/x/R0.bin", car.workingBin)
        assertEquals("stock.bin", car.revisions.single().sourceFileName)
        assertFalse(car.copyNoticePending)
        assertEquals("Customer B", store.customers.value.single().name)
        assertContentEquals(carBytes, carFile.readBytes(), "loading does not rewrite car.json")
        assertContentEquals(customerBytes, customerFile.readBytes())
        assertFalse(File(storeRoot, "customers/unfiled.json").exists(), "Unfiled is never written at load")
    }

    @Test
    fun `moveCar refuses an unknown customer, the Unfiled customer and an unknown car, and touches nothing`() {
        val store = ProjectStore(tempDir())
        val customer = store.addCustomer("Customer B")
        val unfiled = store.ensureUnfiledCustomer()
        val car = store.createCarWithoutBin(unfiled.id, "Quick", EcuPlatform.ME7, null, CarDefinitions(), null, null)
        val carFile = File(store.carDir(car.id), "car.json")
        val before = carFile.readBytes()

        assertFailsWith<IllegalArgumentException> { store.moveCar(car.id, "no-such-customer") }
        assertFailsWith<IllegalArgumentException> { store.moveCar(car.id, ProjectStore.UNFILED_CUSTOMER_ID) }
        assertFailsWith<NoSuchElementException> { store.moveCar("no-such-car", customer.id) }
        assertContentEquals(before, carFile.readBytes(), "a refusal leaves car.json as it was")
        assertEquals(unfiled.id, store.cars.value.single().customerId)

        store.moveCar(car.id, customer.id)
        assertEquals(customer.id, store.cars.value.single().customerId)
        assertEquals(customer.id, ProjectStore(store.root).cars.value.single().customerId, "and it is on disk")
    }

    @Test
    fun `ensureUnfiledCustomer writes one record once and only when asked`() {
        val storeRoot = tempDir()
        val store = ProjectStore(storeRoot)
        assertFalse(File(storeRoot, "customers/unfiled.json").exists())
        val first = store.ensureUnfiledCustomer()
        val second = store.ensureUnfiledCustomer()
        assertEquals(first, second)
        assertEquals(listOf(first), ProjectStore(storeRoot).customers.value)
        assertEquals("Unfiled", first.name)
    }

    @Test
    fun `a BIN start whose draft cannot be made leaves no car folder and says why`() {
        val storeRoot = tempDir()
        val store = ProjectStore(storeRoot)
        val controller = AppProjectController(store)
        try {
            // The draft's metadata is the last thing the draft needs written: make that fail.
            ProjectStore.atomicMover = { source, target ->
                if (target.fileName.toString() == "draft.json") throw IOException("disk full")
                ProjectStore.defaultAtomicMove(source, target)
            }
            val refused = assertFailsWith<QuickStartRefused> {
                controller.startCarFromBin(me7Bin, "551M", EcuPlatform.ME7, CarDefinitions(), null, null)
            }
            assertTrue(refused.reason.contains("Rev. 1"), refused.reason)
            assertTrue(store.cars.value.isEmpty())
            assertEquals(0, File(storeRoot, "cars").listFiles().orEmpty().size, "no car folder remains, no draft")
        } finally {
            controller.close()
        }
    }

    @Test
    fun `a log the chosen family does not read leaves no car folder and says why`() {
        val storeRoot = tempDir()
        val store = ProjectStore(storeRoot)
        val controller = AppProjectController(store)
        try {
            val refused = assertFailsWith<QuickStartRefused> {
                controller.startCarFromLog(zeitronixLog, "zeitronix", EcuPlatform.MED17)
            }
            assertTrue(refused.reason.contains("zeitronix.csv"), refused.reason)
            assertTrue(store.cars.value.isEmpty())
            assertEquals(0, File(storeRoot, "cars").listFiles().orEmpty().size)
        } finally {
            controller.close()
        }
    }

    @Test
    fun `a BIN start from a file that is gone makes nothing`() {
        val storeRoot = tempDir()
        val controller = AppProjectController(ProjectStore(storeRoot))
        try {
            assertFailsWith<QuickStartRefused> {
                controller.startCarFromBin(File(storeRoot, "missing.bin"), "x", EcuPlatform.ME7, CarDefinitions(), null, null)
            }
            assertEquals(0, File(storeRoot, "cars").listFiles().orEmpty().size)
        } finally {
            controller.close()
        }
    }

    @Test
    fun `a log's families come from what the log states`() {
        val profiles = ProfileCatalog.loadBundledProfiles()
        assertEquals(listOf(EcuPlatform.MED17), LogFamilyDetector.candidates(LogFacts(kind = LogKind.DS1_CSV), profiles))
        assertEquals(listOf(EcuPlatform.ME7), LogFamilyDetector.candidates(LogDetector.inspect(me7Log), profiles))
        val zeitronix = LogFamilyDetector.candidates(LogDetector.inspect(zeitronixLog), profiles)
        assertTrue(zeitronix.size >= 2 && EcuPlatform.ME7 in zeitronix && EcuPlatform.MED17 !in zeitronix, "$zeitronix")
        assertTrue(LogFamilyDetector.candidates(LogFacts(kind = LogKind.UNKNOWN, reason = "x"), profiles).isEmpty())
    }
}
