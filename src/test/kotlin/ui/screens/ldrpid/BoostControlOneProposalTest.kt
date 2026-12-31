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
        assertOneProposal(car, tmp, steady = true) { proposal, valuesByRoute ->
            // Raw CSV: throttle >= 80, pvdks_w above pus_w and within 30 of plsol_w (else plsol),
            // then nearest rpm and plsolr_w (else request minus pus_w). The ten rows in [3750,4250)
            // at 1000 hPa are 1658-59, 1661-62 and 6582-87 of log_typical_20190120_150427.csv.
            // 10.1563 actuator duty inverts to 3.23449 controller duty on KFLDRL's 0-31.40 span.
            // BIN tables at 0x19709 and 0x1978E give 6.08-6.40 points of KFLDIOPU + signed LDIATA.
            // Every remainder is negative. The file word at 0x1D70A is LE 18 31: 12568 * 0.005 = 62.84.
            // The 3500/5500 maxima come from me7logger.csv:850 and log_typical_20200922_105012.csv:8235
            // after subtracting the terms in controller space, mapping forward and adding 8%.
            val imx = proposal.kfldimx
            val pressure = imx.xAxis.indexOfFirst { kotlin.math.abs(it - 1000.0) < 0.1 }
            assertTrue(pressure >= 0, "stock KFLDIMX has a 1000 hPa column")
            data class Expected(val rpm: Double, val duty: String, val samples: Int)
            val expected = listOf(Expected(3500.0, "96.68", 2), Expected(4000.0, "62.84", 0), Expected(5500.0, "81.47", 7))
            assertAll(expected.flatMap { (rpm, duty, count) ->
                val row = imx.yAxis.indexOf(rpm)
                assertTrue(row >= 0, "stock KFLDIMX has a $rpm rpm row")
                val samples = proposal.kfldimxSampleCounts[row][pressure]
                (valuesByRoute + ("Boost Control" to imx.zAxis.rows())).map { (route, values) ->
                    {
                        assertEquals(duty, String.format(Locale.ROOT, "%.2f", values[row][pressure]),
                            "$route, $rpm rpm at 1000 hPa (page samples: $samples)")
                    }
                } + listOf({ assertEquals(count, samples, "$rpm rpm at 1000 hPa samples") })
            })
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
        checkKfldimx: ((domain.model.ldrpid.BoostControlProposal.Proposal, Map<String, List<List<Double>>>) -> Unit)? = null,
    ) {
        // Either tick keeps the file's KFLDRL and works out KFLDIMX alone.
        val kfldimxAlone = steady || invert
        val files = copies(car, tmp)
        val (xdf, bin, logFiles) = files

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
                kfldimxXSlope = domain.model.ldrpid.BoostControlProposal.loadAxisSlope(imx), carIs5120 = false,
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
                assertSame("$route KFLDRL", pageDrl, maps["KFLDRL"] ?: drl.second.zAxis.rows())
                val headlessImx = maps["KFLDIMX"] ?: imx.second.zAxis.rows()
                assertSame("$route KFLDIMX", pageImx, headlessImx)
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

    private fun assertSame(what: String, page: Map3d, other: List<List<Double>>) {
        assertEquals(page.zAxis.size, other.size, "$what rows")
        page.zAxis.forEachIndexed { r, row ->
            assertEquals(row.size, other[r].size, "$what columns")
            row.forEachIndexed { c, value ->
                // mxt_optimize reports four decimals.
                assertEquals(value, other[r][c], 5e-5, String.format(Locale.ROOT, "%s [%d][%d]", what, r, c))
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
