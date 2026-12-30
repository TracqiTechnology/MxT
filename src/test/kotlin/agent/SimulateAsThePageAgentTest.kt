package agent

import data.model.EcuPlatform
import data.parser.xdf.XdfParser
import data.profile.ConfigurationProfile
import data.profile.MapDefinitionRef
import data.project.Car
import data.project.CarDefinitions
import data.project.MapAssignment
import data.project.ProjectStore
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
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** `mxt_simulate` answers as the Simulate page does (#594, #620). Expected values are read off the files. */
class SimulateAsThePageAgentTest {

    private fun copy(dir: File, path: String, name: String = File(path).name) =
        File(path).also { assertTrue(it.isFile, "missing $it") }.copyTo(File(dir, name))

    private fun MxTAgentEngine.call(tool: String, vararg args: Pair<String, Any>): JsonObject =
        callTool(tool, buildJsonObject {
            for ((key, value) in args) when (value) {
                is Number -> put(key, value)
                is Boolean -> put(key, value)
                else -> put(key, value.toString())
            }
        }).also { assertTrue(it["ok"]!!.jsonPrimitive.boolean, "$it") }

    private fun names(list: kotlinx.serialization.json.JsonElement) =
        list.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }

    private fun named(list: kotlinx.serialization.json.JsonElement, name: String): JsonObject =
        assertNotNull(list.jsonArray.map { it.jsonObject }.singleOrNull { it["name"]!!.jsonPrimitive.content == name }, "$name in ${names(list)}")

    private fun strings(list: kotlinx.serialization.json.JsonElement) = list.jsonArray.map { it.jsonPrimitive.content }

    @Test
    fun `a changed map that the simulator does not read counts and is named`(@TempDir dir: File) {
        val xdf = copy(dir, XDF)
        val bin = copy(dir, BIN, "base.bin")
        // NLLM, the desired idle speed, at 0x19A7C, which the simulator does not read; and the second of the 16 cells
        // of LDRXN_1_A at 0x1DCF4, which can be measured.
        val candidate = File(dir, "candidate.bin")
        candidate.writeBytes(
            bin.readBytes().also {
                it[0x19A7C] = (it[0x19A7C] + 1).toByte()
                it[0x1DCF6] = (it[0x1DCF6] + 1).toByte()
            }
        )
        MxTAgentEngine(File(dir, "store")).use { engine ->
            engine.call("mxt_load_ecu", "definition_path" to xdf.absolutePath, "bin_path" to bin.absolutePath)
            fun simulate() = engine.call(
                "mxt_simulate", "base_bin" to bin.absolutePath, "candidate_bin" to candidate.absolutePath,
            )

            val answer = simulate()
            assertEquals(2, answer["changed_maps_count"]!!.jsonPrimitive.int)
            val changes = answer["map_changes"]!!.jsonArray.map { it.jsonObject }.associateBy { it["map"]!!.jsonPrimitive.content }
            // A settings block is named as the page names it, with no counts.
            assertEquals(setOf("map"), assertNotNull(changes["Idle speed: NLLM"], "$changes").keys)
            val ldrxn = assertNotNull(changes["LDRXN_1_A"], "$changes")
            assertEquals(1, ldrxn["changed_cells"]!!.jsonPrimitive.int)
            assertEquals(16, ldrxn["total_cells"]!!.jsonPrimitive.int)
            assertFalse(ldrxn["axis_changed"]!!.jsonPrimitive.boolean)

            // Written back on disk, with nothing told to the session: the next answer reads the file again.
            candidate.writeBytes(bin.readBytes())
            candidate.setLastModified(candidate.lastModified() + 2000)
            assertEquals(0, simulate()["changed_maps_count"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun `the answer says which maps came from the BIN and which figures rest on a default`(@TempDir dir: File) {
        val xdf = copy(dir, XDF)
        val bin = copy(dir, BIN)
        // KRKTE has no stand-in and KFURL has one.
        val without = File(dir, "without.xdf").apply {
            fun String.drop(element: String, title: String) =
                replace(Regex("""<$element\b(?:(?!</$element>).)*?<title>$title</title>.*?</$element>""", RegexOption.DOT_MATCHES_ALL), "")
            writeText(xdf.readText().drop("XDFCONSTANT", "KRKTE").drop("XDFTABLE", "KFURL"))
        }
        MxTAgentEngine(File(dir, "store")).use { engine ->
            fun coverage(definition: File): JsonObject {
                engine.call("mxt_load_ecu", "definition_path" to definition.absolutePath, "bin_path" to bin.absolutePath)
                return engine.call("mxt_simulate")
            }

            val whole = assertNotNull(coverage(xdf)["coverage"], "no coverage in the answer").jsonObject
            for (side in listOf("base", "candidate")) {
                val read = named(whole[side]!!.jsonObject["from_bin"]!!, "KRKTE")
                assertEquals("KRKTE", read["definition_name"]!!.jsonPrimitive.content)
                assertEquals("0x1c2bc", read["address_hex"]!!.jsonPrimitive.content.lowercase())
                assertTrue("KRKTE" !in names(whole[side]!!.jsonObject["defaulted"]!!))
            }

            val answer = coverage(without)
            val base = assertNotNull(answer["coverage"], "no coverage in the answer").jsonObject["base"]!!.jsonObject
            assertTrue("LAMBDA" in strings(named(base["not_modelled"]!!, "KRKTE")["figures"]!!))
            val defaulted = named(base["defaulted"]!!, "KFURL")
            assertTrue(defaulted["default_value"]!!.jsonPrimitive.content.isNotBlank())
            assertTrue("LOAD" in strings(defaulted["figures"]!!), "$defaulted")
            assertTrue("KRKTE" !in names(base["from_bin"]!!))
            assertTrue("KFURL" !in names(base["from_bin"]!!))
            assertTrue("LOAD" in strings(base["defaulted_figures"]!!))
            assertTrue("LOAD" in strings(answer["defaulted_figures"]!!))
            assertEquals(base["defaulted"]!!.jsonArray.size, base["defaulted_count"]!!.jsonPrimitive.int)
            assertEquals(base["from_bin"]!!.jsonArray.size, base["from_bin_count"]!!.jsonPrimitive.int)
            assertEquals(base["not_modelled"]!!.jsonArray.size, base["not_modelled_count"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun `the static chain reads the maps the car's own user profile names`(@TempDir dir: File) {
        val store = ProjectStore(File(dir, "store"))
        // LDRXNZK holds 99 % at every rpm of this BIN; LDRXN is above 109 % everywhere.
        store.saveUserProfile(
            ConfigurationProfile(name = "Mine", ecuPlatform = "ME7", mapDefinitions = mapOf("LDRXN" to MapDefinitionRef("LDRXNZK", "", "")))
        )
        val car = store.createCar(
            store.addCustomer("Shop").id, "S4", EcuPlatform.ME7, copy(dir, BIN), CarDefinitions(xdf = copy(dir, XDF).absolutePath),
            "Mine", null, profileSource = Car.USER_PROFILE,
        )
        MxTAgentEngine(File(dir, "store")).use { engine ->
            engine.call("mxt_project", "action" to "open_car", "car_id" to car.id)
            val answer = engine.call("mxt_simulate", "mode" to "static", "rpm" to 4000, "load" to 90)
            assertEquals(99.0, answer["ldrxn_target"]!!.jsonPrimitive.double, 0.05)
        }
    }

    /**
     * KFURL of this BIN differs between the 2 and 18 degree rows. The same drive logged under the column Setup → Log
     * Headers names, and under the usual `wnwsrm_w`, is one drive: the two answer alike.
     */
    @Test
    fun `the cam angle is read from the column Setup names`(@TempDir dir: File) {
        fun answer(name: String, column: String, named: String?): JsonObject {
            val root = File(dir, name)
            val store = ProjectStore(File(root, "store"))
            val car = store.createCar(
                store.addCustomer("Shop").id, "S4", EcuPlatform.ME7, copy(root, BIN),
                CarDefinitions(xdf = copy(root, XDF).absolutePath), Car.NO_PROFILE, null,
            )
            if (named != null) store.updateCar(car.id) {
                it.copy(setup = it.setup.copy(settings = ConfigurationProfile(name = it.name, ecuPlatform = "ME7", logHeaders = mapOf("INTAKE_CAM_ANGLE_HEADER" to named))))
            }
            File(store.revisionLogDir(car.id, 0), "pull.csv").writeText(
                "ME7Logger v1.20\nTimeStamp,nmot,wdkba,pus_w,pvdks_w,rlsol_w,rl_w,$column\nsec,1/min,%DK,mbar,mbar,%,%,degKW\n" +
                    (0 until 100).joinToString("\n") { "${it * 0.05},${2000 + it * 40},100,1013,1800,150,150,18" } + "\n"
            )
            return MxTAgentEngine(File(root, "store")).use { engine ->
                engine.call("mxt_project", "action" to "open_car", "car_id" to car.id)
                engine.call("mxt_simulate")
            }
        }

        fun figures(a: JsonObject) = listOf("peak_boost_mbar", "peak_hp", "mean_stft_pct")
            .map { a["base"]!!.jsonObject[it]!!.jsonPrimitive.double }

        val usual = answer("usual", "wnwsrm_w", null)
        val renamed = answer("renamed", "cam_kw", "cam_kw")
        val unnamed = answer("unnamed", "cam_kw", null)
        assertNotEquals(figures(usual), figures(unnamed), "the cam angle must change a figure here")
        assertEquals(figures(usual), figures(renamed))
    }

    /** A drive of 100 rows filed under Rev. 0, and a Rev. 1 with none. */
    private fun twoRevisions(dir: File): String {
        val store = ProjectStore(File(dir, "store"))
        val car = store.createCar(
            store.addCustomer("Shop").id, "S4", EcuPlatform.ME7, copy(dir, BIN),
            CarDefinitions(xdf = copy(dir, XDF).absolutePath), Car.NO_PROFILE, null,
        )
        File(store.revisionLogDir(car.id, 0), "pull.csv").writeText(drive())
        store.importRevision(car.id, File(dir, File(BIN).name), "Second", null, onTheCar = false)
        return car.id
    }

    private fun drive() =
        "ME7Logger v1.20\nTimeStamp,nmot,wdkba,pus_w,pvdks_w,rlsol_w,rl_w\nsec,1/min,%DK,mbar,mbar,%,%\n" +
            (0 until 100).joinToString("\n") { "${it * 0.05},${2000 + it * 40},100,1013,1800,150,150" } + "\n"

    /** A pull at 900 hPa with no barometer column, so the log itself does not say which scale it is in. */
    private fun halfScalePull() =
        "ME7Logger v1.20\nTimeStamp,nmot,wdkba,ldtvm,pvdks_w,plsol_w,rlsol_w,rl_w,gangi\nsec,1/min,%DK,%,mbar,mbar,%,%,\n" +
            (0 until 100).joinToString("\n") { "${it * 0.05},${2000 + it * 40},100,50,900,950,160,150,3" } + "\n"

    private fun samples(answer: JsonObject) = answer["calibrated_from_samples"]!!.jsonPrimitive.int

    @Test
    fun `loading a revision with no logs leaves the run with none`(@TempDir dir: File) {
        val car = twoRevisions(dir)
        MxTAgentEngine(File(dir, "store")).use { engine ->
            engine.call("mxt_project", "action" to "open_car", "car_id" to car, "revision" to 0)
            assertEquals(100, samples(engine.call("mxt_simulate")))

            val loaded = engine.call("mxt_logs", "action" to "load", "revision" to 1, "replace" to true)
            assertEquals(0, loaded["ecu_logs_loaded"]!!.jsonPrimitive.int)
            assertEquals(0, samples(engine.call("mxt_simulate")))
        }
    }

    @Test
    fun `a car opened with no logs reads none, however the action is written`(@TempDir dir: File) {
        val car = twoRevisions(dir)
        MxTAgentEngine(File(dir, "store")).use { engine ->
            engine.call("mxt_project", "action" to "OPEN_CAR", "car_id" to car, "revision" to 0, "load_logs" to false)
            assertEquals(0, samples(engine.call("mxt_simulate")))
        }
    }

    /**
     * Rev. 1 goes with another definition, whose Setup puts KFMIRL on a second table of the same bytes. The app switches to
     * that definition's assignments when it opens the revision.
     */
    @Test
    fun `a revision of another definition is read with that definition's map assignments`(@TempDir dir: File) {
        val store = ProjectStore(File(dir, "store"))
        val xdf = copy(dir, XDF)
        val bin = copy(dir, BIN)
        val kfmirl = Regex("""<XDFTABLE\b(?:(?!</XDFTABLE>).)*?<title>KFMIRL</title>.*?</XDFTABLE>""", RegexOption.DOT_MATCHES_ALL)
        val block = assertNotNull(kfmirl.find(xdf.readText())).value
        val other = File(dir, "other.xdf").apply {
            writeText(xdf.readText().replace(block, block + "\n" + block.replace("<title>KFMIRL</title>", "<title>KFMIRL_ALT</title>")))
        }
        val alternate = XdfParser.parseToList(other.inputStream()).second.single { it.tableName == "KFMIRL_ALT" }
        val car = store.createCar(
            store.addCustomer("Shop").id, "S4", EcuPlatform.ME7, bin, CarDefinitions(xdf = xdf.absolutePath), Car.NO_PROFILE, null,
        )
        val entry = store.addDefinition(
            car.id, CarDefinitions(xdf = other.absolutePath), maps = mapOf(
                CalibrationMapSlot.KFMIRL.storageKey to
                    MapAssignment(alternate.tableName, alternate.tableDescription, alternate.zAxis.unit)
            ),
        )
        store.importRevision(car.id, bin, "Second", null, onTheCar = false, definitionId = entry.id)

        MxTAgentEngine(File(dir, "store")).use { engine ->
            fun table(revision: Int): String {
                engine.call("mxt_project", "action" to "open_car", "car_id" to car.id, "revision" to revision)
                val base = engine.call("mxt_simulate")["coverage"]!!.jsonObject["base"]!!.jsonObject
                return named(base["from_bin"]!!, "KFMIRL")["definition_name"]!!.jsonPrimitive.content
            }
            assertEquals("KFMIRL_ALT", table(1))
            assertEquals("KFMIRL", table(0))
        }
    }

    /**
     * Rev. 1 is the public BIN patched for 5120 with the mode never turned on. Its drive holds 900 hPa with no barometer,
     * which is 1800 hPa on that BIN, as the app reads it.
     */
    @Test
    fun `a car's own logs are read in the scale the BIN of their revision is in`(@TempDir dir: File) {
        fun answer(name: String, turnedOn: Boolean): JsonObject {
            val root = File(dir, name)
            val store = ProjectStore(File(root, "store"))
            val car = store.createCar(
                store.addCustomer("Shop").id, "S4", EcuPlatform.ME7, copy(root, "example/me7/bin/8D0907551M-0002.bin"),
                CarDefinitions(xdf = copy(root, XDF).absolutePath), Car.NO_PROFILE, null,
            )
            store.importRevision(car.id, copy(root, "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin"), "5120", null, onTheCar = false)
            if (turnedOn) store.updateCar(car.id) { c ->
                c.copy(revisions = c.revisions.map { if (it.number == 1) it.copy(hack5120 = true) else it })
            }
            File(store.revisionLogDir(car.id, 1), "pull.csv").writeText(halfScalePull())
            return MxTAgentEngine(File(root, "store")).use { engine ->
                engine.call("mxt_project", "action" to "open_car", "car_id" to car.id, "revision" to 1)
                engine.call("mxt_simulate")
            }
        }

        fun figures(a: JsonObject) = listOf(a["base"], a["calibration_notes"], a["calibration_warnings"])
        assertEquals(figures(answer("turnedOn", true)), figures(answer("detected", false)))
    }

    /** The example drive of 30.12.2018 filed under the car, and the Zeitronix log of it loaded in the session. */
    @Test
    fun `a wideband log loaded on a car is read beside the car's own logs`(@TempDir dir: File) {
        val store = ProjectStore(File(dir, "store"))
        val car = store.createCar(
            store.addCustomer("Shop").id, "S4", EcuPlatform.ME7, copy(dir, "example/me7/bin/8D0907551M-0002.bin"),
            CarDefinitions(xdf = copy(dir, XDF).absolutePath), Car.NO_PROFILE, null,
        )
        File("example/me7/logs/me7/log_typical_20181230_101420.csv").copyTo(File(store.revisionLogDir(car.id, 0), "drive.csv"))
        val zeitronix = copy(dir, "example/me7/logs/ziet/zeitronix.csv")
        MxTAgentEngine(File(dir, "store")).use { engine ->
            engine.call("mxt_project", "action" to "open_car", "car_id" to car.id)
            fun measured(answer: JsonObject) = strings(answer["calibration_notes"]!!).filter { "lambda measured" in it }
            val before = engine.call("mxt_simulate")
            assertEquals(emptyList(), measured(before))

            engine.call("mxt_logs", "action" to "load", "afr_path" to zeitronix.absolutePath)
            val after = engine.call("mxt_simulate")
            assertEquals(listOf("Full-throttle lambda measured by a wideband on 795 of 795 rows."), measured(after))
            assertEquals(before["calibrated_from_samples"], after["calibrated_from_samples"])
        }
    }

    /** Two switch slots, a candidate that changes only the Ethanol 2 injector constant, and a drive logged in that slot. */
    @Test
    fun `a DS1 slot that is not named comes from the logs, and a named one overrides them`(@TempDir dir: File) {
        fun constant(title: String, address: Int) = """
            <XDFCONSTANT uniqueid="0x$address" flags="0x0"><title>$title</title>
              <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x${address.toString(16)}" mmedelementsizebits="16" />
              <units>ms/%</units><MATH equation="0.000111 * X"><VAR id="X" /></MATH></XDFCONSTANT>
        """
        val xdf = File(dir, "ds1.xdf").apply {
            writeText(
                """<XDFFORMAT version="1.50"><XDFHEADER><baseoffset>0</baseoffset></XDFHEADER>""" +
                    constant("KRKATEPFI Gasoline 0", 0x100) + constant("KRKATEPFI Ethanol 2", 0x102) + "</XDFFORMAT>"
            )
        }
        val bin = File(dir, "ds1.bin").apply {
            writeBytes(ByteArray(0x1000).also { bytes ->
                fun word(address: Int, value: Int) { bytes[address] = value.toByte(); bytes[address + 1] = (value shr 8).toByte() }
                word(0x100, 500)
                word(0x102, 800)
            })
        }
        val candidate = File(dir, "candidate.bin").apply {
            writeBytes(bin.readBytes().also { it[0x102] = 0x00; it[0x103] = 0x05 })
        }
        val log = File(dir, "drive.csv").apply {
            writeText(
                "DS1 firmware:1651-test,WUAZZZTEST0000002,VAG MED17_1_62,Modified,Last flash:test.bin\n" +
                    "Time(s),Eng spd(nmot_w)(1/min),Throttle(wdkba)(%DK),Load rel(rl_w)(%),Load tgt(rlsol_w)(%),Pres pre throt(pvdg1_w)(hPa),Pres tgt before throt(pvds_w)(hPa),Baro(pu_w)(hPa),Ethanol(ethanolpercent)(%),Map switch(mapswitch)(),Gear(gangi)()\n" +
                    (0 until 60).joinToString("\n") { "${it * 0.04},${2500 + it * 70},100,150,150,1800,1800,1010,85,2,3" } + "\n"
            )
        }
        MxTAgentEngine(File(dir, "store")).use { engine ->
            engine.call("mxt_load_ecu", "definition_path" to xdf.absolutePath, "bin_path" to bin.absolutePath, "platform" to "MED17")
            engine.call("mxt_logs", "action" to "load", "path" to log.absolutePath)
            fun stft(vararg args: Pair<String, Any>) = engine.call("mxt_simulate", "candidate_bin" to candidate.absolutePath, *args)
                .getValue("candidate").jsonObject.getValue("mean_stft_pct").jsonPrimitive.double

            val ethanol = stft("map_switch" to "Ethanol 2")
            val gasoline = stft("map_switch" to "Gasoline 0")
            assertNotEquals(ethanol, gasoline, "the two slots must give other figures here")
            assertEquals(ethanol, stft())
        }
    }

    /** Rev. 0 holds an ECU drive and Rev. 1 holds only a wideband CSV; replacing with Rev. 1 selects zero ECU logs. */
    @Test
    fun `loading a revision that holds only a wideband log leaves the run with no ECU samples`(@TempDir dir: File) {
        val car = twoRevisions(dir)
        val store = ProjectStore(File(dir, "store"))
        File("example/me7/logs/ziet/zeitronix.csv").copyTo(File(store.revisionLogDir(car, 1), "zeitronix.csv"))
        MxTAgentEngine(File(dir, "store")).use { engine ->
            engine.call("mxt_project", "action" to "open_car", "car_id" to car, "revision" to 0)
            assertEquals(100, samples(engine.call("mxt_simulate")))

            val loaded = engine.call("mxt_logs", "action" to "load", "revision" to 1, "replace" to true)
            assertEquals(0, loaded["ecu_logs_loaded"]!!.jsonPrimitive.int)
            assertEquals(1, loaded["afr_logs_loaded"]!!.jsonPrimitive.int)
            assertEquals(0, samples(engine.call("mxt_simulate")))
        }
    }

    @Test
    fun `expected_knock_held_as_logged reports ethanol, lambda, both and empty for mxt_simulate`(@TempDir dir: File) {
        fun constant(title: String, address: Int) = """
            <XDFCONSTANT uniqueid="0x$address" flags="0x0"><title>$title</title>
              <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x${address.toString(16)}" mmedelementsizebits="16" />
              <units>ms/%</units><MATH equation="0.000111 * X"><VAR id="X" /></MATH></XDFCONSTANT>
        """
        val xdf = File(dir, "ds1.xdf").apply {
            writeText(
                """<XDFFORMAT version="1.50"><XDFHEADER><baseoffset>0</baseoffset></XDFHEADER>""" +
                    constant("KRKATEPFI Gasoline 0", 0x100) + "</XDFFORMAT>"
            )
        }
        val bin = File(dir, "ds1.bin").apply {
            writeBytes(ByteArray(0x1000).also { bytes ->
                bytes[0x100] = (500 and 0xff).toByte()
                bytes[0x101] = (500 shr 8).toByte()
            })
        }
        // Eight WOT pulls on E85 with knock channels so KnockHistory has >= 8 cells near every speed.
        val header = "DS1 firmware:1651-test,WUAZZZTEST0000003,VAG MED17_1_62,Modified,Last flash:test.bin\n" +
            "Time(s),Eng spd(nmot_w)(1/min),Throttle(wdkba)(%DK),Load rel(rl_w)(%),Load tgt(rlsol_w)(%),Pres pre throt(pvdg1_w)(hPa),Pres tgt before throt(pvds_w)(hPa),Baro(pu_w)(hPa),Ethanol(ethanolpercent)(%),Ign ang(zwout)(deg),Knock ret(wkrv_1)(deg),Gear(gangi)()\n"
        val logFiles = (1..8).map { n ->
            File(dir, "pull$n.csv").apply {
                writeText(
                    header + (0 until 60).joinToString("\n") {
                        "${it * 0.04},${2500 + it * 70},100,150,150,1800,1800,1010,85,12.0,1.5,3"
                    } + "\n"
                )
            }
        }
        MxTAgentEngine(File(dir, "store")).use { engine ->
            engine.call("mxt_load_ecu", "definition_path" to xdf.absolutePath, "bin_path" to bin.absolutePath, "platform" to "MED17")
            engine.call("mxt_logs", "action" to "load", "path" to dir.absolutePath)
            assertEquals(logFiles.size, engine.call("mxt_status")["ecu_logs_count"]?.jsonPrimitive?.int ?: logFiles.size)

            fun held(vararg args: Pair<String, Any>): List<String> {
                val res = engine.call("mxt_simulate", *args)
                return strings(assertNotNull(res["expected_knock_held_as_logged"], "$res"))
            }

            assertEquals(emptyList(), held())
            // E50 differs by 35 % from logged E85, while MED17 closed-loop STFT absorbs the ~20 % stoich shift.
            assertEquals(listOf("ethanol"), held("ethanol_pct" to 50.0))
            // Injector ratio 0.70 exceeds MED17's ±25 % STFT clamp so lambda shifts > 0.02 with no ethanol override.
            assertEquals(listOf("lambda"), held("injector_flow_ratio" to 0.70))
            // E10 on E85 logs exceeds both the 5 % ethanol threshold and the ±25 % STFT clamp.
            assertEquals(listOf("lambda", "ethanol"), held("ethanol_pct" to 10.0))
        }
    }

    private companion object {
        const val XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
        const val BIN = "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"
    }
}
