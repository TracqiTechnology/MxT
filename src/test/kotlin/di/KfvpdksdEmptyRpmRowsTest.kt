package di

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.CarContext
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.KfvpdksdLogOutcome
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.runSkikoComposeUiTest
import ui.components.ChartSeriesKey
import ui.screens.kfvpdksd.KfvpdksdScreen
import ui.screens.kfvpdksd.KfvpdksdViewModel
import ui.theme.MxTTheme
import ui.theme.TqDarkColors
import java.io.File
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An rpm row of KFVPDKSD the logs never reached at full throttle has no boost: the chart leaves a gap there and
 * the table a blank cell. A boost of 0 there would be a reading nobody logged.
 */
@OptIn(ExperimentalTestApi::class)
class KfvpdksdEmptyRpmRowsTest {

    private fun axis(id: String, count: Int, address: Int, equation: String, rows: Int = 1, columns: Int = count) =
        AxisDefinition(
            id = id, type = 0, address = address, indexCount = count, sizeBits = 16, rowCount = rows,
            columnCount = columns, unit = "", equation = equation, varId = "X", axisValues = emptyList()
        )

    /** Full throttle at 2000, 3000 and 5000 rpm; 4000 only at part throttle and 6000 not at all. */
    private val log = mapOf(
        Header.TIME_STAMP_COLUMN_HEADER to listOf(0.1, 0.2, 0.3, 0.4),
        Header.RPM_COLUMN_HEADER to listOf(2000.0, 3000.0, 4000.0, 5000.0),
        Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(99.0, 99.0, 40.0, 99.0),
        Header.BAROMETRIC_PRESSURE_HEADER to listOf(1000.0, 1000.0, 1000.0, 1000.0),
        Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(1500.0, 1800.0, 1100.0, 2200.0),
    )

    /** Runs of neighbouring columns of the chart that hold the series' colour, as first..last. */
    private fun drawnColumns(image: java.awt.image.BufferedImage, color: Int): List<IntRange> {
        fun near(a: Int, b: Int) = (0..16 step 8).all { abs((a shr it and 0xFF) - (b shr it and 0xFF)) <= 40 }
        val columns = (0 until image.width).filter { x -> (0 until image.height).any { near(image.getRGB(x, it), color) } }
        return columns.fold(emptyList()) { runs, x ->
            if (runs.lastOrNull()?.last == x - 1) runs.dropLast(1).plusElement(runs.last().first..x) else runs.plusElement(x..x)
        }
    }

    @Test
    fun `an rpm row without full-throttle samples is a gap in the boost chart and a blank cell in its table`(
        @TempDir tempDir: Path
    ) {
        val bin = tempDir.resolve("me7.bin").toFile().apply { writeBytes(ByteArray(256)) }
        val definition = TableDefinition(
            tableName = "KFVPDKSD",
            tableDescription = "Pressure ratio",
            xAxis = axis("x", 4, 0x10, "X*0.000030517578125"),
            yAxis = axis("y", 5, 0x20, "X*40"),
            zAxis = axis("z", 20, 0x40, "X*0.000030517578125", rows = 5, columns = 4),
        )
        val map = Map3d(
            arrayOf(0.95, 1.0, 1.05, 1.15),
            arrayOf(2000.0, 3000.0, 4000.0, 5000.0, 6000.0),
            Array(5) { arrayOf(0.95, 0.95, 1.0, 1.0) },
        )
        val calibration = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(definition to map), tableDefinitions = listOf(definition), binFile = bin, mapSource = bin
            )
        ).apply { assignSlot(CalibrationMapSlot.KFVPDKSD, definition to map) }
        val logs = FakeLogSessionRepository().apply { nextKfvpdksdOutcome = KfvpdksdLogOutcome.Loaded(log) }
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
                    calibration = calibration,
                    logsFactory = { logs },
                )
            )
        )
        val context = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, context, "kfvpdksd-gaps")
        try {
            val vm = scope.get<KfvpdksdViewModel> { parametersOf(context) }
            vm.loadLogFiles(listOf(File("wot.csv")), "R1")

            runSkikoComposeUiTest(size = Size(1200f, 1000f)) {
                setContent {
                    MxTTheme(darkTheme = true) {
                        CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) { KfvpdksdScreen(vm) }
                    }
                }
                waitForIdle()
                val chart = onNode(SemanticsMatcher.keyIsDefined(ChartSeriesKey), useUnmergedTree = true)

                // (pvdks - pus) x 0.0145038 psi per mbar: 500, 800 and 1200 mbar.
                val series = chart.fetchSemanticsNode().config[ChartSeriesKey]
                assertEquals(listOf("Holds", "Within 0.5 s"), series.map { it.name })
                // No pssol_w, so no tip-in: "Within" lies on "Holds".
                assertEquals(series[0].points.toString(), series[1].points.toString())
                val points = series[0].points
                assertEquals(
                    listOf(2000 to "7.25", 3000 to "11.60", 4000 to "NaN", 5000 to "17.40", 6000 to "NaN"),
                    points.map { (rpm, psi) -> rpm.toInt() to "%.2f".format(java.util.Locale.ROOT, psi) },
                    "boost per rpm row",
                )

                val cells = (0..4).map { column ->
                    val texts = onNodeWithTag("map-cell-0-$column", useUnmergedTree = true).fetchSemanticsNode()
                        .children.flatMap { it.config.getOrElse(SemanticsProperties.Text) { emptyList() } }
                    texts.joinToString("") { it.text }
                }
                assertEquals(listOf("7.25", "11.6", "", "17.4", ""), cells, "the table under the chart")

                val image = chart.captureToImage().toAwtImage()
                // "Within" lies on "Holds" and is drawn over it; the legend above the plot is left out.
                val legendBottom = onNodeWithText("Holds", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.bottom
                val top = (legendBottom - chart.fetchSemanticsNode().boundsInRoot.top).toInt() + 1
                val drawn = drawnColumns(image.getSubimage(0, top, image.width, image.height - top), TqDarkColors.blue.toArgb())
                assertEquals(2, drawn.size, "a line from 2000 to 3000 rpm and a point at 5000, nothing between: $drawn")
                val (line, point) = drawn
                assertTrue(line.last - line.first > 100, "2000 and 3000 rpm stay joined: $line")
                assertTrue(point.last - point.first < 12, "5000 rpm is a point of its own: $point")
                // The rpm axis still reaches 6000, so that row's gap shows too: 5000 rpm is 3/4 of the way along it.
                assertTrue(image.width - point.last > image.width / 6, "room for 6000 rpm right of $point in ${image.width}")
            }
            vm.close()
        } finally {
            scope.close()
            koinApp.close()
        }
    }

    @Test
    fun `MED9 KFVPDKLD boost chart bins full-throttle samples along the X-axis RPM breakpoints`(@TempDir tempDir: Path) {
        val srcBin = File("example/med9/MED9_STOCK.bin")
        val srcXdf = File("example/med9/1K090711S.xdf")
        assertTrue(srcBin.exists(), "MED9 BIN missing: ${srcBin.path}")
        assertTrue(srcXdf.exists(), "MED9 XDF missing: ${srcXdf.path}")
        val bin = srcBin.copyTo(tempDir.resolve("med9.bin").toFile(), overwrite = true)
        val xdf = srcXdf.copyTo(tempDir.resolve("med9.xdf").toFile(), overwrite = true)

        val defs = xdf.inputStream().use { XdfParser.parseToList(it) }.second
        val tables = bin.inputStream().use { BinParser.parseToList(it, defs) }
        val kfvpdkld = tables.first { it.first.tableName.contains("KFVPDKLD", ignoreCase = true) }

        val med9Log = mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to listOf(0.1, 0.2, 0.3),
            Header.RPM_COLUMN_HEADER to listOf(2000.0, 3000.0, 6000.0),
            Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(99.0, 99.0, 99.0),
            Header.BAROMETRIC_PRESSURE_HEADER to listOf(1000.0, 1000.0, 1000.0),
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(1500.0, 2000.0, 2400.0),
        )
        val calibration = FakeCalibrationRepository(
            CalibrationState(
                tables = tables, tableDefinitions = defs, binFile = bin, mapSource = bin, xdfSource = xdf
            )
        ).apply { assignSlot(CalibrationMapSlot.KFVPDKSD, kfvpdkld) }
        val logs = FakeLogSessionRepository().apply { nextKfvpdksdOutcome = KfvpdksdLogOutcome.Loaded(med9Log) }
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
                    calibration = calibration,
                    logsFactory = { logs },
                )
            )
        )
        val context = CarContext.forPlatform(EcuPlatform.MED9)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, context, "med9-kfvpdkld")
        try {
            val vm = scope.get<KfvpdksdViewModel> { parametersOf(context) }
            vm.loadLogFiles(listOf(File("med9_wot.csv")), "R1")

            // Hand-verified X-axis RPM breakpoints from MED9_STOCK.bin @ 0x1CE696 (* 40):
            val expectedRpms = listOf(720, 760, 800, 920, 1000, 1320, 1520, 2000, 3000, 6000)
            val points = vm.uiState.value.boostChartPoints
            assertEquals(expectedRpms, points.map { it.first.toInt() }, "MED9 KFVPDKLD must plot against X-axis RPMs")
            // 500, 1000, and 1400 mbar above baro -> 7.25, 14.50, 20.31 psi at indices 7, 8, 9
            assertEquals("7.25", "%.2f".format(java.util.Locale.ROOT, points[7].second))
            assertEquals("14.50", "%.2f".format(java.util.Locale.ROOT, points[8].second))
            assertEquals("20.31", "%.2f".format(java.util.Locale.ROOT, points[9].second))
            assertTrue(points[0].second.isNaN(), "Unsampled 720 rpm bin must remain NaN")

            // Verify KfvpdksdScreen renders the 10-column boost table under the chart without throwing
            runSkikoComposeUiTest(size = Size(1200f, 1000f)) {
                setContent {
                    MxTTheme(darkTheme = true) {
                        CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) { KfvpdksdScreen(vm) }
                    }
                }
                waitForIdle()
                val cell9 = onNodeWithTag("map-cell-0-9", useUnmergedTree = true).fetchSemanticsNode()
                    .children.flatMap { it.config.getOrElse(SemanticsProperties.Text) { emptyList() } }
                    .joinToString("") { it.text }
                assertEquals("20.31", cell9)
            }
            vm.close()
        } finally {
            scope.close()
            koinApp.close()
        }
    }
}
