package replay

import androidx.compose.ui.test.ExperimentalTestApi
import data.model.EcuPlatform
import data.project.ProjectStore
import ecu.registry.EcuModules
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Open a log from the customer picker: an unfiled car with no BIN and one car log, the Plotter showing it.
 * The expected hash is the SHA-256 of the file as it sits on disk before the pick (JDK digest in [DraftSessions]),
 * not MxT's and not a literal: a Windows checkout turns the CSV's LF into CRLF, so a literal from an LF checkout
 * would not match the bytes the user actually picked. The part number is the `PartNumber = 8D0907551M` header line.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class QuickCarLogReplayTest : QuickCarBase() {

    @Test
    fun `open a log - an unfiled car with no BIN, the log a car log, the Plotter showing it`() {
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()
        val me7LogSha = DraftSessions.sha256(me7Log)

        app(chooser) {
            openLog(chooser, me7Log)
            waitForTag("plotter-data-panel")
            assertPlotterHasLog("logs/me7logger.csv", signalsIn(me7Log))

            val car = carsOf(store).single()
            assertEquals("me7logger", car.name)
            assertEquals(EcuPlatform.ME7, car.family)
            assertEquals("unfiled", car.customerId)
            assertTrue(car.revisions.isEmpty(), "no BIN, no revisions")
            assertNull(car.workingBin)
            assertEquals(car, projectFixture!!.openCar)

            val logs = projectFixture!!.controller.logStore.list(car.id, data.logs.RevisionLogStore.UNASSIGNED_REVISION)
            assertEquals(1, logs.size)
            assertEquals("logs/me7logger.csv", logs.single().id)
            assertEquals(me7LogSha, logs.single().sha256)
            assertEquals(me7LogSha, ProjectStore.sha256(logs.single().file))
            assertFalse(exists("quick-error-dialog"), "no question: the log names its ECU")
            assertTrue(exists("rail-car-${car.id}"), "the car is in the rail")
        }
    }

    @Test
    fun `a text file that is not a log, and an empty file, are refused with the reason and no car is made`() {
        val dir = tempDir("mxt-user-folder")
        val notes = File(dir, "notes.txt").apply { writeText("pick up the car on friday\nbring the laptop\n") }
        val empty = File(dir, "empty.csv").apply { writeBytes(ByteArray(0)) }
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()

        app(chooser) {
            openLog(chooser, notes)
            waitForTag("quick-error-dialog")
            assertTrue(text("quick-error-reason").contains("notes.txt isn't a log MxT reads"), text("quick-error-reason"))
            assertTrue(text("quick-error-title").contains("notes.txt"))
            click("quick-error-ok")
            assertFalse(exists("quick-error-dialog"))

            openLog(chooser, empty)
            waitForTag("quick-error-dialog")
            assertTrue(text("quick-error-reason").contains("empty.csv is empty"), text("quick-error-reason"))
            click("quick-error-ok")
        }
        assertTrue(carsOf(store).isEmpty())
        assertFalse(unfiledRecord(root).exists())
        assertEquals(0, File(root, "cars").listFiles().orEmpty().size)
    }

    @Test
    fun `a log with only its banner, or a header and no samples, is refused and no car is made`() {
        val dir = tempDir("mxt-user-folder")
        val banner = File(dir, "truncated.csv").apply { writeText("; MxT Logger Export\n") }
        val noRows = File(dir, "header-only.csv").apply { writeText("; MxT Logger Export\nTime,RPM\n") }
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()

        app(chooser) {
            for (file in listOf(banner, noRows)) {
                openLog(chooser, file)
                waitForTag("quick-error-dialog")
                assertFalse(exists("quick-family-dialog"), "no family is asked for a log with nothing in it")
                assertTrue(text("quick-error-reason").contains("nothing to plot"), text("quick-error-reason"))
                assertTrue(text("quick-error-title").contains(file.name))
                click("quick-error-ok")
            }
        }
        assertTrue(carsOf(store).isEmpty())
        assertFalse(unfiledRecord(root).exists())
        assertEquals(0, File(root, "cars").listFiles().orEmpty().size)
    }

    @Test
    fun `a Zeitronix log fits several families - the dialog lists those and not MED17, Cancel leaves nothing`() {
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()

        app(chooser) {
            openLog(chooser, zeitronixLog)
            waitForTag("quick-family-dialog")
            val offered = EcuModules.all.map { it.platform }.filter { exists("quick-family-${it.name}") }
            assertTrue(EcuPlatform.ME7 in offered && EcuPlatform.MED17 !in offered, "offered: $offered")
            assertTrue(offered.size >= 2, "several families read a Zeitronix log: $offered")
            click("quick-family-cancel")
        }
        assertTrue(carsOf(store).isEmpty())
        assertFalse(unfiledRecord(root).exists())
    }

    @Test
    fun `a car with no revisions and no logs does not tell the Plotter user to import into a revision`() {
        firstStart(tempDir("mxt-store"))
        app(FakeFileChooser()) {
            addCustomer("Kaleb")
            click("customer-home-new-car")
            waitForTag("new-car-without-bin")
            click("new-car-family-ME7")
            typeInto("new-car-name", "Logs first")
            click("new-car-create")
            waitForTag("logger-logs-go-to")
            assertTrue(projectFixture!!.openCar!!.revisions.isEmpty())

            openSection("Plotter")
            waitForTag("plotter-data-panel")
            assertTrue(hasText("No logs stored on this car yet. Click + Add CSV"), "the empty state names the CSV button")
            assertFalse(hasText("Import logs into a revision"), "there is no revision to import into")
        }
    }
}
