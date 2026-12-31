package agent

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.MapAssignment
import data.project.ProjectStore
import domain.port.CalibrationMapSlot
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentWithheldBoostCompanionTest {
    @Test
    fun `withheld Setup P gain is absent for analysis and refuses an explicit write`(@TempDir dir: File) {
        val source = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf").readText()
        val secondD = source.lastIndexOf("<title>KFLDRQ2</title>")
        val gain = source.substring(secondD, source.indexOf("</XDFTABLE>", secondD))
        val withGain = File(dir, "canonical-p.xdf").apply {
            writeText(source.replace(gain, gain.replace("<title>KFLDRQ2</title>", "<title>KFLDRQ0</title>")
                .replace("0x1D8EE", "0x1D92E").replace("0.025000 * X", "0.050000 * X")))
        }
        val noGain = File(dir, "no-p.xdf").apply { writeText(source) }
        val pick = "Shop P gain"
        val csv = File(dir, "withheld.csv").apply {
            val template = File("example/me7/kp/8D0907551M-20190711.csv").readLines(Charsets.ISO_8859_1)
            val row = template.single { it.startsWith("\"NLLM (") }
                .replace("\"NLLM (AR 1A2D4)\"", "\"$pick\"")
                // Give the temperature axis an address the XDF cannot supply an offset for.
                .replace("\"0x1830a\"", "\"0x70000\"")
            writeText(listOf(template.first(), row).joinToString("\n"), Charsets.ISO_8859_1)
        }
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "stock.bin"))
        val log = File(dir, "boost.csv").apply {
            writeText(buildString {
                appendLine("TIME,nmot,wdkba,ldtvm,pus_w,pvdks_w,gangi,pssol_w,plsol_w,rlsol_w,rl_w,tans")
                var sample = 0
                for (rpm in listOf(3000, 4000, 5000)) repeat(15) {
                    appendLine("${sample++ * 0.05},$rpm,95,65,1000,1760,3,1800,1800,160,158,20")
                }
            })
        }
        val store = ProjectStore(File(dir, "store"))
        val customer = store.addCustomer("Shop").id
        fun car(title: String, xdf: File, assigned: Boolean) = store.createCar(
            customer, title, EcuPlatform.ME7, bin,
            CarDefinitions(xdf = xdf.absolutePath, winOlsCsv = csv.absolutePath.takeIf { assigned }),
            Car.NO_PROFILE, null,
            setup = CarSetup(maps = if (assigned) {
                mapOf(CalibrationMapSlot.KFLDRQ0.storageKey to MapAssignment(pick, "", "%"))
            } else emptyMap()),
        )
        val absent = car("No P gain", noGain, false)
        val picked = car("Withheld P gain", withGain, true)
        val canonical = car("Canonical P gain", withGain, false)
        MxTAgentEngine(storeRoot = store.root).use { engine ->
            fun open(car: Car) = engine.call("mxt_project") { put("action", "open_car"); put("car_id", car.id) }
                .also { assertTrue(it.getValue("ok").jsonPrimitive.boolean, "$it") }
            fun simulate() = engine.call("mxt_simulate") { put("mode", "pid"); put("target_mbar", 2300.0) }
            open(absent)
            val withoutGain = simulate()
            assertTrue(withoutGain.getValue("ok").jsonPrimitive.boolean, "$withoutGain")
            open(canonical)
            val withCanonicalGain = simulate()
            assertTrue(withCanonicalGain.getValue("ok").jsonPrimitive.boolean, "$withCanonicalGain")
            assertFalse(withoutGain == withCanonicalGain, "Canonical P gain must affect the simulated transient")
            open(picked)
            val created = engine.call("mxt_project") { put("action", "create_draft"); put("from_revision", 0) }
            assertTrue(created.getValue("ok").jsonPrimitive.boolean, "$created")
            val draft = File(created.getValue("draft_bin").jsonPrimitive.content)
            val before = draft.readBytes()
            val loaded = engine.call("mxt_logs") { put("action", "load"); put("path", log.absolutePath) }
            assertTrue(loaded.getValue("ok").jsonPrimitive.boolean, "$loaded")

            for (dryRun in listOf(false, true)) {
                val refused = engine.call("mxt_optimize") {
                    putJsonArray("targets") { add("KFLDRQ0") }
                    put("apply_to_draft", !dryRun)
                    put("dry_run", dryRun)
                }
                assertFalse(refused.getValue("ok").jsonPrimitive.boolean, "$refused")
                assertEquals("Map not found: Shop P gain (no CSV temperature axis offset)", refused.getValue("error").jsonPrimitive.content)
                assertContentEquals(before, draft.readBytes())
            }
            val optimized = engine.call("mxt_optimize") {
                put("kfldimx_from_steady_duty", true)
                put("tolerance_mbar", 50.0)
            }
            assertTrue(optimized.getValue("ok").jsonPrimitive.boolean, "$optimized")
            val suggestions = optimized.getValue("suggested_maps").jsonArray.map { it.jsonObject.getValue("map").jsonPrimitive.content }
            assertTrue("KFLDIMX" in suggestions, "$optimized")
            assertNull(engine.pendingProposals["KFLDRQ0"])
            assertEquals(withoutGain, simulate())
            assertContentEquals(before, draft.readBytes())
        }
    }

    private fun MxTAgentEngine.call(tool: String, args: JsonObjectBuilder.() -> Unit) =
        callTool(tool, buildJsonObject(args))
}
