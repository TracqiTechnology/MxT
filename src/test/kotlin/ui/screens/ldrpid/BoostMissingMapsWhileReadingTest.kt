package ui.screens.ldrpid

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.CarContext
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.LocalMxTKoin
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CalibrationState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import support.runDesktopComposeUiTest
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class BoostMissingMapsWhileReadingTest {

    @Test
    fun `LdrpidScreen hides missing KFLDRL and KFLDIMX while BIN is reading and shows them once decoded`(@TempDir tmp: File) {
        val bin1 = File(tmp, "first.bin").apply { writeBytes(ByteArray(64)) }
        val bin2 = File(tmp, "second.bin").apply { writeBytes(ByteArray(64)) }
        // Opening a second BIN: binFile is bin2 while mapSource is still bin1 -> isReading == true, tables empty.
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = emptyList(),
                tableDefinitions = emptyList(),
                binFile = bin2,
                mapSource = bin1,
            )
        )
        assertTrue(cal.state.value.binLoaded)
        assertTrue(cal.state.value.isReading)

        val koin = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    TestDispatcherProvider(UnconfinedTestDispatcher()),
                    cal,
                    logsFactory = { FakeLogSessionRepository() }
                )
            )
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, ctx, "missing-reading-ldrpid")
            val vm = scope.get<LdrpidViewModel> { parametersOf(ctx) }
            try {
                runDesktopComposeUiTest(width = 1100, height = 800) {
                    setContent {
                        CompositionLocalProvider(LocalMxTKoin provides koin.koin) {
                            MxTTheme(darkTheme = false) {
                                Surface(Modifier.fillMaxSize()) {
                                    LdrpidScreen(viewModel = vm)
                                }
                            }
                        }
                    }
                    waitForIdle()
                    assertEquals(
                        0,
                        onAllNodesWithText("KFLDRL is not in this definition").fetchSemanticsNodes().size,
                        "KFLDRL missing message must not appear while BIN is still reading"
                    )
                    assertEquals(
                        0,
                        onAllNodesWithText("KFLDIMX is not in this definition").fetchSemanticsNodes().size,
                        "KFLDIMX missing message must not appear while BIN is still reading"
                    )

                    // Once decoded (mapSource == binFile) without those maps, the messages appear.
                    cal.updateState { it.copy(mapSource = bin2) }
                    waitForIdle()
                    onNodeWithText("KFLDRL is not in this definition").assertExists()
                    onNodeWithText("KFLDIMX is not in this definition").assertExists()
                }
            } finally {
                vm.close()
                scope.close()
            }
        } finally {
            koin.close()
        }
    }

    @Test
    fun `PidGainsView hides missing map messages while BIN is reading and shows them once decoded`(@TempDir tmp: File) {
        val bin1 = File(tmp, "first.bin").apply { writeBytes(ByteArray(64)) }
        val bin2 = File(tmp, "second.bin").apply { writeBytes(ByteArray(64)) }
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = emptyList(),
                tableDefinitions = emptyList(),
                binFile = bin2,
                mapSource = bin1,
            )
        )
        assertTrue(cal.state.value.binLoaded)
        assertTrue(cal.state.value.isReading)

        val koin = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    TestDispatcherProvider(UnconfinedTestDispatcher()),
                    cal,
                    logsFactory = { FakeLogSessionRepository() }
                )
            )
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, ctx, "missing-reading-pid")
            val vm = scope.get<PidGainsViewModel> { parametersOf(ctx) }
            try {
                runDesktopComposeUiTest(width = 1100, height = 800) {
                    setContent {
                        val state by vm.uiState.collectAsState()
                        MxTTheme(darkTheme = false) {
                            Surface(Modifier.fillMaxSize()) {
                                PidGainsView(
                                    state = state,
                                    display = BoostDisplay.PSI_OVER_AMBIENT,
                                    viewModel = vm,
                                    onOpenSetup = {},
                                    onOpenMeasured = {}
                                )
                            }
                        }
                    }
                    waitForIdle()
                    assertEquals(
                        0,
                        onAllNodesWithText("KFLDRQ2 is not in this definition").fetchSemanticsNodes().size,
                        "PID gains missing-map message must not appear while BIN is still reading"
                    )

                    // Once decoded (mapSource == binFile) with no maps, the message appears.
                    cal.updateState { it.copy(mapSource = bin2) }
                    waitForIdle()
                    onNodeWithText("KFLDRQ2 is not in this definition").assertExists()
                }
            } finally {
                vm.close()
                scope.close()
            }
        } finally {
            koin.close()
        }
    }

    @Test
    fun `LdrpidViewModel and PidGainsViewModel resolve maps from the same CalibrationState snapshot as isReading`(@TempDir tmp: File) {
        val bin = File(tmp, "8D0907551M.bin").apply { writeBytes(ByteArray(64)) }
        val drlDef = fakeTableDef("KFLDRL", "KFLDRL", "%", rows = 1, cols = 3, xUnit = "%", yUnit = "1/min")
        val drl = Map3d(arrayOf(20.0, 50.0, 80.0), arrayOf(4000.0), arrayOf(arrayOf(20.0, 50.0, 80.0)))
        val imxDef = fakeTableDef("KFLDIMX", "KFLDIMX", "%", rows = 1, cols = 3, xUnit = "mbar", yUnit = "1/min")
        val imx = Map3d(arrayOf(400.0, 800.0, 1200.0), arrayOf(4000.0), arrayOf(arrayOf(30.0, 55.0, 80.0)))
        val q2Def = fakeTableDef("KFLDRQ2", "KFLDRQ2", "%/100hPa", rows = 1, cols = 3, xUnit = "hPa", yUnit = "1/min")
        val q2 = Map3d(arrayOf(100.0, 200.0, 400.0), arrayOf(4000.0), arrayOf(arrayOf(2.0, 4.0, 6.0)))

        val backing = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(drlDef to drl, imxDef to imx, q2Def to q2),
                tableDefinitions = listOf(drlDef, imxDef, q2Def),
                binFile = bin,
                mapSource = bin,
            )
        ).apply {
            assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
            assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)
            assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2)
        }
        // Simulate StoreCalibrationRepository losing live tables between reading state.value (isReading == false)
        // and calling findMap(slot): findMap(slot) reads live state and returns null, while
        // findMapByStorageKey(storageKey, tables) resolves from the captured snapshot's tables.
        val racingCal = object : CalibrationRepository by backing {
            override fun findMap(slot: CalibrationMapSlot): Pair<TableDefinition, Map3d>? = null
            override fun findMapByStorageKey(
                storageKey: String,
                tables: List<Pair<TableDefinition, Map3d>>,
            ): Pair<TableDefinition, Map3d>? = backing.findMapByStorageKey(storageKey, tables)
        }

        val koin = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    TestDispatcherProvider(UnconfinedTestDispatcher()),
                    backing,
                    logsFactory = { FakeLogSessionRepository() }
                ),
                module { single<CalibrationRepository> { racingCal } }
            ),
            allowOverride = true,
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, ctx, "missing-reading-race")
            val ldrpidVm = scope.get<LdrpidViewModel> { parametersOf(ctx) }
            val pidVm = scope.get<PidGainsViewModel> { parametersOf(ctx) }
            try {
                assertNotNull(ldrpidVm.uiState.value.kfldrlPair, "KFLDRL must be resolved from snapshot tables")
                assertNotNull(ldrpidVm.uiState.value.kfldimxPair, "KFLDIMX must be resolved from snapshot tables")
                assertTrue(pidVm.uiState.value.hasKfldrl, "PID gains hasKfldrl must come from snapshot tables")
                assertTrue(pidVm.uiState.value.hasKfldimx, "PID gains hasKfldimx must come from snapshot tables")
                assertTrue(pidVm.uiState.value.entries.isNotEmpty(), "PID gain entries must come from snapshot tables")
            } finally {
                ldrpidVm.close()
                pidVm.close()
                scope.close()
            }
        } finally {
            koin.close()
        }
    }
}
