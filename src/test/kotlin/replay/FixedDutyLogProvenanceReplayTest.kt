package replay

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import data.logs.ImportResult
import data.model.EcuPlatform
import data.project.draft.Draft
import di.rememberLdrpidViewModel
import domain.port.CarLogLibraryRepository.ToolLogChoice
import org.junit.jupiter.api.io.TempDir
import support.runReplayUiTest
import ui.screens.ldrpid.FixedDutyBandMode
import ui.screens.ldrpid.LdrpidScreen
import ui.screens.ldrpid.LdrpidUiState
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.logs.LogTool
import ui.theme.MxTTheme
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class FixedDutyLogProvenanceReplayTest : ReplayTestBase() {
    @Test
    fun `flat ordinary tune logs complete the sweep from older coverage`(@TempDir directory: File) {
        val tune = loadMe7(directory, flatStock = true)
        val car = assertNotNull(draftCar).car
        setFlatDuty(tune.binFile, dutyWord = 2000)
        tune.fixture.drafts.finish(car, "Ordinary flat tune")
        val draft = tune.fixture.drafts.create(car, fromParent = 1)

        assertSweep(tune, draft, logRevision = 1, loggedDuty = 10, reach = 0, goal = 0, band = FixedDutyBandMode.Finish) {
            assertNull(assertNotNull(it.fixedDuty).history.heldDuty, "The active draft inherits an ordinary tune")
        }
    }

    @Test
    fun `flat stock logs supply the older baseline and its goal`(@TempDir directory: File) {
        val tune = loadMe7(directory, flatStock = true)
        val draft = assertNotNull(draftCar).draft

        assertSweep(tune, draft, logRevision = 0, loggedDuty = 20, reach = 0, goal = 10, band = FixedDutyBandMode.Next(10)) {
            assertNull(assertNotNull(it.fixedDuty).history.heldDuty)
        }
    }

    @Test
    fun `logs from a missing historical BIN leave the guided baseline required`(@TempDir directory: File) {
        val tune = loadMe7(directory)
        val fixture = tune.fixture
        val car = assertNotNull(draftCar).car
        fixture.drafts.finish(car, "Historical tune")
        val draft = fixture.drafts.create(car, fromParent = 0)
        assertTrue(fixture.store.revisionBin(car.id, 1).delete(), "The historical BIN must be absent")

        assertSweep(tune, draft, logRevision = 1, loggedDuty = 10, reach = -1, goal = 50, band = FixedDutyBandMode.Next(0)) {
            assertNull(assertNotNull(it.fixedDuty).history.refusal, "The open draft's own line is readable")
        }
    }

    @Test
    fun `logs from a flat revision with a missing ancestor cannot qualify the sweep`(@TempDir directory: File) {
        val tune = loadMe7(directory)
        val fixture = tune.fixture
        val car = assertNotNull(draftCar).car
        fixture.drafts.finish(car, "Historical parent")
        val historical = fixture.drafts.create(car, fromParent = 1)
        setFlatDuty(historical.binFile, dutyWord = 2000)
        fixture.drafts.finish(car, "Historical flat tune")
        val draft = fixture.drafts.create(car, fromParent = 0)
        assertTrue(fixture.store.revisionBin(car.id, 1).delete(), "Only the historical ancestor must be absent")

        assertSweep(tune, draft, logRevision = 2, loggedDuty = 10, reach = -1, goal = 50, band = FixedDutyBandMode.Next(0)) {
            assertNull(assertNotNull(it.fixedDuty).history.refusal, "The open draft's own line is readable")
        }
    }

    private fun loadMe7(directory: File, flatStock: Boolean = false): LoadedTune {
        val stock = File(PROJECT_ROOT, "binaries/me7/8D0907551M-0002.bin")
        val source = if (flatStock) stock.copyTo(File(directory, "flat-stock.bin")).also {
            setFlatDuty(it, dutyWord = 0)
        } else stock
        return loadTune(
            EcuPlatform.ME7,
            File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"),
            source,
            "/profiles/MBox.mxtprofile.json",
            xdfReady = { definitions -> definitions.any { it.tableName == "KFLDRL" } },
            mapsReady = { tables -> tables.any { it.first.tableName == "KFLDRL" } }
        )
    }

    private fun setFlatDuty(file: File, dutyWord: Int) {
        // 551M KFLDRL: 160 little-endian words at 0x1D7AE, each count 0.005%.
        RandomAccessFile(file, "rw").use { bin ->
            bin.seek(0x1D7AE)
            repeat(160) {
                bin.writeByte(dutyWord and 0xff)
                bin.writeByte(dutyWord shr 8)
            }
        }
    }

    private fun assertSweep(
        tune: LoadedTune,
        draft: Draft,
        logRevision: Int,
        loggedDuty: Int,
        reach: Int,
        goal: Int,
        band: FixedDutyBandMode,
        checkHistory: (LdrpidUiState) -> Unit
    ) {
        val fixture = tune.fixture
        val car = assertNotNull(fixture.openCar)
        awaitFlow(fixture.drafts.current, "open draft Rev. ${draft.number}") {
            it?.number == draft.number && it.binFile == draft.binFile
        }
        val log = File(fixture.root, "pull.csv").apply {
            writeText(buildString {
                appendLine("TimeStamp,TIME,nmot,wdkba,pus_w,ldtvm,pvdks_w,plsol_w,tans,gangi")
                for ((row, rpm) in listOf(2000, 3000, 4000).withIndex()) {
                    repeat(8) { line ->
                        val time = row * 8 + line
                        val duty = if (line < 4) "1.2" else loggedDuty.toString()
                        val boost = if (line < 4) 1550 else 1650
                        appendLine("$time,$time,$rpm,95,1000,$duty,$boost,1100,20,3")
                    }
                }
            })
        }
        val library = fixture.logLibrary
        val stored = assertIs<ImportResult.Imported>(library.import(car, logRevision, listOf(log)).single()).log
        val default = assertNotNull(library.defaultRevision(car)).number
        library.setChoice(car.id, LogTool.LDRPID.key, ToolLogChoice(default, setOf(stored.id)))

        lateinit var vm: LdrpidViewModel
        runReplayUiTest(size = Size(1100f, 800f)) {
            setFixtureContent {
                val scoped = rememberLdrpidViewModel()
                SideEffect { vm = scoped }
                MxTTheme(false) { Surface(Modifier.fillMaxSize()) { LdrpidScreen(viewModel = scoped) } }
            }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                val state = vm.uiState.value
                val context = state.fixedDuty
                !state.showProgress && !state.fixedDutyLoading &&
                    context?.revision == draft.number && context.draft && state.proposal != null
            }
            val state = vm.uiState.value
            checkHistory(state)
            val proposal = assertNotNull(state.proposal)
            assertTrue(proposal.measured.nonLinearSampleCounts.any { row -> row.any { it >= 3 } },
                "Selected logs still reach the ordinary Boost Control calculation")
            assertEquals(emptyList(), state.sweep.runs, "No positively identified run was selected")
            assertEquals(reach, state.sweep.reach, "The selected logs' baseline eligibility")
            assertEquals(goal, state.sweep.goal, "The selected logs' older coverage")
            // Default band is always Finish; enabling the Fixed-duty run tick opens Next.
            assertEquals(FixedDutyBandMode.Finish, state.bandMode)
            val withinBand = hasAnyAncestor(hasTestTag("ldrpid-write-band"))
            onNode(withinBand and hasText("Next run")).assertDoesNotExist()
            if (band is FixedDutyBandMode.Next) {
                runOnIdle { vm.setFixedDutyRun(true) }
                waitForIdle()
                assertEquals(band, vm.uiState.value.bandMode)
                onNode(withinBand and hasText("Write ${band.duty} % run to Rev. ${draft.number}")).assertIsDisplayed()
            }
        }
    }
}
