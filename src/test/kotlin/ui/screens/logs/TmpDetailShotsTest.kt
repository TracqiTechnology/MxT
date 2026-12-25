package ui.screens.logs

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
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
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.dsl.koinApplication
import ui.components.FileChooser
import ui.components.LocalFileChooser
import ui.navigation.CarSection
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import androidx.compose.foundation.background
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.captureToImage
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class TmpDetailShotsTest {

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
    fun `Used by displays concrete per-step contributions on real ME7 log and opens its step`() {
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
                )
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
                            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.background(ui.theme.TqTheme.colors.bg).testTag("page")) { LogDetailScreen(currentCar!!, imported.log.id, nav) }
                        }
                    }
                }
                waitForIdle()

                javax.imageio.ImageIO.write(onNodeWithTag("page").captureToImage().toAwtImage(), "png", File("/Volumes/dev-storage/Developer/Temp/agents/claude-501/s/568503884312/scratchpad/shots", "detail-dark-1100.png"))
                waitUntil(timeoutMillis = 30_000) { runCatching { onNodeWithTag("log-used-by-ldrpid").assertTextContains("778 WOT rows", substring = true) }.isSuccess }
                onNodeWithTag("log-used-by-simulator").performScrollTo()
                waitForIdle()
                javax.imageio.ImageIO.write(onNodeWithTag("page").captureToImage().toAwtImage(), "png", File("/Volumes/dev-storage/Developer/Temp/agents/claude-501/s/568503884312/scratchpad/shots", "detail-usedby-dark-1100.png"))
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
                )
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
                            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.background(ui.theme.TqTheme.colors.bg).testTag("page")) { LogDetailScreen(currentCar!!, currentLogId, nav) }
                        }
                    }
                }
                waitForIdle()

                // Initially Unknown revision with banner, Borrowed definitions, and "Add file as Rev. 1".
                onNodeWithTag("log-detail-banner-text").assertTextContains("Last-flashed file's name isn't one of this car's revisions")
                onNodeWithTag("log-detail-add-revision").assertTextContains("Add file as Rev. 1")
                onNodeWithTag("log-linked-definitions-value").assertTextContains("Borrowed from Rev. 0 for now")

                javax.imageio.ImageIO.write(onNodeWithTag("page").captureToImage().toAwtImage(), "png", File("/Volumes/dev-storage/Developer/Temp/agents/claude-501/s/568503884312/scratchpad/shots", "detail-unknown-light-1100.png"))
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
}
