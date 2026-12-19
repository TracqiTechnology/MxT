package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.runSkikoComposeUiTest
import data.model.EcuPlatform
import data.project.ProjectStore
import org.junit.jupiter.api.Tag
import ui.components.LocalFileChooser
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.screens.projects.QuickStart
import ui.screens.projects.rememberQuickStart
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * A file dropped on the window. A real OS drag cannot be injected into a Compose test, so these call the
 * state holder's drop entry point (the one the window's drop target calls) on the real app.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class QuickCarDropReplayTest : QuickCarBase() {

    private fun dropApp(test: SkikoComposeUiTest.(QuickStart) -> Unit) {
        val active = projectFixture ?: ReplayHarness.currentFixture()
        val navState = NavigationState()
        lateinit var quickStart: QuickStart
        runSkikoComposeUiTest(size = WINDOW, testTimeout = 10.minutes) {
            setContent {
                active.ProvideKoin {
                    CompositionLocalProvider(LocalFileChooser provides FakeFileChooser()) {
                        quickStart = rememberQuickStart(navState)
                        MxTApp(navState, quickStart)
                    }
                }
            }
            waitForIdle()
            test(quickStart)
        }
    }

    @Test
    fun `dropping the 551M BIN starts the same car as Open a BIN`() {
        val folder = userFolder()
        val store = firstStart()
        dropApp { qs ->
            runOnIdle { qs.onFilesDropped(listOf(File(folder, me7Bin.name))) }
            waitForTag("copy-notice")
            val car = store.cars.value.single()
            assertEquals("8D0907551M-0002", car.name)
            assertEquals("unfiled", car.customerId)
            assertEquals(EcuPlatform.ME7, car.family)
            assertEquals(me7BinSha, ProjectStore.sha256(store.revisionBin(car.id, 0)))
            assertTrue(File(store.carDir(car.id), "draft/R1.bin").isFile)
        }
    }

    @Test
    fun `dropping an ME7 BIN while a MED9 car is open still lands on the log bar of R0`() {
        val med9Folder = userFolder(med9Bin, withXdf = false)
        val me7Folder = userFolder()
        val store = firstStart()
        dropApp { qs ->
            runOnIdle { qs.onFilesDropped(listOf(File(med9Folder, med9Bin.name))) }
            waitForTag("copy-notice")
            assertEquals(EcuPlatform.MED9, store.cars.value.single().family)

            runOnIdle { qs.onFilesDropped(listOf(File(me7Folder, me7Bin.name))) }
            waitUntil(timeoutMillis = WAIT_MS) { store.cars.value.size == 2 && projectFixture!!.openCar?.family == EcuPlatform.ME7 }
            waitForTag("tool-logs-label")
            assertTrue(text("tool-logs-label").startsWith("No logs in R0 yet"), text("tool-logs-label"))
            assertEquals("Import logs into R0…", text("tool-logs-import"))
        }
    }

    @Test
    fun `dropping a log starts the same car as Open a log`() {
        val store = firstStart()
        dropApp { qs ->
            runOnIdle { qs.onFilesDropped(listOf(me7Log)) }
            waitForTag("plotter-data-panel")
            assertPlotterHasLog("logs/me7logger.csv", signalsIn(me7Log))
            val car = store.cars.value.single()
            assertEquals("me7logger", car.name)
            assertTrue(car.revisions.isEmpty())
            assertEquals(1, projectFixture!!.controller.logStore.list(car.id, data.logs.RevisionLogStore.UNASSIGNED_REVISION).size)
        }
    }

    @Test
    fun `an XDF, two files and a folder are refused with a reason and nothing is made`() {
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val folder = tempDir("mxt-user-folder")
        dropApp { qs ->
            runOnIdle { qs.onFilesDropped(listOf(me7Xdf)) }
            waitForTag("quick-error-dialog")
            assertTrue(text("quick-error-reason").contains("8D0907551M-20190711.xdf isn't a log MxT reads"), text("quick-error-reason"))
            click("quick-error-ok")

            runOnIdle { qs.onFilesDropped(listOf(me7Bin, me7Log)) }
            waitForTag("quick-error-dialog")
            assertTrue(text("quick-error-reason").contains("one BIN or one log at a time"), text("quick-error-reason"))
            click("quick-error-ok")

            runOnIdle { qs.onFilesDropped(listOf(folder)) }
            waitForTag("quick-error-dialog")
            assertTrue(text("quick-error-reason").contains("is a folder"), text("quick-error-reason"))
            click("quick-error-ok")
            assertFalse(exists("quick-error-dialog"))
        }
        assertTrue(store.cars.value.isEmpty())
        assertFalse(unfiledRecord(root).exists())
    }

    @Test
    fun `a drag over the window shows the drop prompt and leaving takes it away`() {
        firstStart()
        dropApp { qs ->
            assertFalse(exists("quick-drop-overlay"))
            runOnIdle { qs.dragging = true }
            waitForTag("quick-drop-overlay")
            assertEquals("Drop a BIN or a log to start a car", text("quick-drop-text"))
            runOnIdle { qs.dragging = false }
            waitUntil(timeoutMillis = WAIT_MS) { !exists("quick-drop-overlay") }
        }
    }
}
