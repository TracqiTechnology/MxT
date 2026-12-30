package ui.screens.med17

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import data.adapter.FileBinWriteGateway
import data.contract.Med17LogFileContract.Header
import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.StoredLog
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.CarContext
import data.project.Revision
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.CarScopeOwner
import di.FakeAppProjectRepository
import di.FakeCalibrationRepository
import di.FakeCarLogLibraryRepository
import di.FakeLogSessionRepository
import di.LocalMxTKoin
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.FuelTrimLogOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import replay.showView
import support.nodeText
import support.runDesktopComposeUiTest
import ui.components.tq.ScreenGround
import ui.screens.fueltrim.FuelTrimScreen
import ui.screens.fueltrim.FuelTrimViewModel
import ui.screens.lambdatarget.LambdaTargetScreen
import ui.screens.lambdatarget.LambdaTargetViewModel
import ui.screens.torquetiming.TorqueTimingPill
import ui.screens.torquetiming.TorqueTimingScreen
import ui.screens.torquetiming.TorqueTimingViewModel
import ui.theme.MxTTheme
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import javax.imageio.ImageIO
import kotlin.test.assertEquals

/** Paired DS1 tables without either blend curve, with real writes to a synthetic draft. */
@OptIn(ExperimentalTestApi::class)
class Med17FuelRowsPageTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `Fuel Trim previews and writes only the fuel of an endpoint log`() {
        trimPage(0, expectedGas = 110, expectedEth = 100)
        trimPage(100, expectedGas = 100, expectedEth = 110)
    }

    @Test
    fun `Fuel Trim explains mixed rows once and clears the warning with a logged blend`() =
        trimPage(40, expectedGas = 110, expectedEth = 110, checkWarning = true)

    @Test
    fun `Knock displays and writes only the fuel of an endpoint log`() {
        knockPage(0, expectedGas = 12, expectedEth = 15)
        knockPage(100, expectedGas = 15, expectedEth = 12)
    }

    @Test
    fun `Knock keeps both mixed overlays and clears the warning with a logged blend`() =
        knockPage(40, expectedGas = 12, expectedEth = 12, checkWarning = true)

    @Test
    fun `Lambda Target warns for selected mixed dots and updates when the definition supplies a curve`() {
        fun lambda(bank: String, sw: Int, address: Int) =
            definition("Lambda tgt $bank $sw", "KFLBTS $bank $sw rl_w(%) vs nmot_w(1/min)", "lambda", address) to
                Map3d(arrayOf(50.0, 100.0), arrayOf(2000.0, 4000.0), Array(2) { Array(2) { 0.82 } })
        val maps = listOf(lambda("Gasoline", 0, GAS_ADDR), lambda("Ethanol", 1, ETH_ADDR))
        Bed(maps, stockCount = 82).use { bed ->
            val vm = bed.scope.get<LambdaTargetViewModel> { parametersOf(bed.context) }
            val log = dir.resolve("lambda.csv").apply {
                writeText(
                    "Time(s),Speed(nmot_w),Throttle(wdkba),Lambda(lamsoni_w),Switch(mapswitch),Ethanol(ethanolpercent)\n" +
                        "0.0,3000,95,0.80,0,40\n" +
                        "0.1,3500,95,0.78,1,100\n",
                )
            }
            bed.setLog(log, listOf("nmot_w", "wdkba", "lamsoni_w", "mapswitch", "ethanolpercent"))
            runDesktopComposeUiTest(width = WIDTH, height = HEIGHT) {
                val dark = mutableStateOf(true)
                setContent {
                    CompositionLocalProvider(LocalMxTKoin provides bed.koin.koin) {
                        MxTTheme(darkTheme = dark.value) {
                            ScreenGround { LambdaTargetScreen(viewModel = vm) }
                        }
                    }
                }
                waitForIdle()
                assertEquals(listOf(3000.0 to 0.80), vm.uiState.value.loggedDots)
                assertWarning(TRIM_WARNING)
                saveThemes("lambda-target-mixed", dark)

                runOnIdle { vm.selectSwitch(1) }
                onNodeWithText(TRIM_WARNING).assertDoesNotExist()
                runOnIdle { vm.selectSwitch(0) }
                assertWarning(TRIM_WARNING)
                val curve = fakeTableDef("Ethanol % to fuel blend", rows = 1, cols = 2, zAddress = 0xa0) to
                    Map3d(arrayOf(0.0, 100.0), emptyArray(), arrayOf(arrayOf(0.0, 100.0)))
                runOnIdle {
                    bed.cal.updateState { it.copy(tables = it.tables + curve, tableDefinitions = it.tableDefinitions + curve.first) }
                }
                onNodeWithText(TRIM_WARNING).assertDoesNotExist()
                assertEquals(listOf(3000.0 to 0.80), vm.uiState.value.loggedDots)
            }
        }
    }

    private fun trimPage(ethanol: Int, expectedGas: Int, expectedEth: Int, checkWarning: Boolean = false) {
        val gas = trim("Gasoline", GAS_ADDR)
        val eth = trim("Ethanol", ETH_ADDR)
        val maxLoad = fakeTableDef("KFMIOP", rows = 1, cols = 1, zAddress = 0x80) to
            Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(100.0)))
        Bed(listOf(gas, eth, maxLoad), stockCount = 100).use { bed ->
            bed.cal.assignSlot(CalibrationMapSlot.RKW, gas)
            bed.cal.assignSlot(CalibrationMapSlot.KFMIOP, maxLoad)
            val vm = bed.scope.get<FuelTrimViewModel> { parametersOf(bed.context) }
            runDesktopComposeUiTest(width = WIDTH, height = HEIGHT) {
                val dark = mutableStateOf(true)
                setContent {
                    CompositionLocalProvider(LocalMxTKoin provides bed.koin.koin) {
                        MxTTheme(darkTheme = dark.value) {
                            ScreenGround { FuelTrimScreen(viewModel = vm) }
                        }
                    }
                }

                fun load(content: Int?, blend: Int? = null, fuelCut: Boolean = false) {
                    val count = 12
                    val data = buildMap {
                        put(Header.TIME_STAMP_COLUMN_HEADER, List(count) { it * 0.1 })
                        put(Header.RPM_COLUMN_HEADER, List(count) { 4000.0 })
                        put(Header.ENGINE_LOAD_HEADER, List(count) { 100.0 })
                        put(Header.STFT_COLUMN_HEADER, List(count) { 1.10 })
                        put(Header.LTFT_COLUMN_HEADER, List(count) { 1.0 })
                        put(Header.MAP_SWITCH_HEADER, List(count) { 0.0 })
                        if (fuelCut) put(Header.FUEL_CUT_HEADER, List(count) { 1.0 })
                        content?.let { value -> put(Header.ETHANOL_CONTENT_HEADER, List(count) { value.toDouble() }) }
                        blend?.let { value -> put(Header.FUEL_BLEND_HEADER, List(count) { value.toDouble() }) }
                    }
                    val signals = data.keys.map { it.defaultHeader }
                    val file = dir.resolve("trim-$content-$blend-$fuelCut.csv").apply {
                        writeText(buildString {
                            appendLine(signals.joinToString(","))
                            repeat(count) { row -> appendLine(data.values.joinToString(",") { it[row].toString() }) }
                        })
                    }
                    bed.logs.nextFuelTrimOutcome = FuelTrimLogOutcome.Loaded(data, 1, emptyList())
                    bed.setLog(file, signals)
                    waitForIdle()
                }

                waitForIdle()
                load(ethanol)
                showView("draft")
                if (checkWarning) {
                    assertWarning(TRIM_WARNING)
                    saveThemes("fuel-trim-mixed", dark)
                }
                assertEquals(expectedGas, trimPreviewCount())
                runOnIdle { bed.cal.assignSlot(CalibrationMapSlot.RKW, eth) }
                assertEquals(expectedEth, trimPreviewCount())

                val tables = if (checkWarning) "2 tables" else "1 table"
                onNode(hasText("Write $tables to Rev. 1") and hasClickAction()).performClick()
                waitForIdle()
                bed.assertDraft(expectedGas, expectedEth)

                if (checkWarning) {
                    load(40, blend = 100)
                    onNodeWithText(TRIM_WARNING).assertDoesNotExist()
                    load(40, fuelCut = true)
                    onNodeWithText(TRIM_WARNING).assertDoesNotExist()
                    load(null)
                    onNodeWithText(TRIM_WARNING).assertDoesNotExist()
                } else {
                    onNodeWithText(TRIM_WARNING).assertDoesNotExist()
                }
            }
            vm.close()
        }
    }

    private fun knockPage(ethanol: Int, expectedGas: Int, expectedEth: Int, checkWarning: Boolean = false) {
        val gas = ignition("Gasoline", GAS_ADDR)
        val eth = ignition("Ethanol", ETH_ADDR)
        val maxLoad = fakeTableDef("KFMIOP", rows = 1, cols = 1, zAddress = 0x80) to
            Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(100.0)))
        Bed(listOf(gas, eth, maxLoad), stockCount = 15).use { bed ->
            bed.cal.assignSlot(CalibrationMapSlot.KFZW, gas)
            bed.cal.assignSlot(CalibrationMapSlot.KFMIOP, maxLoad)
            bed.cal.replaceAllKfzwSwitchMaps(listOf(gas.first, eth.first))
            fun load(content: Int?, blend: Int? = null, load: Double = 100.0) {
                val contentHeader = if (content == null) "" else ",Ethanol(ethanolpercent)(%)"
                val blendHeader = if (blend == null) "" else ",Ignition Blend(blendignition)(%)"
                val contentCell = content?.let { ",$it" }.orEmpty()
                val blendCell = blend?.let { ",$it" }.orEmpty()
                val log = dir.resolve("knock-${content}-${blend}-${load}.csv").apply {
                    writeText(
                        "Time(s),Engine speed(nmot_w)(1/min),Load(rl_w)(%),Knock(wkrv_0)(deg),Switch(mapswitch)(-)$contentHeader$blendHeader\n" +
                            (0 until 10).joinToString("") { "${it / 10.0},4000,$load,-3,0$contentCell$blendCell\n" },
                    )
                }
                val signals = listOf("nmot_w", "rl_w", "wkrv_0", "mapswitch") +
                    listOfNotNull("ethanolpercent".takeIf { content != null }, "blendignition".takeIf { blend != null })
                bed.setLog(log, signals)
            }
            load(ethanol)
            val vm = bed.scope.get<TorqueTimingViewModel> { parametersOf(bed.context) }
            runDesktopComposeUiTest(width = WIDTH, height = HEIGHT) {
                val dark = mutableStateOf(true)
                setContent {
                    CompositionLocalProvider(LocalMxTKoin provides bed.koin.koin) {
                        MxTTheme(darkTheme = dark.value) {
                            ScreenGround { TorqueTimingScreen(navState = null, viewModel = vm, initialPill = TorqueTimingPill.KNOCK) }
                        }
                    }
                }
                onNodeWithTag("kfzw-knock-margin-1x").performClick()
                waitUntil(timeoutMillis = 10_000) { vm.uiState.value.kfzwState.knockIsRead }
                val expected = listOfNotNull(
                    "KFZW Gasoline 0".takeIf { expectedGas != 15 },
                    "KFZW Ethanol 0".takeIf { expectedEth != 15 },
                )
                assertEquals(expected, vm.uiState.value.knockSummary.grids.flatMap { it.maps })
                val grid = expected.first().lowercase().replace(' ', '-')
                onNodeWithTag("$grid-knock-maps").assertTextEquals(expected.joinToString(" · "))
                assertEquals(3.0, nodeText("$grid-knock-grid-cell-1-1").toDouble(), 1e-9)
                if (checkWarning) {
                    assertWarning(KNOCK_WARNING)
                    saveThemes("knock-mixed", dark)
                }

                runOnIdle { vm.requestWrite(bed.target) }
                onNodeWithTag("write-confirm-yes").performClick()
                waitForIdle()
                bed.assertDraft(expectedGas, expectedEth)

                if (checkWarning) {
                    runOnIdle { load(40, blend = 100) }
                    onNodeWithText(KNOCK_WARNING).assertDoesNotExist()
                    onNodeWithTag("kfzw-ethanol-0-knock-maps").assertTextEquals("KFZW Ethanol 0")
                    runOnIdle { load(40, load = 30.0) }
                    onNodeWithText(KNOCK_WARNING).assertDoesNotExist()
                    runOnIdle { load(null) }
                    onNodeWithText(KNOCK_WARNING).assertDoesNotExist()
                    runOnIdle { load(40) }
                    assertWarning(KNOCK_WARNING)

                    val curve = fakeTableDef("Ethanol % to ignition blend", rows = 1, cols = 2, zAddress = 0xa0) to
                        Map3d(arrayOf(0.0, 100.0), emptyArray(), arrayOf(arrayOf(0.0, 100.0)))
                    runOnIdle {
                        bed.cal.updateState { it.copy(tables = it.tables + curve, tableDefinitions = it.tableDefinitions + curve.first) }
                    }
                    waitUntil(timeoutMillis = 10_000) { vm.uiState.value.kfzwState.knockIsRead }
                    onNodeWithText(KNOCK_WARNING).assertDoesNotExist()
                    assertEquals(2, vm.uiState.value.knockSummary.grids.sumOf { it.maps.size })
                } else {
                    onNodeWithText(KNOCK_WARNING).assertDoesNotExist()
                }
            }
        }
    }

    private fun ComposeUiTest.trimPreviewCount(): Int =
        kotlin.math.round(nodeText("fuel-trim-grid-cell-1-1").toDouble() * 100.0).toInt()

    private fun ComposeUiTest.assertWarning(warning: String) {
        onAllNodesWithText(warning).assertCountEquals(1)
        onNodeWithText(warning).assertIsDisplayed()
    }

    private fun ComposeUiTest.saveThemes(page: String, dark: MutableState<Boolean>) {
        val output = File("build/reports/med17-fuel-rows").apply { mkdirs() }
        for (theme in listOf("dark", "light")) {
            runOnIdle { dark.value = theme == "dark" }
            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", output.resolve("$page-${WIDTH}x$HEIGHT-$theme.png"))
        }
        runOnIdle { dark.value = true }
    }

    private fun trim(bank: String, address: Int): Pair<TableDefinition, Map3d> {
        val def = definition("Rel fuel mass fac inj type corr HO1 $bank 0", "InjSys_RelMCorHom1_MAP $bank 0", "factor", address)
        return def.copy(zAxis = def.zAxis.copy(equation = "0.01 * X")) to
            Map3d(arrayOf(50.0, 100.0), arrayOf(2000.0, 4000.0), Array(2) { Array(2) { 1.0 } })
    }

    private fun ignition(bank: String, address: Int): Pair<TableDefinition, Map3d> {
        val name = "Ignition GDI ex cam control/std valve lift (MAIN) $bank 0"
        return definition(name, name, "deg", address) to
            Map3d(arrayOf(50.0, 100.0), arrayOf(2000.0, 4000.0), Array(2) { Array(2) { 15.0 } })
    }

    private fun definition(name: String, description: String, unit: String, address: Int) =
        fakeTableDef(name, description, unit, rows = 2, cols = 2, xAddress = 0x10, yAddress = 0x20, zAddress = address, xUnit = "%")

    private inner class Bed(tables: List<Pair<TableDefinition, Map3d>>, private val stockCount: Int) : AutoCloseable {
        private val parent = dir.resolve("parent.bin").apply {
            val buffer = ByteBuffer.allocate(0x100).order(ByteOrder.LITTLE_ENDIAN)
            buffer.putShort(0x10, 50).putShort(0x12, 100)
            buffer.putShort(0x20, 2000).putShort(0x22, 4000)
            buffer.putShort(0x80, 100)
            for (base in listOf(GAS_ADDR, ETH_ADDR)) {
                repeat(4) { buffer.putShort(base + 2 * it, stockCount.toShort()) }
            }
            writeBytes(buffer.array())
        }
        private val bin = parent.copyTo(dir.resolve("draft.bin"), overwrite = true)
        val target: WriteTarget = WriteTarget.ToDraft(Draft(CAR, 1, 0, bin, Instant.EPOCH))
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = tables, tableDefinitions = tables.map { it.first }, binFile = bin, mapSource = bin),
        ).apply {
            revisionBins[CAR to 0] = parent
            binTables[parent] = tables
        }
        val logs = FakeLogSessionRepository()
        private val library = FakeCarLogLibraryRepository()

        fun setLog(file: File, signals: List<String>) {
            library.putLogs(CAR, 0, listOf(
                StoredLog(CAR, 0, file, LogOrigin.IMPORTED, file.name, null, file.name, LogFacts(LogKind.DS1_CSV, signals = signals)),
            ))
        }

        private val car = Car(
            CAR, "customer", "Synthetic", EcuPlatform.MED17, createdAt = "2026-01-01T00:00:00Z",
            revisions = listOf(Revision(0, "Stock", binFileName = parent.name, sourceFileName = parent.name, createdAt = "2026-01-01T00:00:00Z")),
        )
        private val writer = FileBinWriteGateway(MutableStateFlow(target), knownDefinitionsProvider = { tables.map { it.first } })
        val koin = MxTKoin.createApplication(listOf(
            fakeMxTModule(
                dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
                calibration = cal, logsFactory = { logs },
                projects = FakeAppProjectRepository(car), logLibrary = library,
            ),
            module {
                single<BinWriteGateway> { writer }
                scope<CarScopeOwner> { scoped<BinWriteGateway> { writer } }
            },
        ))
        val context = CarContext.forPlatform(EcuPlatform.MED17)
        val scope = MxTKoin.openCarScope(koin.koin, context, "fuel-rows-page").first

        fun assertDraft(gas: Int, eth: Int) {
            val expected = ByteBuffer.wrap(parent.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            expected.putShort(GAS_ADDR + 6, gas.toShort()).putShort(ETH_ADDR + 6, eth.toShort())
            kotlin.test.assertContentEquals(expected.array(), bin.readBytes())
        }

        override fun close() {
            scope.close()
            koin.close()
        }
    }

    companion object {
        private const val CAR = "fuel-rows"
        private const val GAS_ADDR = 0x40
        private const val ETH_ADDR = 0x60
        private const val WIDTH = 1440
        private const val HEIGHT = 900
        private const val TRIM_WARNING = "Fuel blend curve is not in this definition: mixed rows count for both fuels"
        private const val KNOCK_WARNING = "Ignition blend curve is not in this definition: mixed rows count for both fuels"
    }
}
