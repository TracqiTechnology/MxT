package replay

import agent.MxTAgentEngine
import data.logs.LogPlatformWarning
import data.model.EcuPlatform
import data.profile.ProfileCatalog
import data.project.Car
import data.project.CarContext
import data.project.CarDefinitions
import data.project.ProjectStore
import di.MxTKoin
import domain.model.logplotter.VehicleDynoProfile
import domain.model.simulator.plant.BinComparisonResult
import domain.port.CarLogLibraryRepository
import domain.port.SimulationLogRef
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.TestCarFixture
import ui.screens.logs.LogTool
import ui.screens.logs.resolveToolLogs
import ui.screens.simulator.SimulatorToolLogsInput
import ui.screens.simulator.SimulatorViewModel
import java.io.File
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The Simulate page and `mxt_simulate` on one car in one store: the same BINs, the same logs, the same profile. The car
 * has a user profile with another displacement than the bundled one of its name, and its drive and the wideband log of
 * that drive are filed under two revisions.
 */
class SimulatorAgentParityReplayTest : ReplayTestBase() {

    private class Car3(val root: File, val id: String)

    private fun car(dir: File, displacement: Double, savedDyno: Boolean = true): Car3 {
        val id = "$displacement-$savedDyno"
        val root = File(dir, "store-$id")
        val store = ProjectStore(root)
        fun copy(path: String, name: String = File(path).name) = ReplayFixtures.file(path).copyTo(File(dir, "$id-$name"))

        val bundled = ProfileCatalog.loadBundledProfiles().single { it.name == "Audi B5 S4 2.7T — MBox" }
        val profile = bundled.copy(primaryFueling = bundled.primaryFueling.copy(displacement = displacement))
        store.saveUserProfile(profile)
        val stock = copy("example/me7/bin/8D0907551M-0002.bin")
        val car = store.createCar(
            store.addCustomer("Shop").id, "S4", EcuPlatform.ME7, stock,
            CarDefinitions(xdf = copy("example/me7/xdf/8D0907551M-20190711.xdf").absolutePath), profile.name, null,
            profileSource = Car.USER_PROFILE,
        )
        // Rev. 1: LDRXN at 120 % at every rpm (raw 5120), and the desired idle speed, which the simulator does not read.
        val low = File(dir, "$id-low.bin").apply {
            writeBytes(stock.readBytes().also { bytes ->
                for (cell in 0 until 16) {
                    bytes[0x1DCF4 + 2 * cell] = 0x00
                    bytes[0x1DCF4 + 2 * cell + 1] = 0x14
                }
                bytes[0x19A7C] = (bytes[0x19A7C] + 1).toByte()
            })
        }
        store.importRevision(car.id, low, "Low load", null, onTheCar = false, parent = 0)
        store.updateCar(car.id) { saved ->
            saved.copy(
                workingBin = store.revisionBin(car.id, 1).absolutePath,
                activeRevision = 1,
                revisions = saved.revisions.map { it.copy(onTheCar = it.number == 0) },
                // Heavier and longer geared than the S4's preset, which a side that leaves the saved settings out would take.
                setup = saved.setup.copy(
                    feedForward = true,
                    dynoProfile = VehicleDynoProfile.B5_S4
                        .copy(curbWeightKg = 2400.0, finalDriveRatio = 3.2)
                        .takeIf { savedDyno },
                ),
            )
        }
        ReplayFixtures.file("example/me7/logs/me7/log_typical_20181230_101420.csv")
            .copyTo(File(store.revisionLogDir(car.id, 0), "drive.csv"))
        ReplayFixtures.file("example/me7/logs/ziet/zeitronix.csv")
            .copyTo(File(store.revisionLogDir(car.id, 1), "zeitronix.csv"))
        return Car3(root, car.id)
    }

    /** What the Simulate page shows for [car] as it opens: its logs as the screen hands them over, or with [logs] off none. */
    private fun page(
        car: Car3,
        logs: Boolean = true,
        checkPicker: ((ui.screens.logs.ToolLogs) -> Unit)? = null,
    ): BinComparisonResult {
        val fixture = TestCarFixture(root = car.root, deleteRootOnClose = false)
        fixture.controller.openCar(car.id)
        val open = assertNotNull(fixture.openCar)
        val context = CarContext.forCar(open)
        val (scope, _) = MxTKoin.openCarScope(fixture.koin, context)
        try {
            awaitFlow(fixture.calibration.state, "the BIN's maps") { state -> state.tables.any { it.first.tableName == "KFMIRL" } }
            val library = scope.get<CarLogLibraryRepository>()
            library.listCar(open)
            if (checkPicker != null) {
                awaitFlow(library.changes, "revision log analysis") { library.analysisSnapshot(open).ready }
            }
            val read = resolveToolLogs(open, LogTool.SIMULATOR, library)
            checkPicker?.invoke(read)
            fun refs(list: List<data.logs.StoredLog>) = list.map { SimulationLogRef(it.id, it.sha256, it.revision, it.file, kind = it.facts.kind) }
            return scope.get<SimulatorViewModel> { parametersOf(context) }.use { page ->
                page.onToolLogsChanged(
                    if (!logs) SimulatorToolLogsInput(read.reloads, customised = true, emptyList(), emptyMap())
                    else SimulatorToolLogsInput(read.reloads, read.customised, refs(read.logs), read.sameEcuAvailable.mapValues { refs(it.value) })
                )
                val state = awaitFlow(page.uiState, "Simulate comparison") { state ->
                    val samples = state.comparison?.plant?.summary?.totalSamples
                    state.errorMessage != null || (!state.isRunning && samples != null && (samples > 0) == logs)
                }
                assertNotNull(state.comparison, state.errorMessage)
            }
        } finally {
            scope.close()
            fixture.close()
        }
    }

    private fun agent(car: Car3, logs: Boolean = true): JsonObject = MxTAgentEngine(storeRoot = car.root).use { engine ->
        fun call(tool: String, args: Map<String, String>) =
            engine.callTool(tool, buildJsonObject { args.forEach { (k, v) -> put(k, v) } })
                .also { kotlin.test.assertTrue(it["ok"]!!.jsonPrimitive.boolean, "$it") }
        call("mxt_project", mapOf("action" to "open_car", "car_id" to car.id, "load_logs" to "$logs"))
        call("mxt_simulate", mapOf("mode" to "plant"))
    }

    private fun JsonObject.figure(side: String, key: String) = getValue(side).jsonObject.getValue(key).jsonPrimitive.double

    private fun assertSameFigures(page: BinComparisonResult, answer: JsonObject) {
        for ((side, result) in listOf("base" to page.baseResult, "candidate" to page.candidateResult)) {
            fun same(key: String, expected: Double, decimals: Int) {
                val actual = answer.figure(side, key)
                // The answer rounds to [decimals].
                kotlin.test.assertTrue(abs(expected - actual) <= 0.5 * Math.pow(10.0, -decimals.toDouble()) + 1e-9, "$side $key: page $expected, agent $actual")
            }
            same("peak_hp", result.metrics.peakPowerHp, 1)
            same("peak_boost_mbar", result.metrics.peakBoostMbar, 0)
            same("pull_time_sec", result.metrics.pullTimeSec, 3)
            same("worst_lean_lambda_error", result.metrics.worstLeanLambdaError, 4)
            same("mean_stft_pct", result.metrics.meanStftPct, 2)
            same("predicted_lambda_at_peak_hp", result.steps.maxBy { it.powerHp }.predictedLambda, 3)
        }
        val lean = page.candidateResult.metrics.worstLeanLambdaError - page.baseResult.metrics.worstLeanLambdaError
        assertEquals(lean, answer.figure("delta", "worst_lean_lambda_error_delta"), 0.0005 + 1e-9)
        assertEquals(page.plant.summary.totalSamples, answer.getValue("calibrated_from_samples").jsonPrimitive.double.toInt())
        val changed = page.mapChanges.map { it.mapName }
        assertEquals(changed.toSet(), answer.getValue("map_changes").jsonArray.map { it.jsonObject.getValue("map").jsonPrimitive.content }.toSet())
        kotlin.test.assertTrue(changed.any { it.endsWith("NLLM") }, "$changed")
    }

    @Test
    fun `the agent gives the page's power, boost and lambda from the car's logs`(@TempDir dir: File) {
        val car = car(dir, 3.1)
        val page = page(car)
        assertEquals(3.1, page.plant.baseCalibration.displacementLiters, 1e-9)

        val answer = agent(car)
        assertSameFigures(page, answer)
        // Nor can they agree on the preset: the same car with no settings saved fits another engine to its drive.
        val preset = agent(car(dir, 3.1, savedDyno = false))
        assertNotEquals(preset.figure("base", "peak_hp"), answer.figure("base", "peak_hp"))
    }

    @Test
    fun `page and agent skip the warned log in the automatic open revision fallback`(@TempDir dir: File) {
        val root = File(dir, "store")
        val store = ProjectStore(root)
        val bin = ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "stock.bin"))
        val xdf = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "stock.xdf"))
        val car = store.createCar(
            store.addCustomer("Shop").id, "S4", EcuPlatform.ME7, bin,
            CarDefinitions(xdf = xdf.absolutePath), Car.NO_PROFILE, null,
        )
        store.importRevision(car.id, bin, "Candidate", null, onTheCar = false, parent = 0)
        store.setActiveRevision(car.id, 1)
        fun drive(name: String, rows: Int, baro: Double, pressure: Double) =
            File(store.revisionLogDir(car.id, 1), name).apply {
                writeText(buildString {
                    appendLine("ME7Logger v1.20")
                    appendLine("TimeStamp,nmot,wdkba,pus_w,pvdks_w,rlsol_w,rl_w")
                    appendLine("sec,1/min,%DK,mbar,mbar,%,%")
                    repeat(rows) { appendLine("${it * 0.05},${2000 + it * 40},100,$baro,$pressure,150,150") }
                })
            }
        val normal = drive("normal.csv", 100, 1013.0, 1800.0)
        val half = drive("half-scale.csv", 60, 506.5, 900.0)
        val page = page(Car3(root, car.id)) { picker ->
            assertTrue(picker.sameEcuAvailable[0].isNullOrEmpty(), "no base logs")
            assertEquals(setOf(normal.name, half.name), picker.sameEcuAvailable.getValue(1).map { it.file.name }.toSet())
            assertEquals(mapOf("R1/${half.name}" to LogPlatformWarning.HALF_LOG), picker.otherPlatform)
            assertEquals(listOf(normal.name), picker.files.map { it.name })
        }
        assertEquals(100, page.plant.summary.totalSamples)

        MxTAgentEngine(storeRoot = root).use { engine ->
            fun call(tool: String, args: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
                engine.callTool(tool, buildJsonObject(args)).also { assertTrue(it.getValue("ok").jsonPrimitive.boolean, "$it") }
            call("mxt_project") { put("action", "open_car"); put("car_id", car.id); put("revision", 1) }
            val automatic = call("mxt_simulate") { put("mode", "plant") }
            assertEquals(100, automatic.getValue("calibrated_from_samples").jsonPrimitive.int, "agent automatic samples")
            assertEquals(page.baseResult.metrics.peakPowerHp, automatic.figure("base", "peak_hp"), 0.05 + 1e-9)
            assertEquals(page.candidateResult.metrics.peakPowerHp, automatic.figure("candidate", "peak_hp"), 0.05 + 1e-9)

            call("mxt_logs") {
                put("action", "load")
                put("paths", JsonArray(listOf(normal, half).map { JsonPrimitive(it.absolutePath) }))
            }
            val explicit = call("mxt_simulate") { put("mode", "plant") }
            assertEquals(160, explicit.getValue("calibrated_from_samples").jsonPrimitive.int, "agent explicit samples")
        }
    }

    /** Fitted to logs, the engine's power hardly depends on its displacement; with none it rests on it. */
    @Test
    fun `without logs the agent gives the page's figures for a profile of another displacement`(@TempDir dir: File) {
        val car = car(dir, 3.1)
        val page = page(car, logs = false)
        val answer = agent(car, logs = false)

        assertSameFigures(page, answer)
        // The same car at the bundled profile's 2.7 L gives other figures, so the two cannot agree on the default.
        assertNotEquals(agent(car(dir, 2.7), logs = false).figure("base", "peak_hp"), answer.figure("base", "peak_hp"))
    }
}
