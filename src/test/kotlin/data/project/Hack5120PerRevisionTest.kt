package data.project

import data.contract.LogHeaderConfig
import data.adapter.ParserLogSessionRepository
import data.adapter.PlantSimulationGateway
import data.model.EcuPlatform
import data.project.draft.DraftCar
import data.repository.AppProjectController
import data.repository.StoreCarLogLibraryRepository
import data.repository.StoreCarSettingsRepository
import data.repository.StoreDraftRepository
import data.repository.StoreProjectWorkspaceRepository
import di.FakeCalibrationRepository
import di.TestDispatcherProvider
import domain.model.intaketemp.ColdLogs
import domain.port.ProjectWorkspaceRepository
import domain.port.SimulationBinChoice
import domain.port.SimulationLogRef
import domain.port.SimulationRunRequest
import ecu.registry.EcuModules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The 5120-hack patch is in the BIN, so a stock R0 and a converted R1 of one car each have their own mode. */
class Hack5120PerRevisionTest {

    private fun controller(root: File) =
        AppProjectController(ProjectStore(root), dispatchers = TestDispatcherProvider(Dispatchers.Unconfined))

    private fun bin(dir: File, name: String, fill: Int): File = File(dir, name).apply { writeBytes(ByteArray(64) { fill.toByte() }) }

    /** A car with R0, and R1 made from it; R1 is open and in 5120-hack mode. */
    private fun AppProjectController.carWith5120R1(dir: File): String {
        val car = createCar(addCustomer("Shop").id, "2000 Audi S4", EcuPlatform.ME7, bin(dir, "stock.bin", 1), CarDefinitions(), null, null)
        importRevision(car.id, bin(dir, "tuned.bin", 2), "Tuned", null, onTheCar = false, parent = 0, definitionId = null)
        openCar(car.id)
        openRevision(1)
        setHack5120(true)
        return car.id
    }

    private fun AppProjectController.modes(carId: String): Map<Int, Boolean?> =
        ProjectStore(store.root).cars.value.single { it.id == carId }.revisions.associate { it.number to it.hack5120 }

    private fun AppProjectController.open5120(): Boolean = openCar.value!!.hack5120

    @Test
    fun `turning it on for one revision leaves the others alone, and each keeps its own when opened again`(@TempDir dir: File) {
        val projects = controller(File(dir, "store"))
        val settings = StoreCarSettingsRepository(projects)
        try {
            val id = projects.carWith5120R1(dir)
            assertEquals(mapOf(0 to false, 1 to true), projects.modes(id))

            projects.openRevision(0)
            assertFalse(settings.hack5120.value, "stock R0")
            assertFalse(CarContext.forCar(projects.openCar.value!!).hack5120)
            projects.openRevision(1)
            assertTrue(settings.hack5120.value, "converted R1")
            assertTrue(CarContext.forCar(projects.openCar.value!!).hack5120)

            settings.setHack5120(false)
            assertEquals(mapOf(0 to false, 1 to false), projects.modes(id))
        } finally {
            settings.close()
            projects.close()
        }
    }

    @Test
    fun `a new revision starts with its parent's mode`(@TempDir dir: File) {
        val projects = controller(File(dir, "store"))
        try {
            val id = projects.carWith5120R1(dir)
            projects.importRevision(id, bin(dir, "a.bin", 3), "From R1", null, onTheCar = false, parent = 1, definitionId = null)
            projects.importRevision(id, bin(dir, "b.bin", 4), "From R0", null, onTheCar = false, parent = 0, definitionId = null)
            assertEquals(mapOf(0 to false, 1 to true, 2 to true, 3 to false), projects.modes(id))
        } finally {
            projects.close()
        }
    }

    @Test
    fun `a draft starts with its parent's mode, changes only its own, and the finished revision has it`(@TempDir dir: File) {
        val projects = controller(File(dir, "store"))
        try {
            val id = projects.carWith5120R1(dir)
            val car = DraftCar(id, projects.carDir(id))

            projects.draftService.create(car, fromParent = 1)
            assertTrue(projects.open5120(), "draft of R1")
            projects.draftService.discard(car)

            projects.draftService.create(car, fromParent = 0)
            assertFalse(projects.open5120(), "draft of stock R0")
            projects.setHack5120(true)
            assertEquals(mapOf(0 to false, 1 to true), projects.modes(id), "R0 stays stock while its draft is converted")

            projects.openRevision(0)
            assertFalse(projects.open5120())
            projects.draftService.open(car)
            assertTrue(projects.open5120(), "the draft's own mode is back")

            projects.openRevision(0)
            projects.draftService.finish(car, "Converted")
            assertEquals(mapOf(0 to false, 1 to true, 2 to true), projects.modes(id))
            assertTrue(projects.open5120())
        } finally {
            projects.close()
        }
    }

    @Test
    fun `discarding a converted draft returns to its parent's mode, and the next draft does not remember it`(@TempDir dir: File) {
        val projects = controller(File(dir, "store"))
        try {
            val id = projects.carWith5120R1(dir)
            val car = DraftCar(id, projects.carDir(id))
            projects.draftService.create(car, fromParent = 0)
            projects.setHack5120(true)
            projects.draftService.discard(car)
            assertFalse(projects.open5120())
            projects.draftService.create(car, fromParent = 0)
            assertFalse(projects.open5120())
        } finally {
            projects.close()
        }
    }

    /** The New car screen leaves the user's own file open; R0 is a copy of it. */
    @Test
    fun `the user's own file stands for the revision that was copied from it`(@TempDir dir: File) {
        val projects = controller(File(dir, "store"))
        try {
            val own = bin(dir, "mine.bin", 1)
            val car = projects.createCar(projects.addCustomer("Shop").id, "S4", EcuPlatform.ME7, own, CarDefinitions(), null, null, workingBin = own)
            projects.openCar(car.id)
            projects.setHack5120(true)
            assertEquals(mapOf<Int, Boolean?>(0 to true), projects.modes(car.id))
            projects.draftService.create(DraftCar(car.id, projects.carDir(car.id)))
            assertTrue(projects.open5120())
        } finally {
            projects.close()
        }
    }

    @Test
    fun `a file that is no revision takes the setting without changing any, and brings it along when imported`(@TempDir dir: File) {
        val projects = controller(File(dir, "store"))
        try {
            val id = projects.carWith5120R1(dir)
            projects.openRevision(0)
            val loose = bin(dir, "loose.bin", 9)
            projects.setWorkingBin(loose)
            assertFalse(projects.open5120())
            projects.setHack5120(true)
            assertTrue(projects.open5120())
            assertEquals(mapOf(0 to false, 1 to true), projects.modes(id))
            projects.importRevision(id, loose, "Loose", null, onTheCar = false, parent = 0, definitionId = null)
            assertEquals(mapOf(0 to false, 1 to true, 2 to true), projects.modes(id))
        } finally {
            projects.close()
        }
    }

    /**
     * `car.json` as MxT wrote it when the car had one setting, here on: no revision has `hack5120`, nor the path of the
     * file it was copied from, only its name [source]. R0 and R1, with [open] open.
     */
    private fun carFromBefore(root: File, open: File, source: (Int) -> String = { "r$it.bin" }): File {
        val folder = File(root, "cars/old").apply { mkdirs() }
        fun revision(n: Int, parent: Int?) =
            """{"number":$n,"name":"r$n","parent":$parent,"binFileName":"R$n.bin","sourceFileName":"${source(n)}","createdAt":"2026-12-01T00:00:00Z"}"""
        File(folder, "car.json").writeText(
            """
            {"id":"old","customerId":"c","name":"S4","family":"ME7","createdAt":"2026-12-01T00:00:00Z","hack5120":true,
             "activeRevision":1,"workingBin":"${open.invariantSeparatorsPath}","revisions":[${revision(0, null)},${revision(1, 0)}]}
            """.trimIndent()
        )
        for (n in 0..1) File(folder, "revisions/R$n.bin").apply { parentFile.mkdirs(); writeBytes(ByteArray(64) { n.toByte() }) }
        return folder
    }

    @Test
    fun `in a car from before, the user's own file is found by its name`(@TempDir dir: File) {
        val root = File(dir, "store")
        carFromBefore(root, open = bin(dir, "r1.bin", 1))
        val projects = controller(root)
        try {
            projects.openCar("old")
            projects.setHack5120(false)
            assertEquals(mapOf(0 to true, 1 to false), projects.modes("old"))
        } finally {
            projects.close()
        }
    }

    @Test
    fun `in a car from before, another file with the name of a revision's changes no revision`(@TempDir dir: File) {
        val root = File(dir, "store")
        carFromBefore(root, open = bin(dir, "r1.bin", 9))
        val projects = controller(root)
        try {
            projects.openCar("old")
            projects.setHack5120(false)
            assertFalse(projects.open5120())
            assertEquals(mapOf(0 to true, 1 to true), projects.modes("old"))
        } finally {
            projects.close()
        }
    }

    /** R1 was imported from a file named R2.bin, which is also the name of the draft's. */
    @Test
    fun `in a car from before, a draft is not taken for the revision imported from a file of its name`(@TempDir dir: File) {
        val root = File(dir, "store")
        val draft = File(root, "cars/old/draft/R2.bin").apply { parentFile.mkdirs(); writeBytes(ByteArray(64) { 1 }) }
        val folder = carFromBefore(root, open = draft) { "R${it + 1}.bin" }
        File(folder, "draft/draft.json").writeText("""{"number":2,"parent":1,"createdAt":"2026-12-01T00:00:00Z"}""")
        val projects = controller(root)
        try {
            projects.openCar("old")
            projects.setHack5120(false)
            assertEquals(mapOf(0 to true, 1 to true), projects.modes("old"))
            assertFalse(projects.open5120())
        } finally {
            projects.close()
        }
    }

    @Test
    fun `a car from before keeps its one setting on every revision and on its open draft`(@TempDir dir: File) {
        val root = File(dir, "store")
        val draft = File(root, "cars/old/draft/R2.bin").apply { parentFile.mkdirs(); writeBytes(ByteArray(64) { 7 }) }
        val folder = carFromBefore(root, open = draft)
        File(folder, "draft/draft.json").writeText("""{"number":2,"parent":1,"createdAt":"2026-12-01T00:00:00Z"}""")

        val projects = controller(root)
        try {
            projects.openCar("old")
            projects.openRevision(0)
            assertTrue(projects.open5120())
            projects.setHack5120(false)
            assertEquals(mapOf(0 to false, 1 to true), projects.modes("old"))
            projects.draftService.open(DraftCar("old", folder))
            assertTrue(projects.open5120(), "the draft that was open kept the car's setting")
            projects.draftService.finish(DraftCar("old", folder), "Finished")
            assertEquals(mapOf(0 to false, 1 to true, 2 to true), projects.modes("old"))
        } finally {
            projects.close()
        }
    }

    @Test
    fun `the workspace has the mode of every BIN and log of the car`(@TempDir dir: File) {
        val projects = controller(File(dir, "store"))
        val library = StoreCarLogLibraryRepository(projects)
        try {
            val id = projects.carWith5120R1(dir)
            val csv = ColdLogs.csv(File(dir, "pull.csv"), ColdLogs.pull(5000.0, 5.0))
            val warm = ColdLogs.csv(File(dir, "warm.csv"), ColdLogs.pull(5000.0, 30.0))
            library.import(projects.openCar.value!!, 0, listOf(csv))
            library.import(projects.openCar.value!!, 1, listOf(warm))
            projects.openRevision(0)
            val workspace: ProjectWorkspaceRepository =
                StoreProjectWorkspaceRepository(projects, FakeCalibrationRepository(), StoreDraftRepository(projects.draftService, projects.logStore), data.preferences.InMemoryUiPreferencesStore())
            assertFalse(workspace.state.value.openCarHack5120)
            assertEquals(mapOf(0 to false, 1 to true), workspace.state.value.revisions.associate { it.number to it.hack5120 })
            assertFalse(workspace.hack5120Of(library.list(id, 0).single().file))
            assertTrue(workspace.hack5120Of(library.list(id, 1).single().file), "recorded on R1")
            assertFalse(workspace.hack5120Of(csv), "a file from elsewhere follows the open BIN")
            projects.openRevision(1)
            assertTrue(workspace.hack5120Of(csv))
            assertFalse(workspace.hack5120Of(library.list(id, 0).single().file), "recorded on R0")

            assertEquals(1, workspace.openBinRevision())
            projects.setWorkingBin(File(dir, "stock.bin"))
            assertEquals(0, workspace.openBinRevision(), "the file R0 was copied from")
            projects.setWorkingBin(bin(dir, "loose.bin", 9))
            assertNull(workspace.openBinRevision())
            projects.draftService.create(DraftCar(id, projects.carDir(id)), fromParent = 1)
            assertNull(workspace.openBinRevision(), "a draft")
            assertEquals(true, workspace.state.value.openDraft?.hack5120)
        } finally {
            library.close()
            projects.close()
        }
    }

    /**
     * The log has no barometer to tell from: 900 hPa stored is 1800 hPa in a 5120 BIN's log. Boost is over the 1013 hPa
     * the reader then takes: 900 - 1013 = -113 and 1800 - 1013 = 787.
     */
    @Test
    fun `the simulator reads each BIN and each log in its own mode`(@TempDir dir: File) {
        val definitions = File(XDF).inputStream().use { data.parser.xdf.XdfParser.parseToList(it) }.second
        val r0 = File(STOCK).copyTo(File(dir, "R0.bin"))
        val r1 = File(STOCK).copyTo(File(dir, "R1.bin"))
        val log = ColdLogs.csv(File(dir, "pull.csv"), ColdLogs.pull(5000.0, 20.0, n = 40, map = 900.0, request = 900.0), "pus")
        fun run(base: Boolean, candidate: Boolean, logged: Boolean = false) = PlantSimulationGateway().runComparison(
            SimulationRunRequest(
                logHeaders = LogHeaderConfig.DEFAULT,
                platform = EcuPlatform.ME7, hack5120 = false, hasOpenCar = true, openCarProfileName = null, allProfiles = emptyList(),
                primaryDisplacementLiters = 2.7, primaryNumCylinders = 6, activeBinFile = null, activeTables = emptyList(), activeDefinitions = definitions,
                baseChoice = SimulationBinChoice("rev-0", "R0", r0, base), candidateChoice = SimulationBinChoice("rev-1", "R1", r1, candidate),
                baseRevisionNumber = 0, effectiveLogs = listOf(SimulationLogRef("l", "sha", 0, log, logged)), useCarHistory = false,
                sameEcuLogsByRevision = emptyMap(), baroOverrideMbar = null, iatOverrideC = null, injectorFlowRatio = 1.0,
                targetLoadOverridePct = null, gear = 3, ds1MapSwitchLabel = "Gasoline 0",
            )
        )
        val stock = run(base = false, candidate = false)
        val mixed = run(base = false, candidate = true)
        assertEquals(stock.baseResult.metrics, mixed.baseResult.metrics, "the stock base does not follow the candidate's mode")
        assertNotEquals(stock.candidateResult.metrics, mixed.candidateResult.metrics)
        assertEquals(-113.0, stock.plant.summary.maxLoggedBoostMbar, 1.0)
        assertEquals(787.0, run(base = false, candidate = false, logged = true).plant.summary.maxLoggedBoostMbar, 1.0)
    }

    /** Both logs were made at 1800 hPa under 1000 hPa of air; the 5120 BIN's log has half of each. */
    @Test
    fun `PLSOL reads a stock and a 5120 log together, each at its own scale`(@TempDir dir: File) = runBlocking {
        fun log(name: String, pressure: Double, baro: Double) = File(dir, name).apply {
            writeText((listOf("TIME,rl_w,pvdks_w,pus_w,wdkba") + (1..5).map { "$it,150.0,$pressure,$baro,95.0" }).joinToString("\n"))
        }
        val stock = log("r0.csv", 1800.0, 1000.0)
        val halved = log("r1.csv", 900.0, 500.0)
        val progress = mutableListOf<Int>()
        val read = ParserLogSessionRepository(TestDispatcherProvider(Dispatchers.Unconfined)).use { logs ->
            logs.parsePlsolLogs(EcuModules.forPlatform(EcuPlatform.ME7), listOf(halved, stock), "logs", { it == halved }) { done, _ -> progress += done }
        }
        assertNull(read.problem)
        assertEquals(List(10) { 150.0 }, read.loadValues)
        assertEquals(List(10) { 1800.0 }, read.pressureValues.map { it * read.pressureScale })
        assertEquals(List(10) { 1000.0 }, read.baroValues.map { it * read.pressureScale })
        assertEquals(listOf(1, 2), progress)
    }

    private companion object {
        const val STOCK = "example/me7/bin/8D0907551M-0002.bin"
        const val XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
    }
}
