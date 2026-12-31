package ui.screens.ldrpid

import agent.MxTAgentEngine
import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.profile.ProfileCatalog
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.ProjectStore
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.FakeProjectWorkspaceRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.math.map.Map3d
import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import domain.port.BinWriteGateway
import domain.port.CalibrationMapSlot
import ecu.api.EcuLogAdapter
import ecu.registry.EcuModules
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import support.PrivateTestData
import support.publicSteadyDutyMe7Logs
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.util.Locale
import kotlin.math.round
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Boost Control and `optimize` / `mxt_optimize` must give one KFLDRL and one KFLDIMX for the same file
 * and log, under Bosch PID when nobody chose otherwise, and the headless route says where its strategy came from.
 */
class BoostControlOneProposalTest {

    private class Car(
        val family: EcuPlatform,
        val partNumber: String,
        val xdf: String,
        val bin: String,
        val logs: List<String>,
        /** Whether these logs linearize any rpm row; where they do not, the page leaves both maps as the file has them. */
        val linearizes: Boolean = true,
        /** The bundled profile a car of this family names its maps with. */
        val profile: String? = null,
    )

    private val s4 = Car(
        EcuPlatform.ME7, "8D0907551M",
        "example/me7/xdf/8D0907551M-20190711.xdf", "example/me7/bin/8D0907551M-0002.bin",
        listOf("example/me7/logs/me7/log_typical_20200922_105012.csv"),
    )

    /** KFLDIMX equal at every rpm: the file that used to be read as feed-forward without anyone choosing it. */
    private val stage4 = Car(
        EcuPlatform.MED17, "8S0907404E",
        "example/med17/404E/404E_normal.xdf", "example/med17/404E/ots/ots-stage-4-alpha.bin",
        listOf("example/med17/logs/2023-05-19_21.31.12_log.csv", "example/med17/logs/2024-10-25_17.50.39_log.csv"),
        linearizes = false,
        profile = "Audi RS3 / TTRS 2.5T \u2014 MED17.1.62 (DS1)",
    )

    @Test
    fun `the page, the CLI and the agent propose the same KFLDRL and KFLDIMX on an ME7 car`(
        @TempDir tmp: File,
    ) = assertOneProposal(s4, tmp)

    @Test
    fun `404E stage 4 gets Boost Control's proposal headless, not feed-forward read off its KFLDIMX`(
        @TempDir tmp: File,
    ) = assertOneProposal(stage4, tmp)

    @Test
    fun `the tick on the page and kfldimx_from_steady_duty give the same KFLDIMX`(@TempDir tmp: File) =
        assertOneProposal(s4, tmp, steady = true)

    @Test
    fun `steady duty keeps the file limit at 4000 rpm on the twelve public ME7 logs`(@TempDir tmp: File) {
        val car = Car(s4.family, s4.partNumber, s4.xdf, s4.bin, publicSteadyDutyMe7Logs)
        val checks: List<() -> Unit> = listOf(null, 900, 1000).map { ambient ->
            {
                val label = ambient?.let { "$it hPa ambient" } ?: "logged ambient"
                assertOneProposal(car, tmp.resolve(ambient?.toString() ?: "logged"), steady = true,
                    prepareLogs = { editPublicLogs(it, ambient) }) { proposal, valuesByRoute ->
                    // The two crossings supply all ten 4000 rpm samples. At 3500 rpm,
                    // me7logger.csv:847,848,850 crosses 162.34 hPa in 0.15 s.
                    // LE 18 31 at 0x1D6FA and 0x1D70A gives 12568 * 0.005 = 62.84.
                    // The 5500 rpm maximum is still 20200922:8235, at 81.47% after ECU terms and 8%.
                    val imx = proposal.kfldimx
                    val pressure = imx.xAxis.indexOfFirst { kotlin.math.abs(it - 1000.0) < 0.1 }
                    assertTrue(pressure >= 0, "stock KFLDIMX has a 1000 hPa column")
                    data class Expected(val rpm: Double, val duty: String, val samples: Int)
                    val expected = listOf(Expected(4000.0, "62.84", 0)) + if (ambient == null) {
                        listOf(Expected(3500.0, "62.84", 0), Expected(5500.0, "81.47", 7))
                    } else emptyList()
                    assertAll(expected.flatMap { (rpm, duty, count) ->
                        val row = imx.yAxis.indexOf(rpm)
                        assertTrue(row >= 0, "stock KFLDIMX has a $rpm rpm row")
                        val samples = proposal.kfldimxSampleCounts[row][pressure]
                        (valuesByRoute + ("Boost Control" to imx.zAxis.rows())).map { (route, values) ->
                            {
                                assertEquals(duty, String.format(Locale.ROOT, "%.2f", values[row][pressure]),
                                    "$label, $route, $rpm rpm at 1000 hPa (page samples: $samples)")
                            }
                        } + listOf({ assertEquals(count, samples, "$label, $rpm rpm at 1000 hPa samples") })
                    })
                }
            }
        }
        assertAll(checks)
    }

    @Test
    fun `deleting the ten crossing rows leaves the whole steady duty proposal identical`(@TempDir tmp: File) {
        val car = Car(s4.family, s4.partNumber, s4.xdf, s4.bin, publicSteadyDutyMe7Logs)
        var uncutValues = emptyList<List<Double>>()
        var uncutCounts = emptyList<List<Int>>()
        assertOneProposal(car, tmp.resolve("uncut"), steady = true,
            prepareLogs = { editPublicLogs(it, 900) }) { proposal, _ ->
            uncutValues = proposal.kfldimx.zAxis.rows()
            uncutCounts = proposal.kfldimxSampleCounts.map { it.toList() }
        }
        assertOneProposal(car, tmp.resolve("cut"), steady = true,
            prepareLogs = { editPublicLogs(it, 900, removeCrossings = true) }) { proposal, _ ->
            assertAll(
                { assertEquals(uncutValues, proposal.kfldimx.zAxis.rows(), "KFLDIMX values across all bins") },
                { assertEquals(uncutCounts, proposal.kfldimxSampleCounts.map { it.toList() }, "KFLDIMX support across all bins") },
            )
        }
    }

    @Test
    fun `5120 page CLI and agent keep only the hold after a cumulative ramp`(@TempDir tmp: File) {
        val car = Car(s4.family, s4.partNumber, s4.xdf,
            "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin", s4.logs)
        assertOneProposal(car, tmp, steady = true, carIs5120 = true, prepareLogs = { logs ->
            logs.single().writeText(buildString {
                appendLine("TIME,nmot,wdkba,pus_w,ldtvm,pvdks_w,gangi,plsol_w,plsolr_w,pssol_w,rlsol_w,rl_w,tans")
                fun row(time: Double, relative: Int, duty: Int, actualOffset: Int = 0) {
                    val absolute = 500 + relative
                    appendLine("$time,4000,95,500,$duty,${absolute + actualOffset},3,$absolute,$relative,$absolute,180,180,39.75")
                }
                // Six small steps total 30 logged hPa in 0.30 s. The scaled rate allowance is 20.9775 hPa.
                row(100.00, 470, 98)
                row(100.04, 475, 98)
                row(100.09, 480, 98)
                row(100.13, 485, 98, actualOffset = -30) // one missed tracking row
                row(100.18, 490, 98)
                row(100.24, 495, 98)
                row(100.30, 500, 80)
                // By the next held sample the elapsed-time allowance exceeds 30 logged hPa.
                repeat(40) { row(100.45 + it * 0.05, 500, 80) }
            })
        }) { proposal, valuesByRoute ->
            assertEquals(0.5, proposal.pressureUnit)
            val imx = proposal.kfldimx
            val row = imx.yAxis.indexOf(4000.0)
            val column = imx.xAxis.indexOfFirst { kotlin.math.abs(it - 500.0) < 0.1 }
            assertTrue(row >= 0 && column >= 0, "half-scale KFLDIMX has the 4000 rpm / 500 hPa cell")
            assertEquals(41, proposal.kfldimxSampleCounts.sumOf { it.sum() }, "only the 41 hold rows count")
            assertEquals(41, proposal.kfldimxSampleCounts[row][column], "count the first row at the held request")
            // The stock KFLDIOPU is zero at sea level and LDIATA is zero at 39.75 C: 80% * 1.08.
            for ((route, values) in valuesByRoute + ("Boost Control" to imx.zAxis.rows())) {
                assertEquals(86.4, values[row][column], 0.005, route)
            }
        }
    }

    @Test
    fun `5120 steady duty judges half-scale requests on the page and headless`(@TempDir tmp: File) {
        val car = Car(s4.family, s4.partNumber, s4.xdf,
            "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin", s4.logs)
        for ((end, samples) in listOf(1.15 to 0, 1.30 to 2)) {
            assertOneProposal(car, tmp.resolve(end.toString()), steady = true, carIs5120 = true,
                prepareLogs = { logs ->
                    logs.single().writeText(buildString {
                        appendLine("TIME,nmot,wdkba,pus_w,ldtvm,pvdks_w,gangi,plsol_w,plsolr_w,pssol_w,rlsol_w,rl_w,tans")
                        repeat(10) { appendLine("${it / 20.0},5500,95,500,80,975,3,975,475,975,180,180,20") }
                        appendLine("0.75,5000,10,500,0,500,3,500,0,500,30,30,20")
                        // 15 stored hPa is 30 physical hPa: 200 hPa/s at 0.15 s, 100 hPa/s at 0.30 s.
                        appendLine("1.0,4000,95,500,80,985,3,985,485,985,180,180,20")
                        appendLine("$end,4000,95,500,80,1000,3,1000,500,1000,180,180,20")
                    })
                }) { proposal, valuesByRoute ->
                assertEquals(0.5, proposal.pressureUnit)
                val imx = proposal.kfldimx
                val row = imx.yAxis.indexOf(4000.0)
                val column = imx.xAxis.indexOfFirst { kotlin.math.abs(it - 500.0) < 0.1 }
                assertTrue(row >= 0 && column >= 0, "half-scale KFLDIMX has the 4000 rpm / 500 hPa cell")
                assertEquals(samples, proposal.kfldimxSampleCounts[row][column], "4000 rpm, last sample at $end s")
                if (samples == 0) for ((route, values) in valuesByRoute + ("Boost Control" to imx.zAxis.rows())) {
                    assertEquals(62.84, values[row][column], 0.005, "$route keeps the 4000 rpm word")
                }
            }
        }
    }

    private fun editPublicLogs(logs: List<File>, ambient: Int?, removeCrossings: Boolean = false) {
        if (ambient == null && !removeCrossings) return
        val crossingLines = (1658..1659) + (1661..1662) + (6582..6587)
        for (file in logs) {
            val lines = file.readLines()
            val header = lines.indexOfFirst { it.startsWith("TimeStamp,") }
            assertTrue(header >= 0, "CSV channel header in ${file.name}")
            val column = lines[header].split(',').indexOfFirst { it.trim() == "pus_w" }
            assertTrue(column >= 0, "pus_w in ${file.name}")
            var removed = 0
            val edited = lines.mapIndexedNotNull { index, line ->
                if (removeCrossings && file.name == "log_typical_20190120_150427.csv" && index + 1 in crossingLines) {
                    removed++
                    null
                } else if (ambient != null && index > header && line.substringBefore(',').trim().toDoubleOrNull() != null) {
                    val fields = line.split(',').toMutableList()
                    fields[column] = ambient.toString()
                    fields.joinToString(",")
                } else line
            }
            if (removeCrossings && file.name == "log_typical_20190120_150427.csv") assertEquals(10, removed)
            file.writeText(edited.joinToString("\n", postfix = "\n"))
        }
    }

    @Test
    fun `the argument gives KFLDIMX where the logs linearize no rpm row`(@TempDir tmp: File) =
        assertOneProposal(stage4, tmp, steady = true)

    @Test
    fun `the tick on the page and invert_through_kfldrl give the same KFLDIMX`(@TempDir tmp: File) =
        assertOneProposal(s4, tmp, invert = true)

    @Test
    fun `logs that linearize no rpm row get a warning naming kfldimx_from_steady_duty`(@TempDir tmp: File) {
        val files = copies(stage4, tmp)
        val store = File(tmp, "store")
        createStore(store, stage4, files)
        fun warnings(steady: Boolean) = MxTAgentEngine(store).use { engine ->
            engine.optimize(files, null, steady)["warnings"]!!.jsonArray.map { it.jsonPrimitive.content }
        }
        fun List<String>.namingTheArgument() = count { "kfldimx_from_steady_duty" in it }
        assertEquals(1, warnings(steady = false).namingTheArgument())
        assertEquals(0, warnings(steady = true).namingTheArgument())
    }

    /** The app has no rows of its own to fall back on: its Boost Control page proposes nothing from such logs. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `logs Boost Control cannot read give neither KFLDRL nor KFLDIMX in the app`(@TempDir tmp: File) {
        val car = s4
        val (xdf, bin, logFiles) = copies(car, tmp)
        val definitions = xdf.inputStream().use { XdfParser.parseToList(it).second }
        val tables = bin.inputStream().use { BinParser.parseToList(it, definitions) }
        val module = EcuModules.forPlatform(car.family)
        fun table(slot: String) = assertNotNull(module.mapCatalog.resolveCanonicalMap(slot, tables, false))
        val calibration = FakeCalibrationRepository().apply {
            updateState { it.copy(tables = tables, tableDefinitions = definitions, binFile = bin, mapSource = bin) }
            assignSlot(CalibrationMapSlot.KFLDRL, table("KFLDRL"))
            assignSlot(CalibrationMapSlot.KFLDIMX, table("KFLDIMX"))
        }
        val label = logFiles.first().name
        val logs = FakeLogSessionRepository().apply {
            ldrpidFailure = IllegalArgumentException("No usable log data in $label: no throttle column.")
            nextOptimizerLogs = module.logs.parseOptimizerLogs(files = logFiles, label = label, minThrottleAngle = 80.0)
        }
        val app = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(UnconfinedTestDispatcher()),
                    calibration = calibration,
                    binWriter = FakeBinWriteGateway(data.project.draft.WriteTarget.Refused("read only")),
                    workspace = FakeProjectWorkspaceRepository(
                        domain.port.ProjectWorkspaceState(openCarId = "car", openCarFamily = car.family, binFile = bin)
                    ),
                    logsFactory = { logs },
                ),
            )
        )
        try {
            val context = data.project.CarContext.forPlatform(car.family)
            val (scope, _) = MxTKoin.openCarScope(app.koin, context, "unreadable-boost-logs")
            val page = scope.get<LdrpidViewModel> { parametersOf(context) }
            page.onToolLogsChanged("rev0:pull", logFiles, label, hasLogs = true)
            assertNull(page.uiState.value.kfldrlMap, "KFLDRL offered from rows Boost Control never read")
            assertNull(page.uiState.value.kfldimxMap, "KFLDIMX offered from rows Boost Control never read")
            page.requestWrite()
            assertNull(page.uiState.value.pendingWrite, "Boost Control asks to write from unreadable logs")
            scope.close()
        } finally {
            app.close()
        }
    }

    @Test
    fun `the headless strategy is the argument, else the car's saved choice, else Bosch PID`(@TempDir tmp: File) {
        val files = copies(stage4, tmp)
        val store = File(tmp, "store")
        val projects = createStore(store, stage4, files)
        fun strategy(argument: String?): Pair<String, String> = MxTAgentEngine(store).use { engine ->
            val result = engine.optimize(files, argument)
            result["boost_control_mode"]!!.jsonPrimitive.content to
                result["boost_control_mode_source"]!!.jsonPrimitive.content
        }
        assertEquals("BOSCH_LINEARIZED_PID" to "default", strategy(null))
        assertEquals("FEED_FORWARD_PRECONTROL" to "argument", strategy("FEED_FORWARD"))

        projects.updateSetup { it.copy(feedForward = true) }
        assertEquals("FEED_FORWARD_PRECONTROL" to "saved_choice", strategy(null))
        assertEquals("BOSCH_LINEARIZED_PID" to "argument", strategy("BOSCH"))

        projects.updateSetup { it.copy(feedForward = false) }
        assertEquals("BOSCH_LINEARIZED_PID" to "saved_choice", strategy(null))
    }

    @Test
    fun `an unknown boost_control_mode is refused before anything is analysed or written`(@TempDir tmp: File) {
        val files = copies(s4, tmp)
        val store = File(tmp, "store")
        createStore(store, s4, files)
        val typed = "FEED-FORWARD"
        val refusal = "Unknown boost_control_mode \"$typed\". Accepted: BOSCH, BOSCH_LINEARIZED_PID, KFLDIMX, " +
            "FEED_FORWARD, FEED_FORWARD_PRECONTROL, KFLDRL."
        MxTAgentEngine(store).use { engine ->
            engine.open(files)
            val draft = File(
                engine.ok("mxt_project", buildJsonObject { put("action", "create_draft") })["draft_bin"]!!.jsonPrimitive.content
            )
            val before = draft.readBytes()
            fun arguments(mode: String) = buildJsonObject { put("boost_control_mode", mode); put("apply_to_draft", true) }
            fun assertRefused(route: String, result: JsonObject) {
                assertEquals(false, result["ok"]!!.jsonPrimitive.boolean, "$route: $result")
                assertEquals(refusal, result["error"]!!.jsonPrimitive.content, route)
                assertTrue(before.contentEquals(draft.readBytes()), "$route: the draft BIN is unchanged")
            }
            assertRefused("mxt_optimize", engine.callTool("mxt_optimize", arguments(typed)))
            assertRefused(
                "optimize", Json.parseToJsonElement(
                    capture(engine, "optimize", "--boost-control-mode", typed, "--apply", "--json")
                ).jsonObject
            )
            // The same call with an accepted value writes: the refusals above had something to hold back.
            engine.ok("mxt_optimize", arguments("bosch"))
            assertTrue(!before.contentEquals(draft.readBytes()), "an accepted value is written")
        }
    }

    @Test
    fun `AUTO and an empty boost_control_mode count as not given`(@TempDir tmp: File) {
        val files = copies(stage4, tmp)
        val store = File(tmp, "store")
        createStore(store, stage4, files)
        for (mode in listOf("AUTO", "auto", "")) {
            val result = MxTAgentEngine(store).use { it.optimize(files, mode) }
            assertEquals("default", result["boost_control_mode_source"]!!.jsonPrimitive.content, "'$mode'")
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun assertOneProposal(
        car: Car,
        tmp: File,
        steady: Boolean = false,
        invert: Boolean = false,
        carIs5120: Boolean = false,
        prepareLogs: (List<File>) -> Unit = {},
        checkKfldimx: ((domain.model.ldrpid.BoostControlProposal.Proposal, Map<String, List<List<Double>>>) -> Unit)? = null,
    ) {
        // Either tick keeps the file's KFLDRL and works out KFLDIMX alone.
        val kfldimxAlone = steady || invert
        val files = copies(car, tmp)
        val (xdf, bin, logFiles) = files
        prepareLogs(logFiles)

        // ── mxt_optimize and the CLI's optimize, over their real routes ──
        val store = File(tmp, "store")
        createStore(store, car, files)
        val results: Map<String, JsonObject> = mapOf(
            "mxt_optimize" to MxTAgentEngine(store).use { it.optimize(files, null, steady, invert) },
            "optimize" to MxTAgentEngine(store).use { engine ->
                engine.open(files)
                val asked = listOfNotNull(
                    "--kfldimx-from-steady-duty".takeIf { steady }, "--invert-through-kfldrl".takeIf { invert }
                )
                val printed = capture(engine, *(listOf("optimize", "--dry-run", "--json") + asked).toTypedArray())
                Json.parseToJsonElement(printed).jsonObject.also {
                    assertTrue(it["ok"]!!.jsonPrimitive.boolean, printed)
                }
            },
        )

        // ── Boost Control and the Optimizer, on the same file and the real parses of the same logs ──
        val definitions = xdf.inputStream().use { XdfParser.parseToList(it).second }
        val tables = bin.inputStream().use { BinParser.parseToList(it, definitions) }
        val module = EcuModules.forPlatform(car.family)
        val profile = car.profile?.let { name -> ProfileCatalog.loadBundledProfiles().single { it.name == name } }
        fun table(slot: String) = assertNotNull(
            if (profile == null) module.mapCatalog.resolveCanonicalMap(slot, tables, false)
            else profile.mapDefinitions.getValue(slot).let { named ->
                tables.firstOrNull {
                    it.first.tableName == named.tableName && it.first.tableDescription == named.tableDescription
                }
            },
            "$slot is not in this definition",
        )
        val drl = table("KFLDRL")
        val imx = table("KFLDIMX")
        val calibration = FakeCalibrationRepository().apply {
            updateState { it.copy(tables = tables, tableDefinitions = definitions, binFile = bin, mapSource = bin) }
            assignSlot(CalibrationMapSlot.KFLDRL, drl)
            assignSlot(CalibrationMapSlot.KFLDIMX, imx)
        }
        val label = logFiles.first().name
        val logs = FakeLogSessionRepository().apply {
            nextLdrpidLogs = module.logs.parseLdrpidLogs(
                files = logFiles, label = label, emptyMessage = null,
                kfldimxXSlope = domain.model.ldrpid.BoostControlProposal.loadAxisSlope(imx), carIs5120 = carIs5120,
            )
            nextOptimizerLogs = module.logs.parseOptimizerLogs(files = logFiles, label = label, minThrottleAngle = 80.0)
        }
        val gateway = data.adapter.FileBinWriteGateway(
            writeTargetFlow = MutableStateFlow(data.project.draft.WriteTarget.Refused("read only")),
            knownDefinitionsProvider = { definitions },
        )
        val app = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(UnconfinedTestDispatcher()),
                    calibration = calibration,
                    binWriter = FakeBinWriteGateway(data.project.draft.WriteTarget.Refused("read only")),
                    workspace = FakeProjectWorkspaceRepository(
                        domain.port.ProjectWorkspaceState(openCarId = "car", openCarFamily = car.family, binFile = bin)
                    ),
                    logsFactory = { logs },
                ),
                module {
                    single<BinWriteGateway> { gateway }
                    scope<di.CarScopeOwner> { scoped<BinWriteGateway> { gateway } }
                },
            )
        )
        try {
            val context = data.project.CarContext.forPlatform(car.family)
            val (scope, _) = MxTKoin.openCarScope(app.koin, context, "one-boost-proposal-${car.partNumber}")
            val page = scope.get<LdrpidViewModel> { parametersOf(context) }
            page.setKfldimxFromSteadyDuty(steady)
            page.setInvertThroughKfldrl(invert)
            page.onToolLogsChanged("rev0:pull", logFiles, label, hasLogs = true)
            val shown = page.uiState.value
            val pageDrl = assertNotNull(shown.kfldrlMap, "Boost Control proposes no KFLDRL")
            val pageImx = assertNotNull(shown.kfldimxMap, "Boost Control proposes no KFLDIMX")
            assertEquals(car.linearizes && !kfldimxAlone, pageDrl.zAxis.differsFrom(drl.second), "whether these logs move KFLDRL")
            if (kfldimxAlone) assertTrue(pageImx.zAxis.differsFrom(imx.second), "the steady duty must move KFLDIMX")

            assertEquals(BoostControlMode.BOSCH_LINEARIZED_PID, shown.proposal?.strategy)

            val kfldimxByRoute = mutableMapOf<String, List<List<Double>>>()
            for ((route, headless) in results) {
                assertEquals("BOSCH_LINEARIZED_PID", headless["boost_control_mode"]!!.jsonPrimitive.content, route)
                assertEquals("default", headless["boost_control_mode_source"]!!.jsonPrimitive.content, route)
                val maps = headless["suggested_maps"]!!.jsonArray.map { it.jsonObject }.associate { map ->
                    map["map"]!!.jsonPrimitive.content to map["suggested_values"]!!.jsonArray.map { row ->
                        row.jsonArray.map { it.jsonPrimitive.double }
                    }
                }
                val offered = when {
                    kfldimxAlone -> listOf("KFLDIMX")
                    car.linearizes -> listOf("KFLDRL", "KFLDIMX")
                    else -> emptyList()
                }
                assertTrue(maps.keys.containsAll(offered), "$route offers ${maps.keys}")
                assertSame("$route KFLDRL", pageDrl, drl.second, reported = maps["KFLDRL"])
                assertSame("$route KFLDIMX", pageImx, imx.second, reported = maps["KFLDIMX"])
                val headlessImx = maps["KFLDIMX"] ?: imx.second.zAxis.rows()
                kfldimxByRoute[route] = headlessImx
            }
            checkKfldimx?.invoke(assertNotNull(shown.proposal), kfldimxByRoute)
            scope.close()
        } finally {
            app.close()
        }
    }

    private data class Files(val xdf: File, val bin: File, val logs: List<File>)

    private fun copies(car: Car, tmp: File) = Files(
        fixture(car.xdf).copyTo(File(tmp, "def.xdf")),
        fixture(car.bin).copyTo(File(tmp, "stock.bin")),
        car.logs.map { fixture(it).copyTo(File(tmp, File(it).name)) },
    )

    private fun createStore(root: File, car: Car, files: Files): ProjectStore {
        val projects = ProjectStore(root)
        val customer = projects.addCustomer("Tuner")
        projects.createCar(
            customerId = customer.id, name = CAR, family = car.family, stockBin = files.bin,
            definitions = CarDefinitions(xdf = files.xdf.absolutePath), profileName = car.profile, partNumber = car.partNumber,
        )
        return projects
    }

    private fun ProjectStore.updateSetup(change: (CarSetup) -> CarSetup) {
        updateCar(cars.value.single { it.name == CAR }.id) { it.copy(setup = change(it.setup)) }
    }

    private fun MxTAgentEngine.open(files: Files) {
        ok("mxt_project", buildJsonObject { put("action", "open_car"); put("car_name", CAR) })
        ok("mxt_logs", buildJsonObject {
            put("action", "load")
            putJsonArray("paths") { files.logs.forEach { add(it.absolutePath) } }
        })
    }

    private fun MxTAgentEngine.optimize(
        files: Files, boostControlMode: String?, steady: Boolean = false, invert: Boolean = false
    ): JsonObject {
        open(files)
        return ok("mxt_optimize", buildJsonObject {
            put("dry_run", true)
            boostControlMode?.let { put("boost_control_mode", it) }
            if (steady) put("kfldimx_from_steady_duty", true)
            if (invert) put("invert_through_kfldrl", true)
        })
    }

    private fun capture(engine: MxTAgentEngine, vararg args: String): String {
        val previous = System.out
        val buffer = ByteArrayOutputStream()
        System.setOut(PrintStream(buffer, true, Charsets.UTF_8))
        try {
            cli.runCli(args.toList().toTypedArray(), engine)
        } finally {
            System.setOut(previous)
        }
        return buffer.toString(Charsets.UTF_8).trim()
    }

    private fun assertSame(what: String, page: Map3d, file: Map3d, reported: List<List<Double>>?) {
        val other = reported ?: file.zAxis.rows()
        assertEquals(page.zAxis.size, other.size, "$what rows")
        page.zAxis.forEachIndexed { r, row ->
            assertEquals(row.size, other[r].size, "$what columns")
            row.forEachIndexed { c, value ->
                // Compare reported cells at JSON's four-decimal precision, including half-step ties.
                val expected = if (reported == null) value else round(value * 10_000) / 10_000
                assertEquals(expected, other[r][c], "$what [$r][$c]")
            }
        }
    }

    private fun Array<Array<Double>>.rows(): List<List<Double>> = map { it.toList() }

    private fun Array<Array<Double>>.differsFrom(map: Map3d): Boolean =
        indices.any { r -> this[r].indices.any { c -> kotlin.math.abs(this[r][c] - map.zAxis[r][c]) > 0.5 } }

    private fun MxTAgentEngine.ok(tool: String, args: JsonObject): JsonObject = callTool(tool, args).also {
        assertTrue(it["ok"]!!.jsonPrimitive.boolean, "$tool: $it")
    }

    /** The MED17 car is private: without its files the test is skipped, or fails where CI requires them. */
    private fun fixture(path: String): File =
        if (path.startsWith("example/med17/")) PrivateTestData.file(path)
        else File(System.getProperty("user.dir"), path).also { assertTrue(it.isFile, "missing $path") }

    private companion object {
        const val CAR = "Boost car"
    }
}
