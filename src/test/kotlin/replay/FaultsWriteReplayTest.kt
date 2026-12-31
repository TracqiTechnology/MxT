package replay

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import data.logs.ImportResult
import data.model.EcuPlatform
import data.project.draft.DraftCar
import data.project.draft.WriteTarget
import di.rememberLdrpidViewModel
import domain.model.me7.Me7Checksum
import domain.port.BinWriteOutcome
import org.junit.jupiter.api.Tag
import support.TestCarFixture
import support.runReplayUiTest
import ui.screens.ldrpid.BoostControlView
import ui.screens.ldrpid.LdrpidScreen
import ui.screens.ldrpid.LdrpidViewModel
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * End-to-end readback and byte-diff verification for the ME7 Faults view (`NDLDRAPU`, `TDLDRA`, `EDLDRP`, `SDLDRL`)
 * on the stock S4 551M binary and XDF.
 *
 * Exact addresses in `8D0907551M-20190711.xdf`:
 *   - `NDLDRAPU`: 0x1999A (2 × 8-bit unsigned, `40.0 * X`, stock `[75, 65]` = `[3000, 2600]` rpm)
 *   - `TDLDRA`:   0x1999D (1 × 8-bit unsigned, `0.05 * X`, stock `30` = `1.50` s)
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class FaultsWriteReplayTest : ReplayTestBase() {

    private companion object {
        const val NDLDRAPU_ADDR = 0x1999A
        const val TDLDRA_ADDR = 0x1999D
    }

    @Test
    fun `Faults view writes only changed NDLDRAPU and TDLDRA bytes and leaves unchanged binary untouched`() {
        val bin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
        val xdf = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
        val tune = loadTune(
            EcuPlatform.ME7, xdf, bin, "/profiles/MBox.mxtprofile.json",
            xdfReady = { defs -> defs.any { it.tableName == "NDLDRAPU" } },
            mapsReady = { tables -> tables.any { it.first.tableName == "NDLDRAPU" } }
        )
        val fixture = tune.fixture
        val car = checkNotNull(fixture.openCar)
        val pull = File(fixture.root, "slow-spool.csv").apply {
            writeText(buildString {
                appendLine("TimeStamp,TIME,nmot,wdkba,ldtvm,pvdks_w,pus_w,plsol_w,gangi,tans")
                for (i in 0..26) {
                    val t = i * 0.10
                    val rpm = 2400 + i * 100
                    val act = if (rpm < 4200) 1800 else 2150
                    appendLine("$t,$t,$rpm,100,70,$act,1000,2200,3,20")
                }
            })
        }
        assertIs<ImportResult.Imported>(fixture.logLibrary.import(car, 0, listOf(pull)).single())

        val stockBytes = tune.binFile.readBytes()
        assertEquals(75, stockBytes[NDLDRAPU_ADDR].toInt() and 0xFF, "stock NDLDRAPU[0] = 3000 rpm")
        assertEquals(65, stockBytes[NDLDRAPU_ADDR + 1].toInt() and 0xFF, "stock NDLDRAPU[1] = 2600 rpm")
        assertEquals(30, stockBytes[TDLDRA_ADDR].toInt() and 0xFF, "stock TDLDRA = 1.50 s")

        lateinit var vm: LdrpidViewModel
        val dark = mutableStateOf(true)
        runReplayUiTest(size = Size(1100f, 800f)) {
            setFixtureContent {
                val scoped = rememberLdrpidViewModel()
                SideEffect { vm = scoped }
                MxTTheme(dark.value) { Surface(Modifier.fillMaxSize()) { LdrpidScreen(viewModel = scoped) } }
            }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                vm.uiState.value.faultAnalysis != null && !vm.uiState.value.showProgress
            }
            onNodeWithTag("ldrpid-view-${BoostControlView.FAULTS.ordinal}").performClick()
            waitForIdle()
            onNodeWithTag("ldrpid-faults-chart").assertIsDisplayed()

            // Light theme renders cleanly at 1100x800 too.
            dark.value = false
            waitForIdle()
            onNodeWithTag("ldrpid-faults-write-band").assertIsDisplayed()
            dark.value = true
            waitForIdle()

            // No button or link inside Faults' write band opens another page.
            val bandClickables = onAllNodes(
                hasClickAction() and hasAnyAncestor(hasTestTag("ldrpid-faults-write-band"))
            ).fetchSemanticsNodes()
            assertEquals(1, bandClickables.size, "Faults write band must contain only its write button, no page navigation links")

            // Only NDLDRAPU changed -> write button names NDLDRAPU.
            val writeNd = onNode(
                hasText("Write NDLDRAPU", substring = true) and hasClickAction() and
                    hasAnyAncestor(hasTestTag("ldrpid-faults-write-band"))
            )
            writeNd.assertIsDisplayed().performClick()
            waitForIdle()
            onNodeWithText("Are you sure you want to write NDLDRAPU to the binary?").assertExists()
            val commitBeforeNd = fixture.binWriter.commitCount.value
            mainClock.autoAdvance = false
            onNodeWithText("Yes").performClick()
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                fixture.binWriter.commitCount.value > commitBeforeNd &&
                    !fixture.calibration.state.value.isReading &&
                    !fixture.calibration.state.value.isRereadPending
            }

            val draftBin = checkNotNull(fixture.drafts.draftOf(DraftCar(car.id, fixture.store.carDir(car.id)))?.binFile ?: tune.binFile)
            val afterNd = draftBin.readBytes()
            // Hand derivation: [3600, 3200] / 40 = [90, 80].
            assertEquals(90, afterNd[NDLDRAPU_ADDR].toInt() and 0xFF, "written NDLDRAPU[0] = 3600 rpm")
            assertEquals(80, afterNd[NDLDRAPU_ADDR + 1].toInt() and 0xFF, "written NDLDRAPU[1] = 3200 rpm")
            assertEquals(30, afterNd[TDLDRA_ADDR].toInt() and 0xFF, "TDLDRA untouched")
            val ndChanged = stockBytes.indices.filter { stockBytes[it] != afterNd[it] }
            val ndAllowed = listOf(NDLDRAPU_ADDR..(NDLDRAPU_ADDR + 1)) + Me7Checksum.checksumByteRanges(afterNd)
            assertTrue(
                ndChanged.all { at -> ndAllowed.any { at in it } },
                "NDLDRAPU write touched unexpected offsets: ${ndChanged.filter { at -> ndAllowed.none { at in it } }}"
            )

            // Readback matches newly written file, so nothing left to write.
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                vm.uiState.value.faultWritePlan is domain.model.ldrpid.UnderboostFault.WritePlan.Unchanged
            }
            assertEquals(
                listOf(3600.0, 3200.0),
                vm.uiState.value.faultMaps.ndldrapu!!.second.zAxis[0].toList()
            )
            val inFaultsBand = hasAnyAncestor(hasTestTag("ldrpid-faults-write-band"))
            val success = onNode(inFaultsBand and hasText("Written successfully"))
            mainClock.advanceTimeBy(250)
            success.assertIsDisplayed()
            // Typing TDLDRA = 2.00 writes ONLY TDLDRA (0x1999D = 40).
            val beforeTd = draftBin.readBytes()
            onNodeWithTag("ldrpid-faults-tdldra").performScrollTo().performTextReplacement("2.00")
            mainClock.advanceTimeBy(250)
            success.assertDoesNotExist()
            mainClock.autoAdvance = true
            waitForIdle()
            onNode(
                hasText("Write TDLDRA", substring = true) and hasClickAction() and
                    hasAnyAncestor(hasTestTag("ldrpid-faults-write-band"))
            ).assertIsDisplayed().performClick()
            waitForIdle()
            onNodeWithText("Are you sure you want to write TDLDRA to the binary?").assertExists()
            val commitBeforeTd = fixture.binWriter.commitCount.value
            onNodeWithText("Yes").performClick()
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                fixture.binWriter.commitCount.value > commitBeforeTd &&
                    !fixture.calibration.state.value.isReading &&
                    !fixture.calibration.state.value.isRereadPending
            }

            val afterTd = draftBin.readBytes()
            assertEquals(40, afterTd[TDLDRA_ADDR].toInt() and 0xFF, "written TDLDRA = 2.00 s")
            val tdChanged = beforeTd.indices.filter { beforeTd[it] != afterTd[it] }
            val tdAllowed = listOf(TDLDRA_ADDR..TDLDRA_ADDR) + Me7Checksum.checksumByteRanges(afterTd)
            assertTrue(
                tdChanged.all { at -> tdAllowed.any { at in it } },
                "TDLDRA write touched unexpected offsets: ${tdChanged.filter { at -> tdAllowed.none { at in it } }}"
            )
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                vm.uiState.value.faultWritePlan is domain.model.ldrpid.UnderboostFault.WritePlan.Unchanged
            }
            assertEquals(2.00, domain.model.ldrpid.UnderboostFault.scalarValue(vm.uiState.value.faultMaps.tdldra!!.second)!!, 1e-6)

            // A question for a stale draft identity reaches the real gateway's target check.
            val asked = assertIs<WriteTarget.ToDraft>(fixture.binWriter.resolveWriteTarget())
            val stale = WriteTarget.ToDraft(asked.draft.copy(createdAt = asked.draft.createdAt.minusSeconds(1)))
            val commits = fixture.binWriter.commitCount.value
            onNodeWithTag("ldrpid-faults-tdldra").performScrollTo().performTextReplacement("2.10")
            runOnIdle { vm.requestFaultWrite(stale) }
            onNodeWithText("Are you sure you want to write TDLDRA to the binary?").assertExists()
            mainClock.autoAdvance = false
            onNodeWithText("Yes").performClick()
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { vm.uiState.value.faultWriteOutcome != null }
            assertEquals(BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED), vm.uiState.value.faultWriteOutcome)
            mainClock.advanceTimeBy(3200)
            val refusal = onNode(inFaultsBand and hasText("Write failed: ${WriteTarget.DRAFT_CHANGED}"))
            refusal.assertIsDisplayed()
            assertContentEquals(afterTd, draftBin.readBytes())
            assertEquals(commits, fixture.binWriter.commitCount.value)

            val stockRevision = fixture.store.revisionBin(car.id, 0)
            runOnIdle { fixture.controller.openRevision(0) }
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                TestCarFixture.sameFile(fixture.calibration.state.value.mapSource, stockRevision) &&
                    vm.uiState.value.faultWriteOutcome == null
            }
            mainClock.advanceTimeByFrame()
            refusal.assertDoesNotExist()
        }
    }
}
