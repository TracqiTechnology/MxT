package agent

import data.contract.Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import domain.model.boostrequest.LoadRequestFile
import domain.model.intaketemp.ColdLogs
import domain.model.logplotter.DerivedChannelIds
import kotlinx.serialization.json.JsonObject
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
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Per-BIN scaling in the headless engine, including legacy fallback for an ambiguous BIN. */
class Hack5120PerRevisionAgentTest {

    private class Session(val engine: MxTAgentEngine, val carId: String) {
        val store get() = engine.store
        fun call(tool: String, vararg args: Pair<String, Any>): JsonObject = engine.callTool(tool, buildJsonObject {
            for ((key, value) in args) if (value is Int) put(key, value) else put(key, value.toString())
        }).also { assertTrue(it["ok"]!!.jsonPrimitive.boolean, "$it") }

        fun project(action: String, vararg args: Pair<String, Any>) = call("mxt_project", "action" to action, *args)
        fun open(revision: Int) = project("open_car", "car_id" to carId, "revision" to revision)
        fun bin(revision: Int) = store.revisionBin(carId, revision)
        fun modes() = store.cars.value.single().revisions.associate { it.number to it.hack5120 }

        /** A pull at 900 hPa stored, with no barometer to tell the scale from. */
        fun log(revision: Int) = pull(File(store.revisionLogDir(carId, revision), "r$revision.csv"))
        fun pull(file: File) = ColdLogs.csv(file, ColdLogs.pull(5000.0, 20.0, n = 40, map = 900.0, request = 900.0), "pus")

        fun load(logs: List<File>) = AgentLogAndDynoService.setLogFiles(engine, logs, replace = true)
        fun boost() = engine.loadedLogTables.associate { t -> t.label to t.channels.single { it.id == DerivedChannelIds.REL_BOOST_MBAR }.values.max() }
    }

    /** With no [r1], the files disagree between their stock pressure maps and half-scale DSLGRAD. */
    private fun session(dir: File, r1: String? = null, set: Boolean = true, test: Session.() -> Unit) {
        val root = File(dir, "store")
        val store = ProjectStore(root)
        val base = File(STOCK).copyTo(File(dir, "stock.bin"))
        if (r1 == null) {
            val bytes = base.readBytes()
            // A 270.5 hPa/V MAP slope conflicts with the otherwise stock KFURL and KFPRG.
            bytes[0x13DEC] = 0xA0.toByte()
            bytes[0x13DED] = 0x43
            base.writeBytes(bytes)
        }
        val car = store.createCar(
            store.addCustomer("Shop").id, "S4", EcuPlatform.ME7, base,
            CarDefinitions(xdf = File(XDF).copyTo(File(dir, "551M.xdf")).absolutePath), Car.NO_PROFILE, null,
        )
        store.importRevision(car.id, r1?.let(::File) ?: base.copyTo(File(dir, "comparison.bin")), "Converted", null, onTheCar = false, parent = 0)
        store.updateCar(car.id) { it.copy(workingBin = store.revisionBin(car.id, 1).absolutePath, activeRevision = 1) }
        if (set) store.setHack5120(car.id, true)
        MxTAgentEngine(storeRoot = root).use { Session(it, car.id).test() }
    }

    @Test
    fun `it takes the mode of the revision or draft it opens`(@TempDir dir: File) = session(dir) {
        val listed = project("list_cars")["cars"]!!.jsonArray.single().jsonObject["revisions"]!!.jsonArray
            .associate { it.jsonObject["number"]!!.jsonPrimitive.int to it.jsonObject["hack_5120"]!!.jsonPrimitive.boolean }
        assertEquals(mapOf(0 to false, 1 to true), listed)

        open(0)
        assertFalse(engine.hack5120, "R0")
        open(1)
        assertTrue(engine.hack5120, "R1")
        assertFalse(engine.hack5120Of(bin(0)), "R0 beside R1 in a comparison")
        assertTrue(engine.hack5120Of(File(dir, "elsewhere.csv")), "a file from elsewhere follows the open BIN")
        assertNull(store.hack5120Of(store.cars.value.single(), File(STOCK)), "not one of the car's files")
    }

    @Test
    fun `a draft has its own mode, which finishing keeps and discarding drops`(@TempDir dir: File) = session(dir) {
        open(1)
        project("create_draft", "from_revision" to 0)
        assertFalse(engine.hack5120, "a draft of stock R0")
        store.setHack5120(carId, true)
        project("create_draft")
        assertTrue(engine.hack5120, "the ambiguous draft uses its saved mode")
        project("discard_draft")
        assertFalse(engine.hack5120, "back on R0")

        project("create_draft", "from_revision" to 0)
        store.setHack5120(carId, true)
        project("finish_draft", "name" to "Converted too")
        assertTrue(engine.hack5120)
        assertEquals(mapOf(0 to false, 1 to true, 2 to true), modes())
    }

    /** 900 hPa over the 1013.25 hPa the plotter takes without a barometer is -113.25; as a 5120 BIN's it is 1800 - 1013.25. */
    @Test
    fun `it reads each log in the mode of its revision, whichever is open`(@TempDir dir: File) = session(dir) {
        val logs = listOf(log(0), log(1))
        for (revision in 0..1) {
            open(revision)
            load(logs)
            assertEquals(-113.25, boost().getValue("r0.csv"), 0.01, "R$revision open")
            assertEquals(786.75, boost().getValue("r1.csv"), 0.01, "R$revision open")
        }
    }

    @Test
    fun `a loaded log from elsewhere is read again when a draft brings another mode`(@TempDir dir: File) = session(dir) {
        open(1)
        load(listOf(pull(File(dir, "elsewhere.csv")), log(1)))
        assertEquals(786.75, boost().getValue("elsewhere.csv"), 0.01, "R1 open")
        project("create_draft", "from_revision" to 0)
        assertEquals(-113.25, boost().getValue("elsewhere.csv"), 0.01, "a draft of stock R0")
        assertEquals(786.75, boost().getValue("r1.csv"), 0.01, "R1's own log")
    }

    /** R1's logs, at half the pressure, with stock R0 open. With a barometer channel a log tells its own scale: both ways must agree. */
    @Test
    fun `intake temperature reads each log in the mode of its revision`(@TempDir dir: File) = session(dir) {
        fun logs(folder: File, vararg without: String) = ColdLogs.density(0.002).mapIndexed { i, pull ->
            val stored = pull.map { it.copy(actualMapMbar = it.actualMapMbar / 2, requestedMapMbar = it.requestedMapMbar / 2, baroMbar = it.baroMbar / 2) }
            ColdLogs.csv(File(folder, "$i.csv"), stored, *without)
        }
        fun calibrated(logs: List<File>): JsonObject {
            open(0)
            load(logs)
            return call("mxt_calibrate_me7", "calculator" to "intake_temp")
        }
        val withBarometer = calibrated(logs(File(dir, "told")))
        val without = logs(store.revisionLogDir(carId, 1), "pus")
        assertEquals(withBarometer, calibrated(without))
        store.setHack5120(carId, false)
        assertNotEquals(withBarometer, calibrated(without))
    }

    @Test
    fun `it simulates each BIN in its own mode, whichever is open`(@TempDir dir: File) = session(dir) {
        fun compare() = call("mxt_simulate", "mode" to "plant", "base_bin" to bin(0).path, "candidate_bin" to bin(1).path)
        val logs = listOf(log(0), log(1))
        fun compareWithLogs(revision: Int): JsonObject {
            open(revision)
            load(logs)
            return compare()
        }
        assertEquals(compareWithLogs(0), compareWithLogs(1), "with logs of both")

        load(emptyList())
        val converted = compare()
        store.setHack5120(carId, false)
        val stock = compare()
        assertEquals(converted["base"], stock["base"])
        assertNotEquals(converted["candidate"], stock["candidate"])
    }

    @Test
    fun `boost request honors the passed scale when DSLGRAD alone indicates conversion`(@TempDir dir: File) =
        session(dir, set = false) {
            open(1)
            val stock = LoadRequestFile.resolve(EcuPlatform.ME7, engine.mapList, emptyMap(), engine.hack5120)
            store.setHack5120(carId, true)
            open(1)
            val converted = LoadRequestFile.resolve(EcuPlatform.ME7, engine.mapList, emptyMap(), engine.hack5120)
            val ad = 0x1BD2E
            val bytes = bin(1).readBytes()
            val raw = (bytes[ad].toInt() and 0xff) or ((bytes[ad + 1].toInt() and 0xff) shl 8)
            // KFPRG's first RPM word is 2720 at 0.25 rpm/word. Native Z resolution is 1/25.6 hPa.
            assertEquals(raw / 25.6, stock.kfprg(680.0), 0.1)
            assertEquals(raw / 12.8, converted.kfprg(680.0), 0.1)
        }

    @Test
    fun `intake temperature honors the passed scale when DSLGRAD alone indicates conversion`(@TempDir dir: File) =
        session(dir, set = false) {
            val physicalLogs = ColdLogs.density(0.002).mapIndexed { index, pull ->
                ColdLogs.csv(File(dir, "physical-$index.csv"), pull)
            }
            fun referencePressures() = call("mxt_calibrate_me7", "calculator" to "intake_temp")
                .getValue("cold_requests").jsonArray.map { it.jsonObject.getValue("reference_mbar").jsonPrimitive.double }

            open(1)
            load(physicalLogs)
            val stock = referencePressures()
            store.setHack5120(carId, true)
            open(1)
            load(physicalLogs)
            val converted = referencePressures()
            assertTrue(stock.isNotEmpty() && converted.isNotEmpty())
            assertNotEquals(stock, converted, "the same physical logs use each resolved map scale")
        }

    /** R1 is the public BIN patched for 5120, and nobody turned the mode on: only that BIN and its logs are read halved. */
    @Test
    fun `it detects a converted BIN by itself, for that revision only, and saves nothing`(@TempDir dir: File) = session(dir, r1 = PATCHED, set = false) {
        for (revision in 0..1) {
            open(revision)
            assertEquals(revision == 1, engine.hack5120)
            assertFalse(engine.hack5120Of(log(0)), "R0's log with R$revision open")
            assertTrue(engine.hack5120Of(log(1)), "R1's log with R$revision open")
        }
        assertEquals(mapOf<Int, Boolean?>(0 to false, 1 to false), modes())
    }

    @Test
    fun `optimizer keeps a stock BIN in stock scale while normalizing a half-scale log`(@TempDir dir: File) {
        fun log(baro: Double) = File(dir, "pull-$baro.csv").apply {
            writeText(buildString {
                appendLine("TIME,nmot,wdkba,ldtvm,pus_w,pvdks_w,gangi,plsol_w,pssol_w,rlsol_w,rl_w")
                repeat(10) { sample -> appendLine("$sample,3500,95,50,$baro,900,3,950,950,160,150") }
            })
        }
        val original = File(STOCK)
        val ambiguous = File(dir, "ambiguous.bin").apply {
            writeBytes(original.readBytes().apply {
                // A 270.5 hPa/V MAP slope beside the stock pressure-map words.
                this[0x13DEC] = 0xA0.toByte()
                this[0x13DED] = 0x43
            })
        }
        val half = log(506.5)
        MxTAgentEngine(storeRoot = File(dir, "store")).use { engine ->
            fun read(bin: File, file: File, fallback: Boolean = false): AgentOptimizerRunner.OptimizerLogs {
                val loaded = engine.loadEcu(buildJsonObject {
                    put("definition_path", File(XDF).absolutePath)
                    put("bin_path", bin.absolutePath)
                    put("hack_5120", fallback)
                })
                assertTrue(loaded["ok"]!!.jsonPrimitive.boolean)
                AgentLogAndDynoService.setLogFiles(engine, listOf(file), replace = true)
                return AgentOptimizerRunner.readOptimizerLogs(engine, 80.0).also {
                    assertNull(it.parsed.fatalError)
                    assertEquals(List(10) { 1800.0 }, it.parsed.me7FormatValues?.get(ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER))
                }
            }

            val stock = read(original, half)
            assertFalse(stock.hack5120)
            assertTrue(read(ambiguous, half).hack5120, "inconclusive BIN can use log scale")
            assertTrue(read(ambiguous, log(575.0), fallback = true).hack5120, "inconclusive log uses stored scale")
        }
    }

    private companion object {
        const val STOCK = "example/me7/bin/8D0907551M-0002.bin"
        const val PATCHED = "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin"
        const val XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
    }
}
