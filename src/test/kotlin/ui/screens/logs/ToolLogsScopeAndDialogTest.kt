package ui.screens.logs

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import data.logs.CarLogAnalysisSnapshot
import data.logs.CorrectionMapGroup
import data.logs.CarLogListing
import data.logs.ImportResult
import data.logs.halved5120
import data.logs.withoutColumn
import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.LogPressureScale
import data.logs.LogScope
import data.logs.StoredLog
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.MapAssignment
import data.project.ProjectStore
import data.project.Revision
import data.repository.AppProjectController
import data.repository.StoreCarLogLibraryRepository
import di.FakeAppProjectRepository
import di.FakeCarLogLibraryRepository
import di.LocalMxTKoin
import di.fakeMxTModule
import domain.port.CarLogLibraryRepository
import domain.port.CalibrationMapSlot
import domain.port.DefaultDispatcherProvider
import domain.port.DispatcherProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.dsl.koinApplication
import replay.FakeFileChooser
import support.TestCarFixture
import support.runDesktopComposeUiTest
import ui.components.LocalFileChooser
import ui.theme.MxTTheme
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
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
            add("TIME"); add("nmot"); add("wdkba"); add("ldtvm"); add("pvdks_w"); add("pus_w"); add("rl_w"); add("gangi")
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
    fun `every LogTool resolves the required LogScope across all four ECU families`() {
        for (family in EcuPlatform.entries) {
            assertEquals(LogScope.AGREEING_REVISIONS, LogTool.LDRPID.scope(family))
            assertEquals(LogScope.ON_THE_CAR, LogTool.PID_GAINS.scope(family))
            assertEquals(LogScope.ON_THE_CAR, LogTool.VE_MODEL.scope(family))
            assertEquals(LogScope.AGREEING_REVISIONS, LogTool.KFVPDKSD.scope(family))
            assertEquals(LogScope.AGREEING_REVISIONS, LogTool.INTAKE_TEMP.scope(family))
            assertEquals(LogScope.THIS_REVISION, LogTool.OPTIMIZER.scope(family))
            assertEquals(LogScope.SINCE_FUEL_CHANGE, LogTool.FUEL_TRIM.scope(family))
            assertEquals(LogScope.SINCE_FUEL_CHANGE, LogTool.DUAL_INJECTION.scope(family))
            assertEquals(LogScope.EVERY_REVISION, LogTool.OPEN_LOOP_AFR.scope(family))
            assertEquals(LogScope.ON_THE_CAR, LogTool.MAF.scope(family))
            assertEquals(LogScope.THIS_REVISION, LogTool.WDKUGDN.scope(family))
            assertEquals(LogScope.ON_THE_CAR, LogTool.FKKVS.scope(family))
            assertEquals(LogScope.ON_THE_CAR, LogTool.KFZW.scope(family))
            assertEquals(LogScope.THIS_REVISION, LogTool.SIMULATOR.scope(family))
        }
        assertEquals(LogScope.AGREEING_REVISIONS, LogTool.PLSOL.scope(EcuPlatform.ME7))
        assertEquals(LogScope.AGREEING_REVISIONS, LogTool.PLSOL.scope(EcuPlatform.MED9))
        assertEquals(LogScope.AGREEING_REVISIONS, LogTool.PLSOL.scope(EcuPlatform.MOTRONIC))
        assertEquals(LogScope.SINCE_FUEL_CHANGE, LogTool.PLSOL.scope(EcuPlatform.MED17))
    }

    @Test
    fun `correction pages follow the revision on the car and preserve a pick only while it stays there`() {
        val car = twoRevisionCar("corrections").copy(
            revisions = listOf(rev(1, "stock", onTheCar = true), rev(2, "next")),
            activeRevision = 2,
        )
        val first = me7Log(car.id, 1, "first.csv")
        val second = me7Log(car.id, 2, "second.csv")
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 1, listOf(first))
            putLogs(car.id, 2, listOf(second))
            snapshotProvider = { CarLogAnalysisSnapshot(ready = true) }
        }

        for (tool in listOf(LogTool.MAF, LogTool.VE_MODEL, LogTool.KFZW, LogTool.FKKVS)) {
            assertEquals(listOf(first), resolveToolLogs(car, tool, lib).logs, tool.label)
            // A pick is stored under each of the tool's names, as the dialog stores it
            (listOf(tool.key) + tool.mirrorKeys).forEach {
                lib.setChoice(car.id, it, CarLogLibraryRepository.ToolLogChoice(1, setOf(second.id)))
            }
            assertEquals(listOf(second), resolveToolLogs(car.copy(activeRevision = 1), tool, lib).logs, tool.label)
            val moved = car.copy(revisions = listOf(rev(1, "stock"), rev(2, "next", onTheCar = true)))
            val resolved = resolveToolLogs(moved, tool, lib)
            assertEquals(listOf(second), resolved.logs, tool.label)
            assertFalse(resolved.customised, tool.label)
        }
    }

    @Test
    fun `Fuel Trim leaves out logs that ran other fueling than the open revision, whatever is on the car`() {
        // Rev. 0 is on the car. Rev. 1 has its fueling; Rev. 2 holds the correction made from Rev. 0's log.
        val car = twoRevisionCar("corrected").copy(
            family = EcuPlatform.MED17,
            revisions = listOf(rev(0, "stock", onTheCar = true), rev(1, "same fuel"), rev(2, "corrected")),
        )
        val log = ds1Log(car.id, 0, "trims.csv")
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 0, listOf(log))
            snapshotProvider = {
                CarLogAnalysisSnapshot(
                    ready = true,
                    fuelAgreeingRevisions = setOf(0, 1),
                    correctionFingerprints = mapOf(CorrectionMapGroup.FUELING to mapOf(0 to "stock", 1 to "stock", 2 to "corrected")),
                )
            }
        }

        assertEquals(listOf(log), resolveToolLogs(car.copy(activeRevision = 1), LogTool.FUEL_TRIM, lib).logs)

        val corrected = resolveToolLogs(car.copy(activeRevision = 2), LogTool.FUEL_TRIM, lib)
        assertEquals(emptyList(), corrected.logs)
        assertEquals(listOf(0), corrected.excludedRevisions.map { it.number })

        // A pick by hand stays.
        lib.setChoice(car.id, LogTool.FUEL_TRIM.key, CarLogLibraryRepository.ToolLogChoice(2, setOf(log.id)))
        assertEquals(listOf(log), resolveToolLogs(car.copy(activeRevision = 2), LogTool.FUEL_TRIM, lib).logs)
    }

    @Test
    fun `a pick made by hand is left behind only where the page's correction maps differ`() {
        for ((tool, group, reason) in listOf(
            Triple(LogTool.KFZW, CorrectionMapGroup.IGNITION, ExclusionReason.IGNITION_DIFFERS),
            Triple(LogTool.VE_MODEL, CorrectionMapGroup.VE, ExclusionReason.VE_DIFFERS),
        )) {
            // Rev. 0 is on the car. Rev. 1 has its maps; Rev. 2 has others.
            val car = twoRevisionCar("pick-${tool.key}").copy(
                revisions = listOf(rev(0, "stock", onTheCar = true), rev(1, "same maps"), rev(2, "corrected")),
            )
            val used = me7Log(car.id, 0, "used.csv")
            val dropped = me7Log(car.id, 0, "dropped.csv")
            var compared = true
            val lib = FakeCarLogLibraryRepository().apply {
                putLogs(car.id, 0, listOf(used, dropped))
                snapshotProvider = {
                    CarLogAnalysisSnapshot(
                        ready = compared,
                        correctionFingerprints = mapOf(group to mapOf(0 to "stock", 1 to "stock", 2 to "corrected")),
                    )
                }
            }
            fun on(revision: Int) = resolveToolLogs(car.copy(activeRevision = revision), tool, lib)
            lib.setChoice(car.id, tool.key, CarLogLibraryRepository.ToolLogChoice(0, setOf(used.id), openRevision = 0))

            assertEquals(listOf(used), on(1).logs, "$tool: equal maps keep the pick")
            val corrected = on(2)
            assertEquals(emptyList(), corrected.logs, "$tool")
            assertEquals(listOf(ExcludedRevision(0, reason)), corrected.excludedRevisions, "$tool")
            assertEquals(listOf(used), on(0).logs, "$tool: the pick is still there where it was made")

            compared = false
            assertEquals(emptyList(), on(1).logs, "$tool: not before the maps are compared")
            assertEquals(listOf(used), on(0).logs, "$tool: nothing to compare where it was made")
            compared = true

            // Picked again with Rev. 2 open, the logs of Rev. 0 stay: that is the tuner's decision.
            lib.setChoice(car.id, tool.key, CarLogLibraryRepository.ToolLogChoice(0, setOf(used.id), openRevision = 2))
            assertEquals(listOf(used), on(2).logs, "$tool")
        }
    }

    @Test
    fun `Import logs files into a newer finished revision while it waits for its first log`() {
        val car = twoRevisionCar("waiting").copy(revisions = listOf(rev(1, "stock", onTheCar = true), rev(2, "next")))
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 1, listOf(me7Log(car.id, 1, "first.csv")))
            snapshotProvider = { CarLogAnalysisSnapshot(ready = true) }
        }
        val koinApp = koinApplication { modules(fakeMxTModule(DefaultDispatcherProvider, logLibrary = lib)) }
        try {
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        MxTTheme { ToolLogsBar(resolveToolLogs(car, LogTool.MAF, lib)) }
                    }
                }
                // The page still reads the logs of what is on the car; only new ones go to Rev. 2.
                onNodeWithTag("tool-logs-label").assertTextContains("Rev. 1", substring = true)
                onNodeWithTag("tool-logs-import").assertTextEquals("Import logs into Rev. 2…")
            }
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `on-car pages fall back to the newest usable logs until a revision is marked`() {
        for (tool in listOf(LogTool.MAF, LogTool.VE_MODEL, LogTool.KFZW, LogTool.PID_GAINS)) {
            assertFallsBackUntilMarked(tool)
        }
    }

    private fun assertFallsBackUntilMarked(tool: LogTool) {
        val poolsWithoutMark = tool == LogTool.VE_MODEL || tool == LogTool.PID_GAINS
        val defaultLabel = if (poolsWithoutMark) "1 log from Rev. 0" else "No logs selected"
        val unmarked = twoRevisionCar("unmarked").copy(
            partNumber = "8D0907551M",
            activeRevision = 1,
            revisions = listOf(rev(0, "Stock"), rev(1, "Next")),
        )
        val stock = me7Log(unmarked.id, 0, "stock.csv")
        val next = me7Log(unmarked.id, 1, "next.csv")
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(unmarked.id, 0, listOf(stock))
            snapshotProvider = { CarLogAnalysisSnapshot(ready = true) }
        }
        val car = mutableStateOf(unmarked)
        val koinApp = koinApplication { modules(fakeMxTModule(DefaultDispatcherProvider, logLibrary = lib)) }
        try {
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        MxTTheme(darkTheme = false) {
                            val changes by lib.changes.collectAsState()
                            val resolved = remember(changes, car.value) { resolveToolLogs(car.value, tool, lib) }
                            ToolLogsBar(resolved)
                        }
                    }
                }
                onNodeWithTag("tool-logs-label").assertTextEquals(defaultLabel)
                onNodeWithTag("tool-logs-import").assertTextEquals("Import logs into Rev. 1…")
                assertEquals(1, resolveToolLogs(unmarked, tool, lib).referenceRevision)

                runOnIdle {
                    val otherEcu = next.copy(facts = next.facts.copy(partNumber = "1K0907115S"))
                    lib.putLogs(unmarked.id, 1, listOf(otherEcu, ds1Log(unmarked.id, 1, "ds1.csv")))
                }
                if (poolsWithoutMark) {
                    onNodeWithTag("tool-logs-label").assertTextEquals(defaultLabel)
                } else {
                    onNodeWithTag("tool-logs-label").assertTextContains("No logs in Rev. 1", substring = true)
                    onNodeWithTag("tool-logs-label").assertTextContains("Not read: ds1.csv", substring = true)
                    assertTrue(resolveToolLogs(car.value, tool, lib).logs.isEmpty())
                }

                runOnIdle { lib.putLogs(unmarked.id, 1, listOf(next)) }
                onNodeWithTag("tool-logs-label").assertTextEquals("1 log from Rev. 1")

                runOnIdle {
                    lib.putLogs(unmarked.id, 1, emptyList())
                    car.value = unmarked.copy(revisions = listOf(rev(0, "Stock"), rev(1, "Next", onTheCar = true)))
                }
                onNodeWithTag("tool-logs-label").assertTextEquals("No logs selected")
                onNodeWithTag("tool-logs-import").assertTextEquals("Import logs into Rev. 1…")
            }
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `on-car pooling fallback waits for boost agreement`() {
        for (tool in listOf(LogTool.VE_MODEL, LogTool.PID_GAINS)) {
            val car = twoRevisionCar("fallback-boost").copy(
                revisions = listOf(rev(0, "Stock"), rev(1, "Next")), activeRevision = 1,
            )
            val original = me7Log(car.id, 0, "pull.csv")
            val lib = FakeCarLogLibraryRepository().apply { putLogs(car.id, 0, listOf(original)) }

            assertTrue(resolveToolLogs(car, tool, lib).logs.isEmpty(), tool.label)
            lib.snapshotProvider = { CarLogAnalysisSnapshot(ready = true, boostDiffersRevisions = setOf(0)) }
            assertTrue(resolveToolLogs(car, tool, lib).logs.isEmpty(), tool.label)
            lib.snapshotProvider = { CarLogAnalysisSnapshot(ready = true) }
            assertEquals(listOf(original), resolveToolLogs(car, tool, lib).logs, tool.label)
        }
    }

    @Test
    fun `a pick made while the revisions are still compared is kept when the comparison ends`() {
        val car = twoRevisionCar("pick-while-comparing").copy(
            revisions = listOf(rev(0, "Stock"), rev(1, "Next")), activeRevision = 1,
        )
        val first = me7Log(car.id, 0, "first.csv")
        val second = me7Log(car.id, 0, "second.csv")
        for (tool in listOf(LogTool.MAF, LogTool.VE_MODEL, LogTool.KFZW, LogTool.PID_GAINS)) {
            for (picked in listOf(emptyList(), listOf(second))) {
                val lib = FakeCarLogLibraryRepository().apply { putLogs(car.id, 0, listOf(first, second)) }
                fun resolved() = resolveToolLogs(car, tool, lib)
                fun assertPicked(whenResolved: String) {
                    assertEquals(picked, resolved().logs, "${tool.name} $whenResolved")
                    assertTrue(resolved().customised, "${tool.name} $whenResolved")
                }

                lib.setChoice(
                    car.id, tool.choiceKey,
                    CarLogLibraryRepository.ToolLogChoice(resolved().choiceRevision, picked.map { it.id }.toSet()),
                )
                assertPicked("while comparing")
                lib.snapshotProvider = { CarLogAnalysisSnapshot(ready = true) }
                assertPicked("once compared")
                lib.snapshotProvider = { CarLogAnalysisSnapshot.EMPTY }
                assertPicked("while comparing again")
            }
        }
    }

    @Test
    fun `PID Gains selection changes only with the selected logs and their bytes`() {
        val car = twoRevisionCar("pid-selection")
        val first = me7Log(car.id, 1, "earlier.csv")
        val second = me7Log(car.id, 2, "on-car.csv")
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 1, listOf(first))
            putLogs(car.id, 2, listOf(second))
        }
        fun selection() = resolveToolLogs(car, LogTool.PID_GAINS, lib).selection
        val before = selection()
        assertEquals("${second.id}:${second.sha256}", before)

        lib.setChoice(car.id, LogTool.FKKVS.key, CarLogLibraryRepository.ToolLogChoice(2, setOf(first.id)))
        lib.bumpReload(car.id, LogTool.FKKVS.key)
        lib.putLogs(car.id, 1, listOf(first.copy(sha256 = "edited-earlier")))
        assertEquals(before, selection())

        lib.putLogs(car.id, 2, listOf(second.copy(sha256 = "edited-selected")))
        assertEquals("${second.id}:edited-selected", selection())
    }

    @Test
    fun `PID Gains shares Boost Control's pick but reads only on-car logs on reset`() {
        val car = twoRevisionCar("shared-pid-pick").let { it.copy(revisions = it.revisions + rev(3, "next"), activeRevision = 3) }
        val onCar = me7Log(car.id, 2, "on-car.csv")
        val opened = me7Log(car.id, 3, "open.csv")
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 2, listOf(onCar))
            putLogs(car.id, 3, listOf(opened))
            snapshotProvider = { CarLogAnalysisSnapshot(ready = true) }
        }
        fun pid() = resolveToolLogs(car, LogTool.PID_GAINS, lib)
        fun boost() = resolveToolLogs(car, LogTool.LDRPID, lib)

        assertEquals(listOf(onCar), pid().logs)
        assertEquals(listOf(onCar, opened), boost().logs)
        lib.setChoice(car.id, LogTool.LDRPID.key, CarLogLibraryRepository.ToolLogChoice(3, setOf(opened.id)))
        assertEquals(listOf(opened), pid().logs)
        assertEquals(listOf(opened), boost().logs)
        assertTrue(pid().customised)

        val signature = pid().signature
        lib.bumpReload(car.id, LogTool.LDRPID.key)
        assertFalse(signature == pid().signature)
        assertEquals(listOf(opened), pid().logs)

        lib.resetChoice(car.id, LogTool.LDRPID.key)
        assertEquals(listOf(onCar), pid().logs)
        assertEquals(listOf(onCar, opened), boost().logs)
    }

    @Test
    fun `date limits a pool and a deliberate pick can still include the older log`() {
        val initial = twoRevisionCar("pool-dates")
        val car = initial.copy(logRange = data.logs.LogDateRange(from = "2026-11-02", to = "2026-11-02"))
        val old = me7Log(car.id, 2, "old.csv").let { it.copy(facts = it.facts.copy(startedAt = "2026-11-01T11:00:00")) }
        val current = me7Log(car.id, 2, "current.csv")
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 2, listOf(old, current))
            snapshotProvider = { CarLogAnalysisSnapshot(ready = true) }
        }
        val pooled = resolveToolLogs(car, LogTool.LDRPID, lib)
        assertEquals(listOf(current), pooled.logs)
        assertEquals(1, pooled.outsideRangeCount)
        assertEquals(setOf(old.id), pooled.outsideRange)
        assertEquals(listOf(old, current), resolveToolLogs(car, LogTool.MAF, lib).logs)

        lib.setChoice(car.id, LogTool.LDRPID.key, CarLogLibraryRepository.ToolLogChoice(2, setOf(old.id, current.id)))
        assertEquals(listOf(old, current), resolveToolLogs(car, LogTool.LDRPID, lib).logs)
    }

    @Test
    fun `the range fields take keyboard focus and moving From past To moves both ends`() {
        val car = twoRevisionCar("range-dialog")
        val projects = FakeAppProjectRepository(car)
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 2, listOf(me7Log(car.id, 2, "Nov2.csv")))
            snapshotProvider = { CarLogAnalysisSnapshot(ready = true) }
        }
        val koin = koinApplication {
            modules(fakeMxTModule(DefaultDispatcherProvider, projects = projects, logLibrary = lib))
        }
        try {
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    CompositionLocalProvider(LocalMxTKoin provides koin.koin) {
                        MxTTheme(darkTheme = false) {
                            val open by projects.openCar.collectAsState()
                            val current = checkNotNull(open)
                            ToolLogsBar(resolveToolLogs(current, LogTool.LDRPID, lib))
                        }
                    }
                }
                onNodeWithTag("tool-logs-change").performClick()
                val from = onNodeWithTag("change-logs-date-from")
                val to = onNodeWithTag("change-logs-date-to")
                from.performClick()
                from.assertIsFocused()
                from.performKeyInput { pressKey(Key.Tab) }
                to.assertIsFocused()
                to.performKeyInput { pressKey(Key.Tab) }
                onNodeWithTag("change-logs-all-check").assertIsFocused()
                from.performTextReplacement("2026-11-03")
                to.assertTextContains("2026-11-03")
                onNodeWithTag("change-logs-count").assertTextEquals("0 of 1 log")
                onNodeWithTag("change-logs-apply").performClick()
                assertEquals(data.logs.LogDateRange("2026-11-03", "2026-11-03"), projects.openCar.value?.logRange)
                assertEquals(emptyList(), resolveToolLogs(checkNotNull(projects.openCar.value), LogTool.INTAKE_TEMP, lib).logs)
            }
        } finally {
            koin.close()
        }
    }

    @Test
    fun `a single-log tool reads the default revision's only log, else the pool's only log, else asks`() {
        val car = twoRevisionCar("pfi").copy(family = EcuPlatform.MED17)
        fun resolve(vararg logsPerRevision: Pair<Int, List<String>>): ToolLogs {
            val lib = FakeCarLogLibraryRepository().apply {
                for ((rev, names) in logsPerRevision) putLogs(car.id, rev, names.map { ds1Log(car.id, rev, it) })
                snapshotProvider = { CarLogAnalysisSnapshot(ready = true, fuelAgreeingRevisions = setOf(1, 2)) }
            }
            return resolveToolLogs(car, LogTool.DUAL_INJECTION, lib)
        }

        val own = resolve(1 to listOf("a.csv", "b.csv"), 2 to listOf("own.csv"))
        assertEquals(listOf("R2/own.csv"), own.logs.map { it.id })
        assertEquals("1 log from Rev. 2", own.label)

        val older = resolve(1 to listOf("a.csv"), 2 to emptyList())
        assertEquals(listOf("R1/a.csv"), older.logs.map { it.id })

        val twoOwn = resolve(1 to listOf("a.csv"), 2 to listOf("b.csv", "c.csv"))
        assertEquals(emptyList(), twoOwn.logs)
        assertEquals("Pick one of Rev. 2's 2 logs", twoOwn.label)

        val twoOlder = resolve(1 to listOf("a.csv", "b.csv"), 2 to emptyList())
        assertEquals(emptyList(), twoOlder.logs)
        assertEquals("Pick one of 2 logs", twoOlder.label)
    }

    @Test
    fun `PFI Share never takes a log of a revision outside the fuel pool, not even the open one's only log`() {
        // Rev. 2 is open, Rev. 1 is on the car, and the fueling maps changed between them.
        val car = twoRevisionCar("pfi-boundary").copy(
            family = EcuPlatform.MED17,
            revisions = listOf(rev(1, "v1.0", onTheCar = true), rev(2, "v1.1")),
            activeRevision = 2,
        )
        fun resolve(vararg logsPerRevision: Pair<Int, List<String>>): ToolLogs {
            val lib = FakeCarLogLibraryRepository().apply {
                for ((rev, names) in logsPerRevision) putLogs(car.id, rev, names.map { ds1Log(car.id, rev, it) })
                snapshotProvider = { CarLogAnalysisSnapshot(ready = true, fuelAgreeingRevisions = setOf(1)) }
            }
            return resolveToolLogs(car, LogTool.DUAL_INJECTION, lib)
        }

        val pooled = resolve(1 to listOf("a.csv"), 2 to listOf("own.csv"))
        assertEquals(listOf("R1/a.csv"), pooled.logs.map { it.id })
        assertEquals("1 log from Rev. 1", pooled.label)

        val onlyExcluded = resolve(1 to emptyList(), 2 to listOf("own.csv"))
        assertEquals(emptyList(), onlyExcluded.logs)
        assertEquals("No logs selected", onlyExcluded.label)

        val twoEligible = resolve(1 to listOf("a.csv", "b.csv"), 2 to listOf("own.csv"))
        assertEquals(emptyList(), twoEligible.logs)
        assertEquals("Pick one of 2 logs", twoEligible.label)

        val twoExcluded = resolve(1 to listOf("a.csv"), 2 to listOf("b.csv", "c.csv"))
        assertEquals(listOf("R1/a.csv"), twoExcluded.logs.map { it.id })
    }

    @Test
    fun `an empty line says whether the car has no log at all or only none selected`() {
        val car = twoRevisionCar("empty")
        val lib = FakeCarLogLibraryRepository()
        assertEquals("No logs yet", resolveToolLogs(car, LogTool.MAF, lib).label)

        lib.putLogs(car.id, 1, listOf(me7Log(car.id, 1, "r1.csv")))
        assertEquals("No logs selected", resolveToolLogs(car, LogTool.MAF, lib).label)
    }

    @Test
    fun `while the other revisions are read the default's logs show and a separate line says so`() {
        val car = twoRevisionCar("pending")
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 1, listOf(me7Log(car.id, 1, "r1.csv")))
            putLogs(car.id, 2, listOf(me7Log(car.id, 2, "r2.csv")))
            snapshotProvider = { CarLogAnalysisSnapshot(ready = false) }
        }
        withDialog(lib, car) {
            onNodeWithTag("tool-logs-label").assertTextEquals("1 log from Rev. 2")
            onNodeWithTag("tool-logs-pending").assertTextEquals("Reading 2 revisions…")

            lib.snapshotProvider = { CarLogAnalysisSnapshot(ready = true) }
            lib.putLogs(car.id, 1, listOf(me7Log(car.id, 1, "r1.csv")))
            waitForIdle()

            onNodeWithTag("tool-logs-label").assertTextEquals("2 logs · 2 revisions")
            onNodeWithTag("tool-logs-pending").assertDoesNotExist()
        }
    }

    @Test
    fun `the reference revision is the one on the car and always shares its own fueling maps`() {
        val car = twoRevisionCar("reference")
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 2, listOf(me7Log(car.id, 2, "r2.csv")))
            snapshotProvider = { CarLogAnalysisSnapshot(ready = false) }
        }

        val unread = resolveToolLogs(car, LogTool.FUEL_TRIM, lib)

        assertEquals(2, unread.referenceRevision)
        assertEquals(setOf(2), unread.sameFuelRevisions)
    }

    @Test
    fun `a choice can be given up in the dialog`() {
        val car = twoRevisionCar("reset")
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 1, listOf(me7Log(car.id, 1, "r1.csv")))
            putLogs(car.id, 2, listOf(me7Log(car.id, 2, "r2.csv")))
            snapshotProvider = { CarLogAnalysisSnapshot(ready = true) }
            setChoice(car.id, LogTool.LDRPID.key, CarLogLibraryRepository.ToolLogChoice(2, setOf("R2/r2.csv")))
        }
        withDialog(lib, car) {
            onNodeWithTag("tool-logs-change").performClick()
            waitForIdle()
            onNodeWithTag("change-logs-reset").performClick()
            waitForIdle()

            assertNull(lib.getChoice(car.id, LogTool.LDRPID.key))
        }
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

    private fun twoRevisionCar(id: String) = Car(
        id = id,
        customerId = "u1",
        name = "S4",
        family = EcuPlatform.ME7,
        revisions = listOf(rev(1, "v1.0"), rev(2, "v1.1", onTheCar = true)),
        createdAt = "2026-11-01T00:00:00Z",
    )

    @Test
    fun `fuel trim pools the revisions with its fueling maps and names the one left out`() {
        val two = twoRevisionCar("trim")
        val car = two.copy(family = EcuPlatform.MED17, revisions = two.revisions + rev(3, "v1.2"))
        val lib = FakeCarLogLibraryRepository().apply {
            for (rev in 1..3) putLogs(car.id, rev, listOf(ds1Log(car.id, rev, "r$rev.csv")))
            snapshotProvider = { CarLogAnalysisSnapshot(ready = true, fuelAgreeingRevisions = setOf(1, 2)) }
        }

        val resolved = resolveToolLogs(car, LogTool.FUEL_TRIM, lib)

        assertEquals(listOf("R1/r1.csv", "R2/r2.csv"), resolved.logs.map { it.id })
        assertEquals("Rev. 3 left out", resolved.leftOutBadges.first())
        assertEquals(listOf(ExcludedRevision(3, ExclusionReason.FUEL_DIFFERS)), resolved.excludedRevisions)
        assertEquals(setOf(1, 2), resolved.sameFuelRevisions)
        assertEquals(2, resolved.referenceRevision)
    }

    @Test
    fun `a different fueling revision is still named when its first drive is adapting`() {
        val car = twoRevisionCar("trim-overlap").let {
            it.copy(family = EcuPlatform.MED17, revisions = it.revisions + rev(3, "Different fueling"))
        }
        val adapting = ds1Log(car.id, 3, "first-drive.csv")
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 2, listOf(ds1Log(car.id, 2, "current.csv")))
            putLogs(car.id, 3, listOf(adapting))
            snapshotProvider = {
                CarLogAnalysisSnapshot(ready = true, fuelAgreeingRevisions = setOf(2), stillAdapting = setOf(adapting.id))
            }
        }

        assertEquals(listOf("Rev. 3 left out", "1 still adapting"), resolveToolLogs(car, LogTool.FUEL_TRIM, lib).leftOutBadges)
    }

    @Test
    fun `log badges count warnings in the current scope and for explicit picks`() {
        val car = twoRevisionCar("scoped-warnings").copy(
            activeRevision = 2,
            logRange = data.logs.LogDateRange(from = "2026-11-02"),
        )
        fun older(name: String) = me7Log(car.id, 1, name).let {
            it.copy(facts = it.facts.copy(startedAt = "2026-11-01T11:00:00"))
        }
        val wrong = older("wrong.csv")
        val adapting = older("adapting.csv")
        val current = me7Log(car.id, 2, "current.csv")
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 1, listOf(wrong, adapting))
            putLogs(car.id, 2, listOf(current))
            snapshotProvider = {
                CarLogAnalysisSnapshot(
                    ready = true,
                    pressureScales = mapOf(wrong.id to LogPressureScale.DOUBLE),
                    stillAdapting = setOf(adapting.id),
                )
            }
        }

        for (tool in listOf(LogTool.SIMULATOR, LogTool.PID_GAINS, LogTool.LDRPID)) {
            val logs = resolveToolLogs(car, tool, lib)
            assertEquals(listOf(current), logs.logs, tool.label)
            assertEquals(emptyList(), logs.leftOutBadges, tool.label)
            assertTrue(wrong.id in logs.otherPlatform, "The picker still flags the older log")
        }

        val widened = resolveToolLogs(car.copy(logRange = null), LogTool.LDRPID, lib)
        assertEquals(listOf("1 on the wrong .ecu", "1 still adapting"), widened.leftOutBadges)

        lib.setChoice(car.id, LogTool.LDRPID.key, CarLogLibraryRepository.ToolLogChoice(2, setOf(current.id, wrong.id)))
        for (tool in listOf(LogTool.PID_GAINS, LogTool.LDRPID)) {
            val logs = resolveToolLogs(car, tool, lib)
            assertEquals(listOf(wrong, current), logs.logs, tool.label)
            assertEquals(listOf("1 on the wrong .ecu"), logs.leftOutBadges, tool.label)
        }
    }

    @Test
    fun `applying all revisions from Boost Control after a custom pick keeps the shared selection for PID gains`() {
        val car = twoRevisionCar("shared-apply").copy(
            revisions = listOf(rev(1, "On car", onTheCar = true), rev(2, "Open")),
            activeRevision = 2,
        )
        val first = me7Log(car.id, 1, "r1.csv")
        val second = me7Log(car.id, 2, "r2.csv")
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 1, listOf(first))
            putLogs(car.id, 2, listOf(second))
            snapshotProvider = { CarLogAnalysisSnapshot(ready = true) }
            setChoice(car.id, LogTool.LDRPID.key, CarLogLibraryRepository.ToolLogChoice(2, setOf(second.id)))
        }
        withDialog(lib, car) {
            onNodeWithTag("tool-logs-change").performClick()
            waitForIdle()
            onNodeWithTag("change-logs-count").assertTextEquals("1 of 2 logs")
            onNodeWithTag("change-logs-all-check").performClick()
            waitForIdle()
            onNodeWithTag("change-logs-count").assertTextEquals("2 of 2 logs")
            onNodeWithTag("change-logs-apply").performClick()
            waitForIdle()

            assertEquals(listOf(first, second), resolveToolLogs(car, LogTool.LDRPID, lib).logs)
            assertEquals(listOf(first, second), resolveToolLogs(car, LogTool.PID_GAINS, lib).logs)
        }
    }

    @Test
    fun `a single-log tool and a car still being analysed claim nothing was left out`() {
        val car = twoRevisionCar("quiet")
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 1, listOf(me7Log(car.id, 1, "r1.csv")))
            putLogs(car.id, 2, listOf(me7Log(car.id, 2, "r2.csv")))
            snapshotProvider = { CarLogAnalysisSnapshot(ready = false) }
        }
        assertEquals(emptyList(), resolveToolLogs(car, LogTool.LDRPID, lib).leftOutBadges)

        lib.snapshotProvider = { CarLogAnalysisSnapshot(ready = true, fuelAgreeingRevisions = setOf(1, 2)) }
        assertEquals(emptyList(), resolveToolLogs(car, LogTool.DUAL_INJECTION, lib).leftOutBadges)
    }

    @Test
    fun `logs filed before the car had a BIN are not pooled into a revision's logs`() {
        val car = twoRevisionCar("unassigned")
        val lib = object : CarLogLibraryRepository by FakeCarLogLibraryRepository() {
            override fun listCar(car: Car): Map<Int, List<StoredLog>> = mapOf(
                -1 to listOf(me7Log(car.id, -1, "before_bin.csv")),
                1 to listOf(me7Log(car.id, 1, "r1.csv")),
                2 to listOf(me7Log(car.id, 2, "r2.csv")),
            )

            override fun listCarCached(car: Car) = CarLogListing(listCar(car))

            override fun analysisSnapshot(car: Car) = CarLogAnalysisSnapshot(ready = true)
        }

        val resolved = resolveToolLogs(car, LogTool.LDRPID, lib)

        assertEquals(listOf("R1/r1.csv", "R2/r2.csv"), resolved.logs.map { it.id })
    }

    private fun withDialog(lib: FakeCarLogLibraryRepository, car: Car, block: ComposeUiTest.() -> Unit) {
        val koinApp = koinApplication { modules(fakeMxTModule(dispatchers = DefaultDispatcherProvider, logLibrary = lib)) }
        try {
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        MxTTheme(darkTheme = true) {
                            val changes by lib.changes.collectAsState()
                            val resolved = remember(changes) { resolveToolLogs(car, LogTool.LDRPID, lib) }
                            ToolLogsBar(resolved)
                        }
                    }
                }
                waitForIdle()
                block()
            }
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `Apply without a change keeps the tool pooling on its own`() {
        val car = twoRevisionCar("apply")
        var ready = false
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 1, listOf(me7Log(car.id, 1, "r1.csv")))
            putLogs(car.id, 2, listOf(me7Log(car.id, 2, "r2.csv")))
            snapshotProvider = { CarLogAnalysisSnapshot(ready = ready) }
        }
        withDialog(lib, car) {
            onNodeWithTag("tool-logs-change").performClick()
            waitForIdle()
            onNodeWithTag("change-logs-count").assertTextEquals("1 of 2 logs")
            // The analysis finishes while the dialog is open: ticks nobody touched follow it.
            ready = true
            lib.putLogs(car.id, 2, listOf(me7Log(car.id, 2, "r2.csv")))
            waitForIdle()
            onNodeWithTag("change-logs-count").assertTextEquals("2 of 2 logs")
            onNodeWithTag("change-logs-rev-check-1").assertIsOn()
            onNodeWithTag("change-logs-apply").performClick()
            waitForIdle()

            assertNull(lib.getChoice(car.id, LogTool.LDRPID.key))
            assertEquals(
                listOf("R1/r1.csv", "R2/r2.csv"),
                resolveToolLogs(car, LogTool.LDRPID, lib).logs.map { it.id },
            )
        }
    }

    @Test
    fun `a tick the user changed while revisions were read is kept when the rest arrive`() {
        val car = twoRevisionCar("edit-pending")
        var ready = false
        val r2 = listOf(me7Log(car.id, 2, "a.csv"), me7Log(car.id, 2, "b.csv"))
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 1, listOf(me7Log(car.id, 1, "r1.csv")))
            putLogs(car.id, 2, r2)
            snapshotProvider = { CarLogAnalysisSnapshot(ready = ready) }
        }
        withDialog(lib, car) {
            onNodeWithTag("tool-logs-change").performClick()
            waitForIdle()
            onNodeWithTag("change-logs-expand-2").performClick()
            waitForIdle()
            onNodeWithTag("change-logs-check-R2/b.csv").performClick()
            waitForIdle()
            onNodeWithTag("change-logs-count").assertTextEquals("1 of 3 logs")

            ready = true
            lib.putLogs(car.id, 2, r2)
            waitForIdle()
            onNodeWithTag("change-logs-count").assertTextEquals("2 of 3 logs")
            onNodeWithTag("change-logs-rev-check-1").assertIsOn()
            onNodeWithTag("change-logs-check-R2/b.csv").assertIsOff()
            onNodeWithTag("change-logs-apply").performClick()
            waitForIdle()

            assertEquals(setOf("R1/r1.csv", "R2/a.csv"), lib.getChoice(car.id, LogTool.LDRPID.key)?.ids)
        }
    }

    /** Runs nothing until [runAll]: what a screen shows before then, it showed without the background work. */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val queue = ConcurrentLinkedQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.add(block)
        }

        fun runAll() {
            while (true) (queue.poll() ?: return).run()
        }
    }

    @Test
    fun `changed correction maps leave on-car logs unchecked`(@TempDir dir: File) {
        for (tool in listOf(LogTool.MAF)) {
            assertCorrectionMapExclusion(tool, "MLHFM", "Fueling differs", File(dir, tool.name).apply { mkdirs() })
        }
    }

    @Test
    fun `changed ignition maps leave on-car Knock logs unchecked`(@TempDir dir: File) {
        assertCorrectionMapExclusion(LogTool.KFZW, "KFZW", "Ignition differs", dir)
    }

    @Test
    fun `changed VE maps leave on-car VE Model logs unchecked`(@TempDir dir: File) {
        assertCorrectionMapExclusion(LogTool.VE_MODEL, "KFURL", "VE differs", dir)
    }

    private fun assertCorrectionMapExclusion(tool: LogTool, mapName: String, reason: String, dir: File) {
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        TestCarFixture(File(dir, "project")).use { fixture ->
            val original = fixture.openCar(bin = bin, xdf = xdf).car
            val named = fixture.tables.first { it.first.tableName == mapName }
            val definition = if (tool == LogTool.VE_MODEL) {
                checkNotNull(domain.model.optimizer.KfurlSolver.selectKfurl(
                    fixture.tables, fixture.calibration.findMap(CalibrationMapSlot.KFURL),
                ).table).first
            } else domain.model.calibration.MapSlotResolver.liveVariant(named, fixture.tables).first
            val calibration = MutableStateFlow(fixture.calibration.state.value)
            val revisedBin = File(dir, "revised.bin").apply {
                writeBytes(bin.readBytes().also { bytes ->
                    val address = definition.zAxis.address
                    bytes[address] = (bytes[address] + 1).toByte()
                })
            }
            fixture.store.setOnTheCar(original.id, 0)
            fixture.store.importRevision(original.id, bin, "Same maps", null, onTheCar = false, parent = 0)
            fixture.store.setActiveRevision(original.id, 1)
            val sameMaps = fixture.store.cars.value.single { it.id == original.id }
            fixture.store.importRevision(original.id, revisedBin, "Changed correction map", null, onTheCar = false, parent = 1)
            fixture.store.setActiveRevision(original.id, 2)
            val changed = fixture.store.cars.value.single { it.id == original.id }
            val immediate = object : DispatcherProvider {
                override val main: CoroutineDispatcher = Dispatchers.Unconfined
                override val io: CoroutineDispatcher = Dispatchers.Unconfined
                override val default: CoroutineDispatcher = Dispatchers.Unconfined
            }
            StoreCarLogLibraryRepository(fixture.controller, immediate, calibrationState = { calibration }).use { lib ->
                val source = File("example/me7/logs/me7/log_typical_20200825_141742.csv")
                val log = assertIs<ImportResult.Imported>(lib.import(sameMaps, 0, listOf(source)).single()).log
                resolveToolLogs(sameMaps, tool, lib)
                assertEquals(listOf(log.id), resolveToolLogs(sameMaps, tool, lib).logs.map { it.id })
                val koinApp = koinApplication { modules(fakeMxTModule(immediate, logLibrary = lib)) }
                try {
                    runDesktopComposeUiTest(width = 1100, height = 800) {
                        setContent {
                            CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                                MxTTheme(darkTheme = false) {
                                    val changes by lib.changes.collectAsState()
                                    ToolLogsBar(remember(changes) { resolveToolLogs(changed, tool, lib) })
                                }
                            }
                        }
                        onNodeWithTag("tool-logs-label").assertTextEquals("No logs selected")
                        onNodeWithTag("tool-logs-warning-0").assertTextContains("Rev. 0 · $reason")
                        onNodeWithTag("tool-logs-change").performClick()
                        onNodeWithTag("change-logs-check-${log.id}").assertIsOff().performClick()
                        onNodeWithTag("change-logs-apply").performClick()
                        onNodeWithTag("tool-logs-label").assertTextEquals("1 log from Rev. 0")
                    }
                } finally {
                    koinApp.close()
                }
            }
        }
    }

    @Test
    fun `imports into custom picks respect late exclusions and preserve explicit ticks`(@TempDir dir: File) {
        for (inDialog in listOf(false, true)) {
            assertImportsIntoCustomPicks(inDialog, File(dir, "in-dialog-$inDialog").apply { mkdirs() })
        }
    }

    @Test
    fun `logs filed into a newer revision do not join a pick on the older one a page has open`(@TempDir dir: File) {
        TestCarFixture.unconfined(File(dir, "project")).use { fixture ->
            val bin = File("example/me7/bin/8D0907551M-0002.bin")
            val id = fixture.openCar(bin = bin, xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")).car.id
            fixture.store.setOnTheCar(id, 0)
            fixture.store.importRevision(id, bin, "Stage 1", null, onTheCar = false, parent = 0)
            fixture.store.setActiveRevision(id, 0)
            fun car() = fixture.store.cars.value.single { it.id == id }
            val tool = LogTool.SIMULATOR
            val lib = fixture.logLibrary
            val logs = listOf("20180722_131032", "20190714_085416", "20200829_210803")
                .map { File("example/me7/logs/me7/log_typical_$it.csv") }
            val picked = lib.import(car(), 0, logs.take(2)).map { assertIs<ImportResult.Imported>(it).log }.first()
            lib.setChoice(id, tool.key, CarLogLibraryRepository.ToolLogChoice(0, setOf(picked.id), openRevision = 0))
            val shown = resolveToolLogs(car(), tool, lib)
            assertEquals(1, shown.importRevision, "Rev. 1 waits for its first log")

            assertIs<ImportResult.Imported>(importInto(shown, 1, logs.takeLast(1), lib).single())

            assertEquals(1, lib.count(id, 1))
            assertEquals(listOf(picked.id), resolveToolLogs(car(), tool, lib).logs.map { it.id })
        }
    }

    private fun assertImportsIntoCustomPicks(inDialog: Boolean, dir: File) {
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        TestCarFixture(File(dir, "project")).use { fixture ->
            val opened = fixture.openCar(
                bin = bin,
                xdf = xdf,
                setup = CarSetup(maps = mapOf(CalibrationMapSlot.KRKTE.storageKey to MapAssignment("KRKTE", null, "ms/%"))),
            )
            val calibration = MutableStateFlow(fixture.calibration.state.value)
            val changed = File(dir, "fuel-change.bin").apply {
                writeBytes(bin.readBytes().also { it[0x1C2BC] = (it[0x1C2BC] + 1).toByte() })
            }
            fixture.store.importRevision(opened.car.id, changed, "Changed KRKTE", null, onTheCar = true, parent = 0)
            fixture.store.setActiveRevision(opened.car.id, 1)
            val car = fixture.store.cars.value.single { it.id == opened.car.id }
            val held = HeldDispatcher()
            val dispatchers = object : DispatcherProvider {
                override val main: CoroutineDispatcher = Dispatchers.Unconfined
                override val io: CoroutineDispatcher = held
                override val default: CoroutineDispatcher = held
            }
            StoreCarLogLibraryRepository(fixture.controller, dispatchers, calibrationState = { calibration }).use { lib ->
                fun log(name: String, minute: Int, baro: Int = 1000, hasTrim: Boolean = false): File =
                    File(dir, "$name.csv").apply {
                        writeText(buildString {
                            appendLine("; MxT Logger Export")
                            appendLine("; Log started at: 2020-09-06 09:$minute:00")
                            appendLine("TIME,nmot,wdkba,ldtvm,pvdks_w,pus_w,gangi,tans" + if (hasTrim) ",fra_w" else "")
                            repeat(20) {
                                appendLine("$it,${2500 + 50 * it},95,55,${baro * 2},$baro,3,22" +
                                    if (hasTrim) (if (it % 2 == 0) ",1.04" else ",1.05") else "")
                            }
                        })
                    }
                val initial = lib.import(car, 1, listOf(log("keep", 10), log("unchecked", 11), log("leave-off", 16)))
                    .map { assertIs<ImportResult.Imported>(it).log }
                val tool = LogTool.LDRPID
                lib.setChoice(car.id, tool.key, CarLogLibraryRepository.ToolLogChoice(1, setOf(initial.first().id)))
                val chooser = FakeFileChooser()
                val koinApp = koinApplication { modules(fakeMxTModule(dispatchers, projects = fixture.controller, logLibrary = lib)) }
                try {
                    runDesktopComposeUiTest(width = 1300, height = 1000) {
                        setContent {
                            CompositionLocalProvider(LocalMxTKoin provides koinApp.koin, LocalFileChooser provides chooser) {
                                MxTTheme(darkTheme = false) {
                                    val changes by lib.changes.collectAsState()
                                    val resolved = remember(changes) { resolveToolLogs(car, tool, lib) }
                                    ToolLogsBar(resolved)
                                }
                            }
                        }
                        fun finishScan() = repeat(4) {
                            held.runAll()
                            waitForIdle()
                        }
                        finishScan()
                        onNodeWithTag("tool-logs-label").assertTextEquals("1 log from Rev. 1")

                        chooser.queueOpenMultiple(listOf(log("ordinary", 12), log("wrong", 13, 2000), log("adapting", 14, hasTrim = true)))
                        if (inDialog) {
                            onNodeWithTag("tool-logs-change").performClick()
                            onNodeWithTag("change-logs-import-1").performClick()
                        } else {
                            onNodeWithTag("tool-logs-import").performClick()
                            onNodeWithTag("tool-logs-change").performClick()
                        }
                        // Apply an unrelated edit before classification. It must not convert imports to manual ticks.
                        onNodeWithTag("change-logs-check-${initial[1].id}").performClick()
                        onNodeWithTag("change-logs-count").assertTextEquals("5 of 6 logs")
                        onNodeWithTag("change-logs-apply").performClick()
                        finishScan()

                        assertEquals(setOf("keep.csv", "unchecked.csv", "ordinary.csv"), resolveToolLogs(car, tool, lib).logs.map { it.name }.toSet())
                        onNodeWithTag("tool-logs-warning-0").assertTextContains("1 on the wrong .ecu")
                        onNodeWithTag("tool-logs-warning-1").assertTextContains("1 still adapting")
                        onNodeWithTag("tool-logs-change").performClick()
                        onNodeWithTag("change-logs-check-R1/ordinary.csv").assertIsOn()
                        val wrong = onNodeWithTag("change-logs-1-double-check")
                        val adapting = onNodeWithTag("change-logs-1-still-adapting-check")
                        wrong.assertIsOff().performClick()
                        adapting.assertIsOff().performClick()
                        onNodeWithTag("change-logs-apply").performClick()

                        chooser.queueOpenMultiple(listOf(log("second-ordinary", 15)))
                        onNodeWithTag("tool-logs-import").performClick()
                        finishScan()
                        assertEquals(6, resolveToolLogs(car, tool, lib).logs.size)
                        onNodeWithTag("tool-logs-change").performClick()
                        wrong.assertIsOn()
                        adapting.assertIsOn()
                    }
                } finally {
                    koinApp.close()
                }
            }
        }
    }

    @Test
    fun `a log file no index lists is read in the background, not while the line is composed`(@TempDir dir: File) {
        val store = ProjectStore(File(dir, "store"))
        val customer = store.addCustomer("You")
        val car0 = store.createCar(
            customer.id, "S4", EcuPlatform.ME7, File("example/me7/bin/8D0907551M-0002.bin"), CarDefinitions(), null, null,
        )
        store.importRevision(car0.id, File("example/me7/bin/8D0907551M-0002.bin"), "Second", null, onTheCar = true)
        // Copied into the older revision's folder by hand: no logs.json knows it.
        val logDir = store.revisionLogDir(car0.id, 0).apply { mkdirs() }
        File("example/me7/logs/me7/log_typical_20200825_141742.csv").copyTo(File(logDir, "by_hand.csv"))

        val io = HeldDispatcher()
        val dispatchers = object : DispatcherProvider {
            override val main: CoroutineDispatcher = Dispatchers.Unconfined
            override val io: CoroutineDispatcher = io
            override val default: CoroutineDispatcher = io
        }
        val controller = AppProjectController(store, dispatchers = dispatchers)
        controller.openCar(car0.id)
        val lib = StoreCarLogLibraryRepository(controller, dispatchers = dispatchers)
        val koinApp = koinApplication { modules(fakeMxTModule(dispatchers = dispatchers, projects = controller, logLibrary = lib)) }
        try {
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        MxTTheme(darkTheme = true) {
                            val changes by lib.changes.collectAsState()
                            val car by controller.openCar.collectAsState()
                            val resolved = remember(changes, car) { resolveToolLogs(car!!, LogTool.OPEN_LOOP_AFR, lib) to
                                resolveToolLogs(car!!, LogTool.LDRPID, lib) }
                            ToolLogsBar(resolved.second)
                        }
                    }
                }
                waitForIdle()
                onNodeWithTag("tool-logs-label").assertTextEquals("Reading logs\u2026")

                repeat(5) {
                    io.runAll()
                    waitForIdle()
                }
                onNodeWithTag("tool-logs-label").assertTextEquals("1 log from Rev. 0")
                onNodeWithTag("tool-logs-pending").assertDoesNotExist()
            }
        } finally {
            koinApp.close()
            lib.close()
            controller.close()
        }
    }

    @Test
    fun `a log open loop cannot read for want of requested lambda says so on the line and in the picker`(@TempDir dir: File) {
        val store = ProjectStore(File(dir, "store"))
        val customer = store.addCustomer("You")
        val car0 = store.createCar(
            customer.id, "S4", EcuPlatform.ME7, File("example/me7/bin/8D0907551M-0002.bin"), CarDefinitions(), null, null,
        )
        val noLambda = File(dir, "no_lambda.csv").apply {
            writeBytes(withoutColumn(File("example/me7/logs/me7/log_typical_20200825_141742.csv"), "lamsbg_w"))
        }
        val immediate = object : DispatcherProvider {
            override val main: CoroutineDispatcher = Dispatchers.Unconfined
            override val io: CoroutineDispatcher = Dispatchers.Unconfined
            override val default: CoroutineDispatcher = Dispatchers.Unconfined
        }
        val controller = AppProjectController(store, dispatchers = immediate)
        controller.openCar(car0.id)
        val lib = StoreCarLogLibraryRepository(controller, dispatchers = immediate)
        assertIs<ImportResult.Imported>(lib.import(controller.openCar.value!!, 0, listOf(noLambda)).single())
        // Closed loop alone needs no requested lambda.
        assertEquals(emptyList(), resolveToolLogs(controller.openCar.value!!, LogTool.MAF, lib).missingChannelCounts)
        val wideband = File("example/me7/logs/ziet/zeitronix.csv")
        assertIs<ImportResult.Imported>(lib.import(controller.openCar.value!!, 0, listOf(wideband)).single())
        val koinApp = koinApplication { modules(fakeMxTModule(dispatchers = immediate, projects = controller, logLibrary = lib)) }
        try {
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        MxTTheme(darkTheme = true) {
                            val changes by lib.changes.collectAsState()
                            val resolved = remember(changes) { resolveToolLogs(controller.openCar.value!!, LogTool.MAF, lib) }
                            ToolLogsBar(resolved)
                        }
                    }
                }
                waitForIdle()
                onNodeWithTag("tool-logs-warning-0").assertTextContains("1 without lamsbg_w")

                onNodeWithTag("tool-logs-change").performClick()
                waitForIdle()
                onNodeWithTag("change-logs-missing-R0/no_lambda.csv").assertTextContains("No lamsbg_w")
            }
        } finally {
            koinApp.close()
            lib.close()
            controller.close()
        }
    }

    @Test
    fun `a wrong platform log is flagged separately and stays flagged if selected`(@TempDir dir: File) {
        val store = ProjectStore(File(dir, "store"))
        val customer = store.addCustomer("You")
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        val car0 = store.createCar(customer.id, "S4", EcuPlatform.ME7, bin, CarDefinitions(), null, null)
        val scaledBin = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.bin")
        store.importRevision(car0.id, scaledBin, "5120", null, onTheCar = true)
        store.updateCar(car0.id) { car ->
            car.copy(activeRevision = 1, revisions = car.revisions.map { it.copy(hack5120 = it.number == 1) })
        }
        // One pull, logged on the stock sensor and as the 5120 sensor's halved signals: the boost agrees exactly.
        val pull = File("example/me7/logs/me7/log_typical_20200825_141742.csv")
        val halved = File(dir, "halved.csv").apply { writeBytes(halved5120(pull)) }
        val immediate = object : DispatcherProvider {
            override val main: CoroutineDispatcher = Dispatchers.Unconfined
            override val io: CoroutineDispatcher = Dispatchers.Unconfined
            override val default: CoroutineDispatcher = Dispatchers.Unconfined
        }
        val controller = AppProjectController(store, dispatchers = immediate)
        controller.openCar(car0.id)
        val lib = StoreCarLogLibraryRepository(controller, dispatchers = immediate)
        val car = controller.openCar.value!!
        assertIs<ImportResult.Imported>(lib.import(car, 0, listOf(pull)).single())
        assertIs<ImportResult.Imported>(lib.import(car, 1, listOf(halved)).single())
        fun ids(tool: LogTool): List<String> {
            resolveToolLogs(car, tool, lib) // the first call schedules the analysis
            return resolveToolLogs(car, tool, lib).logs.map { it.id }
        }
        val koinApp = koinApplication { modules(fakeMxTModule(dispatchers = immediate, projects = controller, logLibrary = lib)) }
        try {
            for (tool in listOf(LogTool.LDRPID, LogTool.KFVPDKSD, LogTool.VE_MODEL)) {
                assertEquals(emptyList(), ids(tool), "${tool.label} leaves the wrong .ecu log out")
                assertTrue("1 on the wrong .ecu" in resolveToolLogs(car, tool, lib).leftOutBadges)
            }
            // These two can combine scales, but still require a deliberate pick for a platform mismatch.
            for (tool in listOf(LogTool.PLSOL, LogTool.INTAKE_TEMP)) {
                assertEquals(listOf("R0/${pull.name}"), ids(tool), tool.label)
            }
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        MxTTheme(darkTheme = true) {
                            val changes by lib.changes.collectAsState()
                            val resolved = remember(changes) { resolveToolLogs(car, LogTool.LDRPID, lib) }
                            ToolLogsBar(resolved)
                        }
                    }
                }
                waitForIdle()
                onNodeWithTag("tool-logs-change").performClick()
                waitForIdle()
                onNode(hasText("5120 differs") and hasAnyAncestor(hasTestTag("change-logs-rev-0"))).assertExists()
                onNodeWithTag("change-logs-rev-check-0").assertIsOff()
                val flag = onNodeWithTag("change-logs-1-stock_ecu-check")
                flag.assertIsOff()
                onNode(hasText("Stock .ecu · Pressures half") and hasAnyAncestor(hasTestTag("change-logs-1-stock_ecu"))).assertExists()
                onNodeWithTag("change-logs-count").assertTextEquals("0 of 2 logs")
                flag.performClick()
                onNodeWithTag("change-logs-apply").performClick()
                val selected = resolveToolLogs(car, LogTool.LDRPID, lib)
                assertEquals(listOf("R1/halved.csv"), selected.logs.map { it.id })
                assertTrue("1 on the wrong .ecu" in selected.leftOutBadges)
                assertEquals(halved.readBytes().toList(), selected.logs.single().file.readBytes().toList())
            }
        } finally {
            koinApp.close()
            lib.close()
            controller.close()
        }
    }

    @Test
    fun `VE Model flags a log only when neither of its two readers can take it`() {
        val car = twoRevisionCar("ve-channels")
        fun log(name: String, vararg signals: String) = me7Log(car.id, 2, name).let {
            it.copy(facts = it.facts.copy(signals = listOf("TIME", "nmot", "pvdks_w", "pus_w", "rl_w", "tans") + signals))
        }
        // The Alpha-N reader's columns, the Optimizer's, and too few for either.
        val alphaN = log("alpha_n.csv", "mshfm_w", "msdk_w")
        val optimizer = log("optimizer.csv", "wdkba", "ldtvm", "pssol_w", "rlsol_w")
        val neither = log("neither.csv", "mshfm_w")
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 2, listOf(alphaN, optimizer, neither))
            snapshotProvider = { CarLogAnalysisSnapshot(ready = true) }
        }

        val veModel = resolveToolLogs(car, LogTool.VE_MODEL, lib)

        assertEquals(mapOf("R2/neither.csv" to listOf("msdk_w")), veModel.missingChannelsByLogId)
        assertEquals(listOf("1 without msdk_w"), veModel.leftOutBadges)
        // The Optimizer has one reader only.
        assertTrue("pssol_w" in resolveToolLogs(car, LogTool.OPTIMIZER, lib).missingChannelsByLogId.getValue("R2/alpha_n.csv"))
    }

    @Test
    fun `a revision holding another ECU's log can still be unticked by its own tick`() {
        val car = twoRevisionCar("otherecu").copy(partNumber = "8D0907551M")
        val own = me7Log(car.id, 2, "own.csv")
        val foreign = me7Log(car.id, 2, "foreign.csv").let { it.copy(facts = it.facts.copy(partNumber = "1K0907115A")) }
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 1, listOf(me7Log(car.id, 1, "r1.csv")))
            putLogs(car.id, 2, listOf(own, foreign))
            snapshotProvider = { CarLogAnalysisSnapshot(ready = true) }
        }
        withDialog(lib, car) {
            onNodeWithTag("tool-logs-change").performClick()
            waitForIdle()
            onNodeWithTag("change-logs-count").assertTextContains("2 of 3 logs")
            onNodeWithTag("change-logs-rev-check-2").performClick()
            waitForIdle()
            onNodeWithTag("change-logs-count").assertTextContains("1 of 3 logs")
        }
    }

    @Test
    fun `a knock log lacking only load is not said to lack knock channels`() {
        val log = me7Log("kfzw", 1, "r1.csv")
        assertEquals("No rl_w →", formatContribution(LogTool.KFZW, log, null, listOf("rl_w"), others = 0))
        assertEquals("No knock channels →", formatContribution(LogTool.KFZW, log, null, listOf("dwkrz"), others = 0))
    }

    @Test
    fun `ToolLogsBar controls stay stationary when late facts, pending text, and warnings change`() {
        val car = twoRevisionCar("stationary-bar")
        val log1 = me7Log(car.id, 2, "pull_1.csv", hasTans = true)
        val log2 = me7Log(car.id, 1, "pull_2.csv", hasTans = false)
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 1, listOf(log2))
            putLogs(car.id, 2, listOf(log1))
            snapshotProvider = { CarLogAnalysisSnapshot(ready = false) }
        }
        val koinApp = koinApplication {
            modules(fakeMxTModule(dispatchers = DefaultDispatcherProvider, logLibrary = lib))
        }
        try {
            var logsState by mutableStateOf(resolveToolLogs(car, LogTool.LDRPID, lib))
            var factsState by mutableStateOf<String?>(null)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        MxTTheme(darkTheme = true) {
                            Box(Modifier.fillMaxSize().padding(16.dp)) {
                                ToolLogsBar(logsState, facts = factsState)
                            }
                        }
                    }
                }
                waitForIdle()
                val changeBefore = onNodeWithTag("tool-logs-change").fetchSemanticsNode().boundsInWindow
                val importBefore = onNodeWithTag("tool-logs-import").fetchSemanticsNode().boundsInWindow
                val reloadBefore = onNodeWithTag("tool-logs-reload").fetchSemanticsNode().boundsInWindow

                // Background analysis completes: facts appear, pending clears, left-out badges arrive.
                lib.snapshotProvider = { CarLogAnalysisSnapshot(ready = true, boostDiffersRevisions = setOf(1)) }
                logsState = resolveToolLogs(car, LogTool.LDRPID, lib)
                factsState = "8,000 WOT rows · 34°–40° · 2.45 bar"
                waitForIdle()

                val changeAfter = onNodeWithTag("tool-logs-change").fetchSemanticsNode().boundsInWindow
                val importAfter = onNodeWithTag("tool-logs-import").fetchSemanticsNode().boundsInWindow
                val reloadAfter = onNodeWithTag("tool-logs-reload").fetchSemanticsNode().boundsInWindow

                assertEquals(changeBefore, changeAfter, "Change logs link must not move when load ends")
                assertEquals(importBefore, importAfter, "Import logs link must not move when load ends")
                assertEquals(reloadBefore, reloadAfter, "Reload link must not move when load ends")
            }
        } finally {
            koinApp.close()
        }
    }
}
