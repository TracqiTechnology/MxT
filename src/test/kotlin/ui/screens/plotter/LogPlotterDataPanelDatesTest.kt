package ui.screens.plotter

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runSkikoComposeUiTest
import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.RevisionLogStore
import data.logs.StoredLog
import data.model.EcuPlatform
import data.project.Car
import data.project.Revision
import di.FakeLogPlotterRepository
import di.LocalMxTKoin
import di.MxTKoin
import di.fakeMxTModule
import domain.model.logplotter.UniversalLogLoader
import domain.port.DispatcherProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ui.components.FileChooser
import ui.components.LocalFileChooser
import ui.components.LocalLocalizedDates
import ui.components.LocalizedDates
import ui.theme.MxTTheme
import java.io.File
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The left data panel shows a date after each revision label and the recording time under each log, in the
 * user's locale. German is used because its `14.10.2025 15:42` cannot be mistaken for the US layout the
 * panel would show if the locale were ignored.
 */
@OptIn(ExperimentalTestApi::class)
class LogPlotterDataPanelDatesTest {

    private val me7WotCsv = File("example/me7/logs/me7/log_typical_20180722_131032.csv")
    private val german = LocalizedDates(Locale.GERMANY)

    private class GatedDispatcherProvider(
        override val io: CoroutineDispatcher,
        override val default: CoroutineDispatcher = Dispatchers.Unconfined,
        override val main: CoroutineDispatcher = Dispatchers.Unconfined,
    ) : DispatcherProvider

    private fun revision(number: Int, createdAt: String) =
        Revision(number = number, name = "R$number", binFileName = "R$number.bin", sourceFileName = "x.bin", createdAt = createdAt)

    // 12:00 UTC is the same calendar day in every zone from UTC-12 to UTC+11.
    private val car = Car(
        id = "car-s4", customerId = "cust-1", name = "2000 Audi S4", family = EcuPlatform.ME7,
        createdAt = "2025-01-01T12:00:00Z",
        revisions = listOf(revision(0, "2025-09-01T12:00:00Z"), revision(2, "2025-10-14T12:00:00Z")),
    )

    private fun storedLog(revision: Int, file: File, startedAt: String?) = StoredLog(
        carId = car.id, revision = revision, file = file, origin = LogOrigin.IMPORTED, originalName = file.name,
        addedAt = "2026-02-03T04:05:06Z", sha256 = "sha-$revision-${file.name}",
        facts = LogFacts(kind = LogKind.ME7LOGGER_CSV, startedAt = startedAt),
    )

    private val noChooser = object : FileChooser {
        override fun open(title: String, filter: ((name: String) -> Boolean)?): File? = null
        override fun openMultiple(title: String, filter: ((name: String) -> Boolean)?): List<File> = emptyList()
        override fun save(title: String, suggestedName: String?): File? = null
    }

    /** R2: a log recorded 14 Oct 2025 15:42. R0: a log whose file states no start. Car logs: one recorded 03 Mar 2025 09:05. */
    private fun withPanel(dir: File, body: androidx.compose.ui.test.ComposeUiTest.() -> Unit) {
        val r2 = File(dir, "r2_pull.csv").apply { writeText("stub") }
        val r0 = File(dir, "r0_pull.csv").apply { writeText("stub") }
        val loose = File(dir, "loose.csv").apply { writeText("stub") }
        val repo = FakeLogPlotterRepository().apply {
            cars += car
            carLogs[car.id] = mutableMapOf(
                2 to listOf(storedLog(2, r2, startedAt = "2025-10-14T15:42:07")),
                0 to listOf(storedLog(0, r0, startedAt = null)),
                RevisionLogStore.UNASSIGNED_REVISION to listOf(storedLog(RevisionLogStore.UNASSIGNED_REVISION, loose, startedAt = "2025-03-03T09:05:00")),
            )
            assertTrue(me7WotCsv.isFile, "Expected bundled ME7 WOT fixture at ${me7WotCsv.path}")
            tablesByPath[r2.absolutePath] = UniversalLogLoader.load(me7WotCsv, id = "R2/${r2.name}", label = r2.name, revision = 2)
        }
        val io = StandardTestDispatcher()
        val koinApp = MxTKoin.createApplication(listOf(fakeMxTModule(dispatchers = GatedDispatcherProvider(io = io), plotter = repo)))
        try {
            runSkikoComposeUiTest(size = Size(1440f, 900f)) {
                mainClock.autoAdvance = false
                setContent {
                    CompositionLocalProvider(
                        LocalMxTKoin provides koinApp.koin,
                        LocalFileChooser provides noChooser,
                        LocalLocalizedDates provides german,
                    ) {
                        MxTTheme(darkTheme = true) { LogPlotterScreen(car) }
                    }
                }
                mainClock.advanceTimeByFrame()
                io.scheduler.advanceUntilIdle()
                mainClock.advanceTimeByFrame()
                mainClock.advanceTimeByFrame()
                body()
            }
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `pulls panel puts the creation date after each revision label and the recording time under each pull`(@TempDir dir: File) =
        withPanel(dir) {
            onNodeWithText("Rev. 2 · 14.10.2025").assertIsDisplayed()
            onNodeWithText("Rev. 0 · 01.09.2025").assertIsDisplayed()
            assertTrue(
                onAllNodesWithText("Car logs ·", substring = true).fetchSemanticsNodes().isEmpty(),
                "Car logs is no revision and has no date",
            )
            onNodeWithTag("plotter-pull-recorded-R2/r2_pull.csv#P1", useUnmergedTree = true).assertTextEquals("14.10.2025 15:42")
        }

    @Test
    fun `full log panel puts the creation date after each revision label and the recording time under each log`(@TempDir dir: File) =
        withPanel(dir) {
            onNodeWithTag("plotter-mode-FULL_LOG").performClick()
            mainClock.advanceTimeByFrame()

            onNodeWithText("Rev. 2 · 14.10.2025").assertIsDisplayed()
            onNodeWithText("Rev. 0 · 01.09.2025").assertIsDisplayed()
            onNodeWithTag("plotter-fulllog-rev--1").assertIsDisplayed()
            assertTrue(onAllNodesWithText("Car logs ·", substring = true).fetchSemanticsNodes().isEmpty())

            onNodeWithTag("plotter-log-recorded-R2/r2_pull.csv", useUnmergedTree = true).assertTextEquals("14.10.2025 15:42")
            onNodeWithTag("plotter-log-recorded-logs/loose.csv", useUnmergedTree = true).assertTextEquals("03.03.2025 09:05")
            assertEquals(
                0, onAllNodesWithTag("plotter-log-recorded-R0/r0_pull.csv", useUnmergedTree = true).fetchSemanticsNodes().size,
                "a log whose file states no start time shows no time, not its import time",
            )
            onNodeWithTag("plotter-log-row-R0/r0_pull.csv").assertIsDisplayed()
        }
}
