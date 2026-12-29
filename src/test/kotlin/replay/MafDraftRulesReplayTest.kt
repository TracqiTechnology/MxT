package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import data.logs.ImportResult
import data.logs.StoredLog
import data.model.EcuPlatform
import data.project.draft.DraftCar
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CarLogLibraryRepository.ToolLogChoice
import domain.session.CarFlowHistory
import domain.session.FlowStop
import domain.session.StepStatus
import domain.session.draftChangesFkkvs
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.MAF
import replay.FuelingBandTestHelpers.isBandWriteEnabled
import replay.RevisionLogsInteractions.markUnderTag
import support.runReplayUiTest
import ui.navigation.CarSection
import ui.navigation.NavigationState
import ui.screens.logs.LogTool
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import ui.screens.logs.resolveToolLogs
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A draft whose FKKVS moved has already taken out the error the logs show, so the MAF page does not read them by
 * itself; the injector constant does not count, since a right constant leaves the trims as they were.
 */
@OptIn(ExperimentalTestApi::class)
class MafDraftRulesReplayTest : ReplayTestBase() {

    private val stop = FlowStop(MAF, "MLHFM")

    @Test
    fun `after FKKVS changed in the draft neither the page nor its dot reads the automatic logs`() = withDraft("FKKVS") { car ->
        val fixture = car.fixture
        val nav = NavigationState()
        val history = fixture.koin.get<CarFlowHistory>()
        runReplayUiTest(size = Size(1440f, 900f)) {
            showCarApp(FakeFileChooser(), nav, fixture = fixture)
            runOnUiThread { check(nav.openStep(MAF, "MLHFM")) }
            waitUntil("finished Guided steps scan", timeoutMillis = 30_000) {
                history.scans.value[car.id]?.settled == true
            }
            waitForIdle()

            assertEquals(StepStatus.NONE, history.scans.value.getValue(car.id).stops.getValue(stop))
            assertEquals(null, markUnderTag("step-MAF"))
            assertEquals(false, isBandWriteEnabled("maf-write-band"))

            // The log's own page reads the same selection as the MAF page.
            val log = fixture.logLibrary.list(car.id, 0).first()
            runOnUiThread { nav.openCarSection(CarSection.LogDetail(log.id)) }
            waitUntil("the log's page", timeoutMillis = 30_000) {
                onAllNodes(hasText("Used by")).fetchSemanticsNodes().isNotEmpty()
            }
            waitForIdle()
            onNodeWithTag("log-used-by-${LogTool.MAF.key}", useUnmergedTree = true).assertDoesNotExist()
        }
    }

    @Test
    fun `after KRKTE changed in the draft the logs count as before`() = withDraft("KRKTE") { car ->
        val fixture = car.fixture
        val nav = NavigationState()
        val history = fixture.koin.get<CarFlowHistory>()
        runReplayUiTest(size = Size(1440f, 900f)) {
            showCarApp(FakeFileChooser(), nav, fixture = fixture)
            runOnUiThread { check(nav.openStep(MAF, "MLHFM")) }
            waitUntil("the logs produce a page write", timeoutMillis = 30_000) { isBandWriteEnabled("maf-write-band") }
            waitUntil("finished Guided steps scan", timeoutMillis = 30_000) {
                history.scans.value[car.id]?.stops?.get(stop) == StepStatus.READY
            }
            assertEquals("Ready to write", markUnderTag("step-MAF"))
        }
    }

    @Test
    fun `a log ticked by hand for one loop is read and brings back none of the other loop's automatic logs`() =
        withDraft("FKKVS") { car ->
            val fixture = car.fixture
            val library = fixture.logLibrary
            val logs = library.analysisSnapshot(car.car).let { library.list(car.id, 0) }.sortedBy { it.name }
            val changed = draftChangesFkkvs(
                fixture.drafts, DraftCar(car.id, fixture.store.carDir(car.id)),
                fixture.calibration.state.value.definitionsInBin,
            )
            assertEquals(true, changed)
            assertEquals(emptyList<String>(), read(car, changed).map { it.name })

            library.setChoice(car.id, "closed-loop", ToolLogChoice(0, setOf(logs[0].id)))
            assertEquals(listOf(logs[0].name), read(car, changed).map { it.name })

            library.setChoice(car.id, "open-loop", ToolLogChoice(0, setOf(logs[1].id)))
            assertEquals(logs.map { it.name }, read(car, changed).map { it.name }.sorted())
        }

    private fun read(car: LogsCar, draftFuelDiffers: Boolean): List<StoredLog> {
        val library = car.fixture.logLibrary
        val deadline = System.currentTimeMillis() + 60_000
        while (!library.analysisSnapshot(car.car).ready) {
            check(System.currentTimeMillis() < deadline) { "The revisions and logs were not analysed" }
            Thread.sleep(50)
        }
        return resolveToolLogs(car.car, LogTool.MAF, library, draftFuelDiffers = draftFuelDiffers).logs
    }

    /** The car with two closed-loop logs on R0 and an open draft in which the first cell of [mapName] is changed. */
    private fun withDraft(mapName: String, check: (LogsCar) -> Unit) {
        MafPublicCar.install().use { car ->
            val fixture = car.fixture
            for (path in listOf(ClosedOpenLoopW8.ME7_LOG, ClosedOpenLoopW8.ME7_LOG_2)) {
                assertIs<ImportResult.Imported>(fixture.logLibrary.import(car.car, 0, listOf(File(path))).single())
            }
            val tables = fixture.awaitTables()
            val (definition, map) = tables.first { (definition, _) ->
                definition.tableName == mapName && (mapName != "KRKTE" || definition.zAxis.unit == "ms/%")
            }
            if (mapName == "KRKTE") fixture.selectMap(CalibrationMapSlot.KRKTE, definition)
            val changed = Map3d(map).also { it.zAxis[0][0] = it.zAxis[0][0] * 1.05 }
            assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(definition, changed))
            val draft = checkNotNull(MafPublicCar.draft(car))
            awaitFlow(fixture.calibration.state, "the draft's calibration") { !it.isReading && it.mapSource == draft }
            check(car)
        }
    }
}
