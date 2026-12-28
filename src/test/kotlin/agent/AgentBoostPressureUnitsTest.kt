package agent

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AgentBoostPressureUnitsTest {
    @Test
    fun `diagnostics and spring pressure use physical units even when a 5120 file counts in halves`(@TempDir dir: File) {
        val log = File(dir, "diagnostic.csv").apply {
            writeText(buildString {
                appendLine("TIME,nmot,wdkba,ldtvm,pus_w,pvdks_w,gangi,plsol_w")
                repeat(30) { sample -> appendLine("$sample,3500,95,50,506.5,900,3,950") }
            })
        }
        MxTAgentEngine(storeRoot = File(dir, "store")).use { engine ->
            val loaded = engine.loadEcu(buildJsonObject {
                put("definition_path", File("example/me7/xdf/8D0907551M-20190711.xdf").absolutePath)
                put("bin_path", File("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin").absolutePath)
            })
            assertTrue(loaded["ok"]!!.jsonPrimitive.boolean)
            assertTrue(loaded["hack_5120"]!!.jsonPrimitive.boolean)
            AgentLogAndDynoService.setLogFiles(engine, listOf(log), replace = true)
            val result = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "ldrpid")
                put("wastegate_spring_psi", 4.0)
            })
            assertTrue(result["ok"]!!.jsonPrimitive.boolean, result.toString())
            val row = result["diagnostics"]!!.jsonArray.map { it.jsonObject }.single { it["samples"]!!.jsonPrimitive.int > 0 }
            assertEquals(100.0, row["mean_abs_boost_err_mbar"]!!.jsonPrimitive.content.toDouble())
            assertEquals(0.0, row["within_tolerance_pct"]!!.jsonPrimitive.content.toDouble())
        }
    }
}
