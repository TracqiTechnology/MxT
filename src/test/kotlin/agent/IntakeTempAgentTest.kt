package agent

import data.model.EcuPlatform
import data.parser.xdf.XdfParser
import data.profile.ConfigurationProfile
import data.project.Car
import data.project.CarDefinitions
import data.project.MapAssignment
import data.project.ProjectStore
import domain.model.intaketemp.ColdLogs
import domain.port.CalibrationMapSlot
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
import replay.RawXdf
import replay.SweepOracles
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `mxt_calibrate_me7` with `intake_temp`, read back from the draft's bytes; IntakeTempCalibratorTest derives the numbers. */
class IntakeTempAgentTest {
    private val stock = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")

    private fun <T> onStock(tmp: File, definition: File = xdf, platform: String = "ME7", change: (ByteArray) -> Unit = {}, test: (MxTAgentEngine, File) -> T): T {
        val bin = File(tmp, "stock.bin").also { it.parentFile.mkdirs() }
        bin.writeBytes(stock.readBytes().also(change))
        val draft = File(tmp, "draft.bin")
        return MxTAgentEngine(File(tmp, "store")).use { engine ->
            val loaded = engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", definition.absolutePath); put("bin_path", bin.absolutePath); put("platform", platform)
                put("create_draft", true); put("draft_path", draft.absolutePath)
            })
            assertTrue(loaded.ok, "$loaded")
            test(engine, draft)
        }
    }

    private val JsonObject.ok get() = this["ok"]!!.jsonPrimitive.boolean
    private fun MxTAgentEngine.intakeTemp(peak: Double? = null, apply: Boolean = false, dryRun: Boolean = false) = callTool("mxt_calibrate_me7", buildJsonObject {
        put("calculator", "intake_temp"); put("apply_to_draft", apply); put("dry_run", dryRun); if (peak != null) put("peak_load_pct", peak)
    })

    @Test
    fun `ME7 intake_temp refuses a MED17 car before proposing or writing`(@TempDir tmp: File) =
        onStock(tmp, platform = "MED17") { engine, draft ->
            val bytes = draft.readBytes()
            val proposals = engine.pendingProposals.toMap()
            val result = engine.intakeTemp(apply = true)
            assertEquals(false, result.ok)
            assertEquals("intake_temp is for ME7 only; this is MED17.", result.getValue("error").jsonPrimitive.content)
            assertEquals(proposals, engine.pendingProposals)
            assertContentEquals(bytes, draft.readBytes())
        }

    /**
     * The 2017 XDF points LDORXN and eight other maps at 0x197B6; the ECU reads them on the boost maps' engine speeds at
     * 0x10085 (count 08, then 19 26 32 3f 4b 64 7d 96 x 40 rpm), where the 2019 XDF has them. KFLDHBN's 5000 and 6000 rpm
     * rows start with 71 and 6d, so 5200 rpm is 113 - 4 / 5 = 112.2 counts.
     */
    @Test
    fun `intake_temp reads the profile's renamed columns on a car without saved settings`(@TempDir dir: File) {
        val store = ProjectStore(File(dir, "store"))
        val names = mapOf(
            "RPM_COLUMN_HEADER" to "CustomRpm",
            "THROTTLE_PLATE_ANGLE_HEADER" to "PlateAngle",
            "INTAKE_TEMPERATURE_HEADER" to "ChargeTemp",
        )
        store.saveUserProfile(ConfigurationProfile(name = "Custom logging", ecuPlatform = "ME7", logHeaders = names))
        val definition = xdf.copyTo(File(dir, "definition.xdf"))
        val car = store.createCar(
            store.addCustomer("Shop").id, "S4", EcuPlatform.ME7, stock.copyTo(File(dir, "stock.bin")),
            CarDefinitions(xdf = definition.absolutePath), "Custom logging", null, profileSource = Car.USER_PROFILE,
        )
        store.updateCar(car.id) { it.copy(setup = it.setup.copy(settings = null)) }
        val log = File(dir, "cold.csv").apply {
            writeText("TIME,CustomRpm,PlateAngle,ChargeTemp,rl_w,pus_w,pvdks_w,dwkrz_1\n")
            appendText((0 until 16).joinToString("") { "${it / 10.0},4000,100,10,130,1000,1600,3\n" })
        }
        MxTAgentEngine(store.root).use { engine ->
            val opened = engine.callTool("mxt_project", buildJsonObject { put("action", "open_car"); put("car_id", car.id) })
            assertTrue(opened.ok, "$opened")
            assertTrue(engine.callTool("mxt_logs", buildJsonObject { put("action", "load"); put("path", log.absolutePath) }).ok)
            val answer = engine.intakeTemp()
            assertTrue(answer.ok, "$answer")
            assertEquals(16, answer.getValue("cold_full_pedal_samples").jsonPrimitive.int)
        }
    }

    @Test
    fun `an engine speed moved through the 2017 XDF takes every map along that the ECU reads there`(@TempDir tmp: File) =
        onStock(tmp, File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")) { engine, draft ->
            val shown = engine.callTool("mxt_inspect_map", buildJsonObject { put("action", "get"); put("map_name", "LDORXN") })
            assertEquals(
                setOf("KFLDIOPU", "TLDIAPN", "TLDOBN", "KFLDRQ2", "TABLDOBN", "TLDOBAN", "KFLDHBN", "KFLDHBN_PSI", "KFLDHBN_mBar", "LDPBN", "RLKRLDA"),
                shown["shared_axis_tables"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
            )
            val written = engine.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "LDORXN")
                put("x_axis", kotlinx.serialization.json.JsonArray(listOf(1000, 1520, 2000, 2520, 3000, 4000, 5200, 6000).map { kotlinx.serialization.json.JsonPrimitive(it) }))
                put("confirm_shared_axes", true)
            })
            assertTrue(written.ok, "$written")
            val now = draft.readBytes()
            assertEquals(130, now[0x1008B].toInt() and 0xFF, "5200 rpm")
            assertEquals(112, now[0x19816 + 6 * 8].toInt(), "KFLDHBN at 5200 rpm")
            assertContentEquals(stock.readBytes().copyOfRange(0x197B6, 0x197BE), now.copyOfRange(0x197B6, 0x197BE), "KFLDRXO's engine speeds")
        }

    /**
     * The same stock file through the 2017 XDF, which lists KFURL and KFPRG only for the 5120 hPa sensor. It rounds KFTARX's
     * and KFPBRK's factors to 0.000031, 1.6 % high, so the loads are 135.0 and 127.6 % x 1.0158, and with KFURL and
     * KFPRG in the ECU's scale the formula gives 1569.5 and 1385.9 hPa.
     */
    @Test
    fun `intake_temp asks for the same pressures through the 2017 XDF`(@TempDir tmp: File) =
        onStock(tmp, File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")) { engine, _ ->
            val looked = engine.intakeTemp()
            assertTrue(looked.ok, "$looked")
            val at5000 = looked["cold_requests"]!!.jsonArray.map { it.jsonObject }.single { it["rpm"]!!.jsonPrimitive.double == 5000.0 }
            assertEquals(137.1, at5000["reference_load_pct"]!!.jsonPrimitive.double, 0.06)
            assertEquals(1569.5, at5000["reference_mbar"]!!.jsonPrimitive.double, 1.0)
            assertEquals(129.6, at5000["cold_load_pct"]!!.jsonPrimitive.double, 0.06)
            assertEquals(1385.9, at5000["cold_mbar"]!!.jsonPrimitive.double, 1.0)
        }

    /** The loads at 0x100FF are 13 24 36 52 67 83 99 130 161 193 224 255 x 0.75 % ([replay.Kfzw16BitOnly] has the rest). */
    @Test
    fun `an ignition map whose load axis MxT had to find is named with the maps on that axis`(@TempDir tmp: File) =
        onStock(tmp, replay.Kfzw16BitOnly.copyTo(File(tmp, "16bit.xdf"))) { engine, draft ->
            fun onAxisOf(map: String) = engine.callTool("mxt_inspect_map", buildJsonObject { put("action", "get"); put("map_name", map) })["shared_axis_tables"]!!
                .jsonArray.map { it.jsonPrimitive.content }.toSet()
            val onLoad = setOf("KFZW", "KFZW2", "KFZWMS", "KFDZK", "KFSWKFZK")
            for (map in onLoad) assertEquals(onLoad - map, onAxisOf(map).filter { it in onLoad }.toSet(), map)

            val before = draft.readBytes()
            val load = listOf(13, 24, 36, 52, 67, 83, 99, 130, 161, 193, 224, 240).map { kotlinx.serialization.json.JsonPrimitive(it * 0.75) }
            val refused = engine.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "KFZWMS"); put("x_axis", kotlinx.serialization.json.JsonArray(load)); put("confirm_shared_axes", false)
            })
            assertTrue(!refused.ok, "$refused")
            assertContentEquals(before, draft.readBytes())
            val written = engine.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "KFZWMS"); put("x_axis", kotlinx.serialization.json.JsonArray(load)); put("confirm_shared_axes", true)
            })
            assertTrue(written.ok, "$written")
            val now = draft.readBytes()
            assertEquals(240, now[0x100FF + 11].toInt() and 0xff, "the last load")
            // 240 is 16 / 31 of the way from 224 to 255, and a count of these maps is 0.75 degrees.
            for ((name, z) in listOf("KFZW" to 0x11C72, "KFZW2" to 0x11D32)) for (row in 0 until 16) {
                val at = z + row * 12
                val expected = before[at + 10] + (before[at + 11] - before[at + 10]) * 16 / 31.0
                assertTrue(kotlin.math.abs(now[at + 11] - expected) <= 1.0, "$name row $row at full load: ${now[at + 11]}, not $expected")
            }
        }

    @Test
    fun `intake_temp reports the cold requests and writes them to the draft`(@TempDir tmp: File) = onStock(tmp) { engine, draft ->
        val looked = engine.intakeTemp()
        assertTrue(looked.ok, "$looked")
        val at5000 = looked["cold_requests"]!!.jsonArray.map { it.jsonObject }.single { it["rpm"]!!.jsonPrimitive.double == 5000.0 }
        fun value(key: String) = at5000[key]!!.jsonPrimitive.double
        assertEquals(135.0, value("reference_load_pct"), 0.06)
        assertEquals(1570.0, value("reference_mbar"), 1.0)
        assertEquals(127.6, value("cold_load_pct"), 0.06)
        assertEquals(1388.0, value("cold_mbar"), 1.0)
        assertEquals(145.25, value("proposed_cold_load_pct"), 0.06)
        assertEquals("same boost", at5000["limited_by"]!!.jsonPrimitive.content)
        assertContentEquals(stock.readBytes(), draft.readBytes(), "looking writes nothing")

        val applied = engine.intakeTemp(peak = 137.0, apply = true)
        assertTrue(applied.ok && applied["write_result"]!!.jsonObject.ok, "$applied")
        val raw = RawXdf(xdf)
        val kftarx = raw.tables.first { it.name == "KFTARX" }
        val ldiata = raw.tables.first { it.name == "LDIATA" }
        val now = draft.readBytes()
        assertEquals(137.0 / 135.003, kftarx.z.values(now)[6][0], 6e-5)
        assertEquals(137.0 / 139.011, kftarx.z.values(now)[4][0], 6e-5)
        assertTrue(ldiata.z.values(now).flatten()[0] < -4.0)
        val companion = raw.tables.first { it.name == "KFTARXZK" }
        assertTrue(SweepOracles.nonChecksumChangedOffsets(stock.readBytes(), now).all { it in kftarx.z.bytes!! || it in companion.z.bytes!! || it in ldiata.z.bytes!! })
    }

    @Test
    fun `torque_monitor puts KFMI_UM on the rescaled KFMIOP`(@TempDir tmp: File) = onStock(tmp) { engine, draft ->
        fun run(calculator: String, apply: Boolean, vararg numbers: Pair<String, Double>) = engine.callTool("mxt_calibrate_me7", buildJsonObject {
            put("calculator", calculator); put("apply_to_draft", apply); numbers.forEach { (k, v) -> put(k, v) }
        })
        fun JsonObject.changes() = this["tables"]!!.jsonArray.associate { it.jsonObject["map"]!!.jsonPrimitive.content to it.jsonObject["changed_cells"]!!.jsonPrimitive.content.toInt() }
        assertEquals(mapOf("KFMI_UM" to 0, "KFMIZUFIL" to 0, "KFMIZUOF" to 0, "KFZW_UM" to 0), run("torque_monitor", apply = true).changes(), "stock fits")
        assertContentEquals(stock.readBytes(), draft.readBytes())

        val rescaled = run("kfmiop", apply = true, "target_map_mbar" to 4000.0, "target_boost_mbar" to 3800.0)
        assertTrue(rescaled.ok && "torque_monitor" in rescaled["next"]!!.jsonPrimitive.content, "$rescaled")
        assertTrue("Written with it: KFMDS, KFMRES, KFMRESK, KFDMDARO and KFDMDADP × " in rescaled["torque_reference"]!!.jsonPrimitive.content && "MDNORM 600 → " in rescaled["torque_reference"]!!.jsonPrimitive.content, "$rescaled")
        val norm = RawXdf(xdf).tables.first { it.name == "MDNORM" }.z.values(draft.readBytes())[0][0]
        assertTrue("MDNORM 600 → ${norm.toInt()} Nm" in rescaled["torque_reference"]!!.jsonPrimitive.content && norm > 800, "$norm Nm: $rescaled")
        val before = draft.readBytes()
        val applied = run("torque_monitor", apply = true)
        assertTrue(applied.ok && applied["write_result"]!!.jsonObject.ok && applied.changes().getValue("KFMI_UM") > 0, "$applied")
        val raw = RawXdf(xdf)
        raw.tables.first { it.name == "KFMI_UM" }.assertFollows(raw.tables.first { it.name == "KFMIOP" }, before, draft.readBytes(), "draft")
        fun pending() = engine.callTool("mxt_status", buildJsonObject {})["pending_proposals"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("KFMI_UM" in pending(), "${pending()}")
        run("torque_monitor", apply = false)
        assertTrue("KFMI_UM" !in pending(), "KFMI_UM fits and is still proposed: ${pending()}")
    }

    /** The 5120 file is the stock tune with its pressures halved; the XDF has Setup's KFURL for it with the scale 0.00000229 rounded to 0.000003. */
    @Test
    fun `intake_temp on a stored 5120 car does not take the rounded scale of Setup's KFURL`(@TempDir tmp: File) {
        val bin = File("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin").copyTo(File(tmp, "5120.bin"))
        val store = ProjectStore(File(tmp, "store"))
        val car = store.createCar(
            customerId = store.addCustomer("Tuner").id, name = "S4", family = EcuPlatform.ME7, stockBin = bin,
            definitions = CarDefinitions(xdf = xdf.absolutePath), profileName = Car.NO_PROFILE, partNumber = null
        )
        val rounded = xdf.inputStream().use { XdfParser.parseToList(it) }.second.single { it.tableName == "KFURL" && "2x value" in it.tableDescription }
        store.updateCar(car.id) {
            it.copy(hack5120 = true, setup = it.setup.copy(maps = mapOf(CalibrationMapSlot.KFURL.storageKey to MapAssignment(rounded.tableName, rounded.tableDescription, rounded.zAxis.unit))))
        }
        MxTAgentEngine(File(tmp, "store")).use { engine ->
            val opened = engine.callTool("mxt_project", buildJsonObject { put("action", "open_car"); put("car_id", car.id) })
            assertTrue(opened.ok, "$opened")
            val looked = engine.intakeTemp()
            assertTrue(looked.ok, "$looked")
            val at5000 = looked["cold_requests"]!!.jsonArray.map { it.jsonObject }.single { it["rpm"]!!.jsonPrimitive.double == 5000.0 }
            assertEquals(1570.0, at5000["reference_mbar"]!!.jsonPrimitive.double, 1.0)
        }
    }

    /**
     * Logs that say something about each limit, read from ME7Logger files: cold knock at 4000 rpm, 19.5 ms of injection at
     * 130 % and 5000 rpm (85 % of 24 ms are 20.4 ms, 136 %), and boost over the request at 3000 rpm with KFLDRL shut.
     */
    @Test
    fun `intake_temp writes what the loaded logs allow`(@TempDir tmp: File) {
        val raw = RawXdf(xdf)
        val duty = raw.tables.first { it.name == "KFLDRL" }.z
        val kftarx = raw.tables.first { it.name == "KFTARX" }.z
        // 95 % at 1000 to 3500 rpm: 19000 x 0.005, two bytes with the low one first.
        fun shut(bytes: ByteArray) { for (i in 0 until 100) { bytes[duty.address!! + 2 * i] = (19000 and 255).toByte(); bytes[duty.address + 2 * i + 1] = (19000 shr 8).toByte() } }
        val logs = File(tmp, "logs")
        ColdLogs.turbo.forEachIndexed { i, samples -> ColdLogs.csv(File(logs, "turbo$i.csv"), samples) }
        ColdLogs.csv(File(logs, "shut.csv"), ColdLogs.shut(3000.0, request = 1700.0))
        ColdLogs.csv(File(logs, "knock.csv"), ColdLogs.pull(4000.0, 2.0, knock = 3.75))
        ColdLogs.csv(File(logs, "fuel.csv"), ColdLogs.pull(5000.0, 25.0, ti = 19.5))
        onStock(tmp, change = ::shut) { engine, draft ->
            val before = draft.readBytes()
            assertTrue(duty.values(before)[8].all { it == 95.0 }, "the fixture's KFLDRL is shut at 3000 rpm")
            assertTrue(engine.callTool("mxt_logs", buildJsonObject { put("action", "load"); put("path", logs.absolutePath) }).ok)
            val dry = engine.intakeTemp(dryRun = true)
            assertTrue(dry.ok, "$dry")
            assertContentEquals(before, draft.readBytes(), "a dry run writes nothing")
            val applied = engine.intakeTemp(apply = true)
            assertTrue(applied.ok && applied["write_result"]!!.jsonObject.ok, "$applied")
            val limits = applied["cold_requests"]!!.jsonArray.map { it.jsonObject }.associate { it["rpm"]!!.jsonPrimitive.double to it["limited_by"]!!.jsonPrimitive.content }
            assertEquals("knock", limits[4000.0])
            assertEquals("injectors", limits[5000.0])
            val now = draft.readBytes()
            assertEquals(1.0, kftarx.values(now)[5][0], 1e-9)
            assertEquals(136.0 / 135.003, kftarx.values(now)[6][0], 1e-3)
            assertEquals(duty.values(before), duty.values(now), "KFLDRL is not this page's")
        }
    }

    /** 1.5° at 25 °C and 4.5° at 45 °C, both at 4000 rpm and 150 % load: 3.0° goes to KFZWWLNM, once. */
    @Test
    fun `intake_temp takes the same logs' knock out of KFZWWLNM once, however often it is run`(@TempDir tmp: File) {
        val logs = File(tmp, "logs")
        ColdLogs.csv(
            File(logs, "warm.csv"),
            ColdLogs.pull(4000.0, 25.0, load = 150.0, knock = 1.5) + ColdLogs.pull(4000.0, 45.0, load = 150.0, knock = 4.5),
        )
        onStock(tmp) { engine, draft ->
            assertTrue(engine.callTool("mxt_logs", buildJsonObject { put("action", "load"); put("path", logs.absolutePath) }).ok)
            fun timingCells(run: JsonObject) = run["tables"]!!.jsonArray.map { it.jsonObject }
                .single { it["map"]!!.jsonPrimitive.content.startsWith("KFZWWLNM") }["changed_cells"]!!.jsonPrimitive.double
            val first = engine.intakeTemp(apply = true)
            assertTrue(first.ok, "$first")
            assertTrue(timingCells(first) > 0, "$first")
            val written = draft.readBytes()

            val again = engine.intakeTemp(apply = true)
            assertTrue(again.ok, "$again")
            assertEquals(0.0, timingCells(again))
            assertContentEquals(written, draft.readBytes())
        }
    }

    @Test
    fun `intake_temp refuses what it cannot answer and leaves the draft alone`(@TempDir tmp: File) {
        onStock(File(tmp, "peak")) { engine, draft ->
            val low = engine.intakeTemp(peak = 20.0, apply = true)
            assertTrue(!low.ok && "50 to 480" in "$low", "$low")
            assertContentEquals(stock.readBytes(), draft.readBytes())
        }
        val elsewhere = ColdLogs.kftarxElsewhere(xdf, File(tmp, "elsewhere.xdf"))
        onStock(File(tmp, "axis"), elsewhere) { engine, draft ->
            val axis = engine.intakeTemp(apply = true)
            assertTrue(!axis.ok && "0x1BDB6" in "$axis", "$axis")
            assertContentEquals(stock.readBytes(), draft.readBytes())
        }
        onStock(File(tmp, "family"), platform = "MED9") { engine, draft ->
            val family = engine.intakeTemp(apply = true)
            assertTrue(!family.ok && "ME7" in "$family", "$family")
            assertContentEquals(stock.readBytes(), draft.readBytes())
        }
    }
}
