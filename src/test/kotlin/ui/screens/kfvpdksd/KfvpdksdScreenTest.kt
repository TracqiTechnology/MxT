package ui.screens.kfvpdksd

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.LocalMxTKoin
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.KfvpdksdLogOutcome
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.runSkikoComposeUiTest
import ui.navigation.CarSection
import ui.navigation.LocalNavigationState
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Compose UI tests for Throttle Handoff ([KfvpdksdScreen]):
 * - no logs -> "No logs yet"; logs of any wastegate duty calculate at once, with no prompt and no warning
 * - `"KFVPDKSD is not in this definition"` -> `"Open Setup"` navigation
 * - #293 manual `PSPVDKUG` input when absent from definitions
 * - #294 pre-button storable-range refusal in `WriteBand.reason` (never clamping)
 * - `OriginalAndCalculated` inline edit & `Reset`
 * - Dark & light themes at 1100 × 800
 */
@OptIn(ExperimentalTestApi::class)
class KfvpdksdScreenTest {

    private fun axis(id: String, count: Int, address: Int, eq: String, rows: Int = 1, cols: Int = count) =
        AxisDefinition(
            id = id, type = 0, address = address, indexCount = count, sizeBits = 16,
            rowCount = rows, columnCount = cols, unit = "", equation = eq, varId = "X", axisValues = emptyList()
        )

    private fun makeDef(name: String, zAddr: Int) = TableDefinition(
        tableName = name,
        tableDescription = "Max permissible pressure ratio",
        xAxis = axis("x", 4, 0x100, "X*0.000061"),
        yAxis = axis("y", 3, 0x120, "X*40"),
        zAxis = axis("z", 12, zAddr, "X*0.000030517578125", rows = 3, cols = 4),
    )

    private fun makeMap() = Map3d(
        arrayOf(1.05, 1.15, 1.25, 1.35),
        arrayOf(2000.0, 4000.0, 6000.0),
        arrayOf(
            arrayOf(0.95, 0.95, 1.0, 1.0),
            arrayOf(0.95, 0.95, 1.0, 1.0),
            arrayOf(0.95, 0.95, 1.0, 1.0),
        ),
    )

    @Test
    fun `no logs shows the ordinary no-logs state and offers nothing to write`(@TempDir tmp: Path) {
        val bin = tmp.resolve("me7.bin").toFile().apply { writeBytes(ByteArray(256)) }
        val def = makeDef("KFVPDKSD", 0x140)
        val map = makeMap()
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = listOf(def to map), tableDefinitions = listOf(def), binFile = bin, mapSource = bin)
        ).apply { assignSlot(CalibrationMapSlot.KFVPDKSD, def to map) }
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(Draft("c1", 1, 0, bin, Instant.EPOCH)))
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(Dispatchers.Unconfined), cal, writer))
        )
        val ctx = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "kfvpdksd-empty")
        try {
            val vm = scope.get<KfvpdksdViewModel> { parametersOf(ctx) }
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent {
                    MxTTheme(darkTheme = true) {
                        CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                            KfvpdksdScreen(vm)
                        }
                    }
                }
                waitForIdle()
                onNodeWithTag("kfvpdksd-no-logs").assertExists()
                onNodeWithText("No logs yet").assertExists()
                onNodeWithText("Needs the 0 % run").assertDoesNotExist()
                onNodeWithTag("kfvpdksd-needs-base-run").assertDoesNotExist()
                assertEquals(false, vm.uiState.value.canWrite)
            }
            vm.close()
        } finally {
            scope.close()
            koinApp.close()
        }
    }

    /** Every full-throttle row is at 65 to 80 % duty: the logs calculate as any other. */
    @Test
    fun `logs with duty on every full-throttle row give a suggestion and an enabled write`(@TempDir tmp: Path) {
        val bin = tmp.resolve("me7.bin").toFile().apply { writeBytes(ByteArray(512)) }
        val def = makeDef("KFVPDKSD", 0x140)
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = listOf(def to makeMap()), tableDefinitions = listOf(def), binFile = bin, mapSource = bin)
        ).apply { assignSlot(CalibrationMapSlot.KFVPDKSD, def to makeMap()) }
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(Draft("c1", 1, 0, bin, Instant.EPOCH)))
        val boosted = mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to listOf(0.1, 0.2, 0.3),
            Header.RPM_COLUMN_HEADER to listOf(2000.0, 4000.0, 6000.0),
            Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(99.0, 99.0, 99.0),
            Header.BAROMETRIC_PRESSURE_HEADER to listOf(1000.0, 1000.0, 1000.0),
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(1500.0, 2100.0, 2000.0),
            Header.WASTEGATE_DUTY_CYCLE_HEADER to listOf(65.0, 72.0, 80.0),
        )
        val logs = FakeLogSessionRepository().apply { nextKfvpdksdOutcome = KfvpdksdLogOutcome.Loaded(boosted) }
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(Dispatchers.Unconfined), cal, writer, logsFactory = { logs }))
        )
        val ctx = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "kfvpdksd-boosted")
        try {
            val vm = scope.get<KfvpdksdViewModel> { parametersOf(ctx) }
            vm.loadLogFiles(listOf(File("boosted.csv")), "Rev. 0")
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent {
                    MxTTheme(darkTheme = false) {
                        CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                            KfvpdksdScreen(vm)
                        }
                    }
                }
                waitForIdle()
                onNode(hasText("Write KFVPDKSD to Rev. 1") and hasClickAction()).assertIsEnabled()
                onNodeWithText("Needs the 0 % run").assertDoesNotExist()
                onNodeWithTag("kfvpdksd-wgdc-warning").assertDoesNotExist()
                onNodeWithTag("kfvpdksd-no-logs").assertDoesNotExist()
                // This definition has no KFVPDKSE and the logs no pssol_w: both are said, and the write stays.
                onNodeWithText("KFVPDKSE is not in this definition").assertExists()
                onNodeWithText("No tip-ins in these logs").assertExists()
                onNodeWithTag("kfvpdksd-cwldrpls").assertDoesNotExist()

                // CWLDRPLS with two of its three bits switches the dynamic map partly off.
                val cwldrpls = TableDefinition(
                    tableName = "CWLDRPLS",
                    tableDescription = "",
                    xAxis = null,
                    yAxis = null,
                    zAxis = axis("z", 1, 0x1F0, "X"),
                )
                cal.updateState { state ->
                    state.copy(tables = state.tables + (cwldrpls to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(6.0)))))
                }
                waitForIdle()
                onNodeWithTag("kfvpdksd-pill-primary").performClick()
                waitForIdle()
                onNodeWithText("CWLDRPLS 6: KFVPDKSD partly off").assertExists()

                // Base-spring only still leaves these rows out, and then nothing is left to calculate from.
                onNodeWithTag("kfvpdksd-filter-wgdc").performClick()
                waitForIdle()
                assertEquals(false, vm.uiState.value.hasResult)
                onNode(hasText("Write KFVPDKSD to Rev. 1") and hasClickAction()).assertIsNotEnabled()
            }
            vm.close()
        } finally {
            scope.close()
            koinApp.close()
        }
    }

    /**
     * Held at 0 % duty, 1.5 / 1.7 / 1.8 at 2000 / 4000 / 6000 rpm; two tip-ins at 2000 rpm with 60 % duty have 1.25
     * within 0.5 s. "Base-spring only" leaves their rows out of the dynamic map and of the "Within" line.
     */
    @Test
    fun `base-spring only keeps tip-ins with duty out of the dynamic map and its line`(@TempDir tmp: Path) {
        val bin = tmp.resolve("me7.bin").toFile().apply { writeBytes(ByteArray(1024)) }
        val dynamic = makeDef("KFVPDKSD", 0x140)
        val steady = makeDef("KFVPDKSE", 0x240)
        val tables = listOf(dynamic to makeMap(), steady to makeMap())
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = tables, tableDefinitions = listOf(dynamic, steady), binFile = bin, mapSource = bin)
        ).apply { assignSlot(CalibrationMapSlot.KFVPDKSD, dynamic to makeMap()) }
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(Draft("c1", 1, 0, bin, Instant.EPOCH)))

        // Each row: time, rpm, plate, pssol_w, pvdks_w, ldtvm.
        val rows = mutableListOf<List<Double>>()
        fun held(at: Double, rpm: Double, boost: Double) = rows.add(listOf(at, rpm, 99.0, boost, boost, 0.0))
        fun tipIn(at: Double) {
            rows.add(listOf(at, 2000.0, 50.0, 900.0, 1000.0, 60.0))
            repeat(8) { i -> rows.add(listOf(at + 0.1 * (i + 1), 2000.0, 50.0, 2500.0, 1000.0 + minOf(i, 5) * 50.0, 60.0)) }
        }
        held(0.0, 2000.0, 1500.0)
        held(10.0, 4000.0, 1700.0)
        held(20.0, 6000.0, 1800.0)
        tipIn(30.0)
        tipIn(40.0)
        val logged = mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to rows.map { it[0] },
            Header.RPM_COLUMN_HEADER to rows.map { it[1] },
            Header.THROTTLE_PLATE_ANGLE_HEADER to rows.map { it[2] },
            Header.REQUESTED_PRESSURE_HEADER to rows.map { it[3] },
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to rows.map { it[4] },
            Header.WASTEGATE_DUTY_CYCLE_HEADER to rows.map { it[5] },
            Header.BAROMETRIC_PRESSURE_HEADER to rows.map { 1000.0 },
        )
        val logs = FakeLogSessionRepository().apply { nextKfvpdksdOutcome = KfvpdksdLogOutcome.Loaded(logged) }
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(Dispatchers.Unconfined), cal, writer, logsFactory = { logs }))
        )
        val ctx = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "kfvpdksd-duty")
        try {
            val vm = scope.get<KfvpdksdViewModel> { parametersOf(ctx) }
            vm.loadLogFiles(listOf(File("duty.csv")), "Rev. 0")
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent {
                    MxTTheme(darkTheme = false) {
                        CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                            KfvpdksdScreen(vm)
                        }
                    }
                }
                waitForIdle()
                // 2000 rpm: 1500 hPa is held, 1250 hPa (250 hPa of boost) is there within the window.
                val holds = vm.uiState.value.boostChartPoints.first().second
                assertEquals(holds / 2, vm.uiState.value.withinChartPoints.first().second, 1e-9)
                onNodeWithText("No tip-ins in these logs").assertDoesNotExist()

                onNodeWithTag("kfvpdksd-filter-wgdc").performClick()
                waitForIdle()
                val state = vm.uiState.value
                assertEquals(state.boostChartPoints, state.withinChartPoints)
                assertEquals(state.steadyMap!!.zAxis.map { it.toList() }, state.outputMap!!.zAxis.map { it.toList() })
                onNodeWithText("No tip-ins in these logs").assertExists()
            }
            vm.close()
        } finally {
            scope.close()
            koinApp.close()
        }
    }

    @Test
    fun `unconfigured map shows not in this definition and Open Setup navigates to Setup`(@TempDir tmp: Path) {
        val bin = tmp.resolve("me7.bin").toFile().apply { writeBytes(ByteArray(256)) }
        val cal = FakeCalibrationRepository(CalibrationState(binFile = bin, mapSource = bin))
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(Draft("c1", 1, 0, bin, Instant.EPOCH)))
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(Dispatchers.Unconfined), cal, writer))
        )
        val ctx = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "kfvpdksd-unconfigured")
        try {
            val vm = scope.get<KfvpdksdViewModel> { parametersOf(ctx) }
            val nav = NavigationState(initialEcuPlatform = EcuPlatform.ME7, initialCustomerOpen = true, initialCarOpen = true)
            nav.openStep(CalibrationStepId.THROTTLE_HANDOFF)

            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent {
                    MxTTheme(darkTheme = false) {
                        CompositionLocalProvider(LocalMxTKoin provides koinApp.koin, LocalNavigationState provides nav) {
                            KfvpdksdScreen(vm)
                        }
                    }
                }
                waitForIdle()
                onNodeWithText("KFVPDKSD is not in this definition").assertExists()
                onNodeWithTag("kfvpdksd-open-setup").performClick()
                waitForIdle()
                assertEquals(CarSection.Setup, nav.carSection)
            }
            vm.close()
        } finally {
            scope.close()
            koinApp.close()
        }
    }

    @Test
    fun `MED9 with no logs says so and gives KFVPDKLD its own reason`(@TempDir tmp: Path) {
        withPublicPage(tmp, EcuPlatform.MED9, med9Bin, med9Xdf, "KFVPDKLD", logs = null) { vm ->
            onNodeWithText("No logs yet").assertExists()
            onNode(hasText("Write KFVPDKLD to Rev. 1") and hasClickAction()).assertIsNotEnabled()
            val refusal = vm.uiState.value.problem.orEmpty()
            assertEquals("KFVPDKLD is read-only on MED9", refusal)
            onNodeWithTag("write-target-reason").assertExists()
            onNodeWithTag("kfvpdksd-smooth-ramp").assertDoesNotExist()
            onNodeWithTag("kfvpdksd-pspvdkug-input").assertDoesNotExist()
        }
    }

    @Test
    fun `MED9 with logs keeps its chart and base-spring filter and shows no ME7 control`(@TempDir tmp: Path) {
        withPublicPage(tmp, EcuPlatform.MED9, med9Bin, med9Xdf, "KFVPDKLD", logs = boostRun) { _ ->
            onNodeWithTag("kfvpdksd-pill-chart").assertExists()
            onNodeWithTag("kfvpdksd-filter-wgdc").assertExists()
            onNodeWithTag("kfvpdksd-smooth-ramp").assertDoesNotExist()
            onNodeWithTag("kfvpdksd-pspvdkug-input").assertDoesNotExist()
        }
    }

    @Test
    fun `ME7 keeps the smooth ramp and the PSPVDKUG field`(@TempDir tmp: Path) {
        val bin = File("binaries/me7/8D0907551M-0002.bin")
        val xdf = File("binaries/me7/8D0907551M-0002.xdf")
        withPublicPage(tmp, EcuPlatform.ME7, bin, xdf, "KFVPDKSD", logs = boostRun) { _ ->
            onNodeWithTag("kfvpdksd-smooth-ramp").assertExists()
            onNodeWithTag("kfvpdksd-pspvdkug-input").assertExists()
        }
    }

    private val med9Bin = File("example/med9/MED9_STOCK.bin")
    private val med9Xdf = File("example/med9/1K090711S.xdf")

    private val boostRun = mapOf(
        Header.TIME_STAMP_COLUMN_HEADER to listOf(0.1, 0.2, 0.3),
        Header.RPM_COLUMN_HEADER to listOf(2000.0, 4000.0, 6000.0),
        Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(99.0, 99.0, 99.0),
        Header.BAROMETRIC_PRESSURE_HEADER to listOf(1000.0, 1000.0, 1000.0),
        Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(1500.0, 2100.0, 2000.0),
        Header.WASTEGATE_DUTY_CYCLE_HEADER to listOf(0.0, 0.0, 0.0),
    )

    /** The Throttle Handoff page on a public BIN and definition, with [table] in the slot and [logs] loaded. */
    private fun withPublicPage(
        tmp: Path,
        family: EcuPlatform,
        source: File,
        xdf: File,
        table: String,
        logs: Map<Header, List<Double>>?,
        check: androidx.compose.ui.test.ComposeUiTest.(KfvpdksdViewModel) -> Unit,
    ) {
        val bin = source.copyTo(tmp.resolve("R1.bin").toFile())
        val defs = xdf.inputStream().use { XdfParser.parseToList(it) }.second
        val tables = bin.inputStream().use { BinParser.parseToList(it, defs) }
        val held = tables.first { it.first.tableName == table || "($table)" in it.first.tableName }
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = tables, tableDefinitions = defs, binFile = bin, mapSource = bin)
        ).apply { assignSlot(CalibrationMapSlot.KFVPDKSD, held) }
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(Draft("car", 1, 0, bin, Instant.EPOCH)))
        val reader = FakeLogSessionRepository().apply { logs?.let { nextKfvpdksdOutcome = KfvpdksdLogOutcome.Loaded(it) } }
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(Dispatchers.Unconfined), cal, writer, logsFactory = { reader }))
        )
        val ctx = CarContext.forPlatform(family)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "throttle-handoff-${family.name}")
        try {
            val vm = scope.get<KfvpdksdViewModel> { parametersOf(ctx) }
            if (logs != null) vm.loadLogFiles(listOf(File("base_run.csv")), "Rev. 0")
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent {
                    MxTTheme(darkTheme = true) {
                        CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                            KfvpdksdScreen(vm)
                        }
                    }
                }
                waitForIdle()
                check(vm)
            }
            vm.close()
        } finally {
            scope.close()
            koinApp.close()
        }
    }

    @Test
    fun `manual PSPVDKUG input (#293) and pre-button unencodable ratio refusal (#294) disable Write in WriteBand`(@TempDir tmp: Path) {
        val bin = tmp.resolve("me7.bin").toFile().apply { writeBytes(ByteArray(512)) }
        val sdDef = makeDef("KFVPDKSD", 0x140)
        val seDef = makeDef("KFVPDKSE", 0x240)
        val map = makeMap()
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(sdDef to map, seDef to map),
                tableDefinitions = listOf(sdDef, seDef),
                binFile = bin,
                mapSource = bin,
            )
        ).apply { assignSlot(CalibrationMapSlot.KFVPDKSD, sdDef to map) }
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(Draft("c1", 1, 0, bin, Instant.EPOCH))).apply {
            encodableRangeResolver = { axis ->
                if (axis.id == "x") 0.0..(65535 * 0.000061) else 0.0..(65535 * 0.000030517578125)
            }
        }
        val goodLog = mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to listOf(0.1, 0.2, 0.3),
            Header.RPM_COLUMN_HEADER to listOf(2000.0, 4000.0, 6000.0),
            Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(99.0, 99.0, 99.0),
            Header.BAROMETRIC_PRESSURE_HEADER to listOf(1000.0, 1000.0, 1000.0),
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(1500.0, 2100.0, 2000.0),
            Header.WASTEGATE_DUTY_CYCLE_HEADER to listOf(0.0, 0.0, 0.0),
        )
        val logs = FakeLogSessionRepository().apply { nextKfvpdksdOutcome = KfvpdksdLogOutcome.Loaded(goodLog) }
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(Dispatchers.Unconfined), cal, writer, logsFactory = { logs }))
        )
        val ctx = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "kfvpdksd-293-294")
        try {
            val vm = scope.get<KfvpdksdViewModel> { parametersOf(ctx) }
            vm.loadLogFiles(listOf(File("base_run.csv")), "Rev. 0")

            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent {
                    MxTTheme(darkTheme = true) {
                        CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                            KfvpdksdScreen(vm)
                        }
                    }
                }
                waitForIdle()

                // Three pills present: Boost Chart, KFVPDKSD, KFVPDKSE
                onNodeWithTag("kfvpdksd-pill-chart").assertExists()
                onNodeWithTag("kfvpdksd-pill-primary").assertExists()
                onNodeWithTag("kfvpdksd-pill-sibling").assertExists()
                onNode(hasText("Write 2 maps to Rev. 1") and hasClickAction()).assertIsEnabled()

                // #293: PSPVDKUG absent from definitions -> input visible; entering 1.0 refuses before Write
                onNodeWithTag("kfvpdksd-pspvdkug-input").performTextReplacement("1.0")
                waitForIdle()
                onNode(hasText("Write KFVPDKSD to Rev. 1") and hasClickAction()).assertIsNotEnabled()
                val reason1 = onNodeWithTag("write-target-reason").fetchSemanticsNode()
                    .config[SemanticsProperties.Text].joinToString("") { it.text }
                assertTrue("1.0" in reason1, "WriteBand reason must reject PSPVDKUG=1.0: '$reason1'")

                // Valid manual PSPVDKUG 0.90 re-enables Write
                onNodeWithTag("kfvpdksd-pspvdkug-input").performTextReplacement("0.90")
                waitForIdle()
                onNode(hasText("Write 2 maps to Rev. 1") and hasClickAction()).assertIsEnabled()

                // #294: Switch to KFVPDKSD pill and edit calculated map to an unencodable cell value 99.0 -> caught before button!
                onNodeWithTag("kfvpdksd-pill-primary").performClick()
                waitForIdle()
                vm.editCalculatedMap(Map3d(vm.uiState.value.outputMap!!).also { it.zAxis[0][0] = 99.0 })
                waitForIdle()
                onNodeWithTag("kfvpdksd-reset").assertExists()
                onNode(hasText("Write 2 maps to Rev. 1") and hasClickAction()).assertIsNotEnabled()
                val reason294 = onNodeWithTag("write-target-reason").fetchSemanticsNode()
                    .config[SemanticsProperties.Text].joinToString("") { it.text }
                assertTrue("99" in reason294 && "storable range" in reason294, "Expected #294 refusal before button: '$reason294'")

                // Reset restores valid calculated map and re-enables Write
                onNodeWithTag("kfvpdksd-reset").performClick()
                waitForIdle()
                onNode(hasText("Write 2 maps to Rev. 1") and hasClickAction()).assertIsEnabled()
            }
            vm.close()
        } finally {
            scope.close()
            koinApp.close()
        }
    }

    /** #294: the check before the button is the writer's batch, the KFVPDKSE rewritten with the shared axis included. */
    @Test
    fun `a refusal of the shared-axis sibling disables Write before the button`(@TempDir tmp: Path) {
        val bin = tmp.resolve("me7.bin").toFile().apply { writeBytes(ByteArray(512)) }
        val sdDef = makeDef("KFVPDKSD", 0x140)
        val seDef = makeDef("KFVPDKSE", 0x240)
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(sdDef to makeMap(), seDef to makeMap()),
                tableDefinitions = listOf(sdDef, seDef),
                binFile = bin,
                mapSource = bin,
            )
        ).apply { assignSlot(CalibrationMapSlot.KFVPDKSD, sdDef to makeMap()) }
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(Draft("c1", 1, 0, bin, Instant.EPOCH))).apply {
            encodableRangeResolver = { 0.0..3.99 }
            failingTableNames += "KFVPDKSE"
        }
        val log = mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to listOf(0.1, 0.2, 0.3),
            Header.RPM_COLUMN_HEADER to listOf(2000.0, 4000.0, 6000.0),
            Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(99.0, 99.0, 99.0),
            Header.BAROMETRIC_PRESSURE_HEADER to listOf(1000.0, 1000.0, 1000.0),
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(1500.0, 2100.0, 2000.0),
        )
        val logs = FakeLogSessionRepository().apply { nextKfvpdksdOutcome = KfvpdksdLogOutcome.Loaded(log) }
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(Dispatchers.Unconfined), cal, writer, logsFactory = { logs }))
        )
        val ctx = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "kfvpdksd-294-sibling")
        try {
            val vm = scope.get<KfvpdksdViewModel> { parametersOf(ctx) }
            vm.loadLogFiles(listOf(File("base_run.csv")), "Rev. 0")

            val state = vm.uiState.value
            assertEquals("Out of range on KFVPDKSE", state.writeBlockedReason)
            assertEquals(false, state.canWrite)
            vm.requestWrite()
            assertEquals(null, vm.uiState.value.pendingWrite)
            // A batch validation failure can mention a table whose name includes the legacy KP phrase.
            writer.failingTableNames.clear()
            val writerRefusal = "Refusing to write 'guessing its layout': tables partly overlap."
            writer.failBatchWith = IllegalArgumentException(writerRefusal)
            vm.loadLogFiles(listOf(File("base_run.csv")), "Rev. 0")
            assertEquals(writerRefusal, vm.uiState.value.writeBlockedReason)
            assertEquals(false, vm.uiState.value.canWrite)
            vm.close()
        } finally {
            scope.close()
            koinApp.close()
        }
    }
}
