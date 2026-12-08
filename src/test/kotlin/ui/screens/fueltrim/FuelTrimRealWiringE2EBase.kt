package ui.screens.fueltrim

import replay.gridCellText
import replay.selectGridCell
import replay.showView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.preferences.fueltrim.FuelTrimPreferences
import data.preferences.platform.EcuPlatformPreference
import data.profile.ConfigurationProfile
import data.profile.ProfileManager
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.fueltrim.FuelTrimSettings
import domain.model.fueltrim.RkwTableWithData
import kotlinx.serialization.json.Json
import replay.DraftSessions
import replay.ReplayHarness
import replay.ReplaySession
import support.GlobalTestStateSnapshot
import support.PrivateTestData
import java.io.File
import java.nio.file.Files
import java.text.DecimalFormat
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Shared real wiring and the core "apply to all" flow of the bug #6 Fuel Trim
 * end-to-end tests.
 *
 * Deliberately carries NO JUnit tag: tags are inherited and add up, so each
 * concrete subclass picks its own task — [FuelTrimScreenReplayE2ETest]
 * (the replay tag, `replayTest`) and [FuelTrimTunedBinE2ETest] (the
 * internal-fixture tag, `internalFixtureTest`, which forwards the private
 * corpus root). No `@Test` lives here: the verify script does not expand
 * tests declared in an abstract class. Keep JUnit tag annotations out of the
 * comments above these classes too: scripts/verify-test-catches-bug reads
 * the comment block above a declaration when it routes a test to its task.
 *
 * The app's real path, through #125's [ReplayHarness]: the harness starts
 * XdfParser.init() + BinParser.init() once per JVM (as Main.kt does) and opens a
 * session by setting XdfFilePreferences/BinFilePreferences on private temp
 * copies, waiting until the app's own background parse shows what is on disk
 * (no setMapListForTesting / setTableDefinitionsForTesting). On top of it: the
 * bundled MED17 profile, real 404E XDF + BIN and the tuner's real DS1 logs.
 * Logs enter through the production `preloadedLogFiles` parameter because the
 * AWT FileDialog cannot be driven headlessly.
 *
 * Expected corrections are hard-coded from the independent Python oracle
 * (tools/golden/med17_oracle.py:v3) run offline with the real 404E rk_w axes
 * (--fuel-rpm-axis/--fuel-load-axis) — never from running MxT's own Kotlin.
 * Stock/tuned BIN cell values are input data read from the BIN itself.
 *
 * The background parsers stay live for the JVM, so teardown never stops them
 * (stopping BinParser's collectors would leave every later session in the same
 * JVM with a stale map list); it deletes the session's temp copies and restores
 * GlobalTestStateSnapshot (profile, fuel-trim settings, preferences) in a
 * teardown that also runs on failure. Own decodes go through
 * [ReplaySession.decodeFromDisk], under the app's parse lock, so they never
 * overlap the app's background re-parse.
 */
@OptIn(ExperimentalTestApi::class)
abstract class FuelTrimRealWiringE2EBase {

    protected companion object {
        // The 404E rk_w analysis axes (input data; dumped from the stock map)
        val RKW_RPM = doubleArrayOf(
            750.0, 1000.0, 1250.0, 1500.0, 1750.0, 2000.0, 2400.0, 2800.0,
            3200.0, 3500.0, 4000.0, 4500.0, 5000.0, 5500.0, 6000.0, 6500.0
        )
        val RKW_LOAD = doubleArrayOf(
            13.0078125, 16.0078125, 18.0, 19.9921875, 25.0078125, 30.0,
            40.0078125, 49.9921875, 60.0, 75.0, 90.0, 105.0, 120.0,
            139.9921875, 160.0078125, 189.0
        )

        // Oracle v3 corrections (%) for the DERIVED copy of 2023-05-19_21.08.33
        // without its tmot column, on the rk_w axes — sparse (row, col) ->
        // correction; all other cells 0.0. The log warms up from 51.8 °C: with
        // tmot the cold cells carrying the spread this flow needs are not learned
        // (that session is replay.FuelTrimW3ReplayTest).
        val CORR_2023: Map<Pair<Int, Int>, Double> = mapOf(
            (0 to 0) to 10.785703, (0 to 1) to 7.711327, (0 to 2) to 8.980801,
            (0 to 3) to 21.367213,
            (1 to 0) to 10.482822, (1 to 1) to 8.671387, (1 to 2) to 9.666638,
            (1 to 3) to 22.114692,
            (2 to 1) to 12.92846, (2 to 2) to 13.658469
        )

        val cellFormat = DecimalFormat("#.##")
    }

    protected lateinit var globalState: GlobalTestStateSnapshot
    protected lateinit var session: ReplaySession
    protected lateinit var tempBin: File
    protected lateinit var stockBin: File
    protected lateinit var rkwTables: List<RkwTableWithData>
    protected val tempDirs = mutableListOf<File>()

    @BeforeTest
    fun setUp() {
        globalState = GlobalTestStateSnapshot.capture()
    }

    @AfterTest
    fun tearDown() {
        try {
            if (::session.isInitialized) session.close()
        } finally {
            tempDirs.forEach { it.deleteRecursively() }
            data.project.CurrentProject.resetForTesting()
            globalState.restore()
        }
    }

    /**
     * Wire the app exactly like Main.kt, against a temp copy of [binSource]:
     * the replay harness sets the file preferences and waits until the app's
     * own background parse shows every 404E table with what is on disk.
     */
    protected fun wireApp(binSource: File) {
        EcuPlatformPreference.platform = EcuPlatform.MED17
        stockBin = binSource
        session = DraftSessions.open(PrivateTestData.file("example/med17/404E/404E_normal.xdf"), binSource)
        assertTrue(session.xdfLoaded, "the app must load the 404E XDF")
        tempBin = session.binFile
        rkwTables = FuelTrimBulkApply.enumerateRkwTables(BinParser.mapList.value)
        assertTrue(rkwTables.size > 1, "404E must expose multiple rk_w tables")

        val stream = ProfileManager::class.java.getResourceAsStream(
            "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json"
        ) ?: error("MED17 profile not found on classpath")
        val profile = Json { ignoreUnknownKeys = true }.decodeFromString(
            ConfigurationProfile.serializer(), stream.bufferedReader().readText()
        )
        ProfileManager.applyProfile(profile)
        FuelTrimPreferences.save(FuelTrimSettings())
    }

    protected fun logFile(name: String): File = PrivateTestData.resource("logs/$name")

    /** DERIVED temp copy of a real log with one DS1 variable's column removed (header and every row). */
    protected fun withoutColumn(source: File, variable: String): File {
        val lines = source.readLines()
        val headerIndex = lines.indexOfFirst { it.contains("($variable)") }
        assertTrue(headerIndex >= 0, "${source.name} must carry a $variable column")
        val column = lines[headerIndex].split(',').indexOfFirst { it.contains("($variable)") }
        val out = lines.mapIndexed { i, line ->
            if (i < headerIndex) line else {
                val cells = line.split(',')
                if (cells.size > column) (cells.take(column) + cells.drop(column + 1)).joinToString(",") else line
            }
        }
        assertTrue(out.none { it.contains("($variable)") }, "the DERIVED copy must not carry $variable")
        val dir = Files.createTempDirectory("bug6-derived-log").toFile().also { tempDirs += it }
        return File(dir, source.name).apply { writeText(out.joinToString("\n") + "\n") }
    }

    /**
     * Decodes every rk_w table from the bytes on disk with the app's own parser,
     * under the app's parse lock. All shown tables are decoded together (a table
     * can borrow an axis from another), then the rk_w tables are picked out.
     */
    protected fun decodeRkwTablesFromDisk(): Map<String, Map3d> {
        val defs = BinParser.mapList.value.map { it.first }
        val decoded = defs.zip(session.decodeFromDisk(defs)).associate { (def, map) -> def.tableName to map }
        return rkwTables.associate { it.metadata.tableName to decoded.getValue(it.metadata.tableName) }
    }

    protected fun nearestIndex(value: Double, bins: DoubleArray): Int {
        var best = 0
        for (i in bins.indices) if (abs(value - bins[i]) < abs(value - bins[best])) best = i
        return best
    }

    protected fun expectedCorrection(
        corrections: Map<Pair<Int, Int>, Double>,
        rpm: Double,
        load: Double
    ): Double = corrections[nearestIndex(rpm, RKW_RPM) to nearestIndex(load, RKW_LOAD)] ?: 0.0

    /** Byte-level verification: every table in [tables] must equal its pre-apply
     * values × (1 + oracle correction/100) within write quantization; all other
     * rk_w tables must be unchanged; axis regions must be byte-identical. */
    protected fun verifyBinAgainstOracle(
        corrections: Map<Pair<Int, Int>, Double>,
        appliedTables: List<RkwTableWithData>,
        untouchedTables: List<RkwTableWithData>
    ) {
        val after = decodeRkwTablesFromDisk()

        for (table in appliedTables) {
            val readBack = after.getValue(table.metadata.tableName)
            for (r in table.map.zAxis.indices) {
                val rpm = table.map.yAxis.getOrNull(r) ?: continue
                for (c in table.map.zAxis[r].indices) {
                    val load = table.map.xAxis.getOrNull(c) ?: continue
                    val corr = expectedCorrection(corrections, rpm, load)
                    val expected = table.map.zAxis[r][c] * (1.0 + corr / 100.0)
                    assertEquals(
                        expected, readBack.zAxis[r][c], 0.02,
                        "${table.metadata.tableName} z[$r][$c] (corr $corr%)"
                    )
                }
            }
        }
        for (table in untouchedTables) {
            val readBack = after.getValue(table.metadata.tableName)
            for (r in table.map.zAxis.indices) {
                for (c in table.map.zAxis[r].indices) {
                    assertEquals(
                        table.map.zAxis[r][c], readBack.zAxis[r][c], 0.0,
                        "${table.metadata.tableName} z[$r][$c] must be untouched"
                    )
                }
            }
        }

        // Axis regions byte-identical to the source BIN (z-only writes).
        val before = stockBin.readBytes()
        val afterBytes = tempBin.readBytes()
        for (table in rkwTables) {
            for (axis in listOfNotNull(table.tableDefinition.xAxis, table.tableDefinition.yAxis)) {
                if (axis.address == 0) continue
                for (i in axis.address until axis.address + axis.indexCount * (axis.sizeBits / 8)) {
                    assertEquals(
                        before[i], afterBytes[i],
                        "${table.metadata.tableName}: axis byte 0x${i.toString(16)}"
                    )
                }
            }
        }
    }

    protected fun runCoreApplyToAllFlow() {
        val input = rkwTables.first {
            it.metadata.tableName == "Rel fuel mass fac inj type corr HO1 Gasoline 0"
        }.map

        val log = withoutColumn(logFile("2023-05-19_21.08.33_log.csv"), "tmot")

        replay.CarLogs.open(listOf(log))
        runComposeUiTest {
            setContent { FuelTrimScreen() }

            waitUntil(timeoutMillis = 120_000) {
                onAllNodesWithTag("fuel-trim-status").fetchSemanticsNodes().any { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.startsWith("✓ Loaded") } == true
                }
            }

            // Bug #6: the shown corrections come FIRST, so without the fix the first failure is the wrong
            // value, not a missing new control. (The cells are read in the grid's Draft view now: the
            // table as the write would leave it.)
            // Output cells = input × (1 + oracle corr/100). Cells (0,3) and (0,1)
            // were REJECTED by the old σ rule (σ 9.8 / 6.0 > 5): master shows the
            // uncorrected input there — "0.99" / "1.04" for HO1 Gasoline 0 of the
            // stock BIN (same values in the Stage 1 BIN) instead of "1.2" / "1.12"
            // (the red carrier). (2,2) corrects either way.
            showView("draft")
            for ((cell, corr) in listOf(
                (0 to 3) to CORR_2023.getValue(0 to 3),
                (0 to 1) to CORR_2023.getValue(0 to 1),
                (2 to 2) to CORR_2023.getValue(2 to 2)
            )) {
                val (r, c) = cell
                val expected = input.zAxis[r][c] * (1.0 + corr / 100.0)
                val shown = gridCellText(r, c)?.toDoubleOrNull()
                assertTrue(
                    shown != null && kotlin.math.abs(shown - expected) <= 0.0006,
                    "draft cell ($r,$c) shows $shown, the oracle says $expected"
                )
            }
            for ((r, c) in listOf(0 to 3, 0 to 1)) {
                // The carrier cells must be visibly corrected (a rejected cell
                // shows the input value).
                assertNotEquals(
                    cellFormat.format(input.zAxis[r][c]),
                    cellFormat.format(input.zAxis[r][c] * (1.0 + CORR_2023.getValue(r to c) / 100.0)),
                    "cell ($r,$c) must differ from its uncorrected display"
                )
            }

            // Per-filter breakdown: these contamination filter channels are absent
            // from this log — that exact wording is the assertion.
            onNodeWithTag("fuel-trim-filter-stats").performScrollTo()
            assertTrue(
                onAllNodesWithText("channel not logged — filter not applied", substring = true)
                    .fetchSemanticsNodes().size >= 7,
                "all contamination filters must report their channel as not logged"
            )
            // Missing-channel list: exactly the absent DS1 variables (rka_w IS
            // logged in this log, so it must not be listed; tmot was removed).
            onNodeWithTag("fuel-trim-missing-channels").performScrollTo().assertTextEquals(
                "Add to DS1 log config for full filtering: tmot, B_lr, B_sa, B_te, B_vl, B_lamkh, B_ukg, B_lamsmn"
            )
            // No ORA marks: rka_w is logged (all-zero).
            assertTrue(
                onAllNodesWithTag("fuel-trim-ora-marks").fetchSemanticsNodes().isEmpty(),
                "no additive-adaptation marks when rka_w is logged"
            )

            // Bulk apply: default selection is every rk_w table.
            onNodeWithText("Show (", substring = true).performScrollTo().performClick()
            onNodeWithTag("fuel-trim-bulk-apply").performScrollTo()
                .assertTextEquals("Apply to Selected (${rkwTables.size}) to R1 draft")
            onNodeWithTag("fuel-trim-bulk-apply").performClick()
            waitUntil(timeoutMillis = 300_000) {
                onAllNodesWithTag("fuel-trim-bulk-status").fetchSemanticsNodes().any { node ->
                    node.config.getOrNull(SemanticsProperties.Text)
                        ?.any { it.text.startsWith("✓ Applied corrections to") } == true
                }
            }
            onNodeWithTag("fuel-trim-bulk-status")
                .assertTextEquals("✓ Applied corrections to ${rkwTables.size} table(s)")

            // Bytes on disk: every rk_w table corrected per the oracle grid.
            verifyBinAgainstOracle(CORR_2023, appliedTables = rkwTables, untouchedTables = emptyList())

            // The app's own re-parse (BinParser.init()'s write-event collector)
            // must refresh the Input table with the corrected value.
            val correctedInput = String.format(
                java.util.Locale.ROOT, "%.3f", input.zAxis[0][3] * (1.0 + CORR_2023.getValue(0 to 3) / 100.0)
            )
            selectGridCell(0, 3)
            waitUntil(timeoutMillis = 120_000) {
                onAllNodesWithTag("fuel-trim-inspector-in-draft").fetchSemanticsNodes().any { node ->
                    node.config.getOrNull(SemanticsProperties.Text)
                        ?.any { kotlin.math.abs(it.text.removePrefix("In R1 now: ").toDoubleOrNull()?.minus(correctedInput.toDouble()) ?: 1.0) <= 0.0006 } == true
                }
            }
        }
    }
}
