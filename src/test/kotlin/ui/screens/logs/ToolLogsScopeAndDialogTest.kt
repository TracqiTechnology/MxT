package ui.screens.logs

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import data.logs.CarLogAnalysisSnapshot
import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.LogScope
import data.logs.StoredLog
import data.model.EcuPlatform
import data.project.Car
import data.project.Revision
import di.FakeCarLogLibraryRepository
import di.LocalMxTKoin
import di.fakeMxTModule
import domain.port.CarLogLibraryRepository
import domain.port.DefaultDispatcherProvider
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import org.junit.jupiter.api.Test
import org.koin.dsl.koinApplication
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ToolLogsScopeAndDialogTest {

    private fun rev(n: Int, name: String, onTheCar: Boolean = false) = Revision(
        number = n,
        name = name,
        parent = if (n > 0) n - 1 else null,
        binFileName = "R$n.bin",
        sourceFileName = "R$n.bin",
        flashedOn = null,
        onTheCar = onTheCar,
        createdAt = "2026-11-01T00:00:00Z",
    )

    private fun me7Log(carId: String, revNum: Int, name: String, hasTans: Boolean = true): StoredLog {
        val signals = buildList {
            add("TIME"); add("nmot"); add("wdkba"); add("ldtvm"); add("pvdks_w"); add("pus_w"); add("rl_w")
            if (hasTans) add("tans")
        }
        return StoredLog(
            carId = carId,
            revision = revNum,
            file = File("R$revNum/$name"),
            origin = LogOrigin.IMPORTED,
            originalName = name,
            addedAt = "2026-11-02T13:10:00Z",
            sha256 = "$revNum-$name",
            facts = LogFacts(
                kind = LogKind.ME7LOGGER_CSV,
                startedAt = "2026-11-02T13:10:00",
                durationSeconds = 360.0,
                rows = 1200,
                signals = signals,
            ),
        )
    }

    private fun ds1Log(carId: String, revNum: Int, name: String): StoredLog = StoredLog(
        carId = carId,
        revision = revNum,
        file = File("R$revNum/$name"),
        origin = LogOrigin.IMPORTED,
        originalName = name,
        addedAt = "2026-11-02T13:10:00Z",
        sha256 = "$revNum-$name",
        facts = LogFacts(
            kind = LogKind.DS1_CSV,
            startedAt = "2026-11-02T13:10:00",
            durationSeconds = 60.0,
            rows = 400,
            signals = listOf("Time(s)", "Eng spd(nmot_w)", "Throttle(wdkba)", "Load(rl_w)", "PFI(InjSys_facPrtnPfiTar)"),
        ),
    )

    @Test
    fun `every LogTool and VE_MODEL resolves the required LogScope across all four ECU families`() {
        for (family in EcuPlatform.entries) {
            assertEquals(LogScope.AGREEING_REVISIONS, LogTool.LDRPID.scope(family))
            assertEquals(LogScope.AGREEING_REVISIONS, LogTool.KFVPDKSD.scope(family))
            assertEquals(LogScope.AGREEING_REVISIONS, LogTool.INTAKE_TEMP.scope(family))
            assertEquals(LogScope.AGREEING_REVISIONS, LogTool.OPTIMIZER.scope(family, CalibrationStepId.VE_MODEL))
            assertEquals(LogScope.THIS_REVISION, LogTool.OPTIMIZER.scope(family, CalibrationStepId.SIGNAL_CHAIN))
            assertEquals(LogScope.SINCE_FUEL_CHANGE, LogTool.FUEL_TRIM.scope(family))
            assertEquals(LogScope.SINCE_FUEL_CHANGE, LogTool.DUAL_INJECTION.scope(family))
            assertEquals(LogScope.EVERY_REVISION, LogTool.OPEN_LOOP_AFR.scope(family))
            assertEquals(LogScope.THIS_REVISION, LogTool.CLOSED_LOOP.scope(family))
            assertEquals(LogScope.THIS_REVISION, LogTool.OPEN_LOOP.scope(family))
            assertEquals(LogScope.THIS_REVISION, LogTool.WDKUGDN.scope(family))
            assertEquals(LogScope.THIS_REVISION, LogTool.FKKVS.scope(family))
            assertEquals(LogScope.THIS_REVISION, LogTool.KFZW.scope(family))
            assertEquals(LogScope.THIS_REVISION, LogTool.SIMULATOR.scope(family))
        }
        assertEquals(LogScope.AGREEING_REVISIONS, LogTool.PLSOL.scope(EcuPlatform.ME7))
        assertEquals(LogScope.AGREEING_REVISIONS, LogTool.PLSOL.scope(EcuPlatform.MED9))
        assertEquals(LogScope.AGREEING_REVISIONS, LogTool.PLSOL.scope(EcuPlatform.MOTRONIC))
        assertEquals(LogScope.SINCE_FUEL_CHANGE, LogTool.PLSOL.scope(EcuPlatform.MED17))
    }

    @Test
    fun `single-log tool across agreeing fuel revisions prompts to pick one instead of reading multiple`() {
        val car = Car(
            id = "rs3",
            customerId = "u1",
            name = "RS3",
            family = EcuPlatform.MED17,
            revisions = listOf(rev(1, "v1.1"), rev(2, "v1.2", onTheCar = true)),
            createdAt = "2026-11-01T00:00:00Z",
        )
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 1, listOf(ds1Log(car.id, 1, "r1.csv")))
            putLogs(car.id, 2, listOf(ds1Log(car.id, 2, "r2.csv")))
            snapshotProvider = { CarLogAnalysisSnapshot(ready = true, fuelAgreeingRevisions = setOf(1, 2)) }
        }

        val resolved = resolveToolLogs(car, LogTool.DUAL_INJECTION, lib)
        assertEquals(LogScope.SINCE_FUEL_CHANGE, resolved.scope)
        assertEquals(emptyList(), resolved.logs)
        assertEquals("Pick one of 2 logs", resolved.label)

        // Picking one log explicitly reads that single log.
        lib.setChoice(car.id, LogTool.DUAL_INJECTION.key, CarLogLibraryRepository.ToolLogChoice(2, setOf("R2/r2.csv")))
        val picked = resolveToolLogs(car, LogTool.DUAL_INJECTION, lib)
        assertEquals(listOf("R2/r2.csv"), picked.logs.map { it.id })
        assertEquals("1 log from Rev. 2", picked.label)
    }

    @Test
    fun `ToolLogsBar and ChangeLogsDialog support revision pooling, three-state ticks, left-out badges, and choice lifecycle`() {
        val car323 = Car(
            id = "s4",
            customerId = "u1",
            name = "2001 Audi S4",
            family = EcuPlatform.ME7,
            revisions = listOf(
                rev(310, "v2.8.0"), // 0 logs -> hidden
                rev(312, "v2.9.1"), // 2 logs, boost differs -> excluded
                rev(322, "v3.1.4"), // 4 logs, agrees
                rev(323, "v3.2.0", onTheCar = true), // 3 logs, 1 missing tans
            ),
            createdAt = "2026-11-01T00:00:00Z",
        )
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(
                car323.id, 323,
                listOf(
                    me7Log(car323.id, 323, "wot_3rd.csv", hasTans = true),
                    me7Log(car323.id, 323, "wot_4th.csv", hasTans = true),
                    me7Log(car323.id, 323, "highway.csv", hasTans = false),
                ),
            )
            putLogs(
                car323.id, 322,
                (1..4).map { me7Log(car323.id, 322, "r322_$it.csv", hasTans = true) },
            )
            putLogs(
                car323.id, 312,
                listOf(me7Log(car323.id, 312, "old_1.csv"), me7Log(car323.id, 312, "old_2.csv")),
            )
            snapshotProvider = { CarLogAnalysisSnapshot(ready = true, boostDiffersRevisions = setOf(312)) }
        }

        val koinApp = koinApplication {
            modules(fakeMxTModule(dispatchers = DefaultDispatcherProvider, logLibrary = lib))
        }
        try {
            var activeCar by mutableStateOf(car323)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        MxTTheme(darkTheme = true) {
                            val changes = lib.changes.value
                            val resolved = resolveToolLogs(activeCar, LogTool.LDRPID, lib)
                            Box(Modifier.fillMaxSize().padding(16.dp)) {
                                ToolLogsBar(resolved, facts = "1,488 WOT rows")
                            }
                            // Keep recomposition tied to changes
                            changes.toString()
                        }
                    }
                }
                waitForIdle()

                // Summary reads "7 logs · 2 revisions · 1,488 WOT rows" with two inline warnings.
                onNodeWithTag("tool-logs-label").assertTextContains("7 logs · 2 revisions · 1,488 WOT rows")
                onNodeWithTag("tool-logs-warning-0").assertTextContains("Rev. 312 left out")
                onNodeWithTag("tool-logs-warning-1").assertTextContains("1 without tans")

                // Clicking the summary label opens ChangeLogsDialog.
                onNodeWithTag("tool-logs-label").performClick()
                waitForIdle()

                // Empty Rev. 310 is hidden.
                assertTrue(onAllNodesWithTag("change-logs-rev-310").fetchSemanticsNodes().isEmpty())

                // "All revisions" shows Indeterminate and "7 of 9 logs".
                val allState = onNodeWithTag("change-logs-all-check").fetchSemanticsNode()
                    .config.getOrNull(SemanticsProperties.ToggleableState)
                assertEquals(ToggleableState.Indeterminate, allState)
                onNodeWithTag("change-logs-count").assertTextContains("7 of 9 logs")

                // Rev. 323 is On with "On the car"; Rev. 312 is Off with "Boost differs".
                onNodeWithTag("change-logs-rev-check-323").assertIsOn()
                onNode(hasAnyAncestor(hasTestTag("change-logs-rev-323")) and hasText("On the car")).assertExists()
                onNodeWithTag("change-logs-rev-check-312").assertIsOff()
                onNode(hasAnyAncestor(hasTestTag("change-logs-rev-312")) and hasText("Boost differs")).assertExists()

                // Expand Rev. 323 -> shows all 3 logs and flags highway.csv with "No tans".
                onNodeWithTag("change-logs-expand-323").performClick()
                waitForIdle()
                onNodeWithTag("change-logs-missing-R323/highway.csv").assertTextContains("No tans")

                // Untick highway.csv -> Rev. 323 becomes Indeterminate and count becomes "6 of 9 logs".
                onNodeWithTag("change-logs-check-R323/highway.csv").performClick()
                waitForIdle()
                val rev323State = onNodeWithTag("change-logs-rev-check-323").fetchSemanticsNode()
                    .config.getOrNull(SemanticsProperties.ToggleableState)
                assertEquals(ToggleableState.Indeterminate, rev323State)
                onNodeWithTag("change-logs-count").assertTextContains("6 of 9 logs")

                // Cancel discards the edit.
                onNodeWithTag("change-logs-cancel").performClick()
                waitForIdle()
                assertNull(lib.getChoice(car323.id, LogTool.LDRPID.key))

                // Reopen, untick highway.csv, and Apply -> persists ToolLogChoice for defaultRevision=323.
                onNodeWithTag("tool-logs-change").performClick()
                waitForIdle()
                onNodeWithTag("change-logs-expand-323").performClick()
                waitForIdle()
                onNodeWithTag("change-logs-check-R323/highway.csv").performClick()
                waitForIdle()
                onNodeWithTag("change-logs-apply").performClick()
                waitForIdle()

                val savedChoice = lib.getChoice(car323.id, LogTool.LDRPID.key)
                assertEquals(323, savedChoice?.defaultRevision)
                assertEquals(6, savedChoice?.ids?.size)
                assertFalse("R323/highway.csv" in savedChoice!!.ids)

                // Advancing onTheCar to Rev. 324 drops the stale Rev. 323 choice and pools agreeing revisions fresh.
                val car324 = car323.copy(
                    revisions = car323.revisions.map { it.copy(onTheCar = false) } + rev(324, "v3.2.1", onTheCar = true),
                )
                lib.putLogs(car324.id, 324, listOf(me7Log(car324.id, 324, "r324_pull.csv")))
                val afterAdvance = resolveToolLogs(car324, LogTool.LDRPID, lib)
                assertFalse(afterAdvance.customised, "stale choice from Rev. 323 must drop when defaultRevision advances to 324")
                assertEquals(8, afterAdvance.logs.size, "should pool Rev. 324 (1) + Rev. 323 (3) + Rev. 322 (4) while excluding Rev. 312")
                assertEquals("8 logs · 3 revisions", afterAdvance.label)
            }
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `ToolLogsBar and ChangeLogsDialog render cleanly at 1100x800 in both light and dark themes`() {
        val car = Car(
            id = "theme-car",
            customerId = "u1",
            name = "2001 Audi S4",
            family = EcuPlatform.ME7,
            revisions = listOf(rev(1, "v1.0"), rev(2, "v1.1", onTheCar = true)),
            createdAt = "2026-11-01T00:00:00Z",
        )
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 1, listOf(me7Log(car.id, 1, "very_long_highway_wot_log_file_name_for_wrapping_check.csv", hasTans = false)))
            putLogs(car.id, 2, listOf(me7Log(car.id, 2, "pull_on_car.csv", hasTans = true)))
            snapshotProvider = { CarLogAnalysisSnapshot(ready = true, boostDiffersRevisions = setOf(1)) }
        }
        val koinApp = koinApplication {
            modules(fakeMxTModule(dispatchers = DefaultDispatcherProvider, logLibrary = lib))
        }
        try {
            for (dark in listOf(true, false)) {
                runDesktopComposeUiTest(width = 1100, height = 800) {
                    setContent {
                        CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                            MxTTheme(darkTheme = dark) {
                                val resolved = resolveToolLogs(car, LogTool.LDRPID, lib)
                                Box(Modifier.fillMaxSize().padding(16.dp)) {
                                    ToolLogsBar(resolved, facts = "778 WOT rows")
                                }
                            }
                        }
                    }
                    waitForIdle()
                    val labelBounds = onNodeWithTag("tool-logs-label").fetchSemanticsNode().boundsInWindow
                    assertTrue(labelBounds.width > 0f && labelBounds.right <= 1100f, "dark=$dark label fits 1100px: $labelBounds")

                    onNodeWithTag("tool-logs-change").performClick()
                    waitForIdle()
                    val dialogBounds = onNodeWithTag("change-logs-dialog").fetchSemanticsNode().boundsInWindow
                    assertTrue(dialogBounds.width in 320f..600f && dialogBounds.right <= 1100f, "dark=$dark dialog fits 1100px: $dialogBounds")
                    val cancelBounds = onNodeWithTag("change-logs-cancel").fetchSemanticsNode().boundsInWindow
                    val applyBounds = onNodeWithTag("change-logs-apply").fetchSemanticsNode().boundsInWindow
                    assertTrue(cancelBounds.right <= applyBounds.left, "dark=$dark Cancel and Apply must not overlap")
                    onNodeWithTag("change-logs-cancel").performClick()
                }
            }
        } finally {
            koinApp.close()
        }
    }
}
