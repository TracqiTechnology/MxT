package agent

import data.model.EcuPlatform
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentOptimizerWarningsTest {
    private val columns = listOf("TIME", "nmot", "wdkba", "ldtvm", "pus_w", "pvdks_w", "gangi", "plsol_w", "pssol_w", "rlsol_w", "rl_w")

    private fun pull(dir: File, name: String, missing: String? = null) = File(dir, name).apply {
        parentFile.mkdirs()
        val indices = columns.indices.filter { columns[it] != missing }
        writeText(buildString {
            appendLine(indices.joinToString(",") { columns[it] })
            repeat(10) { sample ->
                val row = listOf(sample, 3300 + sample * 40, 95, 50, 1013, 1800, 3, 1850, 1850, 160, 150)
                appendLine(indices.joinToString(",") { row[it].toString() })
            }
        })
    }

    private fun withOptimizer(dir: File, platform: EcuPlatform, check: ((List<File>) -> JsonObject) -> Unit) {
        val fixture = when (platform) {
            EcuPlatform.ME7 -> "me7/xdf/8D0907551M-20190711.xdf" to "me7/bin/8D0907551M-0002.bin"
            EcuPlatform.MED9 -> "med9/1K090711S.xdf" to "med9/MED9_STOCK.bin"
            else -> error("Expected an ME7-style optimizer")
        }
        val xdf = File("example/${fixture.first}").copyTo(File(dir, "test.xdf"))
        val bin = File("example/${fixture.second}").copyTo(File(dir, "test.bin"))
        MxTAgentEngine(storeRoot = File(dir, "store")).use { engine ->
            fun call(tool: String, args: JsonObjectBuilder.() -> Unit) = engine.callTool(tool, buildJsonObject(args))
            val loaded = call("mxt_load_ecu") {
                put("platform", platform.name)
                put("definition_path", xdf.absolutePath)
                put("bin_path", bin.absolutePath)
            }
            assertTrue(loaded.getValue("ok").jsonPrimitive.boolean, "$loaded")
            check { files ->
                val logs = call("mxt_logs") {
                    put("action", "load")
                    put("paths", JsonArray(files.map { JsonPrimitive(it.absolutePath) }))
                }
                assertTrue(logs.getValue("ok").jsonPrimitive.boolean, "$logs")
                call("mxt_optimize") {}
            }
        }
    }

    private fun checkWarnings(dir: File, platform: EcuPlatform) {
        val complete = pull(dir, "revisions/R0/logs/pull.csv")
        val missingLoad = pull(dir, "no-requested-load.csv", "rlsol_w")
        withOptimizer(dir, platform) { optimize ->
            val alone = optimize(listOf(missingLoad))
            assertFalse(alone.getValue("ok").jsonPrimitive.boolean, "$alone")
            val error = alone.getValue("error").jsonPrimitive.content
            assertTrue("No usable log data" in error && "no-requested-load.csv lacks rlsol_w" in error, error)

            val pair = optimize(listOf(complete, missingLoad))
            assertTrue(pair.getValue("ok").jsonPrimitive.boolean, "$pair")
            assertEquals(10, pair.getValue("wot_samples").jsonPrimitive.int)
            val warnings = pair.getValue("warnings").jsonArray.map { it.jsonPrimitive.content }
            assertEquals(1, warnings.count { "Skipped no-requested-load.csv: lacks rlsol_w." in it }, "$warnings")

            val all = optimize(listOf(
                complete,
                missingLoad,
                pull(dir, "no-duty.csv", "ldtvm"),
                pull(dir, "no-throttle.csv", "wdkba"),
                pull(dir, "no-baro.csv", "pus_w"),
                pull(dir, "revisions/R1/logs/pull.csv", "rl_w"),
                pull(dir, "revisions/R2/logs/pull.csv", "pssol_w"),
            ))
            assertTrue(all.getValue("ok").jsonPrimitive.boolean, "$all")
            assertEquals(10, all.getValue("wot_samples").jsonPrimitive.int)
            val omissions = all.getValue("warnings").jsonArray.map { it.jsonPrimitive.content }
                .single { it.startsWith("Skipped ") }
            for ((name, column) in listOf(
                "no-requested-load.csv" to "rlsol_w",
                "no-duty.csv" to "ldtvm",
                "no-throttle.csv" to "wdkba",
                "no-baro.csv" to "pus_w",
                "R1/pull.csv" to "rl_w",
                "R2/pull.csv" to "pssol_w",
            )) {
                assertTrue("Skipped $name: lacks $column." in omissions, omissions)
            }
            assertFalse("R0/pull.csv" in omissions, omissions)
            assertFalse(dir.absolutePath in omissions, omissions)

            val duplicateWithComplete = optimize(listOf(complete, pull(dir, "revisions/R3/logs/pull.csv", "rlsol_w")))
            assertTrue(duplicateWithComplete.getValue("ok").jsonPrimitive.boolean, "$duplicateWithComplete")
            assertEquals(10, duplicateWithComplete.getValue("wot_samples").jsonPrimitive.int)
            val duplicateWarning = duplicateWithComplete.getValue("warnings").jsonArray.map { it.jsonPrimitive.content }
                .single { it.startsWith("Skipped ") }
            assertTrue("Skipped R3/pull.csv: lacks rlsol_w." in duplicateWarning, duplicateWarning)
            assertFalse("R0/pull.csv" in duplicateWarning, duplicateWarning)
        }
    }

    @Test
    fun `ME7 optimizer names each incomplete log and its missing column`(@TempDir dir: File) =
        checkWarnings(dir, EcuPlatform.ME7)

    @Test
    fun `MED9 optimizer names each incomplete log and its missing column`(@TempDir dir: File) =
        checkWarnings(dir, EcuPlatform.MED9)
}
