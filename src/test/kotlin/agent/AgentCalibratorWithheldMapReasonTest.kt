package agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val PUBLIC_BIN = "binaries/me7/8D0907551M-0002.bin"
private const val PUBLIC_CSV = "example/me7/kp/8D0907551M-20190711.csv"

/**
 * #559: every ME7 and shared agent calibrator must report the missing/withheld map reason via
 * `MxTAgentEngine.mapNotFound(name)` and name the requested `map_name` when supplied.
 */
class AgentCalibratorWithheldMapReasonTest {

    private fun MxTAgentEngine.call(name: String, configure: JsonObjectBuilder.() -> Unit): JsonObject =
        callTool(name, buildJsonObject(configure))

    private fun MxTAgentEngine.calibrateMe7(calc: String, configure: JsonObjectBuilder.() -> Unit = {}): JsonObject =
        call("mxt_calibrate_me7") {
            put("calculator", calc)
            configure()
        }

    private fun assertRefused(expectedMessage: String, result: JsonObject) {
        assertEquals(false, result["ok"]!!.jsonPrimitive.boolean, "$result")
        assertEquals(expectedMessage, result["error"]!!.jsonPrimitive.content)
        assertEquals("IllegalArgumentException", result["code"]!!.jsonPrimitive.content)
    }

    /** Builds a WinOLS CSV where [withheld] names have a Grad C axis (withheld) and [present] names are valid maps. */
    private fun csvWith(dir: File, fileName: String, withheld: List<String>, present: List<String> = emptyList()): File {
        val lines = File(PUBLIC_CSV).readLines(Charsets.ISO_8859_1)
        val template = lines.single { it.startsWith("\"NLLM (") }
        val rows = buildList {
            add(lines.first())
            for (name in withheld) {
                add(template.replace("\"NLLM (AR 1A2D4)\"", "\"$name\""))
            }
            for (name in present) {
                add(
                    template.replace("\"NLLM (AR 1A2D4)\"", "\"$name\"")
                        .replace("\"Grad C\"", "\"U/min\""),
                )
            }
        }
        return File(dir, fileName).apply { writeText(rows.joinToString("\n"), Charsets.ISO_8859_1) }
    }

    @Test
    fun `ME7 calibrators report withheld map reasons and requested map names`(@TempDir dir: File) {
        val allWithheld = csvWith(
            dir,
            "me7_withheld.csv",
            withheld = listOf("MLHFM", "KFVPDKSD", "WDKUGDN", "KFLDRL", "FKKVS", "KFMIOP", "CUSTOM_MAP"),
        )
        MxTAgentEngine(storeRoot = File(dir, "store1")).use { engine ->
            val loaded = engine.call("mxt_load_ecu") {
                put("definition_path", allWithheld.absolutePath)
                put("bin_path", File(PUBLIC_BIN).absolutePath)
            }
            assertTrue(loaded["ok"]!!.jsonPrimitive.boolean, "$loaded")

            assertRefused("Map not found: MLHFM (no CSV temperature axis offset)", engine.calibrateMe7("mlhfm"))
            assertRefused(
                "Map not found: CUSTOM_MAP (no CSV temperature axis offset)",
                engine.calibrateMe7("mlhfm") { put("map_name", "CUSTOM_MAP") },
            )
            assertRefused("Map not found: KFVPDKSD (no CSV temperature axis offset)", engine.calibrateMe7("kfvpdksd"))
            assertRefused(
                "Map not found: CUSTOM_MAP (no CSV temperature axis offset)",
                engine.calibrateMe7("kfvpdksd") { put("map_name", "CUSTOM_MAP") },
            )
            assertRefused("Map not found: WDKUGDN (no CSV temperature axis offset)", engine.calibrateMe7("wdkugdn"))
            assertRefused(
                "Map not found: CUSTOM_MAP (no CSV temperature axis offset)",
                engine.calibrateMe7("wdkugdn") { put("map_name", "CUSTOM_MAP") },
            )
            assertRefused("Map not found: KFLDRL (no CSV temperature axis offset)", engine.calibrateMe7("ldrpid"))
            assertRefused("Map not found: FKKVS (no CSV temperature axis offset)", engine.calibrateMe7("fkkvs"))
            assertRefused(
                "Map not found: CUSTOM_MAP (no CSV temperature axis offset)",
                engine.calibrateMe7("fkkvs") { put("map_name", "CUSTOM_MAP") },
            )
            assertRefused("Map not found: KFMIOP (no CSV temperature axis offset)", engine.calibrateMe7("torque_monitor"))
        }

        // Secondary required maps: WDKUGDN present + KFWDKMSN withheld, KFLDRL present + KFLDIMX withheld.
        val secondaryWithheld = csvWith(
            dir,
            "me7_secondary.csv",
            withheld = listOf("KFWDKMSN", "KFLDIMX"),
            present = listOf("WDKUGDN", "KFLDRL"),
        )
        MxTAgentEngine(storeRoot = File(dir, "store2")).use { engine ->
            val loaded = engine.call("mxt_load_ecu") {
                put("definition_path", secondaryWithheld.absolutePath)
                put("bin_path", File(PUBLIC_BIN).absolutePath)
            }
            assertTrue(loaded["ok"]!!.jsonPrimitive.boolean, "$loaded")

            assertRefused("Map not found: KFWDKMSN (no CSV temperature axis offset)", engine.calibrateMe7("wdkugdn"))
            assertRefused("Map not found: KFLDIMX (no CSV temperature axis offset)", engine.calibrateMe7("ldrpid"))
        }
    }

    @Test
    fun `shared calibrators report withheld map reasons, requested map names, and kfmirl hint`(@TempDir dir: File) {
        val sharedWithheld = csvWith(
            dir,
            "shared_withheld.csv",
            withheld = listOf("KFMIOP", "KFMIRL", "KFZW", "KFZWOP", "CUSTOM_MAP"),
        )
        MxTAgentEngine(storeRoot = File(dir, "store3")).use { engine ->
            val loaded = engine.call("mxt_load_ecu") {
                put("definition_path", sharedWithheld.absolutePath)
                put("bin_path", File(PUBLIC_BIN).absolutePath)
            }
            assertTrue(loaded["ok"]!!.jsonPrimitive.boolean, "$loaded")

            assertRefused(
                "Map not found: KFMIOP (no CSV temperature axis offset)",
                engine.calibrateMe7("kfmiop") { put("target_map_mbar", 2500.0) },
            )
            assertRefused(
                "Map not found: CUSTOM_MAP (no CSV temperature axis offset)",
                engine.calibrateMe7("kfmiop") { put("map_name", "CUSTOM_MAP"); put("target_map_mbar", 2500.0) },
            )
            assertRefused("Map not found: KFMIRL (no CSV temperature axis offset)", engine.calibrateMe7("kfmirl"))
            assertRefused(
                "Map not found: CUSTOM_MAP (no CSV temperature axis offset)",
                engine.calibrateMe7("kfmirl") { put("map_name", "CUSTOM_MAP") },
            )
            assertRefused("Map not found: KFZW (no CSV temperature axis offset)", engine.calibrateMe7("kfzw"))
            assertRefused(
                "Map not found: CUSTOM_MAP (no CSV temperature axis offset)",
                engine.calibrateMe7("kfzw") { put("map_name", "CUSTOM_MAP") },
            )
            assertRefused("Map not found: KFZWOP (no CSV temperature axis offset)", engine.calibrateMe7("kfzwop"))
            assertRefused(
                "Map not found: CUSTOM_MAP (no CSV temperature axis offset)",
                engine.calibrateMe7("kfzwop") { put("map_name", "CUSTOM_MAP") },
            )
        }

        // KFMIRL present, KFMIOP withheld: keeps the "run kfmiop first" hint alongside the withheld reason.
        val kfmirlOnly = csvWith(
            dir,
            "kfmirl_only.csv",
            withheld = listOf("KFMIOP"),
            present = listOf("KFMIRL"),
        )
        MxTAgentEngine(storeRoot = File(dir, "store4")).use { engine ->
            val loaded = engine.call("mxt_load_ecu") {
                put("definition_path", kfmirlOnly.absolutePath)
                put("bin_path", File(PUBLIC_BIN).absolutePath)
            }
            assertTrue(loaded["ok"]!!.jsonPrimitive.boolean, "$loaded")

            assertRefused(
                "Map not found: KFMIOP (no CSV temperature axis offset) (run kfmiop first or ensure KFMIOP is in definitions)",
                engine.calibrateMe7("kfmirl"),
            )
        }
    }
}
