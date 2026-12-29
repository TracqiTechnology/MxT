package ui.screens.logs

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.logs.ImportResult
import data.logs.RevisionLogAnalyzer
import data.model.EcuPlatform
import data.project.CarDefinitions
import data.project.ProjectStore
import data.repository.AppProjectController
import data.repository.StoreCarLogLibraryRepository
import di.LocalMxTKoin
import di.fakeMxTModule
import domain.port.DefaultDispatcherProvider
import domain.port.DispatcherProvider
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import data.repository.StoreDraftRepository
import domain.port.DraftRepository
import support.runDesktopComposeUiTest
import ui.components.FileChooser
import ui.components.LocalFileChooser
import ui.navigation.CarSection
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class LogDetailScreenTest {

    @TempDir
    lateinit var tempDir: File

    private val me7Bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val me7Xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val me7Log2018 = File("example/me7/logs/me7/log_typical_20180722_131032.csv")

    private val immediateDispatchers = object : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
    }

    private class QueueChooser(private val files: ArrayDeque<File?>) : FileChooser {
        override fun open(title: String, filter: ((name: String) -> Boolean)?): File? = files.removeFirstOrNull()
        override fun save(title: String, suggestedName: String?): File? = null
    }

    @Test
    fun `Used by states each tool's own WOT count on a real ME7 log and its links open the step`() {
        val store = ProjectStore(File(tempDir, "store-me7"))
        val customer = store.addCustomer("You")
        val car0 = store.createCar(
            customer.id,
            "2001 Audi S4",
            EcuPlatform.ME7,
            me7Bin,
            CarDefinitions(xdf = me7Xdf.absolutePath),
            null,
            "8D0907551M",
        )
        val controller = AppProjectController(store, dispatchers = immediateDispatchers)
        controller.openCar(car0.id)
        val logLibrary = StoreCarLogLibraryRepository(controller, dispatchers = immediateDispatchers, analyzer = RevisionLogAnalyzer())
        val imported = assertIs<ImportResult.Imported>(logLibrary.import(controller.openCar.value!!, 0, listOf(me7Log2018)).single())
        // Trigger immediate analysis on unconfined dispatcher: first call schedules work, second reads ready snapshot.
        logLibrary.analysisSnapshot(controller.openCar.value!!)
        assertTrue(logLibrary.analysisSnapshot(controller.openCar.value!!).ready)

        val koinApp = koinApplication {
            modules(
                fakeMxTModule(
                    dispatchers = immediateDispatchers,
                    projects = controller,
                    logLibrary = logLibrary,
                ), drafts(controller)
            )
        }
        try {
            val nav = NavigationState(initialEcuPlatform = EcuPlatform.ME7, initialCarOpen = true).apply {
                openCarSection(CarSection.LogDetail(imported.log.id))
            }
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        MxTTheme(darkTheme = true) {
                            val currentCar by controller.openCar.collectAsState()
                            LogDetailScreen(currentCar!!, imported.log.id, nav)
                        }
                    }
                }
                waitForIdle()

                onNodeWithTag("log-linked-definitions-value").assertTextContains("The set Rev. 0 was built with")
                onNodeWithTag("log-linked-definitions-how").assertTextContains(me7Xdf.name)

                // Counted from the CSV: 7,224 data rows, 778 of them with wdkba of 80 or more.
                waitUntil(timeoutMillis = 30_000) {
                    onAllNodes(hasTestTag("log-used-by-ldrpid") and hasText("778 WOT rows", substring = true))
                        .fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("log-used-by-optimizer").assertTextContains("778 WOT rows →", substring = true)
                // These tools have no WOT count on their page: only what was read is claimed. Closed loop's parser
                // takes no file without the MAF voltage, which this log does not have.
                onNodeWithTag("log-used-by-closed-loop").assertTextContains("No uhfm_w →", substring = true)
                onNodeWithTag("log-used-by-kfzw").assertTextContains("7,224 rows read →", substring = true)
                onNodeWithTag("log-used-by-wdkugdn").assertTextContains("No wnwsrm_w →", substring = true)

                onNodeWithTag("log-used-by-closed-loop").performScrollTo().performClick()
                waitForIdle()

                assertEquals(CarSection.Calibration(CalibrationGroupId.FUELING), nav.carSection)
            }
        } finally {
            koinApp.close()
            logLibrary.close()
            controller.close()
        }
    }

    @Test
    fun `Unknown-BIN DS1 log supports cancel, unreadable failure, and Add file as Rev 1 moving the log`() {
        val store = ProjectStore(File(tempDir, "store-ds1"))
        val customer = store.addCustomer("You")
        val stockBin = File(tempDir, "stock.bin").apply { writeBytes(me7Bin.readBytes()) }
        val stage2Bin = File(tempDir, "stage2.bin").apply {
            val bytes = me7Bin.readBytes()
            bytes[0x20] = (bytes[0x20] + 1).toByte()
            writeBytes(bytes)
        }
        val missingBin = File(tempDir, "does_not_exist.bin")
        val ds1Log = File(tempDir, "2026-11-05_14.20.00_log.csv").apply {
            writeText(
                "DS1 firmware:1.0,WUAZZZ8V0JA900001,MED17_1_62,Modified,Last flash:/sd/stage2.bin\n" +
                    "Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),Load(rl_w) (%)\n" +
                    "0.0,3000,99.0,150.0\n0.1,3200,99.0,175.0\n"
            )
        }
        val car0 = store.createCar(
            customer.id,
            "2018 Audi TT RS",
            EcuPlatform.MED17,
            stockBin,
            CarDefinitions(xdf = me7Xdf.absolutePath),
            null,
            null,
        )
        val controller = AppProjectController(store, dispatchers = immediateDispatchers)
        controller.openCar(car0.id)
        val logLibrary = StoreCarLogLibraryRepository(controller, dispatchers = immediateDispatchers, analyzer = RevisionLogAnalyzer())
        val imported = assertIs<ImportResult.Imported>(logLibrary.import(controller.openCar.value!!, 0, listOf(ds1Log)).single())

        val chooser = QueueChooser(ArrayDeque(listOf(null, missingBin, stage2Bin)))
        val koinApp = koinApplication {
            modules(
                fakeMxTModule(
                    dispatchers = immediateDispatchers,
                    projects = controller,
                    logLibrary = logLibrary,
                ), drafts(controller)
            )
        }
        try {
            val nav = NavigationState(initialEcuPlatform = EcuPlatform.MED17, initialCarOpen = true).apply {
                openCarSection(CarSection.LogDetail(imported.log.id))
            }
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    CompositionLocalProvider(
                        LocalMxTKoin provides koinApp.koin,
                        LocalFileChooser provides chooser,
                    ) {
                        MxTTheme(darkTheme = false) {
                            val currentCar by controller.openCar.collectAsState()
                            val currentLogId = (nav.carSection as? CarSection.LogDetail)?.logId ?: imported.log.id
                            LogDetailScreen(currentCar!!, currentLogId, nav)
                        }
                    }
                }
                waitForIdle()

                // Initially Unknown revision with banner, Borrowed definitions, and "Add file as Rev. 1".
                onNodeWithTag("log-detail-banner-text").assertTextContains("Last-flashed file's name isn't one of this car's revisions")
                onNodeWithTag("log-detail-add-revision").assertTextContains("Add file as Rev. 1")
                onNodeWithTag("log-linked-definitions-value").assertTextContains("Borrowed from Rev. 0 for now")

                // 1. Cancel chooser -> no change, no error.
                onNodeWithTag("log-detail-add-revision").performClick()
                waitForIdle()
                assertEquals(1, controller.openCar.value!!.revisions.size)
                assertTrue(onAllNodesWithTag("log-detail-add-revision-error").fetchSemanticsNodes().isEmpty())

                // 2. Unreadable/missing BIN -> error shown inline, revisions and log stay unchanged.
                onNodeWithTag("log-detail-add-revision").performClick()
                waitForIdle()
                assertEquals(1, controller.openCar.value!!.revisions.size)
                assertEquals(1, logLibrary.count(car0.id, 0))
                assertTrue(onAllNodesWithTag("log-detail-add-revision-error").fetchSemanticsNodes().isNotEmpty())

                // 3. Valid stage2.bin -> creates Rev. 1, moves log to R1/..., dismisses banner, turns Revision lime.
                onNodeWithTag("log-detail-add-revision").performClick()
                waitForIdle()
                assertEquals(2, controller.openCar.value!!.revisions.size)
                assertEquals(0, logLibrary.count(car0.id, 0))
                assertEquals(1, logLibrary.count(car0.id, 1))
                val movedLog = logLibrary.list(car0.id, 1).single()
                assertEquals(CarSection.LogDetail(movedLog.id), nav.carSection)
                assertTrue(onAllNodesWithTag("log-detail-banner").fetchSemanticsNodes().isEmpty(), "Unknown banner must disappear")
                onNodeWithTag("log-linked-revision-value").assertTextContains("Rev. 1")
                onNodeWithTag("log-linked-revision-verdict").assertTextContains("Last-flashed file has the name of Rev. 1's file")
                val revDotMark = onNodeWithTag("log-linked-revision-dot").fetchSemanticsNode()
                    .config.getOrNull(SemanticsProperties.StateDescription)
                assertEquals("lime", revDotMark)
                onNodeWithTag("log-linked-definitions-value").assertTextContains("The set Rev. 1 was built with")
            }
        } finally {
            koinApp.close()
            logLibrary.close()
            controller.close()
        }
    }

    private fun writeDs1(name: String, lastFlash: String) = File(tempDir, name).apply {
        writeText(
            "DS1 firmware:1.0,WUAZZZ8V0JA900001,MED17_1_62,Modified,Last flash:/sd/$lastFlash\n" +
                "Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),Load(rl_w) (%)\n" +
                "0.0,3000,99.0,150.0\n0.1,3200,99.0,175.0\n"
        )
    }

    private fun otherBin(name: String) = File(tempDir, name).apply {
        val bytes = me7Bin.readBytes()
        bytes[0x20] = (bytes[0x20] + 1).toByte()
        writeBytes(bytes)
    }

    /** A MED17 car with `stock.bin` as Rev. 0, definitions `old.xdf`. */
    private fun ds1Car(store: ProjectStore): String {
        val old = File(tempDir, "old.xdf").apply { writeBytes(me7Xdf.readBytes()) }
        val stock = File(tempDir, "stock.bin").apply { writeBytes(me7Bin.readBytes()) }
        return store.createCar(
            store.addCustomer("You").id, "RS3", EcuPlatform.MED17, stock, CarDefinitions(xdf = old.absolutePath), null, null,
        ).id
    }

    private fun showDetail(
        controller: AppProjectController,
        logLibrary: StoreCarLogLibraryRepository,
        logId: String,
        chooser: FileChooser,
        block: ComposeUiTest.(NavigationState, reopen: () -> Unit) -> Unit,
    ) {
        val koinApp = koinApplication {
            modules(fakeMxTModule(dispatchers = immediateDispatchers, projects = controller, logLibrary = logLibrary), drafts(controller))
        }
        try {
            val nav = NavigationState(initialEcuPlatform = EcuPlatform.MED17, initialCarOpen = true).apply {
                openCarSection(CarSection.LogDetail(logId))
            }
            var opening by mutableStateOf(0)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    CompositionLocalProvider(LocalMxTKoin provides koinApp.koin, LocalFileChooser provides chooser) {
                        MxTTheme(darkTheme = true) {
                            val car by controller.openCar.collectAsState()
                            key(opening) {
                                LogDetailScreen(car!!, (nav.carSection as? CarSection.LogDetail)?.logId ?: logId, nav)
                            }
                        }
                    }
                }
                waitForIdle()
                block(nav) {
                    opening++
                    waitForIdle()
                }
            }
        } finally {
            koinApp.close()
            logLibrary.close()
            controller.close()
        }
    }

    @Test
    fun `the Definitions row names the revision its file really comes from`() {
        val store = ProjectStore(File(tempDir, "store-defs"))
        val carId = ds1Car(store)
        val newXdf = File(tempDir, "new.xdf").apply { writeBytes(me7Xdf.readBytes()) }
        val newDef = store.addDefinition(carId, CarDefinitions(xdf = newXdf.absolutePath))
        store.importRevision(carId, otherBin("stage2.bin"), "Stage 2", null, onTheCar = true, definitionId = newDef.id)
        store.setActiveRevision(carId, 1)
        val controller = AppProjectController(store, dispatchers = immediateDispatchers)
        controller.openCar(carId)
        // The car's own definitions are now Rev. 1's.
        controller.selectRevisionDefinition(1, newDef.id)
        val logLibrary = StoreCarLogLibraryRepository(controller, dispatchers = immediateDispatchers)
        val log = assertIs<ImportResult.Imported>(
            logLibrary.import(controller.openCar.value!!, 0, listOf(writeDs1("unknown.csv", "elsewhere.bin"))).single(),
        ).log

        showDetail(controller, logLibrary, log.id, QueueChooser(ArrayDeque())) { _, reopen ->
            // Filed under Rev. 0, from an unknown file: what is shown is borrowed from Rev. 0.
            onNodeWithTag("log-linked-definitions-how").assertTextEquals("old.xdf")
            onNodeWithTag("log-linked-definitions-value").assertTextEquals("Borrowed from Rev. 0 for now")

            // Rev. 0 without definitions of its own takes the car's: those are Rev. 1's.
            store.setRevisionDefinition(carId, 0, null)
            waitForIdle()
            reopen()
            onNodeWithTag("log-linked-definitions-how").assertTextEquals("new.xdf")
            onNodeWithTag("log-linked-definitions-value").assertTextEquals("Borrowed from Rev. 1 for now")

            // And with no revision that has them, no revision is claimed.
            store.setRevisionDefinition(carId, 1, null)
            waitForIdle()
            reopen()
            onNodeWithTag("log-linked-definitions-value").assertTextEquals("This car's definitions")
        }
    }

    @Test
    fun `a log that cannot be moved after its BIN was added stays visible as failed and can be moved later`() {
        val store = ProjectStore(File(tempDir, "store-move"))
        val carId = ds1Car(store)
        val stage2 = otherBin("stage2.bin")
        val controller = AppProjectController(store, dispatchers = immediateDispatchers)
        controller.openCar(carId)
        val logLibrary = StoreCarLogLibraryRepository(controller, dispatchers = immediateDispatchers)
        val log = assertIs<ImportResult.Imported>(
            logLibrary.import(controller.openCar.value!!, 0, listOf(writeDs1("pull.csv", "stage2.bin"))).single(),
        ).log
        // A folder where Rev. 1's log index goes: the BIN is added, then writing the index fails.
        val blocker = File(store.revisionLogDir(carId, 1), "logs.json")
        val chooser = object : FileChooser {
            override fun open(title: String, filter: ((name: String) -> Boolean)?): File {
                File(blocker, "keep").apply { parentFile.mkdirs(); writeText("x") }
                return stage2
            }

            override fun save(title: String, suggestedName: String?): File? = null
        }

        showDetail(controller, logLibrary, log.id, chooser) { nav, reopen ->
            onNodeWithTag("log-detail-add-revision").performClick()
            waitForIdle()

            assertEquals(2, controller.openCar.value!!.revisions.size)
            assertEquals(1, logLibrary.count(carId, 0))
            onNodeWithTag("log-detail-add-revision-error").assertExists()
            onNodeWithTag("log-detail-add-revision").assertDoesNotExist()
            onNodeWithTag("log-detail-move-log").assertTextContains("Move log into Rev. 1")

            // The way back is still there after leaving the page.
            reopen()
            onNodeWithTag("log-detail-move-log").assertTextContains("Move log into Rev. 1")

            blocker.deleteRecursively()
            onNodeWithTag("log-detail-move-log").performClick()
            waitForIdle()

            val moved = logLibrary.list(carId, 1).single()
            assertEquals(0, logLibrary.count(carId, 0))
            assertEquals(2, controller.openCar.value!!.revisions.size)
            assertEquals(CarSection.LogDetail(moved.id), nav.carSection)
            onNodeWithTag("log-detail-add-revision-error").assertDoesNotExist()
            onNodeWithTag("log-detail-move-log").assertDoesNotExist()
            onNodeWithTag("log-linked-revision-verdict").assertTextContains("Last-flashed file has the name of Rev. 1's file")
        }
    }
    private fun drafts(controller: AppProjectController) = module {
        single<DraftRepository> { StoreDraftRepository(controller.draftService, controller.logStore) }
    }

}
