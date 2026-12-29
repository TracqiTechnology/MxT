package ui.screens.fueling

import androidx.compose.runtime.*
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.*
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.MapAssignment
import di.FakeCalibrationRepository
import di.TestDispatcherProvider
import domain.math.map.Map3d
import domain.model.calibration.MapSlotResolver
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CalibrationState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.koin.dsl.module
import support.TestCarFixture
import support.runComposeUiTest
import ui.screens.me7.Me7TestBase
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class FuelingStateTest : Me7TestBase() {

    private class ResolvingFakeCalibration(
        val delegate: FakeCalibrationRepository,
    ) : CalibrationRepository by delegate {
        private val assignments = mutableMapOf<CalibrationMapSlot, MapAssignment>()

        override fun findMap(slot: CalibrationMapSlot): Pair<TableDefinition, Map3d>? =
            MapSlotResolver.resolve(assignments[slot], state.value.tables)

        override fun selectMap(slot: CalibrationMapSlot, definition: TableDefinition) {
            assignments[slot] = MapAssignment(
                title = definition.tableName,
                description = definition.tableDescription,
                unit = definition.zAxis.unit,
            )
            delegate.updateState { it.copy(mapSelectionVersion = it.mapSelectionVersion + 1) }
        }

        fun clearSlot(slot: CalibrationMapSlot) {
            assignments.remove(slot)
            delegate.updateState { it.copy(mapSelectionVersion = it.mapSelectionVersion + 1) }
        }
    }

    @Test
    fun `invalid horizontal voltage labels explain why correction is unavailable`() = runComposeUiTest {
        val original = selectedMap(CalibrationMapSlot.MLHFM)!!
        val invalid = Map3d(arrayOf(0.0, 0.0), emptyArray(), arrayOf(arrayOf(10.0, 20.0)))
        val fakeCal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(original.first to invalid),
                tableDefinitions = listOf(original.first),
            )
        ).apply { assignSlot(CalibrationMapSlot.MLHFM, original.first to invalid) }
        TestCarFixture(
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { fakeCal } }),
        ).use { customFixture ->
            customFixture.openCar(family = EcuPlatform.ME7, bin = binFile, openDraft = false)
            setContent { customFixture.ProvideKoin { ui.screens.maf.MafScreen() } }
            onNodeWithTag("maf-map-error")
                .assertTextEquals("MLHFM voltage breakpoints must be finite and strictly increasing. Check for missing XDF labels.")
            assertEquals("No logs yet", with(replay.RevisionLogsInteractions) { toolLogsLabel() })
            onNodeWithTag("maf-tab-1").assertIsNotEnabled()
        }
    }

    @Test
    fun `the MAF page opens with a configured map before logs are loaded`() = runComposeUiTest {
        setFixtureContent { ui.screens.maf.MafScreen() }
        assertEquals("No logs yet", with(replay.RevisionLogsInteractions) { toolLogsLabel() })
        onNodeWithTag("tool-logs-import").assertExists()
        onNodeWithTag("maf-tab-1").performClick()
        waitForIdle()
        onNodeWithText("No correction data available.").assertExists()
    }

    @Test
    fun `the MAF page explains a missing map and keeps logs accessible`() = runComposeUiTest {
        clearMap(CalibrationMapSlot.MLHFM)
        setFixtureContent { ui.screens.maf.MafScreen() }
        // Logs are reachable without a map; only the correction waits for one.
        onNodeWithTag("tool-logs-import").assertIsEnabled()
        onNodeWithTag("tool-logs-afr-import").assertIsEnabled()
        assertEquals(2, onAllNodesWithText("MLHFM is not in this definition").fetchSemanticsNodes().size)
        onNodeWithText("Open Setup").assertExists()
        onNodeWithTag("maf-tab-2").assertIsEnabled().performClick()
        waitForIdle()
        onNodeWithText("Loaded logs").assertExists()
    }

    @ParameterizedTest
    @ValueSource(strings = ["map,me7,afr", "afr,map,me7", "me7,afr,map", "me7,map,afr", "map,afr,me7", "afr,me7,map"])
    fun `all input orders compute and clearing input invalidates edits`(order: String) = runComposeUiTest {
        val inputs = listOf(mutableStateOf(false), mutableStateOf(false), mutableStateOf(false))
        lateinit var result: MutableState<Int?>
        setContent {
            val ready = inputs.map { it.value }
            result = rememberFuelingCalculation(*ready.toTypedArray()) {
                if (ready.all { it }) 42 else null
            }
        }
        for (name in order.split(',')) {
            runOnIdle { inputs[listOf("map", "me7", "afr").indexOf(name)].value = true }
        }
        waitUntil { result.value == 42 }
        runOnIdle { result.value = 99; inputs[0].value = false }
        waitForIdle()
        runOnIdle { assertNull(result.value) }
        runOnIdle { inputs[0].value = true }
        waitUntil { result.value == 42 }
    }

    @Test
    fun `late calculation cannot replace result for newer inputs`() = runComposeUiTest {
        val oldWork = CompletableDeferred<Int>()
        var revision by mutableStateOf(1)
        lateinit var result: MutableState<Int?>
        setContent {
            val current = revision
            result = rememberFuelingCalculation(current) {
                if (current == 1) oldWork.await() else 20
            }
        }
        waitForIdle()
        runOnIdle { revision = 2 }
        waitUntil { result.value == 20 }
        oldWork.complete(10)
        waitForIdle()
        runOnIdle { assertEquals(20, result.value) }
    }

    @Test
    fun `map selection observes exact definition and refreshed BIN values`() = runComposeUiTest {
        val original = selectedMap(CalibrationMapSlot.MLHFM)!!
        // Same title, different description: resolving by title alone selects the wrong map.
        val other = original.first.copy(tableDescription = "Other sensor") to Map3d(original.second)
        val fakeDelegate = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(original, other),
                tableDefinitions = listOf(original.first, other.first),
            )
        )
        val fakeCal = ResolvingFakeCalibration(fakeDelegate).apply {
            selectMap(CalibrationMapSlot.MLHFM, original.first)
        }
        TestCarFixture(
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { fakeCal } }),
        ).use { customFixture ->
            customFixture.openCar(family = EcuPlatform.ME7, bin = null, openDraft = false)
            var selected: Pair<TableDefinition, Map3d>? = null
            setContent { customFixture.ProvideKoin { selected = rememberMlhfmMap().value } }
            waitUntil { selected == original }
            runOnIdle { fakeCal.selectMap(CalibrationMapSlot.MLHFM, other.first) }
            waitUntil { selected == other }
            val refreshed = other.first to Map3d(other.second).apply { zAxis[0][0] += 1.0 }
            runOnIdle { fakeDelegate.updateState { it.copy(tables = listOf(original, refreshed)) } }
            waitUntil { selected == refreshed }
            runOnIdle { fakeCal.clearSlot(CalibrationMapSlot.MLHFM) }
            waitUntil { selected == null }
        }
    }
}
