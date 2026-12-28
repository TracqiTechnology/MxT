package agent

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AgentLdrpidTansCorrectionTest {
    @Test
    fun `agent LDRPID proposes the same maps for a cold sweep and its hand-corrected equivalent`(@TempDir dir: File) {
        fun sweep(name: String, temperature: Double, boostRatio: Double) = File(dir, name).apply {
            writeText(buildString {
                appendLine("TIME,nmot,wdkba,ldtvm,pus_w,pvdks_w,gangi,plsol_w,tans")
                var time = 0
                for (rpm in listOf(2200, 3200, 4200)) {
                    for ((duty, boost) in listOf(0 to 200, 30 to 450, 60 to 700, 90 to 1000)) {
                        repeat(16) {
                            appendLine("${time++},$rpm,95,$duty,1000,${1000 + boost * boostRatio},3,1700,$temperature")
                        }
                    }
                }
            })
        }
        val cold = sweep("cold.csv", -10.0, 1.0)
        val warm = sweep("warm.csv", 20.0, sqrt(263.15 / 293.15))
        MxTAgentEngine(storeRoot = File(dir, "store")).use { engine ->
            val loaded = engine.loadEcu(buildJsonObject {
                put("definition_path", File("example/me7/xdf/8D0907551M-20190711.xdf").absolutePath)
                put("bin_path", File("example/me7/bin/8D0907551M-0002.bin").absolutePath)
            })
            assertTrue(loaded["ok"]!!.jsonPrimitive.boolean, loaded.toString())
            fun calculate(file: File): Pair<Any?, Map<String, List<List<Double>>>> {
                AgentLogAndDynoService.setLogFiles(engine, listOf(file), replace = true)
                val result = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                    put("calculator", "ldrpid")
                    put("filter_transients", false)
                })
                assertTrue(result["ok"]!!.jsonPrimitive.boolean, result.toString())
                val tables = listOf("KFLDRL", "KFLDIMX").associateWith {
                    engine.pendingProposals.getValue(it).second.zAxis.map { row -> row.toList() }
                }
                return result["corrected_to_20c"] to tables
            }
            val (flag, actual) = calculate(cold)
            val (_, expected) = calculate(warm)
            expected.forEach { (map, rows) ->
                rows.forEachIndexed { r, row ->
                    row.forEachIndexed { c, value ->
                        assertEquals(value, actual.getValue(map)[r][c], 1e-6, "$map[$r,$c]")
                    }
                }
            }
            assertEquals("true", flag?.toString())
        }
    }
}
