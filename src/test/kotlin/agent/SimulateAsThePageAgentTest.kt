package agent

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.profile.MapDefinitionRef
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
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

    private fun strings(list: kotlinx.serialization.json.JsonElement) = list.jsonArray.map { it.jsonPrimitive.content }

    @Test
    fun `a changed map that the simulator does not read counts and is named`(@TempDir dir: File) {
        val xdf = copy(dir, XDF)
        val bin = copy(dir, BIN, "base.bin")
        // NLLM, the desired idle speed: six 8-bit cells at 0x19A7C, 10 rpm per count.
        val candidate = File(dir, "candidate.bin")
        candidate.writeBytes(bin.readBytes().also { it[0x19A7C] = (it[0x19A7C] + 1).toByte() })
        MxTAgentEngine(File(dir, "store")).use { engine ->
            engine.call("mxt_load_ecu", "definition_path" to xdf.absolutePath, "bin_path" to bin.absolutePath)
            fun simulate() = engine.call(
                "mxt_simulate", "base_bin" to bin.absolutePath, "candidate_bin" to candidate.absolutePath,
            )

            val answer = simulate()
            assertEquals(1, answer["changed_maps_count"]!!.jsonPrimitive.int)
            val change = answer["map_changes"]!!.jsonArray.single().jsonObject
            assertEquals("NLLM", change["map"]!!.jsonPrimitive.content)
            assertEquals(1, change["changed_cells"]!!.jsonPrimitive.int)
            assertEquals(6, change["total_cells"]!!.jsonPrimitive.int)
            assertEquals(10.0, change["max_signed_delta"]!!.jsonPrimitive.double, 1e-9)
            assertFalse(change["axis_changed"]!!.jsonPrimitive.boolean)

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
        val withoutInjectorConstant = File(dir, "no-krkte.xdf").apply {
            writeText(
                xdf.readText().replace(Regex("""<XDFCONSTANT\b(?:(?!</XDFCONSTANT>).)*?<title>KRKTE</title>.*?</XDFCONSTANT>""", RegexOption.DOT_MATCHES_ALL), "")
            )
        }
        MxTAgentEngine(File(dir, "store")).use { engine ->
            fun coverage(definition: File): JsonObject {
                engine.call("mxt_load_ecu", "definition_path" to definition.absolutePath, "bin_path" to bin.absolutePath)
                return engine.call("mxt_simulate")
            }

            val whole = coverage(xdf)["coverage"]!!.jsonObject
            for (side in listOf("base", "candidate")) {
                val read = whole[side]!!.jsonObject["from_bin"]!!.jsonArray.map { it.jsonObject }
                    .single { it["name"]!!.jsonPrimitive.content == "KRKTE" }
                assertEquals("KRKTE", read["definition_name"]!!.jsonPrimitive.content)
                assertEquals("0x1c2bc", read["address_hex"]!!.jsonPrimitive.content.lowercase())
                assertTrue("KRKTE" !in names(whole[side]!!.jsonObject["defaulted"]!!))
            }

            val answer = coverage(withoutInjectorConstant)
            val base = answer["coverage"]!!.jsonObject["base"]!!.jsonObject
            val defaulted = base["defaulted"]!!.jsonArray.map { it.jsonObject }
                .single { it["name"]!!.jsonPrimitive.content == "KRKTE" }
            assertTrue(defaulted["default_value"]!!.jsonPrimitive.content.isNotBlank())
            assertTrue("LAMBDA" in strings(defaulted["figures"]!!), "$defaulted")
            assertTrue("KRKTE" !in names(base["from_bin"]!!))
            assertTrue("LAMBDA" in strings(base["defaulted_figures"]!!))
            assertTrue("LAMBDA" in strings(answer["defaulted_figures"]!!))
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

    /** Two switch slots with other injector constants, and a drive logged in slot Ethanol 2. */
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
            fun stft(vararg args: Pair<String, Any>) =
                engine.call("mxt_simulate", *args)["base"]!!.jsonObject["mean_stft_pct"]!!.jsonPrimitive.double

            val ethanol = stft("map_switch" to "Ethanol 2")
            val gasoline = stft("map_switch" to "Gasoline 0")
            assertNotEquals(ethanol, gasoline, "the two slots must give other figures here")
            assertEquals(ethanol, stft())
        }
    }

    private companion object {
        const val XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
        const val BIN = "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"
    }
}
