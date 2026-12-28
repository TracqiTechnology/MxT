package domain.model.logplotter

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.StoredLog
import data.model.EcuPlatform
import data.project.Car
import di.FakeLogPlotterRepository
import di.LocalMxTKoin
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.runSkikoComposeUiTest
import ui.components.FileChooser
import ui.components.LocalFileChooser
import ui.components.MultiPaneTraceCountKey
import ui.screens.plotter.LogPlotterScreen
import ui.screens.plotter.PlotMode
import ui.screens.plotter.buildUnifiedAggregatePlotPanes
import ui.screens.plotter.buildUnifiedPlotPanes
import ui.theme.MxTTheme
import java.io.File
import java.util.Locale
import kotlin.math.abs

@OptIn(ExperimentalTestApi::class)
class DynoAccelerationTest {

    private val gravityMs2 = 9.80665

    // Independent hand-derived constant for B5 S4 default 3rd gear:
    // totalRatio = 1.231 * 4.111 = 5.060641; tire = 225/45R17 -> dia = 634.3 mm -> circ = 1.992712 m.
    // At d(RPM)/dt = 600 RPM/s -> dv/dt = (600 / (60 * 5.060641)) * 1.992712 = 3.93767 m/s^2 = 0.40153 g.
    private val expectedB5S4G3AccelGAt600RpmPerSec = 0.4015

    /**
     * Writes a 20 Hz WOT pull CSV with smooth 16-bit RPM (so AUTO_GEAR_OR_VSS uses RPM+gearing for
     * power/torque) and an independently controlled logged VSS velocity ramp (constant acceleration
     * [vssAccelG] g) so tests can unambiguously distinguish VSS-derived acceleration from RPM+gearing.
     */
    private fun writeDivergentRpmAndVssPullCsv(
        dir: File,
        name: String,
        vssAccelG: Double?,
        rpmRatePerSec: Double = 600.0,
        blankVssIndices: Set<Int> = emptySet(),
        zeroVssIndices: Set<Int> = emptySet(),
        unevenTimestamps: Boolean = false,
    ): File = File(dir, name).apply {
        val v0Ms = 20.0 // 72 km/h
        writeText(
            buildString {
                if (vssAccelG != null) {
                    appendLine("TIME,nmot_w,wdkba,pvdks_w,plsol,ldtvm,zwout,dwkrz_1,vfil_w")
                } else {
                    appendLine("TIME,nmot_w,wdkba,pvdks_w,plsol,ldtvm,zwout,dwkrz_1")
                }
                var t = 0.0
                for (i in 0 until 80) {
                    if (i > 0) {
                        // Uneven timestamps (0.03s / 0.07s alternating) exercise non-0.5 linear interpolation frac
                        t += if (unevenTimestamps) (if (i % 2 == 0) 0.07 else 0.03) else 0.05
                    }
                    // Smooth 16-bit RPM ramp (non-coarse: not 40-RPM quantized)
                    val rpm = 2500.0 + rpmRatePerSec * t
                    val rowPrefix = String.format(
                        Locale.ROOT,
                        "%.3f,%.2f,100.0,2100.0,2100.0,75.0,12.0,0.0",
                        t, rpm
                    )
                    if (vssAccelG != null) {
                        val vKmh = when {
                            i in blankVssIndices -> ""
                            i in zeroVssIndices -> "0.0"
                            else -> {
                                val vMs = v0Ms + (vssAccelG * gravityMs2) * t
                                String.format(Locale.ROOT, "%.3f", vMs * 3.6)
                            }
                        }
                        appendLine("$rowPrefix,$vKmh")
                    } else {
                        appendLine(rowPrefix)
                    }
                }
            }
        )
    }

    @Test
    fun `accelG derives from logged VSS under Auto while power stays on RPM+gearing, and respects explicit RPM_AND_GEARING override`(@TempDir dir: File) {
        // Divergent VSS (0.55 g) vs B5 S4 3rd-gear RPM ramp (0.4015 g) cleanly separates the two velocity sources.
        val targetVssG = 0.55
        val csv = writeDivergentRpmAndVssPullCsv(dir, "smooth_rpm_vss_pull.csv", vssAccelG = targetVssG, rpmRatePerSec = 600.0)
        val table = UniversalLogLoader.load(csv, id = "t1", label = csv.name, revision = 0)
        val autoProfile = VehicleDynoProfile.B5_S4.copy(
            speedSource = DynoSpeedSource.AUTO_GEAR_OR_VSS,
            smoothingLevel = 2,
        )
        val gearingProfile = autoProfile.copy(speedSource = DynoSpeedSource.RPM_AND_GEARING)
        val vssProfile = autoProfile.copy(speedSource = DynoSpeedSource.LOGGED_SPEED)

        val autoPull = VirtualDynoCalculator.segmentAndAnalyzePulls(table, autoProfile).single()
        val gearingPull = VirtualDynoCalculator.segmentAndAnalyzePulls(table, gearingProfile).single()
        val vssPull = VirtualDynoCalculator.segmentAndAnalyzePulls(table, vssProfile).single()

        // 1. Under AUTO_GEAR_OR_VSS: Dyno power & speedKmh stay on RPM+gearing (matching gearingProfile, NOT vssProfile!)
        assertTrue(autoPull.dyno.speedSourceUsed.startsWith("RPM +"))
        assertEquals(gearingPull.dyno.peakWhp, autoPull.dyno.peakWhp, 1e-6, "Auto WHP must stay on RPM+gearing")
        assertEquals(gearingPull.dyno.speedKmh[40], autoPull.dyno.speedKmh[40], 1e-6, "Auto speedKmh must stay on RPM+gearing")
        assertTrue(
            vssPull.dyno.peakWhp > autoPull.dyno.peakWhp * 1.25,
            "Sanity check: VSS-based WHP (${vssPull.dyno.peakWhp}) must be clearly higher than gearing WHP (${autoPull.dyno.peakWhp})"
        )

        // 2. Under AUTO_GEAR_OR_VSS: accelG derives from logged VSS (~0.55 g), NOT RPM+gearing (~0.4015 g)
        val autoMeanG = autoPull.dyno.accelG.slice(10 until autoPull.dyno.accelG.size - 10).average()
        assertEquals(targetVssG, autoMeanG, 0.02, "Auto accelG must derive from logged VSS ($targetVssG g), got $autoMeanG g")

        // 3. Under explicit RPM_AND_GEARING ("Gears" override): accelG respects the override (~0.4015 g)
        assertEquals(3, gearingPull.gear)
        val gearingMeanG = gearingPull.dyno.accelG.slice(10 until gearingPull.dyno.accelG.size - 10).average()
        assertEquals(
            expectedB5S4G3AccelGAt600RpmPerSec,
            gearingMeanG,
            0.02,
            "Explicit RPM_AND_GEARING must override VSS for accelG ($expectedB5S4G3AccelGAt600RpmPerSec g), got $gearingMeanG g"
        )
    }

    @Test
    fun `buildVssSpeedMs linearly interpolates uneven multi-sample gaps, zero dropouts, and edge NaNs cleanly, and falls back when VSS is absent or stuck`(@TempDir dir: File) {
        val targetVssG = 0.50

        // 1. Unsmoothed (smoothingLevel = 0) with uneven timestamps, multi-sample interior gap, 0.0 CAN dropout,
        //    AND leading/trailing NaNs: exact linear interpolation & edge extrapolation must hold within 0.01 g across EVERY sample!
        val csvGaps = writeDivergentRpmAndVssPullCsv(
            dir = dir,
            name = "vss_gaps_unsmoothed.csv",
            vssAccelG = targetVssG,
            rpmRatePerSec = 600.0,
            blankVssIndices = setOf(0, 1, 39, 40, 78, 79),
            zeroVssIndices = setOf(20),
            unevenTimestamps = true,
        )
        val gapTable = UniversalLogLoader.load(csvGaps, id = "gap", label = csvGaps.name, revision = 0)
        val unsmoothedAuto = VehicleDynoProfile.B5_S4.copy(
            speedSource = DynoSpeedSource.AUTO_GEAR_OR_VSS,
            smoothingLevel = 0,
        )
        val gapAutoPull = VirtualDynoCalculator.segmentAndAnalyzePulls(gapTable, unsmoothedAuto).single()
        val maxGapDeviation = gapAutoPull.dyno.accelG.maxOf { abs(it - targetVssG) }
        assertTrue(
            maxGapDeviation < 0.01,
            "Unsmoothed VSS interpolation/extrapolation across uneven multi-sample gaps, 0-dropout, and edge NaNs must stay within 0.01 g (got $maxGapDeviation g)"
        )

        // 2. LOGGED_SPEED (!useGearing && vssSpeedMs != null) also uses interpolated vssSpeedMs for BOTH WHP and accelG (no spike!)
        val unsmoothedVss = unsmoothedAuto.copy(speedSource = DynoSpeedSource.LOGGED_SPEED)
        val gapVssPull = VirtualDynoCalculator.segmentAndAnalyzePulls(gapTable, unsmoothedVss).single()
        val cleanVssCsv = writeDivergentRpmAndVssPullCsv(dir, "vss_clean.csv", vssAccelG = targetVssG, rpmRatePerSec = 600.0, unevenTimestamps = true)
        val cleanVssPull = VirtualDynoCalculator.segmentAndAnalyzePulls(
            UniversalLogLoader.load(cleanVssCsv, id = "clean", label = cleanVssCsv.name, revision = 0),
            unsmoothedVss,
        ).single()
        assertTrue(
            gapVssPull.dyno.accelG.maxOf { abs(it - targetVssG) } < 0.01,
            "LOGGED_SPEED accelG must stay spike-free across VSS gaps"
        )
        assertEquals(
            cleanVssPull.dyno.whp[40],
            gapVssPull.dyno.whp[40],
            5.0,
            "LOGGED_SPEED WHP at interpolated gap sample must match clean VSS pull without spiking"
        )

        // 3. When VSS is absent, accelG falls back to RPM + gearing (independent hand-derived 0.4015 g)
        val smoothProfile = VehicleDynoProfile.B5_S4.copy(smoothingLevel = 2)
        val csvNoVss = writeDivergentRpmAndVssPullCsv(dir, "no_vss.csv", vssAccelG = null, rpmRatePerSec = 600.0)
        val noVssPull = VirtualDynoCalculator.segmentAndAnalyzePulls(
            UniversalLogLoader.load(csvNoVss, id = "novss", label = csvNoVss.name, revision = 0),
            smoothProfile,
        ).single()
        assertEquals(3, noVssPull.gear)
        val noVssMeanG = noVssPull.dyno.accelG.slice(10 until noVssPull.dyno.accelG.size - 10).average()
        assertEquals(expectedB5S4G3AccelGAt600RpmPerSec, noVssMeanG, 0.02)

        // 4. Stuck/constant VSS (even with a 0.0 dropout!) falls back to RPM + gearing instead of outputting 0 g
        val stuckCsv = writeDivergentRpmAndVssPullCsv(
            dir, "stuck_vss.csv", vssAccelG = 0.0, rpmRatePerSec = 600.0, zeroVssIndices = setOf(25)
        )
        val stuckPull = VirtualDynoCalculator.segmentAndAnalyzePulls(
            UniversalLogLoader.load(stuckCsv, id = "stuck", label = stuckCsv.name, revision = 0),
            smoothProfile,
        ).single()
        assertEquals(3, stuckPull.gear)
        val stuckMeanG = stuckPull.dyno.accelG.slice(10 until stuckPull.dyno.accelG.size - 10).average()
        assertEquals(expectedB5S4G3AccelGAt600RpmPerSec, stuckMeanG, 0.02)
    }

    @Test
    fun `Dyno preset layout and PlotPaneSpec zero-anchoring cover Imperial, Metric, and Aggregate Sets`(@TempDir dir: File) {
        val csv = writeDivergentRpmAndVssPullCsv(dir, "preset_pull.csv", vssAccelG = 0.55)
        val table = UniversalLogLoader.load(csv, id = "p1", label = csv.name, revision = 0)
        val pull = VirtualDynoCalculator.segmentAndAnalyzePulls(table, VehicleDynoProfile.B5_S4).single()
        val palette = listOf(Color.Yellow, Color.Cyan, Color.Green, Color.Magenta)

        // Imperial Pulls: 3 panes, Power+Torque left and Acceleration right on Pane 0, right axis zero-anchored
        val impCatalog = LogChannelCatalog.buildCatalog(listOf(table), PlotterUnits.IMPERIAL, includeDyno = true).associateBy { it.id }
        val impPanes = LogChannelCatalog.presetPaneConfigs(
            preset = PlotterPreset.DYNO,
            tables = listOf(table),
            units = PlotterUnits.IMPERIAL,
            showCrank = false,
            isAggregateSets = false,
        )
        assertEquals(3, impPanes.size)
        assertEquals(listOf(DerivedChannelIds.DYNO_WHP, DerivedChannelIds.DYNO_WTQ_LBFT), impPanes[0].leftChannelIds)
        assertEquals(listOf(DerivedChannelIds.DYNO_ACCEL_G), impPanes[0].rightChannelIds)
        val impSpecs = buildUnifiedPlotPanes(
            paneConfigs = impPanes,
            plotMode = PlotMode.WOT_PULLS,
            xAxisSelection = PlotterXAxisSelection.Standard(PlotterXAxis.RPM),
            units = PlotterUnits.IMPERIAL,
            pulls = listOf(pull),
            tables = listOf(table),
            tablesById = mapOf(table.id to table),
            catalogById = impCatalog,
            entityPalette = palette,
            channelPalette = palette,
            coral = Color.Red,
        )
        assertTrue(impSpecs[0].forceRightMinZero, "Imperial Dyno Pane 0 right (Acceleration) must anchor minY to 0 when positive")
        assertTrue(impSpecs[0].traces.any { it.useRightAxis && it.unit == "g" && it.points.size == pull.sampleCount })

        // Metric Pulls: 4 panes, Power/Torque on Pane 0, dedicated Acceleration on Pane 1 (left zero-anchored), Boost on Pane 2, Timing/Knock on Pane 3
        val metCatalog = LogChannelCatalog.buildCatalog(listOf(table), PlotterUnits.METRIC, includeDyno = true).associateBy { it.id }
        val metPanes = LogChannelCatalog.presetPaneConfigs(
            preset = PlotterPreset.DYNO,
            tables = listOf(table),
            units = PlotterUnits.METRIC,
            showCrank = false,
            isAggregateSets = false,
        )
        assertEquals(4, metPanes.size)
        assertEquals(listOf(DerivedChannelIds.DYNO_WKW), metPanes[0].leftChannelIds)
        assertEquals(listOf(DerivedChannelIds.DYNO_WTQ_NM), metPanes[0].rightChannelIds)
        assertEquals(listOf(DerivedChannelIds.DYNO_ACCEL_G), metPanes[1].leftChannelIds)
        assertEquals(emptyList<String>(), metPanes[1].rightChannelIds)
        assertEquals(listOf(DerivedChannelIds.REL_BOOST_MBAR, DerivedChannelIds.REQ_BOOST_MBAR), metPanes[2].leftChannelIds)
        assertEquals(listOf("ldtvm"), metPanes[2].rightChannelIds)
        assertEquals(listOf("zwout"), metPanes[3].leftChannelIds)
        assertEquals(listOf(DerivedChannelIds.MAX_KNOCK_DEG), metPanes[3].rightChannelIds)
        val metSpecs = buildUnifiedPlotPanes(
            paneConfigs = metPanes,
            plotMode = PlotMode.WOT_PULLS,
            xAxisSelection = PlotterXAxisSelection.Standard(PlotterXAxis.RPM),
            units = PlotterUnits.METRIC,
            pulls = listOf(pull),
            tables = listOf(table),
            tablesById = mapOf(table.id to table),
            catalogById = metCatalog,
            entityPalette = palette,
            channelPalette = palette,
            coral = Color.Red,
        )
        assertTrue(metSpecs[1].forceLeftMinZero, "Metric Dyno Pane 1 left (Acceleration) must anchor minY to 0 when positive")
        assertTrue(metSpecs[1].traces.any { !it.useRightAxis && it.unit == "g" && it.points.size == pull.sampleCount })

        // Aggregate Sets (Imperial & Metric): Power left, Acceleration right on Pane 0, right axis zero-anchored
        val cohort = AggregateSetAnalyzer.aggregateCohort(
            cohortId = "c1",
            name = "Set A",
            colorIndex = 0,
            tables = listOf(table),
            profile = VehicleDynoProfile.B5_S4,
            filter = PullFilterConfig(),
            etRanges = EtRangeSpec.DEFAULTS,
        )
        for (u in listOf(PlotterUnits.IMPERIAL, PlotterUnits.METRIC)) {
            val cat = LogChannelCatalog.buildCatalog(listOf(table), u, includeDyno = true).associateBy { it.id }
            val setPanes = LogChannelCatalog.presetPaneConfigs(
                preset = PlotterPreset.DYNO,
                tables = listOf(table),
                units = u,
                showCrank = false,
                isAggregateSets = true,
            )
            assertEquals(3, setPanes.size)
            val expectedPwr = if (u == PlotterUnits.IMPERIAL) DerivedChannelIds.DYNO_WHP else DerivedChannelIds.DYNO_WKW
            assertEquals(listOf(expectedPwr), setPanes[0].leftChannelIds)
            assertEquals(listOf(DerivedChannelIds.DYNO_ACCEL_G), setPanes[0].rightChannelIds)
            val aggSpecs = buildUnifiedAggregatePlotPanes(
                paneConfigs = setPanes,
                units = u,
                cohorts = listOf(cohort),
                tablesById = mapOf(table.id to table),
                catalogById = cat,
                showStdBands = true,
                showIndividualPulls = false,
                entityPalette = palette,
                channelPalette = palette,
                coral = Color.Red,
            )
            assertTrue(aggSpecs[0].forceRightMinZero, "Aggregate Sets Dyno Pane 0 right (Acceleration) must anchor minY to 0")
            assertTrue(aggSpecs[0].traces.any { it.useRightAxis && it.unit == "g" && it.points.size >= 2 })
        }
    }

    @Test
    fun `LogPlotterScreen displays Acceleration on Pane 0 in Imperial and dedicated Pane 1 in Metric`(@TempDir dir: File) {
        val csv = writeDivergentRpmAndVssPullCsv(dir, "ui_accel_pull.csv", vssAccelG = 0.55)
        val table = UniversalLogLoader.load(csv, id = "R0/${csv.name}", label = csv.name, revision = 0)
        val car = Car(
            id = "car-accel",
            customerId = "cust-1",
            name = "2000 Audi S4",
            family = EcuPlatform.ME7,
            createdAt = "2026-01-01T00:00:00Z",
        )
        val plotterRepo = FakeLogPlotterRepository().apply {
            cars += car
            carLogs[car.id] = mutableMapOf(
                0 to listOf(
                    StoredLog(
                        carId = car.id,
                        revision = 0,
                        file = csv,
                        origin = LogOrigin.IMPORTED,
                        originalName = csv.name,
                        addedAt = "2026-01-01T00:00:00Z",
                        sha256 = "sha-accel",
                        facts = LogFacts(kind = LogKind.ME7LOGGER_CSV),
                    )
                )
            )
            tablesByPath[csv.absolutePath] = table
        }
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = TestDispatcherProvider(Dispatchers.Unconfined), plotter = plotterRepo))
        )
        val chooser = object : FileChooser {
            override fun open(title: String, filter: ((name: String) -> Boolean)?): File? = null
            override fun save(title: String, suggestedName: String?): File? = null
        }
        try {
            runSkikoComposeUiTest(size = Size(1440f, 900f)) {
                setContent {
                    CompositionLocalProvider(
                        LocalMxTKoin provides koinApp.koin,
                        LocalFileChooser provides chooser,
                    ) {
                        MxTTheme(darkTheme = true) {
                            LogPlotterScreen(car)
                        }
                    }
                }
                waitForIdle()

                // Default Imperial Dyno view: 3 panes, Acceleration plotted on Pane 0 header (plus Power/Torque/Boost/WGDC/Timing/Knock = 8 traces)
                onNode(hasTestTag("plotter-pane-header-0") and hasAnyDescendant(hasText("Acceleration", substring = true))).assertExists()
                onNodeWithTag("plotter-pane-header-2").assertExists()
                assertTrue(onAllNodesWithTag("plotter-pane-header-3").fetchSemanticsNodes().isEmpty())
                val impTraces = onNodeWithTag("plotter-chart-container").fetchSemanticsNode().config[MultiPaneTraceCountKey]
                assertEquals(8, impTraces, "Expected 8 plotted traces in Imperial Dyno (WHP, WTQ, Accel, ActBoost, ReqBoost, WGDC, Timing, Knock)")

                // Switch to Metric via Dyno Setup drawer -> 4 panes, Acceleration moves to dedicated Pane 1 header
                onNodeWithTag("plotter-setup-toggle").performClick()
                waitForIdle()
                onNodeWithTag("plotter-units-metric").performClick()
                waitForIdle()

                onNode(hasTestTag("plotter-pane-header-1") and hasAnyDescendant(hasText("Acceleration", substring = true))).assertExists()
                onNodeWithTag("plotter-pane-header-3").assertExists()
                val metTraces = onNodeWithTag("plotter-chart-container").fetchSemanticsNode().config[MultiPaneTraceCountKey]
                assertEquals(8, metTraces, "Expected 8 plotted traces in Metric Dyno across 4 panes")
            }
        } finally {
            koinApp.close()
        }
    }
}
