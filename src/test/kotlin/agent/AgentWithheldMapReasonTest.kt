package agent

import cli.runCli
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val CSV = "example/me7/kp/8D0907551M-20190711.csv"
private const val KP = "example/me7/kp/8D0907551M-20190711.kp"
private const val BIN = "binaries/me7/8D0907551M-0002.bin"

/** NLLM's x axis is in Grad C and [CSV] has no offset for it, so it is withheld unless another definition has it. */
private const val NLLM_WITHHELD = "Map not found: NLLM (no CSV temperature axis offset)"

class AgentWithheldMapReasonTest {
    private fun MxTAgentEngine.call(name: String, configure: JsonObjectBuilder.() -> Unit): JsonObject =
        callTool(name, buildJsonObject(configure))

    private fun MxTAgentEngine.ok(name: String, configure: JsonObjectBuilder.() -> Unit): JsonObject =
        call(name, configure).also { assertTrue(it.succeeded, "$it") }

    private val JsonObject.succeeded get() = this["ok"]!!.jsonPrimitive.boolean

    private fun MxTAgentEngine.load(definition: File) =
        ok("mxt_load_ecu") { put("definition_path", definition.absolutePath); put("bin_path", File(BIN).absolutePath) }

    private fun MxTAgentEngine.inspect(action: String, map: String) =
        call("mxt_inspect_map") { put("action", action); put("map_name", map); put("x", 0); put("y", 0) }

    private fun MxTAgentEngine.exportCsv(dir: File, map: String) = call("mxt_export") {
        put("kind", "map_csv")
        put("map_name", map)
        put("output_path", File(dir, "map.csv").absolutePath)
    }

    private fun assertRefused(message: String, result: JsonObject) {
        assertEquals(false, result.succeeded, "$result")
        assertEquals(message, result["error"]!!.jsonPrimitive.content)
        assertEquals("IllegalArgumentException", result["code"]!!.jsonPrimitive.content)
    }

    private fun car(root: File, definitions: CarDefinitions): String {
        val store = ProjectStore(root)
        return store.createCar(
            store.addCustomer("Shop").id, "S4", EcuPlatform.ME7, File(BIN), definitions, Car.NO_PROFILE, null,
        ).id
    }

    private fun MxTAgentEngine.open(carId: String) =
        ok("mxt_project") { put("action", "open_car"); put("car_id", carId) }

    /** A CSV with one map that is no temperature map, and none of the three the public CSV withholds. */
    private fun otherCsv(dir: File) = File(dir, "other.csv").apply {
        writeText(
            """
            "ID","Address","Name","Size","Organization","Description","Units","X Address","Y Address","X Units","Y Units","Scale","X Scale","Y Scale","Value min","Value max"
            "NMAX","0x10000","Engine speed limit","1x1","8 Bit","-","U/min","-","-","-","-","40.0","1.0","1.0","0.0","0.0"
            """.trimIndent(),
            Charsets.ISO_8859_1,
        )
    }

    /** The public CSV's header, its NLLM row, and [copies] of that row with another name and no temperature axis. */
    private fun nllmCsv(dir: File, vararg copies: Pair<String, String>) = File(dir, "nllm.csv").apply {
        val lines = File(CSV).readLines(Charsets.ISO_8859_1)
        val nllm = lines.single { it.startsWith("\"NLLM (") }
        val others = copies.map { (id, description) ->
            nllm.replace("\"NLLM (AR 1A2D4)\"", "\"$id\"")
                .replace("\"8 Bit\",\"-\"", "\"8 Bit\",\"$description\"")
                .replace("\"Grad C\"", "\"U/min\"")
        }
        writeText((listOf(lines.first(), nllm) + others).joinToString("\n"), Charsets.ISO_8859_1)
    }

    private fun MxTAgentEngine.write(map: String) =
        call("mxt_write_map") { put("map_name", map); put("dry_run", true) }

    @Test
    fun `every read, write and export of a withheld map says why it is not there`(@TempDir dir: File) {
        MxTAgentEngine(storeRoot = File(dir, "store")).use { engine ->
            engine.load(File(CSV))

            for (action in listOf("get", "cell", "lookup", "axis")) {
                assertRefused(NLLM_WITHHELD, engine.inspect(action, "NLLM"))
            }
            assertRefused(NLLM_WITHHELD, engine.inspect("get", " nllm "))
            assertRefused(NLLM_WITHHELD, engine.call("mxt_write_map") { put("map_name", "NLLM"); put("dry_run", true) })
            assertRefused(NLLM_WITHHELD, engine.exportCsv(dir, "NLLM"))
        }
    }

    @Test
    fun `a car whose only definition is the CSV says why a map is not there`(@TempDir dir: File) {
        val root = File(dir, "store")
        val carId = car(root, CarDefinitions(winOlsCsv = File(CSV).absolutePath))

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.open(carId)

            assertRefused(NLLM_WITHHELD, engine.inspect("get", "NLLM"))
        }
    }

    @Test
    fun `a map the car's KP supplies is read`(@TempDir dir: File) {
        val root = File(dir, "store")
        val carId = car(root, CarDefinitions(winOlsCsv = File(CSV).absolutePath, kp = File(KP).absolutePath))

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.open(carId)

            val nllm = engine.inspect("get", "NLLM")
            assertTrue(nllm.succeeded, "$nllm")
        }
    }

    @Test
    fun `a name no definition has is only not found`(@TempDir dir: File) {
        MxTAgentEngine(storeRoot = File(dir, "store")).use { engine ->
            engine.load(File(CSV))

            assertRefused("Map not found: NOPE_XYZ", engine.inspect("get", "NOPE_XYZ"))
        }
    }

    @Test
    fun `a withheld map is forgotten with the definition that withheld it`(@TempDir dir: File) {
        MxTAgentEngine(storeRoot = File(dir, "store")).use { engine ->
            engine.load(File(CSV))
            engine.load(otherCsv(dir))

            assertRefused("Map not found: NLLM", engine.inspect("get", "NLLM"))
        }
    }

    @Test
    fun `a withheld map is forgotten when the next car loads no definition`(@TempDir dir: File) {
        val root = File(dir, "store")
        val gone = File(CSV).copyTo(File(dir, "gone.csv"))
        val carId = car(root, CarDefinitions(winOlsCsv = gone.absolutePath))
        assertTrue(gone.delete())

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.load(File(CSV))
            engine.open(carId)

            // Export is the one question asked of a session that has no maps at all.
            assertRefused("Map not found: NLLM", engine.exportCsv(dir, "NLLM"))
        }
    }

    @Test
    fun `a standalone draft of the same definition still says why`(@TempDir dir: File) {
        MxTAgentEngine(storeRoot = File(dir, "store")).use { engine ->
            engine.load(File(CSV))
            engine.ok("mxt_project") {
                put("action", "create_draft")
                put("draft_path", File(dir, "draft.bin").absolutePath)
            }

            assertRefused(NLLM_WITHHELD, engine.inspect("get", "NLLM"))
        }
    }

    @Test
    fun `a withheld map's name is not answered with a map whose name contains it`(@TempDir dir: File) {
        MxTAgentEngine(storeRoot = File(dir, "store")).use { engine ->
            engine.load(nllmCsv(dir, "NLLM2" to "Desired idle speed 2"))

            assertRefused(NLLM_WITHHELD, engine.inspect("get", "NLLM"))
            assertRefused(NLLM_WITHHELD, engine.write("nllm"))
            assertRefused(NLLM_WITHHELD, engine.exportCsv(dir, "NLLM"))
            val other = engine.inspect("get", "NLLM2")
            assertTrue(other.succeeded, "$other")
        }
    }

    @Test
    fun `a withheld map's name is not answered with a map whose description mentions it`(@TempDir dir: File) {
        MxTAgentEngine(storeRoot = File(dir, "store")).use { engine ->
            engine.load(nllmCsv(dir, "IDLEOFS" to "Offset added to NLLM"))

            assertRefused(NLLM_WITHHELD, engine.inspect("get", "NLLM"))
        }
    }

    @Test
    fun `a map that carries a withheld map's name is read`(@TempDir dir: File) {
        val carriers = listOf(
            "Idle speed (NLLM)" to "-",
            "NLLM - idle speed" to "-",
            "Idle speed" to "NLLM (desired idle speed)",
        )
        for (carrier in carriers) {
            MxTAgentEngine(storeRoot = File(dir, "store")).use { engine ->
                engine.load(nllmCsv(dir, carrier))

                val found = engine.inspect("get", "NLLM")
                assertTrue(found.succeeded, "$found")
                assertEquals(carrier.first, found["name"]!!.jsonPrimitive.content)
            }
        }
    }

    @Test
    fun `a CSV whose only map is withheld still says why`(@TempDir dir: File) {
        MxTAgentEngine(storeRoot = File(dir, "store")).use { engine ->
            engine.load(nllmCsv(dir))

            for (action in listOf("get", "cell", "lookup", "axis")) {
                assertRefused(NLLM_WITHHELD, engine.inspect(action, "NLLM"))
            }
            assertRefused(NLLM_WITHHELD, engine.write("NLLM"))
            assertRefused(NLLM_WITHHELD, engine.exportCsv(dir, "NLLM"))
            assertRefused("Map not found: NOPE_XYZ", engine.exportCsv(dir, "NOPE_XYZ"))
        }
    }

    @Test
    fun `a session with nothing loaded says no maps are loaded`(@TempDir dir: File) {
        MxTAgentEngine(storeRoot = File(dir, "store")).use { engine ->
            assertRefused(
                "No ECU maps loaded. Call mxt_load_ecu or mxt_project(action='open_car') first.",
                engine.inspect("get", "NLLM"),
            )
            assertRefused("No ECU maps loaded.", engine.write("NLLM"))
        }
    }

    @Test
    fun `the CLI prints why a map is not there`(@TempDir dir: File) {
        MxTAgentEngine(storeRoot = File(dir, "store")).use { engine ->
            fun cli(vararg args: String): String {
                val previous = System.out
                val buffer = ByteArrayOutputStream()
                System.setOut(PrintStream(buffer, true, StandardCharsets.UTF_8))
                try {
                    runCli(args.toList().toTypedArray(), engine)
                } finally {
                    System.setOut(previous)
                }
                return buffer.toString(StandardCharsets.UTF_8).trim()
            }
            cli("load-ecu", File(CSV).absolutePath, File(BIN).absolutePath)

            assertEquals("Error [IllegalArgumentException]: $NLLM_WITHHELD", cli("map", "NLLM"))
        }
    }

    @Test
    fun `a withheld map is not answered with a map whose description names it in parentheses`(@TempDir dir: File) {
        MxTAgentEngine(storeRoot = File(dir, "store")).use { engine ->
            engine.load(nllmCsv(dir, "IDLEOFS" to "Offset added to desired idle speed (NLLM)"))

            assertRefused(NLLM_WITHHELD, engine.inspect("get", "NLLM"))
            assertRefused(NLLM_WITHHELD, engine.write("NLLM"))
            assertRefused(NLLM_WITHHELD, engine.exportCsv(dir, "NLLM"))
        }
    }
}
