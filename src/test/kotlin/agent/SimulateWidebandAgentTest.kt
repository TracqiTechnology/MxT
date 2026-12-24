package agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The headless simulator on the example drive of 30.12.2018, whose 795 full-throttle rows the Zeitronix log beside it covers. */
class SimulateWidebandAgentTest {

    @Test
    fun `a wideband log loaded after the first run gives the drive its lambda`(@TempDir dir: File) {
        fun copy(path: String) = File(path).also { assertTrue(it.isFile, "missing $it") }.copyTo(File(dir, File(path).name))
        val xdf = copy("example/me7/xdf/8D0907551M-20190711.xdf")
        val bin = copy("example/me7/bin/8D0907551M-0002.bin")
        val drive = copy("example/me7/logs/me7/log_typical_20181230_101420.csv")
        val zeitronix = copy("example/me7/logs/ziet/zeitronix.csv")
        MxTAgentEngine(storeRoot = File(dir, "store")).use { engine ->
            fun call(tool: String, vararg args: Pair<String, String>, replace: Boolean = true): JsonObject =
                engine.callTool(tool, buildJsonObject { for ((k, v) in args) put(k, v); put("replace", replace) }).also { assertTrue(it["ok"]!!.jsonPrimitive.boolean, "$it") }
            fun measured() = call("mxt_simulate", "mode" to "plant")["calibration_notes"]!!.jsonArray.map { it.jsonPrimitive.content }.filter { "lambda measured" in it }

            call("mxt_load_ecu", "definition_path" to xdf.absolutePath, "bin_path" to bin.absolutePath)
            AgentLogAndDynoService.setLogFiles(engine, listOf(drive), replace = true)
            assertEquals(emptyList(), measured())
            call("mxt_logs", "action" to "load", "afr_path" to zeitronix.absolutePath, replace = false)
            assertEquals(listOf("Full-throttle lambda measured by a wideband on 795 of 795 rows."), measured())
        }
    }
}
